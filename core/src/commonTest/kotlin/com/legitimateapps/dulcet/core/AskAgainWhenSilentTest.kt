package com.legitimateapps.dulcet.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@OptIn(ExperimentalCoroutinesApi::class)
class AskAgainWhenSilentTest {
    private var asked = 0
    private val turn = Mutex()

    private suspend fun TestScope.ask(heard: () -> Long = { 0 }, ping: suspend () -> Boolean = { delay(100); true }, request: suspend (again: Boolean, answering: () -> Unit) -> String) =
        askAgainWhenSilent(turn, heard, ping) { again, answering -> asked += 1; request(again, answering) }

    @Test fun aQuickAnswerIsAskedForOnce() = runTest {
        assertEquals("first", ask { _, _ -> delay(300); "first" })
        assertEquals(300, currentTime)
        assertEquals(1, asked)
    }

    @Test fun aSilentRequestIsAskedAgainAndTheFirstAnswerCounts() = runTest {
        assertEquals("second", ask { again, _ -> if (again) { delay(200); "second" } else awaitCancellation() })
        assertEquals(3_300, currentTime)
    }

    @Test fun aSlowAnswerStillWinsOverTheSecondOne() = runTest {
        assertEquals("first", ask { again, _ -> if (again) awaitCancellation() else { delay(9_000); "first" } })
        assertEquals(9_000, currentTime)
    }

    @Test fun anAnswerThatHasBegunIsNotAskedForAgain() = runTest {
        assertEquals("first", ask { _, answering -> delay(1_000); answering(); delay(20_000); "first" })
        assertEquals(1, asked)
    }

    @Test fun whileOtherAnswersComeTheSecondTryWaitsLonger() = runTest {
        assertEquals("second", ask(heard = { currentTime / 1_000 }) { again, _ -> if (again) "second" else awaitCancellation() })
        assertEquals(8_100, currentTime)
    }

    @Test fun aFailureBeforeTheSecondTryIsReportedAtOnce() = runTest {
        assertEquals("refused", assertFailsWith<IllegalStateException> { ask { _, _ -> delay(100); error("refused") } }.message)
        assertEquals(1, asked)
        assertEquals(100, currentTime)
    }

    @Test fun whenBothFailTheFirstOnesFailureIsReported() = runTest {
        assertEquals("first", assertFailsWith<IllegalStateException> { ask { again, _ -> delay(if (again) 100 else 30_000); error(if (again) "second" else "first") } }.message)
        assertEquals(30_000, currentTime)
    }

    @Test fun onASlowLineTheAnswerComesBeforeThePingAndNothingIsAskedTwice() = runTest {
        assertEquals("first", ask(ping = { delay(4_000); true }) { _, answering -> delay(6_000); answering(); delay(5_000); "first" })
        assertEquals(1, asked)
        assertEquals(11_000, currentTime)
    }

    @Test fun inADeadSpotItPingsUntilTheLineIsBack() = runTest {
        assertEquals("second", ask(ping = { delay(6_000).let { currentTime > 15_000 } }) { again, _ -> if (again) "second" else awaitCancellation() })
        assertEquals(16_000, currentTime)
    }

    @Test fun oneSecondTryAtATimeTheOldestFirst() = runTest {
        val order = mutableListOf<Pair<String, Long>>()
        for (name in listOf("a", "b")) launch {
            ask { again, _ -> if (again) { delay(1_000); name } else awaitCancellation() }.also { order += it to currentTime }
        }
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("a" to 4_100L, "b" to 5_200L), order)
    }
}
