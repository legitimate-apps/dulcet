package com.legitimateapps.dulcet

import android.os.Handler
import android.os.Looper
import com.legitimateapps.dulcet.search.conformance.waitOnMain
import java.time.Duration
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], instrumentedPackages = ["com.legitimateapps.dulcet"])
class HostTestWaitTest {
    @Test fun virtualClockJumpsDoNotExpireARealTimeWaitAndMainPostsAreDelivered() {
        var delivered = false
        val worker = thread {
            Thread.sleep(40)
            Handler(Looper.getMainLooper()).post { delivered = true }
        }
        try {
            waitOnMain("background post to main looper", timeoutMillis = 5_000) {
                // Jump Robolectric's virtual clock well past timeoutMillis on every poll.
                ShadowSystemClock.advanceBy(Duration.ofSeconds(60))
                delivered
            }
            assertTrue(delivered)
        } finally {
            worker.join(2_000)
        }
    }

    @Test fun timeoutStopsInRealTimeEvenWhenVirtualClockStandsStillAndNamesWhatItWaitedFor() {
        val failure = assertFailsWith<AssertionError> {
            waitOnMain("a condition that never arrives", timeoutMillis = 60, pollMillis = 5) { false }
        }
        assertTrue(failure.message.orEmpty().contains("a condition that never arrives"), "${failure.message}")
    }
}
