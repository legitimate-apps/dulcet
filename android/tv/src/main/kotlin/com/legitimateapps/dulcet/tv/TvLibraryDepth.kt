package com.legitimateapps.dulcet.tv

import com.legitimateapps.dulcet.library.canBeQueued
import com.legitimateapps.dulcet.ui.sortControlSemantics
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.FilterChip
import androidx.tv.material3.FilterChipDefaults
import androidx.tv.material3.AssistChipDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.AssistChip
import androidx.tv.material3.Text
import com.legitimateapps.dulcet.core.*
import com.legitimateapps.dulcet.downloads.rememberLacksDownloadSpace
import com.legitimateapps.dulcet.library.*
import com.legitimateapps.dulcet.playback.PlaybackIntents
import com.legitimateapps.dulcet.playback.rememberPlaybackBinding
import com.legitimateapps.dulcet.search.SearchAccount
import com.legitimateapps.dulcet.shared.R as SharedR
import com.legitimateapps.dulcet.ui.DulcetIcons

/**
 * A list page's controls: Sort opens a radio choice, and a checked filter can be pressed again to
 * clear it. Playlists filter by text.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun TvLibraryCategoryControls(state: LibraryCategoryState, showSort: Boolean = true,
                                       sorts: List<Pair<String, String>> = listOf("title" to "Title (A–Z)", "titleDescending" to "Title (Z–A)")) {
    var choosingSort by remember { mutableStateOf(false) }
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(vertical = TvSpacing.s),
        verticalAlignment = Alignment.CenterVertically) {
        if (showSort) {
            val current = sorts.firstOrNull { it.first == state.sort } ?: sorts.first()
            TvSortChip(current.second, "library.${state.category}.sort", choosingSort) { choosingSort = true }
            Spacer(Modifier.width(TvSpacing.l))
        }
        if (state.category.endsWith("playlists")) {
            val focusManager = LocalFocusManager.current
            val softKeyboard = LocalSoftwareKeyboardController.current
            var focused by remember { mutableStateOf(false) }
            var editing by remember { mutableStateOf(false) }
            LaunchedEffect(editing) {
                if (editing) { withFrameNanos { }; softKeyboard?.show() }
            }
            val outline = if (focused) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.border
            BasicTextField(
                value = state.filter.takeUnless { it == "all" }.orEmpty(),
                onValueChange = state::filter,
                readOnly = !editing,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = {
                    editing = false
                    focusManager.moveFocus(FocusDirection.Down)
                }),
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier.width(TV_PLAYLIST_FILTER_WIDTH).height(TV_CONTROL_HEIGHT)
                    .tvFocus("library.${state.category}.filter")
                    .onFocusChanged { focused = it.isFocused; if (!it.isFocused) editing = false }
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            editing = true
                        }
                    }
                    .onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (event.key) {
                            Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                                if (editing) softKeyboard?.show() else editing = true
                                true
                            }
                            Key.DirectionDown -> focusManager.moveFocus(FocusDirection.Down)
                            Key.DirectionUp -> focusManager.moveFocus(FocusDirection.Up)
                            else -> false
                        }
                    }
                    .border(1.dp, outline, RoundedCornerShape(TV_CONTROL_RADIUS)),
                decorationBox = { inner ->
                    Box(Modifier.fillMaxSize().padding(horizontal = TvSpacing.l), contentAlignment = Alignment.CenterStart) {
                        Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.m), verticalAlignment = Alignment.CenterVertically) {
                            Icon(DulcetIcons.Search, null, Modifier.size(TV_CONTROL_ICON))
                            Box {
                                if (state.filter.isBlank() || state.filter == "all") Text("Filter playlists",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                inner()
                            }
                        }
                    }
                },
                singleLine = true,
            )
        }
        else Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.m)) {
            LibraryCategories.filterKeys(state.category).filterNot { it == "all" }.forEach { key ->
                val label = stringResource(if (key == "favorites") R.string.tv_favorites else SharedR.string.library_downloaded)
                val selected = state.filter == key
                TvFilterChip(label, "library.${state.category}.filter.$key", selected) {
                    state.filterChoice(if (selected) "all" else key)
                }
            }
        }
    }
    if (choosingSort) {
        TvChoiceDialog(
            tag = "library.${state.category}.sort", surfaceTag = "library.${state.category}.sort.menu",
            title = stringResource(R.string.tv_sort_dialog_title),
            choices = sorts,
            choiceTag = { it.first },
            choiceLabel = { it.second },
            selected = sorts.firstOrNull { it.first == state.sort },
            onChoose = { if (sorts.size > 1) state.choose(it.first); choosingSort = false },
            onDismiss = { choosingSort = false },
        )
    }
}

/** One filter chip: a check leads it while selected; tv-material keeps that apart from focus. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TvFilterChip(label: String, tag: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        modifier = Modifier.height(TV_CONTROL_HEIGHT).tvFocus(tag),
        shape = FilterChipDefaults.shape(RoundedCornerShape(TV_CONTROL_RADIUS)),
        leadingIcon = if (selected) ({ Icon(DulcetIcons.Check, null, Modifier.size(TV_CONTROL_ICON)) }) else null,
    ) {
        Text(label, maxLines = 1)
    }
}

/**
 * The device pins, a shelf of cards on the library's home; an empty one hides. Unpin lives in the
 * card's long-Select menu ([TvContextCard]), not on a pill under it.
 */
@Composable
internal fun TvLibraryPins(account: SearchAccount, session: LibrarySession, playback: AndroidPlaybackController?, navigator: TvNavigator) {
    val depth by session.depth.collectAsState()
    if (depth == null || depth?.pinCount == 0) return
    val surface = rememberSurface(session, "pinned") { openPinned() }
    val publication by surface.state.collectAsState()
    val items = publication?.items.orEmpty()
    if (items.isEmpty()) return
    val context = LocalContext.current
    val plays = rememberPlaybackBinding(playback)
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(SharedR.string.library_pinned), style = MaterialTheme.typography.headlineSmall)
        LazyRow(Modifier.tvBleed(24.dp, 56.dp),
            state = rememberTvShelf("library.pinned.item.", items.first().rawId, items.size),
            contentPadding = PaddingValues(start = 24.dp, end = 56.dp, top = 20.dp, bottom = 20.dp), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            itemsIndexed(items, key = { _, item -> item.pinKind() + item.rawId }) { index, item ->
                TvContextCard(account, session, playback, item, "library.pinned.item.$index", caption = tvPinnedCaption(item)) {
                    when (item) {
                        is AndroidLibraryItem.Album -> navigator.openAlbum(item.rawId)
                        is AndroidLibraryItem.Artist -> navigator.openArtist(item.rawId)
                        is AndroidLibraryItem.Playlist -> navigator.open("playlist:" + item.rawId)
                        is AndroidLibraryItem.Track -> playTracks(plays, account.providerInstanceId, items, item.rawId, item.title.orEmpty()) {
                            context.startActivity(PlaybackIntents.showNowPlaying(context))
                        }
                        else -> Unit
                    }
                }
            }
        }
    }
}

/**
 * The Songs or Downloaded page: title, one controls row (filters + Sort), a tonal Shuffle when there
 * is something to play, then the track rows. Empty says why, and offers the way out (the filter's
 * chips stay; a never-filtered Downloads empty points back to the library).
 */
@Composable
internal fun TvDeviceSongs(account: SearchAccount, session: LibrarySession, playback: AndroidPlaybackController?,
                           navigator: TvNavigator, downloaded: Boolean, playingRawId: String?) {
    EnterRoute()
    val key = if (downloaded) "downloaded" else "songs"
    val controls = rememberLibraryCategory(session, key)
    val surface = rememberSurface(session, "$key:${controls.sort}:${controls.filter}") {
        if (downloaded) openDownloaded() else openSongs(controls.sort, controls.filter)
    }
    val publication by surface.state.collectAsState()
    val context = LocalContext.current
    val lacksSpace = if (downloaded) rememberLacksDownloadSpace() else false
    val plays = rememberPlaybackBinding(playback)
    val rawTracks = publication?.items.orEmpty().filterIsInstance<AndroidLibraryItem.Track>()
    val tracks = if (downloaded) projectDownloadedTracks(rawTracks, controls.sort, controls.filter) else rawTracks
    val shuffle = rememberLibraryShuffle(session)
    val connection by session.connection.collectAsState()
    val offline = connection is LibraryConnectionState.Offline || connection is LibraryConnectionState.Saved
    val title = stringResource(if (downloaded) SharedR.string.library_downloads_heading else SharedR.string.search_group_songs)
    val shown = publication?.let { if (downloaded) it.copy(items = tracks) else it }
    val settledEmpty = shown != null && tracks.isEmpty() &&
        shown.itemsState == AndroidLibraryItemsState.Present &&
        shown.freshness !is AndroidLibraryFreshness.Unavailable && shown.freshness != AndroidLibraryFreshness.Loading
    LazyColumn(Modifier.fillMaxSize().testTag("library.$key"), contentPadding = PaddingValues(start = 56.dp, top = 24.dp, end = 56.dp, bottom = TV_PAGE_BOTTOM),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            // The same spacing as the grid pages' header, so the chips sit at one height from page to page.
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title, style = MaterialTheme.typography.displaySmall)
                if (downloaded && !settledEmpty && publication != null) {
                    TvStatement(
                        context.resources.getQuantityString(SharedR.plurals.library_count_tracks, tracks.size, tracks.size.toString()),
                        "library.$key.summary")
                }
                TvConnectionNotices(session, local = downloaded)
                if (settledEmpty) {
                    val filtered = controls.filter.isNotBlank() && controls.filter != "all"
                    if (filtered) {
                        TvLibraryCategoryControls(controls, showSort = false)
                        TvEmptyState(
                            stringResource(if (controls.filter == "favorites") R.string.tv_empty_favorite_songs else R.string.tv_empty_songs),
                            stringResource(R.string.tv_empty_filtered_hint), "library.$key.empty",
                            topPadding = TV_EMPTY_UNDER_CHIPS, actionLabel = stringResource(R.string.tv_empty_show_all),
                            actionTag = "library.$key.showAll") { controls.filterChoice("all") }
                    } else if (downloaded) {
                        TvEmptyState(
                            stringResource(if (lacksSpace) SharedR.string.download_not_enough_space else R.string.tv_downloads_empty_title),
                            if (lacksSpace) null else stringResource(R.string.tv_downloads_empty_hint),
                            "library.$key.empty",
                            actionLabel = stringResource(R.string.tv_go_to_library),
                            actionTag = "library.$key.goLibrary", icon = DulcetIcons.Download) { navigator.showRoot(ROUTE_LIBRARY) }
                    } else {
                        TvEmptyState(stringResource(R.string.tv_empty_songs), null, "library.$key.empty")
                    }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Box(Modifier.weight(1f)) { TvLibraryCategoryControls(controls, sorts = publication.songSorts(
                            listOf("title" to "Title (A–Z)", "titleDescending" to "Title (Z–A)", "artist" to "Artist", "mostPlayed" to "Most played"),
                            stringResource(SharedR.string.library_sort_server_order))) }
                        val enabled = !shuffle.busy && (!downloaded && !offline || tracks.any { it.canBeQueued() })
                        val shuffleAll: () -> Unit = {
                            if (downloaded || offline) playTracks(plays, account.providerInstanceId, tracks, null, title, true) { context.startActivity(PlaybackIntents.showNowPlaying(context)) }
                            else shuffle.start(plays, account.providerInstanceId, title) { context.startActivity(PlaybackIntents.showNowPlaying(context)) }
                        }
                        Button(
                            onClick = shuffleAll,
                            enabled = enabled,
                            modifier = Modifier.height(TV_CONTROL_HEIGHT).tvFocus("library.$key.shuffleAll").tvPlay(shuffleAll.takeIf { enabled }),
                        ) {
                            Icon(DulcetIcons.Shuffle, null, Modifier.size(20.dp))
                            Text(stringResource(if (offline && !downloaded) SharedR.string.library_shuffle_available else SharedR.string.library_shuffle_all),
                                Modifier.padding(start = 8.dp))
                        }
                    }
                    if (shuffle.failed) TvStatement(stringResource(SharedR.string.library_shuffle_failed), "library.$key.shuffle.failed")
                    publication?.let { TvListStatus(it, "library.$key", session::retry, local = downloaded) }
                }
            }
        }
        itemsIndexed(tracks, key = { _, track -> track.rawId }) { position, track ->
            val pinned = session.isPinned(track)
            TvTrackRow(track, position, track.rawId == playingRawId, onPlay = {
                playTracks(plays, account.providerInstanceId, if (downloaded) tracks else songsRun(tracks, track.rawId), track.rawId, title) { context.startActivity(PlaybackIntents.showNowPlaying(context)) }
            }, onUnavailable = {}, tagPrefix = "library.$key.track", byPosition = false, default = position == 0,
                account = account, session = session,
                queue = tvTrackAddition(context, playback, account.providerInstanceId, track, null),
                pin = TvLibraryToggle(pinned) { session.togglePin(track) })
        }
        if (!settledEmpty && publication?.growsAtEnd() == true) item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TvAction(stringResource(SharedR.string.library_load_more), "library.$key.loadMore", onClick = surface::loadMore)
            }
        }
    }
}

/** The one sort control: a chip like the filters beside it, the same height, outline and label strength. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun TvSortChip(current: String, tag: String, open: Boolean, onClick: () -> Unit) {
    AssistChip(onClick = onClick, modifier = Modifier.height(TV_CONTROL_HEIGHT).sortControlSemantics(current, open).tvFocus(tag),
        shape = AssistChipDefaults.shape(RoundedCornerShape(TV_CONTROL_RADIUS)),
        trailingIcon = { Icon(DulcetIcons.ExpandMore, null, Modifier.size(TV_CONTROL_ICON)) }) {
        Text(stringResource(R.string.tv_sort_button, current), maxLines = 1)
    }
}

internal fun tvReleaseGroupTitle(group: String): Int = when (group) {
    "epsSingles" -> SharedR.string.library_release_eps_singles
    "compilations" -> SharedR.string.library_release_compilations
    "appearsOn" -> SharedR.string.library_release_appears_on
    else -> SharedR.string.library_release_albums
}
