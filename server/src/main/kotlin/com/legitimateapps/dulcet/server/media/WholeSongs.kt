package com.legitimateapps.dulcet.server.media

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Path

/**
 * Reads a song whole as soon as somebody starts it, for the system to keep in memory. An app on a slow line asks for it
 * piece by piece over minutes, and each piece would wait for the disks anew: with a backup on the same disks single
 * pieces then took longer than the seconds the app had left.
 */
internal class WholeSongs(
    private val songs: OpenSongs,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO),
    private val readPiece: OpenSongs.Song.(ByteBuffer, Long) -> Int = { buffer, at -> read(buffer, at) },
) {
    private val turns = Semaphore(4)
    // A running read has no completion time and must not age out while it waits for the disk.
    private val lately = LinkedHashMap<OpenSongs.Key, Long?>()

    /** A converter opens its own input. Hold a reader for it only once a cache miss needs encoding. */
    inner class Conversion(private val path: Path) : AutoCloseable {
        private var reader: OpenSongs.Song? = null

        fun start() {
            if (reader == null) reader = try { open(path) } catch (_: IOException) { null }
        }

        override fun close() { reader?.close() }
    }

    fun open(path: Path, ahead: Boolean = true): OpenSongs.Song {
        val reader = songs.open(path)
        if (!ahead || reader.key.size > MOST) return reader
        val now = System.nanoTime()
        synchronized(lately) {
            lately.values.removeIf { it != null && now - it > LATELY_NANOS }
            if (reader.key in lately) return reader
            lately[reader.key] = null
        }
        val song = reader.share()
        scope.launch {
            song.use {
                turns.withPermit {
                    val complete = runCatching {
                        val piece = ByteBuffer.allocate(1 shl 20)
                        var position = 0L
                        while (position < song.key.size) {
                            synchronized(lately) {
                                if (!song.stillWanted(GRACE_NANOS)) {
                                    lately.remove(song.key)
                                    return@withPermit
                                }
                            }
                            val read = song.readPiece(piece.clear(), position)
                            if (read < 0) break
                            position += read
                        }
                        position == song.key.size
                    }.getOrDefault(false)
                    synchronized(lately) {
                        if (complete) lately[song.key] = System.nanoTime() else lately.remove(song.key)
                    }
                }
            }
        }
        return reader
    }

    private companion object {
        const val GRACE_NANOS = 30_000_000_000L
        /** After this the system may have given the memory to something else. Where it hasn't, reading again costs next to nothing. */
        const val LATELY_NANOS = 300_000_000_000L
        const val MOST = 200L shl 20
    }
}
