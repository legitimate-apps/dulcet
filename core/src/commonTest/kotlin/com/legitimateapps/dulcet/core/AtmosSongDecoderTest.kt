package com.legitimateapps.dulcet.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

internal fun atmosSong(value: String?): String {
    val field = value?.let { ""","atmos":$it""" }.orEmpty()
    return """{"id":"song","title":"Atlas","albumId":"album","duration":60$field}"""
}

class AtmosSongDecoderTest {
    private fun searchBody(value: String?) =
        """{"subsonic-response":{"status":"ok","searchResult3":{"song":[${atmosSong(value)}]}}}"""

    private fun browse(value: String?): Boolean =
        Json.parseToJsonElement(atmosSong(value)).jsonObject.libraryTrack("server").atmos

    @Test fun libraryTrackReadsAtmosTrue() {
        assertEquals(true, browse("true"))
    }

    @Test fun libraryTrackDefaultsMissingAtmosToFalse() {
        assertEquals(false, browse(null))
    }

    @Test fun libraryTrackReadsAtmosFalse() {
        assertEquals(false, browse("false"))
    }

    @Test fun libraryTrackKeepsSongAndIgnoresNonBooleanAtmos() {
        for (value in listOf("\"true\"", "1", "null", "{}", "[]")) {
            assertEquals(false, browse(value), value)
        }
    }

    private fun lookup(value: String?): Boolean {
        val body = """{"subsonic-response":{"status":"ok","song":${atmosSong(value)}}}"""
        return assertNotNull(parseLookupSong(body, "song")).atmos
    }

    @Test fun lookupSongReadsAtmosTrue() {
        assertEquals(true, lookup("true"))
    }

    @Test fun lookupSongDefaultsMissingAtmosToFalse() {
        assertEquals(false, lookup(null))
    }

    @Test fun lookupSongReadsAtmosFalse() {
        assertEquals(false, lookup("false"))
    }

    @Test fun lookupSongKeepsSongAndIgnoresNonBooleanAtmos() {
        for (value in listOf("\"true\"", "1", "null", "{}", "[]")) {
            assertEquals(false, lookup(value), value)
        }
    }

    private fun reader(value: String?): Boolean = parseReaderAllSongs(searchBody(value)).single().atmos

    @Test fun readerTrackReadsAtmosTrue() {
        assertEquals(true, reader("true"))
    }

    @Test fun readerTrackDefaultsMissingAtmosToFalse() {
        assertEquals(false, reader(null))
    }

    @Test fun readerTrackReadsAtmosFalse() {
        assertEquals(false, reader("false"))
    }

    @Test fun readerTrackKeepsSongAndIgnoresNonBooleanAtmos() {
        for (value in listOf("\"true\"", "1", "null", "{}", "[]")) {
            assertEquals(false, reader(value), value)
        }
    }

    private fun enumeration(value: String?): Boolean =
        parseEnumeratedTracks("server", searchBody(value)).single().track.atmos

    @Test fun enumeratedTrackReadsAtmosTrue() {
        assertEquals(true, enumeration("true"))
    }

    @Test fun enumeratedTrackDefaultsMissingAtmosToFalse() {
        assertEquals(false, enumeration(null))
    }

    @Test fun enumeratedTrackReadsAtmosFalse() {
        assertEquals(false, enumeration("false"))
    }

    @Test fun enumeratedTrackKeepsSongAndIgnoresNonBooleanAtmos() {
        for (value in listOf("\"true\"", "1", "null", "{}", "[]")) {
            assertEquals(false, enumeration(value), value)
        }
    }
}
