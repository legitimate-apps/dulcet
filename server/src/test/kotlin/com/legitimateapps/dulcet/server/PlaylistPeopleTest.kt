package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.auth.User
import com.legitimateapps.dulcet.server.v1.*
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import kotlin.io.path.createTempDirectory
import kotlin.test.*

/** Who names the people of a playlist, takes them off and sees their names, and who hears of it. */
class PlaylistPeopleTest {
    private val password = "playlist-people-password"

    @Test fun onlyTheMakerNamesPeopleAndOnlyThePeopleSeeEachOther() = testApplication {
        val ctx = Fixtures.context(createTempDirectory("dulcet-playlist-people"))
        application { dulcetModule(ctx) }
        startApplication()
        val people = listOf("robin", "sam", "kim", "kim2").associateWith { ctx.users.create(it, password, false) } + ("boss" to ctx.users.create("boss", password, true))
        val (robin, sam, kim, kim2, boss) = people.values.toList()
        val names = people.values.associate { it.id to it.name }
        for ((user, shown) in listOf(robin to "Robin", kim to "Kim", kim2 to "Kim")) ctx.apiUsers.update(user.id, j("displayName" to shown))
        suspend fun rest(who: User, method: String, vararg params: Pair<String, String>) = client.rest(method, who.name, password, *params)
        /** The answer in short: who is in it with their songs, then who could be, or the error. */
        fun told(answer: JsonObject): String {
            answer["error"]?.let { return it.jsonObject["code"].toString() }
            val found = answer["dulcetPlaylistPeople"]!!.jsonObject
            fun JsonObject.text(name: String) = this[name]?.jsonPrimitive?.content
            return found["people"]!!.jsonArray.map { it.jsonObject }.joinToString { "${names[it.text("id")]}=${it.text("name")}${if (it.text("maker") == "true") " maker" else ""}${if (it.text("me") == "true") " me" else ""} ${it.text("songs")}" } +
                (found["others"]?.jsonArray?.let { others -> " | " + others.joinToString { it.jsonObject.text("name")!! } } ?: "")
        }
        suspend fun change(who: User, id: String, add: List<User> = emptyList(), remove: List<User> = emptyList()) =
            told(rest(who, "updateDulcetPlaylistPeople", "id" to id, *add.map { "add" to it.id }.toTypedArray(), *remove.map { "remove" to it.id }.toTypedArray()))
        suspend fun seen(who: User, id: String) = told(rest(who, "getDulcetPlaylistPeople", "id" to id))
        val library = ctx.db.write { execute("""INSERT INTO track(id,path,folder_id,parent_dir,mtime,size,title,album,album_id,artist,artist_id,album_artist,album_artist_id,duration,bitrate,suffix,content_type,created,updated,search)
            VALUES('track','track.flac',1,'',0,100,'Song','Album','album','Artist','artist','Artist','artist',300,100000,'flac','audio/flac',1,1,'song')""") }
        assertEquals(1, library)
        val id = rest(robin, "createPlaylist", "name" to "Ours", "songId" to "track")["playlist"]!!.jsonObject["id"]!!.jsonPrimitive.content

        assertEquals("robin=Robin maker me 1 | boss, Kim (kim), Kim (kim2), sam", seen(robin, id))
        assertEquals(List(3) { "70" }, listOf(seen(sam, id), change(sam, id, add = listOf(sam)), seen(boss, id)), "Nobody else learns of it, an administrator neither")
        assertEquals("70", told(rest(robin, "updateDulcetPlaylistPeople", "id" to id, "add" to sam.id, "add" to "nobody")), "All or nothing")
        assertEquals("robin=Robin maker me 1, sam=sam 0, kim=Kim (kim) 0 | boss, Kim (kim2)", change(robin, id, add = listOf(sam, kim)))
        assertEquals("robin=Robin maker me 1, sam=sam 0, kim=Kim (kim) 0 | boss, Kim (kim2)", change(robin, id, add = listOf(sam, robin), remove = listOf(kim2)), "Nothing to change")
        rest(sam, "updatePlaylist", "playlistId" to id, "songIdToAdd" to "track")
        assertEquals("robin=Robin maker 1, sam=sam me 1, kim=Kim 0", seen(sam, id), "The people, and nobody who could be")
        // Somebody in it changes nobody but themselves, and other readers and administrators change nothing.
        assertEquals(List(3) { "50" }, listOf(change(sam, id, add = listOf(kim2)), change(sam, id, remove = listOf(kim)), change(sam, id, remove = listOf(sam, kim))))
        ctx.db.write { execute("UPDATE playlist SET public=1 WHERE id=?", id) }
        assertEquals(List(3) { "70" }, listOf(seen(boss, id), change(boss, id, add = listOf(boss)), change(kim2, id, remove = listOf(kim2))), "Reading it is not being in it")
        ctx.db.write { execute("UPDATE playlist SET public=0 WHERE id=?", id) }
        // Without the right to share: no names of others and nobody added, but people can still be taken off.
        ctx.apiUsers.update(robin.id, j("permissions" to j("share" to false)))
        assertEquals("50", change(robin, id, add = listOf(kim2)))
        assertEquals("robin=Robin maker me 1, sam=sam 1", change(robin, id, remove = listOf(kim)))
        assertEquals("", change(sam, id, remove = listOf(sam)), "Leaving")
        assertEquals("70", seen(sam, id))
        assertEquals("robin=Robin maker me 1", seen(robin, id))
        ctx.db.close()
    }

    @Test fun beingNamedAndHavingOpenedItReachesTheRightPeople() = testApplication {
        val ctx = Fixtures.context(createTempDirectory("dulcet-playlist-people"))
        application { dulcetModule(ctx) }
        startApplication()
        val (maker, member, other) = listOf("maker", "member", "other").map { ctx.users.create(it, password, false) }
        val everyone = listOf(maker, member, other)
        val tokens = everyone.map { ctx.apiAuth.bootstrapPersonal(it, setOf("user:read")) }
        suspend fun page(at: Int, query: String) = Json.parseToJsonElement(client.get("/dulcet/v1/sync/changes?$query") { bearerAuth(tokens[at]) }.bodyAsText()).jsonObject
        val id = client.rest("createPlaylist", "maker", password, "name" to "Ours")["playlist"]!!.jsonObject["id"]!!.jsonPrimitive.content
        val cursors = everyone.indices.map { page(it, "start=now&types=playlist")["nextCursor"]!!.jsonPrimitive.content }.toMutableList()
        /** Which of the three heard something since the last time. */
        suspend fun heard() = everyone.indices.map { at -> page(at, "cursor=${cursors[at]}").let { cursors[at] = it["nextCursor"]!!.jsonPrimitive.content; it["changes"]!!.jsonArray.size > 0 } }
        suspend fun new(who: User) = client.rest("getPlaylists", who.name, password)["playlists"]!!.jsonObject["playlist"]?.jsonArray.orEmpty().map { it.jsonObject }.singleOrNull()?.get("dulcetNew")
        suspend fun change(vararg params: Pair<String, String>) = assertEquals("ok", client.rest("updateDulcetPlaylistPeople", "maker", password, "id" to id, *params)["status"]!!.jsonPrimitive.content)

        change("add" to member.id)
        assertEquals(listOf(true, true, false), heard(), "Named")
        assertEquals(listOf(null, JsonPrimitive(true), null), everyone.map { new(it) })
        repeat(2) { client.rest("seenDulcetPlaylist", "member", password, "id" to id) }
        assertEquals(listOf(false, true, false), heard(), "Opened: news for their own devices")
        assertEquals(listOf(null, null, null), everyone.map { new(it) })
        client.rest("seenDulcetPlaylist", "member", password, "id" to id); client.rest("seenDulcetPlaylist", "maker", password, "id" to id)
        assertEquals(listOf(false, false, false), heard(), "Opened again")
        ctx.apiUsers.update(member.id, j("displayName" to "Sam"))
        assertEquals(listOf(true, true, false), heard(), "Somebody in it goes by another name")
        assertEquals(listOf("maker", "Sam"), client.rest("getPlaylist", "maker", password, "id" to id)["playlist"]!!.jsonObject["dulcetPeopleNames"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content })
        change("remove" to member.id); assertEquals(listOf(true, true, false), heard(), "Taken off")
        change("add" to member.id); assertEquals(JsonPrimitive(true), new(member), "Named again, it is new again")
        ctx.db.close()
    }
}
