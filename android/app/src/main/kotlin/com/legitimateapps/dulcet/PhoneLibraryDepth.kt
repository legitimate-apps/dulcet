package com.legitimateapps.dulcet

import com.legitimateapps.dulcet.downloads.*
import androidx.compose.ui.platform.LocalContext
import com.legitimateapps.dulcet.library.canBeQueued
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed as gridItemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.legitimateapps.dulcet.core.AndroidLibraryEntity
import com.legitimateapps.dulcet.core.AndroidLibraryEntityKind
import com.legitimateapps.dulcet.core.AndroidLibraryFreshness
import com.legitimateapps.dulcet.core.AndroidLibraryItem
import com.legitimateapps.dulcet.core.AndroidLibraryItemsState
import com.legitimateapps.dulcet.core.AndroidLibraryPlayability
import com.legitimateapps.dulcet.library.*
import com.legitimateapps.dulcet.search.SearchAccount
import com.legitimateapps.dulcet.shared.R as SharedR
import com.legitimateapps.dulcet.ui.ArtworkEntity
import com.legitimateapps.dulcet.ui.DulcetIcons

/**
 * What a sort chip shows for an order the menu names in full. The ascending default drops its "(A–Z)": at the largest font
 * the long label pushed the selected filter chip past the screen's edge and "Downloaded" off it, and the dropdown it opens
 * names the direction. A chosen non-default direction ("Title (Z–A)") keeps its words, so the chip never reads the same
 * for two orders.
 */
internal fun sortChipLabel(label: String): String = label.removeSuffix(" (A–Z)")

@Composable
internal fun titleSortChoices(): List<Pair<String, String>> = listOf(
    "title" to stringResource(R.string.library_sort_title_az),
    "titleDescending" to stringResource(R.string.library_sort_title_za),
)

@Composable
internal fun LibraryPinButton(session: LibrarySession, item: AndroidLibraryItem, tag: String) {
    if (item is AndroidLibraryItem.Playlist && item.local) return
    val depth by session.depth.collectAsState()
    val pinned = depth?.let { session.isPinned(item) } == true
    TextButton(onClick = { session.togglePin(item) }, modifier = Modifier.testTag(tag)) {
        Text(stringResource(if (pinned) SharedR.string.library_unpin else SharedR.string.library_pin))
    }
}

private enum class DownloadedSection(val label: Int) {
    Artists(R.string.library_view_artists),
    Albums(R.string.library_view_albums),
    Songs(SharedR.string.search_group_songs),
}

private const val DOWNLOADED_SECTION_PREF = "downloaded.section"

/** Downloaded on the phone: Artists, Albums and Songs, opening on what was chosen last. */
@Composable
internal fun PhoneDownloadedPage(
    account: SearchAccount,
    session: LibrarySession,
    actions: PhoneActions,
    playingRawId: String?,
    myLibrary: MyLibrarySession? = null,
) {
    val context = LocalContext.current
    val preferences = remember(context) { runCatching { context.getSharedPreferences("dulcet.ui", 0) }.getOrNull() }
    var section by rememberSaveable {
        val saved = preferences?.getString(DOWNLOADED_SECTION_PREF, null)
        mutableStateOf(DownloadedSection.entries.firstOrNull { it.name == saved } ?: DownloadedSection.Songs)
    }
    fun selectSection(next: DownloadedSection) {
        section = next
        runCatching { preferences?.edit()?.putString(DOWNLOADED_SECTION_PREF, next.name)?.apply() }
    }
    val controls = rememberLibraryCategory(session, "downloaded")
    val songsSurface = rememberSurface(session, "downloaded") { openDownloaded() }
    val songsPublication by songsSurface.state.collectAsState()
    val tracks = songsPublication?.items.orEmpty().filterIsInstance<AndroidLibraryItem.Track>()
    val requests = remember(context) { AccountDownloadRequests.of(context) }
    val downloads = rememberDownloadStatuses(requests)
    val lacksSpace = rememberLacksDownloadSpace(requests)
    val depth by session.depth.collectAsState()
    val shown = remember(tracks, controls.sort, controls.filter) {
        projectDownloadedTracks(tracks, controls.sort, controls.filter)
    }
    val title = stringResource(SharedR.string.library_downloads_heading)
    val songsPresent = songsPublication?.freshness != AndroidLibraryFreshness.Loading &&
        songsPublication?.freshness !is AndroidLibraryFreshness.Unavailable &&
        songsPublication?.itemsState == AndroidLibraryItemsState.Present
    if (songsPresent && tracks.isEmpty() && (section != DownloadedSection.Songs || controls.filter in setOf("", "all"))) {
        LazyColumn(Modifier.fillMaxSize()) {
            item {
                ConnectionNotices(session, accountNotices = false, local = true)
                EmptyState(DulcetIcons.Download,
                    stringResource(if (lacksSpace) SharedR.string.download_not_enough_space else R.string.library_empty_downloads),
                    body = if (lacksSpace) null else stringResource(R.string.library_empty_downloads_body),
                    actionLabel = stringResource(R.string.library_empty_downloads_action),
                    onAction = { actions.openRoute("albums") }, actionTag = "library.downloaded.browse",
                    modifier = Modifier.testTag("library.downloaded.empty"), fillsPage = true)
            }
        }
        return
    }
    val shuffleRow: @Composable (List<AndroidLibraryItem.Track>) -> Unit = { queue ->
        if (queue.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(horizontal = DulcetSpacing.pageGutter, vertical = DulcetSpacing.m)) {
            FilledTonalButton(
                onClick = { actions.playTracksFrom(queue, null, title, true) },
                enabled = queue.any { it.canBeQueued() },
                modifier = Modifier.testTag("library.downloaded.shuffleAll"),
            ) {
                Icon(DulcetIcons.Shuffle, contentDescription = null, Modifier.size(com.legitimateapps.dulcet.ui.textScaledIconSize(DulcetSizes.icon)))
                Spacer(Modifier.width(DulcetSpacing.s))
                Text(stringResource(SharedR.string.library_shuffle_all))
            }
        }
    }
    when (section) {
        DownloadedSection.Artists -> {
            val surface = rememberSurface(session, "downloadedArtists") { openDownloadedArtists() }
            val publication by surface.state.collectAsState()
            val artists = publication?.items.orEmpty().filterIsInstance<AndroidLibraryItem.Artist>()
            val names = remember(artists) { artists.map { it.name } }
            val list = rememberLazyListState()
            IndexedListFrame(list, names, enabled = true, skipsArticle = true) { listModifier ->
                LazyColumn(listModifier.testTag("library.downloaded"), state = list, contentPadding = PaddingValues(bottom = DulcetSpacing.xl)) {
                    item {
                        Column {
                            ConnectionNotices(session, accountNotices = false, local = true)
                            DownloadedSectionSwitch(section, ::selectSection)
                            shuffleRow(tracks)
                            if (publication?.itemsState == AndroidLibraryItemsState.Present && artists.isEmpty()) {
                                EmptyState(DulcetIcons.Person, stringResource(R.string.library_empty_artists),
                                    modifier = Modifier.testTag("library.downloaded.artists.empty"))
                            }
                        }
                    }
                    itemsIndexed(artists, key = { _, artist -> artist.rawId }) { position, artist ->
                        val tag = "library.downloaded.artist.$position"
                        ArtistRow(account, artist, Modifier.testTag(tag), library = libraryAction(myLibrary, artist, tag),
                            onFavourite = { session.toggleFavourite(AndroidLibraryEntity(AndroidLibraryEntityKind.Artist, artist.rawId)) },
                            favouriteTag = "$tag.favourite") { actions.openDownloadedArtist(artist.rawId) }
                    }
                }
            }
        }
        DownloadedSection.Albums -> {
            val surface = rememberSurface(session, "downloadedAlbums") { openDownloadedAlbums() }
            val publication by surface.state.collectAsState()
            val albums = publication?.items.orEmpty().filterIsInstance<AndroidLibraryItem.Album>()
            val names = remember(albums) { albums.map { it.title } }
            val grid = rememberLazyGridState()
            IndexedGridFrame(grid, names, enabled = true, skipsArticle = true) { listModifier ->
                LazyVerticalGrid(
                    if (isLargeText()) GridCells.Fixed(1) else GridCells.Adaptive(DulcetSizes.gridMinCell),
                    listModifier.testTag("library.downloaded"), state = grid,
                    contentPadding = PaddingValues(start = DulcetSpacing.pageGutter, end = DulcetSpacing.pageGutter, bottom = if (albums.isEmpty()) 0.dp else DulcetSpacing.l),
                    horizontalArrangement = Arrangement.spacedBy(DulcetSpacing.cardGap), verticalArrangement = Arrangement.spacedBy(DulcetSpacing.cardGap),
                ) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Column(Modifier.bleedKeyline()) {
                            ConnectionNotices(session, accountNotices = false, local = true)
                            DownloadedSectionSwitch(section, ::selectSection)
                            shuffleRow(tracks)
                            if (publication?.itemsState == AndroidLibraryItemsState.Present && albums.isEmpty()) {
                                EmptyState(DulcetIcons.Album, stringResource(R.string.library_empty_albums),
                                    modifier = Modifier.testTag("library.downloaded.albums.empty"))
                            }
                        }
                    }
                    gridItemsIndexed(albums, key = { _, album -> album.rawId }) { position, album ->
                        val tag = "library.downloaded.album.$position"
                        if (isLargeText()) RankedAlbumRow(account, album, null, Modifier.bleedKeyline().testTag(tag)) { actions.openDownloadedAlbum(album.rawId) }
                        else AlbumCard(account, album, Modifier.testTag(tag), library = libraryAction(myLibrary, album, tag)) { actions.openDownloadedAlbum(album.rawId) }
                    }
                }
            }
        }
        DownloadedSection.Songs -> {
            val list = rememberLazyListState()
            val names = remember(shown) { shown.map { it.title.orEmpty() } }
            IndexedListFrame(list, names, CatalogIndex.isAvailableForSongs(controls.sort), skipsArticle = false) { listModifier ->
                LazyColumn(listModifier.testTag("library.downloaded"), state = list, contentPadding = PaddingValues(bottom = DulcetSpacing.xl)) {
                    item {
                        Column {
                            ConnectionNotices(session, accountNotices = false, local = true)
                            DownloadedSectionSwitch(section, ::selectSection)
                            val sorts = titleSortChoices() + listOf(
                                "artist" to stringResource(R.string.library_sort_artist),
                                "mostPlayed" to stringResource(SharedR.string.library_sort_most_played),
                            )
                            LibraryFilterChips(
                                controls.filter, controls::filterChoice, "downloaded", showDownloaded = false,
                                sorts = sorts, selectedSort = controls.sort, onSort = controls::choose,
                            )
                            shuffleRow(shown)
                            songsPublication?.let { LibraryListStatus(it.copy(items = shown), "library.downloaded", session::retry, controls, showFailure = true) }
                        }
                    }
                    itemsIndexed(shown, key = { _, track -> track.rawId }) { position, track ->
                        TrackRow(track, position + 1, track.rawId == playingRawId, Modifier.fillMaxWidth().testTag("library.downloaded.track.$position"),
                            artwork = { Artwork(account, track.artworkKey, track.title.orEmpty(), DulcetSizes.rowArt, entity = ArtworkEntity.Song) },
                            onUnavailable = {},
                            onFavourite = { session.toggleFavourite(AndroidLibraryEntity(AndroidLibraryEntityKind.Track, track.rawId)) },
                            favouriteTag = "library.downloaded.track.$position.favourite",
                            onAddToPlaylist = { actions.addToPlaylist(PlaylistAddition.Songs(listOf(track.rawId), track.title.orEmpty(), track.artworkKey)) },
                            download = TrackDownload(downloads[track.rawId], onDownload = { requests.download(listOf(track)) }.takeIf { track.downloadItem() != null }, onRemove = { requests.remove(listOf(track.rawId)) }),
                            pin = TrackPin(depth?.let { session.isPinned(track) } == true, "library.downloaded.pin.$position") { session.togglePin(track) },
                            queue = actions.trackQueue(track, null),
                            onClick = { actions.playTracksFrom(shown, track.rawId, title, false) })
                    }
                }
            }
        }
    }
}

@Composable
private fun DownloadedSectionSwitch(section: DownloadedSection, onSelect: (DownloadedSection) -> Unit) {
    val row = rememberLazyListState()
    LazyRow(
        modifier = Modifier.fillMaxWidth().testTag("library.downloaded.sections").chipRowEdges(row),
        state = row,
        contentPadding = PaddingValues(horizontal = DulcetSpacing.pageGutter, vertical = DulcetSpacing.xs),
        horizontalArrangement = Arrangement.spacedBy(DulcetSpacing.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(DownloadedSection.entries, key = { it.name }) { choice ->
            val active = section == choice
            FilterChip(
                selected = active,
                onClick = { onSelect(choice) },
                label = { Text(stringResource(choice.label), maxLines = 1, softWrap = false) },
                leadingIcon = { if (active) Icon(DulcetIcons.Check, null, Modifier.size(DulcetSizes.chipIcon)) },
                modifier = Modifier.testTag("library.downloaded.section.${choice.name.lowercase()}"),
            )
        }
    }
}

/** Local reader views never imply that seen metadata is a full server catalog. */
@Composable
internal fun DeviceSongs(account: SearchAccount, session: LibrarySession, actions: PhoneActions,
                         downloaded: Boolean, playingRawId: String?) {
    if (downloaded) {
        PhoneDownloadedPage(account, session, actions, playingRawId)
        return
    }
    val key = "songs"
    val controls = rememberLibraryCategory(session, key)
    val surface = rememberSurface(session, "$key:${controls.sort}:${controls.filter}") {
        openSongs(controls.sort, controls.filter)
    }
    val publication by surface.state.collectAsState()
    val list = rememberLazyListState()
    ReportListViewport(surface, list, publication)
    val tracks = publication?.items.orEmpty().filterIsInstance<AndroidLibraryItem.Track>()
    val context = LocalContext.current
    val requests = remember(context) { AccountDownloadRequests.of(context) }
    val downloads = rememberDownloadStatuses(requests)
    val depth by session.depth.collectAsState()
    val shuffle = rememberLibraryShuffle(session)
    val connection by session.connection.collectAsState()
    val offline = connection is LibraryConnectionState.Offline || connection is LibraryConnectionState.Saved
    val title = stringResource(SharedR.string.search_group_songs)
    val effectiveSort = publication?.songsOrder?.shown ?: controls.sort
    val names = remember(tracks) { tracks.map { it.title.orEmpty() } }
    IndexedListFrame(list, names, CatalogIndex.isAvailableForSongs(effectiveSort), skipsArticle = false, publication = publication, onJump = surface::jumpToLetter) { listModifier ->
        LazyColumn(listModifier.testTag("library.$key"), state = list, contentPadding = PaddingValues(bottom = DulcetSpacing.xl)) {
            item {
                Column {
                    ConnectionNotices(session, accountNotices = false, local = false)
                    val sorts = publication.songSorts(
                        titleSortChoices() + listOf(
                            "artist" to stringResource(R.string.library_sort_artist),
                            "mostPlayed" to stringResource(SharedR.string.library_sort_most_played),
                        ),
                        stringResource(SharedR.string.library_sort_server_order),
                    )
                    LibraryFilterChips(
                        controls.filter, controls::filterChoice, key, showDownloaded = true,
                        sorts = sorts,
                        selectedSort = controls.sort, onSort = { if (sorts.size > 1) controls.choose(it) },
                    )
                    if (tracks.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(horizontal = DulcetSpacing.pageGutter, vertical = DulcetSpacing.m)) {
                        FilledTonalButton(onClick = {
                            if (offline) actions.playTracksFrom(tracks, null, title, true)
                            else shuffle.start { actions.playTracksFrom(it, null, title, true) }
                        },
                            enabled = !shuffle.busy && (!offline || tracks.any { it.canBeQueued() }),
                            modifier = Modifier.testTag("library.$key.shuffleAll")) {
                            Icon(DulcetIcons.Shuffle, contentDescription = null, Modifier.size(com.legitimateapps.dulcet.ui.textScaledIconSize(DulcetSizes.icon)))
                            Spacer(Modifier.width(DulcetSpacing.s))
                            Text(stringResource(if (offline) SharedR.string.library_shuffle_available else SharedR.string.library_shuffle_all))
                        }
                    }
                    if (shuffle.failed) StatementText(stringResource(SharedR.string.library_shuffle_failed), "library.$key.shuffle.failed")
                    publication?.let { LibraryListStatus(it, "library.$key", session::retry, controls, showFailure = !hasLibraryConnectionFailure(session)) }
                }
            }
            itemsIndexed(tracks, key = { _, track -> track.rawId }) { position, track ->
                TrackRow(track, position + 1, track.rawId == playingRawId, Modifier.fillMaxWidth().testTag("library.$key.track.$position"),
                    artwork = { Artwork(account, track.artworkKey, track.title.orEmpty(), DulcetSizes.rowArt, entity = ArtworkEntity.Song) },
                    onUnavailable = {},
                    onFavourite = { session.toggleFavourite(AndroidLibraryEntity(AndroidLibraryEntityKind.Track, track.rawId)) },
                    favouriteTag = "library.$key.track.$position.favourite", onAddToPlaylist = { actions.addToPlaylist(PlaylistAddition.Songs(listOf(track.rawId), track.title.orEmpty(), track.artworkKey)) },
                    download = TrackDownload(downloads[track.rawId], onDownload = { requests.download(listOf(track)) }.takeIf { track.downloadItem() != null }, onRemove = { requests.remove(listOf(track.rawId)) }),
                    pin = TrackPin(depth?.let { session.isPinned(track) } == true, "library.$key.pin.$position") { session.togglePin(track) },
                    queue = actions.trackQueue(track, null),
                    onClick = { actions.playTracksFrom(songsRun(tracks, track.rawId), track.rawId, title, false) })
            }
            if (tracks.isNotEmpty() && publication?.growsAtEnd() == true) item {
                Column(Modifier.fillMaxWidth().padding(horizontal = DulcetSpacing.l, vertical = DulcetSpacing.s),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(DulcetSpacing.xs)) {
                    Text(stringResource(R.string.library_filter_loaded_songs),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(onClick = surface::loadMore, modifier = Modifier.testTag("library.$key.loadMore")) {
                        Text(stringResource(SharedR.string.library_load_more))
                    }
                }
            }
        }
    }
}

/** Keep the publication alive outside lazy content that can measure zero before it arrives. */
@Composable
internal fun rememberPinnedItems(session: LibrarySession): List<AndroidLibraryItem> {
    val depth by session.depth.collectAsState()
    if (depth?.pinCount == 0 || depth == null) return emptyList()
    val surface = rememberSurface(session, "pinned") { openPinned() }
    val publication by surface.state.collectAsState()
    return publication?.items.orEmpty()
}

@Composable
internal fun LibraryPins(account: SearchAccount, session: LibrarySession, actions: PhoneActions) {
    LibraryPins(account, session, actions, rememberPinnedItems(session))
}

@Composable
internal fun LibraryPins(account: SearchAccount, session: LibrarySession, actions: PhoneActions, items: List<AndroidLibraryItem>) {
    if (items.isEmpty()) return
    val pinned = stringResource(SharedR.string.library_pinned)
    Column(Modifier.fillMaxWidth().testTag("library.pinned")) {
        DulcetSectionHeader(stringResource(SharedR.string.library_pinned))
        LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            itemsIndexed(items, key = { _, item -> item.pinKind() + item.rawId }) { index, item ->
                Column(Modifier.width(220.dp)) {
                    ListItem(headlineContent = { Text(item.displayTitle()) }, supportingContent = { Text(item.subtitle().orEmpty()) },
                        modifier = Modifier.fillMaxWidth().testTag("library.pinned.item.$index").clickable {
                            when (item) {
                                is AndroidLibraryItem.Album -> actions.openAlbum(item.rawId)
                                is AndroidLibraryItem.Artist -> actions.openArtist(item.rawId)
                                is AndroidLibraryItem.Playlist -> actions.openPlaylist(item.rawId)
                                is AndroidLibraryItem.Track -> actions.playTracks(items, item.rawId, pinned)
                                else -> Unit
                            }
                        })
                    LibraryPinButton(session, item, "library.pinned.unpin.$index")
                }
            }
        }
    }
}

internal fun releaseGroupTitle(group: String): Int = when (group) {
    "epsSingles" -> SharedR.string.library_release_eps_singles
    "compilations" -> SharedR.string.library_release_compilations
    "appearsOn" -> SharedR.string.library_release_appears_on
    else -> SharedR.string.library_release_albums
}
