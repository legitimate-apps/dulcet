package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.auth.User
import com.legitimateapps.dulcet.server.v1.*
import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import kotlin.io.path.createTempDirectory
import kotlin.test.*

/** Playlists in somebody's My Library: their own, those shared with them, and those they keep from the Server Library. */
class PlaylistLibraryTest {
    private val password = "playlist-library-password"

    private inner class Person(private val client: HttpClient, private val ctx: ServerContext, val user: User) {
        private val token = ctx.apiAuth.bootstrapPersonal(user, setOf("catalog:read", "user:read", "user:write", "user:delete"))
        private var clock: String? = null
        private var cursor = ""
        suspend fun rest(method: String, vararg params: Pair<String, String>) = client.rest(method, user.name, password, *params)
        suspend fun code(method: String, vararg params: Pair<String, String>) = rest(method, *params)["error"]?.jsonObject?.get("code")?.jsonPrimitive?.int
        suspend fun api(method: HttpMethod, path: String) = client.request("/dulcet/v1$path") { this.method = method; bearerAuth(token) }
        suspend fun get(path: String) = Json.parseToJsonElement(api(HttpMethod.Get, path).bodyAsText()).jsonObject
        /** What My Library > Playlists holds, as an app reads it. */
        suspend fun library() = rest("getPlaylists")["playlists"]!!.jsonObject["playlist"]?.jsonArray.orEmpty().map { it.jsonObject }
            .filter { it["dulcetInLibrary"] == JsonPrimitive(true) }.map { it["id"]!!.jsonPrimitive.content }.toSet()
        /** Kept from the Server Library, as Dulcet API lists it, with its count. */
        suspend fun kept(): List<String> {
            val page = get("/me/library?types=playlist")
            val ids = page["items"]!!.jsonArray.map { it.jsonObject["item"]!!.jsonObject["id"]!!.jsonPrimitive.content }
            assertEquals(ids.size, page["counts"]!!.jsonObject["playlist"]!!.jsonPrimitive.int)
            return ids
        }
        /** Whether the library clock moved since the last time. */
        suspend fun moved(): Boolean {
            val now = rest("getDulcetLibrary")["dulcetLibrary"]!!.jsonObject["changed"]?.jsonPrimitive?.content
            return (now != clock).also { clock = now }
        }
        /** The figure over the playlists this person can see. */
        suspend fun figure() = rest("getDulcetLibrary")["dulcetLibrary"]!!.jsonObject["playlistSet"]!!.jsonPrimitive.content
        suspend fun follow() { moved(); cursor = get("/sync/changes?start=now&types=itemState")["nextCursor"]!!.jsonPrimitive.content }
        /** The kept state the feed brought for [id], or "-" when it brought nothing. */
        suspend fun news(id: String): String {
            val answer = api(HttpMethod.Get, "/sync/changes?cursor=$cursor")
            if (answer.status.value == 410) { follow(); return "start over" }
            val page = Json.parseToJsonElement(answer.bodyAsText()).jsonObject
            cursor = page["nextCursor"]!!.jsonPrimitive.content
            val state = page["changes"]!!.jsonArray.map { it.jsonObject }.lastOrNull { it["id"] == JsonPrimitive(id) } ?: return "-"
            return if (state["resource"]!!.jsonObject["libraryAddedAt"] == JsonNull) "gone" else "kept"
        }
    }

    @Test fun aPlaylistIsInALibraryForAsLongAsItMayBe() = testApplication {
        val ctx = Fixtures.context(createTempDirectory("dulcet-playlist-library"))
        application { dulcetModule(ctx) }
        startApplication()
        val (maker, friend, stranger) = listOf("maker", "friend", "stranger").map { Person(client, ctx, ctx.users.create(it, password, false)) }
        val everyone = listOf(maker, friend, stranger)
        everyone.forEach { it.follow() }
        suspend fun moved() = everyone.map { it.moved() }
        fun sql(statement: String, vararg args: Any?) = ctx.db.write { execute(statement, *args) }
        fun name(id: String) = sql("INSERT INTO playlist_member(playlist_id,user_id,added,added_by) VALUES(?,?,1,?)", id, friend.user.id, maker.user.id)
        fun unname(id: String) = sql("DELETE FROM playlist_member WHERE playlist_id=? AND user_id=?", id, friend.user.id)
        fun public(id: String, value: Boolean) = sql("UPDATE playlist SET public=? WHERE id=?", value, id)

        val id = maker.rest("createPlaylist", "name" to "The one")["playlist"]!!.jsonObject["id"]!!.jsonPrimitive.content
        assertEquals(listOf(setOf(id), emptySet(), emptySet()), everyone.map { it.library() })
        assertEquals(listOf(true, false, false), moved(), "One's own")
        assertEquals(70, stranger.code("addToDulcetLibrary", "playlistId" to id))
        assertEquals(70, stranger.code("addToDulcetLibrary", "playlistId" to "nothing"))
        assertEquals(404, stranger.api(HttpMethod.Put, "/me/library/$id").status.value)
        // One's own is there already: nothing is kept, and nothing is taken away.
        for (method in listOf("addToDulcetLibrary", "removeFromDulcetLibrary")) assertNull(maker.code(method, "playlistId" to id))
        for (method in listOf(HttpMethod.Put, HttpMethod.Delete)) assertTrue(maker.api(method, "/me/library/$id").status.value in 200..204)
        assertEquals(setOf(id), maker.library()); assertEquals(emptyList(), maker.kept())
        assertEquals(listOf(false, false, false), moved())

        val unseen = everyone.map { it.figure() }
        public(id, true)
        assertEquals(listOf(false, false, false), moved(), "In the Server Library, in nobody's own yet")
        assertTrue(everyone.zip(unseen).all { (person, before) -> person.figure() != before }, "And everyone's list has news")
        assertEquals(listOf(setOf(id), emptySet(), emptySet()), everyone.map { it.library() })
        assertNull(friend.code("addToDulcetLibrary", "playlistId" to id))
        assertEquals(200, stranger.api(HttpMethod.Put, "/me/library/$id").status.value)
        assertEquals(listOf(false, true, true), moved(), "Kept over both protocols")
        assertEquals(List(3) { setOf(id) }, everyone.map { it.library() })
        assertEquals(listOf(emptyList(), listOf(id), listOf(id)), everyone.map { it.kept() })
        assertEquals(listOf("-", "kept", "kept"), everyone.map { it.news(id) })
        assertNull(friend.code("addToDulcetLibrary", "playlistId" to id))
        assertEquals(listOf(false, false, false), moved(), "Kept twice is kept once")
        assertEquals(listOf(id), friend.get("/search?q=one&types=playlist&scope=library")["playlists"]!!.jsonObject["items"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        // Apps that know only artists, albums and songs meet nothing else.
        val shown = friend.rest("getDulcetLibrary")["dulcetLibrary"]!!.jsonObject
        assertEquals(setOf("artistCount", "albumCount", "songCount", "shows", "changed", "server", "playlistSet"), shown.keys)
        assertEquals(0, friend.code("getDulcetLibrary", "type" to "playlist"))

        // Being named and let go while everyone sees it leaves a kept one kept.
        name(id); assertEquals(listOf(false, true, false), moved(), "Named")
        assertNull(friend.code("removeFromDulcetLibrary", "playlistId" to id)); assertEquals(setOf(id), friend.library())
        unname(id); assertEquals(listOf(false, true, false), moved(), "Let go")
        assertEquals(setOf(id), friend.library())

        // Taken back from everyone: whoever is named has it still, whoever only kept it has not.
        name(id); moved(); friend.news(id); stranger.news(id)
        public(id, false)
        assertEquals(listOf(false, false, true), moved())
        assertEquals(listOf(setOf(id), setOf(id), emptySet()), everyone.map { it.library() })
        assertEquals(emptyList(), stranger.kept())
        assertEquals("start over", stranger.news(id))
        assertEquals(JsonNull, ctx.apiUserData.itemState(id, Principal(stranger.user, "", null, API_SCOPES))["libraryAddedAt"])
        friend.news(id); unname(id)
        assertEquals(listOf(false, true, false), moved(), "Let go of a private one")
        assertEquals("gone", friend.news(id))
        assertEquals(listOf(emptySet(), emptyList<String>()), listOf(friend.library(), friend.kept()))
        // It does not come back by itself, and one that cannot be read any more can still be removed.
        public(id, true)
        assertEquals(listOf(emptySet(), emptySet()), listOf(friend, stranger).map { it.library() })
        moved()
        assertNull(stranger.code("removeFromDulcetLibrary", "playlistId" to "nothing"))
        assertEquals(204, stranger.api(HttpMethod.Delete, "/me/library/$id").status.value)

        assertNull(stranger.code("addToDulcetLibrary", "playlistId" to id)); name(id)
        everyone.forEach { it.follow() }
        assertNull(maker.code("deletePlaylist", "id" to id))
        assertEquals(listOf(true, true, true), moved(), "Deleted")
        assertEquals("gone", stranger.news(id))
        assertEquals(List(3) { emptySet() }, everyone.map { it.library() }); assertEquals(emptyList(), stranger.kept())
        assertEquals(0L, ctx.db.read { long("SELECT COUNT(*) FROM library_item") })
        // Somebody else's account that goes leaves nothing behind for them.
        val last = maker.rest("createPlaylist", "name" to "Another")["playlist"]!!.jsonObject["id"]!!.jsonPrimitive.content
        public(last, true); stranger.rest("addToDulcetLibrary", "playlistId" to last); name(last); everyone.forEach { it.moved() }
        ctx.apiUsers.remove(maker.user.id)
        assertEquals(listOf(true, true), listOf(friend, stranger).map { it.moved() })
        assertEquals(listOf(emptySet(), emptySet()), listOf(friend, stranger).map { it.library() })
        ctx.apiUsers.remove(stranger.user.id)
        assertEquals(10, friend.code("addToDulcetLibrary"))
        ctx.db.close()
    }
}
