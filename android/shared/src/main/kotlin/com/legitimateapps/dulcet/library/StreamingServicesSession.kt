package com.legitimateapps.dulcet.library

import android.os.SystemClock
import androidx.compose.runtime.mutableStateMapOf
import com.legitimateapps.dulcet.core.AndroidLibraryReader
import com.legitimateapps.dulcet.core.AndroidStreamingServices
import com.legitimateapps.dulcet.core.AndroidStreamingSongs
import com.legitimateapps.dulcet.core.AndroidStreamingStepOutcome
import com.legitimateapps.dulcet.core.AndroidTrack
import com.legitimateapps.dulcet.core.StreamingWanted
import com.legitimateapps.dulcet.core.StreamingWantedAlbum
import com.legitimateapps.dulcet.core.StreamingAnswer
import com.legitimateapps.dulcet.core.StreamingConnection
import com.legitimateapps.dulcet.core.StreamingFinds
import com.legitimateapps.dulcet.core.StreamingServiceKind
import com.legitimateapps.dulcet.core.StreamingServicesPage
import com.legitimateapps.dulcet.core.StreamingStep
import com.legitimateapps.dulcet.ui.rememberStreamingServiceNames
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** Held by the account view model while the activity and its library screens are recreated. */
public class StreamingServicesOwner : AutoCloseable {
    private var session: StreamingServicesSession? = null
    private var reader: AndroidLibraryReader? = null
    internal var radioChanged: (() -> Unit)? = null

    internal fun attach(current: AndroidLibraryReader, refresh: () -> Unit) {
        if (reader !== current) close()
        reader = current
        radioChanged = refresh
    }

    internal fun services(): StreamingServicesSession =
        session ?: StreamingServicesSession(checkNotNull(reader)) { radioChanged?.invoke() }.also { session = it }

    override fun close() {
        session?.close()
        session = null
        reader = null
        radioChanged = null
    }
}

/** The person's streaming services on this server (spec §29.11), and the one being connected. Main thread only. */
public class StreamingServicesSession internal constructor(
    reader: AndroidLibraryReader,
    /** Asked to read Radio again once a service was connected. */
    private val radioChanged: () -> Unit = {},
) : AutoCloseable {
    private val services = AndroidStreamingServices(reader)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watching: Job? = null
    private var arriving: Job? = null
    public val typed: MutableMap<String, String> = mutableStateMapOf()
    private var hasRead = false
    private var readAt = 0L
    private val mutableState = MutableStateFlow(State())
    public val state: StateFlow<State> = mutableState.asStateFlow()

    public data class State(
        /** The first is asked first. */
        val connections: List<StreamingConnection> = emptyList(),
        /** Empty where the server plays from no service: nothing about them is shown then. */
        val available: List<String> = emptyList(),
        /** What else can be connected, for a place below those. */
        val more: List<String> = emptyList(),
        /** How the server shows each service. */
        val kinds: Map<String, StreamingServiceKind> = emptyMap(),
        /** The service being connected, from the tap to its end. */
        val connecting: String? = null,
        /** A service was connected within the last minutes, here or elsewhere, and its first songs may still be looked for. */
        val arriving: Boolean = false,
        /** How many services began to work while this was watching: those of the first answer were there before. */
        val arrivals: Int = 0,
        val step: StreamingStep? = null,
        /** An answer is awaited. */
        val sending: Boolean = false,
        /** Why the last try ended. */
        val problem: StreamingProblem? = null,
        val person: String? = null,
        val personName: String? = null,
    ) {
        /** Those this person has not connected. */
        val offered: List<String> get() = unconnected(available)
        /** Those nobody has tried yet, for a place of their own. */
        val offeredBelow: List<String> get() = unconnected(more)
        private fun unconnected(services: List<String>) = services.filter { service -> connections.none { it.own && it.service == service } }
    }

    /** Read once more, and again, where the answer is lost on a weak line. */
    public fun refresh() {
        scope.launch { for (wait in listOf(0L, 2_000L, 6_000L)) { delay(wait); if (refreshed()) return@launch } }
    }

    /** A page that shows something for them was opened: read them, unless that was only just done. */
    public fun opened() { if (!hasRead || SystemClock.elapsedRealtime() - readAt > 30_000) refresh() }

    /** The network or the app came back: a service may have been connected or given up on another device meanwhile. */
    public fun cameBack() { if (state.value.available.isNotEmpty() && SystemClock.elapsedRealtime() - readAt > 30_000) refresh() }

    /** Reads them, and is back once that is done; false where it wasn't answered. */
    public suspend fun refreshed(): Boolean = suspendCancellableCoroutine { waiting ->
        services.page { take(it.page); if (waiting.isActive) waiting.resume(it.page != null) }
    }

    /** What a station has, or with a service would have, beside the library's songs; null where the server didn't say. */
    public suspend fun finds(station: String): StreamingFinds? = suspendCancellableCoroutine { waiting ->
        services.finds(station) { if (waiting.isActive) waiting.resume(it.finds) }
    }

    /** Ask for the album first. If no service has that edition, try its songs individually. */
    public fun findAlbum(album: StreamingWantedAlbum?, songs: List<StreamingWanted>, found: (Map<String, AndroidTrack>) -> Unit): Job = scope.launch {
        val connections = state.value.connections
        var on = album
        val pending = songs.toMutableList()
        var stalls = 0
        while (pending.isNotEmpty() && stalls < 5 && state.value.connections == connections) {
            val next = pending.take(25)
            val answer = suspendCancellableCoroutine<AndroidStreamingSongs?> { waiting ->
                services.find(next, on) { if (waiting.isActive) waiting.resume(it) }
            }
            if (state.value.connections != connections) break
            if (answer?.albumFound == false && on != null) { on = null; continue }
            if (answer != null && pending.removeAll { it.key in answer.found || it.key in answer.missing }) {
                stalls = 0
                if (answer.found.isNotEmpty()) found(answer.found)
            } else {
                stalls++
                delay(1_000)
            }
        }
    }

    /** Moves the connection at [from] to [to] in the order they are asked. */
    public fun move(from: Int, to: Int) {
        val next = mutableState.value.connections.toMutableList()
        if (from !in next.indices || to !in next.indices) return
        next.add(to, next.removeAt(from))
        mutableState.value = mutableState.value.copy(connections = next)
        services.order(next.map { it.id }) { if (it.page == null) refresh() else take(it.page) }
    }

    public fun disconnect(connection: StreamingConnection): Unit = services.disconnect(connection.id) {
        if (it.page == null) mutableState.value = mutableState.value.copy(problem = StreamingProblem.Unreachable) else take(it.page)
    }

    public fun connect(service: String) {
        if (mutableState.value.connecting != null) return
        mutableState.value = mutableState.value.copy(connecting = service, problem = null)
        run(starting = true) { services.connect(service, it) }
    }

    public fun answer(answers: List<StreamingAnswer>) {
        val id = mutableState.value.step?.id ?: return
        run { services.answer(id, answers, it) }
    }

    private var browserOpened = false

    public fun shouldOpenBrowser(step: StreamingStep): Boolean {
        if (browserOpened || step.type != "open" || step != mutableState.value.step) return false
        browserOpened = true
        return true
    }

    public fun cancel() { giveUp(null) }

    private fun giveUp(problem: StreamingProblem?) {
        val id = mutableState.value.step?.id
        end(problem)
        id?.let(services::cancel)
    }

    public fun dismissProblem() { mutableState.value = mutableState.value.copy(problem = null) }

    private fun end(problem: StreamingProblem? = null) {
        typed.clear()
        watching?.cancel(); watching = null
        mutableState.value = mutableState.value.copy(connecting = null, step = null, sending = false, problem = problem)
    }

    private fun take(page: StreamingServicesPage?) {
        if (page == null) return
        services.providerInstanceId?.let { provider -> rememberStreamingServiceNames(provider, page.about.associate { it.service to it.name }) }
        val before = mutableState.value.connections.filter { it.working }.map { it.id }
        val came = hasRead && page.service.any { it.working && it.id !in before }
        hasRead = true; readAt = SystemClock.elapsedRealtime()
        mutableState.value = mutableState.value.copy(person = page.person, personName = page.personName,
            arrivals = mutableState.value.arrivals + if (came) 1 else 0, connections = page.service, available = page.available, more = page.more, kinds = page.about.associateBy { it.service })
        if (page.service.isEmpty()) endArriving() else if (came) awaitNewSongs()
    }

    private suspend fun read(starting: Boolean = false, call: ((AndroidStreamingStepOutcome) -> Unit) -> Unit): StreamingStep? =
        suspendCancellableCoroutine { waiting ->
            call { outcome ->
                waiting.resume(outcome.step) { _, step, _ ->
                    if (starting && step != null && step.id.isNotEmpty()) services.cancel(step.id)
                }
            }
        }

    private fun run(starting: Boolean = false, call: ((AndroidStreamingStepOutcome) -> Unit) -> Unit) {
        watching?.cancel()
        mutableState.value = mutableState.value.copy(sending = true)
        watching = scope.launch {
            var next = read(starting, call)
            var missed = 0
            while (true) {
                val now = next
                if (now != null) {
                    missed = 0
                    if (show(now)) return@launch
                } else {
                    missed++
                    // An answer lost on the way is no end; the first one is.
                    if (mutableState.value.step == null || missed >= 5) { giveUp(StreamingProblem.Unreachable); return@launch }
                }
                val id = mutableState.value.step?.id ?: return@launch
                // Keep the form intact while checking whether another device took over.
                val editing = now?.type == "form"
                do {
                    delay(if (editing) 6_000 else STEP_READ_MILLIS)
                    next = read { services.step(id, it) }
                } while (editing && next != null && next.type != "failed" && next.type != "done")
            }
        }
    }

    /** Shows a step; true when there is nothing to wait for. */
    private fun show(now: StreamingStep): Boolean {
        when (now.type) {
            "done" -> { end(); refresh() }
            "failed" -> end(StreamingProblem.Refused(now.error))
            else -> {
                val previous = mutableState.value.step
                if (previous?.type != "open" || previous.id != now.id || previous.url != now.url || previous.code != now.code)
                    browserOpened = false
                if (previous == null || previous.id != now.id || previous.fields != now.fields) typed.clear()
                mutableState.value = mutableState.value.copy(step = now, sending = false)
                return false
            }
        }
        return true
    }

    /** A new service's first songs are found within seconds as a rule, and Discovery comes with them. */
    private fun awaitNewSongs() {
        arriving?.cancel()
        mutableState.value = mutableState.value.copy(arriving = true)
        arriving = scope.launch {
            radioChanged()
            for (wait in NEW_SONGS_MILLIS) { delay(wait); radioChanged() }
            mutableState.value = mutableState.value.copy(arriving = false)
        }
    }

    private fun endArriving() {
        arriving?.cancel(); arriving = null
        mutableState.value = mutableState.value.copy(arriving = false)
    }

    override fun close() { cancel(); scope.cancel() }

    private companion object {
        const val STEP_READ_MILLIS = 2_000L
        val NEW_SONGS_MILLIS = listOf(8_000L, 15_000L, 30_000L, 60_000L, 60_000L)
    }
}

public sealed interface StreamingProblem {
    public data object Unreachable : StreamingProblem
    /** [reason] in the service's own words, where it gave one. */
    public data class Refused(val reason: String?) : StreamingProblem
}
