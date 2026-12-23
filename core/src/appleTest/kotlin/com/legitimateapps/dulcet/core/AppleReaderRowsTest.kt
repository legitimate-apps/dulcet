package com.legitimateapps.dulcet.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame

/** The shell copies only the row objects it has not seen, so an unchanged row must keep its own (§16.18). */
class AppleReaderRowsTest {
    private fun song(id: String, starred: Boolean = false) = LibraryItem.Track(id, "Song $id", null, null, null, null, null,
        null, null, null, null, starred, null, 0, LibraryPlayability.Streamable, false)

    @Test
    fun onlyAChangedRowGetsANewObjectWhereverTheRowsMove() {
        val before = AppleReaderRows().next(listOf(song("a"), song("b"), song("c")), "server")
        // One starred, one new at the top, and none of the old rows where it was.
        val after = before.next(listOf(song("n"), song("a"), song("b", starred = true), song("c")), "server")

        assertEquals(listOf("n", "a", "b", "c"), after.apple.map { it.rawId })
        assertSame(before.apple[0], after.apple[1])
        assertNotSame(before.apple[1], after.apple[2])
        assertEquals(true, after.apple[2].favourite)
        assertSame(before.apple[2], after.apple[3])
    }
}
