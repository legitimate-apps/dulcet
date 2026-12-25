package com.legitimateapps.dulcet

import com.legitimateapps.dulcet.library.canBeQueued
import com.legitimateapps.dulcet.library.songsRun
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.legitimateapps.dulcet.core.AndroidLibraryEntity
import com.legitimateapps.dulcet.core.AndroidLibraryEntityKind
import com.legitimateapps.dulcet.core.AndroidLibraryItem
import com.legitimateapps.dulcet.library.rememberStatedConnection
import com.legitimateapps.dulcet.library.rememberLibraryCategory
import com.legitimateapps.dulcet.library.LibrarySession
import com.legitimateapps.dulcet.library.LibraryCategories
import com.legitimateapps.dulcet.library.MyLibraryAlbum
import com.legitimateapps.dulcet.library.MyLibraryArtist
import com.legitimateapps.dulcet.library.MyLibraryAvailability
import com.legitimateapps.dulcet.library.MyLibraryMembership
import com.legitimateapps.dulcet.library.MyLibraryPublication
import com.legitimateapps.dulcet.library.MyLibrarySession
import com.legitimateapps.dulcet.library.MyLibrarySong
import com.legitimateapps.dulcet.library.MyLibrarySort
import com.legitimateapps.dulcet.library.MyLibrarySyncState
import com.legitimateapps.dulcet.library.membershipOf
import com.legitimateapps.dulcet.library.toLibraryItem
import com.legitimateapps.dulcet.library.toTrack
import com.legitimateapps.dulcet.library.toggleMembership
import com.legitimateapps.dulcet.search.SearchAccount
import com.legitimateapps.dulcet.shared.R as SharedR
import com.legitimateapps.dulcet.ui.rememberRailState
import com.legitimateapps.dulcet.ui.DulcetIcons
import com.legitimateapps.dulcet.ui.ArtworkEntity

/*
 * My Library on the phone (spec §29.4): what this account added to its library on a server that
 * advertises `dulcetLibrary`, in the Apple Music split — Library beside Browse. Sections: Recently
 * Added, Artists, Albums, Songs, and Playlists, which stay the reader's own screen. The lists are the
 * core's publication, painted as they arrive; add and remove are its optimistic writes. Without the
 * extension this screen is never reachable: PhoneApp does not split the tabs.
 */

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MyLibraryHome(
    account: SearchAccount,
    session: LibrarySession,
    myLibrary: MyLibrarySession,
    actions: PhoneActions,
    wishlist: (@Composable () -> Unit)? = null,
) {
    var route by rememberSaveable { mutableStateOf<String?>(null) }
    val navigation = if (actions.openRoute !== NoPhoneRoute) actions else actions.copy(openRoute = { route = it }, back = { route = null })
    androidx.activity.compose.BackHandler(route != null) { route = null }
    route?.let {
        LibraryRoutePage(it, account, session, navigation, null, myLibrary)
        return
    }
    val publication by myLibrary.state.collectAsState()
    val current = publication
    val list = rememberLazyListState()
    val context = androidx.compose.ui.platform.LocalContext.current
    val folds = remember { LibraryFolds(runCatching { context.getSharedPreferences("dulcet.ui", 0) }.getOrNull()) }
    val hasPins = session.depth.collectAsState().value?.pinCount.let { it != null && it > 0 }
    // The notice may leave the LazyColumn's composition while scrolling. Its grace timer belongs to the page.
    val statedConnection = rememberStatedConnection(session.connection.collectAsState().value)
    val loading = current == null ||
        (current.syncState in setOf(MyLibrarySyncState.Never, MyLibrarySyncState.Syncing) &&
            current.albums.isEmpty() && current.artists.isEmpty() && current.songs.isEmpty())
    LibraryRootFrame(stringResource(R.string.tab_library), "mylibrary.refresh", { myLibrary.refresh() }, list) {
        LazyColumn(Modifier.fillMaxSize().testTag("mylibrary.surface"), state = list,
            contentPadding = PaddingValues(bottom = DulcetSpacing.xl)) {
            item(key = "top") {
                ConnectionNotices(session, accountNotices = true, savedAccount = account, statedConnection = statedConnection)
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth().testTag("mylibrary.loading"))
                Spacer(Modifier.height(DulcetSpacing.s))
            }
            item(key = "mylibrary.heading") {
                LibraryHeading(stringResource(SharedR.string.search_my_library), folds.mine, "mylibrary.fold") { folds.mine = it }
            }
            if (!folds.mine) phoneLibraryDestinations(navigation, LibraryCategories.PhoneList.MyLibrary, mapOf(
                "artists" to (current?.artists?.size ?: 0), "albums" to (current?.albums?.size ?: 0), "songs" to (current?.songs?.size ?: 0),
            ), hidden = if (hasPins) emptySet() else setOf("pinned"), wishlist = wishlist)
            item(key = "server.heading") {
                LibraryHeading(stringResource(SharedR.string.search_server_library), folds.server, "library.fold") { folds.server = it }
            }
            if (!folds.server) phoneLibraryDestinations(navigation, LibraryCategories.PhoneList.Server, current?.server?.let {
                mapOf("playlists" to it.playlists, "artists" to it.artists, "albums" to it.albums, "songs" to it.songs, "genres" to it.genres)
            }.orEmpty())
            val albums = current?.albums.orEmpty().take(RECENT_COUNT)
            if (albums.isNotEmpty()) item(key = "mylibrary.recent") {
                Column {
                    DulcetSectionHeader(stringResource(R.string.my_library_new), Modifier.testTag("mylibrary.recent"))
                    LazyRow(Modifier.testTag("mylibrary.recent.albums"), state = rememberRailState(albums.first().rawId),
                        contentPadding = PaddingValues(horizontal = DulcetSpacing.pageGutter),
                        horizontalArrangement = Arrangement.spacedBy(DulcetSpacing.cardGap)) {
                        itemsIndexed(albums, key = { _, album -> album.rawId }) { index, album ->
                            MyLibraryAlbumCard(account, myLibrary, album, "mylibrary.recent.album.$index", Modifier.railTileWidth()) {
                                actions.openAlbum(album.rawId)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** What is folded on the Library page, kept on this device. */
private class LibraryFolds(private val preferences: android.content.SharedPreferences?) {
    private val states = listOf("library.folded.mine", "library.folded.server").associateWith { mutableStateOf(preferences?.getBoolean(it, false) == true) }
    private fun set(key: String, folded: Boolean) { states.getValue(key).value = folded; preferences?.edit()?.putBoolean(key, folded)?.apply() }
    var mine: Boolean
        get() = states.getValue("library.folded.mine").value
        set(value) = set("library.folded.mine", value)
    var server: Boolean
        get() = states.getValue("library.folded.server").value
        set(value) = set("library.folded.server", value)
}

@Composable
internal fun MyLibraryCollection(account: SearchAccount, session: LibrarySession, myLibrary: MyLibrarySession?, actions: PhoneActions, route: String, playingRawId: String?) {
    if (myLibrary == null) return
    val publication by myLibrary.state.collectAsState()
    val current = publication
    if (current == null) { LinearProgressIndicator(Modifier.fillMaxWidth().testTag("mylibrary.loading")); return }
    val category = when (route) { "myLibraryAlbums" -> "albums"; "myLibraryArtists" -> "artists"; else -> "songs" }
    val controls = rememberLibraryCategory(session, "mylibrary.$category")
    LaunchedEffect(route, controls.sort) {
        myLibrary.setSort(if (controls.sort == "recentlyAdded") MyLibrarySort.RecentlyAdded else MyLibrarySort.Alphabetical)
    }
    val collectionEmpty = when (route) {
        "myLibraryAlbums" -> current.albums.isEmpty()
        "myLibraryArtists" -> current.artists.isEmpty()
        else -> current.songs.isEmpty()
    }
    val header: @Composable () -> Unit = {
        ConnectionNotices(session, accountNotices = false)
        LibraryFilterChips(
            controls.filter, controls::filterChoice, controls.category, showFilters = false,
            sorts = listOf(
                "title" to if (route == "myLibraryArtists") {
                    stringResource(R.string.library_sort_name_az, stringResource(R.string.library_sort_name))
                } else stringResource(R.string.library_sort_title_az),
                "recentlyAdded" to stringResource(SharedR.string.library_sort_recently_added),
            ),
            selectedSort = controls.sort, onSort = controls::choose,
        )
    }
    if (collectionEmpty) {
        LazyColumn(Modifier.fillMaxSize()) {
            item { header() }
            item {
                if (current.syncState in setOf(MyLibrarySyncState.Never, MyLibrarySyncState.Syncing))
                    LinearProgressIndicator(Modifier.fillMaxWidth().testTag("mylibrary.loading"))
                else MyLibraryEmpty(category) { actions.openRoute(if (category == "songs") "songsBrowse" else category) }
            }
        }
        return
    }
    val alphabetical = controls.sort != "recentlyAdded"
    when (route) {
        "myLibraryAlbums" -> MyLibraryAlbums(account, myLibrary, current, actions, alphabetical, header)
        "myLibraryArtists" -> MyLibraryArtists(account, myLibrary, current, actions, alphabetical, header)
        else -> MyLibrarySongs(account, myLibrary, current, actions, playingRawId, alphabetical, header)
    }
}

/** An empty list leads to the server's list of the same kind. */
@Composable
private fun MyLibraryEmpty(category: String, openServer: () -> Unit) {
    val (title, action) = when (category) {
        "albums" -> R.string.my_library_no_albums to R.string.my_library_server_albums
        "artists" -> R.string.my_library_no_artists to R.string.my_library_server_artists
        else -> R.string.my_library_no_songs to R.string.my_library_server_songs
    }
    EmptyState(DulcetIcons.LibraryMusic, stringResource(title), titleTag = "mylibrary.empty",
        actionLabel = stringResource(action), onAction = openServer, actionTag = "mylibrary.browse")
}

private const val RECENT_COUNT = 20

@Composable
private fun MyLibraryArtists(account: SearchAccount, myLibrary: MyLibrarySession, publication: MyLibraryPublication, actions: PhoneActions, alphabetical: Boolean, header: @Composable () -> Unit) {
    val list = rememberLazyListState()
    val names = remember(publication.artists) { publication.artists.map { it.name } }
    IndexedListFrame(list, names, alphabetical, skipsArticle = true) { listModifier ->
        LazyColumn(listModifier.testTag("mylibrary.artists"), state = list) {
            item { header() }
            itemsIndexed(publication.artists, key = { _, artist -> artist.rawId }) { position, artist ->
                MyLibraryArtistRow(account, myLibrary, artist, "mylibrary.artists.$position") { actions.openArtist(artist.rawId) }
            }
        }
    }
}

@Composable
private fun MyLibraryAlbums(account: SearchAccount, myLibrary: MyLibrarySession, publication: MyLibraryPublication, actions: PhoneActions, alphabetical: Boolean, header: @Composable () -> Unit) {
    val grid = rememberLazyGridState()
    val names = remember(publication.albums) { publication.albums.map { it.title } }
    IndexedGridFrame(grid, names, alphabetical, skipsArticle = true) { listModifier ->
        LazyVerticalGrid(GridCells.Adaptive(DulcetSizes.gridMinCell), listModifier.testTag("mylibrary.albums"), state = grid,
            contentPadding = PaddingValues(horizontal = DulcetSpacing.pageGutter),
            horizontalArrangement = Arrangement.spacedBy(DulcetSpacing.cardGap), verticalArrangement = Arrangement.spacedBy(DulcetSpacing.cardGap)) {
            item(span = { GridItemSpan(maxLineSpan) }) { Column(Modifier.bleedKeyline()) { header() } }
            itemsIndexed(publication.albums, key = { _, album -> album.rawId }) { position, album ->
                MyLibraryAlbumCard(account, myLibrary, album, "mylibrary.albums.$position") { actions.openAlbum(album.rawId) }
            }
        }
    }
}

@Composable
private fun MyLibrarySongs(account: SearchAccount, myLibrary: MyLibrarySession, publication: MyLibraryPublication, actions: PhoneActions, playingRawId: String?, alphabetical: Boolean, header: @Composable () -> Unit) {
    val tracks = publication.songs.map(MyLibrarySong::toTrack)
    val list = rememberLazyListState()
    val names = remember(publication.songs) { publication.songs.map { it.title } }
    IndexedListFrame(list, names, alphabetical, skipsArticle = false) { listModifier ->
        LazyColumn(listModifier.testTag("mylibrary.songs"), state = list) {
            item {
                header()
                val source = stringResource(SharedR.string.search_my_library)
                TextButton(onClick = { actions.playTracksFrom(tracks, null, source, true) }, enabled = tracks.any { it.canBeQueued() },
                    modifier = Modifier.testTag("mylibrary.songs.shuffleAll")) { Text(stringResource(SharedR.string.library_shuffle_all)) }
            }
            itemsIndexed(publication.songs, key = { _, song -> song.rawId }) { position, song ->
                MyLibraryTrackRow(account, myLibrary, song, tracks, position, "mylibrary.songs.$position", playingRawId, actions)
            }
        }
    }
}

@Composable
private fun MyLibraryTrackRow(
    account: SearchAccount,
    myLibrary: MyLibrarySession,
    song: MyLibrarySong,
    tracks: List<AndroidLibraryItem.Track>,
    position: Int,
    tag: String,
    playingRawId: String?,
    actions: PhoneActions,
) {
    val track = song.toTrack()
    val target = AndroidLibraryEntity(AndroidLibraryEntityKind.Track, song.rawId)
    val source = stringResource(SharedR.string.search_my_library)
    // Every song in these lists is a member, pending or not; the row's menu removes it.
    TrackRow(track, position + 1, track.rawId == playingRawId, Modifier.testTag(tag),
        onUnavailable = {},
        rowTagOverride = tag,
        artwork = { Artwork(account, track.artworkKey, track.title.orEmpty(), DulcetSizes.rowArt, entity = ArtworkEntity.Song) },
        library = TrackLibrary(MyLibraryMembership.Added) { myLibrary.remove(target) }) {
        actions.playTracks(songsRun(tracks, track.rawId), track.rawId, source)
    }
}

/** An artist of the library: photo, name, album count, and its Remove beside it. */
@Composable
private fun MyLibraryArtistRow(account: SearchAccount, myLibrary: MyLibrarySession, artist: MyLibraryArtist, tag: String, onClick: () -> Unit) {
    val target = AndroidLibraryEntity(AndroidLibraryEntityKind.Artist, artist.rawId)
    ListItem(
        headlineContent = { Text(artist.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            Text(if (artist.albumCount > 0) pluralStringResource(R.plurals.library_album_count, artist.albumCount, artist.albumCount)
                else stringResource(R.string.library_artist_kind))
        },
        leadingContent = { ArtistPicture(account, artist.artworkKey, artist.name, DulcetSizes.rowArt) },
        trailingContent = {
            MembershipButton(MyLibraryMembership.Added, "$tag.library") { myLibrary.remove(target) }
        },
        modifier = Modifier.testTag(tag).clickable(onClick = onClick),
    )
}

/** An album of the library: its card, opening the album; a long press offers Remove (or Add, for one held by its songs). */
@Composable
private fun MyLibraryAlbumCard(account: SearchAccount, myLibrary: MyLibrarySession, album: MyLibraryAlbum, tag: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val target = AndroidLibraryEntity(AndroidLibraryEntityKind.Album, album.rawId)
    val membership = when {
        album.explicitlyAdded -> MyLibraryMembership.Added
        album.memberSongCount > 0 -> MyLibraryMembership.Partial
        else -> MyLibraryMembership.NotAdded
    }
    AlbumCard(account, album.toLibraryItem(), modifier.testTag(tag), library = MembershipAction(membership == MyLibraryMembership.Added, tag) {
        myLibrary.toggleMembership(target, membership)
    }, onClick = onClick)
}

/** The same on a cover, where the disc keeps it legible on any picture. */
@Composable
internal fun CoverMembershipButton(library: MembershipAction) {
    IconButton(library.toggle, Modifier.testTag(library.tag + ".cover").semantics { selected = library.added }) {
        CoverDisc {
            Icon(if (library.added) DulcetIcons.Check else DulcetIcons.Add,
                stringResource(if (library.added) SharedR.string.library_remove_from_library else SharedR.string.library_add_to_library),
                Modifier.size(DulcetSizes.coverMark), tint = if (library.added) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
        }
    }
}

/**
 * The + / checkmark of an item's membership, as Apple Music draws it: the check is in the library
 * (tap removes it), the + adds. Its description is the action, and its state is `selected`.
 */
@Composable
internal fun MembershipButton(membership: MyLibraryMembership, tag: String, onToggle: () -> Unit) {
    val added = membership == MyLibraryMembership.Added
    IconButton(onClick = onToggle, modifier = Modifier.testTag(tag).semantics { selected = added }) {
        Icon(if (added) DulcetIcons.Check else DulcetIcons.Add,
            stringResource(if (added) SharedR.string.library_remove_from_library else SharedR.string.library_add_to_library),
            tint = if (added) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
