package com.legitimateapps.dulcet.server.media

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * The songs being read, each opened once for everybody who reads it. On an NFS 4 share two openings of one file at the
 * same moment can hold each other up: the client waits up to five seconds for their answers to come in order, and one
 * song in ten started that much later. A song stays open for [restMillis] after its last reader, because an app asks for
 * it piece by piece.
 */
internal class OpenSongs(
    private val restMillis: Long = 60_000,
    private val nanoTime: () -> Long = System::nanoTime,
    private val opening: (Path) -> FileChannel = { FileChannel.open(it, StandardOpenOption.READ) },
) {
    /** A file put in the place of another is another file, and whoever still reads the old one keeps it. */
    internal data class Key(val path: Path, val file: Any?, val size: Long, val changed: Long)

    internal class Entry {
        var readers = 0
        var lastClose = 0L
        /** Counts the readers so far: a rest that began before the last of them came ends nothing. */
        var turn = 0L
        @Volatile var channel: FileChannel? = null
    }

    private val scope = CoroutineScope(Dispatchers.IO)
    private val entries = HashMap<Key, Entry>()

    /** Opens the song, or waits for whoever is opening it right now. Blocks on the disk. */
    fun open(path: Path): Song {
        val now = Files.readAttributes(path, BasicFileAttributes::class.java)
        val key = Key(path, now.fileKey(), now.size(), now.lastModifiedTime().toMillis())
        val entry = synchronized(entries) { entries.getOrPut(key, ::Entry).also { it.readers++; it.turn++ } }
        return Song(key, entry).also { song ->
            try { channel(key, entry) } catch (error: Exception) { song.close(); throw error }
        }
    }

    inner class Song internal constructor(internal val key: Key, private val entry: Entry) : AutoCloseable {
        private var closed = false

        fun share(): Song = synchronized(entries) {
            entry.readers++
            entry.turn++
            Song(key, entry)
        }

        fun stillWanted(graceNanos: Long): Boolean = synchronized(entries) {
            entry.readers > 1 || nanoTime() - entry.lastClose < graceNanos
        }

        fun read(buffer: ByteBuffer, position: Long): Int {
            val at = buffer.position()
            var failures = 0
            while (true) {
                val channel = channel(key, entry)
                try {
                    return channel.read(buffer, position)
                } catch (error: IOException) {
                    // An interrupted thread closes the channel it reads from, for all the others too: they open it anew.
                    if (Thread.currentThread().isInterrupted || ++failures > 2) throw error
                    synchronized(entry) { if (entry.channel === channel) entry.channel = null }
                    runCatching { channel.close() }
                    buffer.position(at)
                }
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            val turn = synchronized(entries) {
                entry.readers--
                entry.lastClose = nanoTime()
                entry.turn
            }
            scope.launch {
                delay(restMillis)
                rest(key, entry, turn)
            }
        }
    }

    private fun channel(key: Key, entry: Entry): FileChannel = entry.channel?.takeIf { it.isOpen } ?: synchronized(entry) {
        entry.channel?.takeIf { it.isOpen } ?: opening(key.path).also { entry.channel = it }
    }

    private fun rest(key: Key, entry: Entry, turn: Long) {
        // Whoever wants the song now waits for the closing, so that a closing and an opening don't cross either.
        synchronized(entry) {
            if (synchronized(entries) { entry.readers == 0 && entry.turn == turn }) {
                runCatching { entry.channel?.close() }
                entry.channel = null
            }
        }
        synchronized(entries) { if (entry.readers == 0 && entry.channel == null) entries.remove(key, entry) }
    }
}
