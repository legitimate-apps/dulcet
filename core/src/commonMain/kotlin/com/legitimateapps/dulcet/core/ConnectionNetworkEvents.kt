package com.legitimateapps.dulcet.core

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Process-local topology hints, not reachability or network-cost permission.
 * Native adapters report meaningful link/DNS/default-network/capability changes here even when
 * still online. Idle accounts do no work; their shared selector observes this on next demand.
 */
@OptIn(ExperimentalAtomicApi::class)
public object ConnectionNetworkEvents {
    internal val signals = NetworkSignals()
    private val version = AtomicLong(0)
    private val rechecks = AtomicLong(0)
    private val losses = AtomicLong(0)
    private val signs = AtomicLong(0)
    internal val pace = LinePace()
    public fun topologyChanged() {
        version.fetchAndAdd(1)
        signals.changed()
    }
    /**
     * A connection was found dead while the line works: what was sent before this may be waiting on it too. Of all the
     * requests that find the same loss, sent when [lostCount] was [since], one counts. The address has just answered, so
     * it isn't checked again; only the connections are new ([connections]).
     */
    internal fun connectionLost(since: Long) {
        if (losses.compareAndSet(since, since + 1)) signals.changed()
    }
    internal fun lostCount(): Long = losses.load()
    /** Moves when the connections kept so far are not to be used any more: after a word about the network, or a loss. */
    internal fun connections(): Long = version.load() + losses.load()
    /** Another network, not one more word about the same one: what the old one carried says nothing any more. */
    public fun networkChanged() {
        topologyChanged()
        pace.forget()
    }
    /** How fast the server's answers came lately ([LinePace]), in kbit/s; 0 when none was long enough to tell. */
    public fun paceKbps(): Int = pace.kbps()
    public fun recheckRequested() { rechecks.fetchAndAdd(1) }
    /** Bytes came from the server, on any connection: an answer's, a cover's, a song's. A line that brings them is alive. */
    public fun heard() {
        signs.fetchAndAdd(1)
        signals.changed(bytes = true)
    }
    /**
     * Which network carries requests at this moment, as far as the platform can say so at once: a report of a change comes later than the
     * first request over the new network. Null: go by [generation] alone.
     */
    internal val whichNetwork = AtomicReference<NetworkName?>(null)
    /** Whether the network a server was asked on still carries requests. Null: nobody had to ask, or the platform has no name for it. */
    internal fun stillOn(askedOn: Long?): Boolean = askedOn == null || whichNetwork.load()?.let { it.now() == askedOn } != false
    internal fun heardCount(): Long = signs.load()
    internal fun recheckGeneration(): Long = rechecks.load()
    internal fun generation(): Long = version.load()
}

/** A signal wakes all interested readers, including those on other dispatchers. */
@OptIn(ExperimentalAtomicApi::class)
internal class NetworkSignals {
    private class Waiter(val wake: Channel<Unit>, val bytes: Boolean)
    private val waiting = AtomicReference<List<Waiter>>(emptyList())

    fun changed(bytes: Boolean = false) {
        for (waiter in waiting.load()) {
            if (!bytes || waiter.bytes) waiter.wake.trySend(Unit)
        }
    }

    private fun update(change: (List<Waiter>) -> List<Waiter>) {
        while (true) {
            val before = waiting.load()
            if (waiting.compareAndSet(before, change(before))) return
        }
    }

    suspend fun await(
        millis: Long,
        wake: Channel<Unit> = Channel(Channel.CONFLATED),
        bytes: Boolean = true,
        ready: () -> Boolean,
    ): Boolean {
        val waiter = Waiter(wake, bytes)
        update { it + waiter }
        try {
            // Check after subscribing so a change between reading a counter and waiting cannot be lost.
            return withTimeoutOrNull(millis) {
                while (!ready()) wake.receive()
                true
            } ?: false
        } finally {
            update { it - waiter }
        }
    }
}

/** [tellsAll]: every network has a name of its own (Android). Otherwise two can have the same one, and reports of changes count too (Apple). */
internal class NetworkName(val tellsAll: Boolean, val now: () -> Long)

internal fun DomainError.isRouteTransportFailure(): Boolean =
    this == DomainError.Transport.Unreachable || this == DomainError.Transport.Timeout ||
        this is DomainError.Security.TlsUntrusted
