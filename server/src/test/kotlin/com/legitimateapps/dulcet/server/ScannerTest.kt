package com.legitimateapps.dulcet.server

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScannerTest {
    private val root: Path = createTempDirectory("dulcet-scan")
    private val ctx = Fixtures.context(root)
    private val music = ctx.config.musicFolder

    private fun seed() {
        val album = music.resolve("Ensemble/Shared Record")
        Fixtures.track(album.resolve("Disc 1/01 - One.flac"), tags = mapOf("title" to "One", "artist" to "Alpha Ensemble feat. Delta", "album_artist" to "Alpha Ensemble;Beta Ensemble", "album" to "Shared Record", "track" to "1", "disc" to "1/2", "date" to "2019-05-01", "MUSICBRAINZ_ALBUMID" to "6a9cdf2b-0000-4000-8000-000000000001"))
        Fixtures.track(album.resolve("Disc 2/01 - Two.flac"), tags = mapOf("title" to "Two", "artist" to "Beta Ensemble", "album_artist" to "Alpha Ensemble;Beta Ensemble", "album" to "Shared Record", "track" to "1", "disc" to "2/2", "MUSICBRAINZ_ALBUMID" to "6a9cdf2b-0000-4000-8000-000000000001"))
        Fixtures.jpeg(album.resolve("cover.jpg"))
        Files.writeString(album.resolve("Disc 2/01 - Two.lrc"), "[offset:+100]\n[00:01.50]hello\n")
        Fixtures.track(music.resolve("Mix/01 - A.mp3"), tags = mapOf("title" to "A", "artist" to "Solo / Duo", "album" to "Mix", "compilation" to "1"))
        Fixtures.track(music.resolve("Mix/02 - B.mp3"), tags = mapOf("title" to "B", "artist" to "Other", "album" to "Mix", "compilation" to "1"))
        Fixtures.track(music.resolve(".hidden/skip.mp3"), tags = mapOf("title" to "Hidden"))
        Fixtures.track(music.resolve("Loose/untagged.ogg"))
    }

    @Test
    fun indexesAlbumsArtistsCreditsDiscsArtAndSidecars() {
        seed()
        val result = ctx.scanner.scan()!!
        assertEquals(5, result.added, "hidden folders are skipped")
        ctx.db.read {
            val shared = single("SELECT id, album_artist, song_count, folder_art, year, mbz_album_id FROM album WHERE name = 'Shared Record'") {
                listOf(it.string("id"), it.string("album_artist"), it.int("song_count").toString(), it.stringOrNull("folder_art"), it.intOrNull("year")?.toString(), it.stringOrNull("mbz_album_id"))
            }!!
            assertEquals("Alpha Ensemble • Beta Ensemble", shared[1])
            assertEquals("2", shared[2], "both discs group into one album")
            assertEquals("Ensemble/Shared Record/cover.jpg", shared[3], "disc folders fall back to the album folder's art")
            assertEquals("2019", shared[4])
            assertEquals(2, long("SELECT COUNT(*) FROM album_artist WHERE album_id = ?", shared[0]).toInt())
            assertEquals(listOf(1, 2), query("SELECT disc_no FROM track WHERE album_id = ? ORDER BY disc_no", shared[0]) { it.int("disc_no") })
            assertEquals(listOf("Alpha Ensemble", "Delta"), query("SELECT name FROM track_artist WHERE role = 'artist' AND track_id = (SELECT id FROM track WHERE title = 'One') ORDER BY position") { it.string("name") })
            assertEquals("Ensemble/Shared Record/Disc 2/01 - Two.lrc", string("SELECT lyrics_sidecar FROM track WHERE title = 'Two'"))
            val mix = single("SELECT album_artist, compilation, song_count FROM album WHERE name = 'Mix'") { Triple(it.string("album_artist"), it.bool("compilation"), it.int("song_count")) }!!
            assertEquals(Triple(VARIOUS_ARTISTS, true, 2), mix)
            assertEquals("Solo / Duo", string("SELECT artist FROM track WHERE title = 'A'"), "a slash never splits an artist")
            assertEquals(UNKNOWN_ALBUM, string("SELECT album FROM track WHERE path = 'Loose/untagged.ogg'"))
            assertEquals("untagged", string("SELECT title FROM track WHERE path = 'Loose/untagged.ogg'"))
        }
    }

    @Test
    fun aFirstImportIsShownInParts() {
        seed()
        val shown = mutableListOf<Long>()
        val scanner = com.legitimateapps.dulcet.server.scan.Scanner(ctx.db, music, com.legitimateapps.dulcet.server.scan.Probe(Fixtures.ffprobe), firstPart = 1,
            afterCatalogCommit = { shown += ctx.db.read { long("SELECT COUNT(*) FROM track") } })
        assertEquals(ScanResultCounts(5, 0, 0, 0), counts(scanner.scan()!!))
        assertEquals(listOf(1L, 3L, 5L), shown)
        assertEquals(2, ctx.db.read { long("SELECT song_count FROM album WHERE name = 'Shared Record'") }.toInt(), "an album read in two parts is one album")
        assertEquals(ScanResultCounts(0, 0, 0, 5), counts(scanner.scan()!!))
        Fixtures.track(music.resolve("New/01 - D.mp3"), tags = mapOf("title" to "D", "album" to "New"))
        Fixtures.track(music.resolve("New/02 - E.mp3"), tags = mapOf("title" to "E", "album" to "New"))
        shown.clear()
        assertEquals(ScanResultCounts(2, 0, 0, 5), counts(scanner.scan()!!))
        assertEquals(listOf(7L), shown, "later additions come at once")
    }

    @Test fun aFlatFirstImportListsTheFolderOnceAndReadsEachPartAsItIsNow() {
        val template = music.resolve("00.flac")
        Fixtures.track(template, 0.2, mapOf("album" to "First", "artist" to "One"))
        for (n in 1..19) Files.copy(template, music.resolve(n.toString().padStart(2, '0') + ".flac"))
        var walks = 0
        val sizes = mutableListOf<Int>()
        val scanner = com.legitimateapps.dulcet.server.scan.Scanner(ctx.db, music, com.legitimateapps.dulcet.server.scan.Probe(Fixtures.ffprobe),
            firstPart = 2, rehearsedChanges = 5, deviceOf = { walks++; null }, afterCatalogCommit = {
                sizes.add(it.trackIds.size)
                if (sizes.size == 1) {
                    Fixtures.track(music.resolve("02.flac"), 0.4, mapOf("album" to "Second", "artist" to "One"))
                    Files.delete(music.resolve("19.flac"))
                }
            })
        assertEquals(19, scanner.scan()!!.added)
        assertEquals(1, walks)
        assertEquals(listOf(2, 4, 5, 5, 3), sizes)
        ctx.db.read {
            assertEquals("Second", string("SELECT album FROM track WHERE path='02.flac'"))
            assertEquals(19L, long("SELECT song_count FROM artist WHERE name='One'"))
            assertEquals(2L, long("SELECT album_count FROM artist WHERE name='One'"))
        }
    }

    @Test
    fun moreNewSongsThanOneWriteTakesComeInParts() {
        Fixtures.track(music.resolve("First/01.mp3"), tags = mapOf("title" to "First", "album" to "First"))
        val shown = mutableListOf<Long>()
        val scanner = com.legitimateapps.dulcet.server.scan.Scanner(ctx.db, music, com.legitimateapps.dulcet.server.scan.Probe(Fixtures.ffprobe), rehearsedChanges = 4,
            afterCatalogCommit = { shown += ctx.db.read { assertNull(string("SELECT value FROM meta WHERE key = 'first_import'")); long("SELECT COUNT(*) FROM track") } })
        scanner.scan()
        shown.clear()
        for (album in 1..3) for (song in 1..2) Fixtures.track(music.resolve("New $album/0$song.mp3"), 0.2 + album * 0.02 + song * 0.01, tags = mapOf("title" to "$album $song", "album" to "New $album"))
        assertEquals(ScanResultCounts(6, 0, 0, 1), counts(scanner.scan()!!))
        assertEquals(listOf(3L, 7L), shown, "two of six, then the four that fit into one write")
        assertEquals(ScanResultCounts(0, 0, 0, 7), counts(scanner.scan()!!))
    }

    @Test fun aMoveStoppedBetweenPartsKeepsEveryPlaylistEntryAndFinishesOnTheNextScan() {
        for (n in 1..6) put("Before/$n.flac", 0.2 + n * 0.03, song + ("title" to "Song $n"))
        ctx.scanner.scan()
        val user = ctx.users.create("reader", "pw", false)
        ctx.db.write {
            execute("INSERT INTO playlist VALUES ('pl',?,'Mine','',0,1,1)", user.id)
            execute("INSERT INTO playlist_track SELECT 'pl',rowid,id FROM track")
        }
        fun songs() = ctx.db.read {
            query("SELECT position,id,title,created FROM playlist_track JOIN track ON track_id=id ORDER BY position") {
                listOf(it.string("position"), it.string("id"), it.string("title"), it.string("created"))
            }
        }
        fun moved() = ctx.db.read {
            assertEquals(6L, long("SELECT COUNT(*) FROM track"))
            long("SELECT COUNT(*) FROM track WHERE path LIKE 'After/%'")
        }
        val before = songs()
        assertEquals(6, before.size)
        Files.move(music.resolve("Before"), music.resolve("After"))
        fun scanner(after: () -> Unit) = com.legitimateapps.dulcet.server.scan.Scanner(ctx.db, music,
            com.legitimateapps.dulcet.server.scan.Probe(Fixtures.ffprobe), rehearsedChanges = 4, afterLyricsScan = after)
        assertFails { scanner { error("Stopped after the first write") }.scan() }
        assertEquals(2L, moved())
        assertEquals(before, songs())
        val seen = mutableListOf<Long>()
        val result = scanner { seen += moved(); assertEquals(before, songs()) }.scan(force = false)!!
        assertEquals(listOf(4L, 6L), seen)
        assertEquals(ScanResultCounts(4, 0, 4, 2), counts(result))
        assertEquals(ScanResultCounts(0, 0, 0, 6), counts(ctx.scanner.scan()!!))
    }

    @Test
    fun aSongThatMovesDuringAFirstImportKeepsItsIdAndTheParts() {
        seed()
        val shown = mutableListOf<Long>()
        var first: String? = null
        val moved = music.resolve("Ensemble/Moved/01 - One.flac")
        val scanner = com.legitimateapps.dulcet.server.scan.Scanner(ctx.db, music, com.legitimateapps.dulcet.server.scan.Probe(Fixtures.ffprobe), firstPart = 1, afterCatalogCommit = {
            shown += ctx.db.read { long("SELECT COUNT(*) FROM track") }
            if (first == null) {
                first = ctx.db.read { string("SELECT id FROM track WHERE title = 'One'") }
                Files.createDirectories(moved.parent)
                Files.move(music.resolve("Ensemble/Shared Record/Disc 1/01 - One.flac"), moved)
            }
        })
        scanner.scan()
        assertEquals(first, ctx.db.read { string("SELECT id FROM track WHERE path = 'Ensemble/Moved/01 - One.flac'") })
        assertEquals(3, shown.size, "the rest still comes in parts: $shown")
        assertEquals(5L, shown.last())
    }

    @Test
    fun rescansAreIncrementalAndKeepIds() {
        seed()
        ctx.scanner.scan()
        val ids = ctx.db.read { query("SELECT path, id FROM track") { it.string("path") to it.string("id") }.toMap() }
        assertEquals(ScanResultCounts(0, 0, 0, 5), counts(ctx.scanner.scan()!!), "an unchanged folder probes nothing")

        val changed = music.resolve("Mix/02 - B.mp3")
        Fixtures.track(changed, tags = mapOf("title" to "B", "artist" to "Other", "album" to "Mix", "compilation" to "1", "genre" to "Jazz"))
        Files.setLastModifiedTime(changed, FileTime.fromMillis(System.currentTimeMillis() + 5_000))
        Files.delete(music.resolve("Loose/untagged.ogg"))
        Fixtures.track(music.resolve("Mix/03 - C.mp3"), tags = mapOf("title" to "C", "artist" to "Other", "album" to "Mix", "compilation" to "1"))
        assertEquals(ScanResultCounts(1, 1, 1, 3), counts(ctx.scanner.scan()!!))

        val after = ctx.db.read { query("SELECT path, id FROM track") { it.string("path") to it.string("id") }.toMap() }
        assertEquals(ids["Mix/02 - B.mp3"], after["Mix/02 - B.mp3"], "a retagged file keeps its id")
        assertNull(after["Loose/untagged.ogg"])
        ctx.db.read {
            assertEquals("Jazz", string("SELECT genre FROM track_genre WHERE track_id = ?", after["Mix/02 - B.mp3"]))
            assertEquals(0L, long("SELECT COUNT(*) FROM album WHERE name = ?", UNKNOWN_ALBUM), "an album whose last file vanished goes")
            assertNotNull(string("SELECT value FROM meta WHERE key = 'last_scan'"))
        }
    }

    @Test
    fun embeddedPictureAndLyricsAreRead() {
        val picture = root.resolve("pic.jpg").also { Fixtures.jpeg(it, 64) }
        Fixtures.track(music.resolve("Art/01 - Pic.mp3"), tags = mapOf("title" to "Pic", "artist" to "P", "album" to "Art", "lyrics-eng" to "[00:02.00]sung"), picture = picture)
        ctx.scanner.scan()
        ctx.db.read {
            assertTrue(single("SELECT has_embedded_art FROM track WHERE title = 'Pic'") { it.bool("has_embedded_art") }!!)
        }
        val id = ctx.db.read { string("SELECT id FROM track WHERE title = 'Pic'")!! }
        val art = ctx.artwork.image("mf-$id", null)!!
        assertEquals("image/jpeg", art.contentType)
        val lyrics = ctx.lyrics.forTrack(id)!!
        assertEquals(1, lyrics.size, "embedded lyrics found: $lyrics")
        assertEquals(2000L, lyrics.single().lines.single().startMillis)
    }

    @Test fun retagKeepsExistingIdsAndAllUserData() {
        val file = music.resolve("song.flac")
        Fixtures.track(file, tags = mapOf("title" to "Typo", "album" to "Old"))
        ctx.scanner.scan()
        val user = ctx.users.create("reader", "pw", false)
        val id = ctx.db.read { string("SELECT id FROM track")!! }
        val album = ctx.db.read { string("SELECT id FROM album")!! }
        ctx.db.write {
            for ((type, item) in listOf("song" to id, "album" to album)) {
                execute("INSERT INTO annotation VALUES (?,?,?,123,4,7,456)", user.id, type, item)
                execute("INSERT INTO library_item VALUES (?,?,?,123)", user.id, type, item)
            }
            execute("INSERT INTO playlist VALUES ('pl',?,'Mine','',0,1,1)", user.id)
            execute("INSERT INTO playlist_track VALUES ('pl',0,?)", id)
            execute("INSERT INTO lyrics_cache VALUES (?,'test','found',NULL,'cached',1)", id)
        }
        Fixtures.track(file, tags = mapOf("title" to "Corrected", "album" to "New"))
        Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis() + 5000))
        ctx.scanner.scan()
        assertEquals(id, ctx.db.read { string("SELECT id FROM track") })
        val newAlbum = ctx.db.read { string("SELECT id FROM album")!! }
        ctx.db.read {
            for ((type, item) in listOf("song" to id, "album" to newAlbum)) {
                assertEquals(4L, long("SELECT rating FROM annotation WHERE item_type = ? AND item_id = ?", type, item))
                assertEquals(7L, long("SELECT play_count FROM annotation WHERE item_type = ? AND item_id = ?", type, item))
                assertEquals(123L, long("SELECT starred FROM annotation WHERE item_type = ? AND item_id = ?", type, item))
                assertEquals(1L, long("SELECT COUNT(*) FROM library_item WHERE item_type = ? AND item_id = ?", type, item))
            }
            assertEquals(id, string("SELECT track_id FROM playlist_track"))
            assertEquals("cached", string("SELECT plain FROM lyrics_cache WHERE track_id = ?", id))
        }
    }

    private fun credit(artist: String, album: String) {
        put("Record/01.flac", 0.4, song + mapOf("artist" to artist, "album" to album))
        ctx.scanner.scan(force = false)
    }

    @Test fun mixedTagsKeepOneArtistAndAlbumInEitherOrder() {
        for (n in 1..2) {
            for (tagged in 1..2) {
                val tags = mapOf("artist" to "Act $tagged", "album" to "One")
                put("$tagged/$n.flac", 0.2, if (tagged == n) tags + ("MUSICBRAINZ_ARTISTID" to "id-$tagged") else tags)
            }
            ctx.scanner.scan()
            ctx.db.read {
                assertEquals(listOf(n, n), query("SELECT song_count FROM artist") { it.int("song_count") })
                assertEquals(listOf(n, n), query("SELECT song_count FROM album") { it.int("song_count") })
                assertEquals(0L, long("SELECT COUNT(*) FROM track WHERE artist_id<>album_artist_id"))
            }
        }
        val head = ctx.journal.head()
        ctx.db.write { execute("DELETE FROM meta WHERE key='credit_groups_v3'") }
        assertEquals(4, ctx.scanner.scan(false)!!.unchanged)
        assertEquals(0L, ctx.db.read { long("SELECT COUNT(*) FROM api_journal WHERE seq>? AND type IN ('artist','album','track')", head) })
    }

    private fun tagged(album: String, n: Int, name: String, id: String?) {
        val tags = mapOf("artist" to name, "album_artist" to name, "album" to album, "track" to "$n")
        put("$album/$n.flac", 0.2, if (id == null) tags else tags + ("MUSICBRAINZ_ARTISTID" to (people[id] ?: id)))
    }

    private val people = mapOf("a" to "0a0a0a0a-0000-4000-8000-000000000001", "b" to "0b0b0b0b-0000-4000-8000-000000000002")

    @Test fun onlyAMusicBrainzIdSaysWhoSomebodyIs() {
        tagged("One", 1, "Same", "a")
        tagged("Two", 1, "Same", "5f7VJjfbwm532GiveGC0ZK")
        tagged("Three", 1, "Same", people.values.joinToString("/"))
        tagged("Mix One", 1, "Various Artists", "a")
        tagged("Mix Two", 1, "Various Artists", "b")
        ctx.scanner.scan()
        assertEquals(listOf(2, 3), ctx.db.read { query("SELECT song_count FROM artist ORDER BY song_count") { it.int("song_count") } })
    }

    @Test fun onlyUnambiguousNamesShareAnIdAcrossParts() {
        tagged("A", 1, "First", "a")
        tagged("B", 1, "Alias", "a")
        tagged("B", 2, "Alias", null)
        tagged("C", 1, "Duo;Guest", "a")
        com.legitimateapps.dulcet.server.scan.Scanner(ctx.db, music, com.legitimateapps.dulcet.server.scan.Probe(Fixtures.ffprobe),
            firstPart = 1).scan()
        fun artists() = ctx.db.read { query("SELECT song_count FROM artist ORDER BY song_count") { it.int("song_count") } }
        assertEquals(listOf(1, 1, 3), artists())
        tagged("A", 2, "First", "b")
        ctx.scanner.scan()
        assertEquals(listOf(1, 1, 2, 2), artists(), "a conflicting name no longer lends its id to the alias")
    }

    @Test fun onlyWholeAlbumsSeparateNamesAndALaterSongCanReuniteThem() {
        for (n in 1..3) tagged("One", n, "Same", "a")
        tagged("Mixed", 1, "Same", "b")
        tagged("Mixed", 2, "Same", null)
        ctx.scanner.scan()
        val original = ctx.db.read { string("SELECT id FROM artist")!! }
        assertEquals(5L, ctx.db.read { long("SELECT song_count FROM artist WHERE id=?", original) })
        tagged("Two", 1, "Same", "b")
        ctx.scanner.scan()
        val other = ctx.db.read {
            val id = string("SELECT artist_id FROM track WHERE album='Two'")!!
            assertTrue(id != original)
            assertEquals(original, string("SELECT artist_id FROM track WHERE path='Mixed/2.flac'"))
            assertEquals(0L, long("SELECT COUNT(*) FROM track WHERE artist_id<>album_artist_id"))
            id
        }
        for (n in 2..3) tagged("Two", n, "Same", "b")
        ctx.scanner.scan()
        ctx.db.read {
            assertEquals(other, string("SELECT artist_id FROM track WHERE path='Mixed/2.flac'"))
            assertEquals(original, string("SELECT artist_id FROM track WHERE album='One'"))
        }
        val user = ctx.users.create("reader", "pw", false)
        ctx.db.write { execute("INSERT INTO annotation VALUES (?,'artist',?,123,4,7,456)", user.id, original) }
        tagged("Two", 4, "Same", null)
        ctx.scanner.scan()
        ctx.scanner.scan()
        ctx.db.read {
            assertEquals(9L, long("SELECT song_count FROM artist WHERE id=?", other))
            assertEquals(7L, long("SELECT play_count FROM annotation WHERE item_id=? AND starred=123 AND rating=4", other))
            assertEquals(1L, long("SELECT COUNT(*) FROM api_journal WHERE type='artist' AND id=? AND reason='merged'", original))
        }
    }

    @Test fun marksFoldOnlyOnLatinLetters() {
        val names = listOf("か", "が", "か\u3099", "A", "Å", "А", "Peña Band", " PENA   band ", "Nörth", "North")
        for ((i, name) in names.withIndex()) put("$i/song.flac", 0.2, mapOf("artist" to name, "album" to "One"))
        ctx.scanner.scan()
        ctx.db.read {
            val ids = query("SELECT parent_dir,artist_id FROM track") { it.string("parent_dir").toInt() to it.string("artist_id") }.toMap()
            assertEquals(6, ids.values.toSet().size)
            assertEquals(6L, long("SELECT COUNT(*) FROM album"))
            assertEquals(2L, long("SELECT COUNT(*) FROM artist WHERE search='か'"))
            assertEquals(ids[1], ids[2])
            assertEquals(ids[3], ids[4])
            assertTrue(ids[3] != ids[5])
            assertEquals(ids[6], ids[7])
            assertEquals(ids[8], ids[9])
        }
    }

    @Test fun theFirstUnchangedScanSeparatesOldCreditsWithoutLosingTheSavedArtist() {
        for (n in 1..2) put("$n/song.flac", 0.2, mapOf("artist" to "か", "album" to "One"))
        ctx.scanner.scan()
        val user = ctx.users.create("reader", "pw", false)
        val old = ctx.db.read { string("SELECT id FROM artist")!! }
        ctx.db.write {
            execute("INSERT INTO annotation VALUES (?,'artist',?,123,4,7,456)", user.id, old)
            execute("UPDATE track SET artist='が',album_artist='が' WHERE parent_dir='2'")
            execute("UPDATE track_artist SET name='が' WHERE track_id IN (SELECT id FROM track WHERE parent_dir='2')")
            execute("DELETE FROM meta WHERE key=?", "credit_groups_v3")
        }
        assertEquals(2, ctx.scanner.scan(false)!!.unchanged)
        ctx.db.read {
            assertEquals(2L, long("SELECT COUNT(*) FROM artist"))
            assertEquals(2L, long("SELECT COUNT(*) FROM album"))
            assertEquals(7L, long("SELECT play_count FROM annotation JOIN artist ON item_id=id WHERE id=? AND starred=123", old))
        }
    }

    @Test fun aCompilationKeepsTheOldFavouriteAndNeverTakesAnotherFoldersSongs() {
        fun performer(folder: String, n: Int, track: Int) =
            put("$folder/$n.flac", 0.2 + n * 0.1, mapOf("album" to "Greatest Hits", "artist" to "Act $n", "track" to "$track"))
        performer("First", 1, 1)
        performer("First", 2, 1)
        ctx.scanner.scan()
        val albums = ctx.db.read { query("SELECT id FROM api_album_issued ORDER BY ordinal") { it.string("id") } }
        assertEquals(2, albums.size, "two track ones contradict a compilation")
        val user = ctx.users.create("reader", "pw", false)
        ctx.db.write {
            execute("INSERT INTO annotation VALUES (?,'album',?,123,4,7,456)", user.id, albums.last())
            // An earlier scan stored the two performers as album artists and no tag provenance.
            execute("DELETE FROM track_album_credit")
            execute("DELETE FROM meta WHERE key='credit_groups_v3'")
            execute("UPDATE track SET track_no=2 WHERE path='First/2.flac'")
        }
        assertEquals(2, ctx.scanner.scan(false)!!.unchanged)
        performer("Second", 1, 1)
        performer("Second", 2, 2)
        ctx.scanner.scan()
        ctx.db.read {
            assertEquals(2L, long("SELECT COUNT(*) FROM album WHERE compilation=1 AND song_count=2 AND album_artist=?", VARIOUS_ARTISTS))
            assertEquals(2L, long("SELECT COUNT(DISTINCT album_id) FROM track"))
            assertEquals(1L, long("SELECT COUNT(DISTINCT album_id) FROM track WHERE parent_dir='First'"))
            assertEquals(albums.first(), string("SELECT album_id FROM track WHERE parent_dir='First'"))
            assertEquals(albums.first(), string("SELECT item_id FROM annotation WHERE starred=123 AND play_count=7"))
            assertEquals("merged", string("SELECT reason FROM api_identity WHERE id=?", albums.last()))
        }
    }

    @Test fun aLaterPartCanCompleteOrContradictACompilation() {
        for (n in 1..4) put("Mix/$n.flac", 0.2, mapOf("album" to "Mix", "artist" to "Act $n", "track" to ((n - 1) % 3 + 1).toString()))
        val counts = mutableListOf<Long>()
        com.legitimateapps.dulcet.server.scan.Scanner(ctx.db, music, com.legitimateapps.dulcet.server.scan.Probe(Fixtures.ffprobe),
            firstPart = 1, afterCatalogCommit = {
                counts.add(ctx.db.read { long("SELECT COUNT(*) FROM track WHERE compilation=1") })
            }).scan()
        assertEquals(listOf(0L, 3L, 0L), counts)
        assertEquals(4L, ctx.db.read { long("SELECT COUNT(*) FROM album") })
    }

    @Test fun untaggedRecordingsBelongToTheirOwnFolders() {
        for (path in listOf("First/1.flac", "First/2.flac", "Second/1.flac")) put(path, 0.2, emptyMap())
        ctx.scanner.scan()
        ctx.db.read {
            assertEquals(listOf(1, 2), query("SELECT song_count FROM album WHERE name=? ORDER BY song_count", UNKNOWN_ALBUM) { it.int("song_count") })
            assertEquals(1L, long("SELECT COUNT(DISTINCT album_id) FROM track WHERE parent_dir='First'"))
        }
        val user = ctx.users.create("reader", "pw", false)
        ctx.db.write {
            val old = string("SELECT album_id FROM track WHERE parent_dir='Second'")!!
            execute("UPDATE track SET album_id=?", old)
            execute("DELETE FROM album_artist WHERE album_id<>?", old)
            execute("DELETE FROM album WHERE id<>?", old)
            execute("DELETE FROM api_group_identity WHERE type='album'")
            execute("INSERT INTO api_group_identity VALUES('album',?,?)", Ids.of("album", fold(UNKNOWN_ARTIST), fold(UNKNOWN_ALBUM)), old)
            execute("INSERT INTO annotation VALUES (?,'album',?,123,4,7,456)", user.id, old)
            execute("DELETE FROM meta WHERE key='credit_groups_v3'")
        }
        assertEquals(3, ctx.scanner.scan(false)!!.unchanged)
        ctx.db.read {
            assertEquals(2L, long("SELECT COUNT(*) FROM album"))
            assertEquals("First", string("SELECT parent_dir FROM track JOIN annotation ON album_id=item_id WHERE starred=123 AND rating=4 AND play_count=7"))
        }
    }

    @Test fun aLaterAlbumCanUseTheFormerArtistAndTitle() {
        credit("First", "Original")
        val ids = ctx.db.read { string("SELECT artist_id FROM track") to string("SELECT album_id FROM track") }
        credit("Corrected", "Renamed")
        put("Another/01.flac", 0.6, song + mapOf("artist" to "First", "album" to "Original"))
        ctx.scanner.scan()
        ctx.db.read {
            assertEquals(ids.first, string("SELECT id FROM artist WHERE name='Corrected'"))
            assertEquals(ids.second, string("SELECT id FROM album WHERE name='Renamed'"))
            assertEquals(2L, long("SELECT COUNT(DISTINCT artist_id) FROM track"))
            assertEquals(2L, long("SELECT COUNT(DISTINCT album_id) FROM track"))
        }
    }

    @Test fun theFirstScanRetiresOldNamesBeforeANewRecordUsesThem() {
        credit("First", "Original")
        val keys = ctx.db.read { query("SELECT type,key,id FROM api_group_identity") { listOf(it.string("type"), it.string("key"), it.string("id")) } }
        credit("Corrected", "Renamed")
        ctx.db.write { batch("INSERT OR IGNORE INTO api_group_identity VALUES(?,?,?)", keys) }
        put("Another/01.flac", 0.6, song + mapOf("artist" to "First", "album" to "Original"))
        ctx.scanner.scan()
        ctx.db.read {
            assertEquals(2L, long("SELECT COUNT(DISTINCT artist_id) FROM track"))
            assertEquals(2L, long("SELECT COUNT(DISTINCT album_id) FROM track"))
        }
    }

    @Test fun aCorrectedArtistKeepsItsIdWhileItsFolderIsAway() {
        putAnother()
        credit("First", "Original")
        fun ids() = ctx.db.read { single("SELECT artist_id,album_id FROM track WHERE path='Record/01.flac'") { it.string("artist_id") to it.string("album_id") } }
        val before = assertNotNull(ids())
        credit("Corrected", "Renamed")
        Files.move(music.resolve("Record"), root.resolve("away"))
        ctx.scanner.scan()
        assertNull(ids())
        Files.move(root.resolve("away"), music.resolve("Record"))
        put("Another/01.flac", 0.6, song + mapOf("artist" to "First", "album" to "Original"))
        ctx.scanner.scan()
        assertEquals(before, ids())
        assertEquals(3L, ctx.db.read { long("SELECT COUNT(*) FROM artist") })
    }

    @Test fun favouritesStayWithTheCorrectedArtist() {
        credit("First", "Original")
        val user = ctx.users.create("reader", "pw", false)
        val id = ctx.db.read { string("SELECT id FROM artist")!! }
        ctx.db.write { execute("INSERT INTO annotation VALUES (?,'artist',?,123,4,7,456)", user.id, id) }
        credit("Corrected", "Renamed")
        put("Another/01.flac", 0.6, song + mapOf("artist" to "First", "album" to "Original"))
        ctx.scanner.scan()
        ctx.db.read {
            assertEquals("Corrected", string("""SELECT name FROM artist JOIN annotation ON item_id=id
                WHERE item_type='artist' AND user_id=? AND starred=123 AND rating=4 AND play_count=7""", user.id))
            assertEquals(1L, long("SELECT COUNT(*) FROM track WHERE artist_id=?", id))
        }
    }

    @Test fun missingAndSuddenlyEmptyRootsKeepCatalogAndScanClock() {
        Fixtures.track(music.resolve("song.flac"))
        ctx.scanner.scan()
        val stamp = ctx.lastScanMillis()
        Files.move(music, root.resolve("unmounted"))
        ctx.scanner.scan()
        assertEquals(1L, ctx.db.read { long("SELECT COUNT(*) FROM track") })
        assertEquals(stamp, ctx.lastScanMillis())
        Files.createDirectory(music)
        ctx.scanner.scan(force = false)
        assertEquals(1L, ctx.db.read { long("SELECT COUNT(*) FROM track") })
        assertEquals(stamp, ctx.lastScanMillis())
    }

    private fun fingerprint(path: String) = ctx.db.read { string("SELECT fingerprint FROM track_identity WHERE path = ?", path) }

    @Test fun replacedAudioOfTheSameSongKeepsItsIdAndUserData() {
        // A library manager's quality upgrade or re-download rewrites a song in place: same path, same
        // title, different audio. The song must keep its id, so playlists, stars, plays and My Library
        // still hold it.
        val relative = "Kali Uchis/Por vida (2015)/Kali Uchis - Por vida - 02 - Call Me.flac"
        val file = music.resolve(relative)
        val tags = mapOf("title" to "Call Me", "artist" to "Kali Uchis", "album" to "Por vida", "track" to "2")
        Fixtures.track(file, seconds = 1.0, tags = tags)
        ctx.scanner.scan()
        val user = ctx.users.create("reader", "pw", false)
        val id = ctx.db.read { string("SELECT id FROM track")!! }
        val before = fingerprint(relative)
        ctx.db.write {
            execute("INSERT INTO annotation VALUES (?,?,?,123,4,7,456)", user.id, "song", id)
            execute("INSERT INTO library_item VALUES (?,?,?,123)", user.id, "song", id)
            execute("INSERT INTO playlist VALUES ('pl',?,'Mine','',0,1,1)", user.id)
            execute("INSERT INTO playlist_track VALUES ('pl',0,?)", id)
            execute("INSERT INTO lyrics_cache VALUES (?,'test','found',NULL,'cached',1)", id)
        }
        // An upgrade is often another release of the same recording, so the release id changes too; the
        // length moves a little (another master or encoder delay), within the same-song tolerance.
        Fixtures.track(file, seconds = 1.2, tags = tags + ("MUSICBRAINZ_ALBUMID" to "6a9cdf2b-0000-4000-8000-0000000000aa"))
        Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis() + 5000))
        ctx.scanner.scan()
        val after = fingerprint(relative)
        assertTrue(before != null && before.startsWith("packet-sha256:") && after != null && after != before,
            "the test must replace the audio, not only the tags: $before -> $after")
        assertEquals(id, ctx.db.read { string("SELECT id FROM track WHERE path = ?", relative) }, "a replaced file of the same song keeps its id")
        ctx.db.read {
            assertEquals(id, string("SELECT track_id FROM playlist_track WHERE playlist_id = 'pl'"))
            assertEquals(7L, long("SELECT play_count FROM annotation WHERE item_type = 'song' AND item_id = ?", id))
            assertEquals(1L, long("SELECT COUNT(*) FROM library_item WHERE item_type = 'song' AND item_id = ?", id))
            assertEquals(0L, long("SELECT COUNT(*) FROM lyrics_cache WHERE track_id = ?", id), "lyrics timed for the old audio are looked up again")
        }
    }

    @Test fun aFormatUpgradeInTheSameFolderKeepsTheSongsIdAndUserData() {
        // A library manager replaces an MP3 with a FLAC of the same song: a new file name in the same
        // folder, and the old file gone by the next scan. The song keeps its id, plays, playlist entry
        // and added date.
        val folder = "Kali Uchis/Por vida (2015)"
        val tags = mapOf("title" to "Call Me", "artist" to "Kali Uchis", "album" to "Por vida", "track" to "2")
        val mp3 = music.resolve("$folder/02 - Call Me.mp3")
        Fixtures.track(mp3, seconds = 1.0, tags = tags)
        ctx.scanner.scan()
        val user = ctx.users.create("reader", "pw", false)
        val (id, created) = ctx.db.read { single("SELECT id, created FROM track") { it.string("id") to it.long("created") }!! }
        ctx.db.write {
            execute("INSERT INTO annotation VALUES (?,?,?,123,4,7,456)", user.id, "song", id)
            execute("INSERT INTO playlist VALUES ('pl',?,'Mine','',0,1,1)", user.id)
            execute("INSERT INTO playlist_track VALUES ('pl',0,?)", id)
            execute("INSERT INTO lyrics_cache VALUES (?,'test','found',NULL,'cached',1)", id)
        }
        Files.delete(mp3)
        Fixtures.track(music.resolve("$folder/02 - Call Me.flac"), seconds = 1.2, tags = tags)
        ctx.scanner.scan()
        ctx.db.read {
            assertEquals(1L, long("SELECT COUNT(*) FROM track"), "the MP3's row is gone and the FLAC's is the only one")
            assertEquals(id, string("SELECT id FROM track WHERE path = ?", "$folder/02 - Call Me.flac"), "the upgraded file keeps the song's id")
            assertEquals(created, long("SELECT created FROM track WHERE id = ?", id), "and its added date")
            assertEquals(id, string("SELECT track_id FROM playlist_track WHERE playlist_id = 'pl'"))
            assertEquals(7L, long("SELECT play_count FROM annotation WHERE item_type = 'song' AND item_id = ?", id))
            assertEquals(0L, long("SELECT COUNT(*) FROM lyrics_cache WHERE track_id = ?", id), "lyrics timed for the old audio are looked up again")
            assertEquals(0L, long("SELECT COUNT(*) FROM track_identity WHERE path = ?", "$folder/02 - Call Me.mp3"), "the old file's identity went with its id")
        }
    }

    @Test fun aFormatUpgradeKeepsTheSongWhenAccentsAreEncodedDifferently() {
        val tags = mapOf("title" to "Été", "artist" to "Chœur boréal", "album" to "Rêve", "track" to "1")
        val mp3 = music.resolve("Set/01.mp3")
        Fixtures.track(mp3, seconds = 1.0, tags = tags)
        ctx.scanner.scan()
        val id = ctx.db.read { string("SELECT id FROM track")!! }
        Files.delete(mp3)
        Fixtures.track(music.resolve("Set/01.flac"), seconds = 1.2, tags = tags + mapOf(
            "title" to "E\u0301te\u0301", "artist" to "Chœur bore\u0301al", "album" to "Re\u0302ve"))
        ctx.scanner.scan()
        assertEquals(id, ctx.db.read { string("SELECT id FROM track WHERE path='Set/01.flac'") })
    }

    @Test fun aRenameWithTheSameAudioKeepsItsIdAndLyrics() {
        val tags = mapOf("title" to "Call Me", "artist" to "Kali Uchis", "album" to "Por vida", "track" to "2")
        Fixtures.track(music.resolve("Kali Uchis/Por vida (2015)/02 Call Me.flac"), seconds = 1.0, tags = tags)
        ctx.scanner.scan()
        val id = ctx.db.read { string("SELECT id FROM track")!! }
        ctx.db.write { execute("INSERT INTO lyrics_cache VALUES (?,'test','found',NULL,'cached',1)", id) }
        Files.move(music.resolve("Kali Uchis/Por vida (2015)/02 Call Me.flac"), music.resolve("Kali Uchis/Por vida (2015)/02 - Call Me.flac"))
        ctx.scanner.scan()
        assertEquals(id, ctx.db.read { string("SELECT id FROM track WHERE path = ?", "Kali Uchis/Por vida (2015)/02 - Call Me.flac") }, "a rename is a move")
        assertEquals(1L, ctx.db.read { long("SELECT COUNT(*) FROM lyrics_cache WHERE track_id = ?", id) }, "the same audio keeps its lyrics")
    }

    @Test fun aMovedFileKeepsItsIdWhenAnUpgradeOfTheSameSongArrivesBesideIt() {
        // The renamed MP3 still has its audio, so it is a move; the new FLAC is the one that is new,
        // whichever the scan reads first.
        val folder = "Kali Uchis/Por vida (2015)"
        val tags = mapOf("title" to "Call Me", "artist" to "Kali Uchis", "album" to "Por vida", "track" to "2")
        Fixtures.track(music.resolve("$folder/01 - Call Me.mp3"), seconds = 1.0, tags = tags)
        ctx.scanner.scan()
        val id = ctx.db.read { string("SELECT id FROM track")!! }
        Files.move(music.resolve("$folder/01 - Call Me.mp3"), music.resolve("$folder/01 - Call Me_old.mp3"))
        Fixtures.track(music.resolve("$folder/01 - Call Me.flac"), seconds = 1.2, tags = tags)
        ctx.scanner.scan()
        ctx.db.read {
            assertEquals(id, string("SELECT id FROM track WHERE path = ?", "$folder/01 - Call Me_old.mp3"), "the moved file keeps its id")
            assertTrue(string("SELECT id FROM track WHERE path = ?", "$folder/01 - Call Me.flac") != id, "the new file is a new song")
        }
    }

    @Test fun oneVanishedSongWithTwoSameSongArrivalsGivesItsIdToNeither() {
        val folder = "Kali Uchis/Por vida (2015)"
        val tags = mapOf("title" to "Call Me", "artist" to "Kali Uchis", "album" to "Por vida", "track" to "2")
        Fixtures.track(music.resolve("$folder/02 - Call Me.mp3"), seconds = 1.0, tags = tags)
        ctx.scanner.scan()
        val id = ctx.db.read { string("SELECT id FROM track")!! }
        Files.delete(music.resolve("$folder/02 - Call Me.mp3"))
        Fixtures.track(music.resolve("$folder/02 - Call Me (Alt).flac"), seconds = 1.1, tags = tags)
        Fixtures.track(music.resolve("$folder/02 - Call Me.flac"), seconds = 1.2, tags = tags)
        ctx.scanner.scan()
        val ids = ctx.db.read { query("SELECT id FROM track") { it.string("id") } }
        assertEquals(2, ids.size)
        assertTrue(id !in ids, "with two candidates neither is plainly the vanished song: $id in $ids")
    }

    @Test fun aSongWithNoTrackNumberNeverCarriesAnId() {
        val folder = "Artist/Demos"
        val tags = mapOf("title" to "Untitled", "artist" to "Artist", "album" to "Demos")
        Fixtures.track(music.resolve("$folder/Untitled.mp3"), seconds = 1.0, tags = tags)
        ctx.scanner.scan()
        val id = ctx.db.read { string("SELECT id FROM track")!! }
        Files.delete(music.resolve("$folder/Untitled.mp3"))
        Fixtures.track(music.resolve("$folder/Untitled.flac"), seconds = 1.2, tags = tags)
        ctx.scanner.scan()
        val now = ctx.db.read { string("SELECT id FROM track") }
        assertTrue(now != null && now != id, "nothing places a song with no track number: $id -> $now")
    }

    @Test fun aDifferentSongReplacingAVanishedFileInItsFolderGetsANewId() {
        val folder = "Artist/Album"
        Fixtures.track(music.resolve("$folder/01 - First.mp3"), seconds = 1.0,
            tags = mapOf("title" to "First", "artist" to "Artist", "album" to "Album", "track" to "1"))
        ctx.scanner.scan()
        val id = ctx.db.read { string("SELECT id FROM track")!! }
        Files.delete(music.resolve("$folder/01 - First.mp3"))
        Fixtures.track(music.resolve("$folder/01 - Other.flac"), seconds = 1.0,
            tags = mapOf("title" to "Other", "artist" to "Artist", "album" to "Album", "track" to "1"))
        ctx.scanner.scan()
        val now = ctx.db.read { string("SELECT id FROM track WHERE path = ?", "$folder/01 - Other.flac") }
        assertTrue(now != null && now != id, "another song in the vanished file's place is a new song: $id -> $now")
    }

    private val song = mapOf("title" to "Two", "artist" to "Artist", "album" to "Album", "track" to "2")
    private fun put(path: String, seconds: Double, tags: Map<String, String> = song) = Fixtures.track(music.resolve(path), seconds = seconds, tags = tags)
    private fun drop(path: String) = Files.delete(music.resolve(path))
    private fun idAt(path: String) = ctx.db.read { string("SELECT id FROM track WHERE path = ?", path) }
    private fun remembered() = ctx.db.read { query("SELECT id FROM track_vanished_v1") { it.string("id") }.toSet() }

    /** Keeps the music folder from being empty, which a scan refuses. */
    private fun putAnother() = put("Other/Other/01.flac", 1.0, mapOf("title" to "Other", "artist" to "Other", "album" to "Other", "track" to "1"))

    /** One song scanned in, then its file gone by the next scan. */
    private fun vanished(path: String = "A/02.mp3", seconds: Double = 1.0, tags: Map<String, String> = song): String {
        putAnother()
        put(path, seconds, tags)
        ctx.scanner.scan()
        val id = idAt(path)!!
        drop(path)
        ctx.scanner.scan()
        assertNull(idAt(path))
        return id
    }

    @Test fun aReplacementOfAnotherLengthInTheSameFolderKeepsTheId() {
        put("A/02.mp3", 9.0)
        ctx.scanner.scan()
        val id = idAt("A/02.mp3")
        drop("A/02.mp3")
        put("A/02.flac", 1.0)
        ctx.scanner.scan()
        assertEquals(id, idAt("A/02.flac"))
        put("A/02.flac", 7.0)
        Files.setLastModifiedTime(music.resolve("A/02.flac"), FileTime.fromMillis(System.currentTimeMillis() + 5000))
        ctx.scanner.scan()
        assertEquals(id, idAt("A/02.flac"), "and so does one written over the same file name")
    }

    @Test fun theSameSongInAnotherFolderKeepsItsIdOnlyWhenTheLengthAgrees() {
        val second = song + mapOf("title" to "Second", "track" to "3")
        put("A/02.mp3", 1.0)
        put("A/03.mp3", 1.0, second)
        ctx.scanner.scan()
        val (id, other) = idAt("A/02.mp3") to idAt("A/03.mp3")
        drop("A/02.mp3"); drop("A/03.mp3")
        put("B/02.flac", 1.2)
        put("B/03.flac", 9.0, second)
        ctx.scanner.scan()
        assertEquals(id, idAt("B/02.flac"))
        assertTrue(idAt("B/03.flac") != other, "another length in another folder may be another recording")
        assertEquals(setOf(other), remembered(), "the song that was not found is still remembered")
    }

    @Test fun aSongThatComesBackInALaterScanTakesItsIdUnderBothRules() {
        val id = vanished()
        ctx.scanner.scan(force = false)
        put("A/02.flac", 9.0)
        ctx.scanner.scan(force = false)
        assertEquals(id, idAt("A/02.flac"), "same folder, any length")
        assertEquals(emptySet(), remembered(), "an entry that was used is forgotten")
        drop("A/02.flac")
        ctx.scanner.scan()
        put("B/02.mp3", 9.2)
        ctx.scanner.scan()
        assertEquals(id, idAt("B/02.mp3"), "another folder, same length")
    }

    @Test fun anAlbumEmptiedAndRefilledDaysLaterKeepsEverythingThatPointedAtIt() {
        putAnother()
        val songs = (1..3).associate { "%02d".format(it) to mapOf("title" to "Song $it", "artist" to "Artist", "album" to "Album", "track" to "$it") }
        val release = "MUSICBRAINZ_ALBUMID" to "6a9cdf2b-0000-4000-8000-0000000000bb"
        songs.forEach { (name, tags) -> put("Album/$name.mp3", 1.0 + name.toInt() / 10.0, tags + release) }
        ctx.scanner.scan()
        val ids = songs.keys.associateWith { idAt("Album/$it.mp3")!! }
        val (album, created) = ctx.db.read { single("SELECT album_id, created FROM track WHERE id = ?", ids.getValue("01")) { it.string("album_id") to it.long("created") }!! }
        val user = ctx.users.create("reader", "pw", false)
        ctx.db.write {
            execute("INSERT INTO playlist VALUES ('pl',?,'Mine','',0,1,1)", user.id)
            (ids.values.map { "song" to it } + ("album" to album)).forEachIndexed { i, (type, id) ->
                execute("INSERT INTO annotation VALUES (?,?,?,123,4,7,456)", user.id, type, id)
                execute("INSERT INTO library_item VALUES (?,?,?,123)", user.id, type, id)
                if (type == "song") execute("INSERT INTO playlist_track VALUES ('pl',?,?)", i, id)
            }
        }
        val pointing = { ctx.db.read { listOf("annotation", "library_item", "playlist_track").map { table ->
            query("SELECT * FROM $table ORDER BY 1,2,3") { row -> (1..if (table == "annotation") 7 else if (table == "library_item") 4 else 3).map { row.stringOrNull(it) } }
        } } }
        val before = pointing()
        songs.keys.forEach { drop("Album/$it.mp3") }
        ctx.scanner.scan()
        ctx.db.write { execute("UPDATE track_vanished_v1 SET gone = gone - ?", 9 * 86_400_000L) }
        // The new copies arrive over two scans.
        fun refill(name: String) = put("Album/$name.flac", 1.5, songs.getValue(name) + release)
        refill("01"); refill("02")
        ctx.scanner.scan(force = false)
        refill("03")
        ctx.scanner.scan(force = false)
        assertEquals(ids, songs.keys.associateWith { idAt("Album/$it.flac") })
        assertEquals(before, pointing())
        ctx.db.read {
            assertEquals(listOf(album), query("SELECT DISTINCT album_id FROM track WHERE path LIKE 'Album/%'") { it.string("album_id") }, "the album has its id again")
            assertEquals(1L, long("SELECT COUNT(*) FROM album WHERE id = ?", album))
            assertEquals(created, long("SELECT created FROM track WHERE id = ?", ids.getValue("01")))
        }
        assertEquals(emptySet(), remembered())
    }

    @Test fun aClientThatSawTheSongDeletedGetsItAgain() = testApplication {
        putAnother()
        put("A/02.mp3", 1.0)
        ctx.scanner.scan()
        val id = idAt("A/02.mp3")!!
        val user = ctx.users.create("reader", "pw", false)
        ctx.db.write {
            execute("INSERT INTO playlist VALUES ('pl',?,'Mine','',0,1,1)", user.id)
            execute("INSERT INTO playlist_track VALUES ('pl',0,?)", id)
            execute("INSERT INTO api_queue_entry(user_id,id,item_id,position) VALUES(?,'entry',?,0)", user.id, id)
        }
        val token = ctx.apiAuth.bootstrapPersonal(user, setOf("catalog:read", "user:read"))
        application { dulcetModule(ctx) }
        suspend fun get(path: String) = client.get("/dulcet/v1/$path") { bearerAuth(token) }
        suspend fun feed(query: String) = Json.parseToJsonElement(get("sync/changes?types=track,playlist,queue&$query").bodyAsText()).jsonObject
        fun JsonObject.cursor() = getValue("nextCursor").jsonPrimitive.content
        fun JsonObject.change(id: String) = getValue("changes").jsonArray.map { it.jsonObject }.singleOrNull { it.getValue("id").jsonPrimitive.content == id }

        val start = feed("start=now").cursor()
        drop("A/02.mp3")
        ctx.scanner.scan()
        val gone = feed("cursor=$start")
        assertEquals("delete", gone.change(id)!!.getValue("op").jsonPrimitive.content)
        assertEquals(HttpStatusCode.Gone, get("tracks/$id").status)
        val away = get("playlists/pl/items")
        assertEquals(JsonNull, Json.parseToJsonElement(away.bodyAsText()).jsonObject.getValue("items").jsonArray.single().jsonObject["track"])

        put("A/02.flac", 1.2)
        ctx.scanner.scan()
        val back = feed("cursor=${gone.cursor()}")
        assertEquals("upsert", back.change(id)!!.getValue("op").jsonPrimitive.content)
        assertEquals("Two", back.change(id)!!.getValue("resource").jsonObject.getValue("title").jsonPrimitive.content)
        assertEquals("upsert", back.change("pl")?.getValue("op")?.jsonPrimitive?.content, "a playlist read meanwhile had an empty row")
        assertEquals("upsert", back.change("queue")?.getValue("op")?.jsonPrimitive?.content, "and so had a queue")
        assertEquals("upsert", feed("cursor=$start").change(id)!!.getValue("op").jsonPrimitive.content, "nor does a client that was offline see a delete")
        assertEquals(HttpStatusCode.OK, get("tracks/$id").status)
        assertTrue(get("playlists/pl/items").headers[HttpHeaders.ETag] != away.headers[HttpHeaders.ETag])
        assertEquals(0L, ctx.db.read { long("SELECT COUNT(*) FROM api_identity WHERE id = ? AND (reason IS NOT NULL OR deleted_at IS NOT NULL)", id) })
    }

    @Test fun playlistsCountAsChangedWhenASongDisappearsOrReturns() = testApplication {
        putAnother()
        put("A/02.mp3", 2.0)
        ctx.scanner.scan()
        val id = idAt("A/02.mp3")!!
        val user = ctx.users.create("reader", "pw", false)
        ctx.db.write {
            execute("INSERT INTO playlist VALUES ('pl',?,'Mine','',0,1,1)", user.id)
            execute("INSERT INTO playlist_track VALUES ('pl',0,?)", id)
            execute("INSERT INTO api_queue_entry(user_id,id,item_id,position) VALUES(?,'entry',?,0)", user.id, id)
        }
        val token = ctx.apiAuth.bootstrapPersonal(user, setOf("catalog:read", "user:read"))
        application { dulcetModule(ctx) }
        suspend fun playlistSet() = client.rest("getDulcetLibrary", user.name, "pw")["dulcetLibrary"]!!.jsonObject.getValue("playlistSet").jsonPrimitive.content
        suspend fun playlistEtag(path: String, match: String? = null) = client.get("/dulcet/v1/$path") {
            bearerAuth(token)
            if (match != null) header(HttpHeaders.IfNoneMatch, match)
        }

        val initialSet = playlistSet()
        val initialPlTag = playlistEtag("playlists/pl").headers[HttpHeaders.ETag]!!
        val initialItemsTag = playlistEtag("playlists/pl/items").headers[HttpHeaders.ETag]!!
        val cursorBefore = Json.parseToJsonElement(client.get("/dulcet/v1/sync/changes?types=playlist,queue&start=now") { bearerAuth(token) }.bodyAsText()).jsonObject.getValue("nextCursor").jsonPrimitive.content

        drop("A/02.mp3")
        ctx.scanner.scan()
        val goneSet = playlistSet()
        assertTrue(goneSet != initialSet, "playlistSet must change when a song disappears")
        assertEquals(0, client.rest("getPlaylists", user.name, "pw")["playlists"]!!.jsonObject["playlist"]!!.jsonArray.single().jsonObject["songCount"]!!.jsonPrimitive.int)
        val gonePl = playlistEtag("playlists/pl", initialPlTag)
        val goneItems = playlistEtag("playlists/pl/items", initialItemsTag)
        assertEquals(HttpStatusCode.OK, gonePl.status, "v1 playlist ETag must not stay 304 after disappearance")
        assertEquals(HttpStatusCode.OK, goneItems.status, "v1 playlist items ETag must not stay 304 after disappearance")
        val goneFeed = Json.parseToJsonElement(client.get("/dulcet/v1/sync/changes?types=playlist,queue&cursor=$cursorBefore") { bearerAuth(token) }.bodyAsText()).jsonObject
        val goneIds = goneFeed.getValue("changes").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content }.toSet()
        assertTrue("pl" in goneIds && "queue" in goneIds, "disappearance must journal playlist and queue: $goneIds")

        put("A/02.flac", 2.0)
        ctx.scanner.scan()
        val backSet = playlistSet()
        assertTrue(backSet != goneSet, "playlistSet must change when a song returns")
        assertEquals(1, client.rest("getPlaylists", user.name, "pw")["playlists"]!!.jsonObject["playlist"]!!.jsonArray.single().jsonObject["songCount"]!!.jsonPrimitive.int)
        assertEquals(HttpStatusCode.OK, playlistEtag("playlists/pl", gonePl.headers[HttpHeaders.ETag]).status)
        assertEquals(HttpStatusCode.OK, playlistEtag("playlists/pl/items", goneItems.headers[HttpHeaders.ETag]).status)
    }

    @Test fun aRememberedSongWithTwoArrivalsGoesToNeitherNorToALaterOne() {
        val id = vanished()
        put("B/02.flac", 1.1)
        put("C/02.flac", 1.2)
        ctx.scanner.scan()
        put("D/02.flac", 1.3)
        ctx.scanner.scan()
        assertTrue(id !in listOf("B", "C", "D").map { idAt("$it/02.flac") })
        assertEquals(emptySet(), remembered())
    }

    @Test fun twoVanishedSongsThatOneArrivalCouldBeAreBothLeftAlone() {
        putAnother()
        put("A/02.mp3", 1.0)
        put("B/02.mp3", 1.1)
        ctx.scanner.scan()
        val ids = listOf(idAt("A/02.mp3"), idAt("B/02.mp3"))
        drop("A/02.mp3"); drop("B/02.mp3")
        ctx.scanner.scan()
        put("C/02.flac", 1.2)
        ctx.scanner.scan()
        assertTrue(idAt("C/02.flac") !in ids)
    }

    @Test fun theSongsOwnFolderDecidesBeforeAnother() {
        putAnother()
        put("A/02.mp3", 1.0)
        put("B/02.mp3", 1.1)
        ctx.scanner.scan()
        val (a, b) = idAt("A/02.mp3") to idAt("B/02.mp3")
        drop("A/02.mp3"); drop("B/02.mp3")
        ctx.scanner.scan()
        put("A/02.flac", 1.2)
        put("B/02.flac", 1.3)
        ctx.scanner.scan()
        assertEquals(a to b, idAt("A/02.flac") to idAt("B/02.flac"))
    }

    @Test fun aRememberedSongWithoutTagsOrATrackNumberIsNotMatched() {
        val untagged = vanished("A/Song.mp3", tags = emptyMap())
        put("A/Song.flac", 1.0, emptyMap())
        val unnumbered = vanished("B/Song.mp3", tags = song - "track")
        put("B/Song.flac", 1.0, song - "track")
        ctx.scanner.scan()
        assertTrue(idAt("A/Song.flac") !in listOf(null, untagged))
        assertTrue(idAt("B/Song.flac") !in listOf(null, unnumbered))
    }

    @Test fun aRememberedSongsOwnAudioIsAMoveBeforeAnyReplacement() {
        put("A/02.mp3", 1.0)
        val copy = root.resolve("copy.mp3")
        Files.copy(music.resolve("A/02.mp3"), copy)
        val id = vanished()
        Files.createDirectories(music.resolve("B"))
        Files.copy(copy, music.resolve("B/02.mp3"))
        put("A/02.flac", 1.2)
        ctx.scanner.scan()
        assertEquals(id, idAt("B/02.mp3"))
        assertTrue(idAt("A/02.flac") !in listOf(null, id))
        assertEquals(emptySet(), remembered())
        // The id has a file, so another copy never takes it.
        put("C/02.flac", 1.1)
        ctx.scanner.scan()
        assertEquals(id, idAt("B/02.mp3"))
        assertTrue(idAt("C/02.flac") !in listOf(null, id))
    }

    @Test fun aFormatUpgradeSeenBeforeTheOldFileGoesNeverNeedsASecondId() {
        put("A/02.mp3", 1.0)
        ctx.scanner.scan()
        val id = idAt("A/02.mp3")!!
        val user = ctx.users.create("reader", "pw", false)
        ctx.db.write {
            execute("INSERT INTO annotation VALUES (?,'song',?,123,4,7,456)", user.id, id)
            execute("INSERT INTO playlist VALUES ('pl',?,'Mine','',0,1,1)", user.id)
            execute("INSERT INTO playlist_track VALUES ('pl',0,?)", id)
        }
        put("A/02.flac", 1.2)
        repeat(2) {
            ctx.scanner.scan(false)
            assertNull(idAt("A/02.flac"))
            assertEquals(id, idAt("A/02.mp3"))
        }
        drop("A/02.mp3")
        ctx.scanner.scan(false)
        assertEquals(id, idAt("A/02.flac"))
        assertEquals(7L, ctx.db.read { long("SELECT play_count FROM annotation JOIN playlist_track ON track_id=item_id WHERE item_id=? AND starred=123", id) })
    }

    @Test fun aSongWhoseFolderHasAnotherCopyIsNotRemembered() {
        put("A/02.mp3", 1.0)
        put("A/02.flac", 1.1)
        ctx.scanner.scan()
        val (old, kept) = idAt("A/02.mp3") to idAt("A/02.flac")
        drop("A/02.mp3")
        ctx.scanner.scan()
        assertEquals(emptySet(), remembered())
        drop("A/02.flac")
        put("A/02.ogg", 1.2)
        ctx.scanner.scan()
        assertTrue(old != kept)
        assertEquals(kept, idAt("A/02.ogg"), "the copy that was there last is the one replaced")
    }

    @Test fun aScanThatFailsHalfwayForgetsNothing() {
        val id = vanished()
        put("A/02.flac", 1.2)
        ctx.db.write { execute("CREATE TRIGGER broken BEFORE INSERT ON track BEGIN SELECT RAISE(ABORT,'interrupted'); END") }
        assertFails { ctx.scanner.scan() }
        assertEquals(setOf(id), remembered())
        ctx.db.write { execute("DROP TRIGGER broken") }
        ctx.scanner.scan()
        assertEquals(id, idAt("A/02.flac"))
    }

    @Test fun aReplacementThatCannotBeReadYetTakesTheIdOnceItCan() {
        putAnother()
        put("A/02.mp3", 1.0)
        ctx.scanner.scan()
        val id = idAt("A/02.mp3")!!
        drop("A/02.mp3")
        Files.writeString(music.resolve("A/02.flac"), "half a file")
        assertEquals(1, ctx.scanner.scan()!!.failed)
        assertEquals(setOf(id), remembered())
        put("A/02.flac", 1.2)
        ctx.scanner.scan()
        assertEquals(id, idAt("A/02.flac"))
    }

    @Test fun aVanishedSongIsForgottenAfterAYear() {
        val id = vanished()
        ctx.db.write { execute("UPDATE track_vanished_v1 SET gone = gone - ?", 366 * 86_400_000L) }
        put("A/02.flac", 1.2)
        ctx.scanner.scan()
        assertTrue(idAt("A/02.flac") !in listOf(null, id))
        assertEquals(emptySet(), remembered())
    }

    @Test fun lengthTellsTwoSongsWithEqualTagsInOneFolderApart() {
        putAnother()
        put("A/short.mp3", 1.0)
        put("A/long.mp3", 9.0)
        ctx.scanner.scan()
        val ids = idAt("A/short.mp3") to idAt("A/long.mp3")
        drop("A/short.mp3"); drop("A/long.mp3")
        put("A/1.flac", 9.2)
        put("A/2.flac", 1.2)
        ctx.scanner.scan()
        assertEquals(ids, idAt("A/2.flac") to idAt("A/1.flac"), "in the same scan")
        drop("A/1.flac")
        ctx.scanner.scan()
        drop("A/2.flac")
        ctx.scanner.scan()
        put("A/3.ogg", 1.4)
        put("A/4.ogg", 9.4)
        ctx.scanner.scan()
        assertEquals(ids, idAt("A/3.ogg") to idAt("A/4.ogg"), "and in later ones")
    }

    @Test fun aSongThatWentInThisScanComesBeforeARememberedOne() {
        putAnother()
        put("A/old.mp3", 1.0)
        put("A/02.mp3", 9.0)
        ctx.scanner.scan()
        val (old, current) = idAt("A/old.mp3") to idAt("A/02.mp3")
        drop("A/old.mp3")
        ctx.scanner.scan()
        assertEquals(setOf(old), remembered())
        drop("A/02.mp3")
        put("A/02.flac", 5.0)
        ctx.scanner.scan()
        assertEquals(current, idAt("A/02.flac"), "the length is neither's, so without the order it could be either")
        drop("A/02.flac")
        put("B/02.ogg", 3.5)
        ctx.scanner.scan()
        assertEquals(current, idAt("B/02.ogg"), "in another folder both lengths agree")
    }

    @Test fun anotherReleaseTakesTheSongsButNotTheAlbum() {
        fun release(n: Int) = "MUSICBRAINZ_ALBUMID" to "6a9cdf2b-0000-4000-8000-00000000000$n"
        fun albumAt(path: String) = ctx.db.read { string("SELECT album_id FROM track WHERE path = ?", path) }
        // The other release comes to another folder in the same scan or a later one, or to its folder in a later one.
        class Case(val name: String, val later: Boolean, val next: String, val longer: Double, val from: Pair<String, String>? = release(1))
        val cases = listOf(Case("Same", false, "Other/02.flac", 0.2), Case("Later", true, "Other/02.flac", 0.2),
            Case("Audio", true, "Other/02.mp3", 0.0), Case("Folder", true, "First/02.flac", 0.2), Case("Unnamed", true, "Other/02.flac", 0.2, null))
        val user = ctx.users.create("someone", "pw", false)
        cases.forEachIndexed { i, case ->
            val seconds = 1.0 + i // each case its own audio
            putAnother()
            val tags = song + ("artist" to case.name)
            val first = "${case.name}/First/02.mp3"; val next = "${case.name}/${case.next}"
            put(first, seconds, tags + listOfNotNull(case.from))
            val copy = root.resolve("${case.name}.mp3")
            Files.copy(music.resolve(first), copy)
            ctx.scanner.scan()
            val (id, album) = idAt(first) to albumAt(first)
            ctx.db.write { execute("INSERT OR REPLACE INTO library_item VALUES(?,'album',?,?)", user.id, album, i) }
            drop(first)
            if (case.later) ctx.scanner.scan()
            put(next, seconds + case.longer, tags + release(2))
            ctx.scanner.scan()
            assertEquals(id, idAt(next), case.name)
            val other = albumAt(next)
            assertTrue(other != album, "${case.name}: another release is another album")
            assertEquals(i.toLong(), ctx.db.read { long("SELECT added FROM library_item WHERE user_id=? AND item_type='song' AND item_id=?", user.id, id) }, "${case.name}: it stays with who added its album")
            assertEquals(0L, ctx.db.read { long("SELECT COUNT(*) FROM library_item WHERE item_id=?", other) }, case.name)
            Files.createDirectories(music.resolve(first).parent)
            Files.copy(copy, music.resolve(first))
            // Beside its replacement it could still be on its way out or in, which takes three more scans to rule out.
            repeat(if (case.name == "Folder") 4 else 1) { ctx.scanner.scan() }
            assertEquals(album to other, albumAt(first) to albumAt(next), "${case.name}: the first release is back beside it")
            drop(first); drop(next)
            ctx.scanner.scan()
        }
    }

    @Test fun namesARipperFillsInNeverMatch() {
        val tags = listOf("artist" to "Unknown Artist", "artist" to "Various Artists", "artist" to "Unbekannter Künstler", "artist" to "<unknown>",
            "album" to "Unknown Album", "album" to "Unknown Album (12/3/2004 5:20:10 PM)", "album" to "Album inconnu", "album" to "不明なアルバム",
            "title" to "Unknown Title", "title" to "Unbekannter Titel").map { song + it } + song
        tags.forEachIndexed { i, tag -> put("$i/02.mp3", 1.0 + i / 100.0, tag) }
        ctx.scanner.scan()
        val ids = tags.indices.map { idAt("$it/02.mp3") }
        tags.forEachIndexed { i, tag -> drop("$i/02.mp3"); put("$i/02.flac", 1.5 + i / 100.0, tag) }
        ctx.scanner.scan()
        assertEquals(listOf(tags.last()), tags.filterIndexed { i, _ -> idAt("$i/02.flac") == ids[i] })
    }

    @Test fun aNumberedTitleMatchesOnlyInItsFolderAtTheSameLength() {
        val titles = listOf("Track 10", "track02.cdda", "Titel 3", "Дорожка 4")
        for (where in listOf("Same", "Longer", "Elsewhere")) titles.forEachIndexed { i, title -> put("$where/$i.mp3", 1.0 + i / 10.0, song + mapOf("title" to title, "artist" to where)) }
        ctx.scanner.scan()
        val ids = titles.indices.map { idAt("Same/$it.mp3") }
        titles.forEachIndexed { i, title ->
            for ((where, to, seconds) in listOf(Triple("Same", "Same", 1.5), Triple("Longer", "Longer", 9.0), Triple("Elsewhere", "New", 1.6))) {
                drop("$where/$i.mp3")
                put("$to/$i.flac", seconds + i / 100.0, song + mapOf("title" to title, "artist" to where))
            }
        }
        ctx.scanner.scan()
        assertEquals(ids, titles.indices.map { idAt("Same/$it.flac") })
        assertEquals(8, remembered().size, "the other songs were not found")
    }

    @Test fun aSongsOwnFolderComesBeforeAnotherAlsoForARememberedOne() {
        putAnother()
        put("A/02.mp3", 1.0)
        put("B/02.mp3", 1.3)
        ctx.scanner.scan()
        val (a, b) = idAt("A/02.mp3") to idAt("B/02.mp3")
        drop("A/02.mp3")
        ctx.scanner.scan()
        drop("B/02.mp3")
        put("A/02.flac", 1.1)
        ctx.scanner.scan()
        assertEquals(a, idAt("A/02.flac"))
        put("B/02.flac", 1.4)
        ctx.scanner.scan()
        assertEquals(b, idAt("B/02.flac"))
    }

    @Test fun aSecondCopyDoesNotTakeARememberedSongsIdAtAnotherLength() {
        put("A/02.mp3", 1.0)
        put("A/long.mp3", 9.0)
        ctx.scanner.scan()
        val (id, long) = idAt("A/02.mp3") to idAt("A/long.mp3")
        drop("A/02.mp3")
        ctx.scanner.scan()
        put("A/second.flac", 5.0)
        ctx.scanner.scan()
        assertTrue(idAt("A/second.flac") !in listOf(null, id))
        assertEquals(long, idAt("A/long.mp3"))
        put("A/02.flac", 1.2)
        ctx.scanner.scan()
        assertEquals(id, idAt("A/02.flac"), "it is still there for its own replacement")
    }

    @Test fun anUpgradeOrRetagInOneScanKeepsTheAlbumWhenTheReleaseChanges() {
        fun release(n: Int) = "MUSICBRAINZ_ALBUMID" to "6a9cdf2b-0000-4000-8000-00000000000$n"
        fun albumAt(path: String) = ctx.db.read { string("SELECT album_id FROM track WHERE path = ?", path) }
        val user = ctx.users.create("reader", "pw", false)
        // An upgrade is often another release of the same recording, so the release id changes too: written over the
        // file, beside it, or the same audio with new tags under a new name.
        listOf("In place" to "First/02.flac", "Beside" to "First/02.ogg", "Renamed" to "Second/02.flac").forEachIndexed { i, (name, next) ->
            val tags = song + ("artist" to name)
            val first = "$name/First/02.flac"
            put(first, 1.0 + i, tags + release(2 * i))
            val copy = root.resolve("$name.flac")
            Files.copy(music.resolve(first), copy)
            ctx.scanner.scan()
            val (id, album) = idAt(first) to albumAt(first)
            ctx.db.write {
                execute("INSERT INTO annotation VALUES (?,'album',?,123,4,7,456)", user.id, album)
                execute("INSERT INTO library_item VALUES (?,'album',?,123)", user.id, album)
            }
            drop(first)
            put("$name/$next", if (name == "Renamed") 1.0 + i else 1.2 + i, tags + release(2 * i + 1))
            Files.setLastModifiedTime(music.resolve("$name/$next"), FileTime.fromMillis(System.currentTimeMillis() + 5000))
            ctx.scanner.scan()
            assertEquals(id to album, idAt("$name/$next") to albumAt("$name/$next"), name)
            ctx.db.read {
                assertEquals(1L, long("SELECT COUNT(*) FROM album WHERE id = ?", album), name)
                assertEquals(1L, long("SELECT COUNT(*) FROM annotation WHERE item_id = ? AND starred = 123 AND rating = 4 AND play_count = 7", album), name)
                assertEquals(1L, long("SELECT COUNT(*) FROM library_item WHERE item_id = ?", album), name)
            }
            Files.createDirectories(music.resolve("$name/Back"))
            Files.copy(copy, music.resolve("$name/Back/02.flac"))
            ctx.scanner.scan()
            assertEquals(album, albumAt("$name/$next"), name)
            assertTrue(albumAt("$name/Back/02.flac") !in listOf(null, album), "$name: the former release is another album")
        }
    }

    @Test fun aFileThatComesBackLeavesItsTwinRemembered() {
        putAnother()
        put("A/02.mp3", 1.0)
        put("B/02.mp3", 1.3)
        ctx.scanner.scan()
        val (a, b) = idAt("A/02.mp3") to idAt("B/02.mp3")
        val copy = root.resolve("copy.mp3")
        Files.move(music.resolve("A/02.mp3"), copy)
        drop("B/02.mp3")
        ctx.scanner.scan()
        Files.move(copy, music.resolve("A/02.mp3"))
        ctx.scanner.scan()
        assertEquals(a, idAt("A/02.mp3"))
        assertEquals(setOf(b), remembered())
        put("B/02.flac", 1.4)
        ctx.scanner.scan()
        assertEquals(b, idAt("B/02.flac"))
    }

    @Test fun aSongOverwrittenByAnotherIsRemembered() {
        put("A/01.mp3", 1.0)
        ctx.scanner.scan()
        val id = idAt("A/01.mp3")
        put("A/01.mp3", 1.5, song + ("title" to "Different"))
        Files.setLastModifiedTime(music.resolve("A/01.mp3"), FileTime.fromMillis(System.currentTimeMillis() + 5000))
        ctx.scanner.scan()
        assertTrue(idAt("A/01.mp3") !in listOf(null, id))
        put("A/02.flac", 1.2)
        ctx.scanner.scan()
        assertEquals(id, idAt("A/02.flac"))
    }

    @Test fun aDrivePartlyGoneAndBackKeepsIdsPlaylistsAndAddedDates() {
        putAnother()
        for (album in 1..4) for (track in 1..5)
            put("Drive/$album/$track.mp3", 1.0 + album / 10.0 + track / 100.0, mapOf("title" to "Song $track", "artist" to "Artist", "album" to "Album $album", "track" to "$track"))
        ctx.scanner.scan()
        val user = ctx.users.create("reader", "pw", false)
        ctx.db.write {
            execute("UPDATE track SET created = 1000 + rowid")
            execute("INSERT INTO playlist VALUES ('pl',?,'Mine','',0,1,1)", user.id)
            execute("INSERT INTO playlist_track SELECT 'pl', rowid, id FROM track")
        }
        ctx.scanner.scan()
        val songs = { ctx.db.read { query("SELECT path,id,created,album_id FROM track ORDER BY path") { row -> (1..4).map { row.stringOrNull(it) } } } }
        val playlist = { ctx.db.read { query("SELECT position,track_id FROM playlist_track ORDER BY 1") { it.int("position") to it.string("track_id") } } }
        val (before, rows) = songs() to playlist()
        val away = root.resolve("away")
        Files.move(music.resolve("Drive"), away)
        ctx.scanner.scan(force = false)
        assertEquals(1, songs().size)
        assertEquals(20, remembered().size)
        // Two albums are back first, then the rest.
        Files.createDirectories(music.resolve("Drive"))
        for (albums in listOf(1..2, 3..4)) {
            albums.forEach { Files.move(away.resolve("$it"), music.resolve("Drive/$it")) }
            ctx.scanner.scan(force = false)
        }
        assertEquals(before, songs())
        assertEquals(rows, playlist())
        assertEquals(emptySet(), remembered())
    }

    @Test fun anUntaggedFileOverwrittenWithNewAudioGetsANewId() {
        // Without tags the title is the file name, so it says nothing about which song the audio is.
        val relative = "Rips/Track 01.flac"
        val file = music.resolve(relative)
        Fixtures.track(file, seconds = 1.0)
        ctx.scanner.scan()
        val id = ctx.db.read { string("SELECT id FROM track")!! }
        val before = fingerprint(relative)
        Fixtures.track(file, seconds = 1.2)
        Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis() + 5000))
        ctx.scanner.scan()
        assertTrue(before != fingerprint(relative), "the test must replace the audio")
        assertTrue(ctx.db.read { string("SELECT id FROM track WHERE path = ?", relative) } != id, "an untagged rewrite is not known to be the same song")
    }

    @Test fun sameTitledSongsSwappedBetweenPathsDoNotKeepEachOthersIds() {
        // Two different songs share a title; a corrected re-download puts each one's audio at the other's path.
        val tags = { track: String -> mapOf("title" to "Untitled", "artist" to "A", "album" to "Demos", "track" to track) }
        val first = music.resolve("Demos/01.flac")
        val second = music.resolve("Demos/02.flac")
        Fixtures.track(first, seconds = 1.0, tags = tags("1"))
        Fixtures.track(second, seconds = 5.0, tags = tags("2"))
        ctx.scanner.scan()
        val ids = ctx.db.read { query("SELECT path, id FROM track") { it.string("path") to it.string("id") }.toMap() }
        Fixtures.track(first, seconds = 5.0, tags = tags("1"))
        Fixtures.track(second, seconds = 1.0, tags = tags("2"))
        for (file in listOf(first, second)) Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis() + 5000))
        ctx.scanner.scan()
        val after = ctx.db.read { query("SELECT path, id FROM track") { it.string("path") to it.string("id") }.toMap() }
        assertTrue(after["Demos/01.flac"] != ids["Demos/01.flac"], "01 now holds another song's audio: $ids -> $after")
        assertTrue(after["Demos/02.flac"] != ids["Demos/02.flac"], "02 now holds another song's audio: $ids -> $after")
    }

    @Test fun swappedFilenamesKeepEachSongsIdentityOnlyWhenUniqueOnBothSides() {
        val first = music.resolve("Swap/01.flac")
        val second = music.resolve("Swap/02.flac")
        val tmp = root.resolve("swap.tmp")
        Fixtures.track(first, seconds = 1.0, tags = mapOf("title" to "Alpha", "artist" to "Artist", "album" to "Swap", "track" to "1"))
        Fixtures.track(second, seconds = 2.0, tags = mapOf("title" to "Beta", "artist" to "Artist", "album" to "Swap", "track" to "2"))
        ctx.scanner.scan()
        val idA = idAt("Swap/01.flac")!!
        val idB = idAt("Swap/02.flac")!!
        val user = ctx.users.create("swapper", "pw", false)
        ctx.db.write {
            execute("UPDATE track SET created = 1111 WHERE id = ?", idA)
            execute("UPDATE track SET created = 2222 WHERE id = ?", idB)
            execute("INSERT INTO annotation VALUES (?,'song',?,1000,5,3,1000)", user.id, idA)
            execute("INSERT INTO library_item VALUES (?,'song',?,1000)", user.id, idA)
            execute("INSERT INTO playlist VALUES ('pl',?,'Mine','',0,1,1)", user.id)
            execute("INSERT INTO playlist_track VALUES ('pl',0,?)", idA)
        }
        Files.move(first, tmp); Files.move(second, first); Files.move(tmp, second)
        for (file in listOf(first, second)) Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis() + 5000))
        ctx.scanner.scan()
        assertEquals(idB, idAt("Swap/01.flac"))
        assertEquals(idA, idAt("Swap/02.flac"))
        ctx.db.read {
            assertEquals(2222L, long("SELECT created FROM track WHERE id = ?", idB))
            assertEquals(1111L, long("SELECT created FROM track WHERE id = ?", idA))
            assertEquals(1000L, long("SELECT starred FROM annotation WHERE item_id = ?", idA))
            assertEquals(0L, long("SELECT COUNT(*) FROM annotation WHERE item_id = ?", idB))
            assertEquals(idA, string("SELECT track_id FROM playlist_track WHERE playlist_id = 'pl'"))
        }
        // When a duplicate copy makes the swapped audio ambiguous on the old side, do not steal an id.
        val dup = music.resolve("Swap/copy.flac")
        Files.copy(first, dup)
        ctx.scanner.scan()
        val idDup = idAt("Swap/copy.flac")!!
        Files.move(first, tmp); Files.move(second, first); Files.move(tmp, second)
        for (file in listOf(first, second)) Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis() + 10000))
        ctx.scanner.scan()
        assertEquals(idA, idAt("Swap/01.flac"), "unique audio still follows its song")
        assertTrue(idAt("Swap/02.flac") !in setOf(idA, idB, idDup), "ambiguous audio gets a fresh id instead of stealing one")
    }

    @Test fun swappedFilenamesAndInPlaceUpgradeInOneScanKeepAllThreeIdsAndFavorites() {
        val first = music.resolve("MixSwap/01.flac")
        val second = music.resolve("MixSwap/02.flac")
        val third = music.resolve("MixSwap/03.flac")
        val tmp = root.resolve("mixswap.tmp")
        val thirdTags = mapOf("title" to "Gamma", "artist" to "Artist", "album" to "MixSwap", "track" to "3")
        Fixtures.track(first, seconds = 1.0, tags = mapOf("title" to "Alpha", "artist" to "Artist", "album" to "MixSwap", "track" to "1"))
        Fixtures.track(second, seconds = 2.0, tags = mapOf("title" to "Beta", "artist" to "Artist", "album" to "MixSwap", "track" to "2"))
        Fixtures.track(third, seconds = 3.0, tags = thirdTags)
        ctx.scanner.scan()
        val idA = idAt("MixSwap/01.flac")!!
        val idB = idAt("MixSwap/02.flac")!!
        val idC = idAt("MixSwap/03.flac")!!
        val user = ctx.users.create("listener", "pw", false)
        ctx.db.write {
            execute("INSERT INTO annotation VALUES (?,'song',?,1000,5,1,1000)", user.id, idA)
            execute("INSERT INTO annotation VALUES (?,'song',?,2000,4,2,2000)", user.id, idB)
            execute("INSERT INTO annotation VALUES (?,'song',?,3000,3,3,3000)", user.id, idC)
        }
        Files.move(first, tmp); Files.move(second, first); Files.move(tmp, second)
        Fixtures.track(third, seconds = 3.2, tags = thirdTags)
        for (file in listOf(first, second, third)) Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis() + 5000))
        com.legitimateapps.dulcet.server.scan.Scanner(ctx.db, music,
            com.legitimateapps.dulcet.server.scan.Probe(Fixtures.ffprobe), rehearsedChanges = 2).scan()
        assertEquals(idB, idAt("MixSwap/01.flac"))
        assertEquals(idA, idAt("MixSwap/02.flac"))
        assertEquals(idC, idAt("MixSwap/03.flac"))
        ctx.db.read {
            assertEquals(1000L, long("SELECT starred FROM annotation WHERE user_id = ? AND item_id = ?", user.id, idA))
            assertEquals(2000L, long("SELECT starred FROM annotation WHERE user_id = ? AND item_id = ?", user.id, idB))
            assertEquals(3000L, long("SELECT starred FROM annotation WHERE user_id = ? AND item_id = ?", user.id, idC))
        }
    }

    @Test fun aDifferentSongWrittenOverAPathGetsANewId() {
        val relative = "Mix/01 - Track.flac"
        val file = music.resolve(relative)
        Fixtures.track(file, seconds = 1.0, tags = mapOf("title" to "First Song", "artist" to "A", "album" to "Mix"))
        ctx.scanner.scan()
        val id = ctx.db.read { string("SELECT id FROM track")!! }
        val before = fingerprint(relative)
        Fixtures.track(file, seconds = 1.2, tags = mapOf("title" to "Another Song", "artist" to "A", "album" to "Mix"))
        Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis() + 5000))
        ctx.scanner.scan()
        assertTrue(before != fingerprint(relative), "the test must replace the audio")
        val now = ctx.db.read { string("SELECT id FROM track WHERE path = ?", relative) }
        assertNotNull(now)
        assertTrue(now != id, "another song at the same path must not inherit the first song's id")
    }

    @Test fun legacyMigrationFingerprintsUnchangedFilesBeforeAMove() {
        val file = music.resolve("legacy.flac")
        Fixtures.track(file)
        ctx.scanner.scan()
        val user = ctx.users.create("legacy", "pw", false)
        ctx.db.write {
            execute("UPDATE track SET id = 'legacy-id'")
            execute("UPDATE track_artist SET track_id = 'legacy-id'")
            execute("UPDATE track_genre SET track_id = 'legacy-id'")
            execute("INSERT INTO annotation VALUES (?,'song','legacy-id',1,4,3,1)", user.id)
            execute("DROP TABLE track_identity")
            execute("ALTER TABLE track DROP COLUMN mbz_release_group_id")
            execute("ALTER TABLE track DROP COLUMN mbz_artist_ids")
            execute("ALTER TABLE track DROP COLUMN mbz_album_artist_ids"); execute("ALTER TABLE album_first_release DROP COLUMN compilation")
            dropLoudnessColumns()
            execute("PRAGMA user_version = 1")
        }
        com.legitimateapps.dulcet.server.db.Schema.migrate(ctx.db)
        ctx.scanner.scan(force = false)
        Files.move(file, music.resolve("renamed.flac"))
        ctx.scanner.scan()
        assertEquals("legacy-id", ctx.db.read { string("SELECT id FROM track") })
        assertEquals(4L, ctx.db.read { long("SELECT rating FROM annotation WHERE item_id = (SELECT id FROM track)") })
    }

    /** Unchanged files are not read again, so a year 1 an earlier version stored would stay for good. */
    @Test fun anEmptyDateIsNoYearAndAStoredOneGoes() {
        Fixtures.track(music.resolve("a/1.flac"), tags = mapOf("title" to "A", "album" to "A", "date" to "0001-01-01", "originaldate" to "1999-05-04"))
        Fixtures.track(music.resolve("b/1.flac"), tags = mapOf("title" to "B", "album" to "B", "date" to "0001-01-01"))
        ctx.scanner.scan()
        fun years(table: String) = ctx.db.read { query("SELECT year FROM $table ORDER BY search") { it.intOrNull("year") } }
        assertEquals(listOf(1999, null), years("track")); assertEquals(listOf(1999, null), years("album"))
        ctx.db.write {
            for (table in listOf("track", "album")) execute("UPDATE $table SET year=1 WHERE year IS NULL")
            execute("UPDATE track SET release_date='0001-01-01' WHERE year=1"); execute("DELETE FROM meta WHERE key='empty_dates_gone'")
        }
        val stamp = ctx.lastScanMillis()
        com.legitimateapps.dulcet.server.db.Schema.migrate(ctx.db)
        assertEquals(listOf(1999, null), years("track")); assertEquals(listOf(1999, null), years("album"))
        assertEquals(1L, ctx.db.read { long("SELECT COUNT(release_date) FROM track") })
        assertTrue(ctx.lastScanMillis()!! > stamp!!, "clients read the catalogue again")
    }

    /**
     * What an earlier version read of a reissue loses the edition's year and nothing else, and clients hear only of that.
     * A file that is away holds up no other, and has its turn when it is back.
     */
    @Test fun aReissueReadEarlierGetsTheYearItFirstCameOutIn() {
        Fixtures.track(music.resolve("a/1.flac"), tags = mapOf("title" to "A", "album" to "A", "date" to "2013-04-16", "originaldate" to "1977-02-04"))
        // Its original date is wrong: nothing comes out again before it came out.
        Fixtures.track(music.resolve("b/1.flac"), tags = mapOf("title" to "B", "album" to "B", "date" to "1999-05-04", "originaldate" to "2008-01-01"))
        ctx.scanner.scan()
        fun years(table: String) = ctx.db.read { query("SELECT year FROM $table ORDER BY search") { it.intOrNull("year") } }
        fun rest() = ctx.db.read { query("SELECT * FROM track ORDER BY id") { row -> listOf("id", "path", "album_id", "release_date", "created", "updated", "mtime").map(row::stringOrNull) } }
        assertEquals(listOf(1977, 1999), years("track")); assertEquals(listOf(1977, 1999), years("album"))
        ctx.db.write {
            for (table in listOf("track", "album")) { execute("UPDATE $table SET year=2013 WHERE year=1977"); execute("UPDATE $table SET year=2001 WHERE year=1999") }
            execute("DELETE FROM meta WHERE key=?", com.legitimateapps.dulcet.server.scan.FirstYears.DONE)
        }
        val before = rest(); val stamp = ctx.lastScanMillis()!!
        fun pass(): List<String> {
            val told = ctx.db.read { long("SELECT MAX(seq) FROM api_journal") }
            com.legitimateapps.dulcet.server.scan.FirstYears(ctx.db, music, com.legitimateapps.dulcet.server.scan.Probe(ctx.config.ffprobe), missingWait = 0).use { it.run() }
            return ctx.db.read { query("SELECT type FROM api_journal WHERE seq>? ORDER BY seq", told) { it.string("type") } }
        }
        fun done() = ctx.db.read { string("SELECT value FROM meta WHERE key='first_years'") }
        val file = music.resolve("b/1.flac"); val away = music.resolve("away"); Files.move(file, away)
        assertEquals(listOf("track", "album"), pass())
        assertEquals(listOf(1977, 2001), years("track")); assertEquals(listOf(1977, 2001), years("album")); assertEquals(null, done())
        assertTrue(ctx.lastScanMillis()!! > stamp, "clients read the catalogue again")
        Files.move(away, file)
        assertEquals(listOf("track", "album"), pass())
        assertEquals(listOf(1977, 1999), years("track")); assertEquals(listOf(1977, 1999), years("album")); assertEquals("1", done())
        assertEquals(before, rest())
    }

    @Test fun failedNewFilesCannotCauseTotalCatalogRemoval() {
        Fixtures.track(music.resolve("song.flac"))
        ctx.scanner.scan()
        val stamp = ctx.lastScanMillis()
        Files.delete(music.resolve("song.flac"))
        Files.writeString(music.resolve("broken.mp3"), "not music")
        ctx.scanner.scan()
        assertEquals(1L, ctx.db.read { long("SELECT COUNT(*) FROM track") })
        assertEquals(stamp, ctx.lastScanMillis())
    }

    private data class ScanResultCounts(val added: Int, val updated: Int, val removed: Int, val unchanged: Int)
    private fun counts(result: com.legitimateapps.dulcet.server.scan.ScanResult) = ScanResultCounts(result.added, result.updated, result.removed, result.unchanged)
}
