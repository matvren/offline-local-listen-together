// LyricsScreenViewModel.kt

package com.mochyy.mochymusic.viewmodels

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mochyy.mochymusic.db.MusicDatabase
import com.mochyy.mochymusic.db.entities.LyricsEntity
import com.mochyy.mochymusic.lyrics.LyricsHelper
import com.mochyy.mochymusic.models.MediaMetadata
import com.mochyy.mochymusic.together.local.RoomLyrics
import com.mochyy.mochymusic.together.local.RoomSongs
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class LyricsScreenViewModel
@Inject
constructor(
    private val lyricsHelper: LyricsHelper,
    @ApplicationContext private val context: Context,
    // exposed so the lyrics screen can hand it to the translation helper which saves a finished translation against the sogn row
    val database: MusicDatabase,
) : ViewModel() {
    private val requestedIds = mutableSetOf<String>()

    fun ensureLyricsLoaded(mediaMetadata: MediaMetadata) {
        val id = mediaMetadata.id
        if (!requestedIds.add(id)) return

        viewModelScope.launch(Dispatchers.IO) {
            val existing = database.lyrics(id).first()
            // youlyplus once cached syllables split by spaces ("wa nt yo u"), so a copy that still reads that way is fetched again once
            val staleSyllableSplit = existing != null &&
                existing.provider in SyllableFixedProviders &&
                com.mochyy.mochymusic.lyrics.LyricsUtils.isSyllableSplit(existing.lyrics)
            // lyrics kept from a source the app no longer asks are fetched again from the ones it does
            val retiredSource = existing != null && existing.provider in RetiredProviders
            val usable = existing != null && existing.stillStands() &&
                existing.lyrics != LyricsEntity.LYRICS_NOT_FOUND && !staleSyllableSplit && !retiredSource
            if (usable) return@launch

            // in an offline room the host phone has the lyrics; ask it instead of waiting on the internet
            if (RoomSongs.lyricsUrl(id) != null) {
                if (RoomLyrics.takeFromHost(context, id)) return@launch
                // the host has none either: save a miss so the lyrics screen stops waiting
                database.query {
                    upsert(LyricsEntity.fromLookup(id, LyricsEntity.LYRICS_NOT_FOUND, "Host's phone"))
                }
                return@launch
            }
            if (existing != null && existing.stillStands() && !staleSyllableSplit && !retiredSource) return@launch

            val lyricsWithProvider = lyricsHelper.getLyrics(mediaMetadata)
            // nothing was asked (offline or packs still loading): allow retry next time and don't poison the 7-day miss cache
            if (!com.mochyy.mochymusic.lyrics.LyricsHelper.shouldCache(lyricsWithProvider)) {
                requestedIds.remove(id)
                return@launch
            }
            database.query {
                upsert(LyricsEntity.fromLookup(id, lyricsWithProvider.lyrics, lyricsWithProvider.provider))
            }
        }
    }
}

private val SyllableFixedProviders = setOf("YouLyPlus")

// sources taken out of the app; what they left in the lyrics cache is replaced the next time it's shown
private val RetiredProviders = setOf("Paxsenix")
