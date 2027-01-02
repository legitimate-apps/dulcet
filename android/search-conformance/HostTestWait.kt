package com.legitimateapps.dulcet.search.conformance

import android.os.Looper
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import com.legitimateapps.dulcet.core.AndroidLibraryReader
import com.legitimateapps.dulcet.core.AndroidPlaybackController
import com.legitimateapps.dulcet.playback.PlaybackService
import kotlinx.coroutines.launch
import java.lang.management.ManagementFactory
import java.time.Duration
import org.robolectric.Shadows.shadowOf

/** Real host monotonic milliseconds, never paused or jumped by Robolectric's virtual clock. */
fun realTimeMillis(): Long = ManagementFactory.getRuntimeMXBean().uptime

/**
 * Waits until [condition] holds while letting the main looper run and real background threads make
 * progress, failing after [timeoutMillis] of real time with a message naming [what].
 *
 * Pass [compose] when waiting on Compose state or semantics; when [compose]'s clock auto-advances,
 * each poll also steps a frame so delayed effects (grace timers, retries) can run without relying
 * on virtual time for the deadline. Pass [advanceMainByMillis] when a Media3 or looper timer needs
 * the paused main looper's clock to move forward alongside real time.
 */
fun waitOnMain(
    what: String,
    timeoutMillis: Long = 30_000,
    compose: ComposeTestRule? = null,
    advanceMainByMillis: Long = 0,
    pollMillis: Long = 10,
    detail: () -> String = { "" },
    condition: () -> Boolean,
) {
    val deadline = realTimeMillis() + timeoutMillis
    var lastError: Throwable? = null
    while (true) {
        if (advanceMainByMillis > 0) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(advanceMainByMillis))
        } else {
            shadowOf(Looper.getMainLooper()).idle()
        }
        if (compose != null) compose.waitForIdle()
        val met = try {
            lastError = null
            condition()
        } catch (error: Throwable) {
            if (error is VirtualMachineError || error is InterruptedException) throw error
            lastError = error
            false
        }
        if (met) return
        if (realTimeMillis() >= deadline) {
            val extra = runCatching(detail).getOrElse { "detail failed: $it" }
            val suffix = if (extra.isBlank()) "" else "; $extra"
            throw AssertionError("Timed out after $timeoutMillis ms waiting for $what$suffix", lastError)
        }
        if (compose != null && compose.mainClock.autoAdvance) compose.mainClock.advanceTimeByFrame()
        Thread.sleep(pollMillis)
    }
}

/** The saved account opens off the main thread, including after activity recreation. */
fun ComposeTestRule.awaitEntry(tag: String): SemanticsNodeInteraction {
    waitOnMain(tag, compose = this) { onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    return onNodeWithTag(tag)
}

/** Keeps the main looper and Compose running for [durationMillis] of real time for quiet-window checks. */
fun settleOnMain(
    durationMillis: Long,
    compose: ComposeTestRule? = null,
    advanceMainByMillis: Long = 0,
    pollMillis: Long = 10,
) {
    val deadline = realTimeMillis() + durationMillis
    while (realTimeMillis() < deadline) {
        if (advanceMainByMillis > 0) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(advanceMainByMillis))
        } else {
            shadowOf(Looper.getMainLooper()).idle()
        }
        compose?.waitForIdle()
        Thread.sleep(pollMillis)
    }
    shadowOf(Looper.getMainLooper()).idle()
    compose?.waitForIdle()
}

/** Robolectric records the start a chosen song asks for but leaves its delivery to the test. */
fun PlaybackService.deliverStarts() {
    generateSequence { shadowOf(application).nextStartedService }
        .filter { it.component?.className == PlaybackService::class.java.name }
        .forEach { onStartCommand(it, 0, ++startId) }
}
// Android numbers the starts of a service.
private var startId = 0

/** Finishes queued playback storage writes before a test deletes its database. */
fun drainPlaybackStorage(timeoutMillis: Long = 10_000) {
    val done = kotlinx.coroutines.CompletableDeferred<Boolean>()
    val waiter = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
        try { done.complete(com.legitimateapps.dulcet.core.AndroidPlaybackStorage.drain()) }
        catch (failure: Throwable) { done.completeExceptionally(failure) }
    }
    try {
        waitOnMain("playback storage to drain", timeoutMillis = timeoutMillis, pollMillis = 5) { done.isCompleted }
    } finally {
        waiter.cancel()
    }
}

/** Closes the process library reader and waits in real time while pumping the main looper. */
fun closeLibraryReader(timeoutMillis: Long = 60_000) {
    var closed = false
    AndroidLibraryReader.closeCurrent { closed = true }
    waitOnMain("library reader to close", timeoutMillis = timeoutMillis, pollMillis = 5) { closed }
    drainPlaybackStorage()
}

/** Observe the local bind without starting another account read on its behalf. */
fun PlaybackService.awaitController(): AndroidPlaybackController {
    waitOnMain("the bound controller") { playback != null }
    return checkNotNull(playback)
}

fun PlaybackService.ensurePlayback(): AndroidPlaybackController? {
    val loading = preparePlayback()
    waitOnMain("the saved playback account") { loading.isCompleted }
    return kotlinx.coroutines.runBlocking { loading.await() }
}
