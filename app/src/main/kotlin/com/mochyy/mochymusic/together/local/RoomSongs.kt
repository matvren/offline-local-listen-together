// songs passed from the host phone to guests in a room on the same network, so guests need no internet and no copy

package com.mochyy.mochymusic.together.local

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.util.Base64
import com.mochyy.mochymusic.utils.LanHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

object RoomSongs {
    const val Path = "/l2g/song/"
    const val CacheKeyPrefix = "l2g|"

    /** Image models for covers and profile pictures passed over the room, loaded by RoomImageFetcher. */
    const val ImagePrefix = "l2g:"

    /** Tried first, so a guest can still find the host when network discovery doesn't work over a hotspot. */
    const val Port = 47821
    private val YouTubeId = Regex("^[A-Za-z0-9_-]{11}$")

    class Shared(val mediaId: String, val fileUri: Uri?)

    // host side: only songs the room has been told about can be fetched
    private val shared = ConcurrentHashMap<String, Shared>()
    @Volatile var opener: ((song: Shared, position: Long) -> OpenedSong?)? = null

    // host side: the room's song id -> cover picture url, and avatar key -> avatar url / uploaded bytes
    private val artUrls = ConcurrentHashMap<String, String>()
    private val artBytes = ConcurrentHashMap<String, ByteArray>()
    private val avatarUrls = ConcurrentHashMap<String, String>()
    private val avatarBytes = ConcurrentHashMap<String, ByteArray>()

    // guest side
    @Volatile private var base: String? = null
    @Volatile private var guestBase: String? = null
    @Volatile private var hostBase: String? = null
    @Volatile private var roomCode: String? = null
    private val expected = ConcurrentHashMap.newKeySet<String>()
    // host side: downloaded songs guests sent with a suggestion, so the host can play them offline
    private val suggestedFiles = ConcurrentHashMap<String, File>()
    // host side: lyrics guests sent with a suggested song, so both phones can show them offline
    private val suggestedLyrics = ConcurrentHashMap<String, String>()

    /** The room's id for a song: a YouTube id as it is, anything else (an imported file) hashed to the same shape. */
    fun roomIdFor(mediaId: String): String = if (YouTubeId.matches(mediaId)) mediaId else {
        val hash = MessageDigest.getInstance("SHA-256").digest(mediaId.toByteArray())
        Base64.encodeToString(hash, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP).take(11)
    }

    fun validRoomId(id: String): Boolean = YouTubeId.matches(id)

    fun putSuggestedFile(id: String, file: File) {
        suggestedFiles.put(id, file)?.let { old -> if (old != file) runCatching { old.delete() } }
    }

    fun suggestedFile(id: String): File? = suggestedFiles[id]?.takeIf { it.isFile }

    fun putSuggestedLyrics(id: String, text: String) {
        suggestedLyrics[id] = text
    }

    fun suggestedLyrics(id: String): String? = suggestedLyrics[id]

    /** Sends a guest's downloaded song to the host before the suggestion, so the host can play it without internet. */
    fun uploadSuggestedSong(code: String, id: String, length: Long, localDir: File? = null, open: () -> InputStream): Boolean {
        val host = guestBase ?: return false
        if (length <= 0L) return false
        var temp: File? = null
        var localOut: java.io.OutputStream? = null
        val ok = runCatching {
            if (localDir != null) {
                runCatching { localDir.mkdirs() }
                temp = File.createTempFile("song-", ".part", localDir)
                localOut = temp!!.outputStream().buffered(64 * 1024)
            }
            open().use { input ->
                LanHttpClient.executeStream(
                    method = "POST",
                    url = "$host/l2g/song/$code/$id",
                    headers = mapOf("Content-Type" to "application/octet-stream"),
                    bodyLength = length,
                    connectTimeoutMs = 5_000,
                    readTimeoutMs = 120_000,
                    allowLoopback = true,
                ) { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        localOut?.write(buffer, 0, n)
                    }
                }.use { it.isSuccessful }
            }
        }.getOrElse { false }
        runCatching { localOut?.close() }
        val written = temp
        if (ok && written != null && localDir != null) {
            val file = File(localDir, id)
            if (!written.renameTo(file)) {
                runCatching { written.copyTo(file, overwrite = true) }
                runCatching { written.delete() }
            }
            if (file.isFile && file.length() > 0L) putSuggestedFile(id, file)
        } else {
            runCatching { written?.delete() }
        }
        return ok
    }

    fun uploadSuggestedArt(code: String, id: String, bytes: ByteArray): Boolean {
        val host = guestBase ?: return false
        if (bytes.isEmpty()) return false
        return runCatching {
            LanHttpClient.execute(
                "POST",
                "$host/l2g/art/$code/$id",
                headers = mapOf("Content-Type" to "image/jpeg"),
                body = bytes,
                connectTimeoutMs = 3_000,
                readTimeoutMs = 8_000,
                allowLoopback = true,
            ).use { it.isSuccessful }
        }.getOrDefault(false)
    }

    fun uploadSuggestedLyrics(code: String, id: String, text: String): Boolean {
        val host = guestBase ?: return false
        if (text.isBlank()) return false
        return runCatching {
            LanHttpClient.execute(
                "POST",
                "$host/l2g/lyrics/$code/$id",
                headers = mapOf("Content-Type" to "text/plain; charset=utf-8"),
                body = text.toByteArray(Charsets.UTF_8),
                connectTimeoutMs = 3_000,
                readTimeoutMs = 8_000,
                allowLoopback = true,
            ).use { it.isSuccessful }
        }.getOrDefault(false)
    }

    fun offer(mediaId: String, uri: Uri?): String {
        val id = roomIdFor(mediaId)
        shared[id] = Shared(mediaId, uri?.takeIf { it.scheme == "content" || it.scheme == "file" })
        return id
    }

    /** Remembers which cover picture belongs to the room's song [id]; may be a web link or a local file. */
    fun shareArt(id: String, thumb: String?) {
        if (thumb.isNullOrBlank() || thumb.startsWith(ImagePrefix)) return
        artUrls[id] = thumb
    }

    fun artUrlFor(id: String): String? = artUrls[id]

    fun artDataFor(id: String): ByteArray? = artBytes[id]

    fun putArtData(id: String, bytes: ByteArray) {
        artBytes[id] = bytes
    }

    /** The phone's real song id behind a room song id, so its lyrics row can be found. */
    fun actualMediaId(id: String): String? = shared[id]?.mediaId

    fun open(id: String, position: Long): OpenedSong? = shared[id]?.let { opener?.invoke(it, position) }

    fun joined(host: String, port: Int, code: String) {
        val address = if (':' in host) "[$host]" else host
        base = "http://$address:$port$Path$code/"
        guestBase = "http://$address:$port"
        hostBase = null
        roomCode = code
    }

    /** The host phone's own view of its little server, on loopback so it never leaves the phone. */
    fun hosting(code: String, port: Int) {
        hostBase = "http://127.0.0.1:$port"
        guestBase = null
        base = null
        roomCode = code
    }

    fun expect(id: String) {
        expected += id
    }

    fun urlFor(id: String): String? = base?.takeIf { id in expected }?.let { it + id }

    fun cacheKeyFor(url: String): String = CacheKeyPrefix + url.substringAfter(Path)

    /** The host's lyrics address for a room song, or null when this phone is not a guest on the same network. */
    fun lyricsUrl(id: String): String? {
        val host = guestBase ?: return null
        val code = roomCode ?: return null
        return "$host/l2g/lyrics/$code/$id"
    }

    /** A tiny image model Coil can load from the host phone instead of the internet. */
    fun artModel(id: String?, thumb: String?): String? {
        if (id.isNullOrBlank()) return null
        if (hostBase == null && guestBase == null) return null
        if (thumb?.startsWith(ImagePrefix) == true) return thumb
        return ImagePrefix + "art:" + id
    }

    private const val FakeAvatarPrefix = "https://l2g.local/avatar/"

    /** A tiny image model for an avatar url, served by the host phone. */
    fun avatarModel(url: String?): String? {
        if (url.isNullOrBlank() || url.startsWith(ImagePrefix)) return null
        if (hostBase == null && guestBase == null) return null
        return ImagePrefix + "avatar:" + avatarKey(url)
    }

    fun registerAvatarUrl(url: String?) {
        if (url.isNullOrBlank() || url.startsWith(ImagePrefix) || !url.startsWith("http")) return
        if (url.startsWith(FakeAvatarPrefix)) return
        avatarUrls[avatarKey(url)] = url
    }

    /** A room-safe address for a phone's own profile picture, which may be a web link or a local file. */
    fun avatarRoomUrl(source: String?): String? {
        val clean = source?.trim().orEmpty()
        if (clean.isEmpty() || clean.startsWith(ImagePrefix)) return null
        return FakeAvatarPrefix + avatarKey(clean)
    }

    /** Keeps the host's own avatar ready so every guest can load it from this phone. */
    suspend fun prepareHostAvatar(context: Context, source: String?): String? {
        val roomUrl = avatarRoomUrl(source) ?: return null
        val key = avatarKey(roomUrl)
        val clean = source?.trim().orEmpty()
        if (clean.startsWith("http://") || clean.startsWith("https://")) avatarUrls[key] = clean
        val bytes = withContext(Dispatchers.IO) { RoomImages.artBytes(context, clean, 256) }
        if (bytes != null) avatarBytes[key] = bytes
        return roomUrl
    }

    /** Uploads the guest's own avatar to the host before hello, so no image request can beat it there. */
    suspend fun prepareGuestAvatar(context: Context, source: String?): String? {
        val roomUrl = avatarRoomUrl(source) ?: return null
        val host = guestBase
        val code = roomCode
        val clean = source?.trim().orEmpty()
        if (host != null && code != null) {
            val key = avatarKey(roomUrl)
            val bytes = withContext(Dispatchers.IO) { RoomImages.artBytes(context, clean, 256) }
            if (bytes != null) {
                withContext(Dispatchers.IO) {
                    runCatching {
                        LanHttpClient.execute(
                            "POST",
                            "$host/l2g/avatar/$code/$key",
                            headers = mapOf("Content-Type" to "image/jpeg"),
                            body = bytes,
                            connectTimeoutMs = 3_000,
                            readTimeoutMs = 6_000,
                            allowLoopback = true,
                        ).close()
                    }
                }
            }
        }
        return roomUrl
    }

    fun avatarUrlForKey(key: String): String? = avatarUrls[key]

    fun putAvatarBytes(key: String, bytes: ByteArray) {
        avatarBytes[key] = bytes
    }

    fun uploadedAvatar(key: String): ByteArray? = avatarBytes[key]

    /** Loads a room image model from the host phone for the Coil image fetcher. */
    fun loadImage(model: String): ByteArray? {
        if (!model.startsWith(ImagePrefix)) return null
        val rest = model.removePrefix(ImagePrefix)
        val host = guestBase ?: hostBase ?: return null
        val code = roomCode ?: return null
        val path = when {
            rest.startsWith("art:") -> "art/$code/${rest.removePrefix("art:")}"
            rest.startsWith("avatar:") -> "avatar/$code/${rest.removePrefix("avatar:")}"
            else -> return null
        }
        return runCatching {
            LanHttpClient.execute(
                "GET",
                "$host/l2g/$path",
                connectTimeoutMs = 2_000,
                readTimeoutMs = 8_000,
                allowLoopback = true,
            ).use { response -> if (response.isSuccessful) response.body.bytes(4 * 1024 * 1024) else null }
        }.getOrNull()
    }

    fun clear() {
        shared.clear()
        // sent songs stay in the cache folder so a queued one can still play after the room closes
        suggestedFiles.clear()
        suggestedLyrics.clear()
        artUrls.clear()
        artBytes.clear()
        avatarUrls.clear()
        avatarBytes.clear()
        expected.clear()
        opener = null
        base = null
        guestBase = null
        hostBase = null
        roomCode = null
    }

    private fun avatarKey(url: String): String {
        val hash = MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
        return hash.take(12).joinToString("") { "%02x".format(it) }
    }

    /**
     * The address the hosting phone can have on the guest's Wi-Fi: the default gateway first, then any route
     * gateway, then the first address of the subnet for a hotspot with no internet and so no default route.
     */
    @Suppress("DEPRECATION")
    fun gateway(context: Context): String? = gateways(context).firstOrNull()

    /** Every address a hosting phone can have on the guest's Wi-Fi, best guess first. */
    fun gateways(context: Context): List<String> {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        val out = LinkedHashSet<String>()
        for (network in manager.allNetworks) {
            val caps = manager.getNetworkCapabilities(network) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            val props = manager.getLinkProperties(network) ?: continue
            val routes = props.routes
            routes.filter { it.isDefaultRoute }.forEach { route ->
                (route.gateway as? Inet4Address)?.hostAddress?.let(out::add)
            }
            routes.forEach { route ->
                (route.gateway as? Inet4Address)?.hostAddress?.let(out::add)
            }
            for (link in props.linkAddresses) {
                val address = link.address as? Inet4Address ?: continue
                if (address.isLoopbackAddress || address.isLinkLocalAddress) continue
                val prefix = link.prefixLength.takeIf { it in 1..30 } ?: 24
                val mask = -1 shl (32 - prefix)
                val ip = address.address
                val ipInt = ((ip[0].toInt() and 0xFF) shl 24) or ((ip[1].toInt() and 0xFF) shl 16) or
                    ((ip[2].toInt() and 0xFF) shl 8) or (ip[3].toInt() and 0xFF)
                val hostInt = (ipInt and mask) or 1
                val bytes = byteArrayOf(
                    ((hostInt ushr 24) and 0xFF).toByte(),
                    ((hostInt ushr 16) and 0xFF).toByte(),
                    ((hostInt ushr 8) and 0xFF).toByte(),
                    (hostInt and 0xFF).toByte(),
                )
                (runCatching { InetAddress.getByAddress(bytes) as? Inet4Address }.getOrNull())?.hostAddress?.let(out::add)
            }
        }
        return out.toList()
    }
}
