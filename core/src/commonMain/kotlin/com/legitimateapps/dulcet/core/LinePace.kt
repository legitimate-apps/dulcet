package com.legitimateapps.dulcet.core

import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.math.max
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * How fast the server's answers come. A song tapped before any other goes by it (§12.5). Only a long answer tells, from
 * its first piece on, so that the server's own time doesn't count, and together with the answers that came beside it.
 * The bytes of songs and downloads aren't in it.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class LinePace(private val time: TimeSource.WithComparableMarks = TimeSource.Monotonic) {
    private class Measure(val kbps: Int, val at: ComparableTimeMark)

    private val received = AtomicLong(0)
    private val last = AtomicReference<Measure?>(null)

    /** One answer, told of each of its pieces in turn. */
    inner class Answer {
        private var began: ComparableTimeMark? = null
        private var before = 0L
        private var bytes = 0L

        fun piece(size: Int) {
            val all = received.addAndFetch(size.toLong())
            if (began == null) {
                began = time.markNow()
                before = all
            } else {
                bytes += size
            }
        }

        fun ended() {
            val took = began?.elapsedNow() ?: return
            if (bytes < LEAST_BYTES) return
            val kbps = (received.load() - before) * 8 / took.inWholeMilliseconds.coerceAtLeast(1)
            // The better of two close ones: a server short of breath says nothing about the line.
            val was = last.load()?.takeIf { it.at.elapsedNow() < 10.seconds }?.kbps ?: 0
            last.store(Measure(max(was, kbps.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()), time.markNow()))
        }
    }

    fun kbps(): Int = last.load()?.takeIf { it.at.elapsedNow() < 5.minutes }?.kbps ?: 0

    fun forget() = last.store(null)

    private companion object {
        const val LEAST_BYTES = 32 * 1024
    }
}
