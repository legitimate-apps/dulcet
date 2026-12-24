package com.legitimateapps.dulcet.server

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

class ScannerIdentityRegressionTest {
    @Test fun splitCreatesSeparateSuccessorsAndKeepsSavedState() {
        val root = createTempDirectory("dulcet-album-split")
        val ctx = Fixtures.context(root)
        try {
            val first = ctx.config.musicFolder.resolve("first.flac")
            val second = ctx.config.musicFolder.resolve("second.flac")
            Fixtures.track(first, seconds = 0.5, tags = mapOf("album" to "Whole"))
            Fixtures.track(second, seconds = 0.7, tags = mapOf("album" to "Whole"))
            ctx.scanner.scan()
            val before = ctx.db.read { query("SELECT path,id FROM track") { it.string("path") to it.string("id") }.toMap() }
            val old = ctx.db.read { string("SELECT id FROM album")!! }
            val user = ctx.users.create("split", "pw", false)
            ctx.db.write {
                execute("INSERT INTO annotation VALUES(?,'album',?,5,4,7,11)", user.id, old)
                execute("INSERT INTO library_item VALUES(?,'album',?,6)", user.id, old)
            }
            Fixtures.track(first, seconds = 0.5, tags = mapOf("album" to "Left"))
            Fixtures.track(second, seconds = 0.7, tags = mapOf("album" to "Right"))
            for (file in listOf(first, second)) Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis() + 5000))
            ctx.scanner.scan(force = false)
            val successors = ctx.db.read {
                assertEquals(before, query("SELECT path,id FROM track") { it.string("path") to it.string("id") }.toMap())
                val ids = query("SELECT id FROM album") { it.string("id") }.toSet()
                assertEquals(2, ids.size)
                assertFalse(old in ids)
                assertEquals("split", string("SELECT reason FROM api_identity WHERE type='album' AND id=?", old))
                assertEquals(ids, Json.parseToJsonElement(string("SELECT replaced_by FROM api_identity WHERE type='album' AND id=?", old)!!).jsonArray.map { it.jsonPrimitive.content }.toSet())
                assertEquals(4L, long("SELECT rating FROM annotation WHERE item_type='album' AND item_id=?", ids.min()), "as many songs in each, so the first id")
                assertEquals(1L, long("SELECT COUNT(*) FROM annotation WHERE item_type='album'"))
                assertEquals(before.values.map { "song $it 6" }.toSet(), query("SELECT item_type,item_id,added FROM library_item") { "${it.string("item_type")} ${it.string("item_id")} ${it.long("added")}" }.toSet())
                ids
            }
            ctx.scanner.scan()
            assertEquals(successors, ctx.db.read { query("SELECT id FROM album") { it.string("id") }.toSet() })
            assertEquals(1L, ctx.db.read { long("SELECT COUNT(*) FROM api_journal WHERE type='album' AND id=? AND reason='split'", old) })
        } finally {
            ctx.db.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test fun noScanTakesWhatSomebodyAdded() {
        for (server in listOf(true, false)) {
            val root = createTempDirectory("dulcet-regrouped")
            val ctx = Fixtures.context(root)
            // As the server writes it, worked out beforehand, and as a large import does, directly.
            val scanner = if (server) ctx.scanner else com.legitimateapps.dulcet.server.scan.Scanner(ctx.db, ctx.config.musicFolder, com.legitimateapps.dulcet.server.scan.Probe(Fixtures.ffprobe), rehearsedChanges = 0)
            var made = 0
            fun song(album: String, n: Int, now: String = album) = Fixtures.track(ctx.config.musicFolder.resolve("$album$n.flac"), seconds = 0.3 + (album[0] - 'A') * 0.1 + n * 0.02, tags = mapOf("title" to "$album$n", "artist" to "Artist", "album" to now))
                .also { Files.setLastModifiedTime(ctx.config.musicFolder.resolve("$album$n.flac"), FileTime.fromMillis(System.currentTimeMillis() + 5000L * ++made)) }
            try {
                // Aplit falls in two while a third of it is away, Beeps loses one song, Coves gets another name as a whole,
                // Ends joins Dig, which is not in the library.
                for (n in 1..3) for (album in listOf("Aplit", "Beeps", "Coves", "Dig")) song(album, n)
                song("Aplit", 4); song("Ends", 1)
                scanner.scan()
                val ids = ctx.db.read { query("SELECT name,id FROM album") { it.string("name") to it.string("id") }.toMap() }
                val songs = ctx.db.read { query("SELECT title,id FROM track") { it.string("title") to it.string("id") }.toMap() }
                val user = ctx.users.create("someone", "pw", false)
                ctx.db.write {
                    for ((n, album) in listOf("Aplit", "Beeps", "Coves", "Ends").withIndex()) execute("INSERT INTO library_item VALUES(?,'album',?,?)", user.id, ids.getValue(album), 10 + n)
                    execute("INSERT INTO library_item VALUES(?,'song',?,99)", user.id, songs.getValue("Aplit1"))
                    execute("INSERT INTO annotation VALUES(?,'album',?,5,4,7,11)", user.id, ids.getValue("Aplit"))
                    execute("UPDATE api_state_clock SET at=3 WHERE item_id=?", ids.getValue("Aplit"))
                }
                song("Aplit", 1, "Left"); song("Aplit", 2, "Dig"); song("Aplit", 3, "Dig")
                song("Beeps", 1, "Dig")
                for (n in 1..3) song("Coves", n, "Renamed")
                song("Ends", 1, "Dig")
                val away = ctx.config.musicFolder.resolve("Aplit4.flac")
                Files.move(away, root.resolve("away.flac"))
                assertEquals(8, scanner.scan(force = false)!!.updated)
                ctx.db.read {
                    val now = query("SELECT name,id FROM album") { it.string("name") to it.string("id") }.toMap()
                    assertEquals(setOf("Left", "Dig", "Beeps", "Renamed"), now.keys)
                    assertEquals(songs - "Aplit4", query("SELECT title,id FROM track") { it.string("title") to it.string("id") }.toMap())
                    val expected = setOf("song ${songs["Aplit1"]} 99", "song ${songs["Aplit2"]} 10", "song ${songs["Aplit3"]} 10", "song ${songs["Aplit4"]} 10", "song ${songs["Ends1"]} 13", "song ${songs["Beeps1"]} 11", "album ${now["Beeps"]} 11", "album ${now["Renamed"]} 12")
                    assertEquals(expected, query("SELECT item_type,item_id,added FROM library_item") { "${it.string("item_type")} ${it.string("item_id")} ${it.long("added")}" }.toSet())
                    assertEquals(listOf("${now["Dig"]} 5 4 7"), query("SELECT item_id,starred,rating,play_count FROM annotation WHERE item_type='album'") { "${it.string("item_id")} ${it.long("starred")} ${it.int("rating")} ${it.int("play_count")}" }, "To the album with most of its songs")
                    assertEquals(3L, long("SELECT at FROM api_state_clock WHERE item_id=? AND field='library'", songs["Aplit2"]), "The time the person added it")
                    assertEquals(0L, long("SELECT COUNT(*) FROM api_state_mutation"))
                    assertNotEquals(null, string("SELECT value FROM meta WHERE key=?", "library_changed:${user.id}"), "The apps hear of it")
                }
                Files.move(root.resolve("away.flac"), away)
                scanner.scan(force = false)
                assertEquals(songs["Aplit4"], ctx.db.read { string("SELECT t.id FROM track t JOIN library_item l ON l.item_id=t.id WHERE t.title='Aplit4'") }, "Back, and still in the library")
            } finally {
                ctx.db.close()
                root.toFile().deleteRecursively()
            }
        }
    }

    @Test fun removedMemberPreventsAnOldAlbumFromClaimingACompleteReleaseRetag() {
        // Check either position: a missing first member must not hide surviving release tags,
        // and a missing later member must not be discarded when deciding completeness.
        for (removedName in listOf("first.flac", "second.flac")) {
            val root = createTempDirectory("dulcet-incomplete-release")
            val ctx = Fixtures.context(root)
            try {
                val first = ctx.config.musicFolder.resolve("first.flac")
                val second = ctx.config.musicFolder.resolve("second.flac")
                val newerFile = ctx.config.musicFolder.resolve("newer.flac")
                val release = "268975b8-15dd-4a2c-aa14-c357095fab17"
                Fixtures.track(first, seconds = 0.5, tags = mapOf("album" to "Older"))
                Fixtures.track(second, seconds = 0.7, tags = mapOf("album" to "Older"))
                ctx.scanner.scan()
                val older = ctx.db.read { string("SELECT id FROM album")!! }
                Fixtures.track(newerFile, seconds = 0.9, tags = mapOf("album" to "Newer", "musicbrainzalbumid" to release))
                ctx.scanner.scan()
                val newer = ctx.db.read { string("SELECT id FROM album WHERE name='Newer'")!! }
                assertNotEquals(older, newer)
                val removed = ctx.config.musicFolder.resolve(removedName)
                val retained = if (removed == first) second else first
                val seconds = if (retained == first) 0.5 else 0.7
                val retainedId = ctx.db.read { string("SELECT id FROM track WHERE path=?", retained.fileName.toString())!! }
                Files.delete(removed)
                Fixtures.track(retained, seconds = seconds, tags = mapOf("album" to "Retagged", "musicbrainzalbumid" to release))
                Files.setLastModifiedTime(retained, FileTime.fromMillis(System.currentTimeMillis() + 5000))
                val result = ctx.scanner.scan(force = false)!!
                assertEquals(1, result.removed)
                assertEquals(1, result.updated)
                ctx.db.read {
                    assertEquals(1L, long("SELECT COUNT(*) FROM album"))
                    assertEquals(newer, string("SELECT id FROM album"), "the incomplete older group cannot displace the existing release identity")
                    assertEquals(retainedId, string("SELECT id FROM track WHERE path=?", retained.fileName.toString()))
                    assertEquals("merged", string("SELECT reason FROM api_identity WHERE type='album' AND id=?", older))
                    assertEquals("[\"$newer\"]", string("SELECT replaced_by FROM api_identity WHERE type='album' AND id=?", older))
                }
            } finally {
                ctx.db.close()
                root.toFile().deleteRecursively()
            }
        }
    }
}
