// songs passed from the host phone to guests in a room on the same network, so guests need no internet and no copy

package com.mochyy.mochymusic.together.local

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.util.Base64
import java.net.Inet4Address
import java.net.InetAddress
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

object RoomSongs {
    const val Path = "/l2g/song/"
    const val CacheKeyPrefix = "l2g|"

    /** Tried first, so a guest can still find the host when network discovery doesn't work over a hotspot. */
    const val Port = 47821
    private val YouTubeId = Regex("^[A-Za-z0-9_-]{11}$")

    class Shared(val mediaId: String, val fileUri: Uri?)

    // host side: only songs the room has been told about can be fetched
    private val shared = ConcurrentHashMap<String, Shared>()
    @Volatile var opener: ((song: Shared, position: Long) -> OpenedSong?)? = null

    // guest side
    @Volatile private var base: String? = null
    private val expected = ConcurrentHashMap.newKeySet<String>()

    /** The room's id for a song: a YouTube id as it is, anything else (an imported file) hashed to the same shape. */
    fun offer(mediaId: String, uri: Uri?): String {
        val id = if (YouTubeId.matches(mediaId)) mediaId else {
            val hash = MessageDigest.getInstance("SHA-256").digest(mediaId.toByteArray())
            Base64.encodeToString(hash, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP).take(11)
        }
        shared[id] = Shared(mediaId, uri?.takeIf { it.scheme == "content" || it.scheme == "file" })
        return id
    }

    fun open(id: String, position: Long): OpenedSong? = shared[id]?.let { opener?.invoke(it, position) }

    fun joined(host: String, port: Int, code: String) {
        val address = if (':' in host) "[$host]" else host
        base = "http://$address:$port$Path$code/"
    }

    fun expect(id: String) {
        expected += id
    }

    fun urlFor(id: String): String? = base?.takeIf { id in expected }?.let { it + id }

    fun cacheKeyFor(url: String): String = CacheKeyPrefix + url.substringAfter(Path)

    fun clear() {
        shared.clear()
        expected.clear()
        opener = null
        base = null
    }

    /**
     * The address the hosting phone can have on the guest's Wi-Fi: the default gateway first, then any route
     * gateway, then the first address of the subnet for a hotspot with no internet and so no default route.
     */
    @Suppress("DEPRECATION")
    fun gateway(context: Context): String? {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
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
        return out.firstOrNull()
    }
}
