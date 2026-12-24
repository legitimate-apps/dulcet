package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.v1.CoversAhead
import com.legitimateapps.dulcet.server.v1.Principal
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.io.path.createTempDirectory
import kotlin.test.*

/** The server reads covers before anybody opens the page they are on. */
class CoversAheadTest {
    private val root = createTempDirectory("covers-ahead")
    private val asked = root.resolve("asked")
    private val music = Files.createDirectories(root.resolve("music")).toRealPath()

    /** Four albums; the last song of the third has a stream that is said to be a picture and gives none. */
    private fun library(test: ServerContext.() -> Unit) {
        val picture = root.resolve("picture.jpg").also { Fixtures.jpeg(it, 64) }
        for (i in 1..4) Fixtures.track(music.resolve("$i/1.mp3"), 0.2 + i / 10.0, mapOf("title" to "Song $i", "album" to "Album $i", "artist" to "Artist"), picture)
        Files.copy(picture, music.resolve("4/cover.jpg"))
        val ffmpeg = root.resolve("ffmpeg")
        Files.writeString(ffmpeg, "#!/bin/sh\nprevious=''\nfor last; do if [ \"$" + "previous\" = -i ]; then file=$" + "last; fi; previous=$" + "last; done\necho \"$" + "file\" >> '$asked'\ncase \"$" + "file\" in */3/*) exit 1;; esac\nexec '${Fixtures.ffmpeg}' \"$" + "@\"\n")
        ffmpeg.toFile().setExecutable(true)
        opened { scanner.scan(); db.write { for (i in 1..4) execute("UPDATE album SET created=? WHERE name=?", i, "Album $i") }; test() }
    }
    private fun opened(test: ServerContext.() -> Unit) {
        val config = Config(musicFolder = music, dataFolder = Files.createDirectories(root.resolve("data")), scanOnStart = false, port = 0, bind = "127.0.0.1",
            ffmpeg = root.resolve("ffmpeg").toString(), ffprobe = Fixtures.ffprobe, lrclibUrl = null, discover = com.legitimateapps.dulcet.server.discover.DiscoverSettings(enabled = false))
        Db.open(config.dataFolder.resolve("library.db")).use { db -> ServerContext(config, db).use { it.test() } }
    }
    /** The albums whose song files were read since the last call, in order. */
    private fun read(): String = if (Files.exists(asked)) Files.readAllLines(asked).joinToString("") { Path.of(it).parent.fileName.toString() }.also { Files.delete(asked) } else ""
    private fun ServerContext.pass(busy: () -> Boolean = { false }) = CoversAhead(this, busy).pass()
    private fun awaitThat(what: String, condition: () -> Boolean) {
        val until = System.nanoTime() + 60_000_000_000L
        while (!condition()) { check(System.nanoTime() < until) { "Timed out: $what" }; Thread.sleep(2) }
    }

    @Test fun everyCoverIsReadOnceTheNewestAndMostPlayedFirst() = library {
        val user = users.create("listener", "first-password", false)
        db.write { execute("INSERT INTO annotation(user_id,item_type,item_id,play_count) SELECT ?,'song',id,5 FROM track WHERE title='Song 1'", user.id) }
        assertTrue(pass())
        assertEquals("1324", read(), "One picture for every album first, then the songs of the fourth, which has a cover beside them")
        // Everything is there: what a page needs is known without opening a file, and the one without a picture is not asked again.
        artwork.onPictureRead = { fail("A page had to read a picture") }
        val p = Principal(user, "test", null, setOf("catalog:read"))
        for (i in listOf(1, 2, 4)) for (id in listOf("SELECT id FROM album WHERE name='Album $i'", "SELECT id FROM track WHERE title='Song $i'")) assertNotNull(apiMedia.artworkRef(db.read { string(id)!! }, p))
        assertTrue(pass())
        assertEquals("", read())
        artwork.onPictureRead = null
        // A replaced file is news, also the one that had no picture.
        Files.copy(music.resolve("2/1.mp3"), root.resolve("same.mp3"))
        Files.delete(music.resolve("2/1.mp3")); Files.copy(root.resolve("same.mp3"), music.resolve("2/1.mp3"))
        Files.delete(music.resolve("3/1.mp3")); Files.copy(root.resolve("same.mp3"), music.resolve("3/1.mp3"))
        scanner.scan(force = false)
        assertTrue(pass())
        assertEquals("23", read().toSortedSet().joinToString(""))
    }

    @Test fun aPassCutShortGoesOnAfterARestart() {
        library {
            val covers = CoversAhead(this) { false }
            var reads = 0
            artwork.onPictureRead = { if (++reads == 3) covers.close() }
            covers.pass()
        }
        val before = read()
        assertTrue(before.length in 1..3, before)
        opened { assertTrue(pass()) }
        val all = before + read()
        assertEquals("1234", all.toSortedSet().joinToString(""))
        assertEquals(4, all.length, all)
    }

    /** Scans come every few minutes and end a pass, so albums without a cover must not wait for the songs of those that have one. */
    @Test fun theNextPassGoesOnWithAlbumsWithoutACoverAndSongsThatDifferKeepTheirOwn() = library {
        val other = root.resolve("other.jpg").also { Fixtures.jpeg(it, 48) }
        Fixtures.track(music.resolve("1/2.mp3"), 0.5, mapOf("title" to "Other", "album" to "Album 1", "artist" to "Artist", "track" to "2"), other)
        scanner.scan(force = false)
        val user = users.create("listener", "first-password", false)
        fun covers() = db.read { query("SELECT id FROM track ORDER BY path") { it.string("id") } }
            .let { ids -> catalog.songsById(user.id, ids, "song").joinToString(" ") { (it["coverArt"] as String).take(2) } }
        assertEquals("al al al al al", covers(), "Nothing is known yet")
        val cut = CoversAhead(this) { false }
        var reads = 0
        artwork.onPictureRead = { if (++reads == 3) cut.close() }
        cut.pass()
        artwork.onPictureRead = null
        assertTrue(pass())
        val all = read()
        assertEquals("123", all.take(3).toSortedSet().joinToString(""), all)
        assertEquals("14", all.drop(3).toSortedSet().joinToString(""), all)
        assertEquals("mf mf al al al", covers())
    }

    /** Our apps ask for covers the OpenSubsonic way. */
    @Test fun whatWasReadAheadAnswersGetCoverArtWithoutReadingTheSongAgain() = library {
        val user = users.create("listener", "first-password", false)
        val song = db.read { string("SELECT id FROM track WHERE title='Song 2'")!! }
        val album = db.read { string("SELECT id FROM album WHERE name='Album 2'")!! }
        db.write {
            execute("INSERT INTO playlist(id,name,owner_id,created,changed) VALUES('list','List',?,0,0)", user.id)
            execute("INSERT INTO playlist_track(playlist_id,position,track_id) VALUES('list',0,?)", song)
        }
        assertTrue(pass())
        read()
        val picture = Files.readAllBytes(root.resolve("picture.jpg"))
        for (id in listOf("al-$album", "mf-$song", "pl-list", album, song)) {
            assertContentEquals(picture, artwork.image(id, null, user)!!.bytes, id)
            for (size in listOf(32, 300)) assertEquals("image/jpeg", artwork.image(id, size, user)!!.contentType, "$id $size")
        }
        assertEquals("", read(), "No song file was opened")
        val copies = config.dataFolder.resolve("cache/art/embedded")
        assertFalse(Files.exists(copies) && Files.walk(copies).use { files -> files.anyMatch(Files::isRegularFile) }, "No copy of its own for a song")
        // The folder's picture and the song's own are both replaced, and no scan has seen it.
        val other = root.resolve("other.jpg").also { Fixtures.jpeg(it, 48) }
        Files.delete(music.resolve("2/1.mp3")); Fixtures.track(music.resolve("2/1.mp3"), 0.4, mapOf("title" to "Song 2", "album" to "Album 2", "artist" to "Artist"), other)
        Files.copy(other, music.resolve("4/cover.jpg"), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        for (id in listOf("al-$album", "mf-$song", "pl-list", "al-" + db.read { string("SELECT id FROM album WHERE name='Album 4'")!! })) assertContentEquals(Files.readAllBytes(other), artwork.image(id, null, user)!!.bytes, id)
    }

    @Test fun aPictureThatCouldNotBeReadOrKeptIsNotTakenForNone() = library {
        fun none() = db.read { long("SELECT COUNT(*) FROM api_artwork_none") }
        val ffmpeg = root.resolve("ffmpeg")
        ffmpeg.toFile().setExecutable(false)
        assertFalse(pass(), "Songs are left to be read")
        assertEquals(0L, none(), "It could not start")
        ffmpeg.toFile().setExecutable(true)
        val program = Files.readString(ffmpeg)
        Files.writeString(ffmpeg, "#!/bin/sh\nexec sleep 60\n")
        artwork.aheadLimitMillis = 300
        assertFalse(pass())
        assertEquals(0L, none(), "It was stopped")
        Files.writeString(ffmpeg, program)
        artwork.aheadLimitMillis = 60_000
        val pictures = config.dataFolder.resolve("cache/api-artwork").toFile()
        pictures.listFiles()!!.forEach { it.delete() }
        pictures.setWritable(false)
        try { assertFalse(pass()) } finally { pictures.setWritable(true) }
        // Only the third has none, whatever became of the others.
        assertTrue(none() <= 1, "They could not be kept")
        assertTrue(pass())
        assertEquals(1L, none())
        assertEquals(3L, db.read { long("SELECT COUNT(*) FROM api_artwork_source WHERE key LIKE 'embedded|%'") })
    }

    @Test fun picturesWhoseFilesAreGoneAreReadAgain() = library {
        assertTrue(pass())
        read()
        Files.list(config.dataFolder.resolve("cache/api-artwork")).use { it.toList() }.forEach(Files::delete)
        assertTrue(pass())
        assertEquals("124", read().toSortedSet().joinToString(""))
    }

    @Test fun nothingIsReadWhileSomebodyWaits() = library {
        val busy = AtomicBoolean(true)
        val looked = CountDownLatch(3)
        val done = CompletableFuture.supplyAsync({ pass { looked.countDown(); busy.get() } }, { thread(isDaemon = true, block = it::run) })
        assertTrue(looked.await(60, TimeUnit.SECONDS))
        assertEquals("", read())
        busy.set(false)
        assertTrue(done.get(60, TimeUnit.SECONDS))
        assertEquals(4, read().length)
    }

    @Test fun aDriveThatIsAwayIsNotTakenForSongsWithoutPictures() = library {
        for (i in 5..9) Fixtures.track(music.resolve("$i/1.mp3"), 0.2 + i / 10.0, mapOf("title" to "Song $i", "album" to "Album $i", "artist" to "Artist"), root.resolve("picture.jpg"))
        scanner.scan(force = false)
        Files.move(music, root.resolve("away")); Files.createDirectory(music)
        assertFalse(pass())
        assertEquals("", read())
        assertEquals(0L, db.read { long("SELECT COUNT(*) FROM api_artwork_none") })
        Files.delete(music); Files.move(root.resolve("away"), music)
        assertTrue(pass())
        assertEquals("123456789", read().toSortedSet().joinToString(""))
    }
}
