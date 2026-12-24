package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.db.Schema
import com.legitimateapps.dulcet.server.v1.*
import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlin.test.*

/** What the people of a playlist are told of it, on a database that an earlier version made. */
class PlaylistMembershipTest {
    private val scopes = setOf("catalog:read", "user:read", "user:write", "user:delete")

    /** Back to schema 15: no members, and the playlist triggers of that version, word for word. */
    private fun Db.Session.rewindToSchema15() {
        execute("DROP TABLE playlist_member")
        val now = "CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER)"
        for (table in listOf("playlist", "playlist_track")) for ((action, ref) in listOf("INSERT" to "NEW", "UPDATE" to "NEW", "DELETE" to "OLD")) {
            execute("DROP TRIGGER api_${table}_${action.lowercase()}")
            val id = if (table == "playlist") "$ref.id" else "$ref.playlist_id"
            val user = if (table == "playlist") "CASE WHEN $ref.public=1 THEN NULL ELSE $ref.owner_id END" else "(SELECT CASE WHEN public=1 THEN NULL ELSE owner_id END FROM playlist WHERE id=$ref.playlist_id)"
            val op = if (table == "playlist" && action == "DELETE") "delete" else "upsert"
            execute("CREATE TRIGGER IF NOT EXISTS api_${table}_${action.lowercase()} AFTER $action ON $table ${if (table == "playlist_track") "WHEN EXISTS(SELECT 1 FROM playlist WHERE id=$ref.playlist_id)" else ""} BEGIN INSERT INTO api_journal(type,id,user_id,op,at,reason) VALUES('playlist',$id,$user,'$op',$now,${if (op == "delete") "'deleted'" else "NULL"}); END")
        }
        execute("PRAGMA user_version=15")
    }

    /** An old server's folder with a private and a public playlist in it, opened by this version. */
    private fun upgraded(): ServerContext {
        val root = createTempDirectory("dulcet-membership")
        val config = Config(musicFolder = root.resolve("music").also(Files::createDirectories), dataFolder = root.resolve("data").also(Files::createDirectories),
            discover = com.legitimateapps.dulcet.server.discover.DiscoverSettings(enabled = false), port = 0, bind = "127.0.0.1", ffmpeg = Fixtures.ffmpeg, ffprobe = Fixtures.ffprobe, lrclibUrl = null, scanOnStart = false)
        val file = config.dataFolder.resolve("dulcet.db")
        val old = ServerContext(config, Db.open(file))
        for (name in listOf("maker", "member", "stranger", "publisher", "private-only", "not-sharing")) old.users.create(name, "membership-password", false)
        old.db.write {
            rewindToSchema15()
            for (id in listOf("track", "track2")) execute("""INSERT INTO track(id,path,folder_id,parent_dir,mtime,size,title,album,album_id,artist,artist_id,album_artist,album_artist_id,duration,bitrate,suffix,content_type,created,updated,search)
                VALUES('$id','$id.flac',1,'',0,100,'Song','Album','album','Artist','artist','Artist','artist',300,100000,'flac','audio/flac',1,1,'song')""")
            for ((id, public) in listOf("private" to false, "public" to true)) {
                execute("INSERT INTO playlist SELECT ?,id,?,'',?,1000,1000 FROM user WHERE name='maker'", id, "The $id one", public)
                execute("INSERT INTO playlist_track VALUES(?,0,'track')", id)
            }
            for (name in listOf("publisher", "private-only", "not-sharing")) execute("INSERT INTO playlist SELECT name,id,name,'',?,1000,1000 FROM user WHERE name=?", name != "private-only", name)
            for ((name, set) in listOf("publisher" to """{"download":false}""", "not-sharing" to """{"share":false}""")) execute("INSERT INTO api_user_access(user_id,permissions) SELECT id,? FROM user WHERE name=?", set, name)
        }
        val rows = old.db.read { long("SELECT COUNT(*) FROM api_journal WHERE type='playlist'") }
        old.close(); old.db.close()
        val db = Db.open(file)
        Schema.migrate(db)
        db.read {
            assertEquals(Schema.VERSION.toLong(), long("PRAGMA user_version"))
            assertEquals(rows + 5, long("SELECT COUNT(*) FROM api_journal WHERE type='playlist'"), "Upgrading has each playlist read again once, for who may change it now")
            assertEquals(listOf("private track", "public track"), query("SELECT p.id,t.track_id FROM playlist p JOIN playlist_track t ON t.playlist_id=p.id ORDER BY p.id") { it.string("id") + " " + it.string("track_id") })
        }
        // Whoever has published keeps the say over it, once, unless they may not share. Nothing else about the account changes.
        fun set(name: String) = db.read { string("SELECT permissions FROM api_user_access WHERE user_id=(SELECT id FROM user WHERE name=?)", name) }?.let { Json.parseToJsonElement(it) }
        assertEquals(listOf(j("publishPlaylists" to true), j("download" to false, "publishPlaylists" to true), null, j("share" to false)), listOf("maker", "publisher", "private-only", "not-sharing").map(::set))
        db.write { execute("UPDATE api_user_access SET permissions='{}'") }
        Schema.migrate(db)
        assertEquals(j(), set("publisher"), "What an administrator takes away stays away")
        db.write { execute("DELETE FROM user WHERE name IN ('publisher','private-only','not-sharing')") }
        return ServerContext(config, db)
    }

    private inner class Follower(private val client: HttpClient, private val ctx: ServerContext, name: String) {
        val id = ctx.users.find(name)!!.id
        private val token = ctx.apiAuth.bootstrapPersonal(ctx.users.find(name)!!, scopes)
        private var cursor = ""
        suspend fun get(path: String) = client.get("/dulcet/v1$path") { bearerAuth(token) }
        suspend fun follow() { cursor = Json.parseToJsonElement(get("/sync/changes?start=now&types=playlist").bodyAsText()).jsonObject["nextCursor"]!!.jsonPrimitive.content }
        /** `op id reason` of everything new, or null when this device has to start over. */
        suspend fun news(): List<String>? {
            val answer = get("/sync/changes?cursor=$cursor")
            if (answer.status == HttpStatusCode.Gone) return null
            val page = Json.parseToJsonElement(answer.bodyAsText()).jsonObject
            cursor = page["nextCursor"]!!.jsonPrimitive.content
            return page["changes"]!!.jsonArray.map { change -> change.jsonObject.let { listOfNotNull(it["op"], it["id"], it["reason"]).joinToString(" ") { part -> part.jsonPrimitive.content } } }
        }
        suspend fun held(): List<String> = Json.parseToJsonElement(get("/sync/changes?start=snapshot&types=playlist").bodyAsText()).jsonObject["changes"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }
    }

    private fun ServerContext.name(playlist: String, person: String) = db.write { execute("INSERT INTO playlist_member(playlist_id,user_id,added,added_by) SELECT ?,?,2000,owner_id FROM playlist WHERE id=?", playlist, person, playlist) }
    private fun ServerContext.unname(playlist: String, person: String) = db.write { execute("DELETE FROM playlist_member WHERE playlist_id=? AND user_id=?", playlist, person) }

    @Test fun anUpgradedDatabaseTellsMakerAndMembersAndNobodyElse() = testApplication {
        val ctx = upgraded()
        application { dulcetModule(ctx) }
        startApplication()
        val maker = Follower(client, ctx, "maker"); val member = Follower(client, ctx, "member"); val stranger = Follower(client, ctx, "stranger")
        val all = listOf(maker, member, stranger)
        assertEquals(listOf(listOf("private", "public"), listOf("public"), listOf("public")), all.map { it.held() })
        all.forEach { it.follow() }
        suspend fun news() = all.map { it.news() }

        ctx.name("private", member.id)
        assertEquals(listOf(listOf("upsert private"), listOf("upsert private"), emptyList()), news(), "Named")
        assertEquals(listOf("private", "public"), member.held())
        ctx.db.write { execute("UPDATE playlist SET name='Renamed' WHERE id='private'") }
        assertEquals(listOf(listOf("upsert private"), listOf("upsert private"), emptyList()), news(), "Renamed")
        ctx.db.write { execute("INSERT INTO playlist_track VALUES('private',1,'track2')") }
        assertEquals(listOf(listOf("upsert private"), listOf("upsert private"), emptyList()), news(), "Song added")
        ctx.db.write { execute("DELETE FROM playlist_track WHERE playlist_id='private' AND position=1") }
        assertEquals(listOf(listOf("upsert private"), listOf("upsert private"), emptyList()), news(), "Song removed")

        ctx.unname("private", member.id)
        assertEquals(listOf(listOf("upsert private"), listOf("delete private hidden"), emptyList()), news(), "Taken off")
        assertEquals(HttpStatusCode.NotFound, member.get("/playlists/private").status)
        ctx.db.write { execute("UPDATE playlist SET name='Without them' WHERE id='private'") }
        assertEquals(listOf(listOf("upsert private"), emptyList(), emptyList()), news(), "Nothing more reaches them")

        // Whoever is taken off one that everyone reads still has it.
        ctx.name("public", member.id); ctx.unname("public", member.id)
        assertEquals(List(3) { listOf("upsert public") }, news())
        ctx.name("private", member.id); news()
        ctx.db.write { execute("DELETE FROM playlist WHERE id='private'") }
        assertEquals(listOf(listOf("delete private deleted"), listOf("delete private deleted"), emptyList()), news(), "Deleted")

        // Taken back from everyone: the devices start over, and only its people still hold it.
        ctx.name("public", member.id); news()
        ctx.db.write { execute("UPDATE playlist SET public=0 WHERE id='public'") }
        assertEquals(listOf(null, null, null), news())
        assertEquals(listOf(listOf("public"), listOf("public"), emptyList()), all.map { it.held() })
        // An account that goes takes its playlists from the people named on them.
        all.forEach { it.follow() }
        ctx.apiUsers.remove(maker.id)
        assertEquals(listOf<List<String>?>(listOf("delete public deleted"), emptyList()), listOf(member, stranger).map { it.news() }, "The maker's account is gone")
        ctx.db.close()
    }

    @Test fun webhooksAndHintsGoToThePeopleOfAPlaylist() = testApplication {
        val ctx = upgraded()
        application { dulcetModule(ctx) }
        startApplication()
        val (maker, member) = listOf("maker", "member").map { ctx.users.find(it)!!.id }
        fun during(change: () -> Unit): Set<String> {
            val from = ctx.db.read { long("SELECT COALESCE(MAX(seq),0) FROM api_event") }
            change()
            return ctx.db.read { query("SELECT e.type,u.name FROM api_event e LEFT JOIN user u ON u.id=e.user_id WHERE e.seq>?", from) { it.string("type") + " " + (it.stringOrNull("name") ?: "everyone") } }.toSet()
        }
        fun rename(id: String, name: String) = during { ctx.db.write { execute("UPDATE playlist SET name=? WHERE id=?", name, id) } }
        assertEquals(setOf("changes maker", "playlist.changed maker"), rename("private", "One"))
        assertEquals(setOf("changes maker", "playlist.changed maker", "changes member", "playlist.changed member"), during { ctx.name("private", member) })
        assertEquals(setOf("changes maker", "playlist.changed maker", "changes member", "playlist.changed member"), rename("private", "Two"))
        assertEquals(setOf("changes maker", "playlist.changed maker", "changes member"), during { ctx.unname("private", member) }, "Only the hint to look, for whoever was taken off")
        assertEquals(setOf("changes maker", "playlist.changed maker"), rename("private", "Three"))
        ctx.name("public", member)
        assertEquals(setOf("changes everyone", "playlist.changed maker", "playlist.changed member"), rename("public", "Four"))
        assertNotEquals(maker, member)
        ctx.db.close()
    }
}
