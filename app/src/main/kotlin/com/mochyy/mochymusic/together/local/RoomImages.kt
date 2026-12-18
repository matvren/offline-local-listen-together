// reads a cover or avatar picture out of this phone's own image cache so an offline room can pass it to the other phone

package com.mochyy.mochymusic.together.local

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import coil3.SingletonImageLoader
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.net.URL

internal object RoomImages {
    /** JPEG bytes of [url] from the disk cache only, so it never waits on the network; null when not kept. */
    fun cachedBytes(context: Context, url: String, size: Int = 768): ByteArray? {
        if (!url.startsWith("http")) return null
        return runCatching {
            runBlocking(Dispatchers.IO) {
                val loader = SingletonImageLoader.get(context)
                val request = ImageRequest.Builder(context)
                    .data(url)
                    .size(size, size)
                    .allowHardware(false)
                    .networkCachePolicy(CachePolicy.DISABLED)
                    .diskCachePolicy(CachePolicy.ENABLED)
                    .build()
                val result = runCatching { loader.execute(request) }.getOrNull() as? SuccessResult ?: return@runBlocking null
                val bitmap = result.image.toBitmap()
                val out = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
                out.toByteArray()
            }
        }.getOrNull()
    }

    /**
     * JPEG bytes of a cover or avatar for the room. A web link is read from this phone's cache first and then
     * fetched, so the hosting phone (which has the connection) can pass it on even if it never showed it yet.
     * A local file link is read straight from this phone.
     */
    fun artBytes(context: Context, source: String, size: Int = 768): ByteArray? {
        if (source.isBlank()) return null
        return runCatching {
            if (source.startsWith("http://") || source.startsWith("https://")) {
                cachedBytes(context, source, size) ?: downloadBytes(source, size)
            } else {
                val uri = Uri.parse(source)
                val stream = when (uri.scheme) {
                    null -> java.io.File(source).inputStream()
                    "file" -> java.io.File(uri.path ?: return@runCatching null).inputStream()
                    else -> context.contentResolver.openInputStream(uri)
                }
                val bitmap = stream?.use { BitmapFactory.decodeStream(it) }
                bitmap?.let { jpegOf(it, size) }
            }
        }.getOrNull()
    }

    private fun downloadBytes(url: String, size: Int): ByteArray? {
        val connection = URL(url).openConnection()
        connection.connectTimeout = 3_000
        connection.readTimeout = 6_000
        val bytes = connection.getInputStream().use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                total += n
                if (total > 6 * 1024 * 1024) return null
                out.write(buffer, 0, n)
            }
            out.toByteArray()
        }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        return jpegOf(bitmap, size)
    }

    private fun jpegOf(source: Bitmap, size: Int): ByteArray {
        val widest = maxOf(source.width, source.height)
        val bitmap = if (widest > size) {
            val scale = size.toFloat() / widest
            Bitmap.createScaledBitmap(source, (source.width * scale).toInt().coerceAtLeast(1), (source.height * scale).toInt().coerceAtLeast(1), true)
        } else source
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
        if (bitmap !== source) bitmap.recycle()
        return out.toByteArray()
    }
}
