package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.discover.CompleteAlbums.Companion.fills
import com.legitimateapps.dulcet.server.discover.CompleteAlbums.Companion.hasGaps
import com.legitimateapps.dulcet.server.discover.CompleteAlbums.Companion.holds
import com.legitimateapps.dulcet.server.discover.CompleteAlbums.Song
import com.legitimateapps.dulcet.server.discover.EditionTrack
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CompleteAlbumsTest {
    private fun edition(vararg titles: String) = titles.mapIndexed { index, title -> EditionTrack(1, index + 1, null, title, "", null) }

    @Test fun `only skipped numbers say that something is missing`() {
        assertTrue(hasGaps(listOf(Song("One", 1, 1), Song("Three", 1, 3))))
        assertTrue(hasGaps(listOf(Song("One", 2, 1))))
        assertFalse(hasGaps(listOf(Song("One", 1, 1), Song("Two", 1, 2), Song("Other", 2, 1))))
        assertFalse(hasGaps(listOf(Song("One", 1, null), Song("Three", 1, 3))))
        assertFalse(hasGaps(listOf(Song("One", 1, 1), Song("Two", 1, 2), Song("Three", 2, 3))))
        assertTrue(hasGaps(listOf(Song("One", 1, 1), Song("Two", 1, 2), Song("Three", 1, 3), Song("Other", 2, 1), Song("Last", 2, 3))))
    }

    @Test fun `a plain edition that is all here is complete whatever a deluxe one adds`() {
        val here = listOf(Song("One", 1, 1), Song("Two (Remastered)", 1, 3))
        assertTrue(fills(here, edition("One", "Two")))
        assertTrue(holds(here, edition("One", "Bonus", "Two")))
        assertFalse(fills(here, edition("One", "Bonus", "Two")))
        assertFalse(holds(here, edition("One", "Two (Live)")))
    }
}
