package com.legitimateapps.dulcet

import android.content.SharedPreferences
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import com.legitimateapps.dulcet.core.AndroidPlaybackController
import com.legitimateapps.dulcet.core.AndroidPlaybackState
import com.legitimateapps.dulcet.core.AndroidStationKey
import com.legitimateapps.dulcet.core.StreamingFind
import com.legitimateapps.dulcet.library.StreamingServicesSession
import com.legitimateapps.dulcet.search.SearchAccount
import com.legitimateapps.dulcet.ui.ArtworkEntity
import com.legitimateapps.dulcet.ui.DulcetIcons
import com.legitimateapps.dulcet.ui.streamingServiceName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Tells somebody who listens to a station and has no streaming service what it would play with one, at a moment
 * when they can hear what is missing, and brings the first new song in once they have connected one.
 */
internal class ServiceHint(private val services: StreamingServicesSession, private val notes: SharedPreferences?, account: String) {
    /** What the station would play beside the library's songs. */
    var songs by mutableStateOf<List<StreamingFind>>(emptyList()); private set
    var shown by mutableStateOf(false); private set
    /** Streaming services over the player. */
    var connecting by mutableStateOf(false)
    val offered: List<String> get() = services.state.value.available

    var inFront = true
    var scope: CoroutineScope? = null
    var renew: () -> Unit = {}
    private val key = "serviceHint.$account."
    private var station: AndroidStationKey? = null
    private var entry: String? = null
    /** How many of its songs were on since the station began. */
    private var heard = 0
    private var brings = false
    /** The second song has been on for its moment, or a third came: what is found now can be shown at once. */
    private var time = false
    private var answered = false
    /** How long it has been on the screen, and since when it is there now. */
    private var seen = 0L
    private var seenSince: Long? = null
    private var looking: Job? = null
    private var waiting: Job? = null
    private var renewing: Job? = null

    /** To be called with every song that comes on, and when the player empties. */
    fun follow(playing: AndroidStationKey?, now: String?) {
        if (playing != station) begin(playing)
        if (playing == null || now == null || now == entry) return
        entry = now
        heard += 1
        // Whoever leaves it alone has their cover back with the next song.
        if (shown && seen + (seenSince?.let { SystemClock.elapsedRealtime() - it } ?: 0) >= 10_000) shown = false
        look()
        waiting?.cancel()
        if (shown || heard < 2) return
        // With the second song, once it has been on for a moment; whoever has already gone past two looks for something else.
        waiting = scope?.launch { if (heard == 2) delay(5_000); time = true; show() }
    }

    private fun begin(playing: AndroidStationKey?) {
        looking?.cancel(); waiting?.cancel(); renewing?.cancel()
        station = playing; entry = null; heard = 0; songs = emptyList(); brings = false; shown = false; time = false
        looking = null; answered = false
    }

    /** With every song until there is an answer: a weak line may leave the first one out, and the station of the last use is there before its account. */
    private fun look() {
        val playing = station ?: return
        if (looking?.isActive == true || answered || !due()) return
        looking = scope?.launch {
            services.refreshed()
            if (!wanted()) return@launch
            val finds = services.finds(playing.id) ?: return@launch
            answered = true; brings = finds.brings; songs = finds.song
            if (time) show()
        }
    }

    private fun wanted() = services.state.value.let { it.available.isNotEmpty() && it.connections.isEmpty() }

    private fun show() {
        if (!brings || !inFront || !wanted() || !due()) return
        shown = true; seen = 0; seenSince = SystemClock.elapsedRealtime()
        notes?.edit()?.putLong(key + "shown", System.currentTimeMillis())?.apply()
    }

    fun wentAway() {
        seenSince?.let { seen += SystemClock.elapsedRealtime() - it }
        seenSince = null
    }

    /** Songs passed while the app was away: whoever comes back to the station sees it then. */
    fun cameToFront() {
        if (shown && seenSince == null) seenSince = SystemClock.elapsedRealtime()
        if (station == null || shown || heard < 2) return
        look()
        waiting?.cancel()
        waiting = scope?.launch { delay(2_000); time = true; show() }
    }

    /** Closed by hand: it rests for two weeks, and after the second time for good. */
    fun close() {
        shown = false
        notes?.edit()?.putInt(key + "closed", closed() + 1)?.putLong(key + "closedAt", System.currentTimeMillis())?.apply()
    }

    /** A service was connected, here or elsewhere: the station that plays goes on with a new song after this one. */
    fun connected() {
        shown = false; connecting = false
        val playing = station ?: return
        renewing?.cancel()
        renewing = scope?.launch {
            // The server answers as soon as one of them can be played, or after some seconds without. Some services take minutes.
            repeat(24) { turn ->
                val finds = services.finds(playing.id)
                if (finds?.brings == false) return@launch
                if (finds?.song?.any { it.playable } == true) { renew(); return@launch }
                delay(if (turn < 8) 2_000 else 10_000)
            }
        }
    }

    private fun closed() = notes?.getInt(key + "closed", 0) ?: 0
    private fun due(now: Long = System.currentTimeMillis()): Boolean = when {
        notes == null || closed() > 1 -> false
        now - notes.getLong(key + "closedAt", 0) < 14 * DAY_MILLIS -> false
        // Seen and neither closed nor taken up: not with every station of the same day.
        else -> now - notes.getLong(key + "shown", 0) >= DAY_MILLIS
    }

    private companion object { const val DAY_MILLIS = 86_400_000L }
}

/** Null where nothing plays from a server's stations. */
internal val LocalServiceHint = compositionLocalOf<ServiceHint?> { null }

/** Watches what plays, for the hint. */
@Composable
internal fun ServiceHintWatch(hint: ServiceHint, services: StreamingServicesSession, state: AndroidPlaybackState, foreground: Boolean, online: Boolean, playback: AndroidPlaybackController?) {
    val scope = rememberCoroutineScope()
    hint.scope = scope
    hint.renew = { playback?.renewStation() }
    val playing = state.station?.key?.takeIf { state.hasSession }
    LaunchedEffect(hint, playing, state.queueEntryId) { hint.follow(playing, state.queueEntryId) }
    LaunchedEffect(hint, foreground) { hint.inFront = foreground; if (foreground) hint.cameToFront() else hint.wentAway() }
    val arrivals = services.state.collectAsState().value.arrivals
    val before = remember(hint) { intArrayOf(arrivals) }
    LaunchedEffect(hint, arrivals) {
        if (arrivals > before[0]) hint.connected()
        before[0] = arrivals
    }
    // Only while a station plays: whoever comes back to anything else reads what they see and no more.
    val back = foreground && online && playing != null
    LaunchedEffect(services, back) { if (back) services.cameBack() }
}

/** Streaming services over everything, with the way back to what was there. */
@Composable
internal fun ServiceHintServices(hint: ServiceHint, services: StreamingServicesSession, account: SearchAccount) {
    AnimatedVisibility(hint.connecting, enter = slideInVertically { it }, exit = slideOutVertically { it }) {
        Surface(Modifier.fillMaxSize()) {
            BackHandler { hint.connecting = false }
            Box(Modifier.safeDrawingPadding()) { StreamingServicesPage(services, account, back = { hint.connecting = false }) }
        }
    }
}

/** The hint over the lower part of the player's cover, wearing the covers of the songs it means; past the edges of a very small one. */
@Composable
internal fun ServiceHintOnCover(account: SearchAccount, modifier: Modifier) {
    val hint = LocalServiceHint.current ?: return
    AnimatedVisibility(hint.shown, modifier, enter = slideInVertically { it / 2 } + fadeIn(), exit = slideOutVertically { it / 2 } + fadeOut()) {
        BoxWithConstraints(contentAlignment = Alignment.BottomCenter) {
            // In a window this small the player keeps its cover to itself.
            if (maxHeight.value < LOWEST_COVER) return@BoxWithConstraints
            val small = maxWidth < DulcetSizes.hintSmallestCover
            val density = LocalDensity.current
            // A very small cover comes from very large text, and only some of that has room on it.
            CompositionLocalProvider(LocalDensity provides if (small) Density(density.density, density.fontScale.coerceAtMost(SMALL_COVER_TEXT)) else density) {
                val room = with(density) { LocalWindowInfo.current.containerSize.width.toDp() } - DulcetSpacing.pageGutter * 2
                val width = if (small) minOf(DulcetSizes.hintWidthPastCover, room) else maxWidth
                OnCover(account, hint, width - DulcetSpacing.s * 2, maxHeight, small,
                    Modifier.wrapContentWidth(unbounded = true).width(width).padding(DulcetSpacing.s))
            }
        }
    }
}

@Composable
private fun OnCover(account: SearchAccount, hint: ServiceHint, width: Dp, height: Dp, small: Boolean, modifier: Modifier) {
    val scale = LocalDensity.current.fontScale
    val covers = fitting(width.value, scale, DulcetSizes.hintCover.value, own = DulcetSizes.hintClose.value + DulcetSpacing.m.value * 3)
    // On a cover this low the button does without the names under it, and the words without all but one of the covers.
    val low = height.value < LOW_COVER * scale
    val edge = if (small) DulcetSpacing.s else DulcetSpacing.m
    Surface(modifier.fillMaxWidth().testTag("service.hint"), shape = MaterialTheme.shapes.large, color = Color.Black.copy(alpha = 0.78f), contentColor = Color.White,
        border = BorderStroke(DulcetPlayerSizes.miniProgressThickness / 4, Color.White.copy(alpha = 0.22f))) {
        Column(Modifier.padding(edge), verticalArrangement = Arrangement.spacedBy(edge)) {
            Row(horizontalArrangement = Arrangement.spacedBy(DulcetSpacing.m), verticalAlignment = Alignment.CenterVertically) {
                if (!small) Covers(account, hint, if (low) covers.coerceAtMost(1) else covers, large = true)
                Text(stringResource(if (small) R.string.streaming_hint_title else R.string.streaming_hint_station), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Close(hint, Color.White.copy(alpha = 0.16f))
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(DulcetSpacing.xs)) {
                val spoken = stringResource(R.string.streaming_hint_connect)
                Button({ hint.connecting = true }, Modifier.fillMaxWidth().testTag("service.hint.connect").semantics { contentDescription = spoken },
                    colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color.Black),
                    contentPadding = PaddingValues(horizontal = DulcetSpacing.m, vertical = DulcetSpacing.s)) {
                    val isWhole = (width - edge * 2 - DulcetSpacing.m * 2).value >= WHOLE_LABEL * scale
                    Text(if (isWhole) spoken else stringResource(R.string.connect), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (!low) names(hint.offered, 3)?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = Color.White.copy(alpha = 0.75f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/** The hint above the small player. */
@Composable
internal fun ColumnScope.ServiceHintAbovePlayer(account: SearchAccount) {
    val hint = LocalServiceHint.current ?: return
    AnimatedVisibility(hint.shown, Modifier.align(Alignment.CenterHorizontally), enter = slideInVertically { it } + fadeIn(), exit = slideOutVertically { it } + fadeOut()) {
        Surface(Modifier.padding(start = DulcetSpacing.pageGutter, end = DulcetSpacing.pageGutter, bottom = DulcetSpacing.s).widthIn(max = DulcetSizes.hintMaxWidth).fillMaxWidth().testTag("service.hint"),
            shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHighest) {
            BoxWithConstraints(Modifier.padding(start = DulcetSpacing.m, top = DulcetSpacing.s, end = DulcetSpacing.xs, bottom = DulcetSpacing.s)) {
                val scale = LocalDensity.current.fontScale
                val covers = fitting(maxWidth.value, scale, DulcetSizes.hintSmallCover.value, own = DulcetSizes.hintClose.value + CONNECT_WIDTH * scale + DulcetSpacing.s.value * 3)
                if (scale < LARGE_TEXT) Row(horizontalArrangement = Arrangement.spacedBy(DulcetSpacing.s), verticalAlignment = Alignment.CenterVertically) {
                    Covers(account, hint, covers, large = false)
                    Words(hint, Modifier.weight(1f))
                    Connect(hint)
                    Close(hint, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                } else Column(verticalArrangement = Arrangement.spacedBy(DulcetSpacing.s)) {
                    // Large text: the words over the button, each with the whole width.
                    Row(horizontalArrangement = Arrangement.spacedBy(DulcetSpacing.s)) {
                        Words(hint, Modifier.weight(1f))
                        Close(hint, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                    }
                    Connect(hint)
                }
            }
        }
    }
}

@Composable
private fun Words(hint: ServiceHint, modifier: Modifier) = Column(modifier) {
    Text(stringResource(R.string.streaming_hint_title), style = MaterialTheme.typography.titleSmall)
    names(hint.offered, 2)?.let {
        Text(stringResource(R.string.streaming_hint_with, it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun Connect(hint: ServiceHint) {
    val spoken = stringResource(R.string.streaming_hint_connect)
    Button({ hint.connecting = true }, Modifier.testTag("service.hint.connect").semantics { contentDescription = spoken },
        contentPadding = PaddingValues(horizontal = DulcetSpacing.l, vertical = DulcetSpacing.s)) { Text(stringResource(R.string.connect), maxLines = 1) }
}

/** Drawn small, taken over a finger's width. */
@Composable
private fun Close(hint: ServiceHint, fill: Color) = IconButton(hint::close, Modifier.size(DulcetSizes.hintClose).testTag("service.hint.close")) {
    Box(Modifier.size(DulcetSizes.hintCloseDisc).background(fill, CircleShape), contentAlignment = Alignment.Center) {
        Icon(DulcetIcons.Close, stringResource(R.string.playlist_edit_close), Modifier.size(DulcetSizes.hintCloseSymbol))
    }
}

@Composable
private fun Covers(account: SearchAccount, hint: ServiceHint, count: Int, large: Boolean) {
    val songs = hint.songs.take(count).ifEmpty { return }
    val size = if (large) DulcetSizes.hintCover else DulcetSizes.hintSmallCover
    Row(Modifier.clearAndSetSemantics {}, horizontalArrangement = Arrangement.spacedBy(-DulcetSizes.hintCoverOverlap)) {
        songs.forEach { song ->
            Box(Modifier.background(MaterialTheme.colorScheme.surface, MaterialTheme.shapes.small).padding(DulcetSizes.hintCoverRing)) {
                Artwork(account, song.coverArt, song.title, size, entity = ArtworkEntity.Song)
            }
        }
    }
}

/** The first services by name, and whether there are more; null without any. */
@Composable
private fun names(services: List<String>, most: Int): String? {
    val names = services.take(most).map(::streamingServiceName).ifEmpty { return null }.joinToString(", ")
    return if (services.size > most) stringResource(R.string.streaming_hint_more, names) else names
}

/** How many covers leave the words beside them enough of [width]. */
private fun fitting(width: Float, scale: Float, cover: Float, own: Float): Int = (3 downTo 1).firstOrNull { count ->
    val ringed = cover + DulcetSizes.hintCoverRing.value * 2
    width - own - (count * ringed - (count - 1) * DulcetSizes.hintCoverOverlap.value) >= DulcetSizes.hintWords.value * scale
} ?: 0

private const val LOW_COVER = 210f
private const val LOWEST_COVER = 116f
private const val CONNECT_WIDTH = 86f
/** How wide the button's whole label is at the usual text size. */
private const val WHOLE_LABEL = 192f
private const val SMALL_COVER_TEXT = 1.3f
private const val LARGE_TEXT = 1.5f
