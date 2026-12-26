package com.legitimateapps.dulcet.server

import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** `dulcetLibrary` version 3 (docs/dulcet-server/dulcet-library-extension.md): an added album brings its songs. */
class LibraryAlbumSongsTest {
    private fun JsonObject.text(key: String) = this[key]?.jsonPrimitive?.content
    private fun JsonObject.songs() = this["song"]?.jsonArray.orEmpty().map { it.jsonObject }
    private fun JsonObject.songIds() = songs().map { it.text("id") }

    private fun library(block: suspend HomeStorefrontTest.World.(suspend (String, Array<out Pair<String, String>>) -> JsonObject) -> Unit) = HomeStorefrontTest().world {
        val world = this
        testApplication {
            application { dulcetModule(ctx) }
            world.block { method, params -> client.rest(method, "alice", "password", *params).let { it["dulcetLibrary"]?.jsonObject ?: it } }
        }
    }

    @Test fun snapshotsFollowTheListenerAndTheirVisibleFolders() = HomeStorefrontTest().world {
        val first = ctx.users.create("first", "password", false)
        val second = ctx.users.create("second", "password", false)
        ctx.db.write { execute("INSERT INTO music_folder(id,name,path) VALUES(2,'Private','/private')") }
        artist("A", "00000000-0000-4000-8000-000000000001")
        album("Open", "A", songs = 1)
        album("Hidden", "A", songs = 1, folder = 2)
        add(first, "album", "Hidden")
        add(second, "album", "Open")
        add(second, "album", "Hidden")
        ctx.db.write { execute("INSERT OR REPLACE INTO meta VALUES('discover_scan_stamp','one')") }
        val both = ctx.librarySnapshots.of(second.id)
        assertEquals(2, both.songs.size)
        assertEquals(listOf("Hidden/1"), ctx.librarySnapshots.of(first.id).songs.map { it.id })
        assertTrue(both === ctx.librarySnapshots.of(second.id))
        ctx.db.write { execute("INSERT OR REPLACE INTO api_user_access(user_id,source_ids) VALUES(?,'[\"1\"]')", second.id) }
        val restricted = ctx.librarySnapshots.of(second.id)
        assertEquals(listOf("Open/1"), restricted.songs.map { it.id })
        assertEquals(1, restricted.albums)
        assertNotEquals(both.set, restricted.set)
    }

    @Test fun aSongAddedBetweenPagesChangesThePageAndItsTotalsTogether() = library { call ->
        val user = ctx.users.create("alice", "password", false)
        artist("A", "00000000-0000-4000-8000-000000000001")
        album("Open", "A", songs = 3)
        add(user, "song", "Open/1", at = 2)
        add(user, "song", "Open/2", at = 1)
        ctx.db.write { execute("INSERT OR REPLACE INTO meta VALUES('discover_scan_stamp','one')") }
        suspend fun page(offset: Int) = call("getDulcetLibrary", arrayOf("albumSongs" to "true", "type" to "song", "size" to "1", "offset" to "$offset"))
        val before = page(0)
        assertEquals("2", before.text("songCount"))
        call("addToDulcetLibrary", arrayOf("id" to "Open/3"))
        val after = page(1)
        assertEquals(listOf("Open/1"), after.songIds())
        assertEquals("3", after.text("songCount"))
        assertNotEquals(before.text("songSet"), after.text("songSet"))
        assertEquals(after.text("songSet"), page(0).text("songSet"))
    }

    @Test
    fun `an added album's songs are listed and counted, each once, and only where asked for`() = library { call ->
        val alice = ctx.users.create("alice", "password", false)
        ctx.db.write { execute("INSERT INTO music_folder(id,name,path) VALUES(2,'Private','/private')") }
        artist("A", "00000000-0000-4000-8000-000000000001")
        album("Whole", "A", songs = 3); album("Other", "A", songs = 2); album("Hidden", "A", songs = 2, folder = 2)
        ctx.db.write { execute("UPDATE track SET folder_id=2 WHERE id='Whole/3'"); execute("INSERT OR REPLACE INTO api_user_access(user_id,source_ids) VALUES(?,'[\"1\"]')", alice.id) }
        add(alice, "album", "Whole", at = 2_000); add(alice, "album", "Hidden", at = 2_500)
        add(alice, "song", "Whole/2", at = 3_000); add(alice, "song", "Other/1", at = 1_000)

        val asked = call("getDulcetLibrary", arrayOf("albumSongs" to "true"))
        assertEquals(listOf("Whole/2", "Whole/1", "Other/1"), asked.songIds(), "newest first; the album's time where a song has none; nothing from a folder she may not see")
        assertEquals("3", asked.text("songCount"))
        assertEquals("1", asked.text("albumCount"))
        assertEquals(listOf(null, "true", null), asked.songs().map { it.text("dulcetInLibraryByAlbum") })
        assertEquals(listOf("true", null, "true"), asked.songs().map { it.text("dulcetInLibrary") })
        assertEquals(listOf("1970-01-01T00:00:03Z", "1970-01-01T00:00:02Z", "1970-01-01T00:00:01Z"), asked.songs().map { it.text("dulcetAdded") })
        assertEquals("1970-01-01T00:00:02Z", asked["album"]!!.jsonArray.single().jsonObject.text("dulcetAdded"))
        val paged = (0..3).flatMap { call("getDulcetLibrary", arrayOf("albumSongs" to "true", "type" to "song", "size" to "1", "offset" to "$it")).songIds() }
        assertEquals(asked.songIds(), paged)
        assertEquals(listOf("Whole/2", "Whole/1"), call("getDulcetLibrary", arrayOf("albumSongs" to "true", "since" to "1500")).songIds())

        val plain = call("getDulcetLibrary", emptyArray())
        assertEquals(setOf("artistCount", "albumCount", "songCount", "shows", "playlistSet", "server", "album", "song"), plain.keys)
        assertEquals(listOf("Whole/2", "Other/1"), plain.songIds())
        assertEquals("2", plain.text("songCount"))
        assertTrue((plain.songs() + plain["album"]!!.jsonArray.map { it.jsonObject }).none { "dulcetAdded" in it || "dulcetInLibraryByAlbum" in it })
    }

    @Test
    fun `one song leaves an added album and the others stay with the album's time`() = library { call ->
        val alice = ctx.users.create("alice", "password", false)
        artist("A", "00000000-0000-4000-8000-000000000001")
        for (id in listOf("One", "Both", "Old", "Gone")) { album(id, "A", songs = 3); add(alice, "album", id, at = 2_000) }
        add(alice, "song", "Both/1", at = 5_000); add(alice, "song", "Both/2", at = 6_000); add(alice, "song", "Gone/1", at = 7_000)
        fun rows(album: String) = ctx.db.read {
            query("SELECT item_type,item_id,added FROM library_item WHERE item_id=? OR item_id LIKE ? ORDER BY item_id", album, "$album/%") { "${it.string("item_type")} ${it.string("item_id")} ${it.long("added")}" }
        }

        call("removeFromDulcetLibrary", arrayOf("id" to "One/2", "albumSongs" to "true"))
        assertEquals(listOf("song One/1 2000", "song One/3 2000"), rows("One"))
        call("removeFromDulcetLibrary", arrayOf("id" to "Both/1", "albumSongs" to "true"))
        assertEquals(listOf("song Both/2 6000", "song Both/3 2000"), rows("Both"), "a song in by itself and through its album leaves too; a row of its own keeps its time")
        call("removeFromDulcetLibrary", arrayOf("albumId" to "Gone", "albumSongs" to "true"))
        assertEquals(emptyList(), rows("Gone"), "an album leaves with every song")
        call("removeFromDulcetLibrary", arrayOf("id" to "Old/2"))
        assertEquals(listOf("album Old 2000"), rows("Old"), "without the parameter nothing changes for a song that has no row")

        // Removed on an offline device ten minutes ago; since then another device added a song by itself.
        val now = System.currentTimeMillis()
        add(alice, "song", "Old/2", at = now - 60_000); add(alice, "song", "Old/3", at = 3_000)
        call("removeFromDulcetLibrary", arrayOf("id" to "Old/2", "albumSongs" to "true", "removedAgo" to "600000"))
        assertEquals(listOf("album Old 2000", "song Old/2 ${now - 60_000}", "song Old/3 3000"), rows("Old"), "added again since, so it stays")
        call("removeFromDulcetLibrary", arrayOf("albumId" to "Old", "albumSongs" to "true", "removedAgo" to "600000"))
        assertEquals(listOf("song Old/2 ${now - 60_000}"), rows("Old"), "the album goes with what was there when it was removed")
    }

    @Test
    fun `offline removal with removedAgo keeps artists, playlists, vanished ids and albumSongs-false items added again since`() = library { call ->
        val alice = ctx.users.create("alice", "password", false)
        val bob = ctx.users.create("bob", "password", false)
        artist("A", "00000000-0000-4000-8000-000000000001")
        artist("B", "00000000-0000-4000-8000-000000000002")
        album("Rec", "A", songs = 2)
        val now = System.currentTimeMillis()
        ctx.db.write {
            execute("INSERT INTO playlist(id,owner_id,name,public,created,changed) VALUES('pl-new',?,'New',1,1000,1000)", bob.id)
            execute("INSERT INTO playlist(id,owner_id,name,public,created,changed) VALUES('pl-old',?,'Old',1,1000,1000)", bob.id)
        }
        // Items added recently (after the offline removal ten minutes ago) vs long ago.
        add(alice, "artist", "A", at = now - 60_000); add(alice, "artist", "B", at = 3_000)
        add(alice, "playlist", "pl-new", at = now - 60_000); add(alice, "playlist", "pl-old", at = 3_000)
        add(alice, "song", "Rec/1", at = now - 60_000); add(alice, "song", "Rec/2", at = 3_000)
        add(alice, "song", "vanished-new", at = now - 60_000); add(alice, "song", "vanished-old", at = 3_000)

        call("removeFromDulcetLibrary", arrayOf("artistId" to "A", "artistId" to "B", "playlistId" to "pl-new", "playlistId" to "pl-old", "id" to "Rec/1", "id" to "Rec/2", "id" to "vanished-new", "id" to "vanished-old", "removedAgo" to "600000"))
        val kept = ctx.db.read { query("SELECT item_type,item_id FROM library_item WHERE user_id=? ORDER BY item_type,item_id", alice.id) { "${it.string("item_type")} ${it.string("item_id")}" } }
        assertEquals(listOf("artist A", "playlist pl-new", "song Rec/1", "song vanished-new"), kept)
    }

    @Test
    fun `a scan that adds or swaps a song of an added album changes what a client compares`() = testApplication {
        val ctx = Fixtures.context(createTempDirectory("library-scan"))
        val folder = ctx.config.musicFolder.resolve("A/Record")
        fun file(n: Int) = Fixtures.track(folder.resolve("$n.flac"), seconds = n.toDouble(), tags = mapOf("title" to "Song $n", "artist" to "A", "album" to "Record", "track" to "$n"))
        file(1); ctx.scanner.scan()
        ctx.users.create("alice", "password", false)
        application { dulcetModule(ctx) }
        suspend fun library() = client.rest("getDulcetLibrary", "alice", "password", "albumSongs" to "true")["dulcetLibrary"]!!.jsonObject
        client.rest("addToDulcetLibrary", "alice", "password", "albumId" to ctx.db.read { string("SELECT id FROM album")!! })
        val one = library()
        file(2); ctx.scanner.scan()
        val two = library()
        assertEquals(1 to 2, one["songCount"]!!.jsonPrimitive.int to two["songCount"]!!.jsonPrimitive.int)
        Files.delete(folder.resolve("2.flac")); file(3); ctx.scanner.scan()
        val swapped = library()
        assertEquals(listOf("Song 1", "Song 3"), swapped.songs().map { it.text("title")!! }.sorted())
        assertEquals(two.text("songCount"), swapped.text("songCount"), "the count hides the swap")
        assertNotEquals(two.text("songSet"), swapped.text("songSet"))
        assertEquals(1, setOf(one, two, swapped).map { it.text("changed") }.toSet().size, "a scan never moves the clock")
        ctx.db.close()
    }

    @Test
    fun `the figure over the song ids is the one the documentation gives`() {
        assertEquals("0000000000000000", com.legitimateapps.dulcet.server.api.songSet(emptyList()))
        // FNV-1a's published vectors for "a" and "foobar".
        assertEquals("af63dc4c8601ec8c", com.legitimateapps.dulcet.server.api.songSet(listOf("a")))
        assertEquals("85944171f73967e8", com.legitimateapps.dulcet.server.api.songSet(listOf("foobar")))
    }
}
