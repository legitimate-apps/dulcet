package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.discover.DiscoverSettings
import com.legitimateapps.dulcet.server.v1.j
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class AtmosBoundaryTest {
    private val root = createTempDirectory("dulcet-mixes")
    private val music = root.resolve("music")
    private val folder = Files.createDirectory(root.resolve("mixes"))
    private val mix = folder.resolve("copy.flac")
    private val calls = root.resolve("calls")
    private val tags = mapOf("title" to "Night", "artist" to "Ada", "album" to "Blue")
    private val probe = root.resolve("probe").also {
        Files.writeString(it, """
            #!/bin/sh
            case "$*" in
              *copy.flac*) echo probe >> "$calls"
                "${Fixtures.ffprobe}" "$@" | sed 's/"codec_name": "flac",/& "profile": "Dolby Atmos",/' ;;
              *) exec "${Fixtures.ffprobe}" "$@" ;;
            esac
        """.trimIndent() + "\n")
        it.toFile().setExecutable(true)
    }
    private val ctx = ServerContext(
        Config(music, Files.createDirectory(root.resolve("data")), 0, "127.0.0.1", Fixtures.ffmpeg, probe.toString(), null,
            scanOnStart = false, discover = DiscoverSettings(enabled = false), atmosFolder = folder),
        Db.temporary(), null,
    )
    private val user = ctx.users.create("reader", "reader-password", false)
    private val id = run {
        Fixtures.track(music.resolve("song.flac"), tags = tags)
        ctx.scanner.scan()
        ctx.db.read { string("SELECT id FROM track")!! }
    }

    private fun addCopy() {
        Fixtures.track(mix, tags = tags)
        ctx.scanner.scan(force = false)
        assertEquals(1L, ctx.db.read { long("SELECT COUNT(*) FROM atmos_copy") })
    }

    @Test fun hiddenSongAlsoHidesItsCopy() = testApplication {
        addCopy()
        ctx.db.write {
            execute("INSERT INTO music_folder VALUES(2,'Hidden','hidden')")
            execute("UPDATE track SET folder_id=2")
        }
        ctx.apiUsers.update(user.id, j("sourceIds" to listOf("1")))
        application { dulcetModule(ctx) }
        val response = client.rest("stream", user.name, "reader-password", "id" to id, "rendition" to "atmos")
        assertEquals(70, response["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
    }

    @Test fun escapingLinkIsRejectedAtPlaybackAndOnRescan() = testApplication {
        addCopy()
        Files.createSymbolicLink(mix, Files.move(mix, root.resolve("outside.flac")))
        application { dulcetModule(ctx) }
        val response = client.rest("stream", user.name, "reader-password", "id" to id, "rendition" to "atmos")
        assertEquals(70, response["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        ctx.scanner.scan()
        assertEquals(0L, ctx.db.read { long("SELECT COUNT(*) FROM atmos_copy") })
    }

    @Test fun unchangedMixIsProbedOnceAndOnlyChangesAdvanceSync() = testApplication {
        val token = ctx.apiAuth.bootstrapPersonal(user, setOf("catalog:read"))
        application { dulcetModule(ctx) }
        suspend fun audio() = Json.parseToJsonElement(client.get("/dulcet/v1/tracks/$id") {
            bearerAuth(token)
        }.bodyAsText()).jsonObject["audio"]!!.jsonObject
        fun change() = ctx.db.read { long("SELECT MAX(seq) FROM api_journal WHERE type='track' AND id=? AND op='upsert'", id) }
        val before = change()
        addCopy()
        val added = change()
        assertTrue(added > before)
        assertEquals(JsonPrimitive(true), audio()["atmos"])
        ctx.scanner.scan()
        ctx.scanner.scan(force = false)
        assertEquals(listOf("probe"), Files.readAllLines(calls))
        assertEquals(added, change(), "a scan that finds nothing new is not news")
        Files.delete(mix)
        ctx.scanner.scan(force = false)
        assertNull(audio()["atmos"])
        assertTrue(change() > added)
    }
}
