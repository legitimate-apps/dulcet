package com.legitimateapps.dulcet

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed as gridItemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.material3.IconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.legitimateapps.dulcet.library.LibraryCategories
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.draw.rotate
import androidx.compose.foundation.layout.heightIn
import com.legitimateapps.dulcet.core.AndroidAlbumListType
import com.legitimateapps.dulcet.core.AndroidLibraryFreshness
import com.legitimateapps.dulcet.core.AndroidLibraryItem
import com.legitimateapps.dulcet.core.AndroidLibraryItemsState
import com.legitimateapps.dulcet.library.LibraryHomeRowSurface
import com.legitimateapps.dulcet.library.LibrarySession
import com.legitimateapps.dulcet.library.MyLibrarySession
import com.legitimateapps.dulcet.library.displayTitle
import com.legitimateapps.dulcet.library.pinKind
import com.legitimateapps.dulcet.library.rememberSurface
import com.legitimateapps.dulcet.library.subtitle
import com.legitimateapps.dulcet.search.SearchAccount
import com.legitimateapps.dulcet.shared.R as SharedR
import com.legitimateapps.dulcet.ui.DulcetIcons
import com.legitimateapps.dulcet.ui.ArtworkEntity

/*
 * The Library root and the destinations its rows push. Where the server keeps a library for each person, the root has
 * two lists with the same names as everywhere, My Library and Server Library ([MyLibraryHome]); elsewhere it has one.
 */

/** The routes the Library rows push; PhoneApp's router hands them to [LibraryRoutePage]. */
internal val LibraryRouteIds = setOf(
    "albums", "artists", "songs", "songsBrowse", "genres", "downloaded",
    "favourites", "playlists", "myLibraryPlaylists", "serverPlaylists", "pinned",
    "mostPlayed", "recentlyAdded", "recentlyPlayed",
    "myLibraryAlbums", "myLibraryArtists", "myLibrarySongs",
)

/** One pushed Library destination. [route] is one of [LibraryRouteIds]. */
@Composable
internal fun LibraryRoutePage(
    route: String,
    account: SearchAccount,
    session: LibrarySession,
    actions: PhoneActions,
    playingRawId: String?,
    myLibrary: MyLibrarySession?,
) {
    var createPlaylistOpen by rememberSaveable(route) { mutableStateOf(false) }
    val title = when (route) {
        "albums", "myLibraryAlbums" -> R.string.library_view_albums
        "artists", "myLibraryArtists" -> R.string.library_view_artists
        "songs", "songsBrowse", "myLibrarySongs" -> SharedR.string.search_group_songs
        "genres" -> SharedR.string.library_genres
        "downloaded" -> R.string.library_downloads_title
        "favourites" -> R.string.library_favorites_title
        "playlists", "myLibraryPlaylists", "serverPlaylists" -> R.string.library_view_playlists
        else -> null
    }
    when (route) {
        "mostPlayed" -> MostPlayedPage(account, session, actions)
        "recentlyAdded" -> RecentAlbumsPage(account, session, actions, AndroidAlbumListType.Newest, myLibrary)
        "recentlyPlayed" -> RecentAlbumsPage(account, session, actions, AndroidAlbumListType.Recent, myLibrary)
        "pinned" -> PinnedPage(account, session, actions)
        else -> if (title != null) LibraryPage(session, stringResource(title), "library.$route.back", actions.back,
            refreshing = false, onRefresh = session::refresh, line = libraryLine(route, myLibrary),
            toolbarActions = {
                if (route == "playlists" || route == "myLibraryPlaylists" ||
                    (route == "serverPlaylists" && myLibrary?.state?.collectAsState()?.value?.publishesPlaylists == true)) TextButton(
                    onClick = { createPlaylistOpen = true },
                    modifier = Modifier.testTag("library.playlists.new"),
                ) { Text(stringResource(R.string.playlist_new)) }
            }) {
            when (route) {
                "albums" -> AlbumsGrid(account, session, actions, myLibrary)
                "artists" -> ArtistsList(account, session, actions, myLibrary)
                "songs", "songsBrowse" -> DeviceSongs(account, session, actions, false, playingRawId)
                "genres" -> GenresList(session, actions)
                "downloaded" -> PhoneDownloadedPage(account, session, actions, playingRawId, myLibrary)
                "favourites" -> FavouritesList(account, session, actions, playingRawId, myLibrary)
                "playlists" -> PlaylistsList(account, session, actions, createPlaylistOpen) { createPlaylistOpen = it }
                "myLibraryPlaylists" -> PlaylistsList(account, session, actions, createPlaylistOpen, ofServer = false, myLibrary = myLibrary) { createPlaylistOpen = it }
                "serverPlaylists" -> PlaylistsList(account, session, actions, createPlaylistOpen, ofServer = true, myLibrary = myLibrary) { createPlaylistOpen = it }
                else -> MyLibraryCollection(account, session, myLibrary, actions, route, playingRawId)
            }
        }
    }
}

/** Which library a list belongs to, and how much is in it: "Server Library · 4,458 albums". Null where there is only one. */
@Composable
private fun libraryLine(route: String, myLibrary: MyLibrarySession?): String? {
    val library = myLibrary?.state?.collectAsState()?.value ?: return null
    val (mine, count, words) = when (route) {
        "myLibraryArtists" -> Triple(true, library.artists.size, SharedR.plurals.library_count_artists)
        "myLibraryAlbums" -> Triple(true, library.albums.size, SharedR.plurals.library_count_albums)
        "myLibrarySongs" -> Triple(true, library.songs.size, SharedR.plurals.library_count_tracks)
        "myLibraryPlaylists", "downloaded", "favourites" -> Triple(true, null, 0)
        "artists" -> Triple(false, library.server?.artists, SharedR.plurals.library_count_artists)
        "albums" -> Triple(false, library.server?.albums, SharedR.plurals.library_count_albums)
        "songsBrowse" -> Triple(false, library.server?.songs, SharedR.plurals.library_count_tracks)
        "genres" -> Triple(false, library.server?.genres, SharedR.plurals.library_count_genres)
        "serverPlaylists" -> Triple(false, library.server?.playlists, SharedR.plurals.library_count_playlists)
        else -> return null
    }
    val name = stringResource(if (mine) SharedR.string.search_my_library else SharedR.string.search_server_library)
    return if (count == null || count == 0) name else "$name \u00B7 " + pluralStringResource(words, count, java.text.NumberFormat.getIntegerInstance().format(count))
}

/** The rows of one of Library's lists. */
internal fun LazyListScope.phoneLibraryDestinations(
    actions: PhoneActions,
    list: LibraryCategories.PhoneList,
    counts: Map<String, Int> = emptyMap(),
    hidden: Set<String> = emptySet(),
    wishlist: (@Composable () -> Unit)? = null,
) {
    val mine = list == LibraryCategories.PhoneList.MyLibrary
    val prefix = if (mine) "mylibrary" else "library"
    for (id in list.ids - hidden) {
        val key = "$prefix.$id"
        if (id == "wishlist") {
            if (wishlist != null) item(key = key) { wishlist() }
            continue
        }
        item(key = key) {
            val (label, icon) = when (id) {
                "playlists" -> R.string.library_view_playlists to DulcetIcons.QueueMusic
                "artists" -> R.string.library_view_artists to DulcetIcons.Person
                "albums" -> R.string.library_view_albums to DulcetIcons.Album
                "songs" -> SharedR.string.search_group_songs to DulcetIcons.MusicNote
                "genres" -> SharedR.string.library_genres to DulcetIcons.Genre
                "downloaded" -> R.string.library_downloads_title to DulcetIcons.Download
                "favourites" -> R.string.library_favorites_title to DulcetIcons.Favourite
                else -> SharedR.string.library_pinned to LibraryRowIcons.PushPin
            }
            val route = when (id) {
                "playlists" -> when (list) {
                    LibraryCategories.PhoneList.MyLibrary -> "myLibraryPlaylists"
                    LibraryCategories.PhoneList.Server -> "serverPlaylists"
                    LibraryCategories.PhoneList.Only -> id
                }
                "artists" -> if (mine) "myLibraryArtists" else id
                "albums" -> if (mine) "myLibraryAlbums" else id
                "songs" -> if (mine) "myLibrarySongs" else "songsBrowse"
                else -> id
            }
            LibraryRootRow(stringResource(label), icon, "$prefix.view.$id", counts[id]) { actions.openRoute(route) }
        }
    }
}

/** A library's name over its rows. Tapping it folds them away or brings them back. */
@Composable
internal fun LibraryHeading(title: String, folded: Boolean, tag: String, fold: (Boolean) -> Unit) {
    val state = stringResource(if (folded) R.string.library_folded else R.string.library_unfolded)
    Row(
        Modifier.fillMaxWidth().clickable { fold(!folded) }.testTag(tag).heightIn(min = DulcetSizes.touchTarget)
            .semantics(mergeDescendants = true) { heading(); stateDescription = state }
            .padding(horizontal = DulcetSpacing.pageGutter, vertical = DulcetSpacing.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
        val turn by androidx.compose.animation.core.animateFloatAsState(if (folded) -90f else 0f, label = "fold")
        Icon(DulcetIcons.ExpandMore, null, Modifier.rotate(turn), tint = MaterialTheme.colorScheme.primary)
    }
}

/** One root row: a leading icon and a label, the whole row the tap target; no chevron. */
@Composable
internal fun LibraryRootRow(label: String, icon: ImageVector, tag: String, count: Int? = null, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        leadingContent = { Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant) },
        trailingContent = count?.takeIf { it > 0 }?.let { { Text(java.text.NumberFormat.getIntegerInstance().format(it), style = MaterialTheme.typography.bodyMedium) } },
        modifier = Modifier.clickable(onClick = onClick).testTag(tag),
    )
}

/** The icons the root rows need that [DulcetIcons] does not carry. */
internal object LibraryRowIcons {
    val PushPin: ImageVector = icon("PushPin",
        "M16 9V4h1c.55 0 1-.45 1-1s-.45-1-1-1H7c-.55 0-1 .45-1 1s.45 1 1 1h1v5c0 1.66-1.34 3-3 3v2h5.97v7l1 1 1-1v-7H19v-2c-1.66 0-3-1.34-3-3z")
    val TrendingUp: ImageVector = icon("TrendingUp",
        "M16 6l2.29 2.29-4.88 4.88-4-4L2 16.59 3.41 18l6-6 4 4 6.3-6.29L22 12V6z")
    val History: ImageVector = icon("History",
        "M13 3c-4.97 0-9 4.03-9 9H1l3.89 3.89.07.14L9 12H6c0-3.87 3.13-7 7-7s7 3.13 7 7-3.13 7-7 7c-1.93 0-3.68-.79-4.94-2.06l-1.42 1.42C8.27 19.99 10.51 21 13 21c4.97 0 9-4.03 9-9s-4.03-9-9-9zm-1 5v5l4.28 2.54.72-1.21-3.5-2.08V8H12z")
    val Explore: ImageVector = icon("Explore",
        "M12 10.9c-.61 0-1.1.49-1.1 1.1s.49 1.1 1.1 1.1c.61 0 1.1-.49 1.1-1.1s-.49-1.1-1.1-1.1zM12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm2.19 12.19L6 18l3.81-8.19L18 6l-3.81 8.19z")
    val Label: ImageVector = icon("Label",
        "M17.63 5.84C17.27 5.33 16.67 5 16 5L5 5.01C3.9 5.01 3 5.9 3 7v10c0 1.1.9 1.99 2 1.99L16 19c.67 0 1.27-.33 1.63-.84L22 12l-4.37-6.16z")
    val Schedule: ImageVector = icon("Schedule",
        "M11.99 2C6.47 2 2 6.48 2 12s4.47 10 9.99 10C17.52 22 22 17.52 22 12S17.52 2 11.99 2zM12 20c-4.42 0-8-3.58-8-8s3.58-8 8-8 8 3.58 8 8-3.58 8-8 8zm.5-13H11v6l5.25 3.15.75-1.23-4.5-2.67z")

    private fun icon(name: String, path: String): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
            .addPath(addPathNodes(path), fill = SolidColor(androidx.compose.ui.graphics.Color.Black))
            .build()
}

/**
 * "Recently added" under the rows of a server's one list, with a See all that pushes the full destination. Skeletons while loading, hidden once loaded empty or
 * unavailable — the destination's own status says why. The whole page of the row is shown: the
 * conformance scenarios scroll it to a named album.
 */
@Composable
internal fun RecentlyAddedStrip(
    account: SearchAccount,
    row: LibraryHomeRowSurface,
    actions: PhoneActions,
    tagPrefix: String,
) {
    val shelfTitle = stringResource(SharedR.string.library_home_newest)
    val publication by row.surface.state.collectAsState()
    val current = publication
    if (current != null && current.items.isEmpty() && current.freshness != AndroidLibraryFreshness.Loading) return
    Column(Modifier.fillMaxWidth().testTag(tagPrefix)) {
            val showAll = current?.items?.isNotEmpty() == true && current.itemsState == AndroidLibraryItemsState.Present
            DulcetSectionHeader(shelfTitle, onSeeAll = if (showAll) { { actions.openRoute("recentlyAdded") } } else null,
                seeAllTag = "$tagPrefix.seeAll")
            if (current == null || current.items.isEmpty() && current.freshness == AndroidLibraryFreshness.Loading) {
                RowPlaceholder(Modifier.testTag("$tagPrefix.loading"), cardWidth = railTileWidthDp())
                return@Column
            }
            LazyRow(
                Modifier.testTag("$tagPrefix.items"),
                contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                itemsIndexed(current.items, key = { _, item -> item::class.simpleName + item.rawId }) { position, item ->
                    val tag = "$tagPrefix.item.$position"
                    AlbumCard(account, item, Modifier.railTileWidth().testTag(tag)) {
                        when (item) {
                            is AndroidLibraryItem.Album -> actions.openAlbum(item.rawId)
                            is AndroidLibraryItem.Artist -> actions.openArtist(item.rawId)
                            is AndroidLibraryItem.Track ->
                                actions.playTracks(current.items, item.rawId, shelfTitle)
                            else -> Unit
                        }
                    }
                }
            }
        }
}

// ---- Ranked and recent destinations -------------------------------------------------------------------

/**
 * Most Played (A06): the account's frequent albums as a ranked list — the rank in tabular figures
 * before the artwork, never a sort control on a ranking. Empty says the server reports no plays.
 */
@Composable
internal fun MostPlayedPage(account: SearchAccount, session: LibrarySession, actions: PhoneActions) {
    val surface = rememberSurface(session, "albums:Frequent") { openAlbums(AndroidAlbumListType.Frequent) }
    val publication by surface.state.collectAsState()
    val current = publication
    val albums = current?.items.orEmpty().filterIsInstance<AndroidLibraryItem.Album>()
    LibraryPage(
        session, stringResource(SharedR.string.library_home_frequent), "mostPlayed.back", actions.back,
        refreshing = current == null || current.freshness == AndroidLibraryFreshness.Loading, onRefresh = session::refresh,
    ) {
        LazyColumn(Modifier.fillMaxSize().testTag("mostPlayed.list"), contentPadding = PaddingValues(bottom = DulcetSpacing.xl)) {
            item {
                ConnectionNotices(session, accountNotices = false)
                if (current != null) ListStatus(current, "mostPlayed", session::retry, emptyIcon = LibraryRowIcons.TrendingUp,
                    emptyTitle = stringResource(R.string.library_empty_most_played), showFailure = !hasLibraryConnectionFailure(session),
                    emptyBody = stringResource(R.string.library_empty_most_played_body), fillsPage = true)
                Spacer(Modifier.height(DulcetSpacing.xs))
            }
            itemsIndexed(albums, key = { _, album -> album.rawId }) { position, album ->
                RankedAlbumRow(account, album, position + 1, Modifier.testTag("mostPlayed.item.$position"),
                    trailing = { MostPlayedMenu(album, actions, session, position) }) {
                    actions.openAlbum(album.rawId)
                }
            }
        }
    }
}

@Composable
private fun MostPlayedMenu(album: AndroidLibraryItem.Album, actions: PhoneActions, session: LibrarySession, position: Int) {
    val tag = "mostPlayed.item.$position"
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.testTag("$tag.menu")) {
            Icon(DulcetIcons.MoreVert, stringResource(R.string.playlist_track_menu))
        }
        DropdownMenu(open, { open = false }) {
            PhoneMenuItem(text = { Text(stringResource(R.string.library_go_to_album)) },
                leadingIcon = { Icon(DulcetIcons.Album, null) },
                onClick = { open = false; actions.openAlbum(album.rawId) }, modifier = Modifier.testTag("$tag.menu.album"))
            album.artistRawId?.let { id ->
                PhoneMenuItem(text = { Text(stringResource(R.string.library_go_to_artist)) },
                    leadingIcon = { Icon(DulcetIcons.Person, null) },
                    onClick = { open = false; actions.openArtist(id) }, modifier = Modifier.testTag("$tag.menu.artist"))
            }
            val depth by session.depth.collectAsState()
            val pinned = depth?.let { session.isPinned(album) } == true
            PhoneMenuItem(text = { Text(stringResource(if (pinned) SharedR.string.library_unpin else SharedR.string.library_pin)) },
                leadingIcon = { Icon(LibraryRowIcons.PushPin, null) },
                onClick = { open = false; session.togglePin(album) }, modifier = Modifier.testTag("$tag.menu.pin"))
        }
    }
}

/** The reader's recent window, with no competing sort or filters. */
@Composable
internal fun RecentAlbumsPage(account: SearchAccount, session: LibrarySession, actions: PhoneActions, type: AndroidAlbumListType, myLibrary: MyLibrarySession? = null) {
    val surface = rememberSurface(session, "albums:$type") { openAlbums(type) }
    val publication by surface.state.collectAsState()
    val tag = if (type == AndroidAlbumListType.Newest) "recentlyAdded" else "recentlyPlayed"
    LibraryPage(session, stringResource(if (type == AndroidAlbumListType.Newest) SharedR.string.library_home_newest else SharedR.string.library_home_recent),
        "$tag.back", actions.back, publication == null || publication?.freshness == AndroidLibraryFreshness.Loading, session::refresh) {
        val current = publication
        val albums = current?.items.orEmpty().filterIsInstance<AndroidLibraryItem.Album>()
        val header: @Composable () -> Unit = {
            ConnectionNotices(session, accountNotices = false)
            if (current != null) ListStatus(current, tag, session::retry,
                emptyIcon = LibraryRowIcons.History, emptyTitle = stringResource(R.string.library_empty_recently_played),
                showFailure = !hasLibraryConnectionFailure(session), fillsPage = true)
            if (tag == "recentlyAdded") Text(stringResource(R.string.library_newest_first),
                Modifier.fillMaxWidth().padding(horizontal = DulcetSpacing.pageGutter),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (isLargeText()) {
            LazyColumn(Modifier.fillMaxSize().testTag("$tag.list"), contentPadding = PaddingValues(bottom = DulcetSpacing.xl)) {
                item(key = "top") { header(); Spacer(Modifier.height(DulcetSpacing.xs)) }
                itemsIndexed(albums, key = { _, item -> item.rawId }) { index, album ->
                    RankedAlbumRow(account, album, null, Modifier.testTag("$tag.item.$index")) { actions.openAlbum(album.rawId) }
                }
            }
        } else {
            LazyVerticalGrid(GridCells.Adaptive(DulcetSizes.tileWidth), Modifier.fillMaxSize().testTag("$tag.list"),
                contentPadding = PaddingValues(DulcetSpacing.pageGutter),
                horizontalArrangement = Arrangement.spacedBy(DulcetSpacing.cardGap),
                verticalArrangement = Arrangement.spacedBy(DulcetSpacing.cardGap)) {
                item(key = "top", span = { GridItemSpan(maxLineSpan) }) {
                    Column(Modifier.bleedKeyline()) {
                        header()
                        Spacer(Modifier.height(DulcetSpacing.xs))
                    }
                }
                gridItemsIndexed(albums, key = { _, item -> item.rawId }) { index, album ->
                    AlbumCard(account, album, Modifier.testTag("$tag.item.$index"), library = libraryAction(myLibrary, album, "$tag.item.$index")) { actions.openAlbum(album.rawId) }
                }
            }
        }
    }
}

/** One ranked row: the rank in tabular figures before the 56 dp artwork. */
@Composable
internal fun RankedAlbumRow(account: SearchAccount, album: AndroidLibraryItem.Album, rank: Int?, modifier: Modifier,
                            trailing: (@Composable () -> Unit)? = null, onClick: () -> Unit) {
    RankedMediaRow(
        rank = rank, title = album.title, modifier = modifier,
        artwork = { Artwork(account, album.artworkKey, album.title, DulcetSizes.rowArt) },
        supporting = {
            MetadataText(
                listOfNotNull(album.artistName,
                    if (rank != null) album.playCount?.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.library_play_count, it.toInt(), it) }
                    else displayReleaseYear(album.year, album.originalReleaseDate)).metadataLine(),
                maxLines = if (isLargeText()) 2 else 1, overflow = TextOverflow.Ellipsis,
            )
        },
        trailing = trailing, onClick = onClick,
    )
}

// ---- Pinned ---------------------------------------------------------------------------------------------

/**
 * The pinned collection (A41): the device pins as shared rows, Unpin in the row's menu — the loose
 * text button is gone. The root shows a Pinned row only while a pin exists.
 */
@Composable
internal fun PinnedPage(account: SearchAccount, session: LibrarySession, actions: PhoneActions) {
    val depth by session.depth.collectAsState()
    val surface = rememberSurface(session, "pinned") { openPinned() }
    val publication by surface.state.collectAsState()
    val failed = publication?.freshness is com.legitimateapps.dulcet.core.AndroidLibraryFreshness.Unavailable
    val loading = depth == null || (!failed && depth?.pinCount != 0 && (publication == null || publication?.itemsState != com.legitimateapps.dulcet.core.AndroidLibraryItemsState.Present || (publication?.items.isNullOrEmpty() && publication?.freshness == com.legitimateapps.dulcet.core.AndroidLibraryFreshness.Loading)))
    val items = if (depth?.pinCount == 0) emptyList() else publication?.items.orEmpty()
    LibraryPage(
        session, stringResource(SharedR.string.library_pinned), "library.pinned.back", actions.back,
        refreshing = false, onRefresh = session::refresh,
    ) {
        LazyColumn(Modifier.fillMaxSize().testTag("library.pinned"), contentPadding = PaddingValues(bottom = DulcetSpacing.xl)) {
            item { ConnectionNotices(session, accountNotices = false) }
            if (loading) item { LinearProgressIndicator(Modifier.fillMaxWidth().padding(16.dp).testTag("library.pinned.loading")) }
            else if (failed && items.isEmpty()) item { publication?.let { ListStatus(it, "library.pinned", session::retry) } }
            else if (items.isEmpty()) {
                item {
                    EmptyState(
                        LibraryRowIcons.PushPin, stringResource(R.string.library_empty_pinned),
                        body = stringResource(R.string.library_empty_pinned_body),
                        actionLabel = stringResource(R.string.library_empty_downloads_action),
                        onAction = { actions.openRoute("albums") }, actionTag = "library.pinned.browse",
                        modifier = Modifier.testTag("library.pinned.empty"), fillsPage = true,
                    )
                }
            }
            itemsIndexed(items, key = { _, item -> item.pinKind() + ":" + item.rawId }) { index, item ->
                PinnedRow(account, actions, item, index) { session.togglePin(item) }
            }
        }
    }
}

@Composable
internal fun PinnedRow(account: SearchAccount, actions: PhoneActions, item: AndroidLibraryItem, index: Int, onUnpin: () -> Unit) {
    var menuOpen by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    Box {
        val pinned = stringResource(SharedR.string.library_pinned)
        ListItem(
            headlineContent = { WrappedTitleText(item.displayTitle(), maxLines = 2) },
            supportingContent = {
                val subtitle = when (item) {
                    is AndroidLibraryItem.Artist -> item.albumCount?.takeIf { it > 0 }
                        ?.let { pluralStringResource(R.plurals.library_album_count, it, it) }
                    else -> item.subtitle()
                }
                val kind = when (item) {
                    is AndroidLibraryItem.Album -> stringResource(R.string.search_kind_album)
                    is AndroidLibraryItem.Artist -> stringResource(R.string.search_kind_artist)
                    is AndroidLibraryItem.Track -> stringResource(R.string.search_kind_track)
                    is AndroidLibraryItem.Playlist -> stringResource(R.string.restyle_pinned_playlist_kind)
                    else -> null
                }
                MetadataText(listOfNotNull(kind, subtitle).metadataLine(), maxLines = 2, overflow = TextOverflow.Ellipsis)
            },
            leadingContent = { CentredSlot {
                when (item) {
                    is AndroidLibraryItem.Artist -> ArtistPicture(account, item.artworkKey, item.name, DulcetSizes.rowArt)
                    else -> Artwork(account, (item as? AndroidLibraryItem.Album)?.artworkKey
                        ?: (item as? AndroidLibraryItem.Track)?.artworkKey
                        ?: (item as? AndroidLibraryItem.Playlist)?.artworkKey, item.displayTitle(), DulcetSizes.rowArt,
                        entity = when (item) {
                            is AndroidLibraryItem.Album -> ArtworkEntity.Album
                            is AndroidLibraryItem.Track -> ArtworkEntity.Song
                            is AndroidLibraryItem.Playlist -> ArtworkEntity.Playlist
                            else -> ArtworkEntity.Album
                        })
                }
            } },
            trailingContent = { CentredSlot {
                IconButton(onClick = { menuOpen = true }, modifier = Modifier.testTag("library.pinned.item.$index.menu")) {
                    Icon(DulcetIcons.MoreVert, stringResource(R.string.playlist_track_menu))
                }
            } },
            modifier = Modifier.testTag("library.pinned.item.$index").centredSlots().combinedClickable(onLongClick = { menuOpen = true }, onClick = {
                when (item) {
                    is AndroidLibraryItem.Album -> actions.openAlbum(item.rawId)
                    is AndroidLibraryItem.Artist -> actions.openArtist(item.rawId)
                    is AndroidLibraryItem.Playlist -> actions.openPlaylist(item.rawId)
                    is AndroidLibraryItem.Track -> actions.playTracks(listOf(item), item.rawId, pinned)
                    else -> Unit
                }
            }),
        )
        androidx.compose.material3.DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            ShareSongItem("library.pinned.item.$index", item.collectionToShare(),
                (item as? AndroidLibraryItem.Album)?.artworkKey ?: (item as? AndroidLibraryItem.Playlist)?.artworkKey) { menuOpen = false }
            PhoneMenuItem(
                text = { Text(stringResource(SharedR.string.library_unpin)) },
                leadingIcon = { Icon(LibraryRowIcons.PushPin, null) },
                onClick = { menuOpen = false; onUnpin() },
                modifier = Modifier.testTag("library.pinned.unpin.$index"),
            )
        }
    }
}

/** Root app bar and refresh semantics shared by both library modes. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LibraryRootFrame(title: String, refreshTag: String, onRefresh: () -> Unit, list: LazyListState,
                              modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val scroll = rememberPositionTintedBar { list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset > 0 }
    Column(modifier.fillMaxSize().testTag("library.surface")) {
        PhoneRootTopBar(title, scroll)
        PullToRefreshBox(isRefreshing = false, onRefresh = onRefresh, modifier = Modifier.weight(1f).testTag(refreshTag)
            .semantics { customActions = listOf(CustomAccessibilityAction("Refresh") { onRefresh(); true }) }) { content() }
    }
}

/**
 * A pinned bar whose tint follows where the page is, not the scroll deltas that got it there. A list
 * restored to an earlier position, moved by code, or pushed down by a row arriving above it reports no
 * delta, and a stock pinned bar would stay flat over a page that is under it (or tinted over one that
 * has come back to rest). [scrolled] says whether the page is scrolled at all.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun rememberPositionTintedBar(scrolled: () -> Boolean): TopAppBarScrollBehavior {
    val behavior = TopAppBarDefaults.pinnedScrollBehavior()
    val current by rememberUpdatedState(scrolled)
    LaunchedEffect(behavior) {
        snapshotFlow { current() }.collect { under ->
            behavior.state.contentOffset = if (under) -FULLY_UNDER_THE_BAR else 0f
        }
    }
    return behavior
}

private const val FULLY_UNDER_THE_BAR = 10_000f

/** Whether a top bar is drawing its on-scroll colour, read by tests and the tour rather than guessed from pixels. */
internal val TopBarTinted = androidx.compose.ui.semantics.SemanticsPropertyKey<Boolean>("TopBarTinted")

/** A detail page's bar: tinted like every other bar in the app, and saying so to tests. */
@OptIn(ExperimentalMaterial3Api::class)
internal fun Modifier.topBarTint(behavior: TopAppBarScrollBehavior): Modifier =
    semantics { this[TopBarTinted] = behavior.state.overlappedFraction > 0.01f }

/**
 * The tab pages' one top bar: a single row, title and avatar together, tinted once the page is
 * under it. A root page has no back control, so a large bar's first row would stand empty.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PhoneRootTopBar(title: String, scrollBehavior: TopAppBarScrollBehavior) {
    TopAppBar(
        title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        modifier = Modifier.topBarTint(scrollBehavior),
        actions = { AccountAvatarAction() },
        colors = TopAppBarDefaults.topAppBarColors(scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer),
        scrollBehavior = scrollBehavior,
    )
}

/** Pushed library pages share their title, back control and pull-to-refresh behavior. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LibraryPage(session: LibrarySession, title: String, backTag: String, back: () -> Unit,
    refreshing: Boolean, onRefresh: () -> Unit,
    line: String? = null, toolbarActions: @Composable () -> Unit = {}, content: @Composable () -> Unit) {
    val observation by session.observation.collectAsState()
    Column(Modifier.fillMaxSize().testTag("library.surface").semantics { this[com.legitimateapps.dulcet.library.LibraryObservation] = observation }) {
        TopAppBar(expandedHeight = if (line != null && isLargeText()) DulcetSizes.twoLineBarLargeText else TopAppBarDefaults.TopAppBarExpandedHeight, title = {
            Column {
                Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                line?.let { Text(it, Modifier.testTag("library.line"), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }, navigationIcon = {
            IconButton(onClick = back, modifier = Modifier.testTag(backTag)) { Icon(DulcetIcons.ArrowBack, stringResource(R.string.action_back)) }
        }, actions = { toolbarActions() })
        PullToRefreshBox(isRefreshing = false, onRefresh = onRefresh, modifier = Modifier.weight(1f)) { content() }
    }
}
