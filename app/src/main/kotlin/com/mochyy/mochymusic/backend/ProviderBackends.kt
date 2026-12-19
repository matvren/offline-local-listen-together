// runtime routers for cover, canvas, and extended metadata providers supplied by installed .mochypck packs; empty by default in offline byos mode

package com.mochyy.mochymusic.backend

import com.mochyy.mochymusic.module.CanvasModule
import com.mochyy.mochymusic.module.CoverModule
import com.mochyy.mochymusic.module.ExtendedMetadataModule
import com.mochyy.mochymusic.module.TrackQuery
import com.mochyy.mochymusic.modules.graph.AppRoutes
import com.mochyy.mochymusic.modules.graph.ProviderStats
import com.mochyy.mochymusic.modules.graph.Slot
import com.mochyy.mochymusic.module.catalog.ArtistEditorial
import com.mochyy.mochymusic.module.catalog.CanvasArtwork
import com.mochyy.mochymusic.module.catalog.CoverCandidate
import com.mochyy.mochymusic.module.catalog.SongDetailBundle
import com.mochyy.mochymusic.utils.OfflineMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/** an artist photo lookup: [answered] is true when at least one provider gave an answer, false when every provider failed or timed out */
data class ArtistImageLookup(val url: String?, val answered: Boolean)

/** an artist editorial lookup: [answered] is true when a provider gave an answer (even an empty one), false when every provider failed or timed out */
data class EditorialLookup(val editorial: com.mochyy.mochymusic.module.catalog.ArtistEditorial?, val answered: Boolean)

/** routes track cover search and artist profile image lookups exclusively to active CoverModule providers */
object CoverBackend {
    @Volatile
    var providers: List<CoverModule> = emptyList()
        private set

    private val _isAvailable = MutableStateFlow(false)
    val isAvailable: StateFlow<Boolean> = _isAvailable.asStateFlow()

    fun setProviders(list: List<CoverModule>) {
        providers = list
        _isAvailable.value = list.isNotEmpty()
    }

    // artist photos have their own place under the artist page in the app graph, so covers and photos can be unplugged apart
    @Volatile
    private var artistProviders: List<CoverModule> = emptyList()

    fun setArtistProviders(list: List<CoverModule>) {
        artistProviders = list
    }

    suspend fun searchCovers(track: TrackQuery): List<CoverCandidate> = withContext(Dispatchers.IO) {
        if (OfflineMode.isOn || providers.isEmpty()) return@withContext emptyList()
        providers.flatMap { provider ->
            runCatching {
                withTimeoutOrNull(12_000L) { provider.searchCovers(track) }.orEmpty()
            }.onFailure {
                if (it is CancellationException) throw it
                Timber.tag("CoverBackend").w(it, "Cover provider %s failed", provider.info.id)
            }.getOrDefault(emptyList()).also { ProviderStats.record(Slot.Covers, provider.info.id, it.isNotEmpty()) }
        }.distinctBy { it.url }
    }

    suspend fun resolveArtistImage(artistName: String, artistId: String? = null): String? = lookupArtistImage(artistName, artistId).url

    /** like [resolveArtistImage], but says whether any provider actually answered so a network failure is not taken as "no photo exists" */
    suspend fun lookupArtistImage(artistName: String, artistId: String? = null): ArtistImageLookup = withContext(Dispatchers.IO) {
        val providers = artistProviders
        if (OfflineMode.isOn || providers.isEmpty() || artistName.isBlank()) return@withContext ArtistImageLookup(null, false)
        var answered = false
        for (provider in providers) {
            var failed = false
            val found = try {
                withTimeout(10_000L) { provider.resolveArtistImage(artistName, artistId) }
            } catch (e: TimeoutCancellationException) {
                failed = true
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed = true
                Timber.tag("CoverBackend").w(e, "Artist image provider %s failed", provider.info.id)
                null
            }
            ProviderStats.record(Slot.ArtistPhoto, provider.info.id, !found.isNullOrBlank())
            if (!found.isNullOrBlank()) return@withContext ArtistImageLookup(found, true)
            if (!failed) answered = true
        }
        ArtistImageLookup(null, answered)
    }
}

/** routes animated track canvases, artist backgrounds, and artist videos exclusively to active CanvasModule providers */
object CanvasBackend {
    @Volatile
    var providers: List<CanvasModule> = emptyList()
        private set

    private val _isAvailable = MutableStateFlow(false)
    val isAvailable: StateFlow<Boolean> = _isAvailable.asStateFlow()

    private val editorialCache = LinkedHashMap<String, ArtistEditorial>(64, 0.75f, true)

    fun setProviders(list: List<CanvasModule>) {
        providers = list
        _isAvailable.value = list.isNotEmpty()
    }

    // the artist page's banner, motion, logo and bio follow the artist node in the app graph, not the song canvas
    @Volatile
    private var artistProviders: List<CanvasModule> = emptyList()

    fun setArtistProviders(list: List<CanvasModule>) {
        artistProviders = list
    }

    suspend fun canvasForTrack(
        track: TrackQuery,
        preferredOrder: List<String> = emptyList(),
        allowSpotify: Boolean = false,
        storefront: String = "us",
    ): CanvasArtwork? = withContext(Dispatchers.IO) {
        if (OfflineMode.isOn || providers.isEmpty()) return@withContext null
        for (provider in providers) {
            val found = runCatching {
                withTimeoutOrNull(12_000L) { provider.canvasForTrack(track, preferredOrder, allowSpotify, storefront) }
            }.onFailure {
                if (it is CancellationException) throw it
                Timber.tag("CanvasBackend").w(it, "Canvas provider %s failed", provider.info.id)
            }.getOrNull()
            if (found != null && !found.preferredAnimationUrl.isNullOrBlank()) return@withContext found
        }
        null
    }

    @Synchronized
    fun cachedEditorial(artistName: String): ArtistEditorial? = editorialCache[artistName.trim().lowercase()]

    suspend fun artistEditorial(artistName: String): ArtistEditorial? = lookupArtistEditorial(artistName).editorial

    /** like [artistEditorial], but says whether any provider actually answered so a network failure is not taken as "this artist has no media" */
    suspend fun lookupArtistEditorial(artistName: String): EditorialLookup = withContext(Dispatchers.IO) {
        val key = artistName.trim().lowercase()
        if (key.isEmpty()) return@withContext EditorialLookup(null, false)
        val providers = artistProviders
        if (providers.isEmpty()) return@withContext EditorialLookup(null, false)
        cachedEditorial(key)?.let { return@withContext EditorialLookup(it, true) }
        if (OfflineMode.isOn) return@withContext EditorialLookup(null, false)
        var answered = false
        for (provider in providers) {
            var failed = false
            val found = try {
                withTimeout(12_000L) { provider.artistEditorial(artistName) }
            } catch (e: TimeoutCancellationException) {
                failed = true
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed = true
                Timber.tag("CanvasBackend").w(e, "Artist editorial provider %s failed", provider.info.id)
                null
            }
            if (found != null) {
                synchronized(this@CanvasBackend) {
                    editorialCache[key] = found
                    if (editorialCache.size > 64) editorialCache.remove(editorialCache.keys.first())
                }
                return@withContext EditorialLookup(found, true)
            }
            if (!failed) answered = true
        }
        EditorialLookup(null, answered)
    }

    suspend fun artistVideoCanvas(track: TrackQuery): CanvasArtwork? = withContext(Dispatchers.IO) {
        val providers = artistProviders
        if (OfflineMode.isOn || providers.isEmpty() || !AppRoutes.isLive(Slot.ArtistMotion)) return@withContext null
        for (provider in providers) {
            val found = runCatching {
                withTimeoutOrNull(10_000L) { provider.artistVideoCanvas(track) }
            }.onFailure {
                if (it is CancellationException) throw it
            }.getOrNull()
            if (found != null) return@withContext found
        }
        null
    }

    fun warmUp() {
        providers.forEach { runCatching { it.warmUpCanvas() } }
    }

    fun forgetSession() {
        providers.forEach { runCatching { it.forgetCanvasSession() } }
    }

    fun hasSpotifySession(): Boolean = providers.any { runCatching { it.hasSpotifyCanvasSession() }.getOrDefault(false) }

    fun trimMemory() {
        synchronized(this) { editorialCache.clear() }
        (providers + artistProviders).distinct().forEach { runCatching { it.trimCanvasMemory() } }
    }
}

/** routes multi-source song facts, album descriptions, and artist genres exclusively to installed ExtendedMetadataModule providers */
object ExtendedMetadataBackend {
    @Volatile
    var providers: List<ExtendedMetadataModule> = emptyList()
        private set

    private val _isAvailable = MutableStateFlow(false)
    val isAvailable: StateFlow<Boolean> = _isAvailable.asStateFlow()

    fun setProviders(list: List<ExtendedMetadataModule>) {
        providers = list
        _isAvailable.value = list.isNotEmpty()
    }

    // album notes sit under the artist page in the app graph, apart from song info
    @Volatile
    private var albumProviders: List<ExtendedMetadataModule> = emptyList()

    fun setAlbumProviders(list: List<ExtendedMetadataModule>) {
        albumProviders = list
    }

    suspend fun songDetailBundle(track: TrackQuery): SongDetailBundle? = withContext(Dispatchers.IO) {
        if (OfflineMode.isOn || providers.isEmpty()) return@withContext null
        for (provider in providers) {
            val found = runCatching {
                withTimeoutOrNull(15_000L) { provider.songDetailBundle(track) }
            }.onFailure {
                if (it is CancellationException) throw it
                Timber.tag("ExtendedMetadata").w(it, "Metadata provider %s failed", provider.info.id)
            }.getOrNull()
            val answered = found != null && (found.sources.isNotEmpty() || !found.description.isNullOrBlank())
            ProviderStats.record(Slot.Info, provider.info.id, answered)
            if (answered) return@withContext found
        }
        null
    }

    suspend fun albumAbout(albumTitle: String, artistName: String?): String? = withContext(Dispatchers.IO) {
        val providers = albumProviders
        if (OfflineMode.isOn || providers.isEmpty() || albumTitle.isBlank()) return@withContext null
        for (provider in providers) {
            val found = runCatching {
                withTimeoutOrNull(12_000L) { provider.albumAbout(albumTitle, artistName) }
            }.onFailure {
                if (it is CancellationException) throw it
            }.getOrNull()
            ProviderStats.record(Slot.AlbumInfo, provider.info.id, !found.isNullOrBlank())
            if (!found.isNullOrBlank()) return@withContext found
        }
        null
    }

    suspend fun artistGenre(artistName: String): String? = withContext(Dispatchers.IO) {
        if (OfflineMode.isOn || providers.isEmpty() || artistName.isBlank()) return@withContext null
        for (provider in providers) {
            val found = runCatching {
                withTimeoutOrNull(8_000L) { provider.artistGenre(artistName) }
            }.onFailure {
                if (it is CancellationException) throw it
            }.getOrNull()
            if (!found.isNullOrBlank()) return@withContext found
        }
        null
    }
}
