package com.legitimateapps.dulcet.server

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
        val lines = listOf("Café, lantern!", "lantern near cafe", "cafe " + "over ".repeat(20) + "lantern")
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
        assertEquals("Light0", find("caff lantorn").first()["title"]!!.jsonPrimitive.content)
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
}
