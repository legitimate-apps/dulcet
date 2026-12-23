package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.db.Db
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.server.testing.testApplication
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.io.path.createTempDirectory
import kotlin.test.*

/** Reading goes on while something is being written, and each side sees what it should. */
class DbReadersTest {
    /** Runs [during] while another thread is in the middle of a write that has renamed folder 1 to "After". */
    private fun Db.whileWriting(during: () -> Unit) {
        val writing = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val writer = thread {
            write {
                execute("UPDATE music_folder SET name='After' WHERE id=1")
                writing.countDown()
                finish.await(60, TimeUnit.SECONDS)
            }
        }
        writing.await()
        try { during() } finally { finish.countDown(); writer.join() }
    }

    /** What [work] answers within ten seconds, so that waiting for the writer is a failure and not a hang. */
    private fun <T> promptly(work: () -> T): T =
        java.util.concurrent.CompletableFuture.supplyAsync(work).get(10, TimeUnit.SECONDS)

    private fun Db.folder() = read { string("SELECT name FROM music_folder WHERE id=1") }

    private fun folderDb() = Db.temporary().also { it.write { execute("INSERT INTO music_folder VALUES(1,'Before','music')") } }

    @Test fun aReadDuringALongWriteAnswersWithWhatWasThereBefore() = folderDb().use { db ->
        db.whileWriting { assertEquals("Before", promptly { db.folder() }) }
        assertEquals("After", db.folder())
    }

    @Test fun manyReadsAtOnceDuringAWriteAllAnswer() = folderDb().use { db ->
        db.whileWriting {
            val answers = (1..40).map { java.util.concurrent.CompletableFuture.supplyAsync({ db.read { Thread.sleep(5); db.folder() } }, { thread(block = it::run) }) }
            assertEquals(setOf<String?>("Before"), answers.map { it.get(10, TimeUnit.SECONDS) }.toSet())
        }
    }

    @Test fun aReadKeepsItsSnapshotAndAWriteSeesItself() = folderDb().use { db ->
        db.read {
            assertEquals("Before", string("SELECT name FROM music_folder"))
            thread { db.write { execute("UPDATE music_folder SET name='Other'") } }.join()
            assertEquals("Before", string("SELECT name FROM music_folder"))
            assertEquals("Before", db.folder())
        }
        db.write {
            execute("UPDATE music_folder SET name='Mine'")
            assertEquals("Mine", db.folder())
        }
        assertEquals("Mine", db.folder())
    }

    @Test fun aReadThatWritesRunsAgainAsOneWriteEvenWhenItHidTheRefusal() = folderDb().use { db ->
        val observed = ArrayList<String?>()
        db.beforeCommit { observed += it.string("SELECT name FROM music_folder") }
        assertEquals("Direct", db.read { execute("UPDATE music_folder SET name='Direct'"); string("SELECT name FROM music_folder") })
        assertEquals("Nested", db.read { db.write { execute("UPDATE music_folder SET name='Nested'") }; string("SELECT name FROM music_folder") })
        db.read { runCatching { execute("UPDATE music_folder SET name='Hidden'") } }
        assertEquals("Hidden", db.folder())
        assertEquals(listOf<String?>("Direct", "Nested", "Hidden"), observed)
        // And all of it goes back when it fails.
        assertFailsWith<IllegalStateException> { db.read { execute("UPDATE music_folder SET name='Lost'"); error("no") } }
        assertEquals("Hidden", db.folder())
    }

    @Test fun aPostponedWriteWaitsForNobodyAndGoesWithTheNextOne() = folderDb().use { db ->
        db.read {
            db.later("name") { execute("UPDATE music_folder SET name='Earlier'") }
            db.later("name") { execute("UPDATE music_folder SET name='Later'") }
            assertEquals("Before", string("SELECT name FROM music_folder"))
        }
        assertEquals("Later", db.folder(), "Nobody was writing when the read ended")
        // While somebody writes it waits, also when that write comes to nothing.
        runCatching { db.write { thread { db.later("name") { execute("UPDATE music_folder SET name='Postponed'") } }.join(); error("rolled back") } }
        assertEquals("Later", db.read { string("SELECT name FROM music_folder") })
        db.write { }
        assertEquals("Postponed", db.folder())
    }

    @Test fun bookkeepingIsLeftOutWhileSomeoneElseWrites() = folderDb().use { db ->
        db.whileWriting { assertFalse(promptly { db.writeIfFree { execute("UPDATE music_folder SET name='Kept waiting'") } }) }
        assertEquals("After", db.folder())
        assertTrue(db.writeIfFree { execute("UPDATE music_folder SET name='Free'") })
        assertEquals("Free", db.folder())
    }

    @Test fun readersFollowARestoredDatabase() = folderDb().use { db ->
        val backup = createTempDirectory("dulcet-readers").resolve("checkpoint.db")
        assertEquals("Before", db.folder())
        db.checkpoint(backup)
        db.write { execute("UPDATE music_folder SET name='After'") }
        assertEquals("After", db.folder())
        db.restore(backup)
        assertEquals("Before", db.folder())
    }

    @Test fun requestsAreAnsweredWhileSomethingIsWritten() = testApplication {
        val ctx = Fixtures.context(createTempDirectory("dulcet-readers"))
        val listener = ctx.users.create("listener", "listener-password", true)
        Fixtures.track(ctx.config.musicFolder.resolve("one/song.flac"), tags = mapOf("title" to "Song", "album" to "Album", "artist" to "Artist"))
        ctx.scanner.scan()
        val song = ctx.db.read { string("SELECT id FROM track")!! }
        val album = ctx.db.read { string("SELECT id FROM album")!! }
        val token = ctx.apiAuth.bootstrapPersonal(listener, setOf("catalog:read", "user:read"))
        application { dulcetModule(ctx) }
        // Once beforehand: a first look at an album stores which picture it has.
        val v1 = suspend { client.get("/dulcet/v1/albums/$album") { header("Authorization", "Bearer $token"); header("Dulcet-Device-Id", "phone") }.bodyAsText() }
        assertTrue("\"Album\"" in v1())
        val writing = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val writer = thread { ctx.db.write { writing.countDown(); finish.await(60, TimeUnit.SECONDS) } }
        writing.await()
        try {
            kotlinx.coroutines.withTimeout(20_000) {
                assertEquals("fLaC", client.get("/rest/stream?u=listener&p=listener-password&v=1.16.1&c=test&id=$song&format=raw").bodyAsText().take(4))
                assertEquals("ok", client.rest("getAlbum", "listener", "listener-password", "id" to album)["status"].toString().trim('"'))
                assertTrue("Song" in client.rest("search3", "listener", "listener-password", "query" to "song").toString())
                assertTrue("\"Album\"" in v1())
            }
        } finally { finish.countDown(); writer.join() }
        ctx.close(); ctx.db.close()
    }
}
