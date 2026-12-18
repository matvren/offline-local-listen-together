// the saved bytes of a listener's song, ready to send to the host before suggesting it

package com.mochyy.mochymusic.together

import android.content.Context
import android.net.Uri
import androidx.media3.datasource.cache.ContentMetadata
import com.mochyy.mochymusic.playback.DownloadUtil
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.Collections
import java.util.SequenceInputStream

internal class SavedAudio(val length: Long, val open: () -> InputStream, val cleanup: (() -> Unit)? = null)

// a local file wins for an imported song, otherwise the pieces of an offline download
internal fun savedAudio(context: Context, downloads: DownloadUtil, id: String, isLocal: Boolean, localUri: String?): SavedAudio? {
    val raw = localUri?.takeIf { it.isNotBlank() }
    if (isLocal && raw != null) localAudio(context, raw)?.let { return it }
    return downloadedAudio(downloads, id)
}

private fun localAudio(context: Context, raw: String): SavedAudio? {
    val uri = Uri.parse(raw)
    if (uri.scheme == "file" || uri.scheme == null) {
        val path = if (uri.scheme == null) raw else uri.path ?: return null
        val file = File(path)
        if (!file.isFile || file.length() <= 0L) return null
        return SavedAudio(file.length(), { file.inputStream() })
    }
    val resolver = context.contentResolver
    val known = runCatching { resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } }.getOrNull() ?: -1L
    if (known > 0L) return SavedAudio(known, { resolver.openInputStream(uri) ?: throw IOException("song is not readable") })
    return runCatching {
        val temp = File.createTempFile("l2g-suggest-", ".audio", context.cacheDir)
        val input = resolver.openInputStream(uri)
        if (input == null) {
            temp.delete()
            return null
        }
        input.use { source -> temp.outputStream().use { target -> source.copyTo(target) } }
        if (temp.length() <= 0L) {
            temp.delete()
            null
        } else {
            SavedAudio(temp.length(), { temp.inputStream() }, { runCatching { temp.delete() } })
        }
    }.getOrNull()
}

private fun downloadedAudio(downloads: DownloadUtil, id: String): SavedAudio? {
    val cache = downloads.downloadCache
    val length = ContentMetadata.getContentLength(cache.getContentMetadata(id))
    val spans = cache.getCachedSpans(id).filter { it.isCached }.sortedBy { it.position }
    var expected = 0L
    for (span in spans) {
        if (span.position != expected) return null
        expected += span.length
    }
    val files = spans.mapNotNull { it.file }
    if (spans.isEmpty() || files.size != spans.size || (length > 0L && expected != length)) return null
    val total = if (length > 0L) length else expected
    if (total <= 0L) return null
    return SavedAudio(total, {
        SequenceInputStream(Collections.enumeration(files.map { it.inputStream() })).buffered(128 * 1024)
    })
}
