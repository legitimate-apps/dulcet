package com.legitimateapps.dulcet

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.icu.text.ListFormatter
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.legitimateapps.dulcet.core.AndroidLibraryItem
import com.legitimateapps.dulcet.core.AndroidLibraryItemsState
import com.legitimateapps.dulcet.core.AndroidLibraryQuery
import com.legitimateapps.dulcet.core.AndroidTrack
import com.legitimateapps.dulcet.library.LibrarySession
import com.legitimateapps.dulcet.core.CreditRole
import com.legitimateapps.dulcet.core.SearchResultItem
import com.legitimateapps.dulcet.playback.SystemArtworkProvider
import com.legitimateapps.dulcet.ui.DulcetIcons
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

internal val SearchResultItem.artistNames get() = credits.filter { it.role == CreditRole.Artist }.map { it.name }

internal fun songToShare(title: String?, artists: List<String>, album: String?, milliseconds: Long?, rawId: String): SongLink? =
    SongLink.of(title.orEmpty(), artists, album, milliseconds?.let { (it / 1000.0).roundToInt() }, rawId)

internal fun AndroidTrack.songToShare(): SongLink? =
    if (service == null) songToShare(title, listOfNotNull(artist), album, durationMilliseconds, rawId) else null

internal fun AndroidLibraryItem.collectionToShare(count: Int? = null): SongLink? = when (this) {
    is AndroidLibraryItem.Album -> SongLink.collection(SongLink.Kind.Album, title, rawId, songCount ?: count,
        listOfNotNull(artistName), displayReleaseYear(year, originalReleaseDate, preferOriginalDate = false)?.toIntOrNull())
    is AndroidLibraryItem.Playlist -> if (local || !(inServerLibrary || people > 1)) null else
        SongLink.collection(SongLink.Kind.Playlist, name, rawId, songCount ?: count, owner = ownerName ?: owner)
    else -> null
}

// Search results have no count. The read belongs to the page, since the menu closes on the tap.
internal val LocalShareCount = staticCompositionLocalOf<((SongLink, (SongLink) -> Unit) -> Unit)?> { null }

@Composable
internal fun rememberShareCount(library: LibrarySession): (SongLink, (SongLink) -> Unit) -> Unit {
    val scope = rememberCoroutineScope()
    return remember(library, scope) {
        { link, send ->
            val id = link.collectionId
            if (id == null || link.songCount != null) send(link)
            else scope.launch {
                val query = if (link.kind == SongLink.Kind.Album) AndroidLibraryQuery.Album(id) else AndroidLibraryQuery.Playlist(id)
                val page = library.collectionForPlayback(query)
                val count = page.items.size.takeIf { page.itemsState == AndroidLibraryItemsState.Present }
                send(SongLink.collection(link.kind, link.title, id, count, link.artists, link.year, link.releaseGroupId, link.owner) ?: link)
            }
            Unit
        }
    }
}

@Composable
internal fun ShareSongItem(tag: String, song: SongLink?, artworkKey: String?, close: () -> Unit) {
    if (song == null) return
    val context = LocalContext.current
    val account = LocalAccountActions.current?.activeServerId
    val count = LocalShareCount.current
    PhoneMenuItem(
        text = { Text(stringResource(when (song.kind) {
            SongLink.Kind.Song -> R.string.share_song
            SongLink.Kind.Album -> R.string.share_album
            SongLink.Kind.Playlist -> R.string.share_playlist
        })) },
        leadingIcon = { Icon(DulcetIcons.Share, null) },
        onClick = {
            close()
            if (count == null) context.shareSong(song, account, artworkKey)
            else count(song) { context.shareSong(it, account, artworkKey) }
        },
        modifier = Modifier.testTag("$tag.share"),
    )
}

internal fun Context.shareSong(song: SongLink, account: String?, artworkKey: String?) {
    val names = song.owner?.let { listOf(it) } ?: song.artists
    val preview = if (names.isEmpty()) song.title
        else getString(R.string.song_share_title, song.title, ListFormatter.getInstance().format(names))
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, song.url(development = packageName.endsWith(".dev")))
        putExtra(Intent.EXTRA_TITLE, preview)
        putExtra(Intent.EXTRA_SUBJECT, preview)
        SystemArtworkProvider.previewUri(this@shareSong, account, artworkKey)?.let {
            clipData = ClipData.newRawUri(preview, it)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
    startActivity(Intent.createChooser(send, null))
}
