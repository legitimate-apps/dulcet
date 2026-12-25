package com.legitimateapps.dulcet.core

import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Process-local topology hints, not reachability or network-cost permission.
 * Native adapters report meaningful link/DNS/default-network/capability changes here even when
 * still online. Idle accounts do no work; their shared selector observes this on next demand.
 */
@OptIn(ExperimentalAtomicApi::class)
public object ConnectionNetworkEvents {
    private val version = AtomicLong(0)
    private val rechecks = AtomicLong(0)
    private val losses = AtomicLong(0)
    private val signs = AtomicLong(0)
    internal val pace = LinePace()
    public fun topologyChanged() { version.fetchAndAdd(1) }
    /**
     * A connection was found dead while the line works: what was sent before this may be waiting on it too. Of all the
     * requests that find the same loss, sent when [lostCount] was [since], one counts. The address has just answered, so
     * it isn't checked again; only the connections are new ([connections]).
     */
    internal fun connectionLost(since: Long) { losses.compareAndSet(since, since + 1) }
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
    public fun heard() { signs.fetchAndAdd(1) }
    internal fun heardCount(): Long = signs.load()
    internal fun recheckGeneration(): Long = rechecks.load()
    internal fun generation(): Long = version.load()
}

internal fun DomainError.isRouteTransportFailure(): Boolean =
    this == DomainError.Transport.Unreachable || this == DomainError.Transport.Timeout ||
        this is DomainError.Security.TlsUntrusted
