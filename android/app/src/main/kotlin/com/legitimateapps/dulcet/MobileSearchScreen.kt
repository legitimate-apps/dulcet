package com.legitimateapps.dulcet

import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import com.legitimateapps.dulcet.core.AndroidDownloadState
import com.legitimateapps.dulcet.core.AndroidLibraryItem
import com.legitimateapps.dulcet.library.rememberWatchedRating
import com.legitimateapps.dulcet.library.rememberWatchedFavourite
import com.legitimateapps.dulcet.library.LibrarySession
import com.legitimateapps.dulcet.downloads.rememberDownloadStatuses
import com.legitimateapps.dulcet.downloads.downloadItem
import com.legitimateapps.dulcet.downloads.AccountDownloadRequests
import com.legitimateapps.dulcet.search.SearchWord
import com.legitimateapps.dulcet.search.SearchWords
import com.legitimateapps.dulcet.search.highlightedLyricLine
import com.legitimateapps.dulcet.search.spokenSearchSubtitle
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.clickable
import androidx.compose.material3.ListItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import com.legitimateapps.dulcet.downloads.LocalCanDownload
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.delay
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import com.legitimateapps.dulcet.library.hostInForeground
import com.legitimateapps.dulcet.core.AndroidLibraryEntity
import com.legitimateapps.dulcet.core.AndroidLibraryEntityKind
import com.legitimateapps.dulcet.core.AndroidLibraryPlayability
import com.legitimateapps.dulcet.core.AndroidLibrarySearchScope
import com.legitimateapps.dulcet.core.AndroidQueueInsertion
import com.legitimateapps.dulcet.core.SearchResultType
import com.legitimateapps.dulcet.library.MyLibrarySession
import com.legitimateapps.dulcet.library.toQueueTrack
import com.legitimateapps.dulcet.library.libraryResources
import com.legitimateapps.dulcet.library.membershipOf
import com.legitimateapps.dulcet.library.toggleMembership
import com.legitimateapps.dulcet.library.searchFailedBody
import com.legitimateapps.dulcet.library.searchScopeLabel
import com.legitimateapps.dulcet.library.trackDisplayTitle
import com.legitimateapps.dulcet.shared.R as SharedR
import com.legitimateapps.dulcet.ui.DulcetIcons
import com.legitimateapps.dulcet.ui.ArtworkEntity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.legitimateapps.dulcet.core.SearchResultItem
import com.legitimateapps.dulcet.search.MissingFromServer
import com.legitimateapps.dulcet.search.SearchAccount
import com.legitimateapps.dulcet.search.SearchPlace
import com.legitimateapps.dulcet.search.SearchHostDependencies
import com.legitimateapps.dulcet.search.SearchEmptyState
import com.legitimateapps.dulcet.search.SearchObservation
import com.legitimateapps.dulcet.search.emptyState
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import com.legitimateapps.dulcet.search.SearchPresenter
import kotlin.math.roundToInt

/**
 * The account's search presenter, kept by the app above its tabs and pages, so a result opened and
 * left with Back finds its query and results as they were. Keyed by the whole account: a changed
 * password or address replaces the process's reader, and a presenter still attached to the old one
 * would never hear from it again.
 */
@Composable
internal fun rememberSearchPresenter(account: SearchAccount, dependencies: SearchHostDependencies): SearchPresenter {
    val context = LocalContext.current
    val foreground = hostInForeground()
    // Turning the phone or a change to dark makes the screen anew; what was typed, and where it was looked for, stay.
    var words by rememberSaveable(account) { mutableStateOf("") }
    var place by rememberSaveable(account) { mutableStateOf(SearchPlace.ServerLibrary) }
    val presenter = remember(account) {
        dependencies.createPresenter(account, context, foreground).also {
            if (words.isNotEmpty()) it.updateQuery(words)
            it.show(place)
        }
    }
    LaunchedEffect(presenter) { presenter.state.collect { words = it.query; place = it.place } }
    DisposableEffect(presenter) {
        onDispose(presenter::close)
    }
    return presenter
}

@Composable
internal fun MobileSearchScreen(
    presenter: SearchPresenter,
    /** An album or artist result opens its library page; a track plays ([SearchActivation]). */
    onActivate: (SearchResultItem) -> Unit,
    account: SearchAccount? = null,
    onPlay: ((SearchResultItem) -> Unit)? = null,
    /** Play Next and Add to Queue for a track result; null disables the items (spec §14.1). */
    onQueue: ((SearchResultItem, AndroidQueueInsertion) -> Unit)? = null,
    /** The person's own library, where the server keeps one: a second place to search, and + on every song and album. */
    myLibrary: MyLibrarySession? = null,
    /** Where to look for what the server doesn't have, while something can be asked for. */
    elsewhere: PhoneSearchElsewhere? = null,
    /** Where a found song's menu leads: a playlist to add it to, its album and its artist. */
    places: SearchedSongPlaces? = null,
) {
    val state by presenter.state.collectAsStateWithLifecycle()
    val recents by presenter.recents.collectAsStateWithLifecycle()
    val recentError by presenter.recentSearchError.collectAsStateWithLifecycle()
    var expanded by remember(state.query) { mutableStateOf(setOf<SearchResultType>()) }
    val createStation = LocalCreateStation.current
    val list = rememberLazyListState()
    // New words and their answer start at the top; a list left to itself would keep its old first row there. Coming back to the page doesn't.
    var startedFor by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(state.query, state.answered) {
        val now = state.query + "\n" + state.answered
        if (startedFor != now) { startedFor = now; list.scrollToItem(0) }
    }
    // The words last sent off with Search or picked from the offered ones. While the field holds others, the person is typing.
    var searched by rememberSaveable { mutableStateOf("") }
    val keyboard = LocalSoftwareKeyboardController.current
    val search = { words: String ->
        if (words != state.query) presenter.updateQuery(words)
        presenter.commitQuery()
        searched = words
        keyboard?.hide()
        Unit
    }
    // The query whose results were read to the end: what was looked for wasn't among them.
    var wentToEnd by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(list, state.query) {
        snapshotFlow { list.lastScrolledForward && !list.canScrollForward }.collect { if (it) wentToEnd = state.query }
    }
    val asksElsewhere = elsewhere != null && state.place == SearchPlace.ServerLibrary &&
        state.answered.trim() == state.query.trim() && MissingFromServer.isWorthAsking(state.query)
    val missing = rememberSearchMissing(elsewhere.takeIf {
        asksElsewhere && state.scope == AndroidLibrarySearchScope.ServerAndDevice &&
            (wentToEnd == state.query || !MissingFromServer.isAnswered(state.rows, state.query))
    }, state.query)
    // Albums of which some songs are here stand once, in their own row; its arrow asks for the rest.
    val rest = missing?.items.orEmpty().restOf(state.rows.filter { it.item.type == SearchResultType.Album }.map { it.item.id.rawId }.toSet())
    // What the server has leads. When it is only alike to what was typed, it waits a moment, so what is really called
    // that goes above it and nothing moves under a finger. The artist stands above both from the start.
    val alike = asksElsewhere && state.rows.isNotEmpty() && !state.holdsAllWords && (missing != null || state.serverPending)
    var missingLeads by remember(state.query) { mutableStateOf<Boolean?>(null) }
    val others = missing?.items.orEmpty().any { item -> rest.values.none { it.id == item.id } }
    LaunchedEffect(missing, missing?.settled, others) {
        if (missing == null || missingLeads != null) return@LaunchedEffect
        if (!others && !missing.settled) delay(PATIENCE_MILLIS)
        missingLeads = others
    }
    val awaited = alike && missingLeads == null
    val missingAbove = alike && missingLeads != false
    Surface(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.fillMaxSize().padding(vertical = DulcetSpacing.s),
            verticalArrangement = Arrangement.spacedBy(DulcetSpacing.m),
        ) {
            PhoneSearchField(state.query, presenter::updateQuery, { search(state.query) }, "search.query")
            if (myLibrary != null) PhoneSearchPlaces(state.place, presenter::show)
            // Where these results come from (§16.15): the core's scope, in the shared words. A server
            // that failed or cannot be reached leaves the device's rows showing, labelled.
            val resources = libraryResources()
            val empty = state.emptyState.takeUnless { it == SearchEmptyState.NoMatches && missing != null && (!missing.settled || missing.failed || missing.items.isNotEmpty()) }
            // With nothing to show, a failure says it all below; the line would only repeat it.
            // Before anything is typed nothing has been searched, so there is no scope to state.
            val scopeLine = resources.searchScopeLabel(
                state.scope.takeIf { state.query.isNotBlank() && empty !is SearchEmptyState.Failed })
            if (scopeLine != null) Text(
                scopeLine,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = DulcetSpacing.pageGutter).testTag("search.scope"),
            )
            if (state.isLoading && state.results.isEmpty()) LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth().testTag("search.loading"))
            // Only a search the server answered says "no matching music"; a failed or offline one
            // never heard from it (§16.15), so it says what it knows: this device has none.
            when (empty) {
                null -> Unit
                SearchEmptyState.NoMatches -> PhoneSearchEmpty(stringResource(R.string.search_empty), "search.empty")
                SearchEmptyState.NoMatchesOnDevice -> PhoneSearchEmpty(stringResource(SharedR.string.search_offline_empty_title), "search.empty.offline")
                is SearchEmptyState.Failed -> Surface(
                    modifier = Modifier.fillMaxWidth().padding(start = DulcetSpacing.pageGutter, end = DulcetSpacing.pageGutter, bottom = DulcetSpacing.xs).testTag("search.failed"),
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    shape = MaterialTheme.shapes.extraLarge,
                ) {
                    Column(Modifier.fillMaxWidth().padding(DulcetSpacing.l), verticalArrangement = Arrangement.spacedBy(DulcetSpacing.s)) {
                        Text(stringResource(SharedR.string.search_failed_title),
                            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(resources.searchFailedBody(empty.error), style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.testTag("search.failed.body"))
                        TextButton(onClick = presenter::refresh,
                            colors = androidx.compose.material3.ButtonDefaults.textButtonColors(
                                contentColor = MaterialTheme.colorScheme.onErrorContainer),
                            modifier = Modifier.testTag("search.retry")) {
                            Text(stringResource(SharedR.string.library_try_again))
                        }
                    }
                }
            }
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f).testTag("search.results")
                    .semantics { this[SearchObservation] = state },
                state = list,
            ) {
                if (state.query != searched) itemsIndexed(SearchWords.offered(state.query, state.rows), key = { _, word -> "word." + word.text }) { index, word ->
                    PhoneSearchWord(word, index, choose = { search(word.text) }, insert = { presenter.updateQuery(word.text) })
                }
                if (state.serverInstead) item("server-instead") {
                    Text(stringResource(SharedR.string.search_server_library), style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = DulcetSpacing.pageGutter)
                            .testTag("search.server.instead").semantics { heading() })
                }
                if (recentError != null) item { Text(stringResource(SharedR.string.library_depth_save_failed), Modifier.testTag("search.recents.error")) }
                if (state.query.isBlank() && recents.isNotEmpty()) {
                    item {
                        DulcetSectionHeader(
                            title = stringResource(R.string.restyle_recent_searches),
                            onSeeAll = presenter::clearRecents,
                            seeAllLabel = stringResource(R.string.restyle_recent_clear),
                            seeAllTag = "search.recents.clear",
                            followingRowTopInset = DulcetSpacing.s,
                        )
                    }
                    itemsIndexed(recents) { index, query ->
                        val largeText = isLargeText()
                        var firstLineCenter by remember(query, largeText) { mutableStateOf<Int?>(null) }
                        ListItem(
                            headlineContent = {
                                Text(query, onTextLayout = {
                                    firstLineCenter = if (largeText && it.lineCount > 1) {
                                        ((it.getLineTop(0) + it.getLineBottom(0)) / 2).roundToInt()
                                    } else null
                                })
                            },
                            leadingContent = {
                                RecentSearchSlot(firstLineCenter) {
                                    Icon(PhoneSearchIcons.History, null, Modifier.testTag("search.recent.history.$index"))
                                }
                            },
                            trailingContent = {
                                RecentSearchSlot(firstLineCenter, Modifier.trailingOptical()) {
                                    IconButton({ presenter.updateQuery(query) }, Modifier.testTag("search.recent.insert.$index")) {
                                        Icon(PhoneSearchIcons.Insert, stringResource(R.string.restyle_search_insert))
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth().centredSlots().testTag("search.recent.$index")
                                .clickable { search(query) },
                        )
                    }
                }
                for (type in listOf(SearchResultType.Artist, SearchResultType.Album, SearchResultType.Track)) {
                    val all = state.rows.withIndex().filter { it.value.item.type == type }
                    val groupRows = if (type in expanded) all else all.take(4)
                    if (type == SearchResultType.Album && missingAbove) {
                        if (missing != null) missingFromServer(missing, above = rest.values.map { it.id }.toSet())
                        if (awaited) break
                    }
                    if (groupRows.isEmpty()) continue
                    item {
                        DulcetSectionHeader(
                            title = stringResource(when (type) {
                                SearchResultType.Artist -> SharedR.string.search_group_artists
                                SearchResultType.Album -> SharedR.string.search_group_albums
                                SearchResultType.Track -> SharedR.string.search_group_songs
                            }),
                            onSeeAll = if (all.size > 4 && type !in expanded) {
                                { expanded = expanded + type }
                            } else null,
                            seeAllTag = "search.seeAll.${type.name.lowercase()}",
                            followingRowTopInset = if (isLargeText()) DulcetSpacing.m else DulcetSpacing.s,
                        )
                    }
                    itemsIndexed(groupRows, key = { _, indexed -> indexed.index }) { _, indexed ->
                        val index = indexed.index
                        val row = indexed.value
                        val result = row.item
                        val available = row.playability != AndroidLibraryPlayability.UnavailableOffline
                        val partly = rest[result.id.rawId].takeIf { result.type == SearchResultType.Album }
                        MobileSearchResult(
                            result = result,
                            index = index,
                            account = account,
                            unavailableOffline = !available,
                            onActivate = {
                                presenter.commitQuery()
                                // An album with songs missing opens whole, with those to ask for.
                                partly?.let { missing?.open(it) }?.invoke() ?: onActivate(result)
                            },
                            onPlay = onPlay?.takeIf { result.type == SearchResultType.Track && available }
                                ?.let { play -> { presenter.commitQuery(); play(result) } },
                            onStation = result.stationArtist()?.takeIf { available }?.let { artist -> createStation?.let { create ->
                                { presenter.commitQuery(); create(artist, result.title, result.toQueueTrack(create.provider)) }
                            } },
                            onQueue = onQueue?.takeIf { result.type == SearchResultType.Track && available }
                                ?.let { queue -> { insertion -> queue(result, insertion) } },
                            places = places,
                            myLibrary = myLibrary,
                            request = if (missing != null) partly?.let { item -> { SearchRequest(missing.session, item, "rest.$index") {} } } else null,
                            songsHere = partly?.availability?.songsHere(),
                            releaseGroupId = partly?.target?.mbid,
                            lyricLine = row.lyricLine,
                            query = state.answered.ifBlank { state.query },
                        )
                    }
                }
                if (missing != null && !missingAbove) missingFromServer(missing, above = rest.values.map { it.id }.toSet())
            }
        }
    }
}

private const val PATIENCE_MILLIS = 3_000L

/** Words the typed ones could become: a tap searches for them, the arrow puts them in the field to go on typing. */
@Composable
private fun PhoneSearchWord(word: SearchWord, index: Int, choose: () -> Unit, insert: () -> Unit) {
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val loud = MaterialTheme.colorScheme.onSurface
    ListItem(
        headlineContent = {
            Text(buildAnnotatedString {
                append(word.text)
                word.typed?.let { addStyle(SpanStyle(color = loud), it.first, it.last + 1) }
            }, color = quiet, maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        leadingContent = { RecentSearchSlot(null) { Icon(DulcetIcons.Search, null) } },
        trailingContent = {
            RecentSearchSlot(null, Modifier.trailingOptical()) {
                IconButton(insert, Modifier.testTag("search.word.insert.$index")) {
                    Icon(PhoneSearchIcons.Insert, stringResource(R.string.restyle_search_insert))
                }
            }
        },
        modifier = Modifier.fillMaxWidth().centredSlots().testTag("search.word.$index").clickable(onClick = choose),
    )
}

/** Center the slot in the row, or on the first line of a wrapped large-text query. */
@Composable
private fun RecentSearchSlot(
    firstLineCenter: Int?,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Box(
        modifier.fillMaxHeight(),
        contentAlignment = if (firstLineCenter == null) Alignment.Center else Alignment.TopCenter,
    ) {
        if (firstLineCenter == null) {
            content()
        } else {
            Box(
                Modifier.height(DulcetSizes.touchTarget).offset {
                    IntOffset(0, firstLineCenter - DulcetSizes.touchTarget.roundToPx() / 2)
                },
                contentAlignment = Alignment.Center,
            ) { content() }
        }
    }
}

/** Where a found song leads, and the [library] that keeps its heart and stars. */
internal class SearchedSongPlaces(val addToPlaylist: (PlaylistAddition) -> Unit, val openAlbum: (String) -> Unit, val openArtist: (String) -> Unit,
                                  val library: LibrarySession? = null)

/** The song as the library's download takes it; null where its original file would not play here. */
private fun SearchResultItem.downloadable(): AndroidLibraryItem.Track? =
    AndroidLibraryItem.Track(id.rawId, title, albumRawId, albumTitle, credits.joinToString { it.name }, null, discNumber, trackNumber,
        duration?.inWholeMilliseconds, sourceContainer, artworkKey, null, null, null, AndroidLibraryPlayability.Streamable, false)
        .takeIf { it.downloadItem() != null }

/** The artist whose station a result starts: an artist's own, a song's first credited one. */
private fun SearchResultItem.stationArtist(): String? = when (type) {
    SearchResultType.Artist -> id.rawId
    SearchResultType.Track -> credits.firstNotNullOfOrNull { it.id?.rawId }
    SearchResultType.Album -> null
}

@Composable
internal fun MobileSearchResult(
    result: SearchResultItem,
    index: Int,
    account: SearchAccount?,
    unavailableOffline: Boolean,
    onActivate: () -> Unit,
    onPlay: (() -> Unit)?,
    onQueue: ((AndroidQueueInsertion) -> Unit)? = null,
    onStation: (() -> Unit)? = null,
    places: SearchedSongPlaces? = null,
    myLibrary: MyLibrarySession? = null,
    request: (@Composable () -> Unit)? = null,
    /** "4 of 10 songs", for an album that isn't all here. */
    songsHere: String? = null,
    releaseGroupId: String? = null,
    lyricLine: String? = null,
    query: String = "",
) {
    val target = when (result.type) {
        SearchResultType.Artist -> null
        SearchResultType.Album -> AndroidLibraryEntityKind.Album
        SearchResultType.Track -> AndroidLibraryEntityKind.Track
    }?.let { AndroidLibraryEntity(it, result.id.rawId) }
    val membership = target?.let { membershipOf(myLibrary, it) }
    val resources = libraryResources()
    val kind = stringResource(when (result.type) {
        SearchResultType.Artist -> R.string.search_kind_artist
        SearchResultType.Album -> R.string.search_kind_album
        SearchResultType.Track -> R.string.search_kind_track
    })
    val album = if (result.type == SearchResultType.Album) SongLink.collection(SongLink.Kind.Album, result.title,
        result.id.rawId, null, result.credits.map { it.name }, result.year, releaseGroupId) else null
    val credits = result.credits.joinToString { it.name }
    PhoneMediaRow(
        title = resources.trackDisplayTitle(result.title),
        supporting = {
            val notes = listOfNotNull(songsHere, resources.getString(SharedR.string.library_not_available_offline).takeIf { unavailableOffline })
            val subtitle = (listOfNotNull(kind.takeUnless { result.type == SearchResultType.Artist }, credits) + notes).filter { it.isNotBlank() }.metadataLine()
            if (lyricLine == null) {
                MetadataText(subtitle, maxLines = 2, overflow = TextOverflow.Ellipsis)
            } else {
                Column {
                    MetadataText(subtitle, maxLines = 2, overflow = TextOverflow.Ellipsis, spokenText = spokenSearchSubtitle(subtitle, lyricLine))
                    Text(
                        highlightedLyricLine(stringResource(SharedR.string.lyrics_title), lyricLine, query),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.clearAndSetSemantics {},
                    )
                }
            }
        },
        leading = {
            if (account != null) Artwork(account, result.artworkKey, resources.trackDisplayTitle(result.title), DulcetSizes.rowArt,
                entity = when (result.type) {
                    SearchResultType.Artist -> ArtworkEntity.Artist
                    SearchResultType.Album -> ArtworkEntity.Album
                    SearchResultType.Track -> ArtworkEntity.Song
                })
            else Icon(DulcetIcons.MusicNote, null)
        },
        trailing = if (onPlay == null && onQueue == null && onStation == null && membership == null && request == null && album == null) null else {
            {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    request?.invoke()
                    if (target != null && membership != null) MembershipButton(membership, "search.library.$index") {
                        myLibrary?.toggleMembership(target, membership)
                    }
                    if (onPlay != null || onQueue != null || onStation != null || album != null)
                        SearchResultQueueMenu(index, onQueue, onPlay, onStation, result, places, album)
                }
            }
        },
        trailingAction = true,
        titleMaxLines = if (isLargeText()) 2 else 1,
        modifier = Modifier.testTag("search.result.$index"),
        enabled = result.type != SearchResultType.Track || !unavailableOffline,
        onClick = onActivate,
    )
}

/**
 * Play Next and Add to Queue on a search result's menu (spec §14.1), tagged `search.queue.<index>` and
 * `search.queue.<index>.playNext` / `.addToQueue` — the same queue-edit path the album and track menus use.
 */
@Composable
private fun SearchResultQueueMenu(
    index: Int,
    onQueue: ((AndroidQueueInsertion) -> Unit)?,
    onPlay: (() -> Unit)?,
    onStation: (() -> Unit)?,
    song: SearchResultItem,
    places: SearchedSongPlaces?,
    album: SongLink?,
) {
    var open by remember { mutableStateOf(false) }
    var rating by remember { mutableStateOf(false) }
    val target = remember(song.id.rawId) { AndroidLibraryEntity(AndroidLibraryEntityKind.Track, song.id.rawId) }
    val library = places?.library?.takeIf { song.type == SearchResultType.Track }
    if (library != null && rating) RatingDialog("search.queue.$index",
        TrackRating(rememberWatchedRating(library, target)) { library.setRating(target, it) }) { rating = false }
    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.testTag("search.queue.$index")) {
            Icon(DulcetIcons.MoreVert, stringResource(SharedR.string.queue_add_options))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            onPlay?.let { play -> PhoneMenuItem(
                text = { Text(stringResource(R.string.action_play)) },
                leadingIcon = { Icon(DulcetIcons.Play, null) },
                onClick = { open = false; play() }, modifier = Modifier.testTag("search.play.$index")) }
            onQueue?.let { queue -> QueueInsertionItems("search.queue.$index", { open = false },
                { queue(AndroidQueueInsertion.PlayNext) }, { queue(AndroidQueueInsertion.AddToQueue) }) }
            onStation?.let { CreateStationItem("search.queue.$index", { open = false }, it) }
            ShareSongItem("search.queue.$index", album, song.artworkKey) { open = false }
            if (places != null && song.type == SearchResultType.Track) {
                HorizontalDivider()
                library?.let { session ->
                    val favorite = rememberWatchedFavourite(session, target) == true
                    PhoneMenuItem(
                        text = { Text(stringResource(if (favorite) R.string.library_favorite_remove else R.string.library_favorite_add)) },
                        leadingIcon = { Icon(if (favorite) DulcetIcons.Favourite else DulcetIcons.FavouriteBorder, null) },
                        onClick = { open = false; session.setFavourite(target, !favorite) },
                        modifier = Modifier.testTag("search.queue.$index.favourite"))
                }
                PhoneMenuItem(
                    text = { Text(stringResource(R.string.playlist_add_to)) },
                    leadingIcon = { Icon(DulcetIcons.PlaylistAdd, null) },
                    onClick = { open = false; places.addToPlaylist(PlaylistAddition.Songs(listOf(song.id.rawId), song.title, song.artworkKey)) },
                    modifier = Modifier.testTag("search.queue.$index.addToPlaylist"))
                if (library != null) PhoneMenuItem(
                    text = { Text(stringResource(SharedR.string.library_rating_menu)) },
                    leadingIcon = { Icon(DulcetIcons.StarBorder, null) },
                    onClick = { open = false; rating = true }, modifier = Modifier.testTag("search.queue.$index.rate"))
                ShareSongItem("search.queue.$index",
                    songToShare(song.title, song.artistNames, song.albumTitle, song.duration?.inWholeMilliseconds, song.id.rawId),
                    song.artworkKey) { open = false }
                song.albumRawId?.let { album -> PhoneMenuItem(
                    text = { Text(stringResource(R.string.library_go_to_album)) },
                    leadingIcon = { Icon(DulcetIcons.LibraryMusic, null) },
                    onClick = { open = false; places.openAlbum(album) }, modifier = Modifier.testTag("search.queue.$index.album")) }
                song.stationArtist()?.let { artist -> PhoneMenuItem(
                    text = { Text(stringResource(R.string.library_go_to_artist)) },
                    leadingIcon = { Icon(DulcetIcons.Person, null) },
                    onClick = { open = false; places.openArtist(artist) }, modifier = Modifier.testTag("search.queue.$index.artist")) }
                val context = LocalContext.current
                val downloads = remember(context) { AccountDownloadRequests.of(context) }
                val track = if (LocalCanDownload.current) song.downloadable() else null
                val status = rememberDownloadStatuses(downloads)[song.id.rawId]
                if (track != null && status?.state == AndroidDownloadState.WaitingForWiFi) PhoneMenuItem(
                    text = { Text(stringResource(SharedR.string.download_now)) },
                    leadingIcon = { Icon(DulcetIcons.Download, null) },
                    onClick = { open = false; downloads.downloadNow(listOf(track)) },
                    modifier = Modifier.testTag("search.queue.$index.downloadNow"))
                else if (track != null && (status == null || status.needsAttention || status.state == AndroidDownloadState.WaitingForSpace)) PhoneMenuItem(
                    text = { Text(stringResource(SharedR.string.download_track)) },
                    leadingIcon = { Icon(DulcetIcons.Download, null) },
                    onClick = { open = false; downloads.download(listOf(track)) },
                    modifier = Modifier.testTag("search.queue.$index.download"))
                if (status != null) {
                    HorizontalDivider()
                    PhoneMenuItem(
                        text = { Text(stringResource(SharedR.string.download_track_remove), color = MaterialTheme.colorScheme.error) },
                        leadingIcon = { Icon(DulcetIcons.Delete, null, tint = MaterialTheme.colorScheme.error) },
                        onClick = { open = false; downloads.remove(listOf(song.id.rawId)) },
                        modifier = Modifier.testTag("search.queue.$index.removeDownload"))
                }
            }
        }
    }
}
