package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.core.SearchTypoCases
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals

/** Typing mistakes, by the table the apps' own search runs ([SearchTypoCases]). */
class NameSearchTyposTest {
    private fun library(names: List<String>, block: suspend ApplicationTestBuilder.(ServerContext) -> Unit) = testApplication {
        val ctx = Fixtures.context(createTempDirectory("name-typos"))
        try {
            ctx.users.create("listener", "password", false)
            addArtists(ctx, names)
            application { dulcetModule(ctx) }
            block(ctx)
        } finally { ctx.close(); ctx.db.close() }
    }

    private fun addArtists(ctx: ServerContext, names: List<String>) = ctx.db.write {
        for (name in names) execute(
            "INSERT INTO artist(id,name,sort_name,name_order,album_count,song_count,search) VALUES(?,?,?,?,1,1,?)",
            "ar-$name", name, name.lowercase(), catalogSortKey(name), name.lowercase(),
        )
    }

    private suspend fun ApplicationTestBuilder.artists(query: String) =
        client.rest("search3", "listener", "password", "query" to query)["searchResult3"]!!.jsonObject["artist"]?.jsonArray.orEmpty()
            .map { it.jsonObject["name"]!!.jsonPrimitive.content }

    @Test fun `a mistyped name leads with the artist`() = library(SearchTypoCases.artists) {
        val wrong = SearchTypoCases.finds.mapNotNull { (typed, wanted) -> artists(typed).takeIf { it.firstOrNull() != wanted }?.let { "$typed: $it" } }
        assertEquals(emptyList(), wrong)
    }

    @Test fun `short and distant words find nothing`() = library(SearchTypoCases.artists) {
        assertEquals(emptyList(), SearchTypoCases.findsNothing.filter { artists(it).isNotEmpty() })
    }

    @Test fun `a name typed right brings no guesses with it`() = library(SearchTypoCases.artists) {
        assertEquals(SearchTypoCases.exact, SearchTypoCases.exact.map { (typed, _) -> typed to artists(typed) })
    }

    @Test fun `guesses follow real matches and stop at three`() = library(listOf("Queen", "Queens", "Queeen")) { ctx ->
        assertEquals(listOf("Queen", "Queens", "Queeen"), artists("queen"))
        addArtists(ctx, listOf("Queen Latifah"))
        assertEquals(listOf("Queen", "Queen Latifah", "Queens"), artists("queen"), "a name added later is known, and three matches need no guess")
    }

    @Test fun `a guess never shows what the listener may not see`() = library(listOf("Radiohead")) { ctx ->
        assertEquals(listOf("Radiohead"), artists("radiohaed"))
        ctx.db.write { execute("UPDATE artist SET album_count=0") }
        assertEquals(emptyList(), artists("radiohaed"))
        assertEquals(emptyList(), artists("radiohead"))
    }

    @Test fun `a song that is not here still finds its artist`() = library(listOf("Kid Cudi", "Kid Rock")) {
        assertEquals(listOf("Kid Cudi"), artists("kid cudi day n nite"))
        assertEquals(emptyList(), artists("kid day n nite"), "a piece of a name is nobody")
    }

    @Test fun `one letter finds the names that begin with it`() = library(listOf("Radiohead", "Rihanna", "Rod Wave", "Charli xcx")) {
        assertEquals(listOf("Radiohead", "Rihanna", "Rod Wave"), artists("r"))
    }
}
