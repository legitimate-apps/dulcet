package com.legitimateapps.dulcet

import androidx.compose.material3.LocalTextStyle
import androidx.compose.foundation.gestures.snapping.SnapPosition
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.legitimateapps.dulcet.core.*
import com.legitimateapps.dulcet.library.DiscoverWishlistSession
import com.legitimateapps.dulcet.library.OutsideSong
import com.legitimateapps.dulcet.library.ageWords
import com.legitimateapps.dulcet.library.libraryResources
import com.legitimateapps.dulcet.shared.R as SharedR
import com.legitimateapps.dulcet.ui.DulcetIcons
import com.legitimateapps.dulcet.ui.ArtworkEntity

/** Reads what the shelves from outside show, each time their page comes up. */
@Composable
internal fun ReadOutsideShelves(session: DiscoverWishlistSession): DiscoverPublication? {
    val publication by session.publication.collectAsState()
    val access = publication?.access
    val outsideHost = LocalOutsidePlayback.current
    LaunchedEffect(outsideHost?.services) { outsideHost?.services?.opened() }
    LaunchedEffect(session, access?.requestsAvailable, access?.canReadWishlist) {
        if (access?.requestsAvailable != true) return@LaunchedEffect
        session.refreshHome()
        if (access.canReadWishlist) session.refreshWishlist(WishFilter())
    }
    return publication?.takeIf { it.access.requestsAvailable }
}

/** Shelves of music the server may not have. One stands only once it has something to show, below what is the server's own. */
internal fun LazyListScope.outsideShelves(session: DiscoverWishlistSession, publication: DiscoverPublication?, ids: List<String>, actions: PhoneActions) {
    for (id in ids) {
        val page = publication?.home?.shelves?.firstOrNull { it.id == id }?.page ?: continue
        // New releases are everybody's; here are those by artists the server has.
        val items = listed(id, page.items).filter { id != "newReleases" || it.artistHeld }
        if (items.isEmpty() && page.playlists.isEmpty()) continue
        item(key = "outside:$id") {
            val tag = "discover.shelf.$id"
            Column(Modifier.fillMaxWidth().testTag(tag)) {
                DulcetSectionHeader(shelfTitle(id), onSeeAll = { actions.openRoute("discoverShelf:$id") }, seeAllTag = "$tag.all",
                    seeAllLabel = stringResource(R.string.discover_see_all))
                if (id == "topSongs") {
                    val title = shelfTitle(id)
                    SongColumns("$tag.items", items.size) { index ->
                        ShelfMusicItem(session, items[index], "$tag.item.${items[index].id}", WishSource("shelf", id), actions, rank = index + 1,
                            songs = items, songIndex = index, listTitle = title)
                    }
                    return@Column
                }
                val rail = rememberLazyListState()
                LazyRow(
                    Modifier.fillMaxWidth().testTag("$tag.items"), state = rail,
                    flingBehavior = rememberSnapFlingBehavior(rail, SnapPosition.Start),
                    contentPadding = PaddingValues(horizontal = DulcetSpacing.pageGutter),
                    horizontalArrangement = Arrangement.spacedBy(DulcetSpacing.cardGap),
                ) {
                        items(items, key = { "item:${it.id}" }) { item ->
                            ShelfMusicItem(session, item, "$tag.item.${item.id}", WishSource("shelf", id), actions, Modifier.railTileWidth(), card = true)
                        }
                        items(page.playlists, key = { "playlist:${it.id}" }) { playlist ->
                            ShelfPlaylistRow(session, playlist, "$tag.playlist.${playlist.id}", { actions.openRoute("discoverPlaylist:${playlist.id}") },
                                Modifier.railTileWidth(), card = true)
                        }
                }
            }
        }
    }
}

/** What this person asked for and how it stands. One that came stays for three days. */
internal fun LazyListScope.requestsShelf(session: DiscoverWishlistSession, publication: DiscoverPublication?, actions: PhoneActions, now: Long = System.currentTimeMillis()) {
    val rows = publication?.wishes.orEmpty().filter { row ->
        !row.isRefused && (row.wish?.state != "fulfilled" || (row.wish?.fulfilledAtMillis ?: now) > now - ARRIVED_FOR_MILLIS)
    }
    if (rows.isEmpty()) return
    item(key = "outside:requests") {
        Column(Modifier.fillMaxWidth().testTag("discover.requests")) {
            DulcetSectionHeader(stringResource(R.string.wishlist_title), onSeeAll = { actions.openRoute("wishlist") }, seeAllTag = "discover.requests.all",
                seeAllLabel = stringResource(R.string.discover_see_all))
            LazyRow(contentPadding = PaddingValues(horizontal = DulcetSpacing.pageGutter), horizontalArrangement = Arrangement.spacedBy(DulcetSpacing.cardGap)) {
                items(rows, key = { it.key }) { RequestCard(session, it, actions) }
            }
        }
    }
}

@Composable
private fun RequestCard(session: DiscoverWishlistSession, row: WishRow, actions: PhoneActions) {
    val snapshot = row.wish?.snapshot ?: row.pendingAdd?.snapshot ?: return
    val target = row.wish?.target ?: row.pendingAdd?.target
    val state = row.wish?.state
    val name = wishStateName(row, state ?: "wanted")
    AlbumCardVisual(
        title = snapshot.title, subtitle = snapshot.artist,
        modifier = Modifier.railTileWidth().testTag("discover.request.${row.key}").semantics { stateDescription = name },
        artwork = { DiscoverArtwork(session, snapshot.artworkId, snapshot.title, null, Modifier.fillMaxWidth().aspectRatio(1f),
            entity = if (target?.kind == DiscoverKind.Song) ArtworkEntity.Song else ArtworkEntity.Album) },
        onClick = {
            val arrival = row.wish?.libraryItem
            when {
                state == "fulfilled" && arrival != null -> actions.openDiscoverLibrary(arrival)
                target?.kind == DiscoverKind.Album -> actions.openRoute("discoverAlbum:${target.mbid}")
                else -> actions.openRoute("wishlist:${row.key}")
            }
        },
        captionStatus = if (state == "unavailable") ({ Text(name, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }) else null,
        corner = if (state == "unavailable") null else ({
            Box(Modifier.padding(vertical = DulcetSpacing.s)) { RequestCapsule(asked = state != "fulfilled", drops = false, arrived = state == "fulfilled") }
        }),
    )
}

private const val ARRIVED_FOR_MILLIS = 3L * 24 * 60 * 60 * 1000

/** A little of the next column shows. */
@Composable
internal fun songColumnWidth(): Dp = (LocalConfiguration.current.screenWidthDp.dp - DulcetSpacing.xl * 2).coerceAtMost(DulcetSizes.songColumnMax)

/** What a shelf's own page lists: new releases the server doesn't have, everything else as it comes. */
private fun listed(id: String, items: List<DiscoverItem>) =
    if (id == "newReleases") items.filter { it.availability.status !in setOf("held", "partlyHeld") } else items

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PhoneDiscoverShelf(session: DiscoverWishlistSession, id: String, actions: PhoneActions,
    memory: DiscoverBrowseMemory = remember(session) { DiscoverBrowseMemory() }) {
    var savedPages by rememberSaveable(session, id) { mutableIntStateOf(1) }
    val reader = remember(session, id, memory) { memory.shelf(id) }
    LaunchedEffect(reader.pagesLoaded) { if (reader.pagesLoaded > 0) savedPages = reader.pagesLoaded }
    DisposableEffect(reader, session) { reader.mount(savedPages) { cursor, done -> session.shelf(id, cursor, done) }; onDispose { reader.close() } }
    val page = reader.value
    val publication by session.publication.collectAsState()
    val tag = "discover.shelfList.$id"
    val barList = rememberLazyListState()
    val scrollBehavior = rememberPositionTintedBar { barList.firstVisibleItemIndex > 0 || barList.firstVisibleItemScrollOffset > 0 }
    Column(Modifier.fillMaxSize()) {
        DiscoverShelfBar(shelfTitle(id), actions.back, scrollBehavior = scrollBehavior)
        LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag(tag), state = barList, contentPadding = PaddingValues(DulcetSpacing.pageGutter)) {
            // Keep a first list item across loading. Otherwise the initially visible credit can
            // become the scroll anchor, so inserting the first page opens the list at its tail.
            item("notice") {
                val failure = reader.error ?: page?.refreshError
                val loading = reader.loading || (page == null && failure == null)
                val empty = page != null && page.items.isEmpty() && page.playlists.isEmpty()
                if (hasShelfNotice(page?.age, failure, loading, empty, publication?.connection)) {
                    ShelfNotices("discover.shelf.$id", page?.age, failure, loading, empty,
                        shelfEmpty(id), publication?.connection, retry = reader::refresh)
                }
            }
            val listedItems = listed(id, page?.items.orEmpty())
            itemsIndexed(listedItems, key = { _, item -> item.id }) { index, item ->
                ShelfMusicItem(session, item, "discover.shelf.$id.item.${item.id}", WishSource("shelf", id), actions, Modifier.bleedKeyline(),
                    rank = (index + 1).takeIf { id == "topSongs" || id == "topAlbums" },
                    songs = listedItems.takeIf { id == "topSongs" }, songIndex = index.takeIf { id == "topSongs" },
                    listTitle = shelfTitle(id).takeIf { id == "topSongs" })
            }
            items(page?.playlists.orEmpty(), key = { it.id }) { playlist ->
                ShelfPlaylistRow(session, playlist, "discover.shelf.$id.playlist.${playlist.id}", { actions.openRoute("discoverPlaylist:${playlist.id}") }, Modifier.bleedKeyline())
            }
            if (page?.nextCursor != null) item("more") { ShelfMore("$tag.more", reader.loading, reader::more) }
            item("credit") { ShelfCredit() }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PhoneDiscoverPlaylist(session: DiscoverWishlistSession, mbid: String, actions: PhoneActions,
    memory: DiscoverBrowseMemory = remember(session) { DiscoverBrowseMemory() },
    playMatches: ((String, List<DiscoverItem>, Boolean) -> Unit)? = null,
    downloadedOnly: Boolean = false,
    isDownloaded: (DiscoverLibraryRef) -> Boolean = { false },
) {
    var savedPages by rememberSaveable(session, mbid) { mutableIntStateOf(1) }
    val reader = remember(session, mbid, memory) { memory.playlist(mbid) }
    LaunchedEffect(reader.pagesLoaded) { if (reader.pagesLoaded > 0) savedPages = reader.pagesLoaded }
    DisposableEffect(reader, session) { reader.mount(savedPages) { cursor, done -> session.playlist(mbid, cursor, done) }; onDispose { reader.close() } }
    val publication by session.publication.collectAsState()
    val page = reader.value
    val tag = "discover.playlist.$mbid"
    val matchedEntries = page?.entries.orEmpty().mapNotNull { entry ->
        entry.item.takeIf { shelfLibraryRoute(it, publication?.providerInstanceId)?.type == "song" }
    }
    val failure = reader.error ?: page?.refreshError
    val offline = downloadedOnly || publication?.connection == "offline" || failure?.code in setOf("unauthorized", "offline")
    val playableEntries = if (offline) matchedEntries.filter { item ->
        shelfLibraryRoute(item, publication?.providerInstanceId)?.let(isDownloaded) == true
    } else matchedEntries
    val outside = rememberOutsidePlayback(enabled = !offline)
    val allEntries = page?.entries.orEmpty().map { it.item }
    val nothingPlayable = stringResource(SharedR.string.library_nothing_playable)
    var stillOnPage by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { stillOnPage = false } }
    val barList = rememberLazyListState()
    val scrollBehavior = rememberPositionTintedBar { barList.firstVisibleItemIndex > 0 || barList.firstVisibleItemScrollOffset > 0 }
    Column(Modifier.fillMaxSize()) {
        // The hero names the playlist at rest; the bar takes the name over once the hero has left.
        DiscoverShelfBar(page?.summary?.title?.let { if (barList.firstVisibleItemIndex > 0) it else "" }
            ?: stringResource(R.string.discover_top_playlists), actions.back,
            scrollBehavior = scrollBehavior, menuItems = { close ->
                PhoneMenuItem(text = { Text(stringResource(R.string.library_refresh)) },
                    leadingIcon = { Icon(DulcetIcons.Refresh, null) },
                    onClick = { close(); reader.refresh() }, modifier = Modifier.testTag("$tag.refresh"))
            })
        LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag(tag), state = barList, contentPadding = PaddingValues(DulcetSpacing.pageGutter)) {
            item("summary") {
                Column {
                    val empty = page?.entries?.isEmpty() == true
                    if (hasShelfNotice(page?.age, failure, reader.loading, empty, publication?.connection)) {
                        Box(Modifier.padding(bottom = DulcetSpacing.l)) {
                            ShelfNotices(tag, page?.age, failure, reader.loading, empty,
                                stringResource(R.string.discover_empty_playlist), publication?.connection, retry = reader::refresh)
                        }
                    }
                    page?.summary?.let { summary ->
                        LibraryDetailHeader(summary.title, modifier = Modifier.bleedKeyline(), artwork = { DiscoverArtwork(session, summary.artworkId, summary.title, null, Modifier.detailHeroArt(), entity = ArtworkEntity.Playlist) }, subtitle = summary.creator,
                            artworkSpacing = DulcetSpacing.l,
                            metadata = summary.trackCount?.let { pluralStringResource(R.plurals.discover_playlist_songs, it, it) },
                            status = {
                                if (outside == null && matchedEntries.isNotEmpty()) Text(
                                    stringResource(R.string.discover_shelves_partial, matchedEntries.size, summary.trackCount ?: matchedEntries.size),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.testTag("$tag.availability"))
                            },
                            actions = when {
                                outside != null && allEntries.isNotEmpty() -> ({
                                    fun playOutside(shuffle: Boolean) {
                                        val list = allEntries.map { item ->
                                            OutsideSong(item, ref = shelfLibraryRoute(item, outside.provider)?.takeIf { it.type == "song" })
                                        }
                                        outside.songs.play(list, outside.playback, shuffle = shuffle,
                                            source = AndroidQueueSource.Library, name = summary.title,
                                            onStarted = outside.host.openPlayer,
                                            onNothingPlayable = { if (stillOnPage) outside.showNotice(nothingPlayable) })
                                    }
                                    PlayShuffleButtons(
                                        onPlay = { playOutside(false) },
                                        onShuffle = { playOutside(true) },
                                        enabled = true, tagPrefix = tag)
                                })
                                matchedEntries.isNotEmpty() && playMatches != null -> ({
                                    PlayShuffleButtons(
                                        onPlay = { playMatches(summary.title, playableEntries, false) },
                                        onShuffle = { playMatches(summary.title, playableEntries, true) },
                                        enabled = playableEntries.isNotEmpty(), tagPrefix = tag)
                                })
                                else -> null
                            })
                    }
                }
            }
            if (!page?.entries.isNullOrEmpty()) item("songs-title") {
                DulcetSectionHeader(stringResource(R.string.discover_pages_tracks), Modifier.bleedKeyline(),
                    role = SectionRole.Detail)
            }
            itemsIndexed(page?.entries.orEmpty(), key = { _, entry -> entry.position }) { entryIndex, entry ->
                ShelfMusicItem(session, entry.item, "$tag.entry.${entry.position}", WishSource("playlist", mbid), actions, position = entry.position,
                    songs = allEntries, songIndex = entryIndex, listTitle = page?.summary?.title, outsideEnabled = !offline)
            }
            if (page?.nextCursor != null) item("more") { ShelfMore("$tag.more", reader.loading, reader::more) }
            item("credit") { ShelfCredit() }
        }
    }
}

/** Library IDs stay scoped. An external recording has no invented playback or detail route. */
internal fun shelfLibraryRoute(item: DiscoverItem, provider: String?): DiscoverLibraryRef? =
    item.availability.libraryItems.singleOrNull()?.takeIf {
        item.availability.status == "held" && (item.kind != "album" || item.availability.completeness == "known") && it.providerInstanceId == provider && it.type == item.kind
    }

@Composable
private fun ShelfMusicItem(session: DiscoverWishlistSession, item: DiscoverItem, tag: String, source: WishSource,
    actions: PhoneActions, modifier: Modifier = Modifier, card: Boolean = false, position: Int? = null, rank: Int? = null,
    songs: List<DiscoverItem>? = null, songIndex: Int? = null, listTitle: String? = null, outsideEnabled: Boolean = true) {
    val publication by session.publication.collectAsState()
    val state = publication
    val wish = (state?.wishes.orEmpty() + state?.home?.recentWishes.orEmpty()).firstOrNull {
        it.isFor(item.target) && !it.isRefused
    }
    val recognized = item.kind in setOf("artist", "album", "song")
    val local = if (recognized) shelfLibraryRoute(item, state?.providerInstanceId) else null
    val openAlbum: (() -> Unit)? = item.albumTarget?.let { target -> { actions.openRoute("discoverAlbum:${target.mbid}") } }
    val outside = rememberOutsidePlayback(enabled = outsideEnabled && !card && item.kind == "song" && songs != null && songIndex != null)
    val looking = outside != null && outside.isLooking(item)
    val playing = outside != null && outside.isPlaying(item)
    val nothingPlayable = stringResource(SharedR.string.library_nothing_playable)
    var stillOnPage by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { stillOnPage = false } }
    val open: (() -> Unit)? = when {
        outside != null && songs != null && songIndex != null -> ({
            val list = songs.drop(songIndex).map { song ->
                OutsideSong(song, ref = shelfLibraryRoute(song, outside.provider)?.takeIf { it.type == "song" })
            }
            outside.songs.play(list, outside.playback, source = AndroidQueueSource.Library, name = listTitle.orEmpty(),
                onStarted = if (local != null) outside.host.openPlayer else ({}),
                otherwise = openAlbum?.let { go -> { if (stillOnPage) go() } },
                onNothingPlayable = { if (stillOnPage) outside.showNotice(nothingPlayable) })
        })
        local != null -> ({ actions.openDiscoverLibrary(local) })
        item.target != null && item.kind == "artist" -> ({ actions.openRoute("discoverArtist:${item.target!!.mbid}") })
        item.target != null && item.kind == "album" -> ({ actions.openRoute("discoverAlbum:${item.target!!.mbid}") })
        // A song that isn't here opens the album it was found on.
        openAlbum != null -> openAlbum
        else -> null
    }
    var failure by remember(session, tag) { mutableStateOf<DiscoverFailure?>(null) }
    var menuOpen by remember(session, tag) { mutableStateOf(false) }
    val lifetime = remember(session, tag) { ShelfActionLifetime() }
    DisposableEffect(lifetime) { onDispose { lifetime.close() } }
    val explicitLocal = item.availability.libraryItems.firstOrNull { recognized && it.providerInstanceId == state?.providerInstanceId }
    val canReject = recognized && state?.access?.canRejectMatch == true && item.availability.libraryItems.isNotEmpty()
    val hasActions = explicitLocal != null || canReject
    val actionsLabel = stringResource(R.string.discover_item_actions, item.title)
    val menuItems: @Composable (() -> Unit) -> Unit = { close ->
        explicitLocal?.let { ref -> PhoneMenuItem(text = { Text(stringResource(R.string.discover_open_library)) },
            leadingIcon = { Icon(DulcetIcons.LibraryMusic, null) }, onClick = { close(); actions.openDiscoverLibrary(ref) },
            modifier = Modifier.testTag("$tag.openLibrary")) }
        if (canReject) item.availability.libraryItems.forEachIndexed { index, ref -> PhoneMenuItem(
            text = { Text(stringResource(R.string.discover_reject)) }, leadingIcon = { Icon(DulcetIcons.Edit, null) },
            onClick = { close(); session.reject(item, ref, wish?.wish?.id) { if (lifetime.active) failure = (it as? DiscoverResult.Failed)?.error } },
            modifier = Modifier.testTag("$tag.reject.$index")) }
    }
    // A whole artist is never one request: their page lists the albums.
    val canAsk = item.kind != "artist" && item.availability.status != "held" && item.target != null &&
        (wish != null || item.canBeRequested && state?.access?.canAddWish == true)
    var refused by remember(session, tag) { mutableStateOf(false) }
    val request: @Composable () -> Unit = { SearchRequest(session, item, tag, source) { refused = it } }
    val more: @Composable () -> Unit = {
        if (canAsk) request()
        else if (hasActions) Box {
            IconButton({ menuOpen = true }, Modifier.testTag("$tag.menu")) {
                Icon(DulcetIcons.MoreVert, actionsLabel)
            }
            DropdownMenu(menuOpen, { menuOpen = false }) { menuItems { menuOpen = false } }
        }
    }
    val supporting: @Composable () -> Unit = {
        Column {
            item.artist?.let { Text(it, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) }
            DiscoverAvailabilityText(item.availability, "$tag.availability", compact = card)
            if (position != null && item.target == null && item.availability.status !in setOf("held", "partlyHeld")) Text(
                stringResource(R.string.discover_playlist_no_match), Modifier.testTag("$tag.noMatch"),
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            if (position != null && wish?.pending == true) DiscoverSyncLine("$tag.sync")
            (failure ?: wish?.error ?: NOT_SAVED.takeIf { refused })?.let { Text(stringResource(if (it.retryable) R.string.discover_waiting else R.string.discover_not_saved), color = MaterialTheme.colorScheme.error) }
        }
    }
    if (card) {
        AlbumCardVisual(
            title = item.title,
            subtitle = item.artist?.takeUnless { item.kind == "artist" },
            modifier = modifier.testTag(tag),
            artwork = {
                DiscoverArtwork(session, item.artworkId, item.title, null, Modifier.fillMaxWidth().aspectRatio(1f),
                    entity = item.artworkEntity(), loadTag = "$tag.artwork")
            },
            menuItems = menuItems.takeIf { hasActions },
            moreTag = "$tag.menu".takeIf { hasActions && !canAsk },
            moreLabel = actionsLabel,
            moreInset = if (item.kind == "artist") DulcetSpacing.m else 0.dp,
            onClick = open,
            corner = if (canAsk) request else null,
            captionStatus = {
                DiscoverAvailabilityText(item.availability, "$tag.availability", compact = true)
                if (wish?.pending == true) DiscoverSyncLine("$tag.sync")
                (failure ?: wish?.error ?: NOT_SAVED.takeIf { refused })?.let {
                    Text(stringResource(if (it.retryable) R.string.discover_waiting else R.string.discover_not_saved),
                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            },
        )
    } else if (position != null) {
        CuratedEntryRow(position, item.title, supporting, open, modifier.bleedKeyline().testTag(tag),
            playing = playing, looking = looking,
            trailing = more.takeIf { canAsk || hasActions })
    } else {
        val trailing: @Composable () -> Unit = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(DulcetSpacing.xs)) {
                if (playing) RowStatusBox(RowStatus.Playing, "$tag.playing")
                if (wish?.pending == true) DiscoverSyncStatus("$tag.sync")
                more()
            }
        }
        PhoneMediaRow(title = item.title, supporting = supporting,
            leading = {
                val art: @Composable () -> Unit = { Box(Modifier.clearAndSetSemantics {}) {
                    LookingCoverOverlay(looking) {
                        DiscoverArtwork(session, item.artworkId, item.title, DulcetSizes.rowArt, entity = item.artworkEntity())
                    }
                } }
                if (rank == null) art() else RankedLeading(rank, art)
            }, trailing = trailing.takeIf { playing || canAsk || hasActions || wish?.pending == true },
            modifier = modifier.testTag(tag), onClick = open,
            titleColor = if (playing) MaterialTheme.colorScheme.primary else Color.Unspecified,
            titleMaxLines = if (rank != null && !isLargeText()) 1 else 2)
    }
}

private val NOT_SAVED = DiscoverFailure("storage", null, false)

/** Curated rows share Library's numbered song geometry even when a recording has no local match. */
@Composable
internal fun CuratedEntryRow(
    position: Int, title: String, supporting: @Composable () -> Unit, onClick: (() -> Unit)?,
    modifier: Modifier = Modifier, playing: Boolean = false, looking: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
) {
    TrackRowVisual(title, supporting, position, modifier, playing = playing, looking = looking, onClick = onClick, trailing = trailing,
        numberTag = "curated.number")
}

private fun DiscoverItem.artworkEntity(): ArtworkEntity = when (kind) {
    "artist" -> ArtworkEntity.Artist
    "song" -> ArtworkEntity.Song
    "playlist" -> ArtworkEntity.Playlist
    else -> ArtworkEntity.Album
}

private class ShelfActionLifetime {
    var active = true
    fun close() { active = false }
}

@Composable
private fun ShelfPlaylistRow(session: DiscoverWishlistSession, playlist: DiscoverPlaylistSummary, tag: String, open: () -> Unit, modifier: Modifier = Modifier, card: Boolean = false) {
    if (card) {
        AlbumCardVisual(
            title = playlist.title,
            subtitle = playlistMetadata(playlist),
            modifier = modifier.testTag(tag),
            artwork = { DiscoverArtwork(session, playlist.artworkId, playlist.title, null, Modifier.fillMaxWidth().aspectRatio(1f),
                entity = ArtworkEntity.Playlist) },
            onClick = open,
        )
    } else {
        PhoneMediaRow(
            title = playlist.title,
            supporting = { MetadataText(playlistMetadata(playlist), maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
            leading = { DiscoverArtwork(session, playlist.artworkId, playlist.title, DulcetSizes.rowArt, entity = ArtworkEntity.Playlist) },
            modifier = modifier.testTag(tag), onClick = open, titleMaxLines = 2,
        )
    }
}

@Composable
private fun playlistMetadata(value: DiscoverPlaylistSummary): String =
    listOfNotNull(value.creator, value.trackCount?.let { pluralStringResource(R.plurals.discover_playlist_songs, it, it) }).metadataLine()

private fun hasShelfNotice(age: DiscoverAge?, error: DiscoverFailure?, loading: Boolean, empty: Boolean, connection: String?): Boolean =
    age?.isSaved() == true || error != null || loading && age == null || empty && !loading || connection == "offline"

@Composable
private fun ShelfNotices(tag: String, age: DiscoverAge?, error: DiscoverFailure?, loading: Boolean,
    empty: Boolean, emptyText: String, connection: String?, cards: Boolean = false, retry: () -> Unit) {
    val offline = error?.code == "offline" || connection == "offline"
    Column(verticalArrangement = Arrangement.spacedBy(DulcetSpacing.s)) {
        if (offline || error == null && age?.isSaved() == true) DiscoverSavedStatus(age, offline, "$tag.age")
        if (error != null && !offline) {
            val resources = libraryResources()
            val ageLabel = age?.takeIf(DiscoverAge::isSaved)?.let { resources.ageWords(it.asOfMillis()) }
            DiscoverFailureNotice(
                error,
                stringResource(if (age == null) R.string.discover_shelves_failed else R.string.discover_refresh_failed),
                modifier = Modifier.testTag("$tag.error"),
                titleTag = "$tag.error.message",
                body = ageLabel?.let { stringResource(SharedR.string.library_seen_at, it) },
                retryTag = "$tag.retry",
                retry = retry,
                tone = if (age == null || error.code == "unauthorized" || error.code == "forbidden") NoticeTone.Error else NoticeTone.Info,
            )
        }
        if (loading && age == null) DiscoverLoadingRows("$tag.loading", cards, cardWidth = railTileWidthDp())
        if (error == null && empty && !loading) Text(emptyText, Modifier.testTag("$tag.empty"))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DiscoverShelfBar(
    title: String,
    back: (() -> Unit)? = null,
    refresh: (() -> Unit)? = null,
    scrollBehavior: TopAppBarScrollBehavior? = null,
    menuItems: (@Composable (close: () -> Unit) -> Unit)? = null,
) {
    TopAppBar(title = { DetailBarTitleText(title, LocalTextStyle.current, maxLines = 1) },
        expandedHeight = detailAppBarHeight(collapsed = false, title = title, alwaysShowTitle = true), navigationIcon = {
        if (back != null) IconButton(back, Modifier.testTag("discover.back")) { Icon(DulcetIcons.ArrowBack, stringResource(R.string.discover_pages_back)) }
    }, actions = {
        if (refresh != null) IconButton(refresh, Modifier.testTag("discover.home.refresh")) { Icon(DulcetIcons.Refresh, stringResource(R.string.discover_home_refresh)) }
        if (menuItems != null) {
            var expanded by remember(title) { mutableStateOf(false) }
            Box {
                IconButton({ expanded = true }, Modifier.testTag("discover.playlist.more")) {
                    Icon(DulcetIcons.MoreVert, stringResource(R.string.playlist_track_menu))
                }
                DropdownMenu(expanded, { expanded = false }) { menuItems { expanded = false } }
            }
        }
        if (back == null) AccountAvatarAction()
    },
        colors = TopAppBarDefaults.topAppBarColors(scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer),
        scrollBehavior = scrollBehavior)
}
@Composable private fun ShelfCredit() { Text(stringResource(R.string.discover_credit), Modifier.testTag("discover.credit"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
@Composable private fun ShelfMore(tag: String, loading: Boolean, more: () -> Unit) { TextButton(more, Modifier.testTag(tag), enabled = !loading) { Text(stringResource(R.string.discover_more)) } }
@Composable private fun shelfTitle(id: String) = stringResource(when (id) {
    "topSongs" -> R.string.discover_top_songs; "topAlbums" -> R.string.discover_top_albums; "topPlaylists" -> R.string.discover_top_playlists
    "newReleases" -> R.string.discover_new_releases; else -> R.string.discover_similar_artists
})
@Composable private fun shelfEmpty(id: String) = stringResource(when (id) {
    "topPlaylists" -> R.string.discover_empty_playlists
    "similarArtists" -> R.string.discover_empty_similar; else -> R.string.discover_empty_releases
})
