package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.media.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.*
import java.nio.file.Files
import kotlin.test.*

class LoudnessTest {
    @Test fun referenceAndAlbumGate() {
        assertEquals(-6.0, replayGain(-12.0))
        // Equal numbers of blocks at -10 and -20 average to -12.6 LUFS. The quiet tail is gated out.
        assertEquals(-5.4, albumGain(mapOf(-100 to 10, -200 to 10, -600 to 10)), 0.06)
    }

    @Test fun belowGateNeverBoosts() {
        assertEquals(0.0, replayGain(-70.0))
        assertEquals(0.0, albumGain(emptyMap()))
    }

    @Test fun addingAndRemovingMembersInvalidatesOnlyTheAlbum() {
        Fixtures.context(Files.createTempDirectory("album")).use { ctx ->
            val tags = mapOf("album" to "Record", "artist" to "Band")
            val second = ctx.config.musicFolder.resolve("b.flac")
            val pass = Loudness(ctx.db, ctx.config)
            fun completed() = ctx.db.read { long("SELECT count(measured_album_gain) FROM track") }
            Fixtures.track(ctx.config.musicFolder.resolve("a.flac"), tags = tags)
            ctx.scanner.scan()
            assertEquals(1, pass.runPass())
            Fixtures.track(second, tags = tags)
            ctx.scanner.scan()
            assertEquals(0L, completed())
            assertEquals(1, pass.runPass())
            assertEquals(2L, completed())
            Files.delete(second)
            ctx.scanner.scan()
            assertEquals(0L, completed())
            assertEquals(0, pass.runPass())
            assertEquals(1L, completed())
        }
    }

    @Test fun resumeReplaceAndServe() = testApplication {
        val ctx = Fixtures.context(Files.createTempDirectory("loudness"))
        val user = ctx.users.create("reader", "password", false)
        val token = ctx.apiAuth.bootstrapPersonal(user, setOf("catalog:read"))
        application { dulcetModule(ctx) }
        val file = ctx.config.musicFolder.resolve("a.flac")
        val tags = mapOf("album" to "Record", "artist" to "Band", "title" to "Song")
        Fixtures.track(file, tags = tags + ("replaygain_track_gain" to "-7 dB"))
        ctx.scanner.scan()
        fun pass() = Loudness(ctx.db, ctx.config).runPass()
        assertEquals(1, pass())
        assertEquals(0, pass())
        suspend fun checkSong(expected: Double) {
            val id = ctx.db.read { string("SELECT id FROM track")!! }
            val rest = client.rest("getSong", "reader", "password", "id" to id)["song"]!!.jsonObject["replayGain"]!!.jsonObject
            val v1 = Json.parseToJsonElement(client.get("/dulcet/v1/tracks/$id") { bearerAuth(token) }.bodyAsText()).jsonObject["loudness"]!!.jsonObject
            assertEquals(expected, rest.getValue("trackGain").jsonPrimitive.double, 0.1)
            assertEquals(3.8, rest.getValue("albumGain").jsonPrimitive.double, 0.1)
            assertEquals(0.125, rest.getValue("trackPeak").jsonPrimitive.double, 0.002)
            for (key in listOf("trackGain", "albumGain", "trackPeak", "albumPeak"))
                assertEquals(rest.getValue(key), v1.getValue(if (key.endsWith("Gain")) key + "Db" else key))
        }
        checkSong(-7.0)
        Fixtures.track(file, seconds = 2.0, tags = tags)
        ctx.scanner.scan()
        assertEquals(1, pass())
        checkSong(3.8)
    }
}
