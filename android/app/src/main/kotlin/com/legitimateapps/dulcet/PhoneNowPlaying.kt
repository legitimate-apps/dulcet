package com.legitimateapps.dulcet

import com.legitimateapps.dulcet.playback.playFromApp
import com.legitimateapps.dulcet.playback.PlaybackService
import android.widget.Toast
import androidx.compose.ui.platform.LocalContext
import com.legitimateapps.dulcet.ui.WatchSongRequests
import com.legitimateapps.dulcet.core.AndroidLibraryEntity
import com.legitimateapps.dulcet.core.AndroidLibraryEntityKind
import com.legitimateapps.dulcet.core.AndroidQueueEntry
import com.legitimateapps.dulcet.library.LibrarySession
import com.legitimateapps.dulcet.library.libraryResources
import com.legitimateapps.dulcet.library.connectionLine
import com.legitimateapps.dulcet.library.rememberStatedConnection
import com.legitimateapps.dulcet.library.savedAccountLine
import com.legitimateapps.dulcet.library.outcomeLines
import com.legitimateapps.dulcet.library.rememberWatchedFavourite
import com.legitimateapps.dulcet.library.rememberWatchedRating
import com.legitimateapps.dulcet.library.rememberNowPlayingLyrics
import com.legitimateapps.dulcet.ui.MAX_RATING
import com.legitimateapps.dulcet.ui.RatingStars

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.ui.semantics.onClick
import kotlinx.coroutines.delay
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.legitimateapps.dulcet.core.AndroidLyricsState
import com.legitimateapps.dulcet.core.AndroidPlaybackController
import com.legitimateapps.dulcet.core.AndroidPlaybackState
import com.legitimateapps.dulcet.core.AndroidRepeatMode
import com.legitimateapps.dulcet.core.AndroidTrack
import com.legitimateapps.dulcet.library.DiscoverWishlistSession
import com.legitimateapps.dulcet.search.SearchAccount
import com.legitimateapps.dulcet.ui.ArtworkImages
import com.legitimateapps.dulcet.ui.DulcetIcons
import com.legitimateapps.dulcet.ui.ArtworkEntity
import com.legitimateapps.dulcet.ui.SkipNoticeRegion
import com.legitimateapps.dulcet.ui.queueEditRefused
import com.legitimateapps.dulcet.ui.rememberSkipNoticeCard
import com.legitimateapps.dulcet.shared.R as SharedR
import com.legitimateapps.dulcet.ui.playbackFailureMessage
import kotlin.math.roundToInt

/**
 * The mini player: one tonal playback surface above the tab bar, separated from it by margins and
 * rounded corners, with one progress edge in either play state and 48 dp targets.
 */
@Composable
internal fun MiniPlayer(
    account: SearchAccount,
    state: AndroidPlaybackState,
    playback: AndroidPlaybackController?,
    open: () -> Unit,
) {
    val shape = MaterialTheme.shapes.medium
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = shape,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = DulcetSpacing.pageGutter, end = DulcetSpacing.pageGutter, bottom = DulcetSpacing.s)
            .testTag("player.mini")
            .clip(shape)
            .clickable(onClick = open),
    ) {
        Column {
            val duration = state.durationMilliseconds?.takeIf { it > 0 }
            Row(
                Modifier.padding(horizontal = DulcetSpacing.m, vertical = DulcetSpacing.s),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Artwork(account, state.artworkKey, state.title, DulcetSizes.compactArt, entity = ArtworkEntity.Song)
                Column(Modifier.weight(1f).padding(horizontal = DulcetSpacing.m)) {
                    Text(state.title.ifBlank { stringResource(R.string.now_playing_loading) },
                        style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("player.mini.title"))
                    // A Play that needs the server of a saved account (§13.1) says so where it was pressed.
                    if (state.needsReconnect) {
                        Text(stringResource(R.string.mini_player_needs_reconnect), style = MaterialTheme.typography.bodySmall,
                            maxLines = 2, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.testTag("player.mini.needsReconnect"))
                    } else state.artist?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                PlayPauseButton(state, playback, filled = false, size = DulcetSizes.touchTarget)
                IconButton(onClick = { playback?.next() }, enabled = state.canGoNext, modifier = Modifier.testTag("player.mini.next")) {
                    Icon(DulcetIcons.SkipNext, stringResource(R.string.action_next))
                }
            }
            // The track clears the rounded corners and leaves room below the metadata at large text.
            LinearProgressIndicator(
                progress = { if (duration == null) 0f else (state.positionMilliseconds.toFloat() / duration).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().padding(horizontal = DulcetSpacing.m)
                    .padding(bottom = DulcetSpacing.xs).height(DulcetPlayerSizes.miniProgressThickness),
                trackColor = MaterialTheme.colorScheme.outline,
                drawStopIndicator = {},
            )
        }
    }
}

/**
 * Play/Pause. [filled] is the full player's primary button: filled, and its shape morphs — a circle
 * while playing, a rounded square paused — so the state reads from more than the glyph. Unfilled is
 * the mini player's tonal button. While the track prepares or buffers, the slot shows a progress
 * indicator instead of the glyph; the button still toggles.
 */
@Composable
private fun PlayPauseButton(state: AndroidPlaybackState, playback: AndroidPlaybackController?, filled: Boolean, size: Dp) {
    val opening = playback != null && PlaybackService.opening(playback.providerInstanceId)
    val playing = opening || state.playWhenReady
    val label = stringResource(if (playing) R.string.action_pause else R.string.action_play)
    val toggle: () -> Unit = { if (playing) playback?.pause() else playback?.playFromApp() }
    val buffering = state.hasSession && !opening && playing && (state.phase == "Preparing" || state.phase == "Buffering")
    val modifier = Modifier.size(size)
        .semantics { contentDescription = label }
        .testTag(if (filled) "player.playpause" else "player.mini.playpause")
    val content: @Composable () -> Unit = {
        if (buffering) CircularProgressIndicator(Modifier.size(size * 0.4f), color = LocalContentColor.current)
        else Icon(if (playing) DulcetIcons.Pause else DulcetIcons.Play, null, Modifier.size(size * 0.45f))
    }
    if (filled) {
        val corner by animateFloatAsState(if (playing) 50f else 22f, label = "playpause-shape")
        FilledIconButton(onClick = toggle, shape = RoundedCornerShape(corner.toInt()),
            modifier = modifier, content = content)
    } else {
        FilledTonalIconButton(onClick = toggle, modifier = modifier, content = content)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NowPlayingScreen(
    account: SearchAccount,
    state: AndroidPlaybackState,
    playback: AndroidPlaybackController,
    library: LibrarySession? = null,
    places: PlayerPlaces? = null,
    close: () -> Unit,
) {
    var showQueue by rememberSaveable { mutableStateOf(false) }
    var showLyrics by rememberSaveable { mutableStateOf(false) }
    var showMore by rememberSaveable { mutableStateOf(false) }
    var showSleep by rememberSaveable { mutableStateOf(false) }
    val track = state.queue.getOrNull(state.currentIndex ?: -1)
    val lyrics = library?.let { rememberNowPlayingLyrics(it, state) }
    val lyricsMissing = lyrics?.publication?.state == AndroidLyricsState.None
    val wishlist = library?.discoverWishlist
    WatchSongRequests(wishlist, state.queue.map { it.track })
    // The header's library control, trailing the title: the heart, or for a streaming service's song its request.
    // The stars live in the More sheet.
    val heart: (@Composable () -> Unit)? = library?.let { session -> {
        if (track?.track?.service != null) SongRequestButton(wishlist, track.track, "player.request") else NowPlayingFavourite(session, state)
    } }
    // A saved account not yet connected (§13.1): what the player can do without the server, and Reconnect.
    val saved: (@Composable () -> Unit)? = library?.let { session -> { NowPlayingSavedNotice(session, account, state) } }
    val surface = MaterialTheme.colorScheme.surface
    val accent = state.artworkKey?.let { ArtworkImages.accent(account, it) }
    // The artwork's accent tints the scheme's container, so container/content contrast stays the theme's.
    val top by animateColorAsState(
        accent?.copy(alpha = 0.32f)?.compositeOver(MaterialTheme.colorScheme.surfaceContainerHigh)
            ?: MaterialTheme.colorScheme.surfaceContainerHigh,
        label = "now-playing-background")
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(top, surface))).testTag("player.full")
        // The player covers the pages beneath it; touches must not fall through to them. A pointer
        // handler that consumes nothing, not `clickable`: a clickable merges everything inside it
        // into one node, so a screen reader read the whole player, the skip notice included, as
        // one label, and could not reach the notice on its own. The frame hides the pages beneath
        // from a screen reader while the player is open (`PhoneFrame`).
        .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }) {
        // The player paints its own gradient, not a Surface, so the content colour is set for it —
        // the default is black, unreadable on the dark gradient.
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
            // The app locks no orientation and runs in split screen, so the player lays itself out for
            // the window it is given (`PlayerLayout`).
            PlayerLayout(account, state, playback, close,
                openQueue = { showQueue = true },
                openMore = { showMore = true },
                openSleep = { showSleep = true },
                showLyricsButton = library != null && track != null,
                lyricsChecked = showLyrics,
                lyricsMissing = lyricsMissing,
                onLyrics = { showLyrics = it },
                heart = heart, saved = saved,
                modifier = Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().displayCutoutPadding())
        }
    }
    if (showQueue) UpNextSheet(account, state, playback, wishlist) { showQueue = false }
    if (showMore) NowPlayingMoreSheet(account, state, playback, library, places) { showMore = false }
    if (showSleep) SleepTimerSheet(state, playback::setSleepTimer) { showSleep = false }
    if (showLyrics && library != null && lyrics != null) {
        LyricsSheet(account, library, state, playback, lyrics) { showLyrics = false }
    }
}

/**
 * The smallest cover that hosts the skip notice. On a smaller one, or one where the card would take
 * more than half the cover as drawn, the notice is a banner beneath the header instead.
 */
internal val NOTICE_MIN_COVER = 160.dp
internal const val PLAYER_NOTICE_BANNER_TAG = "player.notice.banner"

private enum class PlayerSlot { Header, Banner, Cover, Info, Error, Scrubber, Transport, Actions }

/** How the player is arranged: stacked, the cover beside the controls, or the cover beside the title with the controls beneath both. */
internal enum class PlayerArrangement { Stacked, Beside, BesideAbove }

private class PlayerPlan(
    val arrangement: PlayerArrangement,
    val playSize: Int,
    val cover: Int, val coverX: Int, val coverY: Int,
    val infoWidth: Int, val infoHeight: Int, val infoX: Int, val infoY: Int, val errorHeight: Int,
    val controlsWidth: Int, val controlsX: Int, val scrubberY: Int, val transportY: Int, val actionsY: Int,
)

/**
 * The full player, laid out for the window it is given (spec §12.12 rule 8). Height goes, in
 * order, to the header and controls (scrubber, transport and secondary actions), the skip notice
 * banner when it cannot fit on the cover, the title with its heart, the error card's first share,
 * the cover's first share, the rest of the error card, the artist, then the rest of the cover. The
 * title and artist, and the error card, each scroll in their own region when cut short. A window
 * taller than wide stacks them; a wider one puts the cover beside them, and when the side beside
 * the cover is too narrow for the transport, or too short for the controls, the scrubber,
 * transport and action row span the window beneath both. In the stacked layout the cover, title
 * and scrubber share a column when the cover is wide enough to give seeking room.
 *
 * The notice lies on the cover, which takes no input, when the cover is at least
 * [NOTICE_MIN_COVER] and the card, with the margin beneath it, takes at most the lower half of it as
 * drawn. Otherwise it is a full-width
 * banner beneath the header and above the title, drawn dense -- no glyph, tighter margins, 12/14 of
 * the text size -- taking its height from the cover and never covering a control; the cover then
 * carries no notice.
 */
@Composable
private fun PlayerLayout(
    account: SearchAccount,
    state: AndroidPlaybackState,
    playback: AndroidPlaybackController,
    close: () -> Unit,
    openQueue: () -> Unit,
    openMore: () -> Unit,
    openSleep: () -> Unit,
    showLyricsButton: Boolean,
    lyricsChecked: Boolean,
    lyricsMissing: Boolean,
    onLyrics: (Boolean) -> Unit,
    heart: (@Composable () -> Unit)?,
    saved: (@Composable () -> Unit)?,
    modifier: Modifier,
) {
    val card = rememberSkipNoticeCard(state.skipNotice, MaterialTheme.typography.bodyMedium)
    val titleStyle = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold)
    val artistStyle = MaterialTheme.typography.titleMedium
    val measurer = rememberTextMeasurer()
    val largeText = isLargeText()
    val opening = PlaybackService.openingTitle(playback.providerInstanceId)
    val displayTitle = when {
        !state.hasSession && opening != null -> opening.ifBlank { stringResource(R.string.now_playing_loading) }
        state.title.isNotBlank() -> state.title
        state.hasSession || state.playWhenReady -> stringResource(R.string.now_playing_loading)
        else -> stringResource(R.string.now_playing_nothing)
    }
    SubcomposeLayout(modifier) { constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val wide = width > height
        val short = height < DulcetPlayerSizes.shortWindow.roundToPx()
        val pad = (if (wide) DulcetSpacing.xl else DulcetSpacing.pageGutter).roundToPx()
        val inner = (width - pad * 2).coerceAtLeast(0)
        // The shortest windows put the secondary actions in the header, with a reserved timer slot.
        val foldActions = height < DulcetPlayerSizes.foldActionsHeight.roundToPx()
        val header = subcompose(PlayerSlot.Header) {
            PlayerHeader(state, close, openMore,
                vertical = if (short) 0.dp else if (wide) DulcetSpacing.xs else DulcetSpacing.s,
                twoLine = !short,
                actions = if (foldActions) {
                    {
                        if (showLyricsButton) LyricsButton(lyricsChecked, lyricsMissing, onLyrics)
                        SleepTimerStatus(state, openSleep, Modifier.size(TOUCH_TARGET))
                        QueueButton(openQueue)
                    }
                } else null,
            )
        }.single().measure(Constraints(maxWidth = inner))
        // Compact-height windows give the title one full-size line, leaving the failure card
        // and transport reachable. Taller windows allow two lines without reserving a blank line.
        val titleMaxLines = if (short) 1 else 2
        val info = subcompose(PlayerSlot.Info) { PlayerInfo(state, displayTitle, heart, titleMaxLines) }.single()
        val error = subcompose(PlayerSlot.Error) { PlayerError(state, saved) }.single()
        val scrubber = subcompose(PlayerSlot.Scrubber) { Column(Modifier.fillMaxWidth()) { Scrubber(state, playback) } }.single()
        // Count the same height with or without a timer, and keep short windows on the header alone.
        val actionsHeight = if (foldActions) 0 else TOUCH_TARGET.roundToPx()
        fun titleRow(infoWidth: Int): Int {
            val heartWidth = if (heart != null) TOUCH_TARGET.roundToPx() else 0
            val titleHeight = measurer.measure(displayTitle, titleStyle, density = this,
                maxLines = titleMaxLines, overflow = TextOverflow.Ellipsis,
                constraints = Constraints(maxWidth = (infoWidth - heartWidth).coerceAtLeast(1))).size.height
            return maxOf(titleHeight, heartWidth)
        }
        val full = DulcetPlayerSizes.fullTransportWidth.roundToPx()
        val compactWidth = DulcetPlayerSizes.compactTransportWidth.roundToPx()
        fun compact(controls: Int) = controls < full || short
        fun playSize(controls: Int, compact: Boolean, tight: Boolean): Int {
            val preferred = when {
                tight -> TOUCH_TARGET
                compact -> DulcetPlayerSizes.compactPlay
                else -> DulcetPlayerSizes.play
            }
            return minOf(preferred.roundToPx(), controls / PLAYER_CONTROL_COLUMNS)
        }
        val floor = DulcetPlayerSizes.coverFloor.roundToPx()
        val tightGap = DulcetSpacing.xs.roundToPx()
        val errorGap = DulcetSpacing.s.roundToPx()

        /** Shares [room] among the title and artist (width [infoWidth]), the error card, and the cover (at most [coverMax]). */
        class Shares(val info: Int, val error: Int, val cover: Int, val spare: Int)
        fun share(room: Int, infoWidth: Int, coverMax: Int, coverFirst: Boolean, reservedInfo: Int = 0): Shares {
            var left = room.coerceAtLeast(0)
            val infoNatural = maxOf(info.maxIntrinsicHeight(infoWidth), reservedInfo)
            val errorNatural = error.maxIntrinsicHeight(infoWidth).let { if (it > 0) it + errorGap else 0 }
            val title = minOf(titleRow(infoWidth), infoNatural, left); left -= title
            var err = minOf(errorNatural, DulcetPlayerSizes.errorFirst.roundToPx(), left); left -= err
            var cover = if (coverFirst) minOf(left, floor, coverMax) else 0; left -= cover
            if (cover < DulcetSizes.compactArt.roundToPx()) { left += cover; cover = 0 }
            val errRest = minOf(left, errorNatural - err); err += errRest; left -= errRest
            val rest = minOf(left, infoNatural - title); left -= rest
            val grow = if (coverFirst && cover > 0) minOf(left, coverMax - cover) else 0; cover += grow; left -= grow
            return Shares(title + rest, err, cover, left)
        }

        fun stacked(banner: Int): PlayerPlan {
            val compact = compact(inner)
            var tr = playSize(inner, compact, tight = false)
            val sc = scrubber.minIntrinsicHeight(inner)
            var scrubberGap = DulcetPlayerSizes.metadataGap.roundToPx()
            var controlsGap = DulcetSpacing.m.roundToPx()
            var actionsGap = if (foldActions) 0 else DulcetSpacing.s.roundToPx()
            var bottom = DulcetSpacing.s.roundToPx()
            val top = header.height + banner
            val coverGap = DulcetSpacing.l.roundToPx()
            var artGap = 0
            fun room() = height - top - artGap - scrubberGap - sc - controlsGap - tr - actionsGap - actionsHeight - bottom
            // Reserve a second title line independently of the playing song.
            val metadataHeight = measurer.measure("M\nM", titleStyle, density = this, maxLines = 2).size.height +
                measurer.measure("M", artistStyle, density = this, maxLines = 1).size.height
            val compactArt = DulcetSizes.compactArt.roundToPx()
            val canReserveMetadata = !short && room() >= metadataHeight + compactArt
            // Large metadata needs separation from the artwork. At regular text sizes, budget
            // the gap when a full-width cover fits, keeping room for the skip notice on small phones.
            val preferredCover = if (largeText) compactArt else inner
            if (canReserveMetadata && room() >= metadataHeight + coverGap + preferredCover) {
                artGap = coverGap
            }
            if (!canReserveMetadata && room() < titleRow(inner) + floor) {
                scrubberGap = tightGap
                controlsGap = tightGap
                actionsGap = if (foldActions) 0 else tightGap
                bottom = 0
                if (room() < titleRow(inner)) {
                    tr = playSize(inner, compact, tight = true)
                }
            }
            val minimum = DulcetPlayerSizes.sharedColumnMinWidth.roundToPx()
            val reservedInfo = if (canReserveMetadata) metadataHeight else 0
            var shares = share(room(), inner, inner, coverFirst = true, reservedInfo = reservedInfo)
            var columnWidth = inner
            // A narrower title or error can wrap and take more height. Resolve that before using
            // the art width for metadata and seeking. Keep the full metadata width if the cover
            // becomes too small for a readable scrubber, as it can in very short split windows.
            var candidate = shares.cover
            while (candidate in minimum until inner) {
                val fit = share(room(), candidate, candidate, coverFirst = true, reservedInfo = reservedInfo)
                if (fit.cover == candidate) {
                    shares = fit
                    columnWidth = candidate
                    break
                }
                candidate = fit.cover
            }
            // Spare height goes half above the cover, half below it, and 0.4 of those shares under the transport.
            val above = (shares.spare * 0.5f / 1.4f).roundToInt()
            val coverY = top + above
            val infoY = coverY + shares.cover + artGap + above
            val scrubberY = infoY + shares.info + shares.error + scrubberGap
            val transportY = scrubberY + sc + controlsGap
            return PlayerPlan(PlayerArrangement.Stacked, tr, shares.cover, pad + (inner - shares.cover) / 2, coverY,
                columnWidth, shares.info, pad + (inner - columnWidth) / 2, infoY, shares.error,
                inner, pad, scrubberY, transportY, transportY + tr + actionsGap)
        }

        fun sideways(banner: Int): PlayerPlan {
            val gap = DulcetSpacing.xl.roundToPx()
            val top = header.height + banner
            val body = (height - top - DulcetSpacing.m.roundToPx()).coerceAtLeast(0)
            val controlsGap = DulcetSpacing.m.roundToPx()
            val infoGap = DulcetSpacing.m.roundToPx()
            val actionsGap = if (foldActions) 0 else DulcetSpacing.s.roundToPx()
            // Half the window for the cover, less if the side beside it would be too narrow for the transport.
            var side = minOf(body, (inner - gap) / 2)
            if (inner - gap - side < compactWidth) side = inner - gap - compactWidth
            val pane = inner - gap - side
            if (side >= floor) {
                val compact = compact(pane)
                val tr = playSize(pane, compact, tight = false)
                val sc = scrubber.minIntrinsicHeight(pane)
                val fixed = infoGap + sc + controlsGap + tr + actionsGap + actionsHeight
                if (body - fixed >= minOf(titleRow(pane), info.maxIntrinsicHeight(pane))) {
                    val shares = share(body - fixed, pane, 0, coverFirst = false)
                    val paneY = top + (body - fixed - shares.info - shares.error) / 2
                    val x = pad + side + gap
                    val scrubberY = paneY + shares.info + shares.error + infoGap
                    val transportY = scrubberY + sc + controlsGap
                    return PlayerPlan(PlayerArrangement.Beside, tr, side, pad, top + (body - side) / 2,
                        pane, shares.info, x, paneY, shares.error, pane, x, scrubberY, transportY, transportY + tr + actionsGap)
                }
            }
            // Too narrow or short for the controls beside the cover: they span the window beneath.
            val compact = compact(inner)
            var tr = playSize(inner, compact, tight = false)
            val sc = scrubber.minIntrinsicHeight(inner)
            var infoGap2 = DulcetSpacing.s.roundToPx()
            var controlsGap2 = controlsGap
            var actionsGap2 = actionsGap
            if (body - infoGap2 - sc - controlsGap2 - tr - actionsGap2 - actionsHeight < titleRow(inner)) {
                infoGap2 = tightGap
                controlsGap2 = tightGap
                actionsGap2 = if (foldActions) 0 else tightGap
            }
            if (body - infoGap2 - sc - controlsGap2 - tr - actionsGap2 - actionsHeight < titleRow(inner)) {
                tr = playSize(inner, compact, tight = true)
            }
            val row = (body - infoGap2 - sc - controlsGap2 - tr - actionsGap2 - actionsHeight).coerceAtLeast(0)
            val beside = DulcetSpacing.l.roundToPx()
            // As stacked: a cover smaller than compact art gives its width to the title.
            val cover = minOf(row, (inner - beside) / 2).let { if (it < DulcetSizes.compactArt.roundToPx()) 0 else it }
            val infoWidth = if (cover > 0) inner - cover - beside else inner
            val shares = share(row, infoWidth, 0, coverFirst = false)
            val scrubberY = top + row + infoGap2
            val transportY = scrubberY + sc + controlsGap2
            return PlayerPlan(PlayerArrangement.BesideAbove, tr, cover, pad, top + (row - cover) / 2,
                infoWidth, shares.info, pad + inner - infoWidth, top + (row - shares.info - shares.error) / 2, shares.error,
                inner, pad, scrubberY, transportY, transportY + tr + actionsGap2)
        }

        fun plan(banner: Int) = if (wide) sideways(banner) else stacked(banner)
        // Where the notice goes is decided on the layout without a banner, so the banner taking its
        // height from the cover cannot move it back: the cover it would have had is too small.
        val withoutBanner = plan(0)
        val sleeve = withoutBanner.cover
        val onCover = withoutBanner.cover >= NOTICE_MIN_COVER.roundToPx() &&
            card.measure(sleeve, sleeve).let { it.cardHeightPx + it.marginPx <= sleeve / 2 }
        // The banner names the track when that takes no more lines than the shorter sentence: the
        // region names it when its card fits in a third of the height it is given.
        val banner = if (onCover) null else subcompose(PlayerSlot.Banner) {
            PhoneSkipNotice(state, visible = true, Modifier.testTag(PLAYER_NOTICE_BANNER_TAG), fill = false, dense = true)
        }.single().measure(Constraints(maxWidth = inner,
            maxHeight = card.measure(inner, 0, dense = true).let { (it.cardHeightPx + it.marginPx) * 3 }))
        val plan = if (banner == null || banner.height == 0) withoutBanner else plan(banner.height)
        val cover = subcompose(PlayerSlot.Cover) { PlayerCover(account, state, onCover) }.single()
            .measure(Constraints.fixed(plan.cover, plan.cover))
        val infoPlaced = info.measure(Constraints(plan.infoWidth, plan.infoWidth, 0, plan.infoHeight))
        // The error's share includes the gap above the card, dropped when the share is too small to keep both.
        val gapAbove = if (plan.errorHeight >= errorGap * 2) errorGap else 0
        val errorPlaced = error.measure(Constraints(plan.infoWidth, plan.infoWidth, 0, plan.errorHeight - gapAbove))
        val stacked = plan.arrangement == PlayerArrangement.Stacked
        val scrubberPlaced = scrubber.measure(Constraints.fixedWidth(if (stacked) plan.infoWidth else plan.controlsWidth))
        val transportPlaySize = plan.playSize.toDp()
        val transport = subcompose(PlayerSlot.Transport) { Transport(state, playback, transportPlaySize) }.single()
            .measure(Constraints.fixedWidth(plan.controlsWidth))
        val actions = if (foldActions) null else subcompose(PlayerSlot.Actions) {
            PlayerActions(state, showLyricsButton, lyricsChecked, lyricsMissing, onLyrics, openQueue, openSleep)
        }.single().measure(Constraints.fixedWidth(plan.controlsWidth))
        layout(width, height) {
            header.place(pad, 0)
            banner?.place(pad, header.height)
            cover.place(plan.coverX, plan.coverY)
            // Unused title space belongs above the metadata. The artist stays anchored to seeking.
            val unusedInfo = if (stacked) plan.infoHeight - infoPlaced.height else 0
            infoPlaced.place(plan.infoX, plan.infoY + unusedInfo)
            errorPlaced.place(plan.infoX, plan.infoY + plan.infoHeight + gapAbove)
            scrubberPlaced.place(if (stacked) plan.infoX else plan.controlsX, plan.scrubberY)
            transport.place(plan.controlsX, plan.transportY)
            actions?.place(plan.controlsX, plan.actionsY)
        }
    }
}

/** Every control's touch target is at least this, whatever its glyph's size. */
internal val TOUCH_TARGET = DulcetSizes.touchTarget

/** The collapse chevron, what is played from, and More. The secondary actions also fit here in short windows. */
@Composable
private fun PlayerHeader(
    state: AndroidPlaybackState,
    close: () -> Unit,
    openMore: () -> Unit,
    vertical: Dp,
    twoLine: Boolean,
    actions: (@Composable () -> Unit)?,
) {
    val from = state.sourceName?.takeIf { it.isNotBlank() } ?: state.album
    Row(Modifier.fillMaxWidth().padding(vertical = vertical), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = close, modifier = Modifier.size(TOUCH_TARGET).testTag("player.close")) {
            Icon(DulcetIcons.ExpandMore, stringResource(R.string.action_close_player))
        }
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
            if (state.station != null) {
                Text(state.station?.title.orEmpty(), Modifier.testTag("player.station"), style = MaterialTheme.typography.labelLarge,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
            } else if (twoLine && from != null) {
                Text(stringResource(R.string.player_playing_from), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                Text(from, style = MaterialTheme.typography.labelLarge, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
            } else {
                Text(from ?: stringResource(R.string.player_now_playing),
                    style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center)
            }
        }
        actions?.invoke()
        IconButton(onClick = openMore, modifier = Modifier.size(TOUCH_TARGET).testTag("player.more")) {
            Icon(DulcetIcons.MoreVert, stringResource(R.string.player_more_options))
        }
    }
}

/** The cover, with the skip notice along its bottom when [notice]: the cover takes no input, so the notice covers no control. */
@Composable
private fun PlayerCover(account: SearchAccount, state: AndroidPlaybackState, notice: Boolean) {
    Box(Modifier.testTag("player.artwork")) {
        Artwork(account, state.artworkKey, state.title, null,
            Modifier.fillMaxSize().shadow(24.dp, RoundedCornerShape(12.dp)), ArtworkEntity.Song)
        if (notice) PhoneSkipNotice(state, visible = true, Modifier.align(Alignment.Center).fillMaxSize())
        ServiceHintOnCover(account, Modifier.align(Alignment.BottomCenter))
    }
}

/** The title and artist, scrolling in their own region when cut short; the heart trails them. */
@Composable
private fun PlayerInfo(state: AndroidPlaybackState, displayTitle: String, heart: (@Composable () -> Unit)? = null, titleMaxLines: Int = 2) {
    Row(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(displayTitle,
                style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, maxLines = titleMaxLines,
                overflow = if (titleMaxLines == 1) TextOverflow.Clip else TextOverflow.Ellipsis,
                // Marquee keeps the complete full-size title available in a short window;
                // the outer title viewport stays within the info pane and away from controls.
                modifier = Modifier.testTag("player.title").then(
                    if (titleMaxLines == 1) Modifier.basicMarquee(iterations = Int.MAX_VALUE) else Modifier))
            Text(state.artist.orEmpty(), style = MaterialTheme.typography.titleMedium, maxLines = 1,
                overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.primary)
        }
        heart?.invoke()
    }
}

/** The failure line, when there is one, scrolling in its own region when cut short. */
@Composable
private fun PlayerError(state: AndroidPlaybackState, saved: (@Composable () -> Unit)?) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
        saved?.invoke()
        if (state.error != null) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                modifier = Modifier.fillMaxWidth().testTag("player.error")) {
                Text(playbackFailureMessage(state), Modifier.padding(16.dp),
                    color = MaterialTheme.colorScheme.onErrorContainer)
            }
        }
    }
}

/**
 * One restored-player connection notice, including authentication and trust failures, with Reconnect:
 * the shared one-line status style, not a prose card.
 */
@Composable
private fun NowPlayingSavedNotice(session: LibrarySession, account: SearchAccount, state: AndroidPlaybackState) {
    val connection = rememberStatedConnection(session.connection.collectAsState().value)
    val resources = libraryResources()
    val line = if (state.needsReconnect) resources.getString(SharedR.string.now_playing_needs_reconnect)
        else resources.savedAccountLine(connection, account) ?: resources.connectionLine(connection) ?: return
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
        .padding(horizontal = 16.dp, vertical = 4.dp)
        .testTag("player.saved"),
        verticalAlignment = Alignment.CenterVertically) {
        Text(line, Modifier.weight(1f).testTag(if (state.needsReconnect) "player.needsReconnect" else "player.savedLine"),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        TextButton(onClick = session::connectSavedAccount, modifier = Modifier.testTag("player.reconnect")) {
            Text(resources.getString(SharedR.string.library_reconnect))
        }
    }
}

private const val PLAYER_CONTROL_COLUMNS = 5

/** Both rows use the same five columns, including the empty slots in the secondary row. */
@Composable
private fun PlayerControlRow(
    first: @Composable () -> Unit = {},
    second: @Composable () -> Unit,
    center: @Composable () -> Unit,
    fourth: @Composable () -> Unit,
    last: @Composable () -> Unit = {},
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        for (control in listOf(first, second, center, fourth, last)) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { control() }
        }
    }
}

@Composable
private fun Transport(state: AndroidPlaybackState, playback: AndroidPlaybackController, playSize: Dp) {
    val repeatLabel = stringResource(when (state.repeatMode) {
        AndroidRepeatMode.Off -> R.string.action_repeat_off
        AndroidRepeatMode.All -> R.string.action_repeat_all
        AndroidRepeatMode.One -> R.string.action_repeat_one
    })
    PlayerControlRow(
        first = {
            ToggleIcon(DulcetIcons.Shuffle, stringResource(R.string.action_shuffle), state.shuffle, "player.shuffle",
                enabled = state.station == null) {
                playback.setShuffle(!state.shuffle)
            }
        },
        second = {
            IconButton(onClick = playback::skipToPrevious, enabled = state.canGoPrevious || state.canRestart,
                modifier = Modifier.size(TOUCH_TARGET).testTag("player.previous")) {
                Icon(PlayerPreviousIcon, stringResource(R.string.action_previous), Modifier.size(DulcetSizes.icon))
            }
        },
        center = { PlayPauseButton(state, playback, filled = true, size = playSize) },
        fourth = {
            IconButton(onClick = playback::next, enabled = state.canGoNext,
                modifier = Modifier.size(TOUCH_TARGET).testTag("player.next")) {
                Icon(PlayerNextIcon, stringResource(R.string.action_next), Modifier.size(DulcetSizes.icon))
            }
        },
        last = {
            ToggleIcon(if (state.repeatMode == AndroidRepeatMode.One) DulcetIcons.RepeatOne else DulcetIcons.Repeat,
                repeatLabel, state.repeatMode != AndroidRepeatMode.Off, "player.repeat",
                enabled = state.station == null, onClick = playback::cycleRepeatMode)
        },
    )
}

@Composable
private fun PlayerActions(
    state: AndroidPlaybackState,
    showLyricsButton: Boolean,
    lyricsChecked: Boolean,
    lyricsMissing: Boolean,
    onLyrics: (Boolean) -> Unit,
    openQueue: () -> Unit,
    openSleep: () -> Unit,
) {
    PlayerControlRow(
        second = { if (showLyricsButton) LyricsButton(lyricsChecked, lyricsMissing, onLyrics) },
        center = { SleepTimerStatus(state, openSleep, Modifier.fillMaxWidth().height(TOUCH_TARGET)) },
        fourth = { QueueButton(openQueue) },
    )
}

@Composable
private fun LyricsButton(checked: Boolean, missing: Boolean, onCheckedChange: (Boolean) -> Unit) {
    val availability = stringResource(SharedR.string.lyrics_none)
    IconToggleButton(checked = checked, onCheckedChange = onCheckedChange,
        modifier = Modifier.size(TOUCH_TARGET).testTag("player.lyrics")
            .semantics { if (missing) stateDescription = availability },
        colors = IconButtonDefaults.iconToggleButtonColors(
            contentColor = if (missing) MaterialTheme.colorScheme.onSurfaceVariant else LocalContentColor.current,
        ),
    ) {
        Icon(PlayerLyricsIcon, stringResource(R.string.action_lyrics), Modifier.size(DulcetSizes.icon))
    }
}

@Composable
private fun QueueButton(open: () -> Unit) {
    IconButton(onClick = open, modifier = Modifier.size(TOUCH_TARGET).testTag("player.queue")) {
        Icon(DulcetIcons.QueueMusic, stringResource(R.string.action_up_next), Modifier.size(DulcetSizes.icon))
    }
}

// The skip silhouettes use more of the same 24 dp viewport as shuffle and repeat.
private val PlayerPreviousIcon = playerSkipIcon("PlayerPrevious", "M4 4h2.67v16H4zm4.67 8L20 20V4z")
private val PlayerNextIcon = playerSkipIcon("PlayerNext", "M4 20l11.33-8L4 4zm13.33 0H20V4h-2.67z")

private fun playerSkipIcon(name: String, path: String) = ImageVector.Builder(name, DulcetSizes.icon, DulcetSizes.icon, 24f, 24f)
    .addPath(addPathNodes(path), fill = SolidColor(Color.Black))
    .build()

/** The skip notice (spec §12.12 rule 5) in the phone's colours, at the bottom of the region it fills, or as tall as its card when not [fill]. */
@Composable
internal fun PhoneSkipNotice(
    state: AndroidPlaybackState,
    visible: Boolean,
    modifier: Modifier = Modifier,
    fill: Boolean = true,
    dense: Boolean = false,
) {
    SkipNoticeRegion(state.skipNotice, visible, MaterialTheme.colorScheme.inverseSurface,
        MaterialTheme.colorScheme.inverseOnSurface, MaterialTheme.typography.bodyMedium,
        if (fill) modifier.fillMaxSize() else modifier.fillMaxWidth(), dense = dense)
}

@Composable
private fun Scrubber(state: AndroidPlaybackState, playback: AndroidPlaybackController) {
    val duration = state.durationMilliseconds?.takeIf { it > 0 }
    var dragging by remember { mutableStateOf<Float?>(null) }
    val fraction = dragging ?: if (duration == null) 0f else (state.positionMilliseconds.toFloat() / duration).coerceIn(0f, 1f)
    Slider(
        value = fraction,
        onValueChange = { dragging = it },
        onValueChangeFinished = {
            val target = dragging
            dragging = null
            if (target != null && duration != null) playback.seek((target * duration).toLong())
        },
        enabled = state.seekable && duration != null,
        colors = SliderDefaults.colors(inactiveTrackColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)),
        modifier = Modifier.fillMaxWidth().testTag("player.scrubber"),
    )
    Row(Modifier.fillMaxWidth()) {
        val shown = dragging?.let { (it * (duration ?: 0)).toLong() } ?: state.positionMilliseconds
        Text(formatDuration(shown), style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).testTag("player.position"))
        state.queue.getOrNull(state.currentIndex ?: -1)?.track?.let { track -> track.service?.let { ServiceMark(it, track.providerInstanceId) } }
        Text(duration?.let { "-" + formatDuration(it - shown) } ?: "", style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.End, modifier = Modifier.weight(1f))
    }
}

/** The transport toggles keep their glyph size and mark selection with tint and a dot. */
@Composable
private fun ToggleIcon(icon: ImageVector, label: String, active: Boolean, tag: String, enabled: Boolean = true, onClick: () -> Unit) {
    val onOff = stringResource(if (active) R.string.state_on else R.string.state_off)
    val color = MaterialTheme.colorScheme
    val modifier = Modifier.size(TOUCH_TARGET).testTag(tag).semantics { stateDescription = onOff }
    IconToggleButton(checked = active, onCheckedChange = { onClick() }, modifier = modifier, enabled = enabled,
        colors = IconButtonDefaults.iconToggleButtonColors(checkedContentColor = color.primary)) {
        Box(Modifier.size(TOUCH_TARGET), contentAlignment = Alignment.Center) {
            Icon(icon, label, Modifier.size(DulcetSizes.icon))
            if (active) {
                Box(Modifier.align(Alignment.BottomCenter).padding(bottom = DulcetSpacing.xs)
                    .size(DulcetSpacing.xs).background(color.primary, CircleShape))
            }
        }
    }
}

/**
 * What the Up Next sheet can do to the queue. The controller in the app; a recording in a test. Each
 * edit answers whether the queue accepted it, and a refusal is said (spec §14.1).
 */
internal interface UpNextActions {
    fun jumpTo(queueEntryId: String)
    fun moveEntry(queueEntryId: String, toIndex: Int): Boolean
    fun removeEntry(queueEntryId: String): Boolean
    fun clearUpcoming(): Boolean
}

private class ControllerUpNextActions(
    private val controller: AndroidPlaybackController,
    private val context: android.content.Context,
) : UpNextActions {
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun UpNextSheet(account: SearchAccount, state: AndroidPlaybackState, playback: AndroidPlaybackController, wishlist: DiscoverWishlistSession?, dismiss: () -> Unit) {
    // At the largest fonts the sheet opens expanded: at a half peek it would show a single row.
    val expanded = LocalDensity.current.fontScale >= 1.5f
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = expanded)
    val context = LocalContext.current
    PhoneModalBottomSheet(onDismissRequest = dismiss, sheetState = sheet, containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.testTag("player.upnext")) {
        UpNextList(account, state, remember(playback, context) { ControllerUpNextActions(playback, context) }, autoplay = (playback::setAutoplay).takeIf { state.station == null },
            request = { track, tag -> SongRequestButton(wishlist, track, tag) })
    }
}

/** How long a touched Up Next row keeps its play button. */
private const val QUEUE_MARK_MILLIS = 6_000L

/** The live drag of an Up Next row: the entry dragged, how far, and the queue position it holds now. */
private class UpNextDragState {
    var activeId by mutableStateOf<String?>(null)
    var offset by mutableStateOf(0f)
    var position by mutableStateOf(-1)
    var rowHeightPx by mutableStateOf(0f)
    /** The range a row may be dragged into: [firstUpcoming]..[ids]' end. Refreshed every composition. */
    var firstUpcoming = 0
    var ids: List<String> = emptyList()
    val lastIndex get() = ids.lastIndex
    fun begin(id: String) { activeId = id; position = ids.indexOf(id); offset = 0f }
    fun end() { activeId = null; offset = 0f }
}

/**
 * The queue: what played, the playing entry above the Up Next header, then Up Next itself. A tap
 * only marks an entry, and its play button plays it: a touch meant for scrolling or for the handle
 * must not end the song. TalkBack's double tap and Play in the menu play at once. Each entry after the playing one reorders from its drag handle, and has a menu
 * that moves it up or down within Up Next or removes it — the same three are accessibility actions
 * on the row, since a menu behind a button is one more step for TalkBack. The playing entry and
 * those before it offer no edits: removing the playing one is refused by the queue (spec §14.1),
 * and the Apple shells edit Up Next only. Clear removes all of Up Next, behind a confirmation.
 * Autoplay is the section after the queue, its switch on the section header — the one place it lives.
 */
@Composable
internal fun UpNextList(
    account: SearchAccount?,
    state: AndroidPlaybackState,
    actions: UpNextActions,
    autoplay: ((Boolean) -> Unit)? = null,
    /** The arrow of a streaming service's song. */
    request: @Composable (AndroidTrack, String) -> Unit = { _, _ -> },
) {
    val context = LocalContext.current
    fun answered(accepted: Boolean) { if (!accepted) queueEditRefused(context) }
    // With no playing entry, the whole queue is Up Next.
    val firstUpcoming = state.currentIndex?.plus(1) ?: 0
    var confirmClear by remember { mutableStateOf(false) }
    if (state.queue.isEmpty()) {
        UpNextHeader(state.station?.title, showClear = false) {}
        Text(stringResource(R.string.up_next_empty), Modifier.padding(16.dp))
        if (autoplay != null) AutoplayHeader(state, autoplay)
        return
    }
    val list = rememberLazyListState()
    LaunchedEffect(Unit) { state.currentIndex?.let { list.scrollToItem(it) } }
    val moveUp = stringResource(SharedR.string.queue_move_up)
    val moveDown = stringResource(SharedR.string.queue_move_down)
    val remove = stringResource(SharedR.string.queue_remove)
    val drag = remember { UpNextDragState() }
    var marked by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(marked) { if (marked != null) { delay(QUEUE_MARK_MILLIS); marked = null } }
    drag.firstUpcoming = firstUpcoming
    drag.ids = state.queue.map { it.queueEntryId }
    val hasAutoplayRows = state.queue.any { it.isAutoplay }
    LazyColumn(state = list, modifier = Modifier.fillMaxWidth()) {
        itemsIndexed(state.queue, key = { _, entry -> entry.queueEntryId }) { position, entry ->
            val current = position == state.currentIndex
            val past = state.currentIndex?.let { position < it } ?: false
            val upcoming = position >= firstUpcoming
            val canMoveUp = upcoming && position > firstUpcoming
            val canMoveDown = upcoming && position < state.queue.lastIndex
            val id = entry.queueEntryId
            if (position == firstUpcoming) {
                UpNextHeader(state.station?.title, showClear = true) { confirmClear = true }
            }
            if (entry.isAutoplay && (position == 0 || !state.queue[position - 1].isAutoplay)) {
                AutoplayHeader(state, autoplay)
            }
            if (current) NowPlayingQueueRow(account, state, entry, position, request)
            else QueueEntryRow(account, entry, position, past, upcoming, canMoveUp, canMoveDown, drag, actions,
                moveUp, moveDown, remove, request, marked = marked == entry.queueEntryId,
                mark = { marked = entry.queueEntryId.takeIf { it != marked } },
                play = { marked = null; actions.jumpTo(entry.queueEntryId) }) { answered(it) }
        }
        if (firstUpcoming >= state.queue.size) {
            item { UpNextHeader(state.station?.title, showClear = false) {} }
        }
        if (!hasAutoplayRows && autoplay != null) {
            item { AutoplayHeader(state, autoplay) }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(stringResource(R.string.queue_clear_title)) },
            confirmButton = {
                TextButton(onClick = { confirmClear = false; answered(actions.clearUpcoming()) },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.testTag("player.upnext.clear.confirm")) {
                    Text(stringResource(SharedR.string.queue_clear))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }, modifier = Modifier.testTag("player.upnext.clear.cancel")) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

/** The sheet's title row: "Up Next", with Clear centred against it while there is anything to clear. */
@Composable
private fun UpNextHeader(station: String?, showClear: Boolean, onClear: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.action_up_next), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            if (station != null) Text(station, Modifier.testTag("player.upnext.station"), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (showClear) {
            TextButton(onClick = onClear, modifier = Modifier.testTag("player.upnext.clear").heightIn(min = TOUCH_TARGET)) {
                Text(stringResource(SharedR.string.queue_clear))
            }
        }
    }
}

/** The Autoplay section header: its title and, on it, the one Autoplay switch. */
@Composable
private fun AutoplayHeader(state: AndroidPlaybackState, autoplay: ((Boolean) -> Unit)?) {
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(SharedR.string.listening_autoplay), style = MaterialTheme.typography.titleMedium)
            if (state.autoplayEnabled && !state.autoplayActive) {
                Text(stringResource(SharedR.string.listening_autoplay_inactive), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (autoplay != null) {
            Switch(checked = state.autoplayEnabled, onCheckedChange = autoplay, modifier = Modifier.testTag("listening.autoplay"))
        }
    }
}

/** The playing entry: primary text and the equaliser glyph instead of an edit affordance. */
@Composable
private fun NowPlayingQueueRow(account: SearchAccount?, state: AndroidPlaybackState, entry: AndroidQueueEntry, position: Int,
                               request: @Composable (AndroidTrack, String) -> Unit) {
    ListItem(
        headlineContent = {
            WrappedTitleText(entry.track.title.ifBlank { stringResource(R.string.now_playing_loading) }, maxLines = if (isLargeText()) 2 else 1,
                color = MaterialTheme.colorScheme.onSecondaryContainer, fontWeight = FontWeight.SemiBold)
        },
        supportingContent = { QueueTrackSupporting(entry) },
        leadingContent = {
            if (account != null) CentredSlot {
                Box(Modifier.width(DulcetSizes.rowArt)) {
                    Artwork(account, entry.track.artworkKey, entry.track.title, DulcetSizes.compactArt, entity = ArtworkEntity.Song)
                }
            }
        },
        // In a touch-target box like the other rows' trailing buttons, so its ink shares their column.
        trailingContent = { TrailingSlot {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (entry.track.service != null) request(entry.track, "player.upnext.$position.request")
                Box(Modifier.size(DulcetSizes.touchTarget), contentAlignment = Alignment.Center) {
                    NowPlayingIndicator(state.playWhenReady)
                }
            }
        } },
        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.secondaryContainer,
            supportingColor = MaterialTheme.colorScheme.onSecondaryContainer, trailingIconColor = MaterialTheme.colorScheme.onSecondaryContainer),
        modifier = Modifier.centredSlots().testTag("player.upnext.$position"),
    )
}

/** A queue entry away from the playing one: past ones are dimmed; upcoming ones reorder and remove. */
@Composable
private fun QueueEntryRow(
    account: SearchAccount?,
    entry: AndroidQueueEntry,
    position: Int,
    past: Boolean,
    upcoming: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    drag: UpNextDragState,
    actions: UpNextActions,
    moveUp: String,
    moveDown: String,
    remove: String,
    request: @Composable (AndroidTrack, String) -> Unit,
    marked: Boolean,
    mark: () -> Unit,
    play: () -> Unit,
    answered: (Boolean) -> Unit,
) {
    val id = entry.queueEntryId
    val playLabel = stringResource(R.string.action_play)
    val container by animateColorAsState(
        if (marked) MaterialTheme.colorScheme.surfaceContainerHighest else MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0f),
        label = "up next mark")
    ListItem(
        headlineContent = {
            WrappedTitleText(entry.track.title.ifBlank { stringResource(R.string.now_playing_loading) }, maxLines = if (isLargeText()) 2 else 1)
        },
        supportingContent = { QueueTrackSupporting(entry) },
        leadingContent = { if (account != null) CentredSlot { Artwork(account, entry.track.artworkKey, entry.track.title, DulcetSizes.rowArt, entity = ArtworkEntity.Song) } },
        trailingContent = { TrailingSlot {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (entry.track.service != null) request(entry.track, "player.upnext.$position.request")
                if (upcoming) {
                    UpNextEntryMenu("player.upnext.$position", entry.track,
                        onMoveUp = if (canMoveUp) { { answered(actions.moveEntry(id, position - 1)) } } else null,
                        onMoveDown = if (canMoveDown) { { answered(actions.moveEntry(id, position + 1)) } } else null,
                        onRemove = { answered(actions.removeEntry(id)) }, onPlay = play)
                }
                AnimatedContent(marked, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "up next play") { shown ->
                    if (shown) {
                        IconButton(onClick = play, modifier = Modifier.testTag("player.upnext.$position.play")) {
                            Icon(DulcetIcons.Play, playLabel, Modifier.size(DulcetSizes.icon), tint = MaterialTheme.colorScheme.primary)
                        }
                    } else if (upcoming) QueueDragHandle(id, position, drag, actions)
                }
            }
        } },
        colors = ListItemDefaults.colors(containerColor = container),
        modifier = Modifier.centredSlots().semantics { onClick(playLabel) { play(); true } }.clickable(onClick = mark)
            .onGloballyPositioned { if (it.size.height > 0) drag.rowHeightPx = it.size.height.toFloat() }
            .zIndex(if (drag.activeId == id) 1f else 0f)
            .graphicsLayer { translationY = if (drag.activeId == id) drag.offset else 0f }
            .semantics {
                if (upcoming) customActions = listOfNotNull(
                    if (canMoveUp) CustomAccessibilityAction(moveUp) { answered(actions.moveEntry(id, position - 1)); true } else null,
                    if (canMoveDown) CustomAccessibilityAction(moveDown) { answered(actions.moveEntry(id, position + 1)); true } else null,
                    CustomAccessibilityAction(remove) { answered(actions.removeEntry(id)); true },
                )
            }
            .alpha(if (past) 0.55f else 1f)
            .testTag("player.upnext.$position"),
    )
}

/** A row's grip: a long press and drag moves the entry within Up Next. */
@Composable
private fun QueueDragHandle(id: String, position: Int, drag: UpNextDragState, actions: UpNextActions) {
    val latestDrag by rememberUpdatedState(drag)
    val latestActions by rememberUpdatedState(actions)
    ReorderHandle(
        stringResource(R.string.queue_drag_handle),
        Modifier.testTag("player.upnext.$position.drag")
            .pointerInput(id) {
                detectDragGesturesAfterLongPress(
                    onDragStart = { latestDrag.begin(id) },
                    onDragEnd = { latestDrag.end() },
                    onDragCancel = { latestDrag.end() },
                ) { change, dragAmount ->
                    change.consume()
                    val row = latestDrag.rowHeightPx
                    if (row <= 0f || latestDrag.position < 0) return@detectDragGesturesAfterLongPress
                    latestDrag.offset += dragAmount.y
                    while (latestDrag.offset > row / 2 && latestDrag.position < latestDrag.lastIndex) {
                        // A refusal here means the queue changed mid-drag; the row settles back.
                        if (!latestActions.moveEntry(id, latestDrag.position + 1)) { latestDrag.offset = 0f; break }
                        latestDrag.offset -= row
                        latestDrag.position += 1
                    }
                    while (latestDrag.offset < -row / 2 && latestDrag.position > latestDrag.firstUpcoming) {
                        if (!latestActions.moveEntry(id, latestDrag.position - 1)) { latestDrag.offset = 0f; break }
                        latestDrag.offset += row
                        latestDrag.position -= 1
                    }
                    // The row follows the finger, but never past the range it may land in.
                    latestDrag.offset = latestDrag.offset.coerceIn(
                        -(latestDrag.position - latestDrag.firstUpcoming) * row - row / 2,
                        (latestDrag.lastIndex - latestDrag.position) * row + row / 2)
                }
            },
    )
}

/** The playing entry's equaliser: animated while playing, at rest while paused. */
@Composable
internal fun NowPlayingIndicator(playing: Boolean, color: Color = MaterialTheme.colorScheme.primary) {
    val playingLabel = stringResource(R.string.up_next_playing)
    // The bars grow with the text into the gap on their left, and keep the width they take at default size: more would
    // wrap the title beside them and raise the sheet.
    com.legitimateapps.dulcet.ui.PlayingBars(playing, color, Modifier.width(13.dp).wrapContentWidth(Alignment.End, unbounded = true)
        .semantics { contentDescription = playingLabel })
}

/** An Up Next entry's menu: Move up and Move down where the entry can go that way, and Remove. */
/**
 * This is the one menu that opens on a sheet. On dark, the sheet's tone is one small step from a menu's own and a menu's
 * shadow does not show, so the menu takes the next step up. On light its shadow separates it and it stays like every other menu.
 */
internal fun upNextMenuContainer(scheme: ColorScheme): Color =
    if (scheme.surface.luminance() < 0.5f) scheme.surfaceContainerHigh else scheme.surfaceContainer

@Composable
private fun UpNextEntryMenu(tag: String, track: AndroidTrack, onMoveUp: (() -> Unit)?, onMoveDown: (() -> Unit)?, onRemove: () -> Unit, onPlay: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.testTag("$tag.menu")) {
            Icon(DulcetIcons.MoreVert, stringResource(SharedR.string.queue_entry_options))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, containerColor = upNextMenuContainer(MaterialTheme.colorScheme)) {
            PhoneMenuItem(
                text = { Text(stringResource(R.string.action_play)) },
                leadingIcon = { Icon(DulcetIcons.Play, null) },
                onClick = { open = false; onPlay() },
                modifier = Modifier.testTag("$tag.menu.play"),
            )
            ShareSongItem("$tag.menu", track.songToShare(), track.artworkKey) { open = false }
            if (onMoveUp != null) PhoneMenuItem(
                text = { Text(stringResource(SharedR.string.queue_move_up)) },
                leadingIcon = { Icon(DulcetIcons.ArrowUp, null) },
                onClick = { open = false; onMoveUp() },
                modifier = Modifier.testTag("$tag.menu.moveUp"),
            )
            if (onMoveDown != null) PhoneMenuItem(
                text = { Text(stringResource(SharedR.string.queue_move_down)) },
                leadingIcon = { Icon(DulcetIcons.ArrowDown, null) },
                onClick = { open = false; onMoveDown() },
                modifier = Modifier.testTag("$tag.menu.moveDown"),
            )
            PhoneMenuItem(
                text = { Text(stringResource(SharedR.string.queue_remove)) },
                leadingIcon = { Icon(DulcetRemoveCircleOutline, null) },
                onClick = { open = false; onRemove() },
                modifier = Modifier.testTag("$tag.menu.remove"),
            )
        }
    }
}

/**
 * The playing track's rating, in the More sheet (§16.20): five stars at full touch size, the rating
 * this device knows shown with the tap before any request, and Clear while one is set. Its outcome
 * is said by the heart's message ([NowPlayingFavourite]), which reports every change to the playing
 * track, a rating's included — saying it here too would say it twice.
 */
@Composable
private fun NowPlayingRating(session: LibrarySession, state: AndroidPlaybackState) {
    val rawId = state.queue.getOrNull(state.currentIndex ?: -1)?.track?.rawId ?: return
    val target = remember(rawId) { AndroidLibraryEntity(AndroidLibraryEntityKind.Track, rawId) }
    // Null — unknown — stays unknown: shown as no stars said "Rating unknown", never as a 0.
    val rating = rememberWatchedRating(session, target)
    val stars: @Composable (Modifier) -> Unit = { modifier ->
        RatingStars(rating, { session.setRating(target, it) }, "player.rating",
            onColor = MaterialTheme.colorScheme.primary, offColor = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = modifier, starSize = DulcetSizes.icon, touchSize = TOUCH_TARGET)
    }
    val label = stringResource(SharedR.string.library_rating)
    val labelStyle = MaterialTheme.typography.bodyLarge
    val measurer = rememberTextMeasurer()
    Column(Modifier.fillMaxWidth()) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // The row's look when five full-size touch targets leave the word whole; otherwise, at a
            // narrow width or a large font, the stars take their own line under the word.
            val labelWidth = with(LocalDensity.current) {
                measurer.measure(label, labelStyle, maxLines = 1, softWrap = false).size.width.toDp()
            }
            val starsTrail = maxWidth - RATING_ROW_CHROME - TOUCH_TARGET * MAX_RATING >= labelWidth
            if (starsTrail) ListItem(
                // The stars already say "Rating"; the word alone would be a second, inert stop.
                headlineContent = { Text(label, Modifier.clearAndSetSemantics {}, maxLines = 1) },
                leadingContent = { PlayerSheetLeadingIcon(DulcetIcons.StarBorder) },
                trailingContent = { stars(Modifier) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.fillMaxWidth().testTag("player.rating.row"),
            ) else {
                val indent = DulcetSpacing.pageGutter + DulcetSizes.compactArt + DulcetSpacing.l
                val hasLeadingIcon = maxWidth >= indent + TOUCH_TARGET * MAX_RATING
                Row(Modifier.fillMaxWidth().padding(start = DulcetSpacing.pageGutter)
                    .testTag("player.rating.row")) {
                    if (hasLeadingIcon) PlayerSheetLeadingIcon(DulcetIcons.StarBorder,
                        Modifier.padding(end = DulcetSpacing.l),
                        labelLineHeight = with(LocalDensity.current) { labelStyle.lineHeight.toDp() })
                    Column {
                        Text(label, Modifier.clearAndSetSemantics {}, style = labelStyle)
                        stars(Modifier.offset(x = -DulcetSizes.trailingOptical))
                    }
                }
            }
        }
        if (rating != null && rating > 0) {
            Row(Modifier.fillMaxWidth().padding(horizontal = DulcetSpacing.s), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { session.setRating(target, 0) }, modifier = Modifier.testTag("player.rating.clear")) {
                    Text(stringResource(SharedR.string.queue_clear))
                }
            }
        }
    }
}

/** A list item's fixed width around its headline and trailing content: margins, icon and gaps. */
private val RATING_ROW_CHROME = DulcetSpacing.pageGutter * 4 + DulcetSizes.compactArt

/** The media identity at the top of an item-specific player sheet. */
@Composable
internal fun PlayerSheetHeader(account: SearchAccount, artworkKey: String?, title: String, artist: String?) {
    Row(Modifier.fillMaxWidth().padding(horizontal = DulcetSpacing.pageGutter, vertical = DulcetSpacing.s),
        verticalAlignment = Alignment.CenterVertically) {
        Artwork(account, artworkKey, title, DulcetSizes.compactArt, entity = ArtworkEntity.Song)
        Column(Modifier.weight(1f).padding(start = DulcetSpacing.l)) {
            Text(title.ifBlank { stringResource(R.string.now_playing_loading) },
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (artist != null) Text(artist, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Where the player's More sheet leads: pages open under the closing player, and a station starts from the playing song. */
internal class PlayerPlaces(
    val openAlbum: (String) -> Unit,
    val openArtist: (String) -> Unit,
    val createStation: StationMaker?,
)

@Composable
private fun MorePlace(text: Int, icon: ImageVector, tag: String, onClick: () -> Unit) = ListItem(
    headlineContent = { Text(stringResource(text)) },
    leadingContent = { PlayerSheetLeadingIcon(icon) },
    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    modifier = Modifier.testTag(tag).clickable(onClick = onClick),
)

/** The playing track's More sheet: what it is, its rating, where it comes from, and the listening choices. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NowPlayingMoreSheet(
    account: SearchAccount,
    state: AndroidPlaybackState,
    playback: AndroidPlaybackController,
    library: LibrarySession?,
    places: PlayerPlaces?,
    dismiss: () -> Unit,
) {
    val track = state.queue.getOrNull(state.currentIndex ?: -1)?.track
    var sleepOpen by remember { mutableStateOf(false) }
    var fadeOpen by remember { mutableStateOf(false) }
    // One sheet at a time: a choice takes this sheet's place and hands back to it when it closes.
    if (sleepOpen) { SleepTimerSheet(state, playback::setSleepTimer) { sleepOpen = false }; return }
    if (fadeOpen) { CrossfadeSheet(state, playback::setCrossfade) { fadeOpen = false }; return }
    PhoneModalBottomSheet(onDismissRequest = dismiss, containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.testTag("player.more.sheet")) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            PlayerSheetHeader(account, state.artworkKey, state.title, state.artist)
            if (library != null && track != null && track.service == null) {
                NowPlayingRating(library, state)
            }
            track?.songToShare()?.let { song ->
                val context = LocalContext.current
                MorePlace(R.string.share_song, DulcetIcons.Share, "player.more.share") {
                    dismiss()
                    context.shareSong(song, account.providerInstanceId, state.artworkKey ?: track.artworkKey)
                }
            }
            // A streaming service's song has no album or artist here to go to.
            if (places != null && track != null && track.service == null) {
                val title = state.title
                track.artistRawId?.let { artist ->
                    places.createStation?.let { create ->
                        MorePlace(SharedR.string.station_create, DulcetIcons.Radio, "player.more.station") { dismiss(); create(artist, title, track) }
                    }
                }
                track.albumRawId?.let { album ->
                    MorePlace(R.string.player_go_to_album, DulcetIcons.Album, "player.more.album") { dismiss(); places.openAlbum(album) }
                }
                track.artistRawId?.let { artist ->
                    MorePlace(R.string.library_go_to_artist, DulcetIcons.Person, "player.more.artist") { dismiss(); places.openArtist(artist) }
                }
            }
            PhoneListeningSession(state, { sleepOpen = true }, { fadeOpen = true },
                (playback::setAutoplay).takeIf { state.station == null })
            Spacer(Modifier.height(DulcetSpacing.l))
        }
    }
}

/**
 * The playing track's heart (§16.20): the state this device knows for it, the change shown with the
 * tap, and — the player has no room for a line — a short message when a change to it needs words,
 * the same words the library screens use. Nothing while no track is current.
 */
@Composable
private fun NowPlayingFavourite(session: LibrarySession, state: AndroidPlaybackState) {
    val rawId = state.queue.getOrNull(state.currentIndex ?: -1)?.track?.rawId ?: return
    val target = remember(rawId) { AndroidLibraryEntity(AndroidLibraryEntityKind.Track, rawId) }
    val favourite = rememberWatchedFavourite(session, target) == true
    val outcomes by session.outcomes.collectAsState()
    val line = libraryResources().outcomeLines(outcomes, target)
    val context = LocalContext.current
    LaunchedEffect(line) {
        if (line != null) {
            Toast.makeText(context, line, Toast.LENGTH_LONG).show()
            session.dismissOutcome(target)
        }
    }
    FavouriteButton(favourite, "player.favourite", Modifier.size(TOUCH_TARGET)) { session.setFavourite(target, !favourite) }
}

@Composable
internal fun QueueTrackSupporting(entry: AndroidQueueEntry, modifier: Modifier = Modifier) {
    val supporting = listOfNotNull(entry.track.artist, entry.track.durationMilliseconds?.let(::formatDuration)).metadataLine()
    if (supporting.isNotBlank()) MetadataText(supporting, modifier, maxLines = 2, overflow = TextOverflow.Ellipsis)
}
