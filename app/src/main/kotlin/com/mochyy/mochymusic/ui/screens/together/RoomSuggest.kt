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
import com.mochyy.mochymusic.LocalDownloadUtil
import com.mochyy.mochymusic.LocalDatabase
import com.mochyy.mochymusic.R
import com.mochyy.mochymusic.di.SocialsEntryPoint
import com.mochyy.mochymusic.social.SharedTrack
import com.mochyy.mochymusic.ui.component.Material3MenuItemData
import com.mochyy.mochymusic.ui.component.TopToaster
import dagger.hilt.android.EntryPointAccessors

private val YouTubeId = Regex("^[A-Za-z0-9_-]{11}$")

/** Null unless you're a guest, the host allows queueing, and the song is downloaded here; the host just plays it. */
@Composable
fun rememberRoomSuggest(id: String, title: String, artists: List<String>, durationSeconds: Int?, thumbnail: String?): (() -> Unit)? {
    val context = LocalContext.current
    val together = remember { EntryPointAccessors.fromApplication(context.applicationContext, SocialsEntryPoint::class.java).together() }
    val downloadUtil = LocalDownloadUtil.current
    val database = LocalDatabase.current
    val room by together.room.collectAsState()
    val song by remember(database, id) { database.song(id) }.collectAsState(initial = null)
    val current = room ?: return null
    if (current.isHost || !current.allowQueue || !YouTubeId.matches(id)) return null
    val saved = downloadUtil.downloadStates[id] == Download.STATE_COMPLETED ||
        downloadUtil.downloads.value[id]?.state == Download.STATE_COMPLETED ||
        song?.song?.isDownloaded == true ||
        song?.song?.dateDownload != null
    if (!saved) return null
    return {
        together.suggest(
            SharedTrack(
                yt = id,
                title = title,
                artists = artists,
                durationMs = durationSeconds?.takeIf { it > 0 }?.let { it * 1000L },
                thumb = thumbnail?.takeIf { it.startsWith("https://") },
            ),
        )
        TopToaster.show(context.getString(R.string.together_suggested), iconRes = R.drawable.connect_people)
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
