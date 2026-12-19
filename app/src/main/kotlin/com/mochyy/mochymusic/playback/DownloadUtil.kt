// DownloadUtil.kt

package com.mochyy.mochymusic.playback

import coil3.SingletonImageLoader
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.core.content.getSystemService
import androidx.core.net.toUri
import androidx.media3.database.DatabaseProvider
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import com.mochyy.mochymusic.R
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadNotificationHelper
import com.mochyy.mochymusic.utils.followAppProxy
import com.mochyy.mochymusic.backend.CanvasBackend
import com.mochyy.mochymusic.backend.CatalogBackend
import com.mochyy.mochymusic.backend.CoverBackend
import com.mochyy.mochymusic.constants.DownloadAnimatedArtistBannersKey
import com.mochyy.mochymusic.constants.DownloadArtistBannersKey
import com.mochyy.mochymusic.constants.DownloadArtistLogosKey
import com.mochyy.mochymusic.constants.DownloadArtistPhotosKey
import com.mochyy.mochymusic.constants.AudioQuality
import com.mochyy.mochymusic.constants.DownloadQuality
import com.mochyy.mochymusic.constants.DownloadQualityKey
import com.mochyy.mochymusic.constants.IpVersionKey
import com.mochyy.mochymusic.constants.DownloadAnimatedCoversKey
import com.mochyy.mochymusic.constants.OfflineModeKey
import com.mochyy.mochymusic.importer.LocalArtwork
import com.mochyy.mochymusic.ui.player.findCanvas
import com.mochyy.mochymusic.ui.player.normalizeCanvasArtistName
import com.mochyy.mochymusic.ui.player.normalizeCanvasSongTitle
import com.mochyy.mochymusic.ui.player.prefetchCanvasVideo
import com.mochyy.mochymusic.module.TrackQuery
import com.mochyy.mochymusic.modules.SourceModules
import com.mochyy.mochymusic.utils.dataStore
import com.mochyy.mochymusic.module.catalog.IpVersion
import okhttp3.Dns
import java.net.InetAddress
import java.net.Inet4Address
import java.net.Inet6Address
import com.mochyy.mochymusic.db.MusicDatabase
import com.mochyy.mochymusic.db.entities.FormatEntity
import com.mochyy.mochymusic.db.entities.LyricsEntity
import com.mochyy.mochymusic.db.entities.SongEntity
import com.mochyy.mochymusic.lyrics.LyricsHelper
import com.mochyy.mochymusic.models.TransferBatch
import com.mochyy.mochymusic.models.TransferItem
import com.mochyy.mochymusic.models.TransferState
import com.mochyy.mochymusic.models.toMediaMetadata
import com.mochyy.mochymusic.utils.OfflineMode
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.mochyy.mochymusic.di.DownloadCache
import com.mochyy.mochymusic.ui.utils.resize
import com.mochyy.mochymusic.utils.enumPreference
import com.mochyy.mochymusic.utils.youtubeIdOrNull
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import java.io.ByteArrayOutputStream
import java.time.LocalDateTime
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DownloadUtil
@Inject
constructor(
    @ApplicationContext context: Context,
    val database: MusicDatabase,
    val databaseProvider: DatabaseProvider,
    @DownloadCache val downloadCache: SimpleCache,
    private val sourceModules: SourceModules,
    private val lyricsHelper: LyricsHelper,
) {
    private val connectivityManager = context.getSystemService<ConnectivityManager>()!!
    private val appContext = context.applicationContext
    private val downloadQuality by enumPreference(context, DownloadQualityKey, DownloadQuality.HIGH)
    private val ipVersion by enumPreference(context, IpVersionKey, IpVersion.AUTO)
    /** Each song's stream url and when it stops working (ms since 1970); read on the download threads. */
    private val songUrlCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>()

    // the providers each song's download already failed from, so its next try goes further down the download order
    private val failedProviders = java.util.concurrent.ConcurrentHashMap<String, Set<String>>()

    // short reason shown in the download sheet when a song fails, cleared as soon as it tries again
    private val failureReasons = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Per-track stream request headers, so a cached url is replayed with its client's Origin. */
    private val songStreamHeaders = java.util.concurrent.ConcurrentHashMap<String, Map<String, String>>()

    /** a module's file for each song being downloaded from one, looked up once since the download opens it more than once */
    private class ModuleDownload(val providerId: String, val url: String, val headers: Map<String, String>)

    private val moduleDownloads = java.util.concurrent.ConcurrentHashMap<String, ModuleDownload>()

    /** The YouTube format each download started in, so a resumed one can't carry on in another. */
    private val downloadItags = java.util.concurrent.ConcurrentHashMap<String, Int>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val downloads = MutableStateFlow<Map<String, Download>>(emptyMap())

    // compose-observable per-song download state for O(1) row badge lookups without per-row flow collectors
    val downloadStates = mutableStateMapOf<String, Int>()

    private val _batch = MutableStateFlow(TransferBatch())

    // the songs downloaded since the last time nothing was downloading with how far each has got, for the library's progress card and sheet, a finished batch stays until the next download starts so the sheet can still save it as a playlist
    val batch: StateFlow<TransferBatch> = _batch.asStateFlow()

    // straight from the network and never through the player's cache, the cached stream is often another format than the download asks for and gluing the two made a song that played a few seconds then went silent
    // declared before init so the startup canvas migration can read them before the rest of the class is built
    private val extrasPrefs by lazy { appContext.getSharedPreferences("download_extras", Context.MODE_PRIVATE) }

    private val backfillLock = Mutex()

    private val dataSourceFactory =
        ResolvingDataSource.Factory(
            com.mochyy.mochymusic.link.LanHttpDataSource.Factory(
                OkHttpDataSource.Factory(
                    com.mochyy.mochymusic.utils.AppProxy.sharedClient.newBuilder()
                        .dns(object : Dns {
                            override fun lookup(hostname: String): List<InetAddress> {
                                val addresses = Dns.SYSTEM.lookup(hostname)
                                return when (this@DownloadUtil.ipVersion) {
                                    IpVersion.IPV4 -> addresses.filter { it is Inet4Address }.ifEmpty { addresses }
                                    IpVersion.IPV6 -> addresses.filter { it is Inet6Address }.ifEmpty { addresses }
                                    IpVersion.AUTO -> addresses
                                }
                            }
                        })
                        .build(),
                ),
            ),
        ) { dataSpec ->
            val mediaId = dataSpec.key ?: error("No media id")

            // an imported file has no online copy: looking it up by name downloaded some other recording under its id
            if (mediaId.startsWith("LOCAL_")) throw java.io.IOException("$mediaId is a file on this phone, there's nothing to download")

            // downloads unplugged in app manager: nothing is fetched and the progress sheet says why
            if (!com.mochyy.mochymusic.modules.graph.AppRoutes.isLive(com.mochyy.mochymusic.modules.graph.Slot.Download)) throw java.io.IOException("downloads are unplugged in app manager")

            // a tv copying a song its linked phone already has takes the phone's file, the very same song and much quicker
            com.mochyy.mochymusic.link.PhoneFiles.streamUrl(mediaId)?.let { return@Factory dataSpec.withUri(it.toUri()) }

            // a song a paired computer shares is saved from the computer's own file
            com.mochyy.mochymusic.link.phone.ComputerFiles.streamUrl(mediaId)?.let { return@Factory dataSpec.withUri(it.toUri()) }

            moduleDownload(mediaId)?.let { found ->
                return@Factory dataSpec.buildUpon()
                    .setUri(found.url.toUri())
                    .setHttpRequestHeaders(dataSpec.httpRequestHeaders + found.headers)
                    .build()
            }

            // only while it still works, this used to keep the url's lifetime instead of wehn it ends and compared the wrong way round so a dead url was reused for every retry
            songUrlCache[mediaId]?.takeIf { it.second > System.currentTimeMillis() }?.let {
                return@Factory dataSpec
                    .withUri(it.first.toUri())
                    .withRequestHeaders(dataSpec.httpRequestHeaders + songStreamHeaders[mediaId].orEmpty())
            }

            val playbackData = runBlocking(Dispatchers.IO) {
                CatalogBackend.resolveAudioStream(
                    videoId = mediaId,
                    // the catalog's download quality node unplugged on a split download: it saves at the default high
                    quality = (if (com.mochyy.mochymusic.modules.graph.AppRoutes.usesQuality(com.mochyy.mochymusic.modules.graph.Slot.Download, SourceModules.YouTubeId)) downloadQuality else DownloadQuality.HIGH).youTubeQuality.name,
                    networkMetered = connectivityManager.isActiveNetworkMetered,
                )
            }.getOrThrow()

            val startedItag = downloadItags.put(mediaId, playbackData.itag)
            if (dataSpec.position > 0 && startedItag != null && startedItag != playbackData.itag) {
                throw java.io.IOException("Stream format changed part way through the download of $mediaId")
            }

            database.query {
                upsert(
                    FormatEntity(
                        id = mediaId,
                        itag = playbackData.itag,
                        mimeType = playbackData.mimeType.split(";")[0],
                        codecs = playbackData.mimeType.substringAfter("codecs=", "").removeSurrounding("\""),
                        bitrate = playbackData.bitrate,
                        sampleRate = playbackData.sampleRate,
                        contentLength = playbackData.contentLength ?: 0L,
                        loudnessDb = playbackData.loudnessDb,
                        perceptualLoudnessDb = playbackData.perceptualLoudnessDb,
                        playbackUrl = playbackData.tracking?.playbackUrl
                    ),
                )

                val now = LocalDateTime.now()
                val existing = getSongByIdBlocking(mediaId)?.song

                val updatedSong = if (existing != null) {
                    if (existing.dateDownload == null) {
                        existing.copy(dateDownload = now)
                    } else {
                        existing
                    }
                } else {
                    SongEntity(
                        id = mediaId,
                        title = playbackData.title ?: "Unknown",
                        duration = playbackData.durationSec ?: 0,
                        thumbnailUrl = playbackData.thumbnailUrl?.resize(1200, 1200),
                        dateDownload = now,
                        isDownloaded = false
                    )
                }

                upsert(updatedSong)

                updatedSong.thumbnailUrl?.let { url ->
                    // disk-only precache so background downloads don't flood coil's ram cache with 1200 px covers
                    val request = ImageRequest.Builder(context)
                        .data(url)
                        .memoryCachePolicy(CachePolicy.DISABLED)
                        .diskCachePolicy(CachePolicy.ENABLED)
                        .build()
                    SingletonImageLoader.get(context).enqueue(request)
                }
            }

            val streamUrl = playbackData.streamUrl.let {
                "${it}&range=0-${playbackData.contentLength ?: 10000000}"
            }

            songUrlCache[mediaId] = streamUrl to System.currentTimeMillis() + playbackData.expiresInSeconds * 1000L
            songStreamHeaders[mediaId] = playbackData.headers
            dataSpec
                .withUri(streamUrl.toUri())
                .withRequestHeaders(dataSpec.httpRequestHeaders + playbackData.headers)
        }

    val downloadNotificationHelper =
        DownloadNotificationHelper(context, ExoDownloadService.CHANNEL_ID)

    @OptIn(DelicateCoroutinesApi::class)
    val downloadManager: DownloadManager =
        DownloadManager(
            context,
            databaseProvider,
            downloadCache,
            dataSourceFactory,
            Dispatchers.IO.asExecutor()
        ).apply {
            maxParallelDownloads = 3
            addListener(
                object : DownloadManager.Listener {
                    override fun onDownloadChanged(
                        downloadManager: DownloadManager,
                        download: Download,
                        finalException: Exception?,
                    ) {
                        val id = download.request.id
                        val state = download.state
                        downloads.update { map ->
                            map.toMutableMap().apply {
                                set(id, download)
                            }
                        }
                        Snapshot.withMutableSnapshot {
                            if (downloadStates[id] != state) {
                                downloadStates[id] = state
                            }
                        }

                        scope.launch {
                            when (download.state) {
                                Download.STATE_QUEUED,
                                Download.STATE_DOWNLOADING -> {
                                    failureReasons.remove(download.request.id)
                                }
                                Download.STATE_COMPLETED -> {
                                    database.markDownloaded(download.request.id, LocalDateTime.now())
                                    recordDownloadedLength(download)
                                    moduleDownloads.remove(download.request.id)
                                    failedProviders.remove(download.request.id)
                                    failureReasons.remove(download.request.id)
                                    downloadItags.remove(download.request.id)
                                    saveExtras(download.request.id)
                                }
                                Download.STATE_FAILED -> {
                                    database.updateDownloadedInfo(download.request.id, false, null)
                                    failureReasons[download.request.id] = friendlyFailureReason(finalException)
                                    forgetStream(download.request.id)
                                    // kept by R8 in release builds, unlike Timber: the reason is the only clue
                                    android.util.Log.w(LOG_TAG, "Download of ${download.request.id} failed", finalException)
                                }
                                Download.STATE_STOPPED,
                                Download.STATE_REMOVING -> {
                                    database.updateDownloadedInfo(download.request.id, false, null)
                                    clearRetryState(download.request.id)
                                }
                                else -> {
                                }
                            }
                        }
                    }

                    // drop removed entries from memory right away so cancelling and re-downloading starts clean
                    override fun onDownloadRemoved(downloadManager: DownloadManager, download: Download) {
                        val id = download.request.id
                        downloads.update { map ->
                            if (id in map) map.toMutableMap().apply { remove(id) } else map
                        }
                        Snapshot.withMutableSnapshot {
                            downloadStates.remove(id)
                        }
                        clearRetryState(id)
                    }
                }
            )
        }

    init {
        val result = mutableMapOf<String, Download>()
        val initialStates = mutableMapOf<String, Int>()
        // close the sqlite cursor once the initial download map is loaded
        downloadManager.downloadIndex.getDownloads().use { cursor ->
            while (cursor.moveToNext()) {
                val download = cursor.download
                result[download.request.id] = download
                initialStates[download.request.id] = download.state
            }
        }
        downloads.value = result
        Snapshot.withMutableSnapshot {
            downloadStates.putAll(initialStates)
        }

        // drop expired stream urls and stale retry state when the ui hides and nothing is downloading
        com.mochyy.mochymusic.utils.AppMemory.register { level ->
            if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN && downloads.value.values.none { it.isUnderWay }) {
                val now = System.currentTimeMillis()
                songUrlCache.entries.removeIf { it.value.second <= now }
                songStreamHeaders.keys.retainAll(songUrlCache.keys)
                failedProviders.clear()
                failureReasons.clear()
                moduleDownloads.clear()
                downloadItags.clear()
            }
        }

        // earlier builds counted an animated cover as done after caching only its playlist file, so let the backfill save the video parts once more
        migrateCanvasDoneOnce()

        scope.launch { followBatches() }
        scope.launch { followAutoDownloads(context) }
        // older downloads finished before their cover, lyrics, animated cover and artist media were saved: catch them up whenever a download option is on and the packs are ready
        scope.launch { followDownloadOptionBackfills() }

        // offline mode holds downloads where they are rather than failing them and they carry on when it's turned off, only then since resuming whenever offline reads off would undo downloads paused for another reason
        scope.launch {
            var wasOffline = false
            context.dataStore.data
                .map { it[OfflineModeKey] ?: false }
                .distinctUntilChanged()
                .collect { offline ->
                    kotlinx.coroutines.withContext(Dispatchers.Main) {
                        if (offline) {
                            downloadManager.pauseDownloads()
                        } else if (wasOffline) {
                            downloadManager.resumeDownloads()
                        }
                    }
                    wasOffline = offline
                }
        }
    }

    // a failed download retries with a fresh stream from the next provider down, and resets once every provider has had a turn
    private fun forgetStream(mediaId: String) {
        songUrlCache.remove(mediaId)
        songStreamHeaders.remove(mediaId)
        downloadItags.remove(mediaId)
        val failedModule = moduleDownloads.remove(mediaId)
        if (failedModule != null) {
            failedProviders.merge(mediaId, setOf(failedModule.providerId)) { a, b -> a + b }
        } else {
            failedProviders.remove(mediaId)
        }
        runCatching { downloadCache.removeResource(mediaId) }
    }

    // a cancelled or removed download drops all cached urls and failed providers so a retry starts fresh
    private fun clearRetryState(mediaId: String) {
        songUrlCache.remove(mediaId)
        songStreamHeaders.remove(mediaId)
        downloadItags.remove(mediaId)
        moduleDownloads.remove(mediaId)
        failedProviders.remove(mediaId)
        failureReasons.remove(mediaId)
    }

    // turn the raw download exception into a short reason the user can act on in the progress sheet
    private fun friendlyFailureReason(error: Exception?): String {
        if (OfflineMode.isOn) return appContext.getString(R.string.lib_transfer_failed_offline)
        val chain = generateSequence<Throwable>(error) { it.cause }.take(6).toList()
        if (chain.any { it is java.net.UnknownHostException || it is java.net.ConnectException || it is java.net.SocketTimeoutException || it is java.net.NoRouteToHostException }) {
            return appContext.getString(R.string.lib_transfer_failed_offline)
        }
        if (chain.any { it is HttpDataSource.InvalidResponseCodeException && it.responseCode in setOf(403, 404, 410) }) {
            return appContext.getString(R.string.lib_transfer_failed_unavailable)
        }
        val msg = chain.mapNotNull { it.message?.lowercase() }.joinToString(" ")
        return when {
            "enospc" in msg || "no space" in msg -> appContext.getString(R.string.lib_transfer_failed_storage)
            "unplugged" in msg -> appContext.getString(R.string.lib_transfer_failed_unplugged)
            "no source" in msg || "no provider" in msg || "essentials" in msg -> appContext.getString(R.string.lib_transfer_failed_no_source)
            "403" in msg || "404" in msg || "410" in msg || "unavailable" in msg || "expired" in msg -> appContext.getString(R.string.lib_transfer_failed_unavailable)
            else -> appContext.getString(R.string.lib_transfer_failed)
        }
    }

    /** the first module in the download order with a whole file of [mediaId]; null when youtube comes first or nothing else has it */
    private fun moduleDownload(mediaId: String): ModuleDownload? {
        moduleDownloads[mediaId]?.let { return it }
        val song = runBlocking(Dispatchers.IO) { database.song(mediaId).first() } ?: return null
        val track = TrackQuery(
            title = song.song.title,
            artists = song.artists.map { it.name },
            album = song.song.albumName ?: song.album?.title,
            durationMs = song.song.duration.takeIf { it > 0 }?.times(1000L),
            videoId = youtubeIdOrNull(mediaId),
        )
        val route = runBlocking(Dispatchers.IO) { sourceModules.downloadRoute(track, failedProviders[mediaId].orEmpty()) }
        val (module, stream) = route as? SourceModules.Route.Module ?: return null
        val (mimeType, codecs) = savedFormatOf(stream.codec)

        database.query {
            // the length is filled in when the download finishes: see recordDownloadedLength
            upsert(
                FormatEntity(
                    id = mediaId,
                    itag = -1,
                    mimeType = mimeType,
                    codecs = codecs,
                    bitrate = 0,
                    sampleRate = stream.sampleRateHz,
                    contentLength = 0L,
                    loudnessDb = null,
                    perceptualLoudnessDb = null,
                    playbackUrl = null,
                ),
            )
            if (song.song.dateDownload == null) upsert(song.song.copy(dateDownload = LocalDateTime.now()))
        }
        return ModuleDownload(module.info.id, stream.url, stream.headers).also { moduleDownloads[mediaId] = it }
    }

    // the saved file as the format badges read it, a mime type and a codec, from the codec the module named
    private fun savedFormatOf(codec: String?): Pair<String, String> = when (codec?.uppercase()) {
        "FLAC" -> "audio/flac" to "flac"
        "ALAC" -> "audio/mp4" to "alac"
        "AAC", "HE-AAC" -> "audio/mp4" to "aac"
        "MP3" -> "audio/mpeg" to "mp3"
        "OPUS" -> "audio/ogg" to "opus"
        "E-AC-3", "DOLBY ATMOS" -> "audio/mp4" to "ec-3"
        else -> "audio/*" to codec?.lowercase().orEmpty()
    }

    /** One lyrics lookup at a time: an album finishing downloading would otherwise ask every provider at once per song. */
    private val lyricsLock = Mutex()

    // a downloaded song's extras saved with it so they're there offline: lyrics, cover, animated cover and the artists' media
    private suspend fun saveExtras(songId: String): Boolean {
        if (!hasInternet()) return false
        val song = runCatching { database.song(songId).first() }.getOrNull() ?: return false
        runCatching { saveLyrics(songId) }
        runCatching { saveCover(song) }
        runCatching { if (saveCanvas(song)) markCanvasDone(songId) }
        runCatching { ArtistAssets.saveForSong(appContext, song) }
        markExtrasDone(songId)
        return true
    }

    private fun hasInternet(): Boolean {
        if (OfflineMode.isOn) return false
        return runCatching {
            val caps = connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }.getOrDefault(false)
    }

    private fun extrasDone(): Set<String> = extrasPrefs.getStringSet("done", emptySet()).orEmpty()

    private fun markExtrasDone(songId: String) {
        val done = extrasDone() + songId
        extrasPrefs.edit().putStringSet("done", done).apply()
    }

    // watches the download options and the provider packs; every time they are on and ready, old downloads are caught up
    private suspend fun followDownloadOptionBackfills() {
        val options = appContext.dataStore.data.map { data ->
            listOf(
                data[DownloadAnimatedCoversKey] ?: false,
                data[DownloadArtistPhotosKey] ?: false,
                data[DownloadArtistBannersKey] ?: false,
                data[DownloadAnimatedArtistBannersKey] ?: false,
                data[DownloadArtistLogosKey] ?: false,
            )
        }.distinctUntilChanged()
        combine(options, CanvasBackend.isAvailable, CoverBackend.isAvailable) { flags, canvasReady, coverReady ->
            Triple(flags, canvasReady, coverReady)
        }
            .distinctUntilChanged()
            .collect { (flags, canvasReady, coverReady) ->
                if (flags.none { it }) return@collect
                scope.launch { runBackfillsWhenReady(canvasReady, coverReady) }
            }
    }

    private suspend fun runBackfillsWhenReady(canvasReady: Boolean, coverReady: Boolean) {
        if (!backfillLock.tryLock()) return
        try {
            if (!hasInternet()) return
            // the packs can still be starting when the app opens; their providers must be published before they are asked
            if (!canvasReady) withTimeoutOrNull(20_000L) { CanvasBackend.isAvailable.first { it } }
            if (!coverReady) withTimeoutOrNull(20_000L) { CoverBackend.isAvailable.first { it } }
            if (!hasInternet()) return
            runCatching { backfillExtras() }
            runCatching { backfillAnimatedCovers() }
            runCatching { backfillArtistAssets() }
        } finally {
            backfillLock.unlock()
        }
    }

    // catches up songs downloaded before this version saved their extras, a few at a time so startup stays light
    private suspend fun backfillExtras() {
        if (!hasInternet()) return
        val done = extrasDone()
        val completed = downloads.value.values.filter { it.state == Download.STATE_COMPLETED }.map { it.request.id }
        var count = 0
        for (id in completed) {
            if (id in done || count >= 25) continue
            if (!saveExtras(id)) break
            count++
        }
    }

    private fun migrateCanvasDoneOnce() {
        val prefs = extrasPrefs
        if (!prefs.getBoolean("canvas_full_v1", false)) {
            prefs.edit().putStringSet("canvas_done", emptySet()).putBoolean("canvas_full_v1", true).apply()
        }
        // earlier builds saved only the first quality of an HLS canvas, so let the backfill save every quality once more
        if (!prefs.getBoolean("canvas_all_v2", false)) {
            prefs.edit().putStringSet("canvas_done", emptySet()).putBoolean("canvas_all_v2", true).apply()
        }
    }

    private fun canvasDone(): Set<String> = extrasPrefs.getStringSet("canvas_done", emptySet()).orEmpty()

    private fun markCanvasDone(songId: String) {
        extrasPrefs.edit().putStringSet("canvas_done", canvasDone() + songId).apply()
    }

    // catches up animated covers for old downloads when the animated covers download option is turned on
    private suspend fun backfillAnimatedCovers() {
        if (!hasInternet()) return
        if (!(appContext.dataStore.data.first()[DownloadAnimatedCoversKey] ?: false)) return
        val done = canvasDone()
        val completed = downloads.value.values.filter { it.state == Download.STATE_COMPLETED }.map { it.request.id }
        var count = 0
        for (id in completed) {
            if (id in done || count >= 25) continue
            val song = runCatching { database.song(id).first() }.getOrNull() ?: continue
            if (runCatching { saveCanvas(song) }.getOrDefault(false)) {
                markCanvasDone(id)
                count++
            }
        }
    }

    // catches up artist photos, banners, animated banners and logos for old downloads, a few songs per launch
    private suspend fun backfillArtistAssets() {
        if (!hasInternet()) return
        val completed = downloads.value.values.filter { it.state == Download.STATE_COMPLETED }.map { it.request.id }
        var count = 0
        for (id in completed) {
            if (count >= 25) break
            val song = runCatching { database.song(id).first() }.getOrNull() ?: continue
            val pending = runCatching { ArtistAssets.hasPending(appContext, song) }.getOrDefault(false)
            if (!pending) continue
            runCatching { ArtistAssets.saveForSong(appContext, song) }
            count++
        }
    }

    // a downloaded song's lyrics saved with it so they're there offline; an old miss is asked again now that it is downloaded
    private suspend fun saveLyrics(songId: String) {
        if (OfflineMode.isOn) return
        lyricsLock.withLock {
            val stored = database.lyrics(songId).first()
            if (stored != null && stored.lyrics != LyricsEntity.LYRICS_NOT_FOUND && stored.stillStands()) return
            val song = database.song(songId).first() ?: return
            val found = runCatching { lyricsHelper.getLyrics(song.toMediaMetadata()) }.getOrNull() ?: return
            if (!LyricsHelper.shouldCache(found)) return
            database.query { upsert(LyricsEntity.fromLookup(songId, found.lyrics, found.provider)) }
        }
    }

    // a downloaded song's cover saved as a local file, so every screen shows it offline at any size
    private suspend fun saveCover(song: com.mochyy.mochymusic.db.entities.Song) {
        val source = song.song.thumbnailUrl?.takeIf { it.isNotBlank() } ?: return
        if (source.startsWith("file://")) return
        val bytes = kotlinx.coroutines.withContext(Dispatchers.IO) {
            runCatching {
                val request = ImageRequest.Builder(appContext)
                    .data(source)
                    .size(1200, 1200)
                    .allowHardware(false)
                    .build()
                val result = SingletonImageLoader.get(appContext).execute(request) as? SuccessResult ?: return@runCatching null
                val bitmap = result.image.toBitmap()
                val out = ByteArrayOutputStream()
                bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, out)
                out.toByteArray()
            }.getOrNull()
        } ?: return
        val saved = LocalArtwork.save(appContext, bytes) ?: return
        database.query { update(song.song.copy(thumbnailUrl = saved)) }
    }

    // a downloaded song's animated cover looked up and its whole video kept in the player's canvas cache, when the download option is on
    private suspend fun saveCanvas(song: com.mochyy.mochymusic.db.entities.Song): Boolean {
        if (OfflineMode.isOn) return false
        val data = appContext.dataStore.data.first()
        val autoDownload = data[DownloadAnimatedCoversKey] ?: false
        if (!autoDownload) return false
        // the pack can still be starting; wait a little for the canvas providers
        if (CanvasBackend.providers.isEmpty()) {
            withTimeoutOrNull(15_000L) { CanvasBackend.isAvailable.first { it } }
        }
        if (CanvasBackend.providers.isEmpty()) return false
        val title = normalizeCanvasSongTitle(song.song.title)
        val artist = normalizeCanvasArtistName(song.artists.firstOrNull()?.name.orEmpty())
        if (title.length < 2 || artist.length < 2) return false
        val found = runCatching {
            withTimeoutOrNull(25_000L) {
                findCanvas(appContext, title, artist, durationSec = song.song.duration.takeIf { it > 0 }, refreshMiss = true)
            }
        }.getOrNull() ?: return false
        // only count it as downloaded when the video bytes really landed in the cache
        return runCatching { prefetchCanvasVideo(appContext, found) }.getOrDefault(false)
    }

    // the downloaded file's real size into the song's format record, playback checks the download holds the whoel song against that size and a flac is several times the size youtube's stream was recorded at
    private suspend fun recordDownloadedLength(download: Download) {
        val length = download.contentLength.takeIf { it > 0 } ?: return
        val format = database.format(download.request.id).first() ?: return
        if (format.contentLength != length) database.query { upsert(format.copy(contentLength = length)) }
    }

    private val DownloadQuality.youTubeQuality: AudioQuality
        get() = when (this) {
            DownloadQuality.HIGH -> AudioQuality.HIGH
            DownloadQuality.MEDIUM -> AudioQuality.MEDIUM
            DownloadQuality.LOW -> AudioQuality.LOW
        }

    // polls active download progress only while a ui screen is actually observing _batch, avoiding 500 ms main-thread hops in background
    private suspend fun followBatches() {
        while (true) {
            downloads.first { map -> map.values.any { it.isUnderWay } }
            val ids = LinkedHashSet<String>()
            val songs = HashMap<String, com.mochyy.mochymusic.db.entities.Song?>()
            while (true) {
                if (_batch.subscriptionCount.value == 0) {
                    _batch.subscriptionCount.first { it > 0 }
                    if (downloads.value.values.none { it.isUnderWay }) break
                }
                // the manager may only be read on the thread it was made on
                val running = kotlinx.coroutines.withContext(Dispatchers.Main) {
                    downloadManager.currentDownloads.filter { it.isUnderWay }
                }
                running.forEach { ids += it.request.id }
                val known = downloads.value
                // cancelled or deleted part way: it leaves the batch rather than showing as failed
                ids.retainAll { id -> known[id]?.state.let { it != null && it != Download.STATE_REMOVING } }
                ids.forEach { id -> if (id !in songs) songs[id] = database.song(id).first() }
                _batch.value = TransferBatch(
                    ids.map { id -> transferItem(id, running.firstOrNull { it.request.id == id } ?: known[id], songs[id]) },
                )
                if (running.isEmpty()) break
                delay(500)
            }
            // a batch that ended on an out-of-date entry in downloads can't spin this loop
            delay(1_000)
        }
    }

    // a song added to a playlist with "download new songs" on, or liked with it on for liked songs, starts downloading as it comes in
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun followAutoDownloads(context: Context) {
        context.dataStore.data
            .map { AutoDownloads.marks(it) }
            .distinctUntilChanged()
            .collectLatest { marks ->
                if (marks.isEmpty()) return@collectLatest
                val sources = marks.map { (id, mark) ->
                    if (id == AutoDownloads.LikedId) database.likedSongIdsSince(mark) else database.playlistSongIdsAfter(id, mark)
                }
                combine(sources) { lists -> lists.flatMap { it }.toSet() }
                    .distinctUntilChanged()
                    .collect { ids -> ids.forEach { startAutoDownload(context, it) } }
            }
    }

    private suspend fun startAutoDownload(context: Context, songId: String) {
        if (OfflineMode.isOn) return
        // already saved, on its way, or stopped by hand: asking again would start a finished one over
        val known = downloads.value[songId]
        if (known != null && known.state != Download.STATE_FAILED) return
        val song = database.song(songId).first() ?: return
        // an imported file has no youtube id to download from
        if (song.song.isLocal) return
        val request = androidx.media3.exoplayer.offline.DownloadRequest.Builder(songId, songId.toUri())
            .setCustomCacheKey(songId)
            .setData(song.song.title.toByteArray())
            .build()
        kotlinx.coroutines.withContext(Dispatchers.Main) {
            // android won't start the service from the background (a sync running behind another app), so the manager takes it straight then
            runCatching {
                androidx.media3.exoplayer.offline.DownloadService.sendAddDownload(context, ExoDownloadService::class.java, request, false)
            }.onFailure { downloadManager.addDownload(request) }
        }
    }

    private val Download.isUnderWay: Boolean
        get() = state == Download.STATE_QUEUED || state == Download.STATE_DOWNLOADING || state == Download.STATE_RESTARTING

    private fun transferItem(id: String, download: Download?, song: com.mochyy.mochymusic.db.entities.Song?): TransferItem =
        TransferItem(
            key = id,
            title = song?.song?.title
                ?: download?.request?.data?.takeIf { it.isNotEmpty() }?.decodeToString()
                ?: "Song",
            subtitle = song?.artists?.joinToString { it.name }?.ifBlank { null },
            artworkUrl = song?.song?.thumbnailUrl,
            state = when (download?.state) {
                Download.STATE_COMPLETED -> TransferState.Done
                Download.STATE_DOWNLOADING -> TransferState.Running
                Download.STATE_QUEUED, Download.STATE_RESTARTING -> TransferState.Waiting
                else -> TransferState.Failed
            },
            // unknown until the server says how big the file is
            progress = ((download?.percentDownloaded ?: 0f) / 100f).coerceIn(0f, 1f),
            songId = id,
            error = failureReasons[id],
        )

    fun getDownload(songId: String): Flow<Download?> =
        downloads.map { it[songId] }.distinctUntilChanged()

    fun release() {
        scope.cancel()
    }

    private companion object {
        const val LOG_TAG = "MochyDownload"
    }
}
