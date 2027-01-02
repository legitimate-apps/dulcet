package com.legitimateapps.dulcet

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import com.legitimateapps.dulcet.core.AndroidLibraryPlayability
import com.legitimateapps.dulcet.core.AndroidLibrarySearchRow
import com.legitimateapps.dulcet.core.AndroidLibrarySearchScope
import com.legitimateapps.dulcet.core.SearchResultItem
import com.legitimateapps.dulcet.core.SearchResultType
import com.legitimateapps.dulcet.library.LibraryConnectionState
import com.legitimateapps.dulcet.library.LibrarySession
import com.legitimateapps.dulcet.library.hostInForeground
import com.legitimateapps.dulcet.search.SearchAccount
import com.legitimateapps.dulcet.search.SearchHostDependencies
import com.legitimateapps.dulcet.shared.R as SharedR
import java.text.Normalizer
import kotlin.math.abs

/** A separate search leaves the person's search field, results and history alone. */
@Composable
internal fun OpenSongLink(link: SongLink, account: SearchAccount, dependencies: SearchHostDependencies,
                          library: LibrarySession, close: () -> Unit, show: (album: String, track: String) -> Unit) {
    val context = LocalContext.current
    val foreground = hostInForeground()
    val search = remember(account, link) {
        dependencies.createPresenter(account, context, foreground).also {
            val title = link.title.replace(notes, "").ifBlank { link.title }
            it.updateQuery((listOf(title) + link.artists.take(1)).joinToString(" "))
        }
    }
    DisposableEffect(search) { onDispose(search::close) }
    val state by search.state.collectAsState()
    val connection by library.connection.collectAsState()
    val answered = state.scope != null && state.answered == state.query
    val online = state.scope == AndroidLibrarySearchScope.ServerAndDevice
    val finished = answered && !state.serverPending && (online || connection !in listOf(
        LibraryConnectionState.Saved, LibraryConnectionState.Unknown, LibraryConnectionState.Connecting))
    val found = remember(link, state, finished) { if (answered) link.choose(state.rows, finished) else null }
    found?.albumRawId?.let { album ->
        LaunchedEffect(found) { show(album, found.id.rawId) }
        return
    }
    val failed = finished && found == null && !online && state.scope != AndroidLibrarySearchScope.DeviceWhileServerPending
    DulcetDialog(
        title = found?.title ?: stringResource(when {
            !finished -> R.string.song_link_looking
            failed -> SharedR.string.library_server_unreachable
            else -> R.string.song_link_missing
        }),
        onDismiss = close,
        confirmLabel = stringResource(if (failed) SharedR.string.library_try_again else SharedR.string.library_rating_done),
        onConfirm = { if (failed) { library.retry(); search.refresh() } else close() },
        dismissLabel = if (failed) stringResource(R.string.cancel) else null,
    ) {
        val detail = if (found == null) link.title else (found.artistNames + listOfNotNull(found.albumTitle)).joinToString(" · ")
        if (detail.isNotEmpty()) Text(detail, maxLines = 3, overflow = TextOverflow.Ellipsis)
        if (failed) Text(stringResource(R.string.song_link_looks_again))
    }
}

// DulcetListenMatch ignores guest credits and remaster years, but keeps live, acoustic and remix.
private val notes = Regex("""\s*(?:[\(\[](?:feat\.?|ft\.?|featuring|with|(?:\d{4}\s+)?remaster(?:ed)?)\b[^\)\]]*[\)\]]|\s-\s(?:\d{4}\s+)?remaster(?:ed)?\b.*$)""", RegexOption.IGNORE_CASE)
private val marks = Regex("\\p{M}+")
private val separators = Regex("[^\\p{L}\\p{N}]+")

private fun plain(value: String): String {
    val folded = Normalizer.normalize(value.replace(notes, ""), Normalizer.Form.NFKD).lowercase().replace(marks, "")
    return folded.replace("&", " and ").replace("'", "").replace("’", "").replace("`", "")
        .replace(separators, " ").trim().ifEmpty { folded }
}

private fun SongLink.choose(rows: List<AndroidLibrarySearchRow>, finished: Boolean): SearchResultItem? {
    val name = plain(title)
    val credits = artists.map(::plain)
    val release = album?.let(::plain)
    val songs = rows.filter { row ->
        val song = row.item
        song.type == SearchResultType.Track && plain(song.title) == name && song.artistNames.let { names ->
            names.isEmpty() && credits.isEmpty() || names.any { plain(it) in credits }
        }
    }
    // Two different servers can give the same id to different songs.
    songs.firstOrNull { it.item.id.rawId == songId }?.let { return it.item }
    if (!finished) return null
    data class Match(val song: SearchResultItem, val offline: Boolean, val sameAlbum: Boolean, val gap: Double)
    return songs.mapNotNull { row ->
        val song = row.item
        val sameAlbum = release != null && release == plain(song.albumTitle.orEmpty())
        val duration = song.duration?.inWholeMilliseconds
        val gap = if (duration != null && seconds != null) abs(duration / 1000.0 - seconds)
            else if (sameAlbum) 4.0 else return@mapNotNull null
        if (gap > 4.0) return@mapNotNull null
        Match(song, row.playability == AndroidLibraryPlayability.UnavailableOffline, sameAlbum, gap)
    }.minWithOrNull(compareBy({ it.offline }, { !it.sameAlbum }, { it.gap }))?.song
}
