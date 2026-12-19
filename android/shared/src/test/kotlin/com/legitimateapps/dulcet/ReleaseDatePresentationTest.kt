package com.legitimateapps.dulcet

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ReleaseDatePresentationTest {
    @Test fun sentinelAndPartialYearsAreNotShownOnAnyAlbumSurface() {
        for (year in listOf(null, -1, 0, 1, 1899)) {
            assertNull(displayReleaseYear(year), "year=$year")
            assertNull(displayReleaseYear(year, "0001-01-01"), "year=$year")
        }
    }

    @Test fun aRealOriginalDateWinsAndAValidTagYearIsItsFallback() {
        assertEquals("1994", displayReleaseYear(1, "1994-02-14"))
        assertEquals("1994", displayReleaseYear(2020, "1994"))
        assertEquals("2020", displayReleaseYear(2020, "1994", preferOriginalDate = false))
        assertEquals("1994", displayReleaseYear(1, "1994", preferOriginalDate = false))
        assertEquals("2020", displayReleaseYear(2020, "1"))
        assertEquals("2020", displayReleaseYear(2020))
        assertNull(displayReleaseDate("1"))
        assertNull(displayReleaseDate("0001-01-01"))
        assertEquals("1994-02-14", displayReleaseDate("1994-02-14"))
    }
}
