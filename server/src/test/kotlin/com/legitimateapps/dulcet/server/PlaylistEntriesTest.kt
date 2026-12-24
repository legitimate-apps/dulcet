package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.v1.*
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.*

/** Saving a playlist writes only what differs, so the list that is stored has to be the list that was meant after any change. */
class PlaylistEntriesTest {
    @Test fun whatIsStoredIsWhatWasSaved() {
        val ctx = Fixtures.context(createTempDirectory("dulcet-playlist-entries"))
        val robin = ctx.users.create("robin", "playlist-entries-password", false).id
        ctx.db.write { execute("INSERT INTO playlist(id,owner_id,name,comment,public,created,changed) VALUES('p',?,'Long','',0,1,1)", robin) }
        fun Db.Session.stored() = query("SELECT t.position,t.track_id,e.entry_id,e.track_id AS track,(SELECT user_id FROM api_playlist_adder a WHERE a.playlist_id='p' AND a.entry_id=e.entry_id) AS by FROM playlist_track t LEFT JOIN api_playlist_entry e ON e.playlist_id='p' AND e.position=t.position WHERE t.playlist_id='p' ORDER BY t.position") {
            listOf(it.string("track_id"), it.string("track"), it.string("entry_id"), it.stringOrNull("by"))
        }
        fun Db.Session.lines() = long("SELECT COALESCE(MAX(seq),0) FROM api_journal")
        val random = Random(41)
        var list = emptyList<PlaylistEntry>()
        repeat(400) { round ->
            val next = list.toMutableList()
            when (if (round == 0) 0 else random.nextInt(6)) {
                0 -> repeat(random.nextInt(1, 40)) { next.add(random.nextInt(next.size + 1), PlaylistEntry.new("t${random.nextInt(12)}", robin.takeIf { random.nextBoolean() })) }
                1 -> repeat(random.nextInt(1, 12)) { if (next.isNotEmpty()) next.removeAt(random.nextInt(next.size)) }
                2 -> if (next.isNotEmpty()) next.add(random.nextInt(next.size), next.removeAt(random.nextInt(next.size)))
                3 -> next.shuffle(random)
                4 -> next.add(PlaylistEntry.new("t1", robin))
                // Another program, or the version before this one, writes the songs alone and without gaps.
                5 -> ctx.db.write {
                    execute("DELETE FROM playlist_track WHERE playlist_id='p'")
                    next.forEachIndexed { at, entry -> execute("INSERT INTO playlist_track VALUES('p',?,?)", at, entry.track) }
                    assertEquals(next, playlistEntries("p"))
                }
            }
            val lines = ctx.db.write { val before = lines(); savePlaylistEntries("p", next); lines() - before }
            assertEquals(next.map { listOf(it.track, it.track, it.id, it.addedBy) }, ctx.db.read { stored() }, "round $round")
            assertEquals(next, ctx.db.read { currentEntries("p") })
            assertEquals(next.size.toLong(), ctx.db.read { long("SELECT COUNT(*) FROM api_playlist_entry") })
            assertEquals(1, lines, "round $round: devices are told once, however many songs came and went")
            list = next
        }
        // One song comes into the middle of a long list and one goes: every other stays in its row.
        fun rows() = ctx.db.read { query("SELECT position FROM playlist_track WHERE playlist_id='p'") { it.long("position") } }.toSet()
        list = List(3000) { PlaylistEntry.new("t$it", null) }
        ctx.db.write { savePlaylistEntries("p", list) }
        val before = rows()
        list = list.take(1200) + PlaylistEntry.new("new", robin) + list.drop(1200).dropLast(1)
        ctx.db.write { savePlaylistEntries("p", list) }
        assertEquals(1, (rows() - before).size)
        ctx.close()
    }
}
