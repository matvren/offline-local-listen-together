// ArtistAssets.kt

package com.mochyy.mochymusic.playback

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.mochyy.mochymusic.backend.CanvasBackend
import com.mochyy.mochymusic.backend.CoverBackend
import com.mochyy.mochymusic.backend.CatalogBackend
import com.mochyy.mochymusic.constants.DownloadAnimatedArtistBannersKey
import com.mochyy.mochymusic.constants.DownloadArtistBannersKey
import com.mochyy.mochymusic.constants.DownloadArtistLogosKey
import com.mochyy.mochymusic.constants.DownloadArtistPhotosKey
import com.mochyy.mochymusic.db.entities.Song
import com.mochyy.mochymusic.module.catalog.ArtistItem
import com.mochyy.mochymusic.module.catalog.SearchFilter
import com.mochyy.mochymusic.ui.player.appleArtworkUrl
import com.mochyy.mochymusic.utils.AppProxy
import com.mochyy.mochymusic.utils.dataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

/** the kinds of artist media the download options can save, each in its own file name inside an artist's folder */
enum class ArtistAssetKind(val fileName: String) {
    PHOTO("photo.jpg"),
    BANNER("banner.jpg"),
    MOTION("motion"),
    LOGO("logo.png"),
}

/** what is saved for one artist on this phone, ready to load into the artist page */
data class LocalArtistAssets(
    val photoUrl: String? = null,
    val bannerUrl: String? = null,
    val motionUrl: String? = null,
    val logoUrl: String? = null,
    val logoAspect: Float? = null,
    /** the saved banner is the very same picture as the saved round photo, so the circle would only repeat it */
    val bannerMatchesPhoto: Boolean = false,
) {
    val isEmpty: Boolean get() = photoUrl == null && bannerUrl == null && motionUrl == null && logoUrl == null
}

/** saves artist photos, banners, animated banners and custom logos for downloaded songs, following the download options */
object ArtistAssets {
    private const val ROOT = "artist_assets"
    private const val PREFS = "artist_assets"
    private const val ATTEMPTED = "attempted"
    private const val MaxImageBytes = 25L * 1024 * 1024
    private const val MaxMotionBytes = 100L * 1024 * 1024
    private const val LOGO_ASPECT = "logo.aspect"
    private const val MIGRATED = "retry_v2"

    private val client: OkHttpClient by lazy {
        AppProxy.sharedClient.newBuilder()
            .callTimeout(90, TimeUnit.SECONDS)
            .build()
    }

    private fun root(context: Context) = File(context.applicationContext.filesDir, ROOT)

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // older builds marked failed lookups as tried; clear those once so every artist gets a fresh try
    private fun ensureMigrated(context: Context) {
        val store = prefs(context)
        if (store.getBoolean(MIGRATED, false)) return
        store.edit().putStringSet(ATTEMPTED, emptySet()).putBoolean(MIGRATED, true).apply()
    }

    private fun artistFolder(context: Context, key: String) = File(root(context), key)

    private fun artistKey(name: String): String {
        val normalized = name.trim().lowercase(Locale.ROOT)
        val digest = MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray())
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }

    private fun attemptedKey(kind: ArtistAssetKind, key: String) = "${kind.name.lowercase(Locale.ROOT)}:$key"

    private fun attempted(prefs: SharedPreferences): Set<String> = prefs.getStringSet(ATTEMPTED, emptySet()).orEmpty()

    private fun markAttempted(prefs: SharedPreferences, kind: ArtistAssetKind, key: String) {
        prefs.edit().putStringSet(ATTEMPTED, attempted(prefs) + attemptedKey(kind, key)).apply()
    }

    private fun hasSaved(folder: File, kind: ArtistAssetKind): Boolean {
        val file = File(folder, kind.fileName)
        return if (kind == ArtistAssetKind.MOTION) file.isDirectory && (file.listFiles()?.any { it.isFile } == true)
        else file.isFile && file.length() > 0L
    }

    /** true when an artist still misses an enabled asset that has not been asked about yet */
    suspend fun hasPending(context: Context, song: Song): Boolean = withContext(Dispatchers.IO) {
        ensureMigrated(context)
        val data = context.dataStore.data.first()
        val wantPhoto = data[DownloadArtistPhotosKey] ?: false
        val wantBanner = data[DownloadArtistBannersKey] ?: false
        val wantMotion = data[DownloadAnimatedArtistBannersKey] ?: false
        val wantLogo = data[DownloadArtistLogosKey] ?: false
        if (!wantPhoto && !wantBanner && !wantMotion && !wantLogo) return@withContext false
        val tried = attempted(prefs(context))
        val kinds = buildList {
            if (wantPhoto) add(ArtistAssetKind.PHOTO)
            if (wantBanner) add(ArtistAssetKind.BANNER)
            if (wantMotion) add(ArtistAssetKind.MOTION)
            if (wantLogo) add(ArtistAssetKind.LOGO)
        }
        song.artists.any { artist ->
            val name = artist.name.trim()
            if (name.length < 2) return@any false
            val key = artistKey(name)
            val folder = artistFolder(context, key)
            kinds.any { kind -> !hasSaved(folder, kind) && attemptedKey(kind, key) !in tried }
        }
    }

    /** saves every enabled artist asset for each artist on the song; missing sources are skipped and asked again later */
    suspend fun saveForSong(context: Context, song: Song) = withContext(Dispatchers.IO) {
        ensureMigrated(context)
        val prefsData = context.dataStore.data.first()
        val wantPhoto = prefsData[DownloadArtistPhotosKey] ?: false
        val wantBanner = prefsData[DownloadArtistBannersKey] ?: false
        val wantMotion = prefsData[DownloadAnimatedArtistBannersKey] ?: false
        val wantLogo = prefsData[DownloadArtistLogosKey] ?: false
        if (!wantPhoto && !wantBanner && !wantMotion && !wantLogo) return@withContext
        val store = prefs(context)
        val tried = attempted(store).toMutableSet()

        for (artist in song.artists) {
            val name = artist.name.trim()
            if (name.length < 2) continue
            val key = artistKey(name)
            val folder = artistFolder(context, key)

            if (wantPhoto && !hasSaved(folder, ArtistAssetKind.PHOTO) && attemptedKey(ArtistAssetKind.PHOTO, key) !in tried) {
                val (url, answered) = resolvePhoto(name, artist.id)
                if (url != null) {
                    if (saveImage(url, File(folder, ArtistAssetKind.PHOTO.fileName), MaxImageBytes)) {
                        markAttempted(store, ArtistAssetKind.PHOTO, key)
                        tried += attemptedKey(ArtistAssetKind.PHOTO, key)
                    }
                } else if (answered) {
                    // the providers answered and had no photo for this artist
                    markAttempted(store, ArtistAssetKind.PHOTO, key)
                    tried += attemptedKey(ArtistAssetKind.PHOTO, key)
                }
            }

            val needsEditorial = (wantBanner && !hasSaved(folder, ArtistAssetKind.BANNER)) ||
                (wantMotion && !hasSaved(folder, ArtistAssetKind.MOTION)) ||
                (wantLogo && !hasSaved(folder, ArtistAssetKind.LOGO))
            if (!needsEditorial) continue
            val pendingKinds = buildList {
                if (wantBanner && !hasSaved(folder, ArtistAssetKind.BANNER) && attemptedKey(ArtistAssetKind.BANNER, key) !in tried) add(ArtistAssetKind.BANNER)
                if (wantMotion && !hasSaved(folder, ArtistAssetKind.MOTION) && attemptedKey(ArtistAssetKind.MOTION, key) !in tried) add(ArtistAssetKind.MOTION)
                if (wantLogo && !hasSaved(folder, ArtistAssetKind.LOGO) && attemptedKey(ArtistAssetKind.LOGO, key) !in tried) add(ArtistAssetKind.LOGO)
            }
            if (pendingKinds.isEmpty()) continue
            if (CanvasBackend.providers.isEmpty()) continue
            val lookup = runCatching {
                withTimeoutOrNull(25_000L) { CanvasBackend.lookupArtistEditorial(name) }
            }.getOrNull() ?: continue
            val editorial = lookup.editorial
            if (editorial == null) {
                // all providers failed or timed out: leave it unmarked so the backfill tries again later
                if (lookup.answered) {
                    pendingKinds.forEach { kind ->
                        markAttempted(store, kind, key)
                        tried += attemptedKey(kind, key)
                    }
                }
                continue
            }
            if (ArtistAssetKind.BANNER in pendingKinds) {
                val raw = editorial.previewFrameUrl ?: editorial.bannerUrl
                if (raw == null) {
                    // the provider answered and has no banner for this artist
                    markAttempted(store, ArtistAssetKind.BANNER, key)
                    tried += attemptedKey(ArtistAssetKind.BANNER, key)
                } else if (saveImage(appleArtUrl(raw, 1600, 1600, "jpg"), File(folder, ArtistAssetKind.BANNER.fileName), MaxImageBytes)) {
                    markAttempted(store, ArtistAssetKind.BANNER, key)
                    tried += attemptedKey(ArtistAssetKind.BANNER, key)
                }
            }
            if (ArtistAssetKind.MOTION in pendingKinds) {
                val raw = editorial.motionSquareUrl ?: editorial.motionVideoUrl
                if (raw == null) {
                    markAttempted(store, ArtistAssetKind.MOTION, key)
                    tried += attemptedKey(ArtistAssetKind.MOTION, key)
                } else if (saveMotion(raw, File(folder, ArtistAssetKind.MOTION.fileName), MaxMotionBytes)) {
                    markAttempted(store, ArtistAssetKind.MOTION, key)
                    tried += attemptedKey(ArtistAssetKind.MOTION, key)
                }
            }
            if (ArtistAssetKind.LOGO in pendingKinds) {
                val raw = editorial.logoUrl
                if (raw == null) {
                    markAttempted(store, ArtistAssetKind.LOGO, key)
                    tried += attemptedKey(ArtistAssetKind.LOGO, key)
                } else {
                    val aspect = editorial.logoAspect ?: 3f
                    val height = (900 / aspect).toInt().coerceAtLeast(1)
                    if (saveImage(appleArtUrl(raw, 900, height, "png"), File(folder, ArtistAssetKind.LOGO.fileName), MaxImageBytes)) {
                        runCatching { File(folder, LOGO_ASPECT).writeText(aspect.toString()) }
                        markAttempted(store, ArtistAssetKind.LOGO, key)
                        tried += attemptedKey(ArtistAssetKind.LOGO, key)
                    }
                }
            }
        }
    }

    private fun appleArtUrl(url: String, width: Int, height: Int, format: String): String =
        if ("{w}" in url) appleArtworkUrl(url, width, height, format) else url

    /** returns the photo url and whether the providers really answered (so a failed lookup is not marked as no photo) */
    private suspend fun resolvePhoto(name: String, artistId: String?): Pair<String?, Boolean> {
        val cover = runCatching {
            withTimeoutOrNull(15_000L) { CoverBackend.lookupArtistImage(name, artistId) }
        }.getOrNull()
        val coverUrl = cover?.url
        if (!coverUrl.isNullOrBlank()) return coverUrl to true
        val coverAnswered = cover?.answered == true
        val catalog = runCatching {
            withTimeoutOrNull(12_000L) {
                val search = CatalogBackend.search(name, SearchFilter.FILTER_ARTIST).getOrNull() ?: return@withTimeoutOrNull null
                val id = search.items.filterIsInstance<ArtistItem>().firstOrNull()?.id ?: return@withTimeoutOrNull (null to search.items.isNotEmpty())
                val thumbnail = CatalogBackend.artist(id).getOrNull()?.artist?.thumbnail?.takeIf { it.isNotBlank() }
                thumbnail to true
            }
        }.getOrNull()
        val catalogUrl = catalog?.first
        if (!catalogUrl.isNullOrBlank()) return catalogUrl to true
        return null to (coverAnswered || catalog?.second == true)
    }

    private fun saveImage(url: String, target: File, maxBytes: Long): Boolean = runCatching {
        val bytes = fetchBytes(url, maxBytes) ?: return false
        if (bytes.isEmpty()) return false
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, "${target.name}.tmp")
        temp.writeBytes(bytes)
        if (target.exists()) target.delete()
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
        target.isFile && target.length() > 0L
    }.getOrDefault(false)

    private fun saveMotion(url: String, target: File, maxBytes: Long): Boolean = runCatching {
        if (target.isDirectory && target.listFiles()?.any { it.isFile } == true) return true
        val tempDir = File(target.parentFile, "${target.name}.tmp")
        if (tempDir.exists()) tempDir.deleteRecursively()
        val ok = if (url.contains(".m3u8", ignoreCase = true)) saveHls(url, tempDir, maxBytes)
        else saveDirect(url, tempDir, maxBytes)
        if (!ok) {
            tempDir.deleteRecursively()
            return false
        }
        if (target.exists()) target.deleteRecursively()
        if (!tempDir.renameTo(target)) {
            tempDir.copyTo(target, overwrite = true)
            tempDir.deleteRecursively()
        }
        target.isDirectory && target.listFiles()?.any { it.isFile } == true
    }.getOrDefault(false)

    private fun saveDirect(url: String, outDir: File, maxBytes: Long): Boolean {
        val bytes = fetchBytes(url, maxBytes) ?: return false
        outDir.mkdirs()
        File(outDir, "video.mp4").writeBytes(bytes)
        return bytes.isNotEmpty()
    }

    private fun saveHls(url: String, outDir: File, maxBytes: Long): Boolean {
        val playlist = fetchText(url) ?: return false
        var mediaUrl = url
        var media = playlist
        if ("#EXT-X-STREAM-INF" in playlist) {
            val variant = playlist.lineSequence().map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }.firstOrNull() ?: return false
            val variantUrl = resolveUrl(url, variant) ?: return false
            mediaUrl = variantUrl
            media = fetchText(variantUrl) ?: return false
        }
        outDir.mkdirs()
        var total = 0L
        var segment = 0
        // the playlist is rewritten to the local file names so the saved copy plays without the original links
        val rewritten = StringBuilder()
        for (rawLine in media.lineSequence()) {
            val line = rawLine.trim()
            if (line.startsWith("#")) {
                if (line.startsWith("#EXT-X-MAP")) {
                    val mapUrl = Regex("URI=\"([^\"]+)\"").find(line)?.groupValues?.getOrNull(1)?.let { resolveUrl(mediaUrl, it) }
                    if (mapUrl != null) {
                        val bytes = fetchBytes(mapUrl, maxBytes - total) ?: return false
                        total += bytes.size
                        if (total > maxBytes) return false
                        File(outDir, "init.bin").writeBytes(bytes)
                        rewritten.append(line.replace(Regex("URI=\"[^\"]+\""), "URI=\"init.bin\"")).append('\n')
                    } else {
                        rewritten.append(line).append('\n')
                    }
                } else {
                    rewritten.append(line).append('\n')
                }
                continue
            }
            if (line.isEmpty()) {
                rewritten.append('\n')
                continue
            }
            val segUrl = resolveUrl(mediaUrl, line) ?: continue
            val bytes = fetchBytes(segUrl, maxBytes - total) ?: return false
            total += bytes.size
            if (total > maxBytes) return false
            val name = "seg_%05d.ts".format(segment++)
            File(outDir, name).writeBytes(bytes)
            rewritten.append(name).append('\n')
        }
        File(outDir, "playlist.m3u8").writeText(rewritten.toString())
        return segment > 0 || File(outDir, "init.bin").isFile
    }

    private fun resolveUrl(base: String, part: String): String? {
        val parsed = base.toHttpUrlOrNull() ?: return null
        return parsed.resolve(part)?.toString()
    }

    private fun fetchBytes(url: String, maxBytes: Long): ByteArray? {
        if (maxBytes <= 0L) return null
        return try {
            val request = Request.Builder().url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36")
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body ?: return null
                if (body.contentLength() > maxBytes) return null
                val bytes = body.bytes()
                if (bytes.size > maxBytes) null else bytes
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchText(url: String): String? = try {
        val request = Request.Builder().url(url)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) null else response.body?.string()
        }
    } catch (_: Exception) {
        null
    }

    /** the saved media for this artist on this phone, with file links ready for the artist page; null/empty when nothing is saved */
    fun local(context: Context, name: String): LocalArtistAssets {
        val clean = name.trim()
        if (clean.length < 2) return LocalArtistAssets()
        val folder = artistFolder(context, artistKey(clean))
        if (!folder.isDirectory) return LocalArtistAssets()
        fun urlOf(kind: ArtistAssetKind): String? {
            val file = File(folder, kind.fileName)
            if (!hasSaved(folder, kind)) return null
            if (kind == ArtistAssetKind.MOTION && file.isDirectory) {
                val playable = listOf("playlist.m3u8", "video.mp4").map { File(file, it) }.firstOrNull { it.isFile && it.length() > 0L } ?: return null
                return Uri.fromFile(playable).toString()
            }
            return Uri.fromFile(file).toString()
        }
        val logoAspect = File(folder, LOGO_ASPECT).takeIf { it.isFile }?.let { f ->
            runCatching { f.readText().trim().toFloat() }.getOrNull()?.takeIf { it > 0f }
        }
        val photoFile = File(folder, ArtistAssetKind.PHOTO.fileName).takeIf { hasSaved(folder, ArtistAssetKind.PHOTO) }
        val bannerFile = File(folder, ArtistAssetKind.BANNER.fileName).takeIf { hasSaved(folder, ArtistAssetKind.BANNER) }
        val bannerMatchesPhoto = photoFile != null && bannerFile != null && samePicture(photoFile, bannerFile)
        return LocalArtistAssets(
            photoUrl = urlOf(ArtistAssetKind.PHOTO),
            bannerUrl = urlOf(ArtistAssetKind.BANNER),
            motionUrl = urlOf(ArtistAssetKind.MOTION),
            logoUrl = urlOf(ArtistAssetKind.LOGO),
            logoAspect = logoAspect,
            bannerMatchesPhoto = bannerMatchesPhoto,
        )
    }

    // the result for each pair of files, so scrolling or re-opening a page doesn't decode the pictures again
    private val matchCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    // compares small center-cropped copies, so the same picture saved at another size or quality still matches
    private fun samePicture(first: File, second: File): Boolean {
        val cacheKey = "${first.absolutePath}:${first.lastModified()}:${first.length()}|${second.absolutePath}:${second.lastModified()}:${second.length()}"
        matchCache[cacheKey]?.let { return it }
        val result = runCatching { comparePictures(first, second) }.getOrDefault(false)
        if (matchCache.size > 512) matchCache.clear()
        matchCache[cacheKey] = result
        return result
    }

    private fun comparePictures(first: File, second: File): Boolean {
        val a = smallPixels(first) ?: return false
        val b = smallPixels(second) ?: return false
        if (pixelDiff(a, b) < 18.0) return true
        // averaged blocks ignore small compression and crop differences, an artist's photo reused as a banner still counts as the same picture
        return blockDiff(a, b) < 12.0
    }

    private fun pixelDiff(a: IntArray, b: IntArray): Double {
        var diff = 0L
        for (i in a.indices) {
            val x = a[i]
            val y = b[i]
            diff += kotlin.math.abs(((x shr 16) and 0xFF) - ((y shr 16) and 0xFF))
            diff += kotlin.math.abs(((x shr 8) and 0xFF) - ((y shr 8) and 0xFF))
            diff += kotlin.math.abs((x and 0xFF) - (y and 0xFF))
        }
        return diff.toDouble() / (a.size * 3)
    }

    // 8x8 blocks, each the average of a 2x2 group of the 16x16 samples
    private fun blockDiff(a: IntArray, b: IntArray): Double {
        var diff = 0L
        for (by in 0 until 8) for (bx in 0 until 8) {
            var ar = 0
            var ag = 0
            var ab = 0
            var br = 0
            var bg = 0
            var bb = 0
            for (dy in 0 until 2) for (dx in 0 until 2) {
                val x = a[(by * 2 + dy) * 16 + bx * 2 + dx]
                val y = b[(by * 2 + dy) * 16 + bx * 2 + dx]
                ar += (x shr 16) and 0xFF
                ag += (x shr 8) and 0xFF
                ab += x and 0xFF
                br += (y shr 16) and 0xFF
                bg += (y shr 8) and 0xFF
                bb += y and 0xFF
            }
            diff += kotlin.math.abs(ar - br)
            diff += kotlin.math.abs(ag - bg)
            diff += kotlin.math.abs(ab - bb)
        }
        return diff / (64.0 * 4.0 * 3.0)
    }

    private fun smallPixels(file: File): IntArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) return null
        var sample = 1
        while (minOf(width, height) / sample > 64) sample *= 2
        val decoded = BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val side = minOf(decoded.width, decoded.height).coerceAtLeast(1)
        val crop = Bitmap.createBitmap(decoded, (decoded.width - side) / 2, (decoded.height - side) / 2, side, side)
        val scaled = Bitmap.createScaledBitmap(crop, 16, 16, true)
        val pixels = IntArray(16 * 16)
        scaled.getPixels(pixels, 0, 16, 0, 0, 16, 16)
        if (scaled !== crop) scaled.recycle()
        if (crop !== decoded) crop.recycle()
        decoded.recycle()
        return pixels
    }

    private fun fileOf(context: Context, folder: File, kind: ArtistAssetKind): File = File(folder, kind.fileName)

    fun sizeOnDisk(context: Context, kind: ArtistAssetKind): Long {
        val root = root(context)
        if (!root.isDirectory) return 0L
        return root.listFiles().orEmpty().filter { it.isDirectory }.sumOf { folder ->
            val target = fileOf(context, folder, kind)
            if (kind == ArtistAssetKind.MOTION) {
                if (target.isDirectory) target.walkTopDown().filter { it.isFile }.sumOf { it.length() } else 0L
            } else if (target.isFile) target.length() else 0L
        }
    }

    fun clear(context: Context, kind: ArtistAssetKind) {
        val root = root(context)
        if (root.isDirectory) {
            root.listFiles().orEmpty().filter { it.isDirectory }.forEach { folder ->
                val target = File(folder, kind.fileName)
                if (target.isDirectory) target.deleteRecursively() else target.delete()
                if (folder.listFiles()?.isEmpty() == true) folder.delete()
            }
        }
        val store = prefs(context)
        val prefix = "${kind.name.lowercase(Locale.ROOT)}:"
        val kept = attempted(store).filterNot { it.startsWith(prefix) }.toSet()
        store.edit().putStringSet(ATTEMPTED, kept).apply()
    }
}
