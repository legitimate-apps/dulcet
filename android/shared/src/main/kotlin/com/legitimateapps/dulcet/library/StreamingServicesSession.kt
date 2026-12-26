package com.legitimateapps.dulcet.library

import com.legitimateapps.dulcet.core.AndroidLibraryReader
import com.legitimateapps.dulcet.core.AndroidStreamingServices
import com.legitimateapps.dulcet.core.AndroidStreamingStepOutcome
import com.legitimateapps.dulcet.core.StreamingAnswer
import com.legitimateapps.dulcet.core.StreamingConnection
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
    private var known = false
    private var knowing = false
    private val mutableState = MutableStateFlow(State())
    public val state: StateFlow<State> = mutableState.asStateFlow()

    /** The songs outside the server's library that a connected streaming service plays. */
    public val songs: ServiceSongs = ServiceSongs(reader, services) { mutableState.value.canPlay }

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
        val step: StreamingStep? = null,
        /** An answer is awaited. */
        val sending: Boolean = false,
        /** Why the last try ended. */
        val problem: StreamingProblem? = null,
    ) {
        /** Those this person has not connected. */
        val offered: List<String> get() = unconnected(available)
        /** Those nobody has tried yet, for a place of their own. */
        val offeredBelow: List<String> get() = unconnected(more)
        /** A service is connected and working, so songs the server lacks can play from it. */
        val canPlay: Boolean get() = connections.any { it.working }
        private fun unconnected(services: List<String>) = services.filter { service -> connections.none { it.own && it.service == service } }
    }

    /** Reads what is connected once, for a page that only plays from it. */
    public fun know() {
        if (known || knowing) return
        knowing = true
        services.page { knowing = false; take(it.page) }
    }

    public fun refresh(): Unit = services.page { knowing = false; take(it.page) }

    /** Moves the connection at [from] to [to] in the order they are asked. */
    public fun move(from: Int, to: Int) {
        val next = mutableState.value.connections.toMutableList()
        if (from !in next.indices || to !in next.indices || from == to) return
        next.add(to, next.removeAt(from))
        mutableState.value = mutableState.value.copy(connections = next)
        songs.forget()
        services.order(next.map { it.id }) {
            if (it.page == null) refresh() else { songs.forget(); take(it.page) }
        }
    }

    public fun disconnect(connection: StreamingConnection): Unit = services.disconnect(connection.id) {
        if (it.page == null) mutableState.value = mutableState.value.copy(problem = StreamingProblem.Unreachable) else take(it.page)
    }

    public fun connect(service: String) {
        if (mutableState.value.connecting != null) return
        mutableState.value = mutableState.value.copy(connecting = service, problem = null)
        run { services.connect(service, it) }
    }

    public fun answer(answers: List<StreamingAnswer>) {
        val id = mutableState.value.step?.id ?: return
        run { services.answer(id, answers, it) }
    }

    public fun cancel() {
        val id = mutableState.value.step?.id
        end()
        id?.let(services::cancel)
    }

    public fun dismissProblem() { mutableState.value = mutableState.value.copy(problem = null) }

    private fun end(problem: StreamingProblem? = null) {
        watching?.cancel(); watching = null
        mutableState.value = mutableState.value.copy(connecting = null, step = null, sending = false, problem = problem)
    }

    private fun take(page: StreamingServicesPage?) {
        if (page == null) return
        known = true
        rememberStreamingServiceNames(page.about.associate { it.service to it.name })
        if (mutableState.value.connections != page.service) songs.forget()
        mutableState.value = mutableState.value.copy(connections = page.service, available = page.available, more = page.more, kinds = page.about.associateBy { it.service })
    }

    private suspend fun read(call: ((AndroidStreamingStepOutcome) -> Unit) -> Unit): StreamingStep? =
        suspendCancellableCoroutine { waiting -> call { if (waiting.isActive) waiting.resume(it.step) } }

    private fun run(call: ((AndroidStreamingStepOutcome) -> Unit) -> Unit) {
        watching?.cancel()
        mutableState.value = mutableState.value.copy(sending = true)
        watching = scope.launch {
            var next = read(call)
            var missed = 0
            while (true) {
                val now = next
                if (now != null) {
                    missed = 0
                    if (show(now)) return@launch
                } else {
                    missed++
                    // An answer lost on the way is no end; the first one is.
                    if (mutableState.value.step == null || missed >= 5) { end(StreamingProblem.Unreachable); return@launch }
                }
                delay(STEP_READ_MILLIS)
                val id = mutableState.value.step?.id ?: return@launch
                next = read { services.step(id, it) }
            }
        }
    }

    /** Shows a step; true when there is nothing to wait for. */
    private fun show(now: StreamingStep): Boolean {
        when (now.type) {
            "done" -> { end(); refresh(); awaitNewSongs() }
            "failed" -> end(StreamingProblem.Refused(now.error))
            else -> {
                mutableState.value = mutableState.value.copy(step = now, sending = false)
                return now.type == "form"
            }
        }
        return true
    }

    /** A new service's first songs are found within seconds, and Discovery comes with them. */
    private fun awaitNewSongs() {
        arriving?.cancel()
        arriving = scope.launch {
            for (wait in NEW_SONGS_MILLIS) { delay(wait); radioChanged() }
        }
    }

    override fun close() { songs.close(); scope.cancel() }

    private companion object {
        const val STEP_READ_MILLIS = 2_000L
        val NEW_SONGS_MILLIS = listOf(8_000L, 15_000L)
    }
}

public sealed interface StreamingProblem {
    public data object Unreachable : StreamingProblem
    /** [reason] in the service's own words, where it gave one. */
    public data class Refused(val reason: String?) : StreamingProblem
}
