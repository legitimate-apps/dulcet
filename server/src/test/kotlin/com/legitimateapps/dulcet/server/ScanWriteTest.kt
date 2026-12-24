package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.scan.FormerAlbums
import com.legitimateapps.dulcet.server.scan.Probe
import com.legitimateapps.dulcet.server.scan.Scanner
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.createTempDirectory
import kotlin.test.*

/** What a scan writes, how long it keeps others from writing, and which files it reads again. */
class ScanWriteTest {
    private fun tags(title: String, album: String = "Album", artist: String = "Artist", more: Map<String, String> = emptyMap()) =
        mapOf("title" to title, "album" to album, "artist" to artist, "album_artist" to artist, "track" to "1") + more

    /** Every statement this thread runs inside a write, and the length of each write. */
    private class Writes : Db.WorkObserver {
        private val thread = Thread.currentThread()
        private var inside = false
        val statements = ArrayList<String>()
        val millis = ArrayList<Long>()
        override fun transaction(write: Boolean) { if (Thread.currentThread() == thread) inside = write }
        override fun statement(sql: String) { if (inside && Thread.currentThread() == thread) statements += sql }
        override fun transactionFinished(write: Boolean, nanos: Long) {
            if (Thread.currentThread() == thread) { if (write) millis += nanos / 1_000_000; inside = false }
        }
    }

    /** [songs] songs, ten to an album and thirty to an artist, from the rows of one real file. */
    private fun ServerContext.fillLibrary(songs: Int) {
        Fixtures.track(config.musicFolder.resolve("real/song.flac"), 0.2, tags("Real"))
        scanner.scan()
        val columns = db.read { query("PRAGMA table_info(track)") { it.string("name") } }
        for (i in 1..songs) {
            val file = config.musicFolder.resolve("made/${i / 10}/$i.flac")
            Files.createDirectories(file.parent); Files.createFile(file); Files.setLastModifiedTime(file, FileTime.fromMillis(1_700_000_000_000))
        }
        db.write {
            val changed = mapOf("id" to "'t'||n", "path" to "'made/'||(n/10)||'/'||n||'.flac'", "parent_dir" to "'made/'||(n/10)", "mtime" to "1700000000000", "size" to "0",
                "title" to "'Song '||n", "title_order" to "'song '||n", "album" to "'Album '||(n/10)", "album_id" to "'al'||(n/10)", "artist" to "'Artist '||(n/30)", "artist_id" to "'ar'||(n/30)",
                "album_artist" to "'Artist '||(n/30)", "album_artist_id" to "'ar'||(n/30)", "measurement_key" to "'m'||n")
            execute("""WITH RECURSIVE numbers(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM numbers WHERE n<$songs)
                INSERT INTO track(${columns.joinToString()}) SELECT ${columns.joinToString { changed[it] ?: it }} FROM numbers CROSS JOIN track WHERE path='real/song.flac'""")
            for (role in listOf("artist", "albumartist"))
                execute("INSERT INTO track_artist(track_id,role,artist_id,name,position) SELECT id,'$role',artist_id,artist,0 FROM track WHERE path LIKE 'made/%'")
            execute("INSERT INTO track_identity(path,track_id,fingerprint) SELECT path,id,'packet-sha256:'||id FROM track WHERE path LIKE 'made/%'")
        }
        // The second one finds everything as the scanner itself leaves it.
        repeat(2) { assertEquals(songs + 1, scanner.scan()!!.unchanged) }
    }

    @Test fun oneChangedSongInALargeLibraryIsWrittenWithoutReadingTheWholeCatalogInTheWrite() {
        val ctx = Fixtures.context(createTempDirectory("scan-write"))
        val songs = 6_000
        ctx.fillLibrary(songs)
        Fixtures.track(ctx.config.musicFolder.resolve("real/song.flac"), 0.2, tags("Renamed"))
        val writes = Writes()
        ctx.db.workObserver = writes
        val started = System.nanoTime()
        try { assertEquals(1, ctx.scanner.scan()!!.updated) } finally { ctx.db.workObserver = null }
        println("SCAN_WRITE songs=$songs statements=${writes.statements.size} longest_write_ms=${writes.millis.max()} scan_ms=${(System.nanoTime() - started) / 1_000_000}")
        val often = writes.statements.groupingBy { it.trim().take(110) }.eachCount().entries.sortedByDescending { it.value }.take(8).joinToString("\n") { "${it.value} x ${it.key}" }
        assertEquals("Renamed", ctx.db.read { string("SELECT title FROM track WHERE path='real/song.flac'") })
        assertTrue(writes.statements.size < 200, "${writes.statements.size} statements in the write for one changed song:\n$often")
        val scans = ctx.db.read {
            writes.statements.distinct().filter { !it.startsWith("CREATE") && !it.startsWith("PRAGMA") }.flatMap { sql ->
                query("EXPLAIN QUERY PLAN $sql") { it.string("detail") }
                    .filter { Regex("SCAN (track|t|ta|a|track_artist|track_genre|track_identity|album|artist|api_group_identity)( |$)").containsMatchIn(it) }.map { "$it  <-  $sql" }
            }
        }
        assertEquals(emptyList(), scans, "The write reads whole catalog tables")
        ctx.close(); ctx.db.close()
    }

    @Test fun aBrokenFileIsNotReadAgainUntilItChangesOrTimeHasPassed() {
        val root = createTempDirectory("scan-broken")
        val music = root.resolve("music")
        Fixtures.track(music.resolve("good/song.flac"), 0.2, tags("Good"))
        val broken = music.resolve("bad/broken.flac")
        Files.createDirectories(broken.parent); Files.writeString(broken, "fLaC and then nothing")
        // Counts what is read, and by which file.
        val calls = root.resolve("calls")
        val counting = root.resolve("ffprobe").also {
            Files.writeString(it, "#!/bin/sh\nfor last; do :; done\necho \"\$last\" >> '$calls'\nexec '${Fixtures.ffprobe}' \"\$@\"\n"); it.toFile().setExecutable(true)
        }
        fun readFiles() = (if (Files.exists(calls)) Files.readAllLines(calls).map { it.substringAfterLast('/') }.toSet() else emptySet()).also { Files.deleteIfExists(calls) }
        var now = System.currentTimeMillis()
        val hour = 3_600_000L
        Db.open(root.resolve("data.db")).use { db ->
            val scanner = Scanner(db, music, Probe(counting.toString()), clock = { now })
            fun head() = db.read { long("SELECT MAX(seq) FROM api_journal") }
            fun lastScan() = db.read { string("SELECT value FROM meta WHERE key='last_scan'") }
            assertEquals(1, scanner.scan()!!.failed)
            assertEquals(setOf("song.flac", "broken.flac"), readFiles())
            val before = head() to lastScan()
            for (force in listOf(false, true, false)) {
                val again = scanner.scan(force)!!
                assertEquals(listOf(0, 0, 0, 1), listOf(again.failed, again.updated, again.added, again.unchanged))
                assertEquals(emptySet(), readFiles())
                if (!force && lastScan() == before.second) assertEquals(before.first, head(), "Nothing to write takes the short way")
            }
            now += hour + 1
            assertEquals(1, scanner.scan(false)!!.failed, "A folder can fail for a moment, so it is tried once more")
            assertEquals(setOf("broken.flac"), readFiles())
            now += hour + 1
            assertEquals(0, scanner.scan(false)!!.failed)
            assertEquals(emptySet(), readFiles())
            Fixtures.track(broken, 0.2, tags("Mended", album = "Other"))
            assertEquals(1, scanner.scan(false)!!.added, "A replaced file is read at once")
            assertEquals(0L, db.read { long("SELECT COUNT(*) FROM track_unreadable_v1") })
        }
    }

    /** The catalog without the ids and stamps that are made up anew each time. */
    private fun catalog(db: Db): Map<String, List<String>> = db.read {
        fun rows(sql: String) = query(sql) { row -> (1..8).mapNotNull { runCatching { row.stringOrNull(it) }.getOrNull() }.joinToString("|") }.sorted()
        mapOf(
            "tracks" to rows("SELECT t.path,t.title,t.artist,t.album,al.name,ar.name FROM track t JOIN album al ON al.id=t.album_id JOIN artist ar ON ar.id=t.artist_id"),
            "albums" to rows("SELECT name,album_artist,song_count,folder_art,mbz_album_id FROM album"),
            "artists" to rows("SELECT name,album_count,song_count FROM artist"),
            "credits" to rows("SELECT al.name,aa.name,aa.position FROM album_artist aa JOIN album al ON al.id=aa.album_id"),
            "gone" to rows("SELECT type,reason,COUNT(*) FROM api_identity WHERE reason IS NOT NULL GROUP BY type,reason"),
            "journal" to rows("SELECT type,op,reason,COUNT(*) FROM api_journal GROUP BY type,op,reason"),
            "favourites" to rows("SELECT a.item_type,COALESCE(al.name,t.title),a.starred FROM annotation a LEFT JOIN album al ON al.id=a.item_id LEFT JOIN track t ON t.id=a.item_id"),
        )
    }

    @Test fun workingItOutFirstEndsInTheSameCatalogAsWritingItDirectly() {
        val results = listOf(0, 1_000).map { limit ->
            val root = createTempDirectory("scan-same")
            val music = root.resolve("music")
            fun song(path: String, title: String, album: String, artist: String, release: String? = null, seconds: Double = 0.2) =
                Fixtures.track(music.resolve(path), seconds, tags(title, album, artist, release?.let { mapOf("MUSICBRAINZ_ALBUMID" to it) } ?: emptyMap()))
            Db.open(root.resolve("data.db")).use { db ->
                val scanner = Scanner(db, music, Probe(Fixtures.ffprobe), clock = { 1_700_000_000_000 }, rehearsedChanges = limit)
                song("a/1.flac", "One", "First", "Ann", seconds = 0.21); song("a/2.flac", "Two", "First", "Ann", seconds = 0.22)
                song("b/1.flac", "Three", "Second", "Bob", seconds = 0.23); song("c/1.flac", "Four", "Third", "Cy;Dee", seconds = 0.24)
                song("d/1.flac", "Five", "Left", "Eve", "r1", 0.25); song("e/1.flac", "Six", "Right", "Eve", "r2", 0.26)
                scanner.scan()
                db.write {
                    execute("INSERT INTO user(id,name,password_enc,created) VALUES('u','u',X'00',0)")
                    query("SELECT id FROM album WHERE name IN ('Second','Left','Right')") { it.string("id") }.forEach { execute("INSERT INTO annotation(user_id,item_type,item_id,starred) VALUES('u','album',?,1)", it) }
                }
                // Renamed album and artist, a move, a removal, a merge of two releases, a new picture and a new song.
                song("b/1.flac", "Three", "Second, again", "Robert", seconds = 0.23)
                Files.createDirectories(music.resolve("f")); Files.move(music.resolve("a/2.flac"), music.resolve("f/2.flac"))
                Files.delete(music.resolve("c/1.flac"))
                song("d/1.flac", "Five", "Whole", "Eve", "r3", 0.25); song("e/1.flac", "Six", "Whole", "Eve", "r3", 0.26)
                Fixtures.jpeg(music.resolve("a/cover.jpg"), 32)
                song("g/1.flac", "Seven", "Fourth", "Fay", seconds = 0.27)
                scanner.scan()
                scanner.scan()
                catalog(db)
            }
        }
        for (part in results[0].keys) assertEquals(results[0][part], results[1][part], part)
        assertEquals(6, results[1].getValue("tracks").size)
        assertTrue(results[1].getValue("favourites").isNotEmpty())
    }

    /** Everything that belongs to each album and each artist, read for the whole catalog at once. */
    private fun relationships(db: Db, type: String): Map<String, Set<String>> = db.read {
        val columns = query("PRAGMA table_info($type)") { it.string("name") }
        val parts = if (type == "album") listOf(
            "SELECT id AS owner,'row|'||${columns.joinToString("||'|'||") { "quote($it)" }} AS detail FROM album",
            "SELECT album_id,'track|'||id||'|'||COALESCE(disc_no,1)||'|'||quote(track_no) FROM track",
            "SELECT t.album_id,'genre|'||g.genre FROM track_genre g JOIN track t ON t.id=g.track_id",
            "SELECT album_id,'credit|'||artist_id||'|'||name||'|'||position FROM album_artist",
            "SELECT album_id,'embedded|'||id||'|'||path||'|'||mtime||'|'||size||'|'||updated FROM track WHERE has_embedded_art=1",
        ) else listOf(
            "SELECT id AS owner,'row|'||${columns.joinToString("||'|'||") { "quote($it)" }} AS detail FROM artist",
            "SELECT ta.artist_id,ta.track_id||'|'||ta.role||'|'||ta.name||'|'||ta.position||'|'||t.album_id||'|'||t.parent_dir FROM track_artist ta JOIN track t ON t.id=ta.track_id WHERE ta.role IN ('artist','albumartist')",
            "SELECT aa.artist_id,'embedded|'||t.album_id||'|'||t.id||'|'||t.path||'|'||t.mtime||'|'||t.size||'|'||t.updated FROM album_artist aa JOIN track t ON t.album_id=aa.album_id WHERE t.has_embedded_art=1",
        )
        query(parts.joinToString(" UNION ALL ")) { it.string("owner") to it.string("detail") }.groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() }
    }

    /**
     * A scan reads only what belongs to the albums and artists it changes. Here the whole catalog is
     * compared before and after it, so one that it overlooked, or a count left behind, shows.
     */
    @Test fun aScanAnnouncesEveryAlbumAndArtistThatChangedAndNoOther() {
        class Song(val title: String, val album: String, val artist: String, val genre: String, val track: Int, val release: String?, val seconds: Double, val picture: Boolean) {
            fun but(album: String = this.album, artist: String = this.artist, genre: String = this.genre, track: Int = this.track, release: String? = this.release) = Song(title, album, artist, genre, track, release, seconds, picture)
        }
        val seen = java.util.TreeSet<String>()
        for (seed in 1..2) for (limit in listOf(0, 1_000)) {
            val random = kotlin.random.Random(seed)
            val root = createTempDirectory("scan-relations")
            val music = root.resolve("music")
            val picture = root.resolve("picture.jpg").also { Fixtures.jpeg(it, 32) }
            val songs = sortedMapOf<String, Song>()
            var made = 0
            var now = 1_700_000_000_000
            fun put(path: String, song: Song) {
                songs[path] = song
                Files.deleteIfExists(music.resolve(path))
                Fixtures.track(music.resolve(path), song.seconds, tags(song.title, song.album, song.artist, mapOf("genre" to song.genre, "track" to "${song.track}") + (song.release?.let { mapOf("MUSICBRAINZ_ALBUMID" to it) } ?: emptyMap())), picture.takeIf { song.picture })
            }
            fun add() { made++; val n = random.nextInt(5); put("$n/$made.flac", Song("Song $made", "Album $n", listOf("Ann", "Bob", "Ann;Cy")[n % 3], "Genre ${made % 3}", made, if (n < 2) "r$n" else null, 0.2 + made / 50.0, made % 2 == 0)) }
            Db.open(root.resolve("data.db")).use { db ->
                val scanner = Scanner(db, music, Probe(Fixtures.ffprobe), clock = { now }, rehearsedChanges = limit)
                repeat(12) { add() }
                scanner.scan(); scanner.scan()
                val steps = listOf<Pair<String, () -> Unit>>(
                    "add" to { add(); add() },
                    "remove" to { songs.keys.random(random).let { Files.delete(music.resolve(it)); songs.remove(it) } },
                    "genre and number" to { songs.keys.random(random).let { put(it, songs.getValue(it).but(genre = "Other $made", track = 90)) } },
                    "move" to { songs.keys.random(random).let { from -> val to = "moved/${from.replace('/', '-')}"; Files.createDirectories(music.resolve("moved")); Files.move(music.resolve(from), music.resolve(to)); songs[to] = songs.remove(from)!! } },
                    "another artist" to { songs.keys.random(random).let { put(it, songs.getValue(it).but(artist = "Dee")) } },
                    "an album renamed" to { songs.values.random(random).album.let { old -> songs.filterValues { it.album == old }.forEach { (path, song) -> put(path, song.but(album = "$old again")) } } },
                    "an artist renamed" to { songs.values.random(random).artist.let { old -> songs.filterValues { it.artist == old }.forEach { (path, song) -> put(path, song.but(artist = "New $made")) } } },
                    "two releases made one" to { songs.filterValues { it.release != null }.toList().forEach { (path, song) -> put(path, song.but(album = "Whole", release = "r9")) } },
                    // As an older server may have left it: a song nobody touches is in a second album of its release.
                    "a release in two albums" to {
                        add()
                        val columns = db.read { query("PRAGMA table_info(album)") { it.string("name") } }
                        db.write {
                            val (song, album) = query("SELECT id,album_id FROM track WHERE mbz_album_id<>'' ORDER BY id LIMIT 1") { it.string("id") to it.string("album_id") }.first()
                            execute("INSERT INTO album(${columns.joinToString()}) SELECT ${columns.joinToString { if (it == "id") "'second'" else it }} FROM album WHERE id=?", album)
                            execute("INSERT INTO album_artist(album_id,artist_id,name,position) SELECT 'second',artist_id,name,position FROM album_artist WHERE album_id=?", album)
                            execute("UPDATE track SET album_id='second' WHERE id=?", song)
                        }
                    },
                )
                for ((what, step) in steps.shuffled(random)) {
                    step()
                    now += 60_000
                    val before = listOf("album", "artist").associateWith { relationships(db, it) }
                    val head = db.read { long("SELECT MAX(seq) FROM api_journal") }
                    val merged = db.read { long("SELECT COUNT(*) FROM api_identity WHERE type='album' AND reason='merged'") }
                    assertEquals(0, scanner.scan()!!.failed)
                    if (db.read { long("SELECT COUNT(*) FROM api_identity WHERE type='album' AND reason='merged'") } > merged) seen += "merged"
                    for ((type, old) in before) {
                        val new = relationships(db, type)
                        val expected = new.keys.filter { old[it] != new[it] }.toSet()
                        val told = db.read { query("SELECT DISTINCT id FROM api_journal WHERE seq>? AND type=? AND op='upsert'", head, type) { it.string("id") } }.filter { it in new }.toSet()
                        assertEquals(expected, told, "$type after '$what', seed $seed, limit $limit")
                        if (expected.isNotEmpty() && expected.size < new.size) seen += type
                    }
                    assertEquals(songs.size.toLong(), db.read { long("SELECT COUNT(*) FROM track") }, what)
                    for (wrong in listOf(
                        "SELECT COUNT(*) FROM album a WHERE song_count<>(SELECT COUNT(*) FROM track WHERE album_id=a.id) OR song_count=0",
                        "SELECT COUNT(*) FROM artist a WHERE song_count<>(SELECT COUNT(*) FROM track_artist WHERE artist_id=a.id AND role='artist') OR album_count<>(SELECT COUNT(DISTINCT t.album_id) FROM track_artist c JOIN track t ON t.id=c.track_id WHERE c.artist_id=a.id AND c.role='albumartist')",
                        "SELECT COUNT(*) FROM track WHERE album_id NOT IN (SELECT id FROM album)",
                    )) assertEquals(0L, db.read { long(wrong) }, "$what: $wrong")
                }
            }
        }
        assertEquals(setOf("album", "artist", "merged"), seen, "Each kind of change happened, and some albums and artists stayed as they were")
    }

    @Test fun formerAlbumsAreFoundAsByComparingEachWithEach() {
        val random = kotlin.random.Random(7)
        var found = 0
        repeat(400) {
            val ids = (1..8).map { "a$it" }
            val songs = (1..random.nextInt(1, 25)).map { "s$it" }
            // Some songs are gone, and some went to an album that has the id of a former one.
            val former = songs.groupBy { ids.random(random) }
            val now = songs.filter { random.nextInt(8) > 0 }.associateWith { if (random.nextInt(3) == 0) former.keys.random(random) else "n${random.nextInt(4)}" }.toMutableMap()
            val albums = FormerAlbums(former, now)
            for (candidate in (now.values + ids).distinct().shuffled(random)) {
                val expected = former.filterValues { members -> members.mapNotNull { now[it] }.distinct() == listOf(candidate) }.keys
                assertEquals(expected, albums.wholeIn(candidate).toSet())
                found += expected.size
                val to = (expected + ids + candidate).random(random)
                now.replaceAll { _, album -> if (album == candidate) to else album }
                albums.move(candidate, to)
            }
        }
        assertTrue(found > 100)
    }

    @Test fun everythingInTheCatalogHasItsMusicFolderRecorded() {
        val ctx = Fixtures.context(createTempDirectory("scan-visibility"))
        val music = ctx.config.musicFolder
        Fixtures.track(music.resolve("a/1.flac"), 0.2, tags("One", more = mapOf("genre" to "Folk", "composer" to "Writer")))
        ctx.scanner.scan()
        Fixtures.track(music.resolve("b/1.flac"), 0.3, tags("Two", "Later", "Bea;Cal", mapOf("genre" to "Dub", "composer" to "Second Writer")))
        ctx.scanner.scan()
        ctx.db.read {
            val missing = query("""SELECT type,id FROM (SELECT 'track' AS type,id FROM track UNION SELECT 'album',album_id FROM track UNION SELECT 'artist',artist_id FROM track_artist
                UNION SELECT 'artist',artist_id FROM album_artist UNION SELECT 'genre',i.id FROM track_genre g JOIN api_group_identity i ON i.type='genre' AND i.key=g.genre) live
                WHERE NOT EXISTS(SELECT 1 FROM api_catalog_visibility v WHERE v.type=live.type AND v.id=live.id AND v.source_id='1')""") { it.string("type") + " " + it.string("id") }
            assertEquals(emptyList(), missing)
            assertEquals(0L, long("SELECT COUNT(*) FROM api_journal j LEFT JOIN api_journal_visibility v ON v.seq=j.seq WHERE j.type IN ('track','album','artist','genre','source') AND v.seq IS NULL"))
        }
        ctx.close(); ctx.db.close()
    }
}
