package com.legitimateapps.dulcet.core

import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi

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
    ask: suspend (again: Boolean, answering: () -> Unit) -> T,
): T = coroutineScope {
    val lostBefore = lost()
    val changedBefore = changed()
    val answers = Channel<Pair<Boolean, Result<T>>>(2)
    val answering = AtomicBoolean(false)
    val askedAgain = AtomicBoolean(false)
    suspend fun answer(again: Boolean) {
        val result = try {
            Result.success(ask(again) { answering.store(true) })
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            Result.failure(failure)
        }
        answers.send(again to result)
    }
    launch { answer(again = false) }
    launch {
        var quiet = 0L
        var waited = 0L
        var last = heard()
        while (lost() == lostBefore && waited < BUSY_MILLIS && quiet < if (changed() == changedBefore) SILENT_MILLIS else CHANGED_MILLIS) {
            delay(STEP_MILLIS)
            val now = heard()
            waited += STEP_MILLIS
            quiet = if (now == last) quiet + STEP_MILLIS else 0
            last = now
        }
        turn.withLock {
            var pingWait = PING_AGAIN_MILLIS
            var lastChanged = changed()
            while (!answering.load() && lost() == lostBefore && !ping()) {
                val nowChanged = changed()
                if (nowChanged != lastChanged) {
                    lastChanged = nowChanged
                    pingWait = PING_AGAIN_MILLIS
                }
                var left = pingWait
                while (left > 0 && !answering.load() && lost() == lostBefore) {
                    val step = minOf(left, STEP_MILLIS)
                    delay(step)
                    left -= step
                    val seen = changed()
                    if (seen != lastChanged) {
                        lastChanged = seen
                        pingWait = PING_AGAIN_MILLIS
                        break
                    }
                }
                if (left <= 0) pingWait = minOf(pingWait * 2, PING_MAX_MILLIS)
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

private const val STEP_MILLIS = 500L
private const val SILENT_MILLIS = 3_000L
private const val CHANGED_MILLIS = 1_000L
private const val BUSY_MILLIS = 5_000L
private const val PING_AGAIN_MILLIS = 1_000L
private const val PING_MAX_MILLIS = 5_000L
