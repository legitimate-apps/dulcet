package com.legitimateapps.dulcet.tv

import androidx.compose.runtime.CompositionLocalProvider
import com.legitimateapps.dulcet.library.trackDisplayTitle
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.launch
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import com.legitimateapps.dulcet.library.hostInForeground
import com.legitimateapps.dulcet.AndroidAccountCredentialStore
import com.legitimateapps.dulcet.core.AccountConnector
import com.legitimateapps.dulcet.core.AndroidPlaybackController
import com.legitimateapps.dulcet.core.AndroidQueueSource
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Button
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import com.legitimateapps.dulcet.core.AndroidLibraryPlayability
import com.legitimateapps.dulcet.core.SearchResultItem
import com.legitimateapps.dulcet.core.SearchResultType
import com.legitimateapps.dulcet.library.libraryResources
import com.legitimateapps.dulcet.library.searchFailedBody
import com.legitimateapps.dulcet.library.searchScopeLabel
import com.legitimateapps.dulcet.shared.R as SharedR
import com.legitimateapps.dulcet.search.SearchAccount
import com.legitimateapps.dulcet.playback.PlaybackIntents
import com.legitimateapps.dulcet.playback.rememberPlaybackBinding
import com.legitimateapps.dulcet.playback.rememberPlaybackController
import com.legitimateapps.dulcet.search.SearchActivation
import com.legitimateapps.dulcet.core.AndroidLibraryEntity
import com.legitimateapps.dulcet.core.AndroidLibraryEntityKind
import com.legitimateapps.dulcet.search.SearchEmptyState
import com.legitimateapps.dulcet.search.SearchPlace
import com.legitimateapps.dulcet.search.SearchObservation
import com.legitimateapps.dulcet.search.emptyState
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import com.legitimateapps.dulcet.search.SearchPresenter
import com.legitimateapps.dulcet.search.ProductionSearchHostDependencies
import com.legitimateapps.dulcet.search.SearchHostDependencies
import com.legitimateapps.dulcet.search.SearchHostDependencyOwner
import com.legitimateapps.dulcet.search.highlightedLyricLine
import com.legitimateapps.dulcet.search.spokenSearchSubtitle
import com.legitimateapps.dulcet.ui.DulcetIcons
import com.legitimateapps.dulcet.ui.rememberTypedText
import com.legitimateapps.dulcet.ui.ArtworkEntity

internal const val PLAYER_ALBUM = "player.album"
internal const val PLAYER_ARTIST = "player.artist"

class TvSearchActivity : ComponentActivity() {
    private var requested by mutableStateOf<Intent?>(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        requested = intent
    }

    private fun fromPlayer(account: SearchAccount): ((TvNavigator) -> Unit)? {
        val request = requested ?: return null
        return { navigator ->
            requested = null
            if (request.getStringExtra(PlaybackIntents.PROVIDER) == account.providerInstanceId) {
                val album = request.getStringExtra(PLAYER_ALBUM)
                val artist = request.getStringExtra(PLAYER_ARTIST)
                if (!album.isNullOrBlank()) navigator.openAlbum(album)
                else if (!artist.isNullOrBlank()) navigator.openArtist(artist)
            }
        }
    }

    private val mediaKeys = TvMediaKeys()

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        mediaKeys.press(event) || super.onKeyDown(keyCode, event)

    override fun onStop() {
        mediaKeys.clear()
        super.onStop()
    }

    private val searchDependencies: SearchHostDependencies by lazy {
        (application as? SearchHostDependencyOwner)?.searchHostDependencies
            ?: ProductionSearchHostDependencies
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) requested = intent?.takeIf { it.hasExtra(PlaybackIntents.PROVIDER) }
        val accountModel = ViewModelProvider(this)[TvAccountModel::class.java]
        setContent {
            // A 10-foot app is dark: the room's display is the couch's, day or night.
            TvTheme {
                val libraryState = rememberSaveableStateHolder()
                val signedOut by accountModel.signedOut.collectAsStateWithLifecycle()
                var connected by remember { mutableStateOf(0) }
                val snapshot by key(signedOut, connected) {
                    androidx.compose.runtime.produceState<Pair<SearchAccount?, List<com.legitimateapps.dulcet.StoredAccount>>?>(null) {
                        accountModel.ready.await()
                        value = kotlinx.coroutines.withContext(com.legitimateapps.dulcet.core.AndroidPlaybackStorage.accountDispatcher) {
                            loadAccount() to accountModel.savedAccounts()
                        }
                    }
                }
                val (account, servers) = snapshot ?: return@TvTheme
                var adding by remember { mutableStateOf(false) }
                var signingInAgain by remember { mutableStateOf(false) }
                BackHandler(enabled = signingInAgain || adding && account != null) { signingInAgain = false; adding = false }
                TvJoinNotice(accountModel)
                CompositionLocalProvider(LocalTvHelping provides accountModel.helping) {
                TvAccountHost(accountModel.signOut, account, servers,
                    selectServer = { adding = false; accountModel.switchServer(it) }, addServer = { adding = true }) {
                    val player = account?.let { key(signedOut, connected, it.providerInstanceId) { rememberPlaybackController() } }
                    DisposableEffect(account?.providerInstanceId) { onDispose(mediaKeys::clear) }
                    SideEffect { mediaKeys.bind(account?.providerInstanceId, player) }
                    val current = account
                    if (current == null || adding || signingInAgain) {
                        val context = LocalContext.current
                        val connector = remember { AccountConnector() }
                        TvConnectScreen({ connector.connect(it, typed = true) }, remember { AndroidAccountCredentialStore(context) },
                            onCancelAdding = if (adding || signingInAgain) ({
                                adding = false
                                signingInAgain = false
                            }) else null,
                            signInAccount = current.takeIf { signingInAgain },
                        ) {
                            adding = false
                            signingInAgain = false
                            connected++
                        }
                    } else {
                        libraryState.SaveableStateProvider(current.providerInstanceId) {
                            val presenter = rememberSearchPresenter(current, searchDependencies)
                            TvLibraryEntry(current, player, restoredAccount = true, fromPlayer = fromPlayer(current),
                                onSignInAgain = { signingInAgain = true }) { navigator, playback ->
                                TvSearchScreen(presenter, account = current, onActivate = rememberSearchActivation(navigator, playback),
                                    playback = playback)
                            }
                        }
                    }
                }
                }
            }
        }
    }

    private fun loadAccount(): SearchAccount? = runCatching { searchDependencies.loadAccount(this) }.getOrNull()
}

/**
 * The account's search presenter, kept for as long as the account's library entry is: above the
 * routes, so a result opened and left with Back finds its query, results and focus as they were.
 * Keyed by the whole account: a changed password or address replaces the process's reader, and a
 * presenter still attached to the old one would never hear from it again.
 */
@Composable
private fun rememberSearchPresenter(account: SearchAccount, dependencies: SearchHostDependencies): SearchPresenter {
    val context = LocalContext.current
    val foreground = hostInForeground()
    val presenter = remember(account) { dependencies.createPresenter(account, context, foreground) }
    DisposableEffect(presenter) {
        onDispose(presenter::close)
    }
    return presenter
}

/** An album or artist result opens the library's detail screen above search; a track plays. */
@Composable
private fun rememberSearchActivation(navigator: TvNavigator, playback: AndroidPlaybackController?): (SearchResultItem) -> Unit {
    val context = LocalContext.current
    val plays = rememberPlaybackBinding(playback)
    val activation = remember(context, navigator, plays) {
        SearchActivation(context, openAlbum = navigator::openAlbum, openArtist = navigator::openArtist, playback = plays)
    }
    return activation::activate
}

@Composable
internal fun TvSearchScreen(
    presenter: SearchPresenter,
    /** Rows show cover art when the account is known; tests without one draw the placeholder. */
    account: SearchAccount? = null,
    /** The playback controller, for Play Next and Add to Queue on a track result (spec §14.1). */
    playback: AndroidPlaybackController? = null,
    onActivate: (SearchResultItem) -> Unit,
) {
    val state by presenter.state.collectAsStateWithLifecycle()
    val resultsList = key(state.query) { rememberLazyListState() }
    val recents by presenter.recents.collectAsStateWithLifecycle()
    val recentError by presenter.recentSearchError.collectAsStateWithLifecycle()
    var expanded by rememberSaveable(state.query) { mutableStateOf(listOf<SearchResultType>()) }
    val resources = libraryResources()
    val queryFocus = remember { FocusRequester() }
    // The two libraries, between the field and the results where the server keeps one for each person.
    val myLibrary = LocalTvMyLibrary.current
    val placeFocus = remember { FocusRequester() }
    val retryFocus = remember { FocusRequester() }
    val empty = state.emptyState
    val navFocus = LocalTvNavFocus.current
    // One read of the rows for this composition, used by the list and its focus requesters alike.
    // The list's items are read when it measures, not when this composes; reading the state again
    // there let a publication landing between the two (the results arriving) meet requesters sized
    // for the rows before it, and the first result threw.
    val rows = state.rows
    val groupFocus = remember(state.query) { SearchResultType.entries.associateWith { FocusRequester() } }
    val focusScope = rememberCoroutineScope()
    val currentQuery by rememberUpdatedState(state.query)
    val rowIds = rows.map { it.item.id }
    val currentRowIds by rememberUpdatedState(rowIds)
    val currentExpanded by rememberUpdatedState(expanded)
    val headerPrefix = (if (recentError != null) 1 else 0) + (if (state.serverInstead) 1 else 0) +
        (if (state.query.isBlank() && recents.isNotEmpty()) recents.size + 1 else 0)
    val currentHeaderPrefix by rememberUpdatedState(headerPrefix)
    val firstResult = rows.indexOfFirst { it.item.type == SearchResultType.Artist }.takeIf { it >= 0 }
        ?: rows.indexOfFirst { it.item.type == SearchResultType.Album }.takeIf { it >= 0 } ?: 0
    val resultFocus = remember(rowIds) {
        List(rows.size) { FocusRequester() }
    }

    val keyboard = LocalSoftwareKeyboardController.current
    // At launch the D-pad starts on the navigation row above, never in the field: an editable field
    // with focus brings up the on-screen keyboard, which takes the remote until Back closes it. Coming
    // back to search, focus returns instead to what last held it (TvRouteFocus).
    //
    // The field is read-only until it is selected — the centre key, or a tap — so the D-pad can pass
    // over it without the keyboard coming up. A read-only field opens no input session, which is what
    // keeps the keyboard down; `showKeyboardOnFocus = false` alone did not on an Android TV emulator.
    // Selecting it makes it editable, which brings the keyboard up; leaving it makes it read-only again.
    var editing by remember { mutableStateOf(false) }
    LaunchedEffect(editing) {
        if (editing) { withFrameNanos { }; keyboard?.show() }
    }
    var fieldFocused by remember { mutableStateOf(false) }
    EnterRoute()
    val route = LocalTvRouteFocus.current
    LaunchedEffect(Unit) {
        if (route == null || route.claimDefault()) runCatching { navFocus?.requestFocus() }
    }

    Surface(modifier = Modifier.fillMaxSize()) {
        Column(
            // No heading: the navigation row above names the screen, and the room goes to results.
            modifier = Modifier.fillMaxSize().padding(horizontal = TV_PAGE_GUTTER).padding(top = TV_PAGE_TOP),
            verticalArrangement = Arrangement.spacedBy(TvSpacing.s),
        ) {
            val typed = rememberTypedText(state.query, presenter::updateQuery)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(TV_CONTROL_RADIUS))
                    .border(TV_FORM_FOCUS_STROKE,
                        if (fieldFocused) MaterialTheme.colorScheme.primary else Color.Transparent,
                        RoundedCornerShape(TV_CONTROL_RADIUS))
                    .padding(TvSpacing.l),
            ) {
                BasicTextField(
                    value = typed.text,
                    onValueChange = typed::type,
                    singleLine = true,
                    readOnly = !editing,
                    textStyle = MaterialTheme.typography.titleLarge.copy(
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.onSurfaceVariant),
                    decorationBox = { inner ->
                        Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.l), verticalAlignment = Alignment.CenterVertically) {
                            Icon(DulcetIcons.Search, null)
                            Box(Modifier.weight(1f)) {
                                if (typed.text.isEmpty()) Text(stringResource(R.string.tv_search_hint), color = MaterialTheme.colorScheme.onSurfaceVariant)
                                inner()
                            }
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(queryFocus)
                        .onFocusChanged { fieldFocused = it.isFocused; if (!it.isFocused) editing = false }
                        // A tap selects it too (the pointer's down, before the field's own gestures).
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                editing = true
                            }
                        }
                        .onPreviewKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                            when {
                                // Selecting the field is what asks for the keyboard, whatever device
                                // the key came from; again, once Back has closed it.
                                event.key == Key.DirectionCenter || event.key == Key.Enter -> {
                                    if (editing) keyboard?.show() else editing = true
                                    true
                                }
                                event.key == Key.DirectionDown && myLibrary != null -> runCatching { placeFocus.requestFocus() }.isSuccess
                                event.key == Key.DirectionDown && resultFocus.isNotEmpty() -> {
                                    val first = resultFocus[firstResult]
                                    if (!runCatching { first.requestFocus() }.getOrDefault(false)) {
                                        val requestedQuery = state.query
                                        val requestedPrefix = headerPrefix
                                        focusScope.launch {
                                            resultsList.scrollToItem(requestedPrefix)
                                            withFrameNanos { }
                                            if (currentQuery == requestedQuery && currentRowIds == rowIds &&
                                                currentHeaderPrefix == requestedPrefix) {
                                                first.requestFocus()
                                            }
                                        }
                                    }
                                    true
                                }
                                // The field keeps DOWN too, so the way to Try Again is explicit.
                                event.key == Key.DirectionDown && empty is SearchEmptyState.Failed -> {
                                    runCatching { retryFocus.requestFocus() }.isSuccess
                                }
                                // The field keeps UP for its cursor; the navigation bar is above it.
                                event.key == Key.DirectionUp && navFocus != null -> {
                                    navFocus.requestFocus()
                                    true
                                }
                                else -> false
                            }
                        }
                        .tvFocus("search.query"),
                )
            }
            if (myLibrary != null) Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.m)) {
                for ((place, label, tag) in listOf(
                    Triple(SearchPlace.MyLibrary, SharedR.string.search_my_library, "search.place.mine"),
                    Triple(SearchPlace.ServerLibrary, SharedR.string.search_server_library, "search.place.server"),
                )) {
                    TvAction(stringResource(label), tag, primary = state.place == place,
                        icon = if (state.place == place) DulcetIcons.Check else null,
                        modifier = Modifier.semantics { selected = state.place == place }
                            .then(if (state.place == place) Modifier.focusRequester(placeFocus) else Modifier)) { presenter.show(place) }
                }
            }
            // Where these results come from (§16.15), in the words the phone uses for the same scope.
            // With nothing to show, a failure says it all below; the line would only repeat it.
            resources.searchScopeLabel(
                state.scope.takeIf { state.query.isNotBlank() && empty !is SearchEmptyState.Failed },
            )?.let { line ->
                Text(line, style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.tvInkColumn().testTag("search.scope"))
            }
            if (state.isLoading && state.results.isEmpty()) {
                TvLoadingProgress("search.loading")
            }
            // Only a search the server answered says "no matching music"; a failed or offline one
            // never heard from it (§16.15), so it says what it knows: this device has none.
            when (empty) {
                null -> Unit
                SearchEmptyState.NoMatches -> Text(
                    stringResource(R.string.tv_search_empty),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.tvInkColumn().testTag("search.empty"),
                )
                SearchEmptyState.NoMatchesOnDevice -> Text(
                    stringResource(SharedR.string.search_offline_empty_title),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.tvInkColumn().testTag("search.empty.offline"),
                )
                is SearchEmptyState.Failed -> Column(
                    modifier = Modifier.fillMaxWidth().tvInkColumn().testTag("search.failed"),
                    verticalArrangement = Arrangement.spacedBy(TvSpacing.s),
                ) {
                    Text(stringResource(SharedR.string.search_failed_title), style = MaterialTheme.typography.titleLarge)
                    Text(resources.searchFailedBody(empty.error), style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.testTag("search.failed.body"))
                    // Reached from the field by DOWN, as the list is. The button leaves as the search
                    // starts again, so focus goes back to the field rather than to nothing.
                    Button(
                        onClick = { presenter.refresh(); runCatching { queryFocus.requestFocus() } },
                        modifier = Modifier.focusRequester(retryFocus).tvFocus("search.retry"),
                    ) {
                        Text(stringResource(SharedR.string.library_try_again))
                    }
                }
            }
            LazyColumn(
                state = resultsList,
                modifier = Modifier.fillMaxWidth().weight(1f).tvPageEdgeFade(topClearance = TvSpacing.s).testTag("search.results")
                    .semantics { this[SearchObservation] = state },
                contentPadding = PaddingValues(top = TvSpacing.l, bottom = TV_PAGE_BOTTOM),
                verticalArrangement = Arrangement.spacedBy(TvSpacing.m),
            ) {
                if (state.serverInstead) item("server-instead") {
                    Text(stringResource(SharedR.string.search_server_library), style = MaterialTheme.typography.headlineSmall,
                        modifier = Modifier.tvInkColumn().testTag("search.server.instead"))
                }
                if (recentError != null) item {
                    Text(stringResource(SharedR.string.library_depth_save_failed),
                        Modifier.tvInkColumn().testTag("search.recents.error"))
                }
                if (state.query.isBlank() && recents.isNotEmpty()) {
                    item {
                        Row(Modifier.tvInkColumn(), horizontalArrangement = Arrangement.spacedBy(TvSpacing.l),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(SharedR.string.search_recent), style = MaterialTheme.typography.titleLarge)
                            TvAction(stringResource(SharedR.string.search_clear), "search.recents.clear", onClick = presenter::clearRecents)
                        }
                    }
                    itemsIndexed(recents) { index, query ->
                        TvAction(query, "search.recent.$index", modifier = Modifier.tvInkColumn()) {
                            presenter.updateQuery(query)
                            presenter.commitQuery()
                        }
                    }
                }
                var nextHeader = headerPrefix
                for (type in listOf(SearchResultType.Artist, SearchResultType.Album, SearchResultType.Track)) {
                    val all = rows.withIndex().filter { it.value.item.type == type }
                    val collapsed = all.size > 4 && type !in expanded
                    val groupRows = if (type in expanded) all else all.take(4)
                    val headerIndex = nextHeader
                    if (all.isNotEmpty()) nextHeader += 1 + groupRows.size
                    if (all.isNotEmpty()) item {
                        Row(
                            modifier = Modifier.padding(top = TvSpacing.l).tvInkColumn(),
                            horizontalArrangement = Arrangement.spacedBy(TvSpacing.l),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(stringResource(when (type) {
                                SearchResultType.Artist -> SharedR.string.search_group_artists
                                SearchResultType.Album -> SharedR.string.search_group_albums
                                SearchResultType.Track -> SharedR.string.search_group_songs
                            }), style = MaterialTheme.typography.titleLarge)
                            if (collapsed) TvAction(stringResource(SharedR.string.search_see_all),
                                "search.seeAll.${type.name.lowercase()}",
                                modifier = Modifier.focusRequester(groupFocus.getValue(type)).onPreviewKeyEvent { event ->
                                    if (event.type != KeyEventType.KeyDown) false
                                    else when (event.key) {
                                        Key.DirectionUp -> if (all.first().index == firstResult) {
                                            (if (myLibrary != null) placeFocus else queryFocus).requestFocus(); true
                                        } else false
                                        else -> false
                                    }
                                }) {
                                expanded = expanded + type
                                // The expanding control leaves composition; keep the remote on its group.
                                resultFocus[all.first().index].requestFocus()
                            }
                        }
                    }
                    itemsIndexed(groupRows, key = { _, indexed -> indexed.index }) { _, indexed ->
                        val index = indexed.index
                        val row = indexed.value
                        val result = row.item
                        val context = LocalContext.current
                        val addition = tvSearchAddition(context, playback, account?.providerInstanceId, result, row.playability)
                        TvSearchResult(
                            result = result,
                            note = listOfNotNull(
                                result.credits.joinToString { it.name }.takeIf { it.isNotBlank() },
                                resources.getString(SharedR.string.library_not_available_offline)
                                    .takeIf { row.playability == AndroidLibraryPlayability.UnavailableOffline },
                            ).joinToString(" · ").ifEmpty { null },
                            index = index,
                            account = account,
                            addition = addition,
                            focusRequester = resultFocus[index],
                            library = result.libraryEntity()?.let { TvMembershipAction(myLibrary, it) },
                            queryFocusRequester = (if (myLibrary != null) placeFocus else queryFocus).takeIf { index == firstResult },
                            onMoveUp = if (collapsed && index == all.first().index) ({
                                val requestedQuery = state.query
                                val requestedRows = rowIds
                                val requestedExpanded = expanded
                                val requestedPrefix = headerPrefix
                                focusScope.launch {
                                    // The group header can be outside the lazy viewport after walking back.
                                    resultsList.scrollToItem(headerIndex)
                                    withFrameNanos { }
                                    // A server merge or a new query may replace this header while scrolling.
                                    if (currentQuery == requestedQuery && currentRowIds == requestedRows &&
                                        currentExpanded == requestedExpanded && currentHeaderPrefix == requestedPrefix) {
                                        groupFocus.getValue(type).requestFocus()
                                    }
                                }
                            }) else null,
                            lyricLine = row.lyricLine,
                            query = state.answered.ifBlank { state.query },
                            onActivate = { presenter.commitQuery(); onActivate(result) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun TvSearchResult(
    result: SearchResultItem,
    note: String?,
    index: Int,
    account: SearchAccount?,
    addition: TvQueueAddition?,
    focusRequester: FocusRequester,
    /** Whether it is in My Library; null where that can't be said. */
    library: TvLibraryToggle? = null,
    /** What is above the first result only: UP from there goes to it. */
    queryFocusRequester: FocusRequester?,
    /** A collapsed group's first row exposes its See all control above it. */
    onMoveUp: (() -> Unit)? = null,
    lyricLine: String? = null,
    query: String = "",
    onActivate: () -> Unit,
) {
    var adding by remember { mutableStateOf(false) }
    if (addition != null) TvAddToUpNext(if (adding) addition else null, library = library) { adding = false }
    else if (library != null && adding) TvQueueMenu("search.library", result.title,
        listOf(library.choice(LocalContext.current.resources, "search.library.toggle")), stringResource(SharedR.string.queue_cancel)) { adding = false }
    val supporting = listOfNotNull(stringResource(result.type.label()), note).joinToString(" · ")
    TvTrackRow(
        title = libraryResources().trackDisplayTitle(result.title),
        titleMaxLines = 2,
        supporting = supporting,
        lyricLine = lyricLine?.let { highlightedLyricLine(stringResource(SharedR.string.lyrics_title), it, query) },
        spokenSupporting = lyricLine?.let { spokenSearchSubtitle(supporting, it) },
        onClick = onActivate,
        onLongClick = if (addition != null || library != null) ({ adding = true }) else null,
        trailing = if (library?.added == true) ({ Icon(DulcetIcons.Check, stringResource(SharedR.string.search_my_library)) }) else null,
        modifier = Modifier
            .focusRequester(focusRequester)
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown || event.key != Key.DirectionUp) {
                    return@onPreviewKeyEvent false
                }
                // Between results, natural focus search composes the next lazy row.
                when {
                    onMoveUp != null -> { onMoveUp(); true }
                    queryFocusRequester != null -> queryFocusRequester.requestFocus()
                    else -> false
                }
            }
            .tvFocus("search.result.$index")
            .tvPlayItem(when (result.type) {
                SearchResultType.Album -> AndroidQueueSource.Album
                SearchResultType.Artist -> AndroidQueueSource.Artist
                SearchResultType.Track -> null
            }, result.id.rawId, result.title, onActivate),
        leading = {
            TvArtwork(
                account, result.artworkKey, TV_ROW_ART_REQUEST,
                entity = when (result.type) {
                    SearchResultType.Artist -> ArtworkEntity.Artist
                    SearchResultType.Album -> ArtworkEntity.Album
                    SearchResultType.Track -> ArtworkEntity.Song
                },
                circle = result.type == SearchResultType.Artist,
            )
        },
    )
}

private fun SearchResultItem.libraryEntity(): AndroidLibraryEntity? = when (type) {
    SearchResultType.Artist -> null
    SearchResultType.Album -> AndroidLibraryEntityKind.Album
    SearchResultType.Track -> AndroidLibraryEntityKind.Track
}?.let { AndroidLibraryEntity(it, id.rawId) }

/** A result's kind, in the TV's words. */
private fun SearchResultType.label(): Int = when (this) {
    SearchResultType.Album -> R.string.tv_search_type_album
    SearchResultType.Artist -> R.string.tv_search_type_artist
    SearchResultType.Track -> R.string.tv_search_type_track
}
