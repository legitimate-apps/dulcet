package com.legitimateapps.dulcet

import com.legitimateapps.dulcet.library.toTrack
import com.legitimateapps.dulcet.library.trackDisplayTitle
import com.legitimateapps.dulcet.library.canBeQueued
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import com.legitimateapps.dulcet.downloads.LocalCanDownload
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import com.legitimateapps.dulcet.library.LibraryConnectionState
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.legitimateapps.dulcet.core.AndroidAlbumListType
import com.legitimateapps.dulcet.library.CatalogIndex
import com.legitimateapps.dulcet.library.rememberLibraryCategory
import com.legitimateapps.dulcet.library.AlbumSort
import com.legitimateapps.dulcet.library.rememberAlbumSort
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import com.legitimateapps.dulcet.core.AndroidDownloadStatus
import com.legitimateapps.dulcet.downloads.AccountDownloadRequests
import com.legitimateapps.dulcet.downloads.AlbumDownloads
import com.legitimateapps.dulcet.downloads.DownloadRequests
import com.legitimateapps.dulcet.downloads.albumDownloadLine
import com.legitimateapps.dulcet.downloads.downloadItem
import com.legitimateapps.dulcet.downloads.downloadLine
import com.legitimateapps.dulcet.downloads.rememberDownloadStatuses
import com.legitimateapps.dulcet.core.AndroidLibraryEntity
import com.legitimateapps.dulcet.core.AndroidLibraryEntityKind
import com.legitimateapps.dulcet.core.AndroidLibraryCachedReason
import com.legitimateapps.dulcet.core.AndroidLibraryFreshness
import com.legitimateapps.dulcet.core.AndroidLibraryItem
import com.legitimateapps.dulcet.core.DomainError
import com.legitimateapps.dulcet.core.AndroidLibraryItemsState
import com.legitimateapps.dulcet.core.AndroidLibraryPlayability
import com.legitimateapps.dulcet.core.AndroidLibraryPublication
import com.legitimateapps.dulcet.core.AndroidLibraryUnavailableReason
import com.legitimateapps.dulcet.core.AndroidQueueInsertion
import com.legitimateapps.dulcet.core.AndroidPlayingSource
import com.legitimateapps.dulcet.core.AndroidQueueSource
import com.legitimateapps.dulcet.library.ArtistPlayResult
import com.legitimateapps.dulcet.library.LibraryHomeRowSurface
import com.legitimateapps.dulcet.library.LibraryObservation
import com.legitimateapps.dulcet.library.LibraryCategories
import com.legitimateapps.dulcet.library.LibrarySession
import com.legitimateapps.dulcet.library.LibrarySubject
import com.legitimateapps.dulcet.library.LibrarySurface
import com.legitimateapps.dulcet.library.hasConnectionNotice
import com.legitimateapps.dulcet.library.MyLibraryMembership
import com.legitimateapps.dulcet.library.MyLibrarySession
import com.legitimateapps.dulcet.library.membershipOf
import com.legitimateapps.dulcet.library.toggleMembership
import com.legitimateapps.dulcet.library.connectionLine
import com.legitimateapps.dulcet.library.growsAtEnd
import com.legitimateapps.dulcet.library.discardedChangesLine
import com.legitimateapps.dulcet.library.displayTitle
import com.legitimateapps.dulcet.library.favouriteTarget
import com.legitimateapps.dulcet.library.isFavourite
import com.legitimateapps.dulcet.library.keptOnOneLine
import com.legitimateapps.dulcet.library.rememberOutcomeLines
import com.legitimateapps.dulcet.library.rememberStatedConnection
import com.legitimateapps.dulcet.library.ageWords
import com.legitimateapps.dulcet.library.artistAlbumCount
import com.legitimateapps.dulcet.library.savedAccountLine
import com.legitimateapps.dulcet.library.freshnessLine
import com.legitimateapps.dulcet.library.libraryResources
import com.legitimateapps.dulcet.library.offersRetry
import com.legitimateapps.dulcet.library.playableTracks
import com.legitimateapps.dulcet.library.rememberHomeRows
import com.legitimateapps.dulcet.library.rememberSurface
import com.legitimateapps.dulcet.library.titleResource
import com.legitimateapps.dulcet.library.unavailableLine
import com.legitimateapps.dulcet.search.SearchAccount
import com.legitimateapps.dulcet.shared.R as SharedR
import com.legitimateapps.dulcet.ui.LocalPlayingPage
import com.legitimateapps.dulcet.ui.DulcetIcons
import com.legitimateapps.dulcet.ui.RatingStars
import com.legitimateapps.dulcet.ui.rememberArtwork
import com.legitimateapps.dulcet.ui.ArtworkEntity

/*
 * The phone's library over the reader (spec §16.14). Every screen opens the windows it shows while it
 * is composed and closes them when it goes, so the reader's "visible screen" is what is on screen.
 * Freshness, coverage, playability and a pending favourite arrive in the core's publications; this
 * file draws them with the shared words in `LibraryCopy.kt`, the same words the TV app uses.
 */

/** The library's views, in the Apple shells' section order where both have one. */
private enum class LibraryView { Home, Albums, Artists, Songs, Downloaded, Genres, Favourites, Playlists }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LibraryHome(
    account: SearchAccount,
    session: LibrarySession,
    actions: PhoneActions,
    playingRawId: String? = null,
    wishlist: (@Composable () -> Unit)? = null,
) {
    var route by rememberSaveable { mutableStateOf<String?>(null) }
    val navigation = if (actions.openRoute !== NoPhoneRoute) actions else actions.copy(openRoute = { route = it }, back = { route = null })
    androidx.activity.compose.BackHandler(route != null) { route = null }
    route?.let {
        LibraryRoutePage(it, account, session, navigation, playingRawId, null)
        return
    }
    val observation by session.observation.collectAsState()
    val hasPins = session.depth.collectAsState().value?.pinCount.let { it != null && it > 0 }
    val rows = rememberHomeRows(session)
    val list = rememberLazyListState()
    val statedConnection = rememberStatedConnection(session.connection.collectAsState().value)
    LibraryRootFrame(stringResource(R.string.tab_library), "library.refresh", session::refresh, list,
        Modifier.semantics { this[LibraryObservation] = observation }) {
        LazyColumn(Modifier.fillMaxSize().testTag("library.home").semantics { this[LibraryObservation] = observation },
            state = list, contentPadding = PaddingValues(bottom = DulcetSpacing.xl)) {
            item(key = "top") {
                ConnectionNotices(session, accountNotices = true, savedAccount = account, statedConnection = statedConnection)
                Spacer(Modifier.height(DulcetSpacing.s))
            }
            phoneLibraryDestinations(navigation, LibraryCategories.PhoneList.Only, wishlist = wishlist,
                hidden = if (hasPins) emptySet() else setOf("pinned"))
            rows.firstOrNull()?.let { row -> item(key = "recentlyAdded") { RecentlyAddedStrip(account, row, navigation, "library.home.0") } }
        }
    }
}

@Composable
internal fun RowPlaceholder(modifier: Modifier, cardWidth: Dp = 140.dp) {
    Row(modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        repeat(3) {
            Column(Modifier.width(cardWidth), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.size(cardWidth).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest))
                Box(Modifier.fillMaxWidth(0.7f).height(12.dp).clip(RoundedCornerShape(6.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest))
                Box(Modifier.fillMaxWidth(0.45f).height(10.dp).clip(RoundedCornerShape(5.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh))
            }
        }
    }
}

// ---- Albums and artists ---------------------------------------------------------------------------------

/**
 * Every album, in the order the person chose ([AlbumSort], remembered on this device), windowed
 * (§16.12): the viewport is reported, pages extend it. A different order is a different window, read
 * from its start, and the grid returns to its top.
 */
@Composable
internal fun AlbumsGrid(account: SearchAccount, session: LibrarySession, actions: PhoneActions, myLibrary: MyLibrarySession? = null) {
    val depth by session.depth.collectAsState()
    if (depth == null) { LinearProgressIndicator(Modifier.fillMaxWidth().testTag("library.albums.loading")); return }
    val filters = rememberLibraryCategory(session, "albums")
    val sort = rememberAlbumSort(session)
    val order = sort.value
    val surface = rememberSurface(session, "albums:$order") { openAlbums(order) }
    val publication by surface.state.collectAsState()
    val grid = rememberLazyGridState()
    // A different order is a different list: it starts at its top.
    var shownOrder by rememberSaveable { mutableStateOf(order) }
    LaunchedEffect(order) {
        if (shownOrder != order) {
            shownOrder = order
            grid.scrollToItem(0)
        }
    }
    val current = publication
    ReportViewport(surface, grid, current)
    val items = current?.items.orEmpty()
    val byArtist = order == AndroidAlbumListType.AlphabeticalByArtist
    val names = remember(items, byArtist) {
        items.map { (it as? AndroidLibraryItem.Album)?.let { a -> if (byArtist) a.artistName.orEmpty() else a.title } ?: it.displayTitle() }
    }
    IndexedGridFrame(grid, names, CatalogIndex.isAvailableForAlbums(order), skipsArticle = !byArtist, publication = current, onJump = surface::jumpToLetter) { listModifier ->
        LazyVerticalGrid(if (isLargeText()) GridCells.Fixed(1) else GridCells.Adaptive(DulcetSizes.gridMinCell),
            listModifier.testTag("library.albums"), state = grid,
            // The foot pads a grid of covers. Over an empty list it would only make the page scroll, and hop the chip row.
            // No top padding: the chip row starts right under the bar, as on Artists and Songs.
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = if (items.isEmpty()) 0.dp else 16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column(Modifier.bleedKeyline()) {
                    ConnectionNotices(session, accountNotices = false)
                    LibraryFilterChips(
                        filters.filter, filters::filterChoice, "albums",
                        sorts = AlbumSort.CHOICES.map { AlbumSort.tag(it) to stringResource(AlbumSort.titleResource(it)) },
                        selectedSort = AlbumSort.tag(order),
                        onSort = { key -> sort.choose(AlbumSort.CHOICES.first { AlbumSort.tag(it) == key }) },
                    )
                    if (current != null) {
                        LibraryListStatus(current, "library.albums", session::retry, filters, showFailure = !hasLibraryConnectionFailure(session))
                    }
                }
            }
            itemsIndexed(items, key = { _, item -> item.rawId }) { position, item ->
                val tag = "library.albums.item.$position"
                if (isLargeText() && item is AndroidLibraryItem.Album) {
                    RankedAlbumRow(account, item, null, Modifier.bleedKeyline().testTag(tag)) { actions.openAlbum(item.rawId) }
                } else AlbumCard(account, item, Modifier.testTag(tag), library = libraryAction(myLibrary, item, tag)) { actions.openAlbum(item.rawId) }
            }
            // The next albums come by themselves near the end. This is for when they haven't.
            if (items.isNotEmpty() && current?.growsAtEnd() == true) item(span = { GridItemSpan(maxLineSpan) }) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    TextButton(onClick = surface::loadMore, modifier = Modifier.testTag("library.albums.loadMore")) {
                        Text(stringResource(SharedR.string.library_load_more))
                    }
                }
            }
        }
    }
}

/**
 * Tells the window what is on screen — which the reader rebases and looks ahead around — and asks
 * for the next page near the end. Indexes are into the publication drawn; the facade carries them
 * to newer ones by identity. The reader decides whether a page is read at all (never offline).
 */
@Composable
private fun ReportViewport(surface: LibrarySurface, grid: LazyGridState, publication: AndroidLibraryPublication?) {
    ReportViewport(surface, publication) {
        // Album cells are keyed by their id; the status line above them is not.
        val visible = grid.layoutInfo.visibleItemsInfo.filter { it.key is String }
        visible.firstOrNull()?.index to visible.lastOrNull()?.index
    }
}

/** A list's viewport, as [ReportViewport] for a grid: rows keyed by a string, after one header item. */
@Composable
internal fun ReportListViewport(surface: LibrarySurface, list: LazyListState, publication: AndroidLibraryPublication?) {
    ReportViewport(surface, publication) {
        val visible = list.layoutInfo.visibleItemsInfo.filter { it.key is String }
        visible.firstOrNull()?.index to visible.lastOrNull()?.index
    }
}

@Composable
private fun ReportViewport(surface: LibrarySurface, publication: AndroidLibraryPublication?, visible: () -> Pair<Int?, Int?>) {
    val latest by rememberUpdatedState(publication)
    LaunchedEffect(surface) {
        // Re-evaluated when the window changes shape as well as on every scroll: a window rebased or
        // given back to what fits the screen can show its end with nothing left to scroll, and must
        // still grow. Only the shape: a publication that changes freshness or coverage alone (a
        // failed or empty page) asks for nothing, or a failing page would be asked for in a loop.
        snapshotFlow { visible() to latest?.let { it.items.size to it.leadingOffset } }.collect { (range, _) ->
            val (first, last) = range
            val shown = latest
            if (shown == null || first == null || last == null) return@collect
            // Index 0 is the header; items start at 1.
            val from = (first - 1).coerceAtLeast(0)
            val to = (last - 1).coerceAtLeast(from)
            surface.setViewport(from, to)
            if (shown.growsAtEnd() && to >= shown.items.size - PAGE_AHEAD) surface.loadMore()
            if (shown.leadingOffset > 0 && from == 0) surface.loadBefore()
        }
    }
}

private const val PAGE_AHEAD = 12

@Composable
internal fun ArtistsList(account: SearchAccount, session: LibrarySession, actions: PhoneActions, myLibrary: MyLibrarySession? = null) {
    val controls = rememberLibraryCategory(session, "artists")
    val surface = rememberSurface(session, "artists") { openArtists() }
    val publication by surface.state.collectAsState()
    val current = publication
    val artists = current?.items.orEmpty().filterIsInstance<AndroidLibraryItem.Artist>()
    val names = remember(artists) { artists.map { it.name } }
    val list = rememberLazyListState()
    val headerCount = if (current != null) 2 else 1
    IndexedListFrame(list, names, CatalogIndex.isAvailableForArtists(controls.sort), skipsArticle = true, headerCount = headerCount) { listModifier ->
        LazyColumn(listModifier.testTag("library.artists"), state = list) {
            item {
                ConnectionNotices(session, accountNotices = false)
                LibraryFilterChips(
                    controls.filter, controls::filterChoice, "artists",
                    sorts = listOf(
                        "title" to stringResource(R.string.library_sort_name_az, stringResource(R.string.library_sort_name)),
                        "titleDescending" to stringResource(R.string.library_sort_name_za, stringResource(R.string.library_sort_name)),
                    ),
                    selectedSort = controls.sort, onSort = controls::choose,
                )
            }
            if (current != null) item { LibraryListStatus(current, "library.artists", session::retry, controls, showFailure = !hasLibraryConnectionFailure(session)) }
            itemsIndexed(artists, key = { _, item -> item.rawId }) { position, item ->
                val tag = "library.artists.item.$position"
                ArtistRow(account, item, Modifier.testTag(tag), library = libraryAction(myLibrary, item, tag),
                    onFavourite = { session.toggleFavourite(AndroidLibraryEntity(AndroidLibraryEntityKind.Artist, item.rawId)) },
                    favouriteTag = "$tag.favourite") {
                    actions.openArtist(item.rawId)
                }
            }
        }
    }
}

/** Every genre (`getGenres`, one response, §16.9). A genre opens its songs, as on Apple. */
@Composable
internal fun GenresList(session: LibrarySession, actions: PhoneActions) {
    val surface = rememberSurface(session, "genres") { openGenres() }
    val publication by surface.state.collectAsState()
    val current = publication
    LazyColumn(Modifier.fillMaxSize().testTag("library.genres")) {
        item {
            ConnectionNotices(session, accountNotices = false)
            if (current != null) ListStatus(current, "library.genres", session::retry, emptyIcon = DulcetIcons.Genre,
                emptyTitle = stringResource(R.string.library_empty_genres), showFailure = !hasLibraryConnectionFailure(session))
            Spacer(Modifier.height(DulcetSpacing.xs))
        }
        itemsIndexed(current?.items.orEmpty(), key = { _, item -> item.rawId }) { position, item ->
            if (item is AndroidLibraryItem.Genre) RankedMediaRow(
                rank = null,
                title = item.displayTitle(),
                modifier = Modifier.testTag("library.genres.item.$position"),
                artwork = {
                    Box(Modifier.size(DulcetSizes.genreTile).clip(MaterialTheme.shapes.small)
                        .background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
                        Icon(DulcetIcons.Genre, null, Modifier.size(DulcetSizes.icon), tint = MaterialTheme.colorScheme.onSecondaryContainer)
                    }
                },
                trailing = { Icon(DulcetIcons.ChevronRight, null, Modifier.size(DulcetSizes.touchTarget).padding(DulcetSpacing.m)) },
                onClick = { actions.openGenre(item.rawId) },
            )
        }
    }
}

/**
 * The account's favourites (§16.9 `getStarred2`): songs, albums and artists, each with its heart.
 * A heart taken off here stays in the list, hollow, until the list is next read — so a slip is
 * undone where it happened; a favourite added elsewhere appears when this list is read again.
 */
@Composable
internal fun FavouritesList(account: SearchAccount, session: LibrarySession, actions: PhoneActions, playingRawId: String?,
                           myLibrary: MyLibrarySession? = null) {
    val surface = rememberSurface(session, "favourites") { openFavourites() }
    val publication by surface.state.collectAsState()
    val current = publication
    val resources = libraryResources()
    val items = current?.items.orEmpty()
    val tracks = items.filterIsInstance<AndroidLibraryItem.Track>()
    val albums = items.filterIsInstance<AndroidLibraryItem.Album>()
    val artists = items.filterIsInstance<AndroidLibraryItem.Artist>()
    val outcomeLines = rememberOutcomeLines(session, items.mapNotNull { it.favouriteTarget() })
    var note by remember { mutableStateOf<String?>(null) }
    val title = resources.getString(SharedR.string.library_home_favourites)
    LazyColumn(Modifier.fillMaxSize().testTag("library.favourites")) {
        if (current != null) item {
            ConnectionNotices(session, accountNotices = false)
            // An empty list says how to fill it, not the generic "nothing here".
            if (current.items.isEmpty() && current.itemsState == AndroidLibraryItemsState.Present &&
                current.freshness !is AndroidLibraryFreshness.Unavailable && current.freshness != AndroidLibraryFreshness.Loading) {
                FreshnessLine(current.freshness, "library.favourites", session::retry)
                EmptyState(DulcetIcons.FavouriteBorder, stringResource(R.string.library_empty_favorites),
                    actionLabel = stringResource(R.string.my_library_server_albums), onAction = { actions.openRoute("albums") }, actionTag = "library.favourites.browse", modifier = Modifier.testTag("library.favourites.empty"), fillsPage = true)
            } else {
                ListStatus(current, "library.favourites", session::retry, showFailure = !hasLibraryConnectionFailure(session))
            }
            OutcomeLines(outcomeLines, null, "library.favourites.outcome")
            note?.let { StatementText(it, "library.favourites.note") }
        }
        if (tracks.isNotEmpty()) {
            item { SectionHeading(SharedR.string.library_favourites_songs, "library.favourites.songs") }
            itemsIndexed(tracks, key = { _, track -> "track:" + track.rawId }) { position, track ->
                TrackRow(track, position + 1, track.rawId == playingRawId, Modifier.testTag("library.favourites.track.$position"),
                    artwork = { Artwork(account, track.artworkKey, track.title.orEmpty(), DulcetSizes.rowArt, entity = ArtworkEntity.Song) },
                    onUnavailable = { note = resources.getString(SharedR.string.library_plays_on_reconnect) },
                    onFavourite = { session.toggleFavourite(AndroidLibraryEntity(AndroidLibraryEntityKind.Track, track.rawId)) },
                    favouriteTag = "library.favourites.track.$position.favourite",
                    onAddToPlaylist = { actions.addToPlaylist(PlaylistAddition.Songs(listOf(track.rawId), track.title.orEmpty())) },
                    onOpenAlbum = track.albumRawId?.let { id -> { actions.openAlbum(id) } },
                    onOpenArtist = track.artistRawId?.let { id -> { actions.openArtist(id) } },
                    queue = actions.trackQueue(track, null),
                    onRate = { session.setRating(AndroidLibraryEntity(AndroidLibraryEntityKind.Track, track.rawId), it) },
                    library = trackLibraryAction(myLibrary, track)) {
                    note = null
                    actions.playTracks(tracks, track.rawId, title)
                }
            }
        }
        if (albums.isNotEmpty()) {
            item { SectionHeading(SharedR.string.library_favourites_albums, "library.favourites.albums") }
            item {
                LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    itemsIndexed(albums, key = { _, album -> album.rawId }) { position, album ->
                        AlbumCard(account, album, Modifier.railTileWidth().testTag("library.favourites.album.$position"),
                            favourite = FavouriteMenuAction(album.isFavourite(), "library.favourites.album.$position") {
                                session.toggleFavourite(AndroidLibraryEntity(AndroidLibraryEntityKind.Album, album.rawId))
                            }) {
                            actions.openAlbum(album.rawId)
                        }
                    }
                }
            }
        }
        if (artists.isNotEmpty()) {
            item { SectionHeading(SharedR.string.library_favourites_artists, "library.favourites.artists") }
            itemsIndexed(artists, key = { _, artist -> "artist:" + artist.rawId }) { position, artist ->
                ArtistRow(account, artist, Modifier.testTag("library.favourites.artist.$position"),
                    onFavourite = { session.toggleFavourite(AndroidLibraryEntity(AndroidLibraryEntityKind.Artist, artist.rawId)) },
                    favouriteTag = "library.favourites.artist.$position.favourite") { actions.openArtist(artist.rawId) }
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
internal fun SectionHeading(text: Int, tag: String) {
    DulcetSectionHeader(stringResource(text), Modifier.testTag(tag))
}

/**
 * A list's freshness, coverage and order lines, or the statement shown instead of it. A detail's
 * list (an artist's albums) can be loading or unavailable under a cached header: that is said, never
 * "Nothing here yet".
 */
@Composable
internal fun ListStatus(publication: AndroidLibraryPublication, tag: String, retry: () -> Unit,
                        emptyIcon: ImageVector = DulcetIcons.MusicNote,
                        emptyTitle: String = stringResource(SharedR.string.library_empty_list),
                        showFailure: Boolean = true,
                        emptyBody: String? = null,
                        fillsPage: Boolean = false,
                        noticeBottomGap: Dp = DulcetSpacing.s) {
    val resources = libraryResources()
    val freshness = publication.freshness
    val cachedFailure = cachedListFailure(freshness)
    when {
        cachedFailure != null -> if (showFailure) {
            val failure = (cachedFailure as? AndroidLibraryUnavailableReason.Failed)?.error
            ServerStateNotice(serverNoticeCondition(failure), resources.unavailableLine(cachedFailure, LibrarySubject.List),
                "$tag.freshness", stringResource(SharedR.string.library_try_again), "$tag.retry", retry,
                freshness = freshness, bottomGap = noticeBottomGap)
        }
        freshness is AndroidLibraryFreshness.Unavailable && publication.items.isEmpty() -> if (showFailure) {
            EmptyState(DulcetCloudOff, resources.unavailableLine(freshness.reason, LibrarySubject.List),
                body = stringResource(R.string.library_notice_read_failed), titleTag = "$tag.unavailable",
                actionLabel = stringResource(SharedR.string.library_try_again).takeIf { freshness.offersRetry() },
                onAction = retry, actionTag = "$tag.retry")
        }
        publication.itemsState == AndroidLibraryItemsState.Loading || freshness == AndroidLibraryFreshness.Loading ->
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag("$tag.loading"))
        publication.itemsState == AndroidLibraryItemsState.Unavailable -> StatementText(resources.unavailableLine(
            publication.itemsUnavailableReason ?: AndroidLibraryUnavailableReason.InternalFailure, LibrarySubject.List), "$tag.unavailable")
        publication.items.isEmpty() -> EmptyState(emptyIcon, emptyTitle, body = emptyBody, fillsPage = fillsPage, modifier = Modifier.testTag("$tag.empty"))
    }
}

@Composable
internal fun LibraryListStatus(publication: AndroidLibraryPublication, tag: String, retry: () -> Unit,
    controls: com.legitimateapps.dulcet.library.LibraryCategoryState, showFailure: Boolean = true) {
    if (cachedListFailure(publication.freshness) == null && publication.items.isEmpty() && publication.itemsState == AndroidLibraryItemsState.Present &&
        publication.freshness !is AndroidLibraryFreshness.Unavailable && publication.freshness != AndroidLibraryFreshness.Loading) {
        val filter = controls.filter.ifBlank { "all" }
        val category = controls.category
        val (icon, title, clearLabel) = when (category) {
            "albums" -> Triple(DulcetIcons.Album, when (filter) {
                "favorites" -> R.string.library_empty_albums_favorite
                "downloaded" -> R.string.library_empty_albums_downloaded
                else -> R.string.library_empty_albums
            }, R.string.library_show_all_albums)
            "artists" -> Triple(DulcetIcons.Person, when (filter) {
                "favorites" -> R.string.library_empty_artists_favorite
                "downloaded" -> R.string.library_empty_artists_downloaded
                else -> R.string.library_empty_artists
            }, R.string.library_show_all_artists)
            "downloaded" -> Triple(DulcetIcons.Download, R.string.library_empty_downloads_favorite, R.string.library_show_all_downloads)
            else -> Triple(DulcetIcons.MusicNote, when (filter) {
                "favorites" -> R.string.library_empty_songs_favorite
                "downloaded" -> R.string.library_empty_songs_downloaded
                else -> R.string.library_empty_songs
            }, R.string.library_show_all_songs)
        }
        EmptyState(icon, stringResource(title),
            body = if (filter == "all") null else stringResource(R.string.library_empty_filter_body),
            actionLabel = if (filter == "all") null else stringResource(clearLabel),
            onAction = { controls.filterChoice("all") }, actionTag = "$tag.showAll",
            modifier = Modifier.testTag("$tag.empty"), fillsPage = true)
    } else ListStatus(publication, tag, retry, showFailure = showFailure)
}

internal fun cachedListFailure(freshness: AndroidLibraryFreshness): AndroidLibraryUnavailableReason? =
    when (val reason = (freshness as? AndroidLibraryFreshness.Cached)?.reason) {
        is AndroidLibraryCachedReason.Failed -> AndroidLibraryUnavailableReason.Failed(reason.error)
        AndroidLibraryCachedReason.InternalFailure -> AndroidLibraryUnavailableReason.InternalFailure
        else -> null
    }

internal enum class ServerNoticeCondition(val tone: NoticeTone, val titleResource: Int? = null) {
    Offline(NoticeTone.Info, R.string.library_notice_offline),
    Unreachable(NoticeTone.Info, R.string.library_notice_unreachable),
    Connecting(NoticeTone.Progress, R.string.library_notice_connecting),
    Refused(NoticeTone.Error),
    Failed(NoticeTone.Warning),
}

internal fun serverNoticeCondition(error: DomainError?): ServerNoticeCondition = when (error) {
    DomainError.Transport.Unreachable -> ServerNoticeCondition.Unreachable
    is DomainError.Auth.InvalidCredentials, is DomainError.Auth.DeviceRemoved -> ServerNoticeCondition.Refused
    else -> ServerNoticeCondition.Failed
}

/** One scrolling notice, with the recovery action in its own row. */
@Composable
internal fun ServerStateNotice(
    condition: ServerNoticeCondition,
    line: String,
    lineTag: String,
    action: String?,
    actionTag: String,
    onAction: () -> Unit,
    freshness: AndroidLibraryFreshness? = null,
    bottomGap: Dp = DulcetSpacing.s,
) {
    val refused = condition == ServerNoticeCondition.Refused
    val signIn = LocalAccountActions.current?.signInAgain ?: LocalOpenAccount.current
    val resources = libraryResources()
    val body = if (refused) stringResource(R.string.library_notice_sign_in)
        else stringResource(R.string.library_notice_device_music)
    val cached = (freshness as? AndroidLibraryFreshness.Cached).takeIf { condition == ServerNoticeCondition.Unreachable }
    val asOf = cached?.asOfEpochMillis
    val detail = when {
        cached == null -> body
        asOf == null -> stringResource(SharedR.string.library_seen_unknown_age)
        else -> resources.ageWords(asOf)?.let { age ->
            resources.getString(SharedR.string.library_reason_then_age, body.trimEnd('.'),
                resources.getString(SharedR.string.library_seen_at, age.keptOnOneLine()))
        } ?: body
    }
    val title = condition.titleResource?.let { stringResource(it) } ?: line
    DulcetNotice(
        condition.tone, title,
        modifier = Modifier.padding(start = DulcetSpacing.pageGutter, end = DulcetSpacing.pageGutter,
            top = DulcetSpacing.s, bottom = bottomGap),
        // Right after the first sign-in there is no music on this device to speak of.
        body = detail.takeIf { condition != ServerNoticeCondition.Connecting },
        actionLabel = if (refused) signIn?.let { stringResource(SharedR.string.library_sign_in_again) } else action,
        onAction = if (refused) signIn ?: {} else onAction, actionTag = actionTag, titleTag = lineTag,
    )
}

@Composable
internal fun hasLibraryConnectionFailure(session: LibrarySession): Boolean {
    val connection = session.connection.collectAsState().value
    return connection is LibraryConnectionState.Failed && connection.readerOffline
}

/** Connection state takes precedence over a page's cached refresh failure. */
@Composable
internal fun ConnectionNotices(
    session: LibrarySession,
    accountNotices: Boolean,
    local: Boolean = false,
    savedAccount: SearchAccount? = null,
    statedConnection: LibraryConnectionState? = null,
    bottomGap: Dp = DulcetSpacing.s,
) {
    val depth by session.depth.collectAsState()
    if (local) {
        if (depth?.errorKind != null) StatementText(stringResource(SharedR.string.library_depth_save_failed), "library.depth.error")
        return
    }
    val stated = statedConnection ?: rememberStatedConnection(session.connection.collectAsState().value)
    val resources = libraryResources()
    val connectionLine = resources.connectionLine(stated)
    val savedLine = savedAccount?.let { resources.savedAccountLine(stated, it) }
    when {
        connectionLine != null -> {
            val condition = serverNoticeCondition((stated as? LibraryConnectionState.Failed)?.error)
            ServerStateNotice(condition, connectionLine, "library.connection",
                stringResource(SharedR.string.library_try_again), "library.connection.retry", session::retry,
                bottomGap = bottomGap)
        }
        savedLine != null -> {
            val offline = stated as? LibraryConnectionState.Offline
            val condition = when {
                offline == null -> ServerNoticeCondition.Connecting
                offline.error == DomainError.Transport.Unreachable -> ServerNoticeCondition.Unreachable
                else -> ServerNoticeCondition.Offline
            }
            ServerStateNotice(condition, savedLine, "library.saved", stringResource(SharedR.string.library_reconnect),
                "library.reconnect", session::connectSavedAccount, bottomGap = bottomGap)
        }
    }
    if (depth?.errorKind != null) StatementText(stringResource(SharedR.string.library_depth_save_failed), "library.depth.error")
    if (accountNotices) {
        val discarded by session.discardedChanges.collectAsState()
        resources.discardedChangesLine(discarded)?.let { line ->
            Row(Modifier.fillMaxWidth().padding(horizontal = DulcetSpacing.pageGutter), verticalAlignment = Alignment.CenterVertically) {
                Text(line, Modifier.weight(1f).testTag("library.discarded"), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = session::dismissDiscardedChanges) { Text(stringResource(SharedR.string.library_dismiss)) }
            }
        }
    }
}

// ---- Album --------------------------------------------------------------------------------------------

/** A song on an album's page, and on the page of an album of which only some songs are here. */
@Composable
internal fun AlbumTrackRow(session: LibrarySession, current: AndroidLibraryPublication, position: Int, item: AndroidLibraryItem.Track, playingRawId: String?,
    actions: PhoneActions, downloads: Map<String, AndroidDownloadStatus>, requests: DownloadRequests, myLibrary: MyLibrarySession?,
    onUnavailable: () -> Unit, highlighted: Boolean = false, onPlay: () -> Unit = {}) {
    val album = current.header as? AndroidLibraryItem.Album
    val mark = if (highlighted) Modifier.border(1.dp, MaterialTheme.colorScheme.primary, MaterialTheme.shapes.small) else Modifier
    TrackRow(item, position + 1, item.rawId == playingRawId, mark.testTag("album.track.$position"),
        albumArtist = album?.artistName,
        compactActions = true,
        onUnavailable = onUnavailable,
        onFavourite = { session.toggleFavourite(AndroidLibraryEntity(AndroidLibraryEntityKind.Track, item.rawId)) },
        favouriteTag = "album.track.$position.favourite",
        onAddToPlaylist = { actions.addToPlaylist(PlaylistAddition.Songs(listOf(item.rawId), item.title.orEmpty())) },
        onOpenAlbum = album?.rawId?.let { id -> { actions.openAlbum(id) } },
        onOpenArtist = item.artistRawId?.let { id -> { actions.openArtist(id) } },
        download = TrackDownload(downloads[item.rawId],
            onDownload = { requests.download(listOf(item)) }.takeIf { item.downloadItem() != null },
            onRemove = { requests.remove(listOf(item.rawId)) },
            onDownloadNow = { requests.downloadNow(listOf(item)) }.takeIf { item.downloadItem() != null }),
        queue = actions.trackQueue(item, album),
        onRate = { session.setRating(AndroidLibraryEntity(AndroidLibraryEntityKind.Track, item.rawId), it) },
        library = trackLibraryAction(myLibrary, item)) {
        onPlay()
        actions.playAlbum(current, position, false)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AlbumScreen(
    account: SearchAccount,
    session: LibrarySession,
    rawId: String,
    playingRawId: String?,
    actions: PhoneActions,
    downloadRequests: DownloadRequests? = null,
    myLibrary: MyLibrarySession? = null,
    downloadedOnly: Boolean = false,
    revealTrack: String? = null,
) {
    var showComplete by rememberSaveable(rawId, downloadedOnly) { mutableStateOf(false) }
    val onlyDownloaded = downloadedOnly && !showComplete
    val surface = rememberSurface(session, if (onlyDownloaded) "downloadedAlbum:$rawId" else "album:$rawId") {
        openAlbum(rawId, downloadedOnly = onlyDownloaded)
    }
    val context = LocalContext.current
    val requests = downloadRequests ?: AccountDownloadRequests.current()
    val downloads = rememberDownloadStatuses(requests)
    val publication by surface.state.collectAsState()
    val observation by session.observation.collectAsState()
    // Only outcomes about this album and its tracks are said here, and they go when the screen does.
    val target = AndroidLibraryEntity(AndroidLibraryEntityKind.Album, rawId)
    val outcomeLines = rememberOutcomeLines(session,
        listOf(target) + publication?.items.orEmpty().mapNotNull { it.favouriteTarget() })
    var note by remember(rawId) { mutableStateOf<String?>(null) }
    var rateOpen by remember(rawId) { mutableStateOf(false) }
    // Browsing an album offline says nothing of it; a refresh the person asked for and that could not run does.
    var refreshAsked by remember(rawId) { mutableStateOf(false) }
    val resources = libraryResources()
    LaunchedEffect(publication) { publication?.let(actions.rememberAlbum) }
    val list = rememberLazyListState()
    val heroTitle = remember { DetailHeroTitle() }
    val collapsed = detailHeaderCollapsed(list, hero = heroTitle)
    val barBehavior = rememberPositionTintedBar { list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset > 0 }
    val headerAlbum = publication?.header as? AndroidLibraryItem.Album
    val songCount = headerAlbum?.songCount ?: publication?.takeIf { it.itemsState == AndroidLibraryItemsState.Present }
        ?.items?.count { it is AndroidLibraryItem.Track }
    Column(Modifier.fillMaxSize().testTag("album.surface").semantics { this[LibraryObservation] = observation }) {
        TopAppBar(title = { DetailAppBarTitle(headerAlbum?.title,
            songCount?.let { pluralStringResource(R.plurals.album_song_count, it, it) }, collapsed, "album") },
            modifier = Modifier.testTag("album.bar").topBarTint(barBehavior), scrollBehavior = barBehavior,
            colors = TopAppBarDefaults.topAppBarColors(scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer),
            expandedHeight = detailAppBarHeight(collapsed, headerAlbum?.title, songCount?.let { pluralStringResource(R.plurals.album_song_count, it, it) }), navigationIcon = {
            IconButton(onClick = actions.back, modifier = Modifier.testTag("album.back")) {
                Icon(DulcetIcons.ArrowBack, stringResource(R.string.action_back))
            }
        }, actions = {
            val album = publication?.header as? AndroidLibraryItem.Album
            val shown = publication
            if (album != null) FavouriteButton(album.favourite == true, "album.favourite") {
                session.toggleFavourite(AndroidLibraryEntity(AndroidLibraryEntityKind.Album, album.rawId))
            }
            if (album != null && shown != null) {
                var open by remember { mutableStateOf(false) }
                IconButton(onClick = { open = true }, modifier = Modifier.testTag("album.menu")) {
                    Icon(DulcetIcons.MoreVert, stringResource(R.string.playlist_track_menu))
                }
                if (open) PhoneModalBottomSheet(onDismissRequest = { open = false }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), modifier = Modifier.testTag("album.actions.sheet").semantics { dismiss { open = false; true } }) {
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                    ListItem(headlineContent = { Text(album.title) }, supportingContent = { Text(album.artistName.orEmpty()) },
                        leadingContent = { Artwork(account, album.artworkKey, album.title, 56.dp) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent))
                    Spacer(Modifier.height(8.dp))
                    if (actions.queueEditing && shown.playableTracks(account.providerInstanceId).isNotEmpty()) {
                        QueueInsertionItems("album", { open = false },
                            { actions.queueAlbum(shown, AndroidQueueInsertion.PlayNext) },
                            { actions.queueAlbum(shown, AndroidQueueInsertion.AddToQueue) })
                    }
                    if (shown.itemsState == AndroidLibraryItemsState.Present) {
                        PhoneMenuItem(text = { Text(stringResource(R.string.playlist_add_to)) },
                            leadingIcon = { Icon(DulcetIcons.PlaylistAdd, null) },
                            onClick = { open = false; actions.addToPlaylist(PlaylistAddition.Album(album.rawId, album.title,
                                shown.items.filterIsInstance<AndroidLibraryItem.Track>().map { it.rawId })) }, modifier = Modifier.testTag("album.addToPlaylist"))
                    }
                    ShareSongItem("album", album.collectionToShare(songCount), album.artworkKey) { open = false }
                    HorizontalDivider()
                    val albumTracks = shown.items.filterIsInstance<AndroidLibraryItem.Track>()
                    val state = AlbumDownloads.of(albumTracks, downloads)
                    if (state.waitingForWiFi > 0) PhoneMenuItem(
                        text = { Text(stringResource(SharedR.string.download_now)) },
                        leadingIcon = { Icon(DulcetIcons.Download, null) },
                        onClick = {
                            open = false
                            requests.downloadNow(albumTracks.filter {
                                downloads[it.rawId]?.state == com.legitimateapps.dulcet.core.AndroidDownloadState.WaitingForWiFi
                            })
                        },
                        modifier = Modifier.testTag("album.downloadNow"))
                    if (LocalCanDownload.current && !state.complete && (state.pending == 0 || state.isWaitingForSpace) && state.downloadable > 0) PhoneMenuItem(
                        text = { Text(stringResource(SharedR.string.download_album)) },
                        leadingIcon = { Icon(DulcetIcons.Download, null) },
                        onClick = { open = false; requests.download(albumTracks) },
                        modifier = Modifier.testTag("album.download"))
                    PhoneMenuItem(
                        text = { Text(stringResource(SharedR.string.library_rating_menu)) },
                        leadingIcon = { Icon(if ((album.rating ?: 0) > 0) DulcetIcons.Star else DulcetIcons.StarBorder, null) },
                        onClick = { open = false; rateOpen = true },
                        modifier = Modifier.testTag("album.rate"),
                    )
                    val depth by session.depth.collectAsState()
                    val pinned = depth?.let { session.isPinned(album) } == true
                    PhoneMenuItem(text = { Text(stringResource(if (pinned) SharedR.string.library_unpin else SharedR.string.library_pin)) },
                        leadingIcon = { Icon(LibraryRowIcons.PushPin, null) }, onClick = { open = false; session.togglePin(album) }, modifier = Modifier.testTag("album.pin"))
                    val membership = membershipOf(myLibrary, AndroidLibraryEntity(AndroidLibraryEntityKind.Album, album.rawId))
                    if (membership != null && myLibrary != null) PhoneMenuItem(
                        text = { Text(stringResource(if (membership == MyLibraryMembership.Added) SharedR.string.library_remove_from_library else SharedR.string.library_add_to_library)) },
                        leadingIcon = { Icon(if (membership == MyLibraryMembership.Added) DulcetIcons.Check else DulcetIcons.Add, null) },
                        onClick = { myLibrary.toggleMembership(AndroidLibraryEntity(AndroidLibraryEntityKind.Album, album.rawId), membership) },
                        modifier = Modifier.testTag("album.library").semantics { selected = membership == MyLibraryMembership.Added })
                    album.artistRawId?.let { id -> PhoneMenuItem(text = { Text(stringResource(R.string.library_go_to_artist)) },
                        leadingIcon = { Icon(DulcetIcons.Person, null) },
                        onClick = { open = false; if (onlyDownloaded) actions.openDownloadedArtist(id) else actions.openArtist(id) },
                        modifier = Modifier.testTag("album.artist")) }
                    PhoneMenuItem(text = { Text(stringResource(R.string.library_refresh)) }, leadingIcon = { Icon(DulcetIcons.Refresh, null) },
                        onClick = { open = false; refreshAsked = true; session.refresh() }, modifier = Modifier.testTag("album.refresh"))
                    // The one action that takes something away comes last in its own group, as on every other menu.
                    if (state.anyRequested) HorizontalDivider()
                    if (state.anyRequested) PhoneMenuItem(
                        text = { Text(stringResource(SharedR.string.download_album_remove)) },
                        leadingIcon = { Icon(DulcetIcons.Delete, null) },
                        onClick = { open = false; requests.remove(albumTracks.map { it.rawId }.filter { it in downloads }) },
                        modifier = Modifier.testTag("album.download.remove"))
                    Spacer(Modifier.height(24.dp))
                    }
                }
            }
            if (rateOpen && album != null) RatingDialog("album", TrackRating(album.rating) {
                session.setRating(AndroidLibraryEntity(AndroidLibraryEntityKind.Album, album.rawId), it)
            }) { rateOpen = false }
        })
        val current = publication ?: run { LinearProgressIndicator(Modifier.fillMaxWidth()); return@Column }
        val album = current.header as? AndroidLibraryItem.Album
        val tracks = current.items.filterIsInstance<AndroidLibraryItem.Track>()
        if (revealTrack != null && current.itemsState == AndroidLibraryItemsState.Present) {
            val index = current.items.indexOfFirst { it.rawId == revealTrack }
            LaunchedEffect(revealTrack, index) {
                if (index >= 0) list.scrollToItem(index + 1) // The album header is the first item.
            }
        }
        val anyPlayable = current.playableTracks(account.providerInstanceId).isNotEmpty()
        // A refresh that failed keeps the album on screen: the page says so, unless the connection's notice already has.
        val connection by session.connection.collectAsState()
        val live = current.freshness == AndroidLibraryFreshness.Live
        LaunchedEffect(live) { if (live) refreshAsked = false }
        val refreshFailure = if (resources.connectionLine(connection) == null && (cachedListFailure(current.freshness) != null ||
                refreshAsked && (current.freshness as? AndroidLibraryFreshness.Cached)?.reason == AndroidLibraryCachedReason.Offline)) {
            resources.freshnessLine(current.freshness)
        } else null
        PullToRefreshBox(isRefreshing = current.freshness == AndroidLibraryFreshness.Loading, onRefresh = { refreshAsked = true; session.refresh() }, modifier = Modifier.weight(1f)) {
        LazyColumn(Modifier.fillMaxSize().testTag("album.tracks"), state = list) {
            item {
                ConnectionNotices(session, accountNotices = false, bottomGap = DulcetSpacing.sectionGap)
                refreshFailure?.let { line ->
                    val reason = (current.freshness as? AndroidLibraryFreshness.Cached)?.reason
                    val condition = if (reason == AndroidLibraryCachedReason.Offline)
                        ServerNoticeCondition.Unreachable
                    else serverNoticeCondition((reason as? AndroidLibraryCachedReason.Failed)?.error)
                    ServerStateNotice(condition, line, "album.freshness", stringResource(SharedR.string.library_try_again),
                        "album.retry", session::retry, freshness = current.freshness, bottomGap = DulcetSpacing.sectionGap)
                }
                Column(Modifier.fillMaxWidth().padding(horizontal = DulcetSpacing.xl), horizontalAlignment = Alignment.CenterHorizontally) {
                    OutcomeLines(outcomeLines, target, "album.outcome")
                    note?.let { StatementText(it, "album.note") }
                    (current.freshness as? AndroidLibraryFreshness.Unavailable)?.let { unavailable ->
                        StatementText(resources.unavailableLine(unavailable.reason, LibrarySubject.Album), "album.unavailable")
                    }
                    if (album != null) {
                        val albumSongCount = album.songCount
                        val songs = if (onlyDownloaded) tracks.size.takeIf { current.itemsState == AndroidLibraryItemsState.Present } ?: albumSongCount
                            else albumSongCount ?: tracks.size.takeIf { current.itemsState == AndroidLibraryItemsState.Present }
                        val albumDownloads = AlbumDownloads.of(tracks, downloads)
                        val partialDownloaded = onlyDownloaded && albumSongCount != null && tracks.size < albumSongCount
                        val downloadStatus = when {
                            onlyDownloaded && tracks.isEmpty() -> null
                            partialDownloaded -> stringResource(SharedR.string.download_album_progress, tracks.size, albumSongCount!!)
                            else -> resources.albumDownloadLine(albumDownloads)
                        }
                        // The header's actions keep the page's 16 dp keyline; this column's inset is for statements.
                        LibraryDetailHeader(
                            title = album.title,
                            modifier = Modifier.bleedKeyline(DulcetSpacing.xl),
                            artwork = {
                                Artwork(account, album.artworkKey, album.title, null,
                                    Modifier.detailHeroArt())
                            },
                            titleTag = "album.title",
                            artworkSpacing = DulcetSpacing.l,
                            heroTitle = heroTitle,
                            subtitle = album.artistName,
                            onSubtitle = album.artistRawId?.let { id -> { if (onlyDownloaded) actions.openDownloadedArtist(id) else actions.openArtist(id) } },
                            metadata = listOfNotNull(displayReleaseYear(album.year, album.originalReleaseDate, preferOriginalDate = false),
                                songs?.let { pluralStringResource(R.plurals.album_song_count, it, it) },
                                album.durationMilliseconds?.takeIf { it > 0 }?.let { longDuration(it) }).metadataLine(),
                            statusLine = downloadStatus,
                            statusLineTag = downloadStatus?.let { "album.download.status" },
                            status = if (!albumDownloads.isWaitingForWiFi) null else ({
                                TextButton(
                                    onClick = {
                                        requests.downloadNow(tracks.filter {
                                            downloads[it.rawId]?.state == com.legitimateapps.dulcet.core.AndroidDownloadState.WaitingForWiFi
                                        })
                                    },
                                    modifier = Modifier.testTag("album.downloadNow.inline"),
                                ) { Text(stringResource(SharedR.string.download_now)) }
                            }),
                        ) {
                            PlayShuffleButtons(
                                onPlay = { actions.playAlbum(current, 0, false) },
                                onShuffle = { actions.playAlbum(current, 0, true) },
                                enabled = anyPlayable, tagPrefix = "album", page = AndroidPlayingSource(AndroidQueueSource.Album, album.rawId))
                        }
                    }
                }
            }
            when {
                current.itemsState == AndroidLibraryItemsState.Loading -> item { RowPlaceholder(Modifier.testTag("album.tracks.loading")) }
                onlyDownloaded && tracks.isEmpty() -> item("downloaded.empty") {
                    EmptyState(
                        DulcetIcons.Download,
                        stringResource(R.string.album_downloaded_empty),
                        actionLabel = stringResource(R.string.album_show_complete),
                        onAction = { showComplete = true },
                        actionTag = "album.showComplete",
                        modifier = Modifier.testTag("album.downloaded.empty"),
                    )
                }
                // The header is known and the track list cannot be shown: the core says why (§16.14).
                current.itemsState == AndroidLibraryItemsState.Unavailable -> if (album != null) item {
                    StatementText(resources.unavailableLine(
                        current.itemsUnavailableReason ?: AndroidLibraryUnavailableReason.InternalFailure,
                        LibrarySubject.Album,
                    ), "album.tracks.unavailable")
                }
                else -> {
                    itemsIndexed(current.items, key = { position, item -> item.rawId + "#" + position }) { position, item ->
                        if (item is AndroidLibraryItem.Track) {
                            AlbumTrackRow(session, current, position, item, playingRawId, actions, downloads, requests, myLibrary,
                                highlighted = item.rawId == revealTrack, onUnavailable = { note = resources.getString(SharedR.string.library_plays_on_reconnect) }) { note = null }
                        }
                    }
                    if (onlyDownloaded) item("show.complete") {
                        Box(Modifier.fillMaxWidth().padding(horizontal = DulcetSpacing.pageGutter, vertical = DulcetSpacing.s),
                            contentAlignment = Alignment.Center) {
                            TextButton(onClick = { showComplete = true }, modifier = Modifier.testTag("album.showComplete")) {
                                Text(stringResource(R.string.album_show_complete))
                            }
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
        }
    }
}

/**
 * The heart. Filled is a favourite — with any change made here already in it, sent or not: offline, a
 * favourite is a favourite and is labelled nowhere (§16.20); only an outcome that needs words is said,
 * by [OutcomeLines]. Its description is the action, and its state is `selected`.
 */
@Composable
internal fun FavouriteButton(favourite: Boolean, tag: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val resources = libraryResources()
    IconButton(onClick = onClick, modifier = modifier.testTag(tag).semantics { selected = favourite }) {
        Icon(if (favourite) DulcetIcons.Favourite else DulcetIcons.FavouriteBorder,
            resources.getString(if (favourite) SharedR.string.library_favourite_remove else SharedR.string.library_favourite_add),
            tint = if (favourite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * The outcome lines of a screen's hearts: [primary]'s under [tag], any other's under `tag.<kind>.<id>`,
 * so a test can tell which entity a line is about.
 */
@Composable
internal fun OutcomeLines(lines: List<Pair<AndroidLibraryEntity, String>>, primary: AndroidLibraryEntity?, tag: String) {
    for ((target, line) in lines) {
        StatementText(line, if (target == primary) tag else "$tag.${target.kind.name.lowercase()}.${target.rawId}")
    }
}

// ---- Artist -------------------------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ArtistScreen(account: SearchAccount, session: LibrarySession, rawId: String, actions: PhoneActions,
                          myLibrary: MyLibrarySession? = null, playingRawId: String? = null, downloadedOnly: Boolean = false) {
    var showFull by rememberSaveable(rawId, downloadedOnly) { mutableStateOf(false) }
    val onlyDownloaded = downloadedOnly && !showFull
    val surface = rememberSurface(session, if (onlyDownloaded) "downloadedArtists" else "artist:$rawId") {
        if (onlyDownloaded) openDownloadedArtists() else openArtist(rawId)
    }
    val secondarySurface = rememberSurface(session, if (onlyDownloaded) "downloadedAlbums" else "artistTopSongs:$rawId") {
        if (onlyDownloaded) openDownloadedAlbums() else openArtistTopSongs(rawId)
    }
    val downloadedSongsSurface = if (onlyDownloaded) rememberSurface(session, "downloaded") { openDownloaded() } else null
    val publication by surface.state.collectAsState()
    val secondary by secondarySurface.state.collectAsState()
    val downloadedSongsPub = downloadedSongsSurface?.state?.collectAsState()?.value
    val current = publication
    var keptArtist by remember(rawId) { mutableStateOf<AndroidLibraryItem.Artist?>(null) }
    val liveArtist = if (onlyDownloaded) current?.items.orEmpty().filterIsInstance<AndroidLibraryItem.Artist>().firstOrNull { it.rawId == rawId }
        else current?.header as? AndroidLibraryItem.Artist
    if (liveArtist != null) keptArtist = liveArtist
    val artist = liveArtist ?: keptArtist
    val downloadedTracks = if (onlyDownloaded) {
        downloadedSongsPub?.items.orEmpty().filterIsInstance<AndroidLibraryItem.Track>()
            .filter { it.downloadedArtistRawId == rawId }
    } else emptyList()
    val albums = if (onlyDownloaded) {
        val albumIds = downloadedTracks.mapNotNullTo(mutableSetOf()) { it.albumRawId }
        secondary?.items.orEmpty().filterIsInstance<AndroidLibraryItem.Album>().filter { it.rawId in albumIds }
    } else current?.items.orEmpty().filterIsInstance<AndroidLibraryItem.Album>()
    val looseTracks = if (onlyDownloaded) {
        val listed = albums.mapTo(mutableSetOf()) { it.rawId }
        downloadedTracks.filter { it.albumRawId == null || it.albumRawId !in listed }
    } else emptyList()
    val topSongs = if (onlyDownloaded) null else secondary
    val loaded = if (onlyDownloaded) current != null && secondary != null && downloadedSongsPub != null else current != null
    val listed = if (onlyDownloaded) loaded else current?.itemsState == AndroidLibraryItemsState.Present
    val grid = rememberLazyGridState()
    val heroTitle = remember { DetailHeroTitle() }
    val collapsed = detailHeaderCollapsed(grid, hero = heroTitle)
    val barBehavior = rememberPositionTintedBar { grid.firstVisibleItemIndex > 0 || grid.firstVisibleItemScrollOffset > 0 }
    val resources = libraryResources()
    val target = AndroidLibraryEntity(AndroidLibraryEntityKind.Artist, rawId)
    val outcomeLines = rememberOutcomeLines(session, listOf(target))
    // Playing an artist opens each album first; leaving the screen abandons that, so nothing starts
    // playing after the person has gone, and a second tap while it runs does nothing.
    var collecting by remember(rawId) { mutableStateOf<AutoCloseable?>(null) }
    var note by remember(rawId) { mutableStateOf<String?>(null) }
    DisposableEffect(rawId) { onDispose { collecting?.close() } }
    fun play(publication: AndroidLibraryPublication, shuffle: Boolean) {
        if (collecting != null) return
        note = null
        var finished = false
        val handle = actions.playArtist(publication, shuffle) { result ->
            finished = true
            collecting = null
            note = when (result) {
                ArtistPlayResult.Cancelled -> null
                ArtistPlayResult.Played -> null
                // Some album holds tracks this device could play once it reconnects.
                ArtistPlayResult.NeedsConnection -> resources.getString(SharedR.string.library_plays_on_reconnect)
                ArtistPlayResult.NothingPlayable -> resources.getString(SharedR.string.library_artist_nothing_playable)
            }
        }
        if (!finished) collecting = handle
    }
    val albumCount = if (listed && (!onlyDownloaded || albums.isNotEmpty())) resources.artistAlbumCount(albums.map { it.discographyGroup }) else null
    val artistName = artist?.name ?: downloadedTracks.firstNotNullOfOrNull { it.artistName }.orEmpty()
    Column(Modifier.fillMaxSize().testTag("artist.surface")) {
        TopAppBar(title = { DetailAppBarTitle(artistName.ifBlank { null },
            albumCount,
            collapsed, "artist") }, expandedHeight = detailAppBarHeight(collapsed, artistName.ifBlank { null },
                albumCount),
            modifier = Modifier.testTag("artist.bar").topBarTint(barBehavior), scrollBehavior = barBehavior,
            colors = TopAppBarDefaults.topAppBarColors(scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer),
            navigationIcon = {
                IconButton(onClick = actions.back, modifier = Modifier.testTag("artist.back")) { Icon(DulcetIcons.ArrowBack, stringResource(R.string.action_back)) }
            }, actions = {
                if (artist != null && !onlyDownloaded) {
                    val membership = membershipOf(myLibrary, target)
                    // The + / checkmark of the artist's membership, beside its heart as Apple Music has it.
                    if (membership != null && myLibrary != null) MembershipButton(membership, "artist.library") {
                        myLibrary.toggleMembership(target, membership)
                    }
                    FavouriteButton(artist.favourite == true, "artist.favourite") { session.toggleFavourite(target) }
                    var more by remember { mutableStateOf(false) }
                    Box {
                        IconButton(onClick = { more = true }, modifier = Modifier.testTag("artist.menu")) { Icon(DulcetIcons.MoreVert, stringResource(R.string.playlist_track_menu)) }
                        DropdownMenu(more, { more = false }) {
                            LocalCreateStation.current?.let { create -> CreateStationItem("artist", { more = false }) { create(rawId, artist.name, null) } }
                            PhoneMenuItem(text = { Text(stringResource(if (session.isPinned(artist)) SharedR.string.library_unpin else SharedR.string.library_pin)) },
                                leadingIcon = { Icon(LibraryRowIcons.PushPin, null) }, onClick = { more = false; session.togglePin(artist) }, modifier = Modifier.testTag("artist.pin"))
                        }
                    }
                }
            })
        if (!loaded) { LinearProgressIndicator(Modifier.fillMaxWidth()); return@Column }
        LazyVerticalGrid(if (onlyDownloaded && isLargeText()) GridCells.Fixed(1) else GridCells.Adaptive(DulcetSizes.gridMinCell), Modifier.fillMaxSize().testTag("artist.albums"),
            state = grid,
            contentPadding = PaddingValues(DulcetSpacing.pageGutter),
            horizontalArrangement = Arrangement.spacedBy(DulcetSpacing.cardGap), verticalArrangement = Arrangement.spacedBy(DulcetSpacing.cardGap)) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column(Modifier.bleedKeyline().fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    ConnectionNotices(session, accountNotices = false, local = onlyDownloaded, bottomGap = DulcetSpacing.sectionGap)
                    if (!onlyDownloaded && current != null) ListStatus(current, "artist", session::retry, showFailure = !hasLibraryConnectionFailure(session),
                        noticeBottomGap = DulcetSpacing.sectionGap)
                    if (artistName.isNotBlank()) {
                        LibraryDetailHeader(
                            title = artistName,
                            titleTag = "artist.title",
                            heroTitle = heroTitle,
                            artwork = { ArtistPicture(account, artist?.artworkKey, artistName, modifier = Modifier.detailHeroArt()) },
                            metadata = albumCount,
                            artworkSpacing = DulcetSpacing.l,
                        ) {
                            // Whether anything can play is the tracks' playability, known once each album is
                            // open; if nothing can, the tap says so.
                            PlayShuffleButtons(
                                onPlay = {
                                    if (onlyDownloaded) actions.playTracksFrom(downloadedTracks, null, artistName, false)
                                    else if (albums.isNotEmpty() && current != null) play(current, false)
                                    else actions.playTracksFrom(topSongs?.items.orEmpty(), null, artistName, false)
                                },
                                onShuffle = {
                                    if (onlyDownloaded) actions.playTracksFrom(downloadedTracks, null, artistName, true)
                                    else if (albums.isNotEmpty() && current != null) play(current, true)
                                    else actions.playTracksFrom(topSongs?.items.orEmpty(), null, artistName, true)
                                },
                                enabled = if (onlyDownloaded) downloadedTracks.any { it.canBeQueued() }
                                    else collecting == null && (albums.isNotEmpty() || topSongs?.items.orEmpty().any { it is AndroidLibraryItem.Track && it.canBeQueued() }),
                                tagPrefix = "artist",
                                page = AndroidPlayingSource(AndroidQueueSource.Artist, rawId),
                            )
                        }
                        note?.let { StatementText(it, "artist.note") }
                        if (!onlyDownloaded) OutcomeLines(outcomeLines, target, "artist.outcome")
                    }
                }
            }
            if (onlyDownloaded && albums.isEmpty() && downloadedTracks.isEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    EmptyState(DulcetIcons.Download, stringResource(R.string.album_downloaded_empty),
                        actionLabel = stringResource(R.string.artist_show_all), onAction = { showFull = true },
                        actionTag = "artist.showAll", modifier = Modifier.bleedKeyline().testTag("artist.downloaded.empty"))
                }
            } else {
                val top = topSongs?.items.orEmpty().filterIsInstance<AndroidLibraryItem.Track>()
                if (top.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                    Column(Modifier.bleedKeyline()) {
                        DulcetSectionHeader(stringResource(SharedR.string.library_top_songs), role = SectionRole.Detail,
                            topGap = DulcetSpacing.sectionGap - DulcetSpacing.cardGap,
                            followingRowTopInset = DulcetSpacing.s)
                        top.take(5).forEachIndexed { index, track ->
                            TrackRow(track, index + 1, false, Modifier.fillMaxWidth().testTag("artist.topSongs.$index"), artwork = { Artwork(account, track.artworkKey, track.title.orEmpty(), DulcetSizes.rowArt, entity = ArtworkEntity.Song) }, onUnavailable = {}, rank = index + 1,
                                onFavourite = { session.toggleFavourite(AndroidLibraryEntity(AndroidLibraryEntityKind.Track, track.rawId)) },
                                favouriteTag = "artist.topSongs.$index.favourite",
                                albumArtist = artist?.name,
                                onAddToPlaylist = { actions.addToPlaylist(PlaylistAddition.Songs(listOf(track.rawId), track.title.orEmpty())) },
                                queue = actions.trackQueue(track, null),
                                onOpenAlbum = track.albumRawId?.let { id -> { actions.openAlbum(id) } },
                                onOpenArtist = track.artistRawId?.let { id -> { actions.openArtist(id) } },
                                onClick = { actions.playTracks(top, track.rawId, artistName) })
                        }
                    }
                }
                if (looseTracks.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                    Column(Modifier.bleedKeyline()) {
                        DulcetSectionHeader(stringResource(SharedR.string.search_group_songs), role = SectionRole.Detail,
                            topGap = DulcetSpacing.sectionGap - DulcetSpacing.cardGap, followingRowTopInset = DulcetSpacing.s)
                        looseTracks.forEachIndexed { index, track ->
                            TrackRow(track, index + 1, track.rawId == playingRawId, Modifier.fillMaxWidth().testTag("artist.downloaded.track.$index"),
                                artwork = { Artwork(account, track.artworkKey, track.title.orEmpty(), DulcetSizes.rowArt, entity = ArtworkEntity.Song) },
                                onUnavailable = {}, albumArtist = artistName,
                                onClick = { actions.playTracksFrom(downloadedTracks, track.rawId, artistName, false) })
                        }
                    }
                }
                for (group in listOf("albums", "epsSingles", "compilations", "appearsOn")) {
                    val grouped = albums.withIndex().filter { it.value.discographyGroup == group }
                    if (grouped.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                        DulcetSectionHeader(stringResource(releaseGroupTitle(group)),
                            Modifier.bleedKeyline().testTag("artist.group.$group"), role = SectionRole.Detail,
                            topGap = DulcetSpacing.sectionGap - DulcetSpacing.cardGap, followingRowTopInset = DulcetSpacing.cardGap)
                    }
                    itemsIndexed(grouped, key = { _, album -> album.value.rawId }) { _, indexed ->
                        val album = indexed.value
                        val open: () -> Unit = { if (onlyDownloaded) actions.openDownloadedAlbum(album.rawId) else actions.openAlbum(album.rawId) }
                        if (onlyDownloaded && isLargeText()) RankedAlbumRow(account, album, null, Modifier.bleedKeyline().testTag("artist.album.${indexed.index}"), onClick = open)
                        else AlbumCard(account, album, Modifier.testTag("artist.album.${indexed.index}"),
                            library = if (onlyDownloaded) null else libraryAction(myLibrary, album, "artist.album.${indexed.index}"), omitArtist = true, onClick = open)
                    }
                }
                if (onlyDownloaded) item(span = { GridItemSpan(maxLineSpan) }) {
                    Box(Modifier.fillMaxWidth().padding(vertical = DulcetSpacing.s), contentAlignment = Alignment.Center) {
                        TextButton(onClick = { showFull = true }, modifier = Modifier.testTag("artist.showAll")) {
                            Text(stringResource(R.string.artist_show_all))
                        }
                    }
                }
            }
        }
    }
}

// ---- Genre --------------------------------------------------------------------------------------------

/**
 * One genre's songs (`getSongsByGenre`, windowed, §16.9), as the Apple shells show a genre: its name,
 * how many songs, Play and Shuffle, and the songs, each playing the genre's playable songs from itself.
 * A genre carries no artwork and no heart of its own.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GenreScreen(account: SearchAccount, session: LibrarySession, name: String, playingRawId: String?, actions: PhoneActions,
                         myLibrary: MyLibrarySession? = null) {
    val surface = rememberSurface(session, "genre:$name") { openGenre(name) }
    val publication by surface.state.collectAsState()
    val observation by session.observation.collectAsState()
    val current = publication
    val tracks = current?.items.orEmpty().filterIsInstance<AndroidLibraryItem.Track>()
    val outcomeLines = rememberOutcomeLines(session, tracks.mapNotNull { it.favouriteTarget() })
    var note by remember(name) { mutableStateOf<String?>(null) }
    val resources = libraryResources()
    val list = rememberLazyListState()
    val collapsed = detailHeaderCollapsed(list)
    val barBehavior = rememberPositionTintedBar { list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset > 0 }
    val count = current?.total ?: tracks.size.takeIf { current?.itemsState == AndroidLibraryItemsState.Present }
    ReportListViewport(surface, list, current)
    Column(Modifier.fillMaxSize().testTag("genre.surface").semantics { this[LibraryObservation] = observation }) {
        val countLabel = count?.let { pluralStringResource(R.plurals.album_song_count, it, it) }
        TopAppBar(title = { DetailAppBarTitle(name, countLabel, collapsed, "genre", alwaysShowTitle = true, titleTag = "genre.title") },
            expandedHeight = detailAppBarHeight(collapsed, name, countLabel, alwaysShowTitle = true),
            modifier = Modifier.testTag("genre.bar").topBarTint(barBehavior), scrollBehavior = barBehavior,
            colors = TopAppBarDefaults.topAppBarColors(scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer),
            navigationIcon = {
            IconButton(onClick = actions.back, modifier = Modifier.testTag("genre.back")) {
                Icon(DulcetIcons.ArrowBack, stringResource(R.string.action_back))
            }
        }, actions = {
            var more by remember { mutableStateOf(false) }
            Box {
                IconButton(onClick = { more = true }, modifier = Modifier.testTag("genre.menu")) { Icon(DulcetIcons.MoreVert, stringResource(R.string.playlist_track_menu)) }
                DropdownMenu(more, { more = false }) { PhoneMenuItem(text = { Text(stringResource(R.string.library_refresh)) }, leadingIcon = { Icon(DulcetIcons.Refresh, null) },
                    onClick = { more = false; session.refresh() }, modifier = Modifier.testTag("genre.refresh")) }
            }
        })
        LazyColumn(Modifier.fillMaxSize().testTag("genre.tracks"), state = list) {
            // One header item, so a track's list index is its position plus one (ReportListViewport).
            item {
                Column(Modifier.fillMaxWidth().padding(vertical = DulcetSpacing.s)) {
                    ConnectionNotices(session, accountNotices = false)
                    if (count != null && count > 0) Text(pluralStringResource(R.plurals.album_song_count, count, count),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = DulcetSpacing.pageGutter).testTag("genre.count"))
                    val playable = current?.itemsState == AndroidLibraryItemsState.Present &&
                        tracks.any { it.canBeQueued() }
                    if (current != null && current.itemsState != AndroidLibraryItemsState.Loading) {
                        if (countLabel != null) Spacer(Modifier.height(DulcetSpacing.l))
                        PlayShuffleButtons(
                            onPlay = { note = null; actions.playTracksFrom(tracks, null, name, false) },
                            onShuffle = { note = null; actions.playTracksFrom(tracks, null, name, true) },
                            enabled = playable, tagPrefix = "genre")
                    }
                    Spacer(Modifier.height(DulcetSpacing.s))
                    if (current != null) ListStatus(current, "genre", session::retry, showFailure = !hasLibraryConnectionFailure(session))
                    OutcomeLines(outcomeLines, null, "genre.outcome")
                    note?.let { StatementText(it, "genre.note") }
                }
            }
            itemsIndexed(tracks, key = { _, track -> track.rawId }) { position, track ->
                TrackRow(track, position + 1, track.rawId == playingRawId, Modifier.testTag("genre.track.$position"),
                    artwork = { Artwork(account, track.artworkKey, track.title.orEmpty(), DulcetSizes.rowArt, entity = ArtworkEntity.Song) },
                    onUnavailable = { note = resources.getString(SharedR.string.library_plays_on_reconnect) },
                    onFavourite = { session.toggleFavourite(AndroidLibraryEntity(AndroidLibraryEntityKind.Track, track.rawId)) },
                    favouriteTag = "genre.track.$position.favourite",
                    onAddToPlaylist = { actions.addToPlaylist(PlaylistAddition.Songs(listOf(track.rawId), track.title.orEmpty())) },
                    onOpenAlbum = track.albumRawId?.let { id -> { actions.openAlbum(id) } },
                    onOpenArtist = track.artistRawId?.let { id -> { actions.openArtist(id) } },
                    queue = actions.trackQueue(track, null),
                    library = trackLibraryAction(myLibrary, track)) {
                    note = null
                    actions.playTracksFrom(tracks, track.rawId, name, false)
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

// ---- Shared pieces --------------------------------------------------------------------------------------

/** The one freshness line (§16.14), with "Try again" where a reconnect can help. Null for live content. */
@Composable
internal fun FreshnessLine(freshness: AndroidLibraryFreshness, tag: String, retry: () -> Unit, includeReason: Boolean = true) {
    if (freshness == AndroidLibraryFreshness.Loading) LinearProgressIndicator(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).testTag("$tag.loading"))
}

@Composable
internal fun StatementText(text: String, tag: String) {
    Text(text, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag(tag),
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/**
 * An Add to Library / Remove from Library offered on a card or row (My Library, spec §29.4): [added]
 * draws the check and offers Remove, anything else the + and Add; [tag] is the element's own tag, so
 * the menu item is `$tag.library`. Only ever non-null where the server advertises `dulcetLibrary`.
 * [onCover]: the mark stands on the picture too, wherever the server's music is shown.
 */
internal class MembershipAction(val added: Boolean, val tag: String, val onCover: Boolean = false, val toggle: () -> Unit)

/** A track row's Add to Library / Remove from Library: the membership it shows, and the toggle. */
internal class TrackLibrary(val membership: com.legitimateapps.dulcet.library.MyLibraryMembership, val toggle: () -> Unit)

internal class FavouriteMenuAction(val favourite: Boolean, val tag: String, val toggle: () -> Unit)

@Composable
internal fun AlbumCard(
    account: SearchAccount,
    item: AndroidLibraryItem,
    modifier: Modifier,
    library: MembershipAction? = null,
    favourite: FavouriteMenuAction? = null,
    /** The page is this artist's own: naming them on every card adds nothing, so the subtitle is the year. */
    omitArtist: Boolean = false,
    onClick: () -> Unit,
) {
    val title = item.displayTitle()
    val (artwork, artworkEntity) = when (item) {
        is AndroidLibraryItem.Album -> item.artworkKey to ArtworkEntity.Album
        is AndroidLibraryItem.Artist -> item.artworkKey to ArtworkEntity.Artist
        is AndroidLibraryItem.Track -> item.artworkKey to ArtworkEntity.Song
        is AndroidLibraryItem.Playlist -> item.artworkKey to ArtworkEntity.Playlist
        else -> null to ArtworkEntity.Album
    }
    val subtitle = (item as? AndroidLibraryItem.Album)?.let { album ->
        listOfNotNull(album.artistName.takeUnless { omitArtist }, displayReleaseYear(album.year, album.originalReleaseDate))
            .metadataLine().takeIf { it.isNotBlank() }
    }
    val share = item.collectionToShare()
    AlbumCardVisual(
        title = title,
        subtitle = subtitle,
        modifier = modifier,
        artwork = { Artwork(account, artwork, title, null, Modifier.fillMaxWidth().aspectRatio(1f), artworkEntity) },
        menuItems = if (library == null && favourite == null && share == null) null else ({ closeMenu: () -> Unit ->
            favourite?.let {
                PhoneMenuItem(
                    text = { Text(stringResource(if (it.favourite) R.string.library_favorite_remove else R.string.library_favorite_add)) },
                    leadingIcon = { Icon(if (it.favourite) DulcetIcons.Favourite else DulcetIcons.FavouriteBorder, null) },
                    onClick = { closeMenu(); it.toggle() },
                    modifier = Modifier.testTag(it.tag + ".favourite"),
                )
            }
            library?.let { membership ->
                PhoneMenuItem(
                    text = { Text(stringResource(if (membership.added) SharedR.string.library_remove_from_library else SharedR.string.library_add_to_library)) },
                    leadingIcon = { Icon(if (membership.added) DulcetIcons.Check else DulcetIcons.Add, null) },
                    onClick = { closeMenu(); membership.toggle() },
                    modifier = Modifier.testTag(membership.tag + ".library"),
                )
            }
            ShareSongItem("library.card", share, artwork, closeMenu)
        }),
        moreTag = favourite?.let { it.tag + ".menu" },
        corner = library?.takeIf { it.onCover }?.let { { CoverMembershipButton(it) } },
        onClick = onClick,
    )
}

@Composable
internal fun ArtistRow(
    account: SearchAccount,
    item: AndroidLibraryItem.Artist,
    modifier: Modifier,
    onFavourite: (() -> Unit)? = null,
    favouriteTag: String? = null,
    library: MembershipAction? = null,
    onClick: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val hasMenu = onFavourite != null || library != null
    Box {
        ListItem(
            headlineContent = { WrappedTitleText(item.name, maxLines = 2) },
            supportingContent = {
                val count = item.albumCount
                Text(if (count != null && count > 0) pluralStringResource(R.plurals.library_album_count, count, count)
                    else stringResource(R.string.library_artist_kind))
            },
            leadingContent = { CentredSlot { ArtistPicture(account, item.artworkKey, item.name, DulcetSizes.rowArt) } },
            trailingContent = if (hasMenu) ({ TrailingSlot { IconButton({ menuOpen = true }, Modifier.testTag((library?.tag ?: favouriteTag?.removeSuffix(".favourite") ?: "artist") + ".menu")) {
                Icon(DulcetIcons.MoreVert, stringResource(R.string.playlist_track_menu))
            } } }) else null,
            modifier = modifier.centredSlots().let { base ->
                if (hasMenu) base.combinedClickable(onClick = onClick, onLongClick = { menuOpen = true })
                else base.clickable(onClick = onClick)
            },
        )
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            if (onFavourite != null) PhoneMenuItem(
                text = { Text(stringResource(if (item.favourite == true) R.string.library_favorite_remove else R.string.library_favorite_add)) },
                leadingIcon = { Icon(if (item.favourite == true) DulcetIcons.Favourite else DulcetIcons.FavouriteBorder, null) },
                onClick = { menuOpen = false; onFavourite() }, modifier = Modifier.testTag(favouriteTag ?: "artist.favourite"),
            )
            if (library != null) PhoneMenuItem(
                text = { Text(stringResource(if (library.added) SharedR.string.library_remove_from_library else SharedR.string.library_add_to_library)) },
                leadingIcon = { Icon(if (library.added) DulcetIcons.Check else DulcetIcons.Add, null) },
                onClick = { menuOpen = false; library.toggle() }, modifier = Modifier.testTag(library.tag + ".library"),
            )
        }
    }
}

/**
 * One track. A track this device cannot play offline says so in the row, and a tap on it says why it
 * will not play ([onUnavailable]) instead of doing nothing (§16.14) — the statement comes from the
 * core's playability, never from a guess here.
 */
@Composable
internal fun TrackRow(
    track: AndroidLibraryItem.Track,
    number: Int,
    playing: Boolean,
    modifier: Modifier,
    onUnavailable: () -> Unit,
    onFavourite: (() -> Unit)? = null,
    favouriteTag: String? = null,
    onAddToPlaylist: (() -> Unit)? = null,
    download: TrackDownload? = null,
    queue: TrackQueue? = null,
    onRate: ((Int) -> Unit)? = null,
    library: TrackLibrary? = null,
    /** The row's tag when no favouriteTag names it (a row with no heart, as My Library's). */
    rowTagOverride: String? = null,
    artwork: (@Composable () -> Unit)? = null,
    albumArtist: String? = null,
    compactActions: Boolean = false,
    pin: TrackPin? = null,
    rank: Int? = null,
    onOpenAlbum: (() -> Unit)? = null,
    onOpenArtist: (() -> Unit)? = null,
    /** Off inside Downloads, where every row is downloaded and the glyph says nothing. */
    showDownloaded: Boolean = true,
    /** Keep the status box on a row without a status: the list passes true when any of its rows shows one. */
    reserveStatus: Boolean = false,
    onClick: () -> Unit,
) {
    val unavailable = track.playability == AndroidLibraryPlayability.UnavailableOffline
    val createStation = LocalCreateStation.current
    val resources = libraryResources()
    val rowTag = rowTagOverride ?: favouriteTag?.removeSuffix(".favourite")
    val offeredDownload = if (LocalCanDownload.current || download?.status?.playsOffline == true) download else null
    val status = offeredDownload?.status
    val detail = if (unavailable) resources.getString(SharedR.string.library_not_available_offline)
        else status?.takeIf { !it.playsOffline }?.let { LocalContext.current.resources.downloadLine(it) }
            ?: track.artistName?.takeUnless { it == albumArtist }
    val metadata = listOfNotNull(detail, track.durationMilliseconds?.let(::formatDuration)).metadataLine()
    // A row with art shows its playing glyph in the status box; a numbered row shows it in place of its number.
    val rowStatus = when {
        playing && artwork != null -> RowStatus.Playing
        !playing && showDownloaded && status?.playsOffline == true -> RowStatus.Downloaded
        else -> null
    }
    TrackRowVisual(
        title = resources.trackDisplayTitle(track.title), titleMaxLines = 2,
        supporting = if (metadata.isNotEmpty()) ({ MetadataText(metadata, maxLines = 2, overflow = TextOverflow.Ellipsis) }) else null,
        status = rowStatus, reserveStatus = reserveStatus,
        statusTag = (rowTag ?: "track") + if (rowStatus == RowStatus.Downloaded) ".downloaded" else ".playing",
        leading = artwork, number = track.trackNumber ?: number, rank = rank, modifier = modifier, playing = playing, unavailable = unavailable,
        trailing = if (onFavourite != null || onAddToPlaylist != null || offeredDownload != null || queue != null || onRate != null || library != null || pin != null) ({
            TrackMenu(track, rowTag, onAddToPlaylist, offeredDownload, queue.takeIf { !unavailable }, onRate?.let { TrackRating(track.rating, it) }, library,
                onFavourite = onFavourite, favorite = track.favourite == true, favoriteTag = favouriteTag, pin = pin,
                onOpenAlbum = onOpenAlbum, onOpenArtist = onOpenArtist,
                onStation = createStation?.let { create -> track.artistRawId?.takeIf { !unavailable }?.let { id -> { create(id, track.title.orEmpty(), track.toTrack(create.provider)) } } })
        }) else null,
        onClick = { if (unavailable) onUnavailable() else onClick() },
    )
}

@Composable
internal fun PlayShuffleButtons(onPlay: () -> Unit, onShuffle: () -> Unit, enabled: Boolean, tagPrefix: String,
                                page: AndroidPlayingSource? = null) {
    val playing = LocalPlayingPage.current?.takeIf { it.source == page }
    DetailActionButtons(
        if (playing != null) DetailAction(R.string.action_pause, DulcetIcons.Pause, "$tagPrefix.play", true, playing.pause)
        else DetailAction(R.string.action_play, DulcetIcons.Play, "$tagPrefix.play", enabled, onPlay),
        DetailAction(R.string.action_shuffle, DulcetIcons.Shuffle, "$tagPrefix.shuffle", enabled, onShuffle),
    )
}

/** Cover art from the core repository, with a tonal placeholder while loading or when there is none. */
@Composable
internal fun Artwork(account: SearchAccount, key: String?, title: String, size: Dp?, modifier: Modifier = Modifier,
                     entity: ArtworkEntity = ArtworkEntity.Album) {
    val pixels = size?.let { (it.value * 3).toInt() } ?: 512
    ArtworkFrame(rememberArtwork(account, key, pixels), stringResource(R.string.artwork_description, title), size, modifier, entity)
}

/** An artist's photo, over the first letter of their name while it loads or where there is none. */
@Composable
internal fun ArtistPicture(account: SearchAccount, key: String?, name: String, size: Dp? = null, modifier: Modifier = Modifier) {
    val photo = rememberArtwork(account, key, size?.let { (it.value * 3).toInt() } ?: 512)
    if (photo == null) Monogram(name, size, modifier)
    else ArtworkFrame(photo, stringResource(R.string.artwork_description, name), size, modifier, ArtworkEntity.Artist)
}

@Composable
internal fun Monogram(name: String, size: Dp? = null, modifier: Modifier = Modifier) {
    Box((if (size != null) modifier.size(size) else modifier).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer),
        contentAlignment = Alignment.Center) {
        val initial = name.trim().firstOrNull()?.uppercase()
        if (initial != null) Text(initial, color = MaterialTheme.colorScheme.onSecondaryContainer,
            style = if (size == null) MaterialTheme.typography.displaySmall else MaterialTheme.typography.titleMedium)
        else Icon(DulcetIcons.Person, null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
    }
}

internal fun formatDuration(milliseconds: Long): String {
    val seconds = (milliseconds / 1000).coerceAtLeast(0)
    return "%d:%02d".format(seconds / 60, seconds % 60)
}

/**
 * The card or row's Add/Remove for My Library, or null where the control hides: no source on this
 * screen, a server without the extension, no publication yet, or an item kind (genre, playlist) that
 * membership does not cover.
 */
@Composable
internal fun libraryAction(myLibrary: MyLibrarySession?, item: AndroidLibraryItem, tag: String): MembershipAction? {
    if (myLibrary == null) return null
    val target = item.favouriteTarget() ?: return null
    val membership = membershipOf(myLibrary, target) ?: return null
    return MembershipAction(membership == MyLibraryMembership.Added, tag, onCover = true) { myLibrary.toggleMembership(target, membership) }
}

/** A track row's Add/Remove in its menu, or null where the control hides (see [libraryAction]). */
@Composable
private fun trackLibraryAction(myLibrary: MyLibrarySession?, track: AndroidLibraryItem.Track): TrackLibrary? {
    if (myLibrary == null) return null
    val target = AndroidLibraryEntity(AndroidLibraryEntityKind.Track, track.rawId)
    val membership = membershipOf(myLibrary, target) ?: return null
    return TrackLibrary(membership) { myLibrary.toggleMembership(target, membership) }
}

@Composable
internal fun longDuration(milliseconds: Long): String {
    val minutes = (milliseconds / 60_000).coerceAtLeast(1).toInt()
    return if (minutes < 60) stringResource(R.string.duration_minutes, minutes)
    else stringResource(R.string.duration_hours_minutes, minutes / 60, minutes % 60)
}

/** One track's download on its row: its status, if any, and what the row's menu may ask. */
internal class TrackDownload(
    val status: AndroidDownloadStatus?,
    /** Null when the track has no download (its original file would not play here). */
    val onDownload: (() -> Unit)?,
    val onRemove: () -> Unit,
    val onDownloadNow: (() -> Unit)? = null,
)

/**
 * Play Next and Add to Queue on a row's menu (spec §14.1). Absent for a track that cannot play now:
 * what is added is what a play would queue.
 */
internal class TrackQueue(val onPlayNext: () -> Unit, val onAddToQueue: () -> Unit)

/**
 * A row's rating (§16.20): [value] is the publication's, with any change made here already in it —
 * null when the row does not carry one, which is unknown, never 0 —
 * and [onRate] sets one, 0 removing it. A rating is sent on reconnect, as a heart is, so a track that
 * cannot play offline can still be rated.
 */
internal class TrackRating(val value: Int?, val onRate: (Int) -> Unit)

internal class TrackPin(val pinned: Boolean, val tag: String, val toggle: () -> Unit)

/** The row's context menu: what can be done to one song besides playing it. */
@Composable
private fun TrackMenu(track: AndroidLibraryItem.Track, tag: String?, onAddToPlaylist: (() -> Unit)?, download: TrackDownload? = null, queue: TrackQueue? = null,
                      rating: TrackRating? = null, library: TrackLibrary? = null,
                      onFavourite: (() -> Unit)? = null, favorite: Boolean = false, favoriteTag: String? = null, pin: TrackPin? = null,
                      onOpenAlbum: (() -> Unit)? = null, onOpenArtist: (() -> Unit)? = null, onStation: (() -> Unit)? = null) {
    var open by remember { mutableStateOf(false) }
    var rateOpen by remember { mutableStateOf(false) }
    if (rateOpen && rating != null) RatingDialog(tag ?: "track", rating) { rateOpen = false }
    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.testTag((tag ?: "track") + ".menu")) {
            Icon(DulcetIcons.MoreVert, stringResource(R.string.playlist_track_menu))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (queue != null) QueueInsertionItems(tag ?: "track", { open = false }, queue.onPlayNext, queue.onAddToQueue)
            val hasLibraryOrNavigationActions = onFavourite != null || pin != null || library != null ||
                onAddToPlaylist != null || rating != null || onOpenAlbum != null || onOpenArtist != null
            if (onStation != null) CreateStationItem(tag ?: "track", { open = false }, onStation)
            if ((queue != null || onStation != null) && hasLibraryOrNavigationActions) HorizontalDivider()
            if (onFavourite != null) PhoneMenuItem(
                text = { Text(stringResource(if (favorite) R.string.library_favorite_remove else R.string.library_favorite_add)) },
                leadingIcon = { Icon(if (favorite) DulcetIcons.Favourite else DulcetIcons.FavouriteBorder, null) },
                onClick = { open = false; onFavourite() }, modifier = Modifier.testTag(favoriteTag ?: "track.favourite"))
            if (pin != null) PhoneMenuItem(
                text = { Text(stringResource(if (pin.pinned) SharedR.string.library_unpin else SharedR.string.library_pin)) },
                leadingIcon = { Icon(LibraryRowIcons.PushPin, null) }, onClick = { open = false; pin.toggle() },
                modifier = Modifier.testTag(pin.tag))
            if (library != null) PhoneMenuItem(
                text = {
                    Text(stringResource(if (library.membership == com.legitimateapps.dulcet.library.MyLibraryMembership.Added)
                        SharedR.string.library_remove_from_library else SharedR.string.library_add_to_library))
                },
                leadingIcon = {
                    Icon(if (library.membership == com.legitimateapps.dulcet.library.MyLibraryMembership.Added) DulcetIcons.Check else DulcetIcons.Add, null)
                },
                onClick = { open = false; library.toggle() },
                modifier = Modifier.testTag((tag ?: "track") + ".menu.library"),
            )
            if (onAddToPlaylist != null) PhoneMenuItem(
                text = { Text(stringResource(R.string.playlist_add_to)) },
                leadingIcon = { Icon(DulcetIcons.PlaylistAdd, null) },
                onClick = { open = false; onAddToPlaylist() },
                modifier = Modifier.testTag((tag ?: "track") + ".menu.addToPlaylist"),
            )
            if (rating != null) PhoneMenuItem(
                text = { Text(stringResource(SharedR.string.library_rating_menu)) },
                leadingIcon = { Icon(if ((rating.value ?: 0) > 0) DulcetIcons.Star else DulcetIcons.StarBorder, null) },
                onClick = { open = false; rateOpen = true },
                modifier = Modifier.testTag((tag ?: "track") + ".menu.rate"),
            )
            ShareSongItem((tag ?: "track") + ".menu",
                songToShare(track.title, listOfNotNull(track.artistName), track.albumTitle, track.durationMilliseconds, track.rawId),
                track.artworkKey) { open = false }
            if (onOpenAlbum != null) PhoneMenuItem(
                text = { Text(stringResource(R.string.library_go_to_album)) },
                leadingIcon = { Icon(DulcetIcons.LibraryMusic, null) },
                onClick = { open = false; onOpenAlbum() },
                modifier = Modifier.testTag((tag ?: "track") + ".menu.album"),
            )
            if (onOpenArtist != null) PhoneMenuItem(
                text = { Text(stringResource(R.string.library_go_to_artist)) },
                leadingIcon = { Icon(DulcetIcons.Person, null) },
                onClick = { open = false; onOpenArtist() },
                modifier = Modifier.testTag((tag ?: "track") + ".menu.artist"),
            )
            if (download?.status != null) {
                if (download.status.state == com.legitimateapps.dulcet.core.AndroidDownloadState.WaitingForWiFi && download.onDownloadNow != null) {
                    PhoneMenuItem(
                        text = { Text(stringResource(SharedR.string.download_now)) },
                        leadingIcon = { Icon(DulcetIcons.Download, null) },
                        onClick = { open = false; download.onDownloadNow.invoke() },
                        modifier = Modifier.testTag((tag ?: "track") + ".menu.downloadNow"),
                    )
                } else if ((download.status.needsAttention ||
                        download.status.state == com.legitimateapps.dulcet.core.AndroidDownloadState.WaitingForSpace) &&
                    download.onDownload != null
                ) {
                    PhoneMenuItem(
                        text = { Text(stringResource(SharedR.string.download_track)) },
                        leadingIcon = { Icon(DulcetIcons.Download, null) },
                        onClick = { open = false; download.onDownload.invoke() },
                        modifier = Modifier.testTag((tag ?: "track") + ".menu.download"),
                    )
                }
                if (queue != null || hasLibraryOrNavigationActions) HorizontalDivider()
                PhoneMenuItem(
                    text = { Text(stringResource(SharedR.string.download_track_remove), color = MaterialTheme.colorScheme.error) },
                    leadingIcon = { Icon(DulcetIcons.Delete, null, tint = MaterialTheme.colorScheme.error) },
                    onClick = { open = false; download.onRemove() },
                    modifier = Modifier.testTag((tag ?: "track") + ".menu.removeDownload"),
                )
            } else if (download?.onDownload != null) PhoneMenuItem(
                text = { Text(stringResource(SharedR.string.download_track)) },
                leadingIcon = { Icon(DulcetIcons.Download, null) },
                onClick = { open = false; download.onDownload.invoke() },
                modifier = Modifier.testTag((tag ?: "track") + ".menu.download"),
            )
        }
    }
}

/**
 * The song's stars, from its menu: each tap is a change of its own, shown in the stars and on the row
 * at once and sent like a heart's; Done only closes. Tagged `<tag>.rating` and `<tag>.rating.done`.
 */
@Composable
internal fun RatingDialog(tag: String, rating: TrackRating, close: () -> Unit) {
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(SharedR.string.library_rating)) },
        text = {
            RatingStars(rating.value, rating.onRate, "$tag.rating",
                onColor = MaterialTheme.colorScheme.primary, offColor = MaterialTheme.colorScheme.onSurfaceVariant)
        },
        confirmButton = {
            TextButton(onClick = close, modifier = Modifier.testTag("$tag.rating.done")) {
                Text(stringResource(SharedR.string.library_rating_done))
            }
        },
    )
}

/** Create Station (spec §18.5) as a menu item, tagged `<tag>.menu.station`. */
@Composable
internal fun CreateStationItem(tag: String, close: () -> Unit, onStation: () -> Unit) = PhoneMenuItem(
    text = { Text(stringResource(SharedR.string.station_create)) },
    leadingIcon = { Icon(DulcetIcons.Radio, null) },
    onClick = { close(); onStation() },
    modifier = Modifier.testTag("$tag.menu.station"),
)

/** Play Next and Add to Queue as menu items, tagged `<tag>.menu.playNext` and `<tag>.menu.addToQueue`. */
@Composable
internal fun QueueInsertionItems(tag: String, close: () -> Unit, onPlayNext: () -> Unit, onAddToQueue: () -> Unit) {
    PhoneMenuItem(
        text = { Text(stringResource(SharedR.string.queue_play_next)) },
        leadingIcon = { Icon(DulcetIcons.PlaylistPlay, null) },
        onClick = { close(); onPlayNext() },
        modifier = Modifier.testTag("$tag.menu.playNext"),
    )
    PhoneMenuItem(
        text = { Text(stringResource(SharedR.string.queue_add_to_queue)) },
        leadingIcon = { Icon(DulcetIcons.QueueMusic, null) },
        onClick = { close(); onAddToQueue() },
        modifier = Modifier.testTag("$tag.menu.addToQueue"),
    )
}
