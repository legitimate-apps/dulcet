package com.legitimateapps.dulcet.core

import kotlin.math.abs
import kotlin.math.roundToInt

/** Monotonic uptime and wall-clock reading paired so sleep and clock jumps can be rejected. */
internal data class SpeedClockReading(
    val uptimeSeconds: Double,
    val wallSeconds: Double,
) {
    /** Elapsed seconds if uptime did not stop (sleep) and wall clock did not jump by 250 ms+. */
    fun elapsedTo(end: SpeedClockReading): Double? {
        val delta = end.uptimeSeconds - uptimeSeconds
        return if (delta >= 0.0 && abs((end.wallSeconds - wallSeconds) - delta) < 0.25) delta else null
    }

    companion object {
        fun now(): SpeedClockReading = SpeedClockReading(
            uptimeSeconds = System.nanoTime() / 1_000_000_000.0,
            wallSeconds = System.currentTimeMillis() / 1_000.0,
        )
    }
}

/**
 * Payload throughput over 32 KiB windows of one transfer (spec §12.5). Ignores the first packet so
 * server think time does not count, ignores zero-interval cache bursts, discards windows spanning
 * sleep or clock jumps, and stops measuring once [discard] marks a paused or rerouted transfer.
 */
internal class PlaybackTransferWindow(
    private val clock: () -> SpeedClockReading = SpeedClockReading::now,
) {
    private var sampleStart: SpeedClockReading? = null
    private var sampleBytes: Int = 0
    private var windowTarget: Int = WINDOW_BYTES
    var measuresSpeed: Boolean = true
        private set

    fun discard() {
        measuresSpeed = false
        resetWindow()
    }

    fun resetWindow() {
        sampleStart = null
        sampleBytes = 0
        windowTarget = WINDOW_BYTES
    }

    /** Returns kbit/s when a full window completes, or null while accumulating or discarded. */
    fun measure(bytes: Int, now: SpeedClockReading = clock()): Double? {
        if (!measuresSpeed || bytes <= 0) return null
        val start = sampleStart
        if (start != null && start.elapsedTo(now) == null) {
            resetWindow()
        }
        sampleBytes += bytes
        val currentStart = sampleStart
        if (currentStart == null) {
            if (sampleBytes >= FIRST_PACKET_FLOOR_BYTES) {
                sampleStart = now
                windowTarget = maxOf(MIN_WINDOW_BYTES, WINDOW_BYTES - sampleBytes)
                sampleBytes = 0
            }
            return null
        }
        val elapsed = currentStart.elapsedTo(now) ?: return null
        if (sampleBytes < windowTarget || elapsed <= 0.0) return null
        val kbps = sampleBytes * 0.008 / elapsed
        sampleStart = now
        sampleBytes = 0
        windowTarget = WINDOW_BYTES
        return kbps
    }

    companion object {
        const val WINDOW_BYTES: Int = 32 * 1024
        const val MIN_WINDOW_BYTES: Int = 16 * 1024
        const val FIRST_PACKET_FLOOR_BYTES: Int = 1024
        const val OPENING_TIMEOUT_SECONDS: Double = 2.0
        const val OPENING_TIMEOUT_KBPS: Double = WINDOW_BYTES * 0.008 / OPENING_TIMEOUT_SECONDS
    }
}

/** Harmonic mean of every window seen during one opening attempt: one cached burst cannot fool it. */
internal class OpeningSpeedAccumulator {
    private var count: Double = 0.0
    private var reciprocalSum: Double = 0.0

    fun add(kbps: Double): Int {
        if (!kbps.isFinite() || kbps <= 0.0) return 0
        count += 1.0
        reciprocalSum += 1.0 / kbps
        return wholeSpeedKbps(count / reciprocalSum)
    }

    fun reset() {
        count = 0.0
        reciprocalSum = 0.0
    }
}

/**
 * Pure-Kotlin link-speed history for Automatic streaming quality (spec §12.5). Keeps the last
 * three windows: median for choosing a song about to open (up to 5 minutes old), harmonic mean
 * (weighted toward the slowest windows) for deciding whether a playing or buffered song will run
 * dry within 30 seconds. Falls back to [pagePaceKbps] before the first song when pages came slowly.
 */
internal class PlaybackSpeedEstimator(
    private val nowSeconds: () -> Double = { System.nanoTime() / 1_000_000_000.0 },
) {
    data class WindowSample(val atSeconds: Double, val speedKbps: Int)

    private val windows = ArrayDeque<WindowSample>(MAX_WINDOWS)
    private var measurementStartSeconds: Double = nowSeconds()

    fun now(): Double = nowSeconds()

    fun accepts(observedAtSeconds: Double): Boolean = observedAtSeconds >= measurementStartSeconds

    fun noteWindow(kbps: Double, observedAtSeconds: Double = nowSeconds()): Int? {
        if (!kbps.isFinite() || kbps <= 0.0 || observedAtSeconds < measurementStartSeconds) return null
        val speed = wholeSpeedKbps(kbps)
        windows.addLast(WindowSample(observedAtSeconds, speed))
        while (windows.size > MAX_WINDOWS) windows.removeFirst()
        return speed
    }

    fun freshWindows(atSeconds: Double = nowSeconds()): List<WindowSample> =
        windows.filter { it.atSeconds >= measurementStartSeconds && (atSeconds - it.atSeconds) < FRESH_AGE_SECONDS }

    fun recentSpeedKbps(atSeconds: Double = nowSeconds(), maxAgeSeconds: Double = RECENT_AGE_SECONDS): Int {
        val rates = windows
            .filter { it.atSeconds >= measurementStartSeconds && (atSeconds - it.atSeconds) < maxAgeSeconds }
            .map { it.speedKbps }
            .sorted()
        return if (rates.isEmpty()) 0 else rates[rates.size / 2]
    }

    /** Harmonic mean of fresh windows: dominated by the slowest windows when a line drops. */
    fun steadySpeedKbps(atSeconds: Double = nowSeconds()): Int {
        val fresh = freshWindows(atSeconds)
        if (fresh.isEmpty()) return 0
        val reciprocal = fresh.sumOf { 1.0 / it.speedKbps.toDouble() }
        return wholeSpeedKbps(fresh.size / reciprocal)
    }

    fun resolvedQuality(
        sourceKbps: Int,
        atSeconds: Double = nowSeconds(),
        pagePaceKbps: Int = 0,
        speedOverride: Int? = null,
    ): StreamingQuality {
        val measured = speedOverride ?: recentSpeedKbps(atSeconds, RECENT_AGE_SECONDS)
        val effective = if (measured == 0 && speedOverride == null && pagePaceKbps in 1 until USUAL_FLAC_KBPS * 2) {
            pagePaceKbps
        } else {
            measured
        }
        return StreamingQuality.Automatic.resolved(sourceKbps, effective)
    }

    fun isTooSlow(speedKbps: Int, sourceKbps: Int, currentQuality: StreamingQuality): Boolean =
        qualityKbps(StreamingQuality.Automatic.resolved(sourceKbps, speedKbps)) < qualityKbps(currentQuality)

    fun forget(atSeconds: Double = nowSeconds()) {
        measurementStartSeconds = atSeconds
        windows.clear()
    }

    companion object {
        const val MAX_WINDOWS: Int = 3
        const val FRESH_AGE_SECONDS: Double = 30.0
        const val RECENT_AGE_SECONDS: Double = 300.0
        const val USUAL_FLAC_KBPS: Int = 900

        fun qualityKbps(quality: StreamingQuality): Int = quality.maxBitRateKbps ?: Int.MAX_VALUE
    }
}

internal fun wholeSpeedKbps(kbps: Double): Int =
    minOf(Int.MAX_VALUE.toDouble(), maxOf(1.0, kbps.roundToInt().toDouble())).toInt()
