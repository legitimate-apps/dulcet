package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.media.OpenSongs
import com.legitimateapps.dulcet.server.media.WholeSongs
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.ClosedByInterruptException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.test.runTest
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What nobody would see go wrong: a second opening costs seconds on a network share, and only sometimes. */
class OpenSongsTest {
    private val folder = Files.createTempDirectory("open-songs")
    private val song = folder.resolve("song.flac").also { Files.writeString(it, "first") }
    private val opened = CopyOnWriteArrayList<FileChannel>()

    @AfterTest fun clean() { folder.toFile().deleteRecursively() }

    private fun songs(rest: Long = 60_000) = OpenSongs(rest) { path: Path ->
        Thread.sleep(50)
        FileChannel.open(path).also(opened::add)
    }

    private fun OpenSongs.Song.text(): String {
        val buffer = ByteBuffer.allocate(16)
        read(buffer, 0)
        return String(buffer.array(), 0, buffer.position())
    }

    @Test fun everybodySharesOneOpening() {
        val songs = songs()
        val heard = CopyOnWriteArrayList<String>()
        List(8) { thread { songs.open(song).use { heard += it.text() } } }.forEach(Thread::join)
        assertEquals(List(8) { "first" }, heard)
        songs.open(song).use { it.text() }
        assertEquals(1, opened.size)
    }

    @Test fun aSongNobodyReadsIsClosedAndOpensAgain() {
        val songs = songs(rest = 100)
        val reader = songs.open(song)
        songs.open(song).close()
        Thread.sleep(300)
        assertTrue(opened.single().isOpen, "somebody still reads it")
        reader.close()
        val end = System.nanoTime() + 5_000_000_000
        while (opened.single().isOpen && System.nanoTime() < end) Thread.sleep(10)
        assertFalse(opened.single().isOpen)
        assertEquals("first", songs.open(song).use { it.text() })
        assertEquals(2, opened.size)
    }

    @Test fun aShortRangeKeepsReadingAheadForThirtySecondsAfterClose() = runTest {
        val second = 1_000_000_000L
        var now = 0L
        val songs = OpenSongs(nanoTime = { now })
        val positions = mutableListOf<Long>()
        val whole = WholeSongs(songs, this) { buffer, at ->
            positions.add(at)
            now += second
            read(buffer.limit(1), at)
        }
        whole.open(song).use {
            assertEquals(1, it.read(ByteBuffer.allocate(1), 0))
            now = 60 * second
        }
        now += 28 * second
        testScheduler.runCurrent()
        assertEquals(listOf(0L, 1L), positions)
        whole.open(song).close()
        testScheduler.runCurrent()
        assertEquals(listOf(0L, 1L, 0L, 1L, 2L, 3L, 4L), positions)
    }

    @Test fun anInterruptedReaderEndsNobodyElses() {
        val songs = songs()
        val other = songs.open(song)
        var failure: Exception? = null
        thread {
            songs.open(song).use {
                Thread.currentThread().interrupt()
                try { it.text() } catch (error: Exception) { failure = error }
            }
        }.join()
        assertIs<ClosedByInterruptException>(failure)
        assertEquals("first", other.text())
    }

    @Test fun aFilePutInItsPlaceIsReadAnew() {
        val songs = songs()
        val before = songs.open(song)
        Files.move(folder.resolve("new.flac").also { Files.writeString(it, "second") }, song, StandardCopyOption.REPLACE_EXISTING)
        assertEquals("second", songs.open(song).use { it.text() })
        assertEquals("first", before.text())
    }
}
