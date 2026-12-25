package com.legitimateapps.dulcet.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/** A wrong pace would play a song lighter than the line needs, and nobody would see why. */
class LinePaceTest {
    private val time = TestTimeSource()
    private val pace = LinePace(time)

    @Test
    fun covers_that_come_together_tell_of_the_whole_line() {
        val covers = List(4) { pace.Answer() }
        covers.forEach { it.piece(16_384) }
        repeat(4) {
            time += 500.milliseconds
            covers.forEach { it.piece(16_384) }
        }
        covers.forEach { it.ended() }
        assertEquals(1_245, pace.kbps())
    }

    @Test
    fun the_servers_own_time_and_short_answers_say_nothing() {
        val cover = pace.Answer()
        time += 3.seconds
        cover.piece(1_400)
        cover.piece(14_000)
        cover.ended()
        assertEquals(0, pace.kbps())
        val list = pace.Answer()
        time += 5.seconds
        list.piece(1_400)
        time += 100.milliseconds
        list.piece(50_000)
        list.ended()
        assertEquals(4_000, pace.kbps())
    }

    @Test
    fun a_pace_is_for_this_network_and_these_minutes() {
        fun answer(took: Int) = pace.Answer().run {
            piece(1_400)
            time += took.milliseconds
            piece(50_000)
            ended()
        }
        answer(100)
        answer(1_000)
        assertEquals(4_000, pace.kbps())
        time += 11.seconds
        answer(1_000)
        assertEquals(400, pace.kbps())
        time += 6.minutes
        assertEquals(0, pace.kbps())
        answer(1_000)
        pace.forget()
        assertEquals(0, pace.kbps())
    }
}
