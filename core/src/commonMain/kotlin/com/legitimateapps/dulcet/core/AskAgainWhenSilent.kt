package com.legitimateapps.dulcet.core

import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.TimeSource

/**
 * Asks, and asks once more beside it on a connection that is known to work: a phone that has gone from Wi-Fi to a mast
 * keeps connections that bring nothing any more and never close, and a request on one takes its whole 30 s to fail.
 *
 * Slow and dead look alike from here, so [ping] decides, on a new connection, once nothing has come for [SILENT_MILLIS]
 * (or [BUSY_MILLIS] while other answers keep coming): answered while this request still has nothing, the line is there
 * and this request's connection isn't. The first answer counts and the other request is given up. [turn] lets one
 * request at a time ping, the oldest first, so the reads of a page follow each other as the line carries them. The
 * first of them that is answered so speaks for the rest: [lost] has moved, and they ask again without a ping, and
 * their answers are no loss of their own ([lose]). A word from the system about the network since the request went out,
 * [changed], makes the ping come after [CHANGED_MILLIS].
 */
@OptIn(ExperimentalAtomicApi::class)
internal suspend fun <T> askAgainWhenSilent(
    turn: Mutex,
    heard: () -> Long = ConnectionNetworkEvents::heardCount,
    lost: () -> Long = ConnectionNetworkEvents::lostCount,
    changed: () -> Long = ConnectionNetworkEvents::generation,
    lose: (since: Long) -> Unit = ConnectionNetworkEvents::connectionLost,
    ping: suspend () -> Boolean,
    signals: NetworkSignals = ConnectionNetworkEvents.signals,
    clock: TimeSource = TimeSource.Monotonic,
    ask: suspend (again: Boolean, answering: () -> Unit) -> T,
): T = coroutineScope {
    val lostBefore = lost()
    val changedBefore = changed()
    val answers = Channel<Pair<Boolean, Result<T>>>(2)
    val wake = Channel<Unit>(Channel.CONFLATED)
    val answering = AtomicBoolean(false)
    val askedAgain = AtomicBoolean(false)
    suspend fun answer(again: Boolean) {
        val result = try {
            Result.success(ask(again) { if (answering.compareAndSet(false, true)) wake.trySend(Unit) })
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            Result.failure(failure)
        }
        answers.send(again to result)
    }
    launch { answer(again = false) }
    launch {
        val start = clock.markNow()
        var quietSince = start
        var last = heard()
        while (!answering.load() && lost() == lostBefore) {
            val network = changed()
            val limit = if (network == changedBefore) SILENT_MILLIS else CHANGED_MILLIS
            val left = minOf(
                limit - quietSince.elapsedNow().inWholeMilliseconds,
                BUSY_MILLIS - start.elapsedNow().inWholeMilliseconds,
            )
            if (left <= 0) break
            signals.await(left, wake) {
                answering.load() || lost() != lostBefore || changed() != network || heard() != last
            }
            val now = heard()
            if (now != last) quietSince = clock.markNow()
            last = now
        }
        if (answering.load()) return@launch
        turn.withLock {
            var pingWait = PING_AGAIN_MILLIS
            var lastChanged = changed()
            while (!answering.load() && lost() == lostBefore && !ping()) {
                val nowChanged = changed()
                if (nowChanged != lastChanged) {
                    lastChanged = nowChanged
                    pingWait = PING_AGAIN_MILLIS
                }
                val woke = signals.await(pingWait, wake, bytes = false) {
                    answering.load() || lost() != lostBefore || changed() != lastChanged
                }
                if (!woke) pingWait = minOf(pingWait * 2, PING_MAX_MILLIS)
                else if (changed() != lastChanged) {
                    lastChanged = changed()
                    pingWait = PING_AGAIN_MILLIS
                }
            }
        }
        if (answering.load()) return@launch
        askedAgain.store(true)
        answer(again = true)
    }
    var (again, result) = answers.receive()
    if (result.isFailure && askedAgain.load()) {
        val other = answers.receive()
        // Of two failures the first request's is the one to report.
        if (other.second.isSuccess || again) { again = other.first; result = other.second }
    }
    coroutineContext.cancelChildren()
    // The first one's connection is dead, and so may be the others kept beside it.
    if (again && result.isSuccess) lose(lostBefore)
    result.getOrThrow()
}

private const val SILENT_MILLIS = 3_000L
private const val CHANGED_MILLIS = 1_000L
private const val BUSY_MILLIS = 5_000L
private const val PING_AGAIN_MILLIS = 1_000L
private const val PING_MAX_MILLIS = 5_000L
