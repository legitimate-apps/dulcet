package com.legitimateapps.dulcet

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import com.legitimateapps.dulcet.core.AndroidLibraryCachedReason
import com.legitimateapps.dulcet.core.AndroidLibraryFreshness
import com.legitimateapps.dulcet.core.AndroidLibraryItem
import com.legitimateapps.dulcet.core.AndroidLibraryItemsState
import com.legitimateapps.dulcet.core.AndroidLibraryPublication
import com.legitimateapps.dulcet.core.AndroidLibraryPlayability
import com.legitimateapps.dulcet.core.AndroidLibrarySearchRow
import com.legitimateapps.dulcet.core.AndroidLibrarySearchScope
import com.legitimateapps.dulcet.core.SearchResultItem
import com.legitimateapps.dulcet.core.SearchResultType
import com.legitimateapps.dulcet.library.LibraryConnectionState
import com.legitimateapps.dulcet.library.LibrarySession
import com.legitimateapps.dulcet.library.hostInForeground
import com.legitimateapps.dulcet.library.playableTracks
import com.legitimateapps.dulcet.library.rememberSurface
import com.legitimateapps.dulcet.search.SearchAccount
import com.legitimateapps.dulcet.search.SearchHostDependencies
import com.legitimateapps.dulcet.shared.R as SharedR
import java.text.Normalizer
import kotlin.math.abs
import kotlinx.coroutines.delay

/** A separate search leaves the person's search field, results and history alone. */
@Composable
internal fun OpenSongLink(link: SongLink, account: SearchAccount, dependencies: SearchHostDependencies,
                          library: LibrarySession, actions: PhoneActions, close: () -> Unit, show: (page: String, track: String?) -> Unit) {
    val id = link.collectionId
    if (id != null) {
        val surface = rememberSurface(library, link) {
            if (link.kind == SongLink.Kind.Playlist) openPlaylist(id) else openAlbum(id)
        }
        val direct by surface.state.collectAsState()
        val current = direct
        if (current == null || current.pending()) return CollectionNotice(link, close, looking = true)
        val header = current.header
        if (link.kind == SongLink.Kind.Playlist) {
            if (current.freshness == AndroidLibraryFreshness.Live && current.itemsState == AndroidLibraryItemsState.Present &&
                header is AndroidLibraryItem.Playlist && !header.local && header.rawId == id && header.name == link.title) {
                LaunchedEffect(link) { show("playlist:$id", null) }
            } else CollectionNotice(link, close)
            return
        }
        if (current.freshness == AndroidLibraryFreshness.Live && header is AndroidLibraryItem.Album &&
            header.rawId == id && link.matches(header.title, listOfNotNull(header.artistName))) {
            return SharedAlbum(account, current, header, actions, close) { show("album:$id", null) }
        }
    }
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
    if (link.kind == SongLink.Kind.Album) {
        if (!finished) return CollectionNotice(link, close, looking = true)
        val albums = state.results.filter { item ->
            item.type == SearchResultType.Album && link.matches(item.title, item.credits.map { it.name })
        }
        val match = albums.firstOrNull { it.year == link.year } ?: albums.firstOrNull()
        if (match != null) {
            val albumId = match.id.rawId
            val surface = rememberSurface(library, albumId) { openAlbum(albumId) }
            val publication by surface.state.collectAsState()
            val current = publication
            if (current == null || current.pending()) return CollectionNotice(link, close, looking = true)
            val album = current.header as? AndroidLibraryItem.Album
            if (album != null && album.rawId == albumId && link.matches(album.title, listOfNotNull(album.artistName))) {
                return SharedAlbum(account, current, album, actions, close) { show("album:$albumId", null) }
            }
        }
        return MissingAlbum(link, library, state.query, close) { show("discoverAlbum:$it", null) }
    }
    val found = remember(link, state, finished) { if (answered) link.choose(state.rows, finished) else null }
    found?.albumRawId?.let { album ->
        LaunchedEffect(found) { show("album:$album", found.id.rawId) }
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

private fun AndroidLibraryPublication.pending(): Boolean =
    freshness == AndroidLibraryFreshness.Loading ||
        (freshness as? AndroidLibraryFreshness.Cached)?.reason == AndroidLibraryCachedReason.Revalidating ||
        (freshness == AndroidLibraryFreshness.Live && itemsState == AndroidLibraryItemsState.Loading)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SharedAlbum(account: SearchAccount, current: AndroidLibraryPublication, album: AndroidLibraryItem.Album,
                        actions: PhoneActions, close: () -> Unit, open: () -> Unit) {
    PhoneModalBottomSheet(onDismissRequest = close) {
        LibraryDetailHeader(
            title = album.title, subtitle = album.artistName,
            modifier = Modifier.verticalScroll(rememberScrollState()).padding(horizontal = DulcetSpacing.pageGutter),
            artwork = { Artwork(account, album.artworkKey, album.title, null, Modifier.detailHeroArt().clickable(onClick = open)) },
        ) {
            PlayShuffleButtons(
                onPlay = { actions.playAlbum(current, 0, false) },
                onShuffle = { actions.playAlbum(current, 0, true) },
                enabled = current.playableTracks(account.providerInstanceId).isNotEmpty(), tagPrefix = "album.link")
        }
    }
}

@Composable
private fun MissingAlbum(link: SongLink, library: LibrarySession, query: String, close: () -> Unit, open: (String) -> Unit) {
    val session = library.discoverWishlist
    val publication by session.publication.collectAsState()
    val access = publication?.access
    if (access == null || !access.discoverAvailable || !access.canSearch) return CollectionNotice(link, close)
    val id = link.releaseGroupId ?: run {
        val earlier = remember(session, query) { session.publication.value?.query }
        DisposableEffect(session, query) { onDispose { if (earlier != null) session.setQuery(earlier) } }
        val missing = rememberSearchMissing(PhoneSearchElsewhere(session, {}, open), query)
        var expired by remember(session, query) { mutableStateOf(false) }
        LaunchedEffect(session, query) { delay(30_000); expired = true }
        if (missing?.settled != true) return CollectionNotice(link, close, looking = !expired)
        missing.items.firstOrNull { it.kind == "album" && link.matches(it.title, listOfNotNull(it.artist)) }?.target?.mbid
    }
    if (id == null) CollectionNotice(link, close)
    else LaunchedEffect(id) { open(id) }
}

@Composable
private fun CollectionNotice(link: SongLink, close: () -> Unit, looking: Boolean = false) {
    val message = when {
        looking -> R.string.collection_link_looking
        link.kind == SongLink.Kind.Album -> R.string.album_link_missing
        else -> R.string.playlist_link_missing
    }
    DulcetDialog(title = stringResource(message), onDismiss = close,
        confirmLabel = stringResource(SharedR.string.library_rating_done), onConfirm = close) {
        Text(link.title, maxLines = 3, overflow = TextOverflow.Ellipsis)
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

private fun SongLink.matches(name: String, names: List<String>): Boolean {
    if (plain(name) != plain(title)) return false
    val credits = artists.map(::plain)
    return names.isEmpty() && credits.isEmpty() || names.any { plain(it) in credits }
}

private fun SongLink.choose(rows: List<AndroidLibrarySearchRow>, finished: Boolean): SearchResultItem? {
    val release = album?.let(::plain)
    val songs = rows.filter { row ->
        val song = row.item
        song.type == SearchResultType.Track && matches(song.title, song.artistNames)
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
