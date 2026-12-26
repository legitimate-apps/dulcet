package com.legitimateapps.dulcet.library

import android.content.SharedPreferences
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.LifecycleStartEffect
import com.legitimateapps.dulcet.core.AndroidPlaybackController
import com.legitimateapps.dulcet.core.AndroidPlaybackState
import com.legitimateapps.dulcet.core.AndroidStationKey
import com.legitimateapps.dulcet.core.StreamingFind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Tells somebody who listens to a station and has no streaming service what it would play with one, at a moment
 * when they can hear what is missing, and brings the first new song in once they have connected one.
 */
public class ServiceHint internal constructor(private val services: StreamingServicesSession, private val notes: SharedPreferences?, account: String) {
    /** What the station would play beside the library's songs. */
    var songs by mutableStateOf<List<StreamingFind>>(emptyList()); private set
    var shown by mutableStateOf(false); private set
    /** Streaming services over the player. */
    var connecting by mutableStateOf(false)
    val offered: List<String> get() = services.state.value.available

    internal var inFront by mutableStateOf(false)
    internal var scope: CoroutineScope? = null
    internal var renew: () -> Unit = {}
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
    internal fun follow(playing: AndroidStationKey?, now: String?) {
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

    internal fun wentAway() {
        seenSince?.let { seen += SystemClock.elapsedRealtime() - it }
        seenSince = null
    }

    /** Songs passed while the app was away: whoever comes back to the station sees it then. */
    internal fun cameToFront() {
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
    internal fun connected() {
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

/** Watches what plays, for the hint. */
@Composable
public fun rememberServiceHint(services: StreamingServicesSession, notes: SharedPreferences?, account: String,
    state: AndroidPlaybackState, online: Boolean, playback: AndroidPlaybackController?): ServiceHint {
    val hint = remember(services, account) { ServiceHint(services, notes, account) }
    val scope = rememberCoroutineScope()
    hint.scope = scope
    hint.renew = { playback?.renewStation() }
    val playing = state.station?.key?.takeIf { state.hasSession }
    LaunchedEffect(hint, playing, state.queueEntryId) { hint.follow(playing, state.queueEntryId) }
    LifecycleStartEffect(hint) {
        hint.inFront = true
        hint.cameToFront()
        onStopOrDispose { hint.inFront = false; hint.wentAway() }
    }
    val arrivals = services.state.collectAsState().value.arrivals
    val before = remember(hint) { intArrayOf(arrivals) }
    LaunchedEffect(hint, arrivals) {
        if (arrivals > before[0]) hint.connected()
        before[0] = arrivals
    }
    // Only while a station plays: whoever comes back to anything else reads what they see and no more.
    val back = hint.inFront && online && playing != null
    LaunchedEffect(services, back) { if (back) services.cameBack() }
    return hint
}
