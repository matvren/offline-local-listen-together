// passes the playing song's lyrics from the host phone to a guest in an offline room on the same network

package com.mochyy.mochymusic.together.local

import android.content.Context
import com.mochyy.mochymusic.db.MusicDatabase
import com.mochyy.mochymusic.db.entities.LyricsEntity
import com.mochyy.mochymusic.lyrics.LyricsHelper
import com.mochyy.mochymusic.models.toMediaMetadata
import com.mochyy.mochymusic.utils.LanHttpClient
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

@EntryPoint
@InstallIn(SingletonComponent::class)
interface RoomMediaEntryPoint {
    fun database(): MusicDatabase
    fun lyricsHelper(): LyricsHelper
}

internal object RoomLyrics {
    private fun entry(context: Context): RoomMediaEntryPoint =
        EntryPointAccessors.fromApplication(context.applicationContext, RoomMediaEntryPoint::class.java)

    /** The lyrics this phone has for a room song, fetched and kept now if it can, for a guest with no internet. */
    fun hostLyrics(context: Context, songId: String): String? = runBlocking(Dispatchers.IO) {
        val entry = runCatching { entry(context) }.getOrNull() ?: return@runBlocking null
        val database = entry.database()
        val stored = runCatching { database.lyrics(songId).first() }.getOrNull()
        if (stored != null && stored.stillStands()) {
            return@runBlocking stored.lyrics.takeUnless { it == LyricsEntity.LYRICS_NOT_FOUND }
        }
        val song = runCatching { database.song(songId).first() }.getOrNull() ?: return@runBlocking null
        val found = runCatching {
            withTimeoutOrNull(6_000L) { runCatching { entry.lyricsHelper().getLyrics(song.toMediaMetadata()) }.getOrNull() }
        }.getOrNull() ?: return@runBlocking null
        if (!LyricsHelper.shouldCache(found)) return@runBlocking null
        runCatching { database.query { upsert(LyricsEntity.fromLookup(songId, found.lyrics, found.provider)) } }
        found.lyrics.takeUnless { it == LyricsEntity.LYRICS_NOT_FOUND }
    }

    /** Keeps lyrics a guest sent with its suggested song under the room's id, so the host can show them offline. */
    fun storeUploaded(context: Context, id: String, text: String) {
        if (text.isBlank() || text == LyricsEntity.LYRICS_NOT_FOUND) return
        val entry = runCatching { entry(context) }.getOrNull() ?: return
        runCatching {
            runBlocking(Dispatchers.IO) {
                entry.database().query {
                    upsert(LyricsEntity.fromLookup(id, text, "Listener's phone"))
                }
            }
        }
    }

    /** A guest takes the playing song's lyrics from the host phone and keeps them like its own; true when it has them. */
    suspend fun takeFromHost(context: Context, mediaId: String): Boolean {
        val url = RoomSongs.lyricsUrl(mediaId) ?: return false
        val entry = runCatching { entry(context) }.getOrNull() ?: return false
        val database = entry.database()
        val existing = runCatching { database.lyrics(mediaId).first() }.getOrNull()
        // a real lyric already kept (typed in or fetched before the room) stays; a saved miss is retried from the host
        if (existing != null && existing.stillStands() && existing.lyrics != LyricsEntity.LYRICS_NOT_FOUND) return true
        val text = runCatching {
            LanHttpClient.execute(
                "GET",
                url,
                connectTimeoutMs = 2_000,
                readTimeoutMs = 8_000,
                allowLoopback = true,
            ).use { response -> if (response.isSuccessful) response.body.string(1_000_000) else null }
        }.getOrNull()?.takeIf { it.isNotBlank() && it != LyricsEntity.LYRICS_NOT_FOUND } ?: return false
        runCatching { database.query { upsert(LyricsEntity.fromLookup(mediaId, text, "Host's phone")) } }
        return true
    }
}
