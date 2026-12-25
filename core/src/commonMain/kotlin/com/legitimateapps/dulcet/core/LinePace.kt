package com.legitimateapps.dulcet.core

import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.math.max
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * How fast the server's answers come. A song tapped before any other goes by it (§12.5). An answer tells while it is still
 * coming, from its first piece on, so that the server's own time doesn't count, and together with all that comes beside
 * it. The bytes of songs and downloads aren't in it.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class LinePace(private val time: TimeSource.WithComparableMarks = TimeSource.Monotonic) {
    private class Measure(val kbps: Int, val at: ComparableTimeMark)

    private val received = AtomicLong(0)
    private val last = AtomicReference<Measure?>(null)

    /** One answer: made when it is asked for, then told of each of its pieces in turn. */
    inner class Answer {
        private val asked = time.markNow()
        private val beforeAsked = received.load()
        private var began: ComparableTimeMark? = null
        private var beforeBegan = 0L
        private var was = 0

        fun piece(size: Int) {
            val all = received.addAndFetch(size.toLong())
            val began = began
            if (began == null) {
                this.began = time.markNow()
                beforeBegan = all
                // The better of two close ones: a server short of breath says nothing about the line.
                was = kbps(within = 10.seconds)
            } else if (all - beforeBegan >= LEAST_BYTES && began.elapsedNow() >= LEAST_TIME) {
                store(max(was, pace(all - beforeBegan, began)))
            }
        }

        fun ended() {
            if ((began ?: return).elapsedNow() >= LEAST_TIME) return
            // It was all here before anyone read it, on a fast line or while the app stood still. Sure is only that the line
            // carried it since it was asked for.
            val least = pace(received.load() - beforeAsked, asked)
            if (kbps() in 1..<least) store(least)
        }
    }

    private fun pace(bytes: Long, since: ComparableTimeMark): Int =
        (bytes * 8 / since.elapsedNow().inWholeMilliseconds.coerceAtLeast(1)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    private fun store(kbps: Int) = last.store(Measure(kbps, time.markNow()))

    fun kbps(within: Duration = 5.minutes): Int = last.load()?.takeIf { it.at.elapsedNow() < within }?.kbps ?: 0

    fun forget() = last.store(null)

    private companion object {
        const val LEAST_BYTES = 32 * 1024
        val LEAST_TIME = 200.milliseconds
    }
}
