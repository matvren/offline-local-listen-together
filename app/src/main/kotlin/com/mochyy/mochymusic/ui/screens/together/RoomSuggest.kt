// "suggest to room" for a song's menu, while you're a guest in a listen 2gather room

package com.mochyy.mochymusic.ui.screens.together

import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.media3.exoplayer.offline.Download
import com.mochyy.mochymusic.LocalDatabase
import com.mochyy.mochymusic.LocalDownloadUtil
import com.mochyy.mochymusic.R
import com.mochyy.mochymusic.di.SocialsEntryPoint
import com.mochyy.mochymusic.ui.component.Material3MenuItemData
import dagger.hilt.android.EntryPointAccessors

private val YouTubeId = Regex("^[A-Za-z0-9_-]{11}$")

/** False for a listener while the host has pause turned off; the pause buttons grey out on it. */
@Composable
fun rememberRoomCanPause(): Boolean {
    val context = LocalContext.current
    val together = remember(context) { EntryPointAccessors.fromApplication(context.applicationContext, SocialsEntryPoint::class.java).together() }
    val room by together.room.collectAsState()
    return room?.let { if (it.isHost) true else it.allowPause } ?: true
}

/** Null unless you're a guest, the host allows queueing, and the song is saved here; the host just plays it. */
@Composable
fun rememberRoomSuggest(id: String, title: String, artists: List<String>, durationSeconds: Int?, thumbnail: String?): (() -> Unit)? {
    val context = LocalContext.current
    val together = remember(context) { EntryPointAccessors.fromApplication(context.applicationContext, SocialsEntryPoint::class.java).together() }
    val downloadUtil = LocalDownloadUtil.current
    val database = LocalDatabase.current
    val room by together.room.collectAsState()
    val song by remember(database, id) { database.song(id) }.collectAsState(initial = null)
    val current = room ?: return null
    if (current.isHost || !current.allowQueue) return null
    if (!current.local && !YouTubeId.matches(id)) return null
    val local = song?.song
    val saved = downloadUtil.downloadStates[id] == Download.STATE_COMPLETED ||
        downloadUtil.downloads.value[id]?.state == Download.STATE_COMPLETED ||
        local?.isDownloaded == true ||
        local?.dateDownload != null ||
        (local?.isLocal == true && !local.localUri.isNullOrBlank())
    if (!saved) return null
    return {
        together.suggestSavedSong(
            id = id,
            title = title,
            artists = artists,
            durationSeconds = durationSeconds,
            thumbnail = thumbnail,
            isLocalFile = local?.isLocal == true,
            localUri = local?.localUri,
        )
    }
}

fun roomSuggestItem(suggest: () -> Unit, onDismiss: () -> Unit) = Material3MenuItemData(
    title = { Text(stringResource(R.string.together_suggest)) },
    icon = { Icon(painterResource(R.drawable.connect_people), contentDescription = null) },
    onClick = {
        onDismiss()
        suggest()
    },
)
