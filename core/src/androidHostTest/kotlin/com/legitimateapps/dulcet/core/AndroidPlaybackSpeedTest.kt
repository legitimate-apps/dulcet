package com.legitimateapps.dulcet.core

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AndroidPlaybackSpeedTest {
    @Test fun steadyLineMeasuresAccuratelyAndResolvesQuality() {
        var now = 10.0
        val window = PlaybackTransferWindow { SpeedClockReading(now, now) }
        val estimator = PlaybackSpeedEstimator { now }

        // Feed 1 KiB chunks at steady 780 kbit/s: 1024 bytes takes 8.192 / 780 seconds.
        val step780 = 8.192 / 780.0
        assertNull(window.measure(1024))
        var measured: Double? = null
        for (i in 1..31) {
            now += step780
            measured = window.measure(1024)
        }
        assertNotNull(measured)
        assertTrue(abs(measured - 780.0) < 0.5, "expected ~780 kbps, got $measured")
        estimator.noteWindow(measured, now)

        assertEquals(780, estimator.recentSpeedKbps(now))
        assertEquals(780, estimator.steadySpeedKbps(now))
        // 900 kbps FLAC needs 1800 kbps for Original; 780 carries 256 kbps MP3 (256 * 1.6 = 409.6).
        assertEquals(StreamingQuality.Kbps256, estimator.resolvedQuality(900, now))
        // A 320 kbps source needs 320 * 1.6 = 512 kbps -> stays Original at 780 kbps.
        assertEquals(StreamingQuality.Original, estimator.resolvedQuality(320, now))

        // Steady 240 kbit/s selects 128 kbps MP3 (128 * 1.6 = 204.8 <= 240 < 192 * 1.6 = 307.2).
        val slowEstimator = PlaybackSpeedEstimator { now }
        val slowWindow = PlaybackTransferWindow { SpeedClockReading(now, now) }
        val step240 = 8.192 / 240.0
        assertNull(slowWindow.measure(1024))
        var slowMeasured: Double? = null
        for (i in 1..31) {
            now += step240
            slowMeasured = slowWindow.measure(1024)
        }
        assertNotNull(slowMeasured)
        assertTrue(abs(slowMeasured - 240.0) < 0.5, "expected ~240 kbps, got $slowMeasured")
        slowEstimator.noteWindow(slowMeasured, now)
        assertEquals(StreamingQuality.Kbps128, slowEstimator.resolvedQuality(900, now))
    }

    @Test fun burstOutOfCacheSleepAndWaitedTransfersNeverCount() {
        // Single coalesced 64 KiB burst + zero-elapsed follow-up from cache: never produces a sample.
        val cacheBurst = PlaybackTransferWindow()
        assertNull(cacheBurst.measure(64 * 1024, SpeedClockReading(1.0, 1.0)))
        assertNull(cacheBurst.measure(32 * 1024, SpeedClockReading(1.0, 1.0)))
        assertNull(cacheBurst.measure(32 * 1024, SpeedClockReading(1.0, 1.0)))

        // Device sleep (uptime paused while wall clock advanced by 30 s): discarded.
        val slept = PlaybackTransferWindow()
        assertNull(slept.measure(1024, SpeedClockReading(1.0, 1.0)))
        assertNull(slept.measure(32 * 1024, SpeedClockReading(1.1, 31.1)))

        // Request that waited on pause or route change: permanently discarded for that transfer.
        val waited = PlaybackTransferWindow()
        assertNull(waited.measure(1024, SpeedClockReading(10.0, 10.0)))
        waited.discard()
        assertNull(waited.measure(32 * 1024, SpeedClockReading(10.5, 10.5)))
        assertNull(waited.measure(32 * 1024, SpeedClockReading(11.0, 11.0)))
    }

    @Test fun lineDroppingToATenthPullsSteadySpeedDown() {
        var now = 100.0
        val estimator = PlaybackSpeedEstimator { now }
        repeat(3) {
            now += 0.2
            estimator.noteWindow(2400.0, now)
        }
        assertEquals(2400, estimator.steadySpeedKbps(now))
        assertEquals(StreamingQuality.Original, estimator.resolvedQuality(900, now))
        assertFalse(estimator.isTooSlow(estimator.steadySpeedKbps(now), 900, StreamingQuality.Original))

        // Drop to a tenth (240 kbps): harmonic mean immediately weights the slow window heavily.
        now += 1.0
        estimator.noteWindow(240.0, now)
        assertTrue(estimator.steadySpeedKbps(now) < 700, "harmonic mean should drop sharply after one slow window")
        assertEquals(2400, estimator.recentSpeedKbps(now), "median still waits for a second slow window")

        now += 1.0
        estimator.noteWindow(240.0, now)
        now += 1.0
        estimator.noteWindow(240.0, now)
        assertEquals(240, estimator.steadySpeedKbps(now))
        assertEquals(240, estimator.recentSpeedKbps(now))
        assertEquals(StreamingQuality.Kbps128, estimator.resolvedQuality(900, now))
        assertTrue(estimator.freshWindows(now).all { estimator.isTooSlow(it.speedKbps, 900, StreamingQuality.Original) })
        assertTrue(estimator.freshWindows(now).all { estimator.isTooSlow(it.speedKbps, 900, StreamingQuality.Kbps256) })
    }

    @Test fun networkChangeForgetsOldSpeedAndIgnoresLateWindows() {
        var now = 50.0
        val estimator = PlaybackSpeedEstimator { now }
        estimator.noteWindow(240.0, now)
        estimator.noteWindow(240.0, now + 1.0)
        estimator.noteWindow(240.0, now + 2.0)
        now += 3.0
        assertEquals(StreamingQuality.Kbps128, estimator.resolvedQuality(900, now))

        // Switch networks: prior measurements are forgotten and late samples from before the switch are ignored.
        val switchAt = now
        estimator.forget(switchAt)
        assertEquals(0, estimator.recentSpeedKbps(now))
        assertEquals(0, estimator.steadySpeedKbps(now))
        assertNull(estimator.noteWindow(240.0, switchAt - 0.1))

        // With no song windows yet, slow page/cover pace (< 1800 kbps) informs the first song; fast or zero opens Original.
        assertEquals(StreamingQuality.Original, estimator.resolvedQuality(900, now, pagePaceKbps = 0))
        assertEquals(StreamingQuality.Kbps256, estimator.resolvedQuality(900, now, pagePaceKbps = 780))
        assertEquals(StreamingQuality.Original, estimator.resolvedQuality(900, now, pagePaceKbps = 2400))

        // Once a new song window arrives on the new network, it overrides page pace.
        now += 0.5
        estimator.noteWindow(3000.0, now)
        assertEquals(StreamingQuality.Original, estimator.resolvedQuality(900, now, pagePaceKbps = 780))
    }
}
