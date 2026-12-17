// reads a cover or avatar picture out of this phone's own image cache so an offline room can pass it to the other phone

package com.mochyy.mochymusic.together.local

import android.content.Context
import android.graphics.Bitmap
import coil3.SingletonImageLoader
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream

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
}
