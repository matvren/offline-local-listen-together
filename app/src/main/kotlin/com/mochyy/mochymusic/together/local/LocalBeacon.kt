// quick way to find the hosting phone on a hotspot even when network discovery and the default gateway fail

package com.mochyy.mochymusic.together.local

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.concurrent.thread

object LocalBeacon {
    /** UDP port both phones use for the hotspot "where is the room" question. */
    const val Port = 47822
    private const val Prefix = "MOCHY2G"

    /** Answers a guest's question about [code] with the host's room port while the room is open. */
    class Host(private val code: String, private val roomPort: Int) {
        @Volatile private var socket: DatagramSocket? = null
        @Volatile private var running = false

        fun start() {
            if (running) return
            running = true
            thread(name = "l2g-beacon", isDaemon = true) {
                val bound = runCatching {
                    DatagramSocket(null).apply {
                        reuseAddress = true
                        broadcast = true
                        bind(InetSocketAddress(Port))
                    }
                }.getOrNull()
                if (bound == null) {
                    running = false
                    return@thread
                }
                if (!running) {
                    runCatching { bound.close() }
                    return@thread
                }
                socket = bound
                val buffer = ByteArray(256)
                while (running && !bound.isClosed) {
                    try {
                        val packet = DatagramPacket(buffer, buffer.size)
                        bound.receive(packet)
                        val question = String(packet.data, packet.offset, packet.length, Charsets.UTF_8).trim()
                        if (question != "$Prefix?$code") continue
                        val answer = "$Prefix!$code $roomPort".toByteArray(Charsets.UTF_8)
                        bound.send(DatagramPacket(answer, answer.size, packet.address, packet.port))
                    } catch (_: Exception) {
                        if (bound.isClosed) break
                    }
                }
            }
        }

        fun stop() {
            running = false
            val active = socket
            socket = null
            runCatching { active?.close() }
        }
    }

    /** Asks every phone on this Wi-Fi/hotspot for [code]; returns the host's address and room port, or null. */
    fun find(context: Context, code: String, timeoutMs: Long = 3_000L): Pair<String, Int>? {
        val targets = wifiSubnets(context)
        if (targets.isEmpty()) return null
        val question = "$Prefix?$code".toByteArray(Charsets.UTF_8)
        val deadline = System.currentTimeMillis() + timeoutMs
        val socket = runCatching {
            DatagramSocket(null).apply {
                broadcast = true
                bind(InetSocketAddress(0))
            }
        }.getOrNull() ?: return null
        try {
            // a hotspot with no internet can lack a default route, so ask each Wi-Fi subnet's broadcast address
            for (broadcast in targets) {
                runCatching { socket.send(DatagramPacket(question, question.size, broadcast, Port)) }
            }
            runCatching { socket.send(DatagramPacket(question, question.size, InetAddress.getByName("255.255.255.255"), Port)) }
            val buffer = ByteArray(256)
            while (true) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) break
                socket.soTimeout = left.coerceAtMost(1_000L).toInt().coerceAtLeast(1)
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (_: java.net.SocketTimeoutException) {
                    continue
                }
                val reply = String(packet.data, packet.offset, packet.length, Charsets.UTF_8).trim()
                val parts = reply.split(' ')
                if (parts.size != 2 || parts[0] != "$Prefix!$code") continue
                val port = parts[1].toIntOrNull() ?: continue
                val host = packet.address?.hostAddress ?: continue
                return host to port
            }
        } catch (_: Exception) {
            // no answer on this network
        } finally {
            runCatching { socket.close() }
        }
        return null
    }

    /** Broadcast address of every IPv4 Wi-Fi network this phone is on, using its real prefix where known. */
    private fun wifiSubnets(context: Context): List<Inet4Address> {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        val out = LinkedHashSet<Inet4Address>()
        for (network in manager.allNetworks) {
            val caps = manager.getNetworkCapabilities(network) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            val props = manager.getLinkProperties(network) ?: continue
            for (link in props.linkAddresses) {
                val address = link.address as? Inet4Address ?: continue
                if (address.isLoopbackAddress || address.isLinkLocalAddress) continue
                val prefix = link.prefixLength.takeIf { it in 1..30 } ?: 24
                val mask = -1 shl (32 - prefix)
                val ip = address.address
                val ipInt = ((ip[0].toInt() and 0xFF) shl 24) or ((ip[1].toInt() and 0xFF) shl 16) or
                    ((ip[2].toInt() and 0xFF) shl 8) or (ip[3].toInt() and 0xFF)
                val broadcastInt = ipInt or mask.inv()
                val bytes = byteArrayOf(
                    ((broadcastInt ushr 24) and 0xFF).toByte(),
                    ((broadcastInt ushr 16) and 0xFF).toByte(),
                    ((broadcastInt ushr 8) and 0xFF).toByte(),
                    (broadcastInt and 0xFF).toByte(),
                )
                (runCatching { InetAddress.getByAddress(bytes) as? Inet4Address }.getOrNull())?.let { out += it }
            }
        }
        return out.toList()
    }
}
