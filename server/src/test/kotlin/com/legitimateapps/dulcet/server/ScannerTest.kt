package com.legitimateapps.dulcet.server

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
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

    @Test fun theSameSongReappearingInAnotherFolderGetsANewId() {
        // Only a same-folder replacement is taken as an upgrade; a copy elsewhere may be another release.
        val tags = mapOf("title" to "Call Me", "artist" to "Kali Uchis", "album" to "Por vida", "track" to "2")
        Fixtures.track(music.resolve("Kali Uchis/Por vida (2015)/02 - Call Me.mp3"), seconds = 1.0, tags = tags)
        ctx.scanner.scan()
        val id = ctx.db.read { string("SELECT id FROM track")!! }
        Files.delete(music.resolve("Kali Uchis/Por vida (2015)/02 - Call Me.mp3"))
        Fixtures.track(music.resolve("Kali Uchis/Por vida (Deluxe)/02 - Call Me.flac"), seconds = 1.2, tags = tags)
        ctx.scanner.scan()
        val now = ctx.db.read { string("SELECT id FROM track") }
        assertTrue(now != null && now != id, "the same song in another folder gets a new id: $id -> $now")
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
