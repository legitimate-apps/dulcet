package com.legitimateapps.dulcet

import android.text.format.DateFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.legitimateapps.dulcet.shared.R as SharedR
import com.legitimateapps.dulcet.core.AndroidLibraryItem
import com.legitimateapps.dulcet.core.AndroidLibraryPlayability
import com.legitimateapps.dulcet.core.AndroidLibraryPublication
import com.legitimateapps.dulcet.core.AndroidQueueSource
import com.legitimateapps.dulcet.downloads.AccountDownloadRequests
import com.legitimateapps.dulcet.downloads.rememberDownloadStatuses
import com.legitimateapps.dulcet.library.LibrarySession
import com.legitimateapps.dulcet.library.MyLibrarySession
import com.legitimateapps.dulcet.library.OutsideAlbum
import com.legitimateapps.dulcet.library.OutsideSong
import com.legitimateapps.dulcet.library.libraryResources
import com.legitimateapps.dulcet.library.rememberSurface
import com.legitimateapps.dulcet.library.toTrack
import androidx.compose.ui.platform.LocalContext
import com.legitimateapps.dulcet.core.DiscoverAlbum
import com.legitimateapps.dulcet.core.DiscoverArtist
import com.legitimateapps.dulcet.core.DiscoverFailure
import com.legitimateapps.dulcet.core.DiscoverItem
import com.legitimateapps.dulcet.core.DiscoverLibraryRef
import com.legitimateapps.dulcet.core.DiscoverOperation
import com.legitimateapps.dulcet.core.DiscoverPage
import com.legitimateapps.dulcet.core.DiscoverResult
import com.legitimateapps.dulcet.core.WishFilter
import com.legitimateapps.dulcet.core.WishRow
import com.legitimateapps.dulcet.core.WishSource
import com.legitimateapps.dulcet.library.DiscoverWishlistSession
import com.legitimateapps.dulcet.ui.DulcetIcons
import com.legitimateapps.dulcet.ui.ArtworkEntity

/** A metadata operation belongs to one page and selection, independent of durable wish mutations. */
private class DiscoverPageLifetime {
    var active = true
    private val operations = mutableListOf<DiscoverOperation>()
    fun own(operation: DiscoverOperation) { if (active) operations += operation else operation.cancel() }
    fun close() { active = false; operations.forEach(DiscoverOperation::cancel); operations.clear() }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PhoneDiscoverArtist(
    session: DiscoverWishlistSession,
    mbid: String,
    openLibrary: (DiscoverLibraryRef) -> Unit,
    openAlbum: (String) -> Unit,
    back: () -> Unit,
) {
    LaunchedEffect(session) { session.refreshWishlist(WishFilter()) }
    val outsideHost = LocalOutsidePlayback.current
    LaunchedEffect(outsideHost?.services) { outsideHost?.services?.opened() }
    var artist by remember(session, mbid) { mutableStateOf<DiscoverArtist?>(null) }
    var error by remember(session, mbid) { mutableStateOf<DiscoverFailure?>(null) }
    var actionError by remember(session, mbid) { mutableStateOf<DiscoverFailure?>(null) }
    var loading by remember(session, mbid) { mutableStateOf(true) }
    var loadingMore by remember(session, mbid) { mutableStateOf(false) }
    var refresh by remember(session, mbid) { mutableStateOf(0) }
    var more by remember(session, mbid) { mutableStateOf<(() -> Unit)?>(null) }
    DisposableEffect(session, mbid, refresh) {
        val lifetime = DiscoverPageLifetime()
        loading = true; error = null; loadingMore = false
        lifetime.own(session.artist(mbid) { result -> if (lifetime.active) {
            loading = false
            when (result) {
                is DiscoverResult.Value -> artist = result.value
                is DiscoverResult.Failed -> error = result.error
            }
        } })
        more = load@{
            val cursor = artist?.albums?.nextCursor ?: return@load
            if (loading || loadingMore) return@load
            loadingMore = true; error = null
            lifetime.own(session.artistAlbums(mbid, cursor) { result -> if (lifetime.active) {
                loadingMore = false
                when (result) {
                    is DiscoverResult.Value -> artist = artist?.let { it.copy(albums = appendPage(it.albums, result.value)) }
                    is DiscoverResult.Failed -> error = result.error
                }
            } })
        }
        onDispose { lifetime.close(); more = null }
    }
    val grid = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
    val scrollBehavior = rememberPositionTintedBar { grid.firstVisibleItemIndex > 0 || grid.firstVisibleItemScrollOffset > 0 }
    Column(Modifier.fillMaxSize().testTag("discover.artist.surface")) {
        // The hero names the artist at rest; the bar takes the name over once the hero has left.
        DiscoverMetadataBar(artist?.item?.title?.let { if (grid.firstVisibleItemIndex > 0) it else "" }
            ?: stringResource(R.string.discover_pages_artist), back, scrollBehavior) {
            artist?.item?.let { DiscoverRejectMenu(session, it) { actionError = it } }
        }
        LazyVerticalGrid(GridCells.Adaptive(DulcetSizes.gridMinCell), Modifier.weight(1f).fillMaxWidth().testTag("discover.artist.list"), state = grid,
            contentPadding = PaddingValues(DulcetSpacing.pageGutter),
            horizontalArrangement = Arrangement.spacedBy(DulcetSpacing.cardGap)) {
            // Always composed, empty until the page loads: the list keeps its first item in place, so a
            // header that arrived ahead of it would open scrolled out of view.
            item("artist", span = { GridItemSpan(maxLineSpan) }) {
                Column {
                    val failure = error ?: actionError
                    if (artist?.albums?.age?.isSaved() == true || failure != null) {
                        Box(Modifier.padding(bottom = DulcetSpacing.l)) {
                            DiscoverPageNotices(artist?.albums, failure) { refresh++ }
                        }
                    }
                    artist?.item?.let { header ->
                        val albumCount = artist?.albums?.items?.size ?: 0
                        DiscoverDetailHeader(
                            session = session,
                            item = header,
                            source = WishSource("artist", mbid),
                            headerTag = "discover.artist.header",
                            metadata = pluralStringResource(R.plurals.library_album_count, albumCount, albumCount),
                            artwork = {
                                DiscoverArtwork(session, header.artworkId, header.title, null, Modifier.detailHeroArt(),
                                    entity = ArtworkEntity.Artist, loadTag = "discover.artist.artwork")
                            },
                            openLibrary = openLibrary,
                        )
                        DiscoverLinks(header.links)
                    }
                }
            }
            if (loading && artist == null) item("loading", span = { GridItemSpan(maxLineSpan) }) {
                DiscoverLoadingRows("discover.artist.loading")
            }
            if (artist != null) item("albums-title", span = { GridItemSpan(maxLineSpan) }) {
                DulcetSectionHeader(stringResource(R.string.discover_pages_albums), Modifier.bleedKeyline(), role = SectionRole.Detail)
            }
            itemsIndexed(artist?.albums?.items.orEmpty(), key = { index, item -> "album:$index:${item.id}" }) { index, item ->
                Box(Modifier.padding(bottom = DulcetSpacing.cardGap)) {
                    DiscoverAlbumCard(session, item, index, WishSource("artist", mbid), openLibrary, openAlbum, omitArtist = true)
                }
            }
            if (artist?.albums?.nextCursor != null) item("more", span = { GridItemSpan(maxLineSpan) }) {
                TextButton(onClick = { more?.invoke() }, enabled = !loading && !loadingMore,
                    modifier = Modifier.testTag("discover.artist.more")) {
                    Text(stringResource(if (loadingMore) R.string.discover_pages_loading else R.string.discover_pages_more_albums))
                }
            }
            item("credit", span = { GridItemSpan(maxLineSpan) }) { DiscoverCredit() }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun PhoneDiscoverAlbum(
    session: DiscoverWishlistSession,
    mbid: String,
    openLibrary: (DiscoverLibraryRef) -> Unit,
    back: () -> Unit,
    playLibrary: ((DiscoverLibraryRef, Boolean) -> Unit)? = null,
    openArtist: ((String) -> Unit)? = null,
    library: PhoneAlbumLibrary? = null,
) {
    LaunchedEffect(session) { session.refreshWishlist(WishFilter()) }
    var album by remember(session, mbid) { mutableStateOf<DiscoverAlbum?>(null) }
    var requestedRelease by remember(session, mbid) { mutableStateOf<String?>(null) }
    var error by remember(session, mbid) { mutableStateOf<DiscoverFailure?>(null) }
    var actionError by remember(session, mbid) { mutableStateOf<DiscoverFailure?>(null) }
    var loading by remember(session, mbid) { mutableStateOf(true) }
    var loadingMore by remember(session, mbid) { mutableStateOf(false) }
    var refresh by remember(session, mbid) { mutableStateOf(0) }
    var more by remember(session, mbid) { mutableStateOf<(() -> Unit)?>(null) }
    // Keep the header and editions while switching; tracks belong only to the selected release.
    LaunchedEffect(album?.selectedReleaseId, album?.editions, requestedRelease) {
        if (requestedRelease == null && album != null && album?.selectedReleaseId == null)
            requestedRelease = album?.editions?.firstOrNull()?.releaseId
    }
    val selectedRelease = requestedRelease ?: album?.selectedReleaseId
    val selectedAlbum = album?.takeIf { it.selectedReleaseId == selectedRelease }
    var editionsOpen by remember(mbid) { mutableStateOf(false) }
    DisposableEffect(session, mbid, requestedRelease, refresh) {
        val lifetime = DiscoverPageLifetime()
        loading = true; error = null; loadingMore = false
        lifetime.own(session.album(mbid, requestedRelease) { result -> if (lifetime.active) {
            loading = false
            when (result) {
                is DiscoverResult.Value -> album = result.value.let { value ->
                    if (value.selectedReleaseId == null && requestedRelease != null) value.copy(selectedReleaseId = requestedRelease) else value
                }
                is DiscoverResult.Failed -> error = result.error
            }
        } })
        more = load@{
            val current = album ?: return@load
            val release = current.selectedReleaseId ?: return@load
            if (requestedRelease != null && release != requestedRelease) return@load
            val cursor = current.tracks.nextCursor ?: return@load
            if (loading || loadingMore) return@load
            loadingMore = true; error = null
            lifetime.own(session.albumTracks(mbid, release, cursor) { result -> if (lifetime.active) {
                loadingMore = false
                when (result) {
                    is DiscoverResult.Value -> album = album?.takeIf { it.selectedReleaseId == release }
                        ?.let { it.copy(tracks = appendPage(it.tracks, result.value)) }
                    is DiscoverResult.Failed -> error = result.error
                }
            } })
        }
        onDispose { lifetime.close(); more = null }
    }
    val publication by session.publication.collectAsState()
    LaunchedEffect(selectedAlbum?.tracks?.nextCursor, loading) { if (selectedAlbum?.tracks?.nextCursor != null) more?.invoke() }
    // What was asked for here can arrive while the page is open.
    val asked = publication?.wishes.orEmpty().filter { row -> album?.let { page -> row.isFor(page.item.target) || page.tracks.items.any { row.isFor(it.target) } } == true }
    val waiting = asked.any(WishRow::isWaiting)
    LaunchedEffect(session, waiting) { while (waiting) { delay(30_000); session.refreshWishlist(WishFilter()) } }
    val arrived = asked.count { it.wish?.state == "fulfilled" }
    var seen by remember(session, mbid) { mutableStateOf<Int?>(null) }
    LaunchedEffect(arrived, album != null) { if (album != null) { if (seen.let { it != null && it < arrived }) refresh++; seen = arrived } }
    // The songs that are here have the rows of their own album's page.
    val held = album?.item?.let { page -> page.libraryRefs(publication?.wishes?.firstOrNull { it.isFor(page.target) }) }?.firstOrNull { it.type == "album" }
    val own = if (library != null && held != null) library.album(held.id) else null
    var note by remember(mbid) { mutableStateOf<String?>(null) }
    val downloadedOnly = publication?.connection == "offline" || error?.code in setOf("unauthorized", "offline")
    val outside = rememberOutsidePlayback(enabled = !downloadedOnly)
    val context = LocalContext.current
    var stillOnPage by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { stillOnPage = false } }
    val selectedEdition = album?.editions?.firstOrNull { it.releaseId == selectedRelease }
    val songCount = selectedEdition?.trackCount ?: selectedAlbum?.tracks?.takeIf { it.nextCursor == null }?.items?.size
    val albumTracks = selectedAlbum?.tracks?.items.orEmpty()
    val lacking = if (outside != null && selectedAlbum != null) {
        albumTracks.filter { song ->
            val wish = asked.firstOrNull { it.isFor(song.target) }
            song.libraryRefs(wish).isEmpty()
        }
    } else emptyList()
    val lackingIds = remember(lacking) { lacking.map { it.id } }
    val serviceTurn = outside?.state?.turn ?: 0L
    val askedIds = remember(selectedAlbum?.item?.id, selectedRelease, outside != null, serviceTurn) { mutableSetOf<String>() }
    LaunchedEffect(outside?.songs, selectedAlbum?.item?.id, selectedRelease, lackingIds, serviceTurn) {
        val currentAlbum = selectedAlbum ?: return@LaunchedEffect
        if (outside == null || lacking.isEmpty()) return@LaunchedEffect
        val fresh = lacking.filter { askedIds.add(it.id) }
        if (fresh.isEmpty()) return@LaunchedEffect
        outside.songs.findAlbum(lacking, currentAlbum.item, songCount, askAgain = fresh)
    }
    val songsPlaying: Int? = if (outside != null && selectedAlbum != null && albumTracks.any { outside.track(it) != null }) {
        albumTracks.count { song ->
            val wish = asked.firstOrNull { it.isFor(song.target) }
            song.libraryRefs(wish).isNotEmpty() || outside.track(song) != null
        }
    } else null
    val albumWaiting = album?.item?.let { header -> asked.firstOrNull { it.isFor(header.target) }?.isWaiting() == true } == true
    fun playAll(from: DiscoverItem? = null, shuffle: Boolean = false) {
        val active = outside ?: return
        val currentAlbum = selectedAlbum ?: return
        val ownHeader = own?.header as? AndroidLibraryItem.Album
        val ownTracks = own?.items.orEmpty()
            .filterIsInstance<AndroidLibraryItem.Track>()
            .filter { it.playability != AndroidLibraryPlayability.UnavailableOffline }
            .mapNotNull { t -> t.toTrack(active.provider, ownHeader)?.let { t.rawId to it } }
            .toMap()
        val outsideSongs = albumTracks.map { song ->
            val wish = asked.firstOrNull { it.isFor(song.target) }
            val ref = song.libraryRefs(wish).firstOrNull { it.providerInstanceId == active.provider && it.type == "song" }
            OutsideSong(song, ref = ref, track = ref?.let { ownTracks[it.id] })
        }
        val startIndex = from?.let { target -> albumTracks.indexOfFirst { it.id == target.id }.coerceAtLeast(0) } ?: 0
        val source = if (held != null) AndroidQueueSource.Album else AndroidQueueSource.Library
        active.songs.play(
            songs = outsideSongs,
            playback = active.playback,
            start = startIndex,
            album = OutsideAlbum(currentAlbum.item, songCount),
            shuffle = shuffle,
            source = source,
            sourceRawId = held?.id,
            name = currentAlbum.item.title,
            otherwise = from?.let { tapped -> { if (stillOnPage) active.showNotice(context.getString(SharedR.string.discover_not_streamed, tapped.title)) } },
            onNothingPlayable = { if (stillOnPage) active.showNotice(context.getString(SharedR.string.library_nothing_playable)) },
        )
    }
    val playScope = rememberCoroutineScope()
    val currentSelectedAlbum by rememberUpdatedState(selectedAlbum)
    val currentLoading by rememberUpdatedState(loading)
    val currentLacking by rememberUpdatedState(lacking)
    val currentHeld by rememberUpdatedState(held)
    val currentDownloadedOnly by rememberUpdatedState(downloadedOnly)
    val currentPlayLibrary by rememberUpdatedState(playLibrary)
    val currentPlayAll by rememberUpdatedState<(DiscoverItem?, Boolean) -> Unit>({ from, shuffle -> playAll(from, shuffle) })
    fun playAlbum(shuffle: Boolean) {
        val active = outside ?: return
        fun start() {
            if (currentLacking.isNotEmpty()) currentPlayAll(null, shuffle)
            else currentHeld?.let { ref -> currentPlayLibrary?.invoke(ref, currentDownloadedOnly) }
        }
        if (currentSelectedAlbum != null || !currentLoading) { start(); return }
        val choice = active.playback.noteChoice()
        val initialController = active.playback.boundController
        val initialEpoch = initialController?.queueEpoch?.value
        val began = android.os.SystemClock.elapsedRealtime()
        playScope.launch {
            while (currentSelectedAlbum == null && currentLoading && active.playback.choices == choice &&
                (initialEpoch == null || initialController.queueEpoch.value == initialEpoch) &&
                android.os.SystemClock.elapsedRealtime() - began < 5_000L) {
                delay(100L)
            }
            if (active.playback.choices == choice && (initialEpoch == null || initialController.queueEpoch.value == initialEpoch)) start()
        }
    }
    val tracks = androidx.compose.foundation.lazy.rememberLazyListState()
    val scrollBehavior = rememberPositionTintedBar { tracks.firstVisibleItemIndex > 0 || tracks.firstVisibleItemScrollOffset > 0 }
    Column(Modifier.fillMaxSize().testTag("discover.album.surface")) {
        DiscoverMetadataBar(album?.item?.title?.let { if (tracks.firstVisibleItemIndex > 0) it else "" }
            ?: stringResource(R.string.discover_pages_album), back, scrollBehavior) {
            album?.item?.let { DiscoverRejectMenu(session, it) { actionError = it } }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("discover.album.list"), state = tracks,
            contentPadding = PaddingValues(DulcetSpacing.pageGutter)) {
            // Always composed, empty until the page loads: the list keeps its first item in place, so a
            // header that arrived ahead of it would open scrolled out of view.
            item("album") {
                Column {
                    val failure = error ?: actionError
                    if (selectedAlbum?.tracks?.age?.isSaved() == true || failure != null) {
                        Box(Modifier.padding(bottom = DulcetSpacing.l)) {
                            DiscoverPageNotices(selectedAlbum?.tracks, failure) { refresh++ }
                        }
                    }
                    album?.item?.let { header ->
                        val total = songCount ?: albumTracks.size.takeIf { songsPlaying != null && it > 0 }
                        val countLine = when {
                            songsPlaying != null && total != null && songsPlaying < total ->
                                stringResource(R.string.discover_songs_here, songsPlaying, pluralStringResource(R.plurals.album_song_count, total, total)).replace(" ", "\u00a0")
                            songsPlaying != null && total != null ->
                                pluralStringResource(R.plurals.discover_pages_track_count, total, total).replace(" ", "\u00a0")
                            else ->
                                header.availability.songsHere().takeIf { !header.isWholeAlbum(asked) }
                                    ?: total?.let { pluralStringResource(R.plurals.discover_pages_track_count, it, it).replace(" ", "\u00a0") }
                        }
                        DiscoverDetailHeader(
                            session = session,
                            item = header,
                            source = WishSource("album", mbid),
                            headerTag = "discover.album.header",
                            metadata = listOfNotNull(displayReleaseYear(header.year, header.releaseDate), countLine).metadataLine(),
                            artwork = {
                                DiscoverArtwork(session, header.artworkId, header.title, null,
                                    Modifier.detailHeroArt(),
                                    entity = ArtworkEntity.Album, loadTag = "discover.album.artwork")
                            },
                            openLibrary = openLibrary,
                            playLibrary = playLibrary?.let { play -> { ref -> play(ref, downloadedOnly) } },
                            openArtist = openArtist,
                            hideAvailability = songsPlaying != null,
                            playAlbumAll = if (outside != null && (lacking.isNotEmpty() || (selectedAlbum == null && loading))) ({ shuffle -> playAlbum(shuffle) }) else null,
                        )
                    }
                }
            }
            if (album?.editions.orEmpty().size > 1) item("editions") {
                Column {
                    DulcetSectionHeader(stringResource(R.string.discover_pages_edition), Modifier.bleedKeyline(), role = SectionRole.Detail)
                    if (album?.editions.orEmpty().size > 3) androidx.compose.foundation.layout.Box {
                        val selectedIndex = album?.editions.orEmpty().indexOfFirst { it.releaseId == selectedRelease }.coerceAtLeast(0)
                        androidx.compose.material3.OutlinedButton({ editionsOpen = true }, Modifier.fillMaxWidth().testTag("discover.album.editions")) {
                            Text(displayReleaseDate(album?.editions?.getOrNull(selectedIndex)?.releaseDate)
                                ?: stringResource(R.string.discover_pages_edition_number, selectedIndex + 1), Modifier.weight(1f))
                            Icon(DulcetIcons.ExpandMore, null)
                        }
                        androidx.compose.material3.DropdownMenu(editionsOpen, { editionsOpen = false }) {
                            album?.editions.orEmpty().forEachIndexed { index, edition ->
                                PhoneMenuItem(
                                    text = { Text(listOfNotNull(displayReleaseDate(edition.releaseDate)?.let(::discoverEditionDate), edition.trackCount?.let {
                                        pluralStringResource(R.plurals.discover_pages_track_count, it, it) }).metadataLine()
                                        .ifBlank { stringResource(R.string.discover_pages_edition_number, index + 1) }) },
                                    leadingIcon = { if (edition.releaseId == selectedRelease) Icon(DulcetIcons.Check, null) },
                                    onClick = { editionsOpen = false; if (edition.releaseId != selectedRelease) requestedRelease = edition.releaseId },
                                    modifier = Modifier.testTag("discover.album.edition.$index"))
                            }
                        }
                    } else FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(DulcetSpacing.s),
                        verticalArrangement = Arrangement.spacedBy(DulcetSpacing.s),
                    ) {
                        album?.editions.orEmpty().forEachIndexed { index, edition ->
                            FilterChip(selected = edition.releaseId == selectedRelease,
                                onClick = { if (edition.releaseId != selectedRelease) requestedRelease = edition.releaseId },
                                modifier = Modifier.testTag("discover.album.edition.$index"),
                                leadingIcon = { if (edition.releaseId == selectedRelease) Icon(DulcetIcons.Check, null) },
                                label = { Text(listOfNotNull(displayReleaseDate(edition.releaseDate)?.let(::discoverEditionDate),
                                    edition.trackCount?.let { pluralStringResource(R.plurals.discover_pages_track_count, it, it) })
                                    .metadataLine().ifBlank { stringResource(R.string.discover_pages_edition_number, index + 1) },
                                    maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) })
                        }
                    }
                }
            }
            note?.let { item("note") { Text(it, color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant) } }
            if (loading) item("loading") { DiscoverLoadingRows("discover.album.loading") }
            if (!loading && error == null && selectedAlbum != null && selectedAlbum.tracks.items.isEmpty() && selectedAlbum.tracks.nextCursor == null) {
                item("tracks-empty") {
                    Text(stringResource(R.string.discover_pages_no_tracks),
                        Modifier.fillMaxWidth().testTag("discover.album.tracks.empty"),
                        style = androidx.compose.material3.MaterialTheme.typography.bodyMedium,
                        color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            itemsIndexed(selectedAlbum?.tracks?.items.orEmpty(), key = { index, item -> "track:$index:${item.id}" }) { index, item ->
                val wish = asked.firstOrNull { it.isFor(item.target) }
                val position = item.libraryRefs(wish).firstOrNull()?.let { ref -> own?.items?.indexOfFirst { it.rawId == ref.id } } ?: -1
                val track = own?.items?.getOrNull(position) as? AndroidLibraryItem.Track
                if (library != null && own != null && track != null) Box(Modifier.bleedKeyline()) {
                    library.Song(own, position, track,
                        onClickOverride = if (outside != null && lacking.isNotEmpty()) ({ playAll(item, false) }) else null) { note = it }
                } else DiscoverTrackRow(
                    session = session,
                    item = item,
                    index = index,
                    source = WishSource("album", mbid),
                    openLibrary = openLibrary,
                    canStream = outside != null,
                    streamed = outside?.track(item),
                    playing = outside != null && outside.isPlaying(item),
                    looking = outside != null && outside.isLooking(item),
                    albumWaiting = albumWaiting,
                    onPlay = if (outside != null) ({ playAll(item, false) }) else null,
                    onQueue = outside?.host?.queueTrack?.let { queue ->
                        val source = if (held != null) AndroidQueueSource.Album else AndroidQueueSource.Library
                        val albumName = selectedAlbum?.item?.title.orEmpty()
                        ({ serviceTrack, insertion -> queue(serviceTrack, insertion, source, albumName, held?.id) })
                    },
                )
            }
            // The rest of a long album comes by itself; the button is left for when that failed.
            if (selectedAlbum?.tracks?.nextCursor != null && error != null) item("more") {
                TextButton(onClick = { more?.invoke() }, enabled = !loading && !loadingMore,
                    modifier = Modifier.testTag("discover.album.more")) {
                    Text(stringResource(if (loadingMore) R.string.discover_pages_loading else R.string.discover_pages_more_tracks))
                }
            }
            item("credit") { DiscoverCredit() }
        }
    }
}

/** What an album page needs of the library for the songs that are in it. */
@androidx.compose.runtime.Stable
internal class PhoneAlbumLibrary(private val session: LibrarySession, private val actions: PhoneActions, private val playingRawId: String?,
    private val myLibrary: MyLibrarySession?) {
    @Composable
    fun album(rawId: String): AndroidLibraryPublication? = rememberSurface(session, "album:$rawId") { openAlbum(rawId) }.state.collectAsState().value

    @Composable
    fun Song(album: AndroidLibraryPublication, position: Int, track: AndroidLibraryItem.Track, onClickOverride: (() -> Unit)? = null, say: (String?) -> Unit) {
        val context = LocalContext.current
        val requests = remember(context) { AccountDownloadRequests.of(context) }
        val resources = libraryResources()
        AlbumTrackRow(session, album, position, track, playingRawId, actions, rememberDownloadStatuses(requests), requests, myLibrary,
            onUnavailable = { say(resources.getString(SharedR.string.library_plays_on_reconnect)) }, onClickOverride = onClickOverride) { say(null) }
    }
}

/** The cursor can overlap its predecessor; preserve order and distinct edition slots. */
private fun appendPage(previous: DiscoverPage, next: DiscoverPage): DiscoverPage = next.copy(
    items = (previous.items + next.items).distinctBy { Triple(it.id, it.disc, it.position) },
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DiscoverMetadataBar(title: String, back: () -> Unit, scrollBehavior: TopAppBarScrollBehavior, actions: @Composable RowScope.() -> Unit = {}) {
    TopAppBar(title = { DetailBarTitleText(title, androidx.compose.material3.LocalTextStyle.current, maxLines = 1) },
        expandedHeight = detailAppBarHeight(collapsed = false, title = title, alwaysShowTitle = true), scrollBehavior = scrollBehavior, navigationIcon = {
        IconButton(onClick = back, modifier = Modifier.testTag("discover.back")) {
            Icon(DulcetIcons.ArrowBack, contentDescription = stringResource(R.string.discover_pages_back))
        }
    }, actions = actions)
}

/** An edition's date as a person reads it. MusicBrainz gives a year, a month or a day; anything else stays as it came. */
internal fun discoverEditionDate(iso: String, locale: Locale = Locale.getDefault()): String {
    val parts = Regex("""(\d{4})(?:-(\d{2}))?(?:-(\d{2}))?""").matchEntire(iso)?.groupValues ?: return iso
    val month = parts[2].toIntOrNull()
    val day = parts[3].toIntOrNull()
    if (month != null && month !in 1..12 || day != null && day !in 1..31) return iso
    val utc = TimeZone.getTimeZone("UTC")
    val calendar = Calendar.getInstance(utc).apply { clear(); set(parts[1].toInt(), (month ?: 1) - 1, day ?: 1) }
    val skeleton = if (day != null) "yMMMd" else if (month != null) "yMMM" else "y"
    return SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, skeleton), locale).apply { timeZone = utc }.format(calendar.time)
}
