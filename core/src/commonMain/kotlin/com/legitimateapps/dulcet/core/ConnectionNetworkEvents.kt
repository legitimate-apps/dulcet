package com.legitimateapps.dulcet.core

import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Process-local topology hints, not reachability or network-cost permission.
 * Native adapters report meaningful link/DNS/default-network/capability changes here even when
 * still online. Idle accounts do no work; their shared selector observes this on next demand.
 */
@OptIn(ExperimentalAtomicApi::class)
public object ConnectionNetworkEvents {
    private val version = AtomicLong(0)
    private val rechecks = AtomicLong(0)
    private val signs = AtomicLong(0)
    internal val pace = LinePace()
    public fun topologyChanged() { version.fetchAndAdd(1) }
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
    /**
     * Which network carries requests at this moment, where the platform can say so at once (Android). A callback comes later than the
     * first request over the new network, and comes again for every word about the same one. Null: go by [generation].
     */
    internal val whichNetwork = AtomicReference<(() -> Long)?>(null)
    internal fun heardCount(): Long = signs.load()
    internal fun recheckGeneration(): Long = rechecks.load()
    internal fun generation(): Long = version.load()
}

internal fun DomainError.isRouteTransportFailure(): Boolean =
    this == DomainError.Transport.Unreachable || this == DomainError.Transport.Timeout ||
        this is DomainError.Security.TlsUntrusted
