package com.legitimateapps.dulcet

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import com.legitimateapps.dulcet.core.AndroidQueueSource
import com.legitimateapps.dulcet.core.DiscoverItem
import com.legitimateapps.dulcet.core.DiscoverLibraryRef
import com.legitimateapps.dulcet.core.DiscoverResult
import com.legitimateapps.dulcet.core.WishFilter
import com.legitimateapps.dulcet.core.WishSource
import com.legitimateapps.dulcet.library.DiscoverWishlistSession
import com.legitimateapps.dulcet.library.OutsideSong
import com.legitimateapps.dulcet.search.MissingFromServer
import com.legitimateapps.dulcet.search.SearchPlace
import com.legitimateapps.dulcet.shared.R as SharedR
import com.legitimateapps.dulcet.ui.ArtworkEntity
import com.legitimateapps.dulcet.ui.DulcetIcons
import kotlinx.coroutines.delay

/** My Library or Server Library: which one the field above searches. */
@Composable
internal fun PhoneSearchPlaces(place: SearchPlace, onPlace: (SearchPlace) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = DulcetSpacing.pageGutter).horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(DulcetSpacing.s)) {
        for ((choice, label, tag) in listOf(
            Triple(SearchPlace.MyLibrary, SharedR.string.search_my_library, "search.place.mine"),
            Triple(SearchPlace.ServerLibrary, SharedR.string.search_server_library, "search.place.server"),
        )) {
            FilterChip(place == choice, { onPlace(choice) }, { Text(stringResource(label)) }, Modifier.testTag(tag),
                leadingIcon = if (place == choice) ({ Icon(DulcetIcons.Check, null) }) else null)
        }
    }
}

/** Where Search looks for music the server doesn't have, and what opens one of its pages. */
@Stable
internal class PhoneSearchElsewhere(
    val session: DiscoverWishlistSession,
    val openArtist: (String) -> Unit,
    val openAlbum: (String) -> Unit,
    val openLibrary: (DiscoverLibraryRef) -> Unit = {},
)

/** What the page knows about [query] from outside the server. */
@Stable
internal class PhoneSearchMissing(private val elsewhere: PhoneSearchElsewhere, private val query: String) {
    var items by mutableStateOf<List<DiscoverItem>>(emptyList())
        internal set
    /** Nothing more is coming, the last try included. */
    var settled by mutableStateOf(false)
        internal set
    var failed by mutableStateOf(false)
        internal set
    var showsAll by mutableStateOf(false)
    internal var lastTry by mutableStateOf(false)
    val session get() = elsewhere.session
    fun retry() = session.setQuery(query)
    fun open(item: DiscoverItem): (() -> Unit)? {
        val mbid = item.target?.mbid ?: return null
        return when (item.kind) {
            "artist" -> ({ elsewhere.openArtist(mbid) })
            "album" -> ({ elsewhere.openAlbum(mbid) })
            // A song opens the album it was found on.
            else -> item.albumTarget?.let { album -> { elsewhere.openAlbum(album.mbid) } }
        }
    }

    fun openArtist(item: DiscoverItem): (() -> Unit)? =
        item.artistItem?.let { ref -> { elsewhere.openLibrary(ref) } }
            ?: item.artistTarget?.let { target -> { elsewhere.openArtist(target.mbid) } }
}

/**
 * Asks outside once [query] rests. Other services answer this, so it waits for a longer pause in typing than the
 * server's own search: 0.6 seconds with the reader's own wait. Null [elsewhere] asks nothing.
 */
@Composable
internal fun rememberSearchMissing(elsewhere: PhoneSearchElsewhere?, query: String): PhoneSearchMissing? {
    if (elsewhere == null) return null
    val outsideHost = LocalOutsidePlayback.current
    LaunchedEffect(outsideHost?.services) { outsideHost?.services?.know() }
    val missing = remember(elsewhere.session, query) { PhoneSearchMissing(elsewhere, query) }
    val publication by elsewhere.session.publication.collectAsState()
    LaunchedEffect(missing) {
        delay(PAUSE_MILLIS)
        elsewhere.session.setQuery(query)
        elsewhere.session.refreshWishlist(WishFilter())
        // The catalogue these answers come from is often busy for a moment.
        repeat(RETRIES) {
            delay(BETWEEN_TRIES_MILLIS)
            if (MissingFromServer.isBusy(elsewhere.session.publication.value, query)) elsewhere.session.setQuery(query)
        }
        missing.lastTry = true
    }
    val found = MissingFromServer.inPlace(MissingFromServer.items(publication, query), missing.items.map { it.id })
    val settled = MissingFromServer.isSettled(publication, query) &&
        (missing.lastTry || !MissingFromServer.isBusy(publication, query))
    val failed = settled && found.isEmpty() && publication?.groups?.any { it.error != null } == true
    SideEffect { missing.items = found; missing.settled = settled; missing.failed = failed }
    return missing
}

/** Under what the server has: what it doesn't. One tap asks for it. */
internal fun LazyListScope.missingFromServer(missing: PhoneSearchMissing, above: Set<String> = emptySet()) {
    val items = missing.items.filter { it.id !in above }
    if (items.isEmpty()) {
        if (missing.items.isNotEmpty()) return
        if (missing.failed) item("missing.failed") {
            Row(Modifier.fillMaxWidth().padding(horizontal = DulcetSpacing.pageGutter), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(DulcetSpacing.s)) {
                Text(stringResource(R.string.search_elsewhere_failed), color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(missing::retry, Modifier.testTag("search.elsewhere.retry")) { Text(stringResource(SharedR.string.library_try_again)) }
            }
        } else if (!missing.settled) item("missing.loading") {
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(DulcetSpacing.pageGutter).testTag("search.missing.loading"))
        }
        return
    }
    val shown = if (missing.showsAll) items else items.take(MissingFromServer.SHOWN)
    item("missing.header") {
        DulcetSectionHeader(
            title = stringResource(R.string.search_not_on_server),
            modifier = Modifier.testTag("search.missing"),
            onSeeAll = if (shown.size < items.size) ({ missing.showsAll = true }) else null,
            seeAllTag = "search.missing.more",
            followingRowTopInset = DulcetSpacing.s,
        )
    }
    itemsIndexed(shown, key = { _, item -> "missing:${item.id}" }) { index, item -> MissingRow(missing, item, index) }
}

@Composable
private fun MissingRow(missing: PhoneSearchMissing, item: DiscoverItem, index: Int) {
    val session = missing.session
    val publication by session.publication.collectAsState()
    val access = publication?.access
    val canAsk = access?.canAddWish == true && item.wishable && item.target != null ||
        publication?.wishes?.any { it.isFor(item.target) && !it.isRefused } == true
    var refused by remember(session, item.id) { mutableStateOf(false) }
    val outside = rememberOutsidePlayback(enabled = item.kind == "song")
    val looking = outside != null && outside.isLooking(item)
    val playing = outside != null && outside.isPlaying(item)
    var stillOnPage by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { stillOnPage = false } }
    val openAlbum = missing.open(item)
    val openArtist = missing.openArtist(item)
    val searchName = stringResource(R.string.tab_search)
    val nothingPlayable = stringResource(SharedR.string.library_nothing_playable)
    val onClick: (() -> Unit)? = if (outside != null) ({
        outside.songs.play(
            songs = listOf(OutsideSong(item)),
            playback = outside.playback,
            source = AndroidQueueSource.Search,
            name = searchName,
            otherwise = openAlbum?.let { go -> { if (stillOnPage) go() } },
            onNothingPlayable = { if (stillOnPage) outside.showNotice(nothingPlayable) },
        )
    }) else openAlbum
    var menuOpen by remember(item.id) { mutableStateOf(false) }
    val hasMenu = outside != null && (openAlbum != null || openArtist != null)
    val row: @Composable () -> Unit = {
        PhoneMediaRow(
            title = item.title,
            supporting = {
                val held = item.availability.takeIf { it.status == "partlyHeld" }
                val known = held?.matchedTrackCount; val total = held?.totalTrackCount
                MetadataText(
                    listOfNotNull(
                        stringResource(R.string.discover_not_saved).takeIf { refused },
                        discoverSingularKind(item.kind), item.artist,
                        if (known != null && total != null) stringResource(R.string.restyle_discover_partial, known, total)
                        else displayReleaseYear(item.year, item.releaseDate),
                    ).metadataLine(), maxLines = 2, overflow = TextOverflow.Ellipsis)
            },
            leading = {
                LookingCoverOverlay(looking) {
                    DiscoverArtwork(session, item.artworkId, item.title, DulcetSizes.rowArt, entity = when (item.kind) {
                        "artist" -> ArtworkEntity.Artist
                        "song" -> ArtworkEntity.Song
                        else -> ArtworkEntity.Album
                    })
                }
            },
            trailing = if (canAsk || playing) ({
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(DulcetSpacing.xs)) {
                    if (playing) RowStatusBox(RowStatus.Playing, "search.missing.$index.playing")
                    if (canAsk) SearchRequest(session, item, "$index") { refused = it }
                }
            }) else null,
            modifier = Modifier.testTag("search.missing.$index"),
            onClick = onClick,
            onLongClick = if (hasMenu) ({ menuOpen = true }) else null,
            titleColor = if (playing) MaterialTheme.colorScheme.primary else Color.Unspecified,
            titleMaxLines = if (isLargeText()) 2 else 1,
        )
    }
    if (hasMenu) {
        Box {
            row()
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                if (openAlbum != null) PhoneMenuItem(
                    text = { Text(stringResource(R.string.library_go_to_album)) },
                    leadingIcon = { Icon(DulcetIcons.LibraryMusic, null) },
                    onClick = { menuOpen = false; openAlbum() },
                    modifier = Modifier.testTag("search.missing.$index.album"),
                )
                if (openArtist != null) PhoneMenuItem(
                    text = { Text(stringResource(R.string.library_go_to_artist)) },
                    leadingIcon = { Icon(DulcetIcons.Person, null) },
                    onClick = { menuOpen = false; openArtist() },
                    modifier = Modifier.testTag("search.missing.$index.artist"),
                )
            }
        }
    } else row()
}

/** The albums among these that the page already shows as the server's, by their place there: some of their songs are missing. */
internal fun List<DiscoverItem>.restOf(shown: Set<String>): Map<String, DiscoverItem> = buildMap {
    for (item in this@restOf) if (item.kind == "album" && item.availability.status == "partlyHeld" && item.availability.matchedTrackCount != null)
        item.availability.libraryItems.firstOrNull { it.id in shown }?.let { putIfAbsent(it.id, item) }
}

/** The arrow, or what became of it, in a row of Search. */
@Composable
internal fun SearchRequest(session: DiscoverWishlistSession, item: DiscoverItem, tag: String, source: WishSource = WishSource("search", item.id), refused: (Boolean) -> Unit) {
    val publication by session.publication.collectAsState()
    val access = publication?.access
    val wish = publication?.wishes?.firstOrNull { it.isFor(item.target) && !it.isRefused }
    if (wish != null) PhoneRequestedButton(item.title, wishStateName(wish, wish.wish?.state ?: "requested"), wish.wish?.state,
        remove = if (access?.canRemoveWish == true) ({ session.remove(wish.key) { refused(it is DiscoverResult.Failed) } }) else null,
        modifier = Modifier.testTag("search.requested.$tag"))
    else if (access?.canAddWish == true && item.wishable && item.target != null) PhoneRequestButton(item.title, Modifier.testTag("search.request.$tag")) {
        refused(false); session.add(item, source) { refused(it is DiscoverResult.Failed) }
    }
}

private const val PAUSE_MILLIS = 250L
private const val RETRIES = 4
private const val BETWEEN_TRIES_MILLIS = 1_500L
