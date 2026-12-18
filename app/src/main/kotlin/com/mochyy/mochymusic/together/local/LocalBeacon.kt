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
import java.net.URLDecoder
import java.net.URLEncoder
import kotlin.concurrent.thread

object LocalBeacon {
    /** UDP port both phones use for the hotspot "where is the room" question. */
    const val Port = 47822
    private const val Prefix = "MOCHY2G"

    /** Answers a guest's question about [code], or the room list question with the room's details. */
    class Host(private val code: String, private val roomPort: Int, private val info: () -> RoomAdvert) {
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
                val buffer = ByteArray(512)
                while (running && !bound.isClosed) {
                    try {
                        val packet = DatagramPacket(buffer, buffer.size)
                        bound.receive(packet)
                        val question = String(packet.data, packet.offset, packet.length, Charsets.UTF_8).trim()
                        val answer = when {
                            question == "$Prefix?$code" -> "$Prefix!$code $roomPort"
                            question == "$Prefix?" -> {
                                val a = runCatching { info() }.getOrNull() ?: continue
                                val name = runCatching { URLEncoder.encode(a.hostName, "UTF-8") }.getOrDefault("")
                                "$Prefix!ROOM ${a.code} $roomPort ${a.songs} ${a.listening} ${a.size} ${if (a.roomBased) 1 else 0} $name"
                            }
                            else -> continue
                        }
                        val bytes = answer.toByteArray(Charsets.UTF_8)
                        bound.send(DatagramPacket(bytes, bytes.size, packet.address, packet.port))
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
            val buffer = ByteArray(512)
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

    /** Asks every phone on this Wi-Fi/hotspot to list its room; returns every room that answered. */
    fun discover(context: Context, timeoutMs: Long = 3_000L): List<NearbyRoom> {
        val targets = wifiSubnets(context)
        if (targets.isEmpty()) return emptyList()
        val question = "$Prefix?".toByteArray(Charsets.UTF_8)
        val deadline = System.currentTimeMillis() + timeoutMs
        val socket = runCatching {
            DatagramSocket(null).apply {
                broadcast = true
                bind(InetSocketAddress(0))
            }
        }.getOrNull() ?: return emptyList()
        val found = LinkedHashMap<String, NearbyRoom>()
        try {
            sendQuestion(socket, question, targets)
            var lastAsk = System.currentTimeMillis()
            val buffer = ByteArray(512)
            while (true) {
                val now = System.currentTimeMillis()
                if (now >= deadline) break
                if (now - lastAsk >= 1_100L) {
                    sendQuestion(socket, question, targets)
                    lastAsk = now
                }
                socket.soTimeout = (deadline - now).coerceAtMost(400L).toInt().coerceAtLeast(1)
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (_: java.net.SocketTimeoutException) {
                    continue
                }
                val reply = String(packet.data, packet.offset, packet.length, Charsets.UTF_8).trim()
                val host = packet.address?.hostAddress ?: continue
                val room = parseRoom(reply, host) ?: continue
                found[room.code] = room
            }
        } catch (_: Exception) {
            // no answer on this network
        } finally {
            runCatching { socket.close() }
        }
        return found.values.toList()
    }

    private fun sendQuestion(socket: DatagramSocket, question: ByteArray, targets: List<Inet4Address>) {
        for (broadcast in targets) {
            runCatching { socket.send(DatagramPacket(question, question.size, broadcast, Port)) }
        }
        runCatching { socket.send(DatagramPacket(question, question.size, InetAddress.getByName("255.255.255.255"), Port)) }
    }

    // MOCHY2G!ROOM <code> <port> <songs> <listening> <size> <roomBased 0/1> <urlencoded host name>
    private fun parseRoom(reply: String, host: String): NearbyRoom? {
        val parts = reply.split(' ', limit = 8)
        if (parts.size < 7 || parts[0] != "$Prefix!ROOM") return null
        val code = parts[1]
        if (code.length != 6 || code.any { !it.isDigit() }) return null
        val port = parts[2].toIntOrNull() ?: return null
        if (port !in 1..65535) return null
        val songs = parts[3].toIntOrNull()?.coerceAtLeast(0) ?: 0
        val listening = parts[4].toIntOrNull()?.coerceAtLeast(0) ?: 0
        val size = parts[5].toIntOrNull()?.coerceIn(2, 6) ?: 2
        val roomBased = parts[6] == "1"
        val hostName = parts.getOrNull(7)?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }.orEmpty().take(64)
        return NearbyRoom(
            code = code,
            host = host,
            port = port,
            hostName = hostName,
            songs = songs,
            listening = listening,
            size = size,
            roomBased = roomBased,
        )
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
