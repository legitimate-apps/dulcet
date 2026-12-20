package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.lyrics.LyricsSearch
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class LyricsSearchTest {
    @Test fun advertised() = testApplication {
        val ctx = Fixtures.context(createTempDirectory())
        application { dulcetModule(ctx) }
        val extensions = client.rest("getOpenSubsonicExtensions", "a", "b").getValue("openSubsonicExtensions")
        val search = extensions.jsonArray.single { it.jsonObject["name"] == JsonPrimitive("dulcetLyricsSearch") }
        assertEquals(JsonArray(listOf(JsonPrimitive(1))), search.jsonObject["versions"])
    }

    @Test fun embeddedAndSidecarShareOneResultWithoutRemoteLookup() = testApplication {
        FakeLrcLib().use { fake ->
            val ctx = Fixtures.context(createTempDirectory(), com.legitimateapps.dulcet.server.lyrics.LrcLibProvider(fake.url, USER_AGENT))
            ctx.users.create("reader", "password", false)
            val root = ctx.config.musicFolder
            Fixtures.track(root.resolve("shore.mp3"), tags = mapOf("lyrics" to "silver oars by the island"))
            Files.writeString(root.resolve("shore.txt"), "silver oars by the tower")
            ctx.scanner.scan()
            application { dulcetModule(ctx) }
            suspend fun result(q: String) = client.rest("searchDulcetLyrics", "reader", "password", "query" to q)
                .getValue("dulcetLyricsSearch").jsonObject.getValue("song").jsonArray
            kotlinx.coroutines.withTimeout(5000) {
                while (result("silver oars").isEmpty()) kotlinx.coroutines.delay(20)
            }
            assertEquals("silver oars by the tower", result("silver oars").single().jsonObject["line"]!!.jsonPrimitive.content)
            assertEquals("silver oars by the island", result("the island").single().jsonObject["line"]!!.jsonPrimitive.content)
            assertTrue(fake.requests.isEmpty())
        }
    }

    @Test fun unreadableTextDoesNotMarkTheSidecarCurrent() {
        val ctx = Fixtures.context(createTempDirectory())
        val root = ctx.config.musicFolder
        Fixtures.track(root.resolve("storm.mp3"), tags = mapOf("lyrics" to "amber thunder"))
        Files.write(root.resolve("storm.lrc"), byteArrayOf(0xc3.toByte()))
        ctx.scanner.scan()
        kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeout(5000) {
                while (ctx.db.read { long("SELECT count(*) FROM lyric_index") } == 0L) kotlinx.coroutines.delay(20)
            }
        }
        assertEquals("", ctx.db.read { string("SELECT stamp FROM lyric_source") })
        assertEquals("amber thunder", ctx.db.read { string("SELECT lines FROM lyric_index") })
        ctx.close()
    }

    @Test fun linesRankingAccessAndRescans() = testApplication {
        val ctx = Fixtures.context(createTempDirectory())
        val user = ctx.users.create("reader", "password", false)
        val root = ctx.config.musicFolder
        val lines = listOf("Café, lantern!", "cafe lanterm rising", "caff lanterm falling")
        lines.forEachIndexed { i, line ->
            Fixtures.track(root.resolve("$i.mp3"), tags = mapOf("title" to "Light$i"))
            Files.writeString(root.resolve("$i.lrc"), "[ar:Ghost]\n[00:01]wind\n[00:03.25]$line")
        }
        ctx.scanner.scan(force = false)
        application { dulcetModule(ctx) }
        suspend fun find(q: String): List<JsonObject> {
            val reply = client.rest("searchDulcetLyrics", "reader", "password", "query" to q)
            return reply.getValue("dulcetLyricsSearch").jsonObject["song"]?.jsonArray.orEmpty().map { it.jsonObject }
        }
        suspend fun awaitLines(q: String, expected: List<String>) {
            kotlinx.coroutines.withTimeout(5000) {
                while (find(q).map { it.getValue("line").jsonPrimitive.content } != expected) kotlinx.coroutines.delay(20)
            }
        }
        awaitLines("CAFE lantern", lines)
        val page = client.rest("searchDulcetLyrics", "reader", "password",
            "query" to "cafe lantern", "offset" to "1", "count" to "1")
        assertEquals("Light1", page.getValue("dulcetLyricsSearch").jsonObject.getValue("song")
            .jsonArray.single().jsonObject.getValue("title").jsonPrimitive.content)
        assertEquals("Light0", find("cafe lantorn").first()["title"]!!.jsonPrimitive.content)
        assertTrue(find("caff lantorn").any { it["title"]!!.jsonPrimitive.content == "Light0" })
        assertTrue(find("ghost 03").isEmpty())
        assertTrue(find("03 25").isEmpty())
        assertTrue(find("OR * ( )").isEmpty())
        ctx.db.write { execute("INSERT OR REPLACE INTO api_user_access(user_id,source_ids) VALUES(?,'[]')", user.id) }
        assertTrue(find("cafe lantern").isEmpty())
        ctx.db.write { execute("DELETE FROM api_user_access WHERE user_id=?", user.id) }
        val file = root.resolve("0.lrc")
        Files.writeString(file, "silver harbor")
        ctx.scanner.scan(force = false)
        awaitLines("silver harbor", listOf("silver harbor"))
        awaitLines("cafe lantern", lines.drop(1))
        Files.delete(file)
        ctx.scanner.scan(force = false)
        awaitLines("silver harbor", emptyList())
        Files.delete(root.resolve("1.mp3"))
        ctx.scanner.scan(force = false)
        awaitLines("cafe lantern", lines.takeLast(1))
        ctx.close()
    }

    private fun withSongs(vararg lines: String, check: (LyricsSearch) -> Unit) {
        val ctx = Fixtures.context(createTempDirectory())
        try {
            lines.forEachIndexed { i, line ->
                Fixtures.track(ctx.config.musicFolder.resolve("$i.mp3"), tags = mapOf("lyrics" to line))
            }
            ctx.scanner.scan()
            ctx.lyricsSearch.request()
            ctx.lyricsSearch.awaitIdle()
            check(ctx.lyricsSearch)
        } finally {
            ctx.close()
        }
    }

    @Test fun orderedLineWinsEvenWhenDecoyHasAllTerms() {
        val target = "can we carry the moon to it"
        withSongs("it moon the carry we can to ti carrx slowly", "can we carry the moon far away", target) { search ->
            for (q in listOf("can we carry the moon to ti", "can we carry the moon to i",
                "can we carrx the moon to it", "can we carrry the moon to it",
                "can we carry moon to it", "can we slowly carry the moon to it")) {
                assertEquals(target, search.find(q, 1, 0, "1").values.firstOrNull(), q)
            }
        }
    }

    @Test fun scatteredAndReversedWordsAreNotLines() {
        withSongs("near sky the by walk we", "we walk away into a maze by the sky") { search ->
            assertTrue(search.find("we walk by the sky", 5, 0, "1").isEmpty())
        }
    }

    @Test fun excerptIncludesBothSidesOfBreakAndClipsProse() {
        withSongs("before ".repeat(80) + "Brass, bells\nacross water" + " after".repeat(80)) { search ->
            val line = search.find("brass bells across water", 1, 0, "1").values.single()
            assertContains(line, "Brass, bells across water")
            assertTrue(line.length <= 105 && line.startsWith("…") && line.endsWith("…"))
        }
    }

    @Test fun pagesAreSlicesOfOneRanking() {
        withSongs("blue pond under glass", "blue ponds under glass", "blue pond under clear glass",
            "blue pond under glass tonight") { search ->
            val q = "blue pond under glass"
            val all = search.find(q, 10, 0, "1").keys.toList()
            assertEquals(4, all.size)
            assertEquals(all, all.indices.flatMap { search.find(q, 1, it, "1").keys })
            assertTrue(search.find(q, 1, all.size, "1").isEmpty())
        }
    }

    @Test fun repeatedPhrasesBreakTiesOnlyWithinTheSameQuality() {
        withSongs("one cold sail at noon", "one cold sail at dawn\none cold sail at dusk",
            "one cold sails at sea\none cold sails at sea\none cold sails at sea") { search ->
            assertEquals("one cold sail at dawn", search.find("one cold sail at", 1, 0, "1").values.single())
        }
    }

    @Test fun fuzzyPagesReachTheLastAllowedOffset() {
        val ctx = Fixtures.context(createTempDirectory())
        try {
            ctx.db.write {
                execute("""WITH RECURSIVE copies(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM copies WHERE i<601)
                    INSERT INTO track(id,path,folder_id,parent_dir,mtime,size,title,album,album_id,artist,artist_id,
                        album_artist,album_artist_id,duration,bitrate,suffix,content_type,created,updated,search,embedded_lyrics)
                    SELECT i,i||'.mp3',1,'',1,1,'Song','Album','a','Singer','s','Singer','s',1,1,'mp3','audio/mpeg',1,1,'song',
                        '{"eng":"twelve clouds sail away"}' FROM copies""")
            }
            ctx.lyricsSearch.request()
            ctx.lyricsSearch.awaitIdle()
            fun page(offset: Int) = ctx.lyricsSearch.find("twelve clouds sail awya", 100, offset, "1").keys.toList()
            val pages = (0..500 step 100).map(::page)
            assertEquals(600, pages.flatten().distinct().size)
            assertEquals(pages.last(), page(500))

            // Every earlier row matches the first three words. Only the
            // final row has the whole phrase with a one-letter difference.
            ctx.db.write {
                execute("""UPDATE track SET embedded_lyrics='{"eng":"twelxe clouds sail sky"}' WHERE id='1'""")
            }
            ctx.lyricsSearch.request()
            ctx.lyricsSearch.awaitIdle()
            assertEquals("1", ctx.lyricsSearch.find("twelve clouds sail sky", 1, 0, "1").keys.single())
        } finally {
            ctx.close()
        }
    }

    @Test fun exactThreeLinePassageOutranksOneLineApproximation() {
        val passage = "Lanterns drift\nunder quiet bridges\nbefore dawn"
        val joined = passage.replace('\n', ' ')
        withSongs("Lanterns drift under bridges before dawn", passage) { search ->
            assertEquals(joined, search.find(joined, 1, 0, "1").values.single())
            assertEquals(joined, search.find("lanterns drift under quiet bridges before dwan",
                1, 0, "1").values.single())
        }
    }

    @Test fun oneWordPerLineAllowsOnlyOneGap() {
        withSongs("shells\nand\nsalt\nbeneath\nour\nblue\nboat") { search ->
            val expected = "shells and salt beneath our blue boat"
            for (query in listOf(expected, "shells salt beneath our blue boat", "shells and salt beneath our old blue boat")) {
                assertEquals(expected, search.find(query, 1, 0, "1").values.single())
            }
            assertTrue(search.find("shells salt beneath blue boat", 1, 0, "1").isEmpty())
        }
    }
}
