package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.db.Db
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class LyricsSafetyTest {
    private val ctx = Fixtures.context(createTempDirectory())
    private val root = ctx.config.musicFolder
    private val file = root.resolve("rain.lrc")
    private fun seed(text: String = "hidden copper") {
        Fixtures.track(root.resolve("rain.mp3"))
        Files.writeString(file, text)
        ctx.scanner.scan()
        repeat(500) {
            if (ctx.db.read { long("SELECT count(*) FROM lyric_source") } > 0) return
            Thread.sleep(10)
        }
        fail("Worker never reached song")
    }

    @AfterTest fun close() = ctx.close()

    @Test fun movedIdCannotInheritPrivateWords() {
        seed()
        ctx.db.write {
            execute("INSERT INTO music_folder(id,name,path) VALUES(2,'Other','/other')")
            execute("UPDATE track SET folder_id=2, lyrics_sidecar=NULL, embedded_lyrics=NULL")
        }
        assertTrue(ctx.lyricsSearch.find("hidden copper", 1, 0, "t.folder_id=2").isEmpty())
        assertTrue(ctx.lyricsSearch.find("hidden coppar", 1, 0, "t.folder_id=2").isEmpty())
    }

    @Test fun authorizedDestinationSeesOnlyItsCurrentLyrics() = testApplication {
        val reader = ctx.users.create("reader", "password", false)
        seed()
        ctx.lyricsSearch.awaitIdle()
        ctx.db.write {
            execute("INSERT INTO music_folder(id,name,path) VALUES(2,'Other','/other')")
            execute("INSERT OR REPLACE INTO api_user_access(user_id,source_ids) VALUES(?,?)", reader.id, """["2"]""")
        }
        suspend fun songs(query: String) = client.rest("searchDulcetLyrics", "reader", "password",
            "query" to query, "count" to "1").getValue("dulcetLyricsSearch").jsonObject.getValue("song").jsonArray
        application { dulcetModule(ctx) }
        assertTrue(songs("hidden copper").isEmpty())
        ctx.db.write { execute("UPDATE track SET folder_id=2, lyrics_sidecar=NULL, embedded_lyrics=?",
            """{"eng":"visible amber"}""") }
        assertTrue(songs("hidden copper").isEmpty())
        ctx.lyricsSearch.request()
        ctx.lyricsSearch.awaitIdle()
        assertEquals("visible amber", songs("visible amber").single().jsonObject["line"]!!.jsonPrimitive.content)
    }

    @Test fun sourceChangesRetireTextBeforeTheNextWalk() {
        seed()
        ctx.lyricsSearch.awaitIdle()
        ctx.db.write { execute("UPDATE track SET lyrics_sidecar=NULL, embedded_lyrics=?", """{"eng":"public sunset"}""") }
        assertTrue(ctx.lyricsSearch.find("hidden copper", 1, 0, "1").isEmpty())
        ctx.lyricsSearch.request()
        ctx.lyricsSearch.awaitIdle()
        assertEquals("public sunset", ctx.lyricsSearch.find("public sunset", 1, 0, "1").values.single())
        ctx.db.write { execute("DELETE FROM track") }
        assertEquals(0L, ctx.db.read { long("SELECT count(*) FROM lyric_index") })
    }

    @Test fun samePathEditRetiresOldText() {
        seed()
        Files.writeString(file, "new amber valley")
        assertTrue(ctx.lyricsSearch.find("hidden copper", 1, 0, "1").isEmpty())
    }

    @Test fun repeatedTimestampsCannotMultiplyIndexedBytes() {
        seed("[00:01]".repeat(500) + "wave ".repeat(800))
        assertTrue(ctx.db.read { long("SELECT length(lines) FROM lyric_index") } in 1..65536)
    }

    @Test fun oversizedSidecarIsRejected() {
        seed("giant wave ".repeat(30000))
        assertEquals(0L, ctx.db.read { long("SELECT count(*) FROM lyric_index") })
        assertTrue(ctx.lyrics.forTrack(ctx.db.read { string("SELECT id FROM track LIMIT 1")!! })!!.isEmpty())
    }

    private fun observe(action: (String) -> Unit) {
        ctx.db.workObserver = object : Db.WorkObserver {
            override fun transaction(write: Boolean) {}
            override fun statement(sql: String) = action(sql)
        }
    }

    @Test fun unchangedWakeDuringWalkDoesNotRestartBeforePublication() {
        var walks = 0
        var firstWrite = 0
        observe {
            if ("t.lyrics_sidecar" in it && "LEFT JOIN lyric_source" in it && ++walks == 1) ctx.lyricsSearch.request()
            if ("INSERT INTO lyric_source" in it && firstWrite == 0) firstWrite = walks
        }
        seed()
        assertEquals(1, firstWrite)
    }

    @Test fun impossiblePageDoesNoMatching() {
        var statements = 0
        observe { if ("lyric_index(" in it) statements++ }
        ctx.lyricsSearch.find("little light", 1, Int.MAX_VALUE, "1")
        ctx.lyricsSearch.find("little light", 101, 0, "1")
        assertEquals(0, statements)
    }

    @Test fun acceptedDeepPageDoesNotRepeatTheTierToCountIt() {
        seed()
        ctx.lyricsSearch.awaitIdle()
        var queries = 0
        observe { if ("lyric_index(" in it) queries++ }
        assertTrue(ctx.lyricsSearch.find("copper", 100, 500, "1").isEmpty())
        assertEquals(1, queries)
    }

    @Test fun rawLimitPrecedesFolding() {
        seed()
        assertTrue(ctx.lyricsSearch.find("hidden copper" + "!".repeat(4096), 1, 0, "1").isEmpty())
    }

    @Test fun oversizedFormIsRejectedBeforeAuthentication() = testApplication {
        application { dulcetModule(ctx) }
        val result = client.post("/rest/searchDulcetLyrics.view") {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("query=" + "a".repeat(65536))
        }
        assertEquals(HttpStatusCode.PayloadTooLarge, result.status)
    }

    @Test fun standaloneScanFinishesBeforeExit() {
        val data = createTempDirectory()
        Fixtures.track(root.resolve("rain.mp3"))
        Files.writeString(file, "rainy evening")
        repeat(40) {
            Files.copy(root.resolve("rain.mp3"), root.resolve("sky$it.mp3"))
            Files.writeString(root.resolve("sky$it.lrc"), "evening rain ".repeat(300))
        }
        main(arrayOf("scan", "--music=$root", "--data=$data", "--ffprobe=${Fixtures.ffprobe}",
            "--lrclib=off", "--discover=off", "--wishlist=off"))
        Db.open(data.resolve("dulcet.db")).use { db ->
            assertEquals(41L, db.read { long("SELECT count(*) FROM lyric_index") })
        }
    }
}
