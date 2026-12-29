// the host phone's answer to a guest asking for a song's bytes, plain java so it can be tested off a phone

package com.mochyy.mochymusic.together.local

import java.io.Closeable
import java.io.OutputStream

/** An opened song, positioned where the guest asked; [remaining] is -1 when unknown. */
class OpenedSong(val remaining: Long, val read: (ByteArray) -> Int, private val closer: Closeable) : Closeable {
    override fun close() = closer.close()
}

internal object SongHttp {
    private val Range = Regex("""^bytes=(\d+)-(\d*)$""")

    fun serve(method: String, rangeHeader: String?, output: OutputStream, open: (position: Long) -> OpenedSong?) {
        val range = rangeHeader?.let { Range.find(it.trim()) }
        val start = range?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val end = range?.groupValues?.get(2)?.toLongOrNull()
        val song = runCatching { open(start) }.getOrNull()
        if (song == null) {
            output.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            output.flush()
            return
        }
        song.use {
            var left = if (end != null) (end - start + 1).coerceAtLeast(0) else Long.MAX_VALUE
            if (song.remaining >= 0) left = minOf(left, song.remaining)
            val head = StringBuilder(if (range != null) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
            head.append("Content-Type: application/octet-stream\r\nAccept-Ranges: bytes\r\nConnection: close\r\n")
            if (song.remaining >= 0) {
                head.append("Content-Length: ").append(left).append("\r\n")
                if (range != null) head.append("Content-Range: bytes ").append(start).append('-').append(start + left - 1)
                    .append('/').append(start + song.remaining).append("\r\n")
            }
            output.write(head.append("\r\n").toString().toByteArray())
            if (method == "HEAD") {
                output.flush()
                return
            }
            val buffer = ByteArray(64 * 1024)
            while (left > 0) {
                val n = song.read(buffer)
                if (n < 0) break
                val take = minOf(n.toLong(), left).toInt()
                output.write(buffer, 0, take)
                left -= take
            }
            output.flush()
        }
    }
}
