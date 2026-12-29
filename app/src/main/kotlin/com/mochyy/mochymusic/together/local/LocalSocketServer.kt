// the host phone's own tiny websocket server for a room on the same wi-fi: one thread per guest, home-network addresses only

package com.mochyy.mochymusic.together.local

import android.content.Context
import com.mochyy.mochymusic.utils.LanHttpClient
import com.mochyy.mochymusic.utils.OwnPorts
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import timber.log.Timber
import java.io.BufferedInputStream
import java.io.OutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class LocalSocketServer(private val room: LocalRoom, private val context: Context) {
    private var server: ServerSocket? = null
    private val guests = AtomicInteger(0)
    private val sockets = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()
    private val writers = java.util.concurrent.ConcurrentHashMap.newKeySet<WsWriter>()

    val port: Int get() = server?.localPort ?: -1

    fun start(): Int {
        // reuse lets a fresh room take the fixed port right after an old room's connections close
        val socket = runCatching {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(RoomSongs.Port))
            }
        }.getOrElse {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(0))
            }
        }
        server = socket
        OwnPorts.add(socket.localPort)
        thread(name = "l2g-accept", isDaemon = true) { accept(socket) }
        return socket.localPort
    }

    /** Waits a moment for the last messages to go out, so not on the main thread. */
    fun stop() {
        server?.let { OwnPorts.remove(it.localPort) }
        runCatching { server?.close() }
        server = null
        // the "room ended" message is still on its way out to everyone
        writers.forEach { it.finish() }
        writers.forEach { it.awaitSent(GoodbyeMs) }
        sockets.forEach { runCatching { it.close() } }
        sockets.clear()
    }

    private fun accept(listening: ServerSocket) {
        while (!listening.isClosed) {
            val socket = try {
                listening.accept()
            } catch (_: Exception) {
                break
            }
            // only phones on the same network, and never more than a full room plus a moment's slack
            if (!LanHttpClient.isLocalOrLoopbackAddress(socket.inetAddress) || guests.get() >= MaxGuests) {
                runCatching { socket.close() }
                continue
            }
            thread(name = "l2g-guest", isDaemon = true) { serve(socket) }
        }
    }

    private fun serve(socket: Socket) {
        guests.incrementAndGet()
        sockets += socket
        var conn: Conn? = null
        try {
            socket.soTimeout = HandshakeTimeoutMs
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            val (line, headers) = WsFrames.readHead(input) ?: return
            val method = line.substringBefore(' ')
            val path = line.substringAfter(' ').substringBefore(' ')
            // lets another phone list this room, or check this phone really hosts it, before joining
            if ((method == "GET" || method == "HEAD") && (path == "/l2g/rooms" || path == "/l2g/rooms/${room.code}")) {
                val advert = room.advert()
                val payload = if (path == "/l2g/rooms") {
                    buildJsonObject { put("rooms", buildJsonArray { add(roomJson(advert)) }) }
                } else {
                    roomJson(advert)
                }
                val bytes = if (method == "HEAD") null else payload.toString().toByteArray(Charsets.UTF_8)
                respond(output, "200 OK", if (bytes != null) "application/json; charset=utf-8" else null, bytes)
                return
            }
            val songs = "${RoomSongs.Path}${room.code}/"
            if ((method == "GET" || method == "HEAD") && path.startsWith(songs)) {
                SongHttp.serve(method, headers["range"], output) { RoomSongs.open(path.removePrefix(songs), it) }
                return
            }
            // a guest sends a downloaded song here before suggesting it, so the host can queue it offline
            if (method == "POST" && path.startsWith(songs)) {
                val id = path.removePrefix(songs).substringBefore('?').substringBefore('/')
                val length = headers["content-length"]?.toLongOrNull() ?: -1L
                if (!RoomSongs.validRoomId(id) || length !in 1..MaxSongBytes) {
                    respond(output, "413 Payload Too Large", null, null)
                    return
                }
                socket.soTimeout = SongUploadTimeoutMs
                val dir = File(context.cacheDir, "l2g-suggestions").apply { mkdirs() }
                val temp = File.createTempFile("song-", ".part", dir)
                try {
                    var left = length
                    temp.outputStream().buffered(64 * 1024).use { out ->
                        val buffer = ByteArray(64 * 1024)
                        while (left > 0) {
                            val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                            if (n < 0) throw java.io.EOFException()
                            out.write(buffer, 0, n)
                            left -= n
                        }
                    }
                    val file = File(dir, id)
                    if (!temp.renameTo(file)) {
                        temp.copyTo(file, overwrite = true)
                        temp.delete()
                    }
                    RoomSongs.putSuggestedFile(id, file)
                    respond(output, "204 No Content", null, null)
                } catch (e: Exception) {
                    runCatching { temp.delete() }
                    Timber.tag("Together").d("song upload failed: ${e.message}")
                    respond(output, "500 Internal Server Error", null, null)
                }
                return
            }
            val code = room.code
            // a guest sends the cover of its suggested song here, so both phones can show it offline
            if (method == "POST" && path.startsWith("/l2g/art/$code/")) {
                val id = path.removePrefix("/l2g/art/$code/").substringBefore('?').substringBefore('/')
                val length = headers["content-length"]?.toIntOrNull() ?: -1
                if (!RoomSongs.validRoomId(id) || length !in 1..MaxArtBytes) {
                    respond(output, "413 Payload Too Large", null, null)
                    return
                }
                val body = ByteArray(length)
                var read = 0
                while (read < length) {
                    val n = input.read(body, read, length - read)
                    if (n < 0) return
                    read += n
                }
                RoomSongs.putArtData(id, body)
                respond(output, "204 No Content", null, null)
                return
            }
            // the room's album cover, taken from this phone's own image cache
            if (method == "GET" && path.startsWith("/l2g/art/$code/")) {
                val id = path.removePrefix("/l2g/art/$code/").substringBefore('?').substringBefore('/')
                val bytes = RoomSongs.artDataFor(id)
                    ?: RoomSongs.artUrlFor(id)?.let { RoomImages.artBytes(context, it, 768) }?.also { RoomSongs.putArtData(id, it) }
                if (bytes != null) respond(output, "200 OK", "image/jpeg", bytes) else respond(output, "404 Not Found", null, null)
                return
            }
            // a member's avatar: the picture its owner sent here, or one this phone already has
            if (method == "GET" && path.startsWith("/l2g/avatar/$code/")) {
                val avatarKey = path.removePrefix("/l2g/avatar/$code/").substringBefore('?').substringBefore('/')
                val bytes = RoomSongs.uploadedAvatar(avatarKey)
                    ?: RoomSongs.avatarUrlForKey(avatarKey)?.let { RoomImages.artBytes(context, it, 256) }?.also { RoomSongs.putAvatarBytes(avatarKey, it) }
                if (bytes != null) respond(output, "200 OK", "image/jpeg", bytes) else respond(output, "404 Not Found", null, null)
                return
            }
            // a guest sends its own avatar here once so the room can show it offline
            if (method == "POST" && path.startsWith("/l2g/avatar/$code/")) {
                val avatarKey = path.removePrefix("/l2g/avatar/$code/").substringBefore('?').substringBefore('/')
                val length = headers["content-length"]?.toIntOrNull() ?: -1
                if (avatarKey.isEmpty() || length !in 1..MaxAvatarBytes) {
                    respond(output, "413 Payload Too Large", null, null)
                    return
                }
                val body = ByteArray(length)
                var read = 0
                while (read < length) {
                    val n = input.read(body, read, length - read)
                    if (n < 0) return
                    read += n
                }
                RoomSongs.putAvatarBytes(avatarKey, body)
                respond(output, "204 No Content", null, null)
                return
            }
            // a guest sends its suggested song's lyrics here, so both phones can show them offline
            if (method == "POST" && path.startsWith("/l2g/lyrics/$code/")) {
                val id = path.removePrefix("/l2g/lyrics/$code/").substringBefore('?').substringBefore('/')
                val length = headers["content-length"]?.toIntOrNull() ?: -1
                if (!RoomSongs.validRoomId(id) || length !in 1..MaxLyricsBytes) {
                    respond(output, "413 Payload Too Large", null, null)
                    return
                }
                val body = ByteArray(length)
                var read = 0
                while (read < length) {
                    val n = input.read(body, read, length - read)
                    if (n < 0) return
                    read += n
                }
                val text = String(body, Charsets.UTF_8)
                if (text.isNotBlank()) {
                    RoomSongs.putSuggestedLyrics(id, text)
                    RoomLyrics.storeUploaded(context, id, text)
                }
                respond(output, "204 No Content", null, null)
                return
            }
            // the playing song's lyrics, as this phone has them
            if (method == "GET" && path.startsWith("/l2g/lyrics/$code/")) {
                val id = path.removePrefix("/l2g/lyrics/$code/").substringBefore('?').substringBefore('/')
                val actual = RoomSongs.actualMediaId(id) ?: id
                val text = RoomSongs.suggestedLyrics(id) ?: RoomLyrics.hostLyrics(context, actual)
                val bytes = text?.toByteArray(Charsets.UTF_8)
                if (bytes != null) respond(output, "200 OK", "text/plain; charset=utf-8", bytes) else respond(output, "404 Not Found", null, null)
                return
            }
            val key = headers["sec-websocket-key"]
            if (!line.startsWith("GET /l2g/rooms/${room.code}/ws") || key == null || headers["upgrade"]?.lowercase() != "websocket") {
                output.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                return
            }
            output.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: ${WsFrames.acceptFor(key)}\r\n\r\n".toByteArray())
            output.flush()
            // the room's own pings keep a quiet guest's line alive, so a socket silent this long is gone
            socket.soTimeout = IdleTimeoutMs
            conn = Conn(socket, WsWriter(output, masked = false).also { writers += it })
            room.open(conn)
            while (true) {
                val frame = WsFrames.read(input)
                when (frame.opcode) {
                    WsFrames.Text -> room.receive(conn, frame.payload.toString(Charsets.UTF_8))
                    WsFrames.Ping -> conn.raw(WsFrames.Pong, frame.payload)
                    WsFrames.Close -> break
                }
            }
        } catch (e: Exception) {
            Timber.tag("Together").d("a local guest left: ${e.message}")
        } finally {
            conn?.let(room::closed)
            conn?.writer?.let {
                it.finish()
                writers -= it
            }
            sockets -= socket
            runCatching { socket.close() }
            guests.decrementAndGet()
        }
    }

    private class Conn(private val socket: Socket, val writer: WsWriter) : LocalConn {
        override fun send(message: JsonObject) = raw(WsFrames.Text, message.toString().toByteArray())

        override fun close(code: Int, reason: String) {
            raw(WsFrames.Close, byteArrayOf((code shr 8).toByte(), (code and 0xFF).toByte()) + reason.toByteArray())
            writer.finish { runCatching { socket.close() } }
        }

        fun raw(opcode: Int, payload: ByteArray) {
            writer.send(opcode, payload)
        }
    }

    private fun roomJson(a: RoomAdvert) = buildJsonObject {
        put("code", a.code)
        put("hostName", a.hostName)
        put("songs", a.songs)
        put("listening", a.listening)
        put("size", a.size)
        put("roomBased", a.roomBased)
    }

    private fun respond(output: OutputStream, status: String, type: String?, bytes: ByteArray?) {
        val head = StringBuilder("HTTP/1.1 ").append(status).append("\r\n")
        if (type != null) head.append("Content-Type: ").append(type).append("\r\n")
        head.append("Content-Length: ").append(bytes?.size ?: 0).append("\r\nConnection: close\r\n\r\n")
        output.write(head.toString().toByteArray())
        if (bytes != null) output.write(bytes)
        output.flush()
    }

    private companion object {
        const val MaxGuests = 32
        const val MaxAvatarBytes = 512 * 1024
        const val MaxArtBytes = 4 * 1024 * 1024
        const val MaxLyricsBytes = 1024 * 1024
        const val MaxSongBytes = 512L * 1024 * 1024
        const val SongUploadTimeoutMs = 120_000
        const val HandshakeTimeoutMs = 5_000
        const val IdleTimeoutMs = 60_000
        const val GoodbyeMs = 500L
    }
}
