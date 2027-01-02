package com.legitimateapps.dulcet.tv

import com.legitimateapps.dulcet.playback.playFromApp
import com.legitimateapps.dulcet.playback.toggleFromApp
import com.legitimateapps.dulcet.playback.PlaybackService
import androidx.compose.runtime.saveable.rememberSaveable
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.focusable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.IconButtonDefaults
import com.legitimateapps.dulcet.core.AndroidRepeatMode
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalContext
import com.legitimateapps.dulcet.core.AndroidLibraryEntity
import com.legitimateapps.dulcet.core.AndroidLibraryEntityKind
import com.legitimateapps.dulcet.core.AndroidQueueEntry
import com.legitimateapps.dulcet.core.AndroidTrack
import com.legitimateapps.dulcet.core.StreamingFind
import com.legitimateapps.dulcet.library.LibraryConnectionState
import com.legitimateapps.dulcet.library.LibrarySession
import com.legitimateapps.dulcet.library.trackDisplayTitle
import com.legitimateapps.dulcet.library.rememberServiceHint
import com.legitimateapps.dulcet.library.connectionLine
import com.legitimateapps.dulcet.library.rememberStatedConnection
import com.legitimateapps.dulcet.library.savedAccountLine
import com.legitimateapps.dulcet.library.rememberOutcomeLines
import com.legitimateapps.dulcet.library.rememberWatchedFavourite
import com.legitimateapps.dulcet.library.rememberWatchedRating
import com.legitimateapps.dulcet.ui.sleepTimerLabel
import com.legitimateapps.dulcet.shared.R as SharedR
import com.legitimateapps.dulcet.ui.playbackFailureMessage
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Icon
import androidx.tv.material3.IconButton
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import com.legitimateapps.dulcet.core.AndroidPlaybackController
import com.legitimateapps.dulcet.core.AndroidPlaybackState
import com.legitimateapps.dulcet.core.AndroidPlaybackStorage
import com.legitimateapps.dulcet.playback.PlaybackIntents
import com.legitimateapps.dulcet.ui.DroppedAdditionsNotice
import com.legitimateapps.dulcet.ui.WatchSongRequests
import com.legitimateapps.dulcet.playback.rememberPlaybackController
import com.legitimateapps.dulcet.search.ProductionSearchHostDependencies
import com.legitimateapps.dulcet.search.SearchAccount
import com.legitimateapps.dulcet.ui.DulcetIcons
import com.legitimateapps.dulcet.ui.SkipNoticeRegion
import kotlinx.coroutines.flow.MutableStateFlow
import com.legitimateapps.dulcet.ui.ArtworkEntity

/**
 * Lean-back Now Playing. Every control is a focusable tv-material component reachable with the
 * D-pad; the remote's media keys reach the same controller through the media session, and through
 * this activity while it has focus.
 */
class TvPlaybackActivity : ComponentActivity() {
    private var accountRead: Job? = null
    private var loaded by mutableStateOf<Result<SearchAccount?>?>(null)
    private val mediaKeys = TvMediaKeys()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) accept(intent)
        setContent {
            TvTheme {
                val active = (loaded ?: return@TvTheme).getOrNull()
                val playback = key(active?.providerInstanceId) { rememberPlaybackController() }
                SideEffect { mediaKeys.bind(active?.providerInstanceId, playback) }
                val state by key(playback) { remember { playback?.state ?: MutableStateFlow(AndroidPlaybackState()) }
                    .collectAsStateWithLifecycle() }
                // Whether anything plays is known once playback answers; until then the page says nothing.
                var asking by remember(active?.providerInstanceId, playback) { mutableStateOf(active != null && playback == null) }
                LaunchedEffect(active?.providerInstanceId, playback) { delay(PLAYBACK_ANSWER_MILLISECONDS); asking = false }
                if (asking && active?.let { PlaybackService.opening(it.providerInstanceId) } != true)
                    Surface(Modifier.fillMaxSize()) {}
                else TvNowPlaying(active, state, playback)
                DroppedAdditionsNotice(playback, state.droppedAdditions, state.queueConfirmation)
            }
        }
    }

    override fun onStart() {
        reloadAccount()
        super.onStart()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        reloadAccount()
        accept(intent)
    }

    private fun reloadAccount() {
        accountRead?.cancel()
        loaded = null
        mediaKeys.clear()
        accountRead = lifecycleScope.launch {
            loaded = withContext(AndroidPlaybackStorage.accountDispatcher) {
                runCatching { ProductionSearchHostDependencies.loadAccount(this@TvPlaybackActivity) }
            }
        }
    }

    private fun accept(intent: Intent?) {
        if (intent == null || intent.getBooleanExtra(PlaybackIntents.ALREADY_REQUESTED, false)) return
        PlaybackIntents.playRequest(intent)?.start(this)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        mediaKeys.press(event) || super.onKeyDown(keyCode, event)

    override fun onStop() {
        mediaKeys.clear()
        super.onStop()
    }
}

/** A remote can reach the activity before its local service binding answers. */
internal class TvMediaKeys {
    private var player: AndroidPlaybackController? = null
    private val waiting = mutableListOf<AndroidPlaybackController.() -> Unit>()
    private var choice = 0L
    private var account: String? = null
    private var signedOut = false

    fun clear() {
        account = null
        signedOut = false
        player = null
        waiting.clear()
    }

    fun bind(accountId: String?, controller: AndroidPlaybackController?) {
        if (accountId == null || controller != null && controller.providerInstanceId != accountId) {
            clear()
            signedOut = true
            return
        }
        if (account != null && account != accountId) waiting.clear()
        account = accountId
        player = controller?.takeUnless { it.isClosed }
        val ready = player ?: return
        if (choice == AndroidPlaybackController.playbackChoice) waiting.forEach { it(ready) }
        waiting.clear()
    }

    fun press(event: KeyEvent): Boolean {
        if (signedOut) return false
        if (event.repeatCount > 0 && event.keyCode in immediatePlaybackKeys) return true
        val action: AndroidPlaybackController.() -> Unit = when (event.keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                { if (!state.value.playWhenReady && !PlaybackService.opening(providerInstanceId)) playFromApp() }
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> AndroidPlaybackController::pause
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> AndroidPlaybackController::toggleFromApp
            KeyEvent.KEYCODE_MEDIA_STOP -> AndroidPlaybackController::stop
            KeyEvent.KEYCODE_MEDIA_NEXT -> AndroidPlaybackController::next
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> AndroidPlaybackController::skipToPrevious
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { { seekStep(SEEK_STEP_MILLISECONDS) } }
            KeyEvent.KEYCODE_MEDIA_REWIND -> { { seekStep(-SEEK_STEP_MILLISECONDS) } }
            else -> return false
        }
        val ready = player?.takeUnless { it.isClosed }
        if (ready == null && (event.keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE || event.keyCode == KeyEvent.KEYCODE_MEDIA_STOP)) {
            waiting.clear()
            return PlaybackService.interruptPlayback(account, stop = event.keyCode == KeyEvent.KEYCODE_MEDIA_STOP)
        }
        if (ready != null) {
            action(ready)
        } else if (event.repeatCount == 0) {
            if (choice != AndroidPlaybackController.playbackChoice) waiting.clear()
            choice = AndroidPlaybackController.playbackChoice
            waiting += action
        }
        return true
    }
}

@Composable
private fun TvOpeningSong(title: String, pause: () -> Unit) {
    val focus = remember { FocusRequester() }
    val firstFocus = rememberFirstFocus()
    LaunchedEffect(Unit) { firstFocus.give(focus) }
    Surface(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().padding(horizontal = TV_PAGE_GUTTER), contentAlignment = Alignment.Center) {
            val loading = stringResource(R.string.tv_player_loading)
            TvEmptyState(title.ifBlank { loading }, if (title.isBlank()) null else loading, "tv.player.opening",
                icon = TvEmptyIcons.Player, content = {
                    Button(onClick = pause, modifier = Modifier.focusRequester(focus).testTag("tv.player.playpause")) {
                        Text(stringResource(R.string.tv_player_pause))
                    }
                })
        }
    }
}

/** How long the player waits for playback to answer before it says that nothing plays. */
private const val PLAYBACK_ANSWER_MILLISECONDS = 5_000L

/** What the player's controls do: the service's controller in the app, a recording in a test. */
internal interface TvPlayerActions {
    fun togglePlayPause()
    fun previous()
    fun next()
    fun setShuffle(enabled: Boolean)
    fun cycleRepeatMode()
    fun seek(positionMilliseconds: Long)
    fun jumpTo(queueEntryId: String)
    /** Queue edits (spec §14.1); each answers whether the queue accepted it. */
    fun moveEntry(queueEntryId: String, toIndex: Int): Boolean
    fun removeEntry(queueEntryId: String): Boolean
    fun clearUpcoming(): Boolean
}

private class ControllerActions(
    private val controller: AndroidPlaybackController,
    private val context: android.content.Context,
) : TvPlayerActions {
    override fun togglePlayPause() = controller.toggleFromApp()
    override fun previous() = controller.skipToPrevious()
    override fun next() = controller.next()
    override fun setShuffle(enabled: Boolean) = controller.setShuffle(enabled)
    override fun cycleRepeatMode() = controller.cycleRepeatMode()
    override fun seek(positionMilliseconds: Long) = controller.seek(positionMilliseconds)
    override fun jumpTo(queueEntryId: String) {
        val track = controller.state.value.queue.firstOrNull { it.queueEntryId == queueEntryId }?.track ?: return
        controller.playFromApp(track.title) {
            if (!it.jumpTo(queueEntryId)) {
                android.widget.Toast.makeText(context, SharedR.string.library_plays_on_reconnect, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }
    override fun moveEntry(queueEntryId: String, toIndex: Int) = controller.moveEntry(queueEntryId, toIndex)
    override fun removeEntry(queueEntryId: String) = controller.removeEntry(queueEntryId)
    override fun clearUpcoming() = controller.clearUpcoming()
}

/**
 * The playing track's heart on the TV player: its state as this device knows it, [toggle] to change
 * it, and the words for a change that needs them ([line]), the library screens' own (§16.20).
 */
internal class TvPlayerFavourite(val favourite: Boolean, val line: String?, val toggle: () -> Unit)

/**
 * The playing track's rating as this device knows it (0 unrated, null unknown), and [rate] to set
 * one, 0 removing it. The stars themselves live in the listening options panel ([TvRatingStars]);
 * a rating's outcome line is the heart's ([TvPlayerFavourite.line]).
 */
internal class TvPlayerRating(val rating: Int?, val rate: (Int) -> Unit)

/**
 * A saved account not yet connected in this process (spec §13.1): [line] says what waits for the
 * server, and [reconnect] connects it in place.
 */
internal class TvPlayerSaved(val line: String, val reconnect: () -> Unit)

@Composable
internal fun TvNowPlaying(account: SearchAccount?, state: AndroidPlaybackState, playback: AndroidPlaybackController?) {
    val context = LocalContext.current
    // A cold notification entry owns a foreground session too: no library activity is required.
    val foreground = com.legitimateapps.dulcet.library.hostInForeground()
    val library = remember(account) {
        account?.let { runCatching { LibrarySession(context, it, foreground, restoredAccount = true) }.getOrNull() }
    }
    library?.let {
        com.legitimateapps.dulcet.library.LibraryLifecycle(it)
        TvPlaylistQuestion(it)
    }
    val current = state.queue.getOrNull(state.currentIndex ?: -1)?.track
    val ownTrack = current?.takeIf { account != null && it.providerInstanceId == account.providerInstanceId }
    val wishlist = library?.discoverWishlist
    WatchSongRequests(wishlist, state.queue.map { it.track }.filter { it.providerInstanceId == account?.providerInstanceId })
    // A streaming service's song is no library song: it has its request where the heart is, and no rating.
    val rawId = ownTrack?.takeIf { it.service == null }?.rawId
    val target = remember(rawId) { rawId?.let { AndroidLibraryEntity(AndroidLibraryEntityKind.Track, it) } }
    val favourite = if (library != null && target != null) {
        val value = rememberWatchedFavourite(library, target)
        val line = rememberOutcomeLines(library, listOf(target)).firstOrNull()?.second
        TvPlayerFavourite(value == true, line) { library.setFavourite(target, value != true) }
    } else {
        null
    }
    val rating = if (library != null && target != null) {
        TvPlayerRating(rememberWatchedRating(library, target)) { library.setRating(target, it) }
    } else {
        null
    }
    val lyrics: (@Composable () -> Unit)? = if (library != null && ownTrack != null) {
        { TvLyricsPanel(library, state) }
    } else {
        null
    }
    val currentConnection = library?.connection?.collectAsState()?.value
    val saved = if (library != null && account != null && currentConnection != null) {
        val connection = rememberStatedConnection(currentConnection)
        val line = if (state.needsReconnect) context.getString(SharedR.string.now_playing_needs_reconnect)
            else context.resources.savedAccountLine(connection, account) ?: context.resources.connectionLine(connection)
        line?.let { TvPlayerSaved(it, library::connectSavedAccount) }
    } else {
        null
    }
    val hint = if (library != null && account != null && (current == null || ownTrack != null)) {
        val notes = remember { runCatching { context.getSharedPreferences("dulcet.ui", 0) }.getOrNull() }
        val online = currentConnection is LibraryConnectionState.Online
        val hint = rememberServiceHint(library.streamingServices, notes, account.providerInstanceId, state, online, playback)
        if (hint.connecting) TvConnectService(account, library.streamingServices, hint.songs) { hint.connecting = false }
        if (hint.shown) TvPlayerHint(hint.songs, { hint.connecting = true }, hint::close) else null
    } else null
    val provider = playback?.providerInstanceId ?: account?.providerInstanceId
    val opening = provider?.let { PlaybackService.openingTitle(it) }
    if (!state.hasSession && provider != null && (opening != null || state.playWhenReady)) {
        TvOpeningSong(opening ?: state.title) {
            if (opening != null) PlaybackService.pauseOpening(provider) else playback?.pause()
        }
        return
    }
    val screenAccount = if (state.hasSession && current != null && ownTrack == null) null else account
    TvNowPlayingScreen(screenAccount, if (opening != null) state.copy(playWhenReady = true) else state, remember(playback, context) { playback?.let { ControllerActions(it, context) } }, favourite, lyrics, saved,
        listening = playback?.let { controller -> {
            TvListeningSessionButton(state, controller::setAutoplay, controller::setSleepTimer, controller::setCrossfade, rating)
            if (library != null && account != null) TvPlayerSongMenu(account, library, ownTrack)
        } },
        hint = hint,
        request = ownTrack?.takeIf { it.service != null }?.let { track -> { TvSongRequest(wishlist, track) } })
}

@Composable
private fun TvPlayerSongMenu(account: SearchAccount, session: LibrarySession, track: AndroidTrack?) {
    val context = LocalContext.current
    var menu by remember { mutableStateOf<AndroidTrack?>(null) }
    var choosing by remember { mutableStateOf<TvPlaylistAddition?>(null) }
    val song by rememberUpdatedState(track?.takeIf { it.service == null && it.providerInstanceId == account.providerInstanceId })
    if (song != null) IconButton(onClick = { menu = song }, modifier = Modifier.testTag("tv.player.more")) {
        Icon(DulcetIcons.MoreVert, stringResource(R.string.tv_more_options))
    }
    choosing?.let { TvAddToPlaylist(session, it, account) { choosing = null } }
    val selected = menu ?: return
    val title = context.resources.trackDisplayTitle(selected.title)
    fun open(place: String, id: String) {
        context.startActivity(Intent(context, TvSearchActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(PlaybackIntents.PROVIDER, selected.providerInstanceId).putExtra(place, id))
    }
    TvQueueMenu("tv.player.actions", title, listOfNotNull(
        selected.albumRawId?.takeIf { it.isNotBlank() }?.let { album ->
            TvQueueChoice(stringResource(R.string.tv_go_to_album), "tv.player.album", DulcetIcons.Album) { open(PLAYER_ALBUM, album) }
        },
        selected.artistRawId?.takeIf { it.isNotBlank() }?.let { artist ->
            TvQueueChoice(stringResource(R.string.tv_go_to_artist), "tv.player.artist", DulcetIcons.Person) { open(PLAYER_ARTIST, artist) }
        },
        TvQueueChoice(stringResource(R.string.tv_playlist_add), "tv.player.playlist", DulcetIcons.PlaylistAdd) {
            choosing = TvPlaylistAddition.Songs(listOf(selected.rawId), title)
        },
    ), stringResource(SharedR.string.queue_cancel), supporting = selected.artist,
        artwork = { TvArtwork(account, selected.artworkKey, TV_ADD_ART_REQUEST, ArtworkEntity.Song) }) { menu = null }
}

/** The upcoming entries: what follows the playing track; the queue panel lists exactly these. */
internal fun AndroidPlaybackState.upcoming(): List<AndroidQueueEntry> =
    queue.drop((currentIndex ?: -1) + 1)

internal class TvPlayerHint(val songs: List<StreamingFind>, val connect: () -> Unit, val close: () -> Unit)

@Composable
private fun TvHintOnCover(account: SearchAccount?, hint: TvPlayerHint, focus: FocusRequester) {
    Column(Modifier.fillMaxWidth().padding(TvSpacing.s).background(Color.Black.copy(alpha = .78f), RoundedCornerShape(TV_CARD_RADIUS))
        .padding(TvSpacing.m), verticalArrangement = Arrangement.spacedBy(TvSpacing.m)) {
        Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.m), verticalAlignment = Alignment.CenterVertically) {
            // At the largest text the words need the whole width.
            if (LocalDensity.current.fontScale <= 1.3f) TvServiceCovers(account, hint.songs, TV_HINT_COVER) // design-token: allow a limit, not a size
            Text(stringResource(SharedR.string.streaming_hint_station), style = MaterialTheme.typography.titleMedium, color = Color.White)
        }
        val spoken = stringResource(SharedR.string.streaming_hint_connect)
        Button(hint.connect, Modifier.fillMaxWidth().focusRequester(focus).testTag("tv.player.hint.connect").semantics { contentDescription = spoken }) {
            Text(stringResource(R.string.tv_connect))
        }
    }
}

private val immediatePlaybackKeys = setOf(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY,
    KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK)

/** Lean-back Now Playing for [state]; null [playback] before the service is bound or without an account. */
@Composable
internal fun TvNowPlayingScreen(
    account: SearchAccount?,
    state: AndroidPlaybackState,
    playback: TvPlayerActions?,
    favourite: TvPlayerFavourite? = null,
    lyrics: (@Composable () -> Unit)? = null,
    saved: TvPlayerSaved? = null,
    listening: (@Composable () -> Unit)? = null,
    /** Stands where the heart is for a song a streaming service plays. */
    request: (@Composable () -> Unit)? = null,
    hint: TvPlayerHint? = null,
) {
    val playFocus = remember { FocusRequester() }
    val queueFocus = remember { FocusRequester() }
    val emptyFocus = remember { FocusRequester() }
    val firstFocus = rememberFirstFocus()
    // Lyrics fill the reading area while on (§18.4); the setting outlives a song change.
    var showLyrics by rememberSaveable { mutableStateOf(false) }
    // Up Next is a destination of its own, opened from the transport's Queue button.
    var queueOpen by rememberSaveable { mutableStateOf(false) }
    var restoreQueueFocus by remember { mutableStateOf(false) }
    val hasUpcoming = state.upcoming().isNotEmpty()
    val hintFocus = remember { FocusRequester() }
    val card = hint?.takeIf { state.hasSession && !queueOpen }
    val playing = state.hasSession && state.playWhenReady && state.error == null && !state.needsReconnect
    val watching = playing && !queueOpen && LocalWindowInfo.current.isWindowFocused
    val canRest = watching && !showLyrics && card == null && playback != null
    var presses by remember { mutableStateOf(0) }
    var calm by remember(canRest) { mutableStateOf(false) }
    var drift by remember(calm) { mutableStateOf(0) }
    LaunchedEffect(canRest, presses) {
        if (!canRest) return@LaunchedEffect
        delay(12_000)
        calm = true
        while (true) {
            delay(30_000)
            drift = (drift + 1) % 4
        }
    }
    LaunchedEffect(playback != null, state.hasSession, card != null, calm) {
        if (card != null) {
            firstFocus.give(hintFocus)
        } else if (state.hasSession) {
            if (playback != null) firstFocus.give(playFocus)
        } else {
            firstFocus.give(emptyFocus)
        }
    }
    LaunchedEffect(queueOpen, hasUpcoming, restoreQueueFocus) {
        // Back from the queue lands on the button that opened it; if the queue emptied meanwhile
        // (its button is gone), on Play/Pause.
        if (!queueOpen && restoreQueueFocus) {
            restoreQueueFocus = false
            if (card == null) runCatching { (if (hasUpcoming && playback != null) queueFocus else playFocus).requestFocus() }
        }
    }
    if (!state.hasSession) {
        TvPlayerEmpty(account != null, emptyFocus, saved, needsReconnect = state.needsReconnect)
        return
    }
    val view = LocalView.current
    if (watching) DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    if (card != null) BackHandler(onBack = card.close)
    fun wake() {
        presses++
        calm = false
    }
    BackHandler(enabled = calm) { wake() }
    // A held wake key belongs to the calm player through its repeats and release.
    val waking = remember { mutableSetOf<Key>() }
    Surface(Modifier.fillMaxSize().onPreviewKeyEvent { event ->
        if (event.type == KeyEventType.KeyUp) {
            if (waking.remove(event.key)) return@onPreviewKeyEvent true
        } else if (event.type == KeyEventType.KeyDown) {
            if (event.nativeKeyEvent.repeatCount == 0) waking.remove(event.key)
            if (event.key in waking) return@onPreviewKeyEvent true
            val wasCalm = calm
            wake()
            if (wasCalm && event.nativeKeyEvent.keyCode !in immediatePlaybackKeys) {
                waking.add(event.key)
                return@onPreviewKeyEvent true
            }
        }
        if (card == null) return@onPreviewKeyEvent false
        when (event.key) {
            Key.DirectionLeft, Key.DirectionRight, Key.DirectionUp, Key.DirectionDown -> true
            Key.Back -> { if (event.type == KeyEventType.KeyDown) card.close(); true }
            else -> false
        }
    }) {
        Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(listOf(
            MaterialTheme.colorScheme.primary.copy(alpha = 0.18f), MaterialTheme.colorScheme.surface)))) {
            Row(
                Modifier.fillMaxSize().padding(horizontal = TV_PAGE_GUTTER, vertical = TV_SAFE_VERTICAL)
                    .offset(if (drift == 1) TvSpacing.s else if (drift == 3) -TvSpacing.s else 0.dp,
                        if (drift == 2) TvSpacing.s else if (drift == 3) -TvSpacing.s else 0.dp),
                horizontalArrangement = Arrangement.spacedBy(TvSpacing.xxxl),
            ) {
                Box(
                    Modifier.width(TV_PLAYER_COVER_COLUMN).fillMaxHeight(),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Box(Modifier.size(TV_PLAYER_COVER_REQUEST.dp).testTag("tv.player.artwork")) {
                        TvArtwork(
                            account, state.queue.getOrNull(state.currentIndex ?: -1)?.track?.artworkKey ?: state.artworkKey,
                            TV_PLAYER_COVER_REQUEST, ArtworkEntity.Song,
                        )
                        // Keep the skip notice on the cover, clear of all focus stops (spec §12.12 rule 8).
                        if (!calm) Column(Modifier.matchParentSize()) {
                            SkipNoticeRegion(state.skipNotice, visible = true, MaterialTheme.colorScheme.inverseSurface,
                                MaterialTheme.colorScheme.inverseOnSurface, MaterialTheme.typography.titleMedium,
                                Modifier.fillMaxWidth().weight(1f))
                            if (card != null) TvHintOnCover(account, card, hintFocus)
                        }
                    }
                }
                if (calm) {
                    Text(state.title, Modifier.weight(1f).align(Alignment.CenterVertically)
                        .focusRequester(playFocus).focusable().testTag("tv.player.calm"),
                        style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold,
                        maxLines = 3, overflow = TextOverflow.Ellipsis)
                    return@Row
                }
                BoxWithConstraints(Modifier.weight(1f).fillMaxHeight()) {
                    val previewLimit = (maxHeight - TV_PLAYER_FACE_MIN_HEIGHT).coerceAtLeast(0.dp)
                    Column(Modifier.fillMaxSize()) {
                        if (queueOpen && playback != null) {
                            TvQueuePanel(account, state, playback, onClose = {
                                queueOpen = false
                                restoreQueueFocus = true
                            })
                            return@Column
                        }
                        val track = state.queue.getOrNull(state.currentIndex ?: -1)
                        val canShowLyrics = lyrics != null && track != null
                        val lyricsOn = canShowLyrics && showLyrics
                        Column(
                            Modifier.weight(1f).fillMaxWidth().padding(horizontal = TV_ROW_INSET),
                            verticalArrangement = if (lyricsOn) Arrangement.Top else Arrangement.Bottom,
                        ) {
                            Text(
                                state.title.ifBlank { stringResource(R.string.tv_player_loading) },
                                style = if (lyricsOn) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("tv.player.title"),
                            )
                            Spacer(Modifier.height(TvSpacing.s))
                            TvPlayerMetadata(state)
                            favourite?.line?.let {
                                Text(it, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(top = TvSpacing.s).testTag("tv.player.favourite.outcome"))
                            }
                            if (lyricsOn) {
                                Box(Modifier.weight(1f).fillMaxWidth()) { lyrics.invoke() }
                            } else {
                                Spacer(Modifier.height(TvSpacing.xl))
                            }
                        }
                        Column(Modifier.fillMaxWidth().padding(horizontal = TV_ROW_INSET)) {
                            TvScrubber(state, playback)
                            if (state.error != null) Text(playbackFailureMessage(state),
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(top = TvSpacing.m).testTag("tv.player.error"))
                            // Between the scrubber and the transport, so UP from Play reaches Reconnect.
                            saved?.let { notice ->
                                Row(Modifier.padding(top = TvSpacing.m), verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(TvSpacing.l)) {
                                    TvAction(stringResource(SharedR.string.library_reconnect), "tv.player.reconnect", onClick = notice.reconnect)
                                    Text(notice.line, style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.testTag(if (state.needsReconnect) "tv.player.needsReconnect" else "tv.player.saved"))
                                }
                            }
                            Spacer(Modifier.height(TvSpacing.l))
                            TvTransport(state, playback, playFocus, queueFocus = null) { queueOpen = true }
                            Spacer(Modifier.height(TvSpacing.m))
                            TvPlayerSecondary(favourite, lyricsOn = if (canShowLyrics) showLyrics else null,
                                toggleLyrics = { showLyrics = !showLyrics }, listening = listening, request = request,
                                queueFocus = if (playback != null && hasUpcoming) queueFocus else null, openQueue = { queueOpen = true })
                        }
                        // The reserved preview height is the same in both modes, so switching lyrics
                        // keeps the scrubber, transport and focused action on the same coordinates.
                        TvQueuePreview(account, state, playback, Modifier.heightIn(max = previewLimit),
                            visible = !lyricsOn) { queueOpen = true }
                    }
                }
            }
        }
    }
}

@Composable
private fun TvPlayerMetadata(state: AndroidPlaybackState) {
    val metadata = listOfNotNull(state.artist, state.album).joinToString(" · ")
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(TvSpacing.xl),
    ) {
        Text(metadata, Modifier.weight(1f).testTag("tv.player.meta"),
            style = tvMetaLineStyle(), maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (state.sleepTimer != null) {
            Row(
                Modifier.testTag("tv.player.sleep.active"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(TvSpacing.xs),
            ) {
                Icon(TvPlayerGlyphs.SleepTimer, null, Modifier.size(TV_CONTROL_ICON),
                    tint = MaterialTheme.colorScheme.primary)
                Text(sleepTimerLabel(state.sleepTimer, state.sleepRemainingMilliseconds),
                    style = tvMetaLineStyle(), color = MaterialTheme.colorScheme.primary,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/**
 * Nothing playing: no session, so no scrubber or transport — a headline, one reason line, a saved
 * account's reconnect when there is one, and a focused way on: connect an account, or browse the
 * library of a connected one.
 */
@Composable
private fun TvPlayerEmpty(signedIn: Boolean, emptyFocus: FocusRequester, saved: TvPlayerSaved?, needsReconnect: Boolean) {
    val context = LocalContext.current
    Surface(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().padding(horizontal = TV_PAGE_GUTTER), contentAlignment = Alignment.Center) {
            TvEmptyState(
                title = stringResource(R.string.tv_player_nothing_title),
                hint = stringResource(if (signedIn) R.string.tv_player_nothing_body else R.string.tv_player_needs_account),
                tag = "tv.player.empty",
                icon = TvEmptyIcons.Player,
                content = {
                    saved?.let { notice ->
                        Text(notice.line, Modifier.testTag(if (needsReconnect) "tv.player.needsReconnect" else "tv.player.saved"),
                            style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(TvSpacing.l))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(TvSpacing.l)) {
                        saved?.let { notice ->
                            TvAction(stringResource(SharedR.string.library_reconnect), "tv.player.reconnect", onClick = notice.reconnect)
                        }
                        Button(
                            onClick = {
                                context.startActivity(Intent(context, TvSearchActivity::class.java)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                (context as? android.app.Activity)?.finish()
                            },
                            modifier = Modifier.focusRequester(emptyFocus)
                                .testTag(if (signedIn) "tv.player.browse" else "tv.player.connect"),
                        ) {
                            Text(stringResource(if (signedIn) SharedR.string.library_browse_music else R.string.tv_player_connect))
                        }
                    }
                },
            )
        }
    }
}

/**
 * The transport, centred on the filled Play/Pause that takes the player's initial focus: Previous and
 * Next beside it, Shuffle and Repeat smaller and toggle-styled, and the Queue button — the way to Up
 * Next — at its end.
 */
@Composable
private fun TvTransport(state: AndroidPlaybackState, playback: TvPlayerActions?, playFocus: FocusRequester,
                        queueFocus: FocusRequester?, openQueue: () -> Unit) {
    val live = playback != null
    // tv-material buttons can keep an onClick from an earlier composition: read the modes live.
    val current by rememberUpdatedState(state)
    Row(horizontalArrangement = Arrangement.spacedBy(20.dp), verticalAlignment = Alignment.CenterVertically) {
        TvToggle(DulcetIcons.Shuffle,
            stringResource(if (state.shuffle) R.string.tv_player_shuffle_on else R.string.tv_player_shuffle_off),
            on = state.shuffle, enabled = live, tag = "tv.player.shuffle") { playback?.setShuffle(!current.shuffle) }
        IconButton(onClick = { playback?.previous() }, enabled = live && (state.canGoPrevious || state.canRestart),
            modifier = Modifier.testTag("tv.player.previous")) {
            Icon(DulcetIcons.SkipPrevious, stringResource(R.string.tv_player_previous))
        }
        // Quiet at rest like every control, so the focused one is the only bright thing on screen.
        Button(onClick = { playback?.togglePlayPause() }, enabled = live,
            contentPadding = PaddingValues(0.dp),
            modifier = Modifier.size(64.dp).focusRequester(playFocus).testTag("tv.player.playpause")) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Icon(if (state.playWhenReady) DulcetIcons.Pause else DulcetIcons.Play,
                    stringResource(if (state.playWhenReady) R.string.tv_player_pause else R.string.tv_player_play), Modifier.size(36.dp))
            }
        }
        IconButton(onClick = { playback?.next() }, enabled = live && state.canGoNext,
            modifier = Modifier.testTag("tv.player.next")) {
            Icon(DulcetIcons.SkipNext, stringResource(R.string.tv_player_next))
        }
        val repeat = when (state.repeatMode) {
            AndroidRepeatMode.Off -> R.string.tv_player_repeat_off
            AndroidRepeatMode.All -> R.string.tv_player_repeat_all
            AndroidRepeatMode.One -> R.string.tv_player_repeat_one
        }
        TvToggle(if (state.repeatMode == AndroidRepeatMode.One) DulcetIcons.RepeatOne else DulcetIcons.Repeat,
            stringResource(repeat), on = state.repeatMode != AndroidRepeatMode.Off, enabled = live,
            tag = "tv.player.repeat") { playback?.cycleRepeatMode() }
        if (queueFocus != null) {
            IconButton(onClick = openQueue, modifier = Modifier.focusRequester(queueFocus).testTag("tv.player.queue")) {
                Icon(DulcetIcons.QueueMusic, stringResource(R.string.tv_player_up_next))
            }
        }
    }
}

/**
 * The secondary group under the transport: the heart — its state is the filled or outlined glyph on
 * the same neutral container, never colour — then lyrics, queue, listening options and More. The lyrics toggle's on state is
 * a primary container; focus stays scale and border.
 */
@Composable
private fun TvPlayerSecondary(favourite: TvPlayerFavourite?, lyricsOn: Boolean?, toggleLyrics: () -> Unit,
                              listening: (@Composable () -> Unit)?, queueFocus: FocusRequester? = null,
                              openQueue: () -> Unit = {}, request: (@Composable () -> Unit)? = null) {
    if (request == null && favourite == null && lyricsOn == null && listening == null && queueFocus == null) return
    Row(horizontalArrangement = Arrangement.spacedBy(20.dp), verticalAlignment = Alignment.CenterVertically) {
        request?.invoke()
        if (favourite != null) {
            val latest by rememberUpdatedState(favourite)
            IconButton(onClick = { latest.toggle() },
                modifier = Modifier.testTag("tv.player.favourite").semantics { selected = favourite.favourite }) {
                Icon(if (favourite.favourite) DulcetIcons.Favourite else DulcetIcons.FavouriteBorder,
                    stringResource(if (favourite.favourite) SharedR.string.library_favourite_remove else SharedR.string.library_favourite_add))
            }
        }
        if (lyricsOn != null) {
            IconButton(onClick = toggleLyrics,
                modifier = Modifier.testTag("tv.player.lyrics").semantics { selected = lyricsOn },
                colors = if (lyricsOn) IconButtonDefaults.colors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                ) else IconButtonDefaults.colors()) {
                Icon(DulcetIcons.Lyrics, stringResource(SharedR.string.lyrics_title))
            }
        }
        if (queueFocus != null) IconButton(onClick = openQueue,
            modifier = Modifier.focusRequester(queueFocus).testTag("tv.player.queue")) {
            Icon(DulcetIcons.QueueMusic, stringResource(R.string.tv_player_up_next))
        }
        listening?.invoke()
    }
}

/** A small two-state control: its on state is a tonal container, its description says the state. */
@Composable
private fun TvToggle(icon: ImageVector, description: String, on: Boolean, enabled: Boolean, tag: String, onClick: () -> Unit) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(40.dp).testTag(tag).semantics { selected = on },
        colors = if (on) IconButtonDefaults.colors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ) else IconButtonDefaults.colors(),
    ) { Icon(icon, description, Modifier.size(22.dp)) }
}

/**
 * The position, and a scrubber a remote can move: focused, the track grows a thumb and the position
 * reads in the lit colour, and LEFT and RIGHT seek back and forward by [SEEK_STEP_MILLISECONDS];
 * accessibility services can set the position directly. Repeated presses add up from the last target,
 * not from a position the player has not published yet.
 */
@Composable
private fun TvScrubber(state: AndroidPlaybackState, playback: TvPlayerActions?) {
    val duration = state.durationMilliseconds?.takeIf { it > 0 }
    val seekable = playback != null && state.seekable && duration != null
    var target by remember { mutableStateOf<Long?>(null) }
    // The target stands until the player publishes a position at it, or for a few seconds if it never does.
    LaunchedEffect(target, state.positionMilliseconds) {
        val pending = target ?: return@LaunchedEffect
        if (kotlin.math.abs(state.positionMilliseconds - pending) < SEEK_STEP_MILLISECONDS / 5) target = null
        else { delay(3_000); target = null }
    }
    val shown = target ?: state.positionMilliseconds
    val fraction = if (duration == null) 0f else (shown.toFloat() / duration).coerceIn(0f, 1f)
    var focused by remember { mutableStateOf(false) }
    val label = stringResource(R.string.tv_player_position)
    fun seekTo(position: Long) {
        val end = duration ?: return
        val clamped = position.coerceIn(0, end)
        target = clamped
        playback?.seek(clamped)
    }
    Column(
        Modifier.fillMaxWidth()
            .onFocusChanged { focused = it.isFocused }
            .onPreviewKeyEvent { event ->
                if (!seekable || event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.DirectionLeft -> { seekTo(shown - SEEK_STEP_MILLISECONDS); true }
                    Key.DirectionRight -> { seekTo(shown + SEEK_STEP_MILLISECONDS); true }
                    else -> false
                }
            }
            .semantics {
                contentDescription = label
                progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f)
                if (seekable) setProgress { value -> seekTo((value * duration!!).toLong()); true }
            }
            .focusable(seekable)
            .testTag("tv.player.scrubber"),
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth().height(if (focused) 12.dp else 6.dp)) {
            val thumb = 12.dp
            Box(Modifier.fillMaxWidth().height(if (focused) 10.dp else 6.dp).align(Alignment.Center)
                .clip(RoundedCornerShape(5.dp))
                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = if (focused) 0.35f else 0.2f))) {
                Box(Modifier.fillMaxWidth(fraction).fillMaxHeight()
                    .background(if (focused) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.primary))
            }
            if (focused) {
                Box(Modifier.align(Alignment.CenterStart)
                    .padding(start = ((maxWidth - thumb) * fraction).coerceAtLeast(0.dp))
                    .size(thumb).clip(CircleShape).background(MaterialTheme.colorScheme.onSurface))
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 6.dp)) {
            Text(clock(shown), style = MaterialTheme.typography.bodyMedium,
                color = if (focused) MaterialTheme.colorScheme.primary else Color.Unspecified,
                modifier = Modifier.testTag("tv.player.position"))
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                state.queue.getOrNull(state.currentIndex ?: -1)?.track?.let { track ->
                    track.service?.let { TvServiceMark(it, track.providerInstanceId) }
                }
            }
            Text(duration?.let(::clock).orEmpty(), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/** Glyphs drawn here on the Material 24-unit grid, as [DulcetIcons] are, kept to what this screen needs. */
internal object TvPlayerGlyphs {
    /** A crescent moon: a sleep timer running. */
    val SleepTimer: ImageVector = glyph("SleepTimer",
        "M12.34 2.02C6.59 1.82 2 6.42 2 12c0 5.52 4.48 10 10 10 3.71 0 6.93-2.02 8.66-5.02-7.51-.25-12.09-8.43-8.32-14.96z")

    /** Three bars: the track being played, in the queue panel's Now playing summary. */
    val NowPlaying: ImageVector = glyph("NowPlaying", "M10 20h4V4h-4v16zm-6 0h4v-8H4v8zM16 9v11h4V9h-4z")

    private fun glyph(name: String, path: String): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
            .addPath(addPathNodes(path), fill = SolidColor(Color.Black))
            .build()
}

/** Seeks [step] from the published position, within the track, when the track can seek. */
private fun AndroidPlaybackController.seekStep(step: Long) {
    val current = state.value
    val duration = current.durationMilliseconds?.takeIf { it > 0 } ?: return
    if (!current.seekable) return
    seek((current.positionMilliseconds + step).coerceIn(0, duration))
}

/** How far one press of LEFT or RIGHT on the scrubber, or a remote's rewind or fast-forward key, moves. */
internal const val SEEK_STEP_MILLISECONDS = 10_000L
