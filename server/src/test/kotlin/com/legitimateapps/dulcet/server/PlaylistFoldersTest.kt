package com.legitimateapps.dulcet.server

import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import kotlin.io.path.createTempDirectory
import kotlin.test.*

/** That nobody sees or moves somebody else's folders, and that no change of one loses a playlist or another folder. */
class PlaylistFoldersTest {
    private val password = "playlist-folders-password"

    @Test fun foldersAreOnePersonsAndLoseNothing() = testApplication {
        val ctx = Fixtures.context(createTempDirectory("dulcet-playlist-folders"))
        application { dulcetModule(ctx) }
        startApplication()
        val (robin, sam, boss) = listOf("robin" to false, "sam" to false, "boss" to true).map { (name, admin) -> ctx.users.create(name, password, admin) }
        suspend fun rest(who: String, method: String, vararg params: Pair<String, String>) = client.rest(method, who, password, *params)
        /** `ok`, or the error with its reason. */
        suspend fun told(who: String, method: String, vararg params: Pair<String, String>) =
            rest(who, method, *params)["error"]?.jsonObject?.let { "${it["code"]} ${it["reason"]?.jsonPrimitive?.content ?: ""}".trim() } ?: "ok"
        suspend fun made(who: String, name: String) = rest(who, "createPlaylist", "name" to name)["playlist"]!!.jsonObject["id"]!!.jsonPrimitive.content
        /** What getPlaylists says: each folder with where it is, then each playlist with where it is. */
        suspend fun seen(who: String): String {
            val answer = rest(who, "getPlaylists")["playlists"]!!.jsonObject
            fun JsonObject.text(name: String) = this[name]?.jsonPrimitive?.content
            return answer["dulcetFolders"]!!.jsonArray.map { it.jsonObject }.joinToString { "${it.text("name")}<${it.text("parent") ?: ""}" } + " | " +
                answer["playlist"]?.jsonArray.orEmpty().map { it.jsonObject }.joinToString { "${it.text("name")}<${it.text("dulcetFolder") ?: ""}" }
        }
        suspend fun set(who: String) = rest(who, "getDulcetLibrary", "size" to "1")["dulcetLibrary"]!!.jsonObject["playlistSet"]!!.jsonPrimitive.content
        val runs = made("robin", "Runs"); val shared = made("robin", "Ours"); val public = made("robin", "Public")
        ctx.db.write { execute("UPDATE playlist SET public=1 WHERE id=?", public); execute("INSERT INTO playlist_member(playlist_id,user_id,added,added_by) VALUES(?,?,1,?)", shared, sam.id, robin.id) }
        val before = listOf("robin", "sam", "boss").map { set(it) }

        assertEquals("ok", told("robin", "createDulcetPlaylistFolder", "id" to "f1", "name" to " Sport "))
        assertEquals("ok", told("robin", "createDulcetPlaylistFolder", "id" to "f2", "name" to "Running", "parent" to "f1"))
        assertEquals("ok", told("robin", "createDulcetPlaylistFolder", "id" to "f2", "name" to "Sent again", "parent" to "f1"), "The answer was lost, and nothing changes")
        assertEquals("ok", told("robin", "createDulcetPlaylistFolder", "id" to "f3", "name" to "Slow", "parent" to "f2"))
        assertEquals("ok", told("robin", "moveDulcetPlaylists", "folder" to "f2", "playlistId" to runs, "playlistId" to shared, "playlistId" to "nobodys"))
        assertEquals("Running<f1, Slow<f2, Sport< | Ours<f2, Public<, Runs<f2", seen("robin"))

        // Somebody else, an administrator included, finds nothing of it, and can only sort what is in their own library.
        assertEquals(" | Ours<, Public<", seen("sam"))
        assertEquals(" | Public<", seen("boss"))
        assertEquals(before[0] != set("robin"), true)
        assertEquals(before.drop(1), listOf(set("sam"), set("boss")), "Nobody else is told to read again")
        for (who in listOf("sam", "boss")) {
            assertEquals(listOf("70", "70", "ok"), listOf(told(who, "updateDulcetPlaylistFolder", "id" to "f1", "name" to "Mine"), told(who, "moveDulcetPlaylists", "folder" to "f1", "playlistId" to shared), told(who, "deleteDulcetPlaylistFolder", "id" to "f1")).map { it.substringBefore(' ') })
        }
        assertEquals("ok", told("sam", "createDulcetPlaylistFolder", "id" to "f1", "name" to "Sam's"))
        assertEquals("ok", told("sam", "moveDulcetPlaylists", "folder" to "f1", "playlistId" to shared, "playlistId" to public, "playlistId" to runs))
        assertEquals("Sam's< | Ours<f1, Public<", seen("sam"), "Public is not in Sam's library")
        assertEquals("Running<f1, Slow<f2, Sport< | Ours<f2, Public<, Runs<f2", seen("robin"))

        // One that Sam left, or no longer keeps, is out of its folder when it comes back.
        fun member(sql: String, vararg args: Any?) = ctx.db.write { execute(sql, *args) }
        member("DELETE FROM playlist_member WHERE playlist_id=? AND user_id=?", shared, sam.id)
        member("INSERT INTO playlist_member(playlist_id,user_id,added,added_by) VALUES(?,?,2,?)", shared, sam.id, robin.id)
        repeat(2) { again ->
            member("INSERT INTO library_item(user_id,item_type,item_id,added) VALUES(?,'playlist',?,1)", sam.id, public)
            assertEquals("Sam's< | Ours<, Public<", seen("sam"))
            if (again == 0) { assertEquals("ok", told("sam", "moveDulcetPlaylists", "folder" to "f1", "playlistId" to public)); assertEquals("Sam's< | Ours<, Public<f1", seen("sam")) }
            member("DELETE FROM library_item WHERE user_id=? AND item_id=?", sam.id, public)
        }

        // No circles, also when each move was fine on the device that made it.
        for (into in listOf("f1", "f2", "f3")) assertEquals("0 conflict", told("robin", "updateDulcetPlaylistFolder", "id" to "f1", "parent" to into))
        assertEquals("70", told("robin", "updateDulcetPlaylistFolder", "id" to "f1", "parent" to "gone").substringBefore(' '))

        // What is in a deleted folder moves up, from the top of it as well.
        assertEquals("ok", told("robin", "deleteDulcetPlaylistFolder", "id" to "f2"))
        assertEquals("Slow<f1, Sport< | Ours<f1, Public<, Runs<f1", seen("robin"))
        assertEquals("ok", told("robin", "createDulcetPlaylistFolder", "id" to "f4", "name" to "Late", "parent" to "f2"), "Made without a connection in a folder that is gone by now")
        assertEquals("ok", told("robin", "deleteDulcetPlaylistFolder", "id" to "f1"))
        assertEquals("ok", told("robin", "deleteDulcetPlaylistFolder", "id" to "f1"), "Sent twice")
        assertEquals("Late<, Slow< | Ours<, Public<, Runs<", seen("robin"))

        // The same over Dulcet API, where a playlist that isn't theirs is an error.
        val token = ctx.apiAuth.bootstrapPersonal(robin, setOf("user:read", "user:write", "user:delete"))
        suspend fun api(method: HttpMethod, path: String, body: JsonObject? = null) = client.request("/dulcet/v1/me/playlist-folders$path") {
            this.method = method; bearerAuth(token); if (body != null) { contentType(ContentType.Application.Json); setBody(body.toString()) }
        }
        val folder = Json.parseToJsonElement(api(HttpMethod.Post, "", buildJsonObject { put("name", "Api"); put("parentId", "f3") }).bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content
        assertEquals(listOf(204, 404, 409, 404), listOf(api(HttpMethod.Put, "/$folder/playlists/$runs"), api(HttpMethod.Put, "/$folder/playlists/nobodys"),
            api(HttpMethod.Patch, "/f3", buildJsonObject { put("parentId", folder) }), api(HttpMethod.Post, "", buildJsonObject { put("name", "Api"); put("parentId", "gone") })).map { it.status.value })
        assertEquals("Api<f3, Late<, Slow< | Ours<, Public<, Runs<$folder", seen("robin"))
        assertEquals(200, api(HttpMethod.Patch, "/$folder", buildJsonObject { put("parentId", JsonNull) }).status.value)
        assertEquals(204, api(HttpMethod.Delete, "/$folder/playlists/$runs").status.value)
        assertEquals("Api<, Late<, Slow< | Ours<, Public<, Runs<", seen("robin"))

        // Folders in folders must not keep an account from being deleted.
        assertEquals("ok", told("robin", "updateDulcetPlaylistFolder", "id" to "f3", "parent" to folder))
        ctx.db.write { execute("DELETE FROM user WHERE id=?", robin.id) }
        assertEquals(1, ctx.playlistFolders.list(sam.id).size)
        assertEquals(0, ctx.playlistFolders.list(robin.id).size)
        ctx.db.close()
    }
}
