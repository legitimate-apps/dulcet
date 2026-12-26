package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.auth.User
import com.legitimateapps.dulcet.server.v1.*
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import kotlin.io.path.createTempDirectory
import kotlin.test.*

/** Each song of a playlist keeps the person who added it, whichever protocol the list is changed over. */
class PlaylistAddedByTest {
    private val password = "playlist-added-password"

    @Test fun aSongKeepsThePersonWhoAddedIt() = testApplication {
        val ctx = Fixtures.context(createTempDirectory("dulcet-playlist-added"))
        application { dulcetModule(ctx) }
        startApplication()
        val (maker, member, stranger) = listOf("maker", "member", "stranger").map { ctx.users.create(it, password, false) }
        val admin = ctx.users.create("another-admin", password, true)
        ctx.db.write {
            for (id in listOf("one", "two", "three", "four")) execute("""INSERT INTO track(id,path,folder_id,parent_dir,mtime,size,title,album,album_id,artist,artist_id,album_artist,album_artist_id,duration,bitrate,suffix,content_type,created,updated,search)
                VALUES('$id','$id.flac',1,'',0,100,'Song','Album','album','Artist','artist','Artist','artist',300,100000,'flac','audio/flac',1,1,'song')""")
            execute("INSERT INTO api_profile(user_id,display_name) VALUES(?,'The Maker') ON CONFLICT(user_id) DO UPDATE SET display_name=excluded.display_name", maker.id)
        }
        val tokens = listOf(maker, member, stranger, admin).associateWith { ctx.apiAuth.bootstrapPersonal(it, setOf("catalog:read", "user:read", "user:write", "user:delete")) }
        suspend fun rest(who: User, method: String, vararg params: Pair<String, String>) = client.rest(method, who.name, password, *params)
        suspend fun api(who: User, method: HttpMethod, path: String, body: String? = null, match: String? = null) = client.request("/dulcet/v1/playlists/$path") {
            this.method = method; bearerAuth(tokens.getValue(who)); match?.let { header(HttpHeaders.IfMatch, it) }
            if (body != null) { contentType(ContentType.Application.Json); setBody(body) }
        }.also { assertTrue(it.status.isSuccess(), "$method $path: ${it.status} ${it.bodyAsText()}") }
        fun mcpAdd(who: User, id: String, song: String) = ctx.apiUserData.mcp(Principal(who, "", null, API_SCOPES), "add_to_playlist", j("playlistId" to id, "itemIds" to JsonArray(listOf(JsonPrimitive(song)))))

        val id = rest(maker, "createPlaylist", "name" to "Ours", "songId" to "one", "songId" to "two")["playlist"]!!.jsonObject["id"]!!.jsonPrimitive.content
        ctx.db.write { execute("INSERT INTO playlist_member(playlist_id,user_id,added,added_by) VALUES(?,?,1,?)", id, member.id, maker.id) }
        suspend fun items(who: User) = Json.parseToJsonElement(api(who, HttpMethod.Get, "$id/items").bodyAsText()).jsonObject["items"]!!.jsonArray.map { it.jsonObject }
        /** `song person` of every entry as [who] sees it, the same over both protocols. */
        suspend fun seen(who: User): List<String> {
            val rest = rest(who, "getPlaylist", "id" to id)["playlist"]!!.jsonObject["entry"]!!.jsonArray.map { it.jsonObject }.map { e ->
                assertEquals(if (e["dulcetAddedById"] == JsonPrimitive(who.id)) JsonPrimitive(true) else null, e["dulcetAddedByMe"])
                listOf(e["id"], e["dulcetAddedById"], e["dulcetAddedBy"]).map { it?.jsonPrimitive?.content }
            }
            assertEquals(rest, items(who).map { e -> e["addedBy"]?.jsonObject.let { by -> listOf(e["itemId"], by?.get("id"), by?.let { it["displayName"] ?: it["name"] }).map { it?.jsonPrimitive?.content } } })
            return rest.map { (song, by, name) ->
                val person = listOf(maker, member).find { it.id == by }
                assertEquals(when (person) { maker -> "The Maker"; member -> "member"; else -> null }, name)
                "$song ${person?.name}"
            }
        }

        // Two people add, over all three, one of them a song that is there already.
        rest(member, "updatePlaylist", "playlistId" to id, "songIdToAdd" to "one")
        api(member, HttpMethod.Post, "$id/items", """{"itemIds":["three"]}""")
        mcpAdd(maker, id, "four")
        assertEquals(listOf("one maker", "two maker", "one member", "three member", "four maker"), seen(maker))
        // Reordered, by the other one too.
        rest(maker, "createPlaylist", "playlistId" to id, *listOf("four", "one", "two", "one", "three").map { "songId" to it }.toTypedArray())
        assertEquals(listOf("four maker", "one maker", "two maker", "one member", "three member"), seen(member))
        api(member, HttpMethod.Put, "$id/items", """{"itemIds":["two","four","one","one","three"]}""", match = api(member, HttpMethod.Get, id).headers["ETag"])
        val entries = items(maker).map { it["entryId"]!!.jsonPrimitive.content }
        api(maker, HttpMethod.Patch, "$id/items/${entries[4]}", """{"beforeEntryId":"${entries[0]}"}""")
        assertEquals(listOf("three member", "two maker", "four maker", "one maker", "one member"), seen(maker))
        // Of the two equal songs, the one that is taken out goes with its person.
        val visible = rest(member, "getPlaylist", "id" to id)["playlist"]!!.jsonObject["entry"]!!.jsonArray
        val first = visible[3].jsonObject.getValue("dulcetEntryId").jsonPrimitive.content
        api(maker, HttpMethod.Patch, "$id/items/$first", """{"beforeEntryId":"${entries[4]}"}""")
        rest(member, "updatePlaylist", "playlistId" to id, "dulcetEntryIdToRemove" to first)
        assertEquals(listOf("three member", "two maker", "four maker", "one member"), seen(maker))
        mcpAdd(maker, id, "one")
        api(maker, HttpMethod.Delete, "$id/items/${items(maker)[3]["entryId"]!!.jsonPrimitive.content}")
        assertEquals(listOf("three member", "two maker", "four maker", "one maker"), seen(member))

        // The version before this one, gone back to for a while: its /rest writes songs alone, its Dulcet API entries of five columns.
        ctx.db.write {
            execute("DELETE FROM playlist_track WHERE playlist_id=?", id)
            listOf("two", "four", "one", "three").forEachIndexed { at, song -> execute("INSERT INTO playlist_track VALUES(?,?,?)", id, at, song) }
        }
        assertEquals(listOf("two maker", "four maker", "one maker", "three member"), seen(member))
        val left = items(maker).map { it["entryId"]!!.jsonPrimitive.content }
        ctx.db.write {
            for (table in listOf("playlist_track", "api_playlist_entry")) execute("DELETE FROM $table WHERE playlist_id=?", id)
            for ((at, song) in listOf("one" to left[2], "two" to left[0], "four" to left[1], "three" to left[3]).withIndex()) {
                execute("INSERT INTO playlist_track VALUES (?,?,?)", id, at, song.first)
                execute("INSERT INTO api_playlist_entry VALUES (?,?,?,?,?)", id, at, song.first, song.second, 1)
            }
        }
        assertEquals(listOf("one maker", "two maker", "four maker", "three member"), seen(member))
        mcpAdd(member, id, "three")

        // Everyone may read it now, and still only its people learn who added what.
        ctx.db.write { execute("UPDATE playlist SET public=1 WHERE id=?", id) }
        val unnamed = listOf("one null", "two null", "four null", "three null", "three null")
        assertEquals(listOf(unnamed, unnamed), listOf(seen(stranger), seen(admin)))
        // An account that goes leaves its songs.
        ctx.apiUsers.remove(member.id)
        assertEquals(listOf("one maker", "two maker", "four maker", "three null", "three null"), seen(maker))
        ctx.db.close()
    }
}
