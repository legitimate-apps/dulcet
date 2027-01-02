package com.legitimateapps.dulcet.tv

import android.view.KeyEvent
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import com.legitimateapps.dulcet.core.AndroidLibraryItem
import com.legitimateapps.dulcet.core.AndroidLibraryQuery
import com.legitimateapps.dulcet.core.AndroidPlaybackState
import com.legitimateapps.dulcet.core.AndroidPlayingSource
import com.legitimateapps.dulcet.core.AndroidQueueSource
import com.legitimateapps.dulcet.library.LibrarySession
import com.legitimateapps.dulcet.library.playableTracks
import com.legitimateapps.dulcet.playback.PlaybackBinding
import com.legitimateapps.dulcet.playback.PlaybackIntents
import com.legitimateapps.dulcet.shared.R as SharedR

internal fun Modifier.tvPlay(action: (() -> Unit)?): Modifier = if (action == null) this else onPreviewKeyEvent { event ->
    when (event.nativeKeyEvent.keyCode) {
        KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
            if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) action()
            true
        }
        else -> false
    }
}

internal class TvRemoteMusic(
    val current: AndroidPlayingSource?,
    val song: String?,
    val play: (AndroidPlayingSource, String) -> Unit,
)

internal val LocalTvRemoteMusic = compositionLocalOf<TvRemoteMusic?> { null }

// Leave the current selection to the activity's transport so Play/Pause resumes in place.
@Composable
internal fun Modifier.tvPlayItem(kind: AndroidQueueSource?, id: String, title: String, playSong: () -> Unit): Modifier {
    val remote = LocalTvRemoteMusic.current ?: return this
    if (kind == null) return if (id == remote.song) this else tvPlay(playSong)
    val source = AndroidPlayingSource(kind, id)
    return if (source == remote.current) this else tvPlay { remote.play(source, title) }
}

@Composable
internal fun tvRemoteMusic(state: AndroidPlaybackState, session: LibrarySession, provider: String, plays: PlaybackBinding): TvRemoteMusic {
    val context = LocalContext.current
    val song = state.queue.getOrNull(state.currentIndex ?: -1)?.track?.takeIf { it.service == null }?.rawId
    return remember(state.source, song, session, plays) {
        TvRemoteMusic(state.source, song) { source, title ->
            plays.prepare(provider, title) {
                val id = source.rawId
                val query = when (source.kind) {
                    AndroidQueueSource.Album -> AndroidLibraryQuery.Album(id)
                    AndroidQueueSource.Playlist -> AndroidLibraryQuery.Playlist(id)
                    AndroidQueueSource.Artist -> AndroidLibraryQuery.Artist(id)
                    else -> return@prepare null
                }
                val page = session.collectionForPlayback(query)
                val tracks = if (query is AndroidLibraryQuery.Artist) {
                    val albums = page.items.filterIsInstance<AndroidLibraryItem.Album>()
                    session.albumsForPlayback(albums.map { it.rawId }).flatMap { it.playableTracks(provider) }
                } else page.playableTracks(provider)
                if (tracks.isEmpty()) {
                    Toast.makeText(context, SharedR.string.car_error_nothing_playable, Toast.LENGTH_SHORT).show()
                    return@prepare null
                }
                val local = (page.header as? AndroidLibraryItem.Playlist)?.local == true
                return@prepare { controller ->
                    controller.playQueue(tracks, 0, if (local) AndroidQueueSource.Library else source.kind, title, id.takeUnless { local })
                    context.startActivity(PlaybackIntents.showNowPlaying(context))
                }
            }
        }
    }
}
