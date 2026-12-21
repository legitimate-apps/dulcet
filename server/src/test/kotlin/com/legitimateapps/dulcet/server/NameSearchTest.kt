package com.legitimateapps.dulcet.server

import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class NameSearchTest {
    @Test fun spellingVariantsAcrossKinds() = testApplication {
        val ctx = Fixtures.context(createTempDirectory("name-search"))
        ctx.users.create("listener", "listener-password", false)
        val name = "Véo’s R'ay & Z.T."
        for ((i, title) in listOf(name, "Zet/Quo", "Vex-729", "!!!", "P!zo K\$o D´or").withIndex()) {
            Fixtures.track(ctx.config.musicFolder.resolve("$i/song.flac"),
                tags = mapOf("title" to title, "album" to title, "artist" to title))
        }
        ctx.scanner.scan()
        application { dulcetModule(ctx) }
        for ((query, expected) in listOf(name to name, "Veos Ray & Z.T." to name,
            "Veo's R'ay & Z.T." to name, "Veo’s R’ay & Z.T." to name, "veos ray and zt" to name,
            "zetquo" to "Zet/Quo", "vex729" to "Vex-729", "!!!" to "!!!", "pizo kso dor" to "P!zo K\$o D´or")) {
            val result = client.rest("search3", "listener", "listener-password", "query" to query)["searchResult3"]!!.jsonObject
            for (kind in listOf("song", "album", "artist")) {
                val field = if (kind == "song") "title" else "name"
                assertTrue(result[kind]?.jsonArray?.any { it.jsonObject[field]?.jsonPrimitive?.content == expected } == true,
                    "$kind for $query")
            }
        }
        ctx.db.write { execute("UPDATE track SET title = 'Xy’lo' WHERE title = '!!!'") }
        val renamed = client.rest("search3", "listener", "listener-password", "query" to "xylo")
        assertEquals("Xy’lo", renamed["searchResult3"]!!.jsonObject["song"]!!.jsonArray.single().jsonObject["title"]!!.jsonPrimitive.content)
        ctx.db.close()
    }
}
