package com.legitimateapps.dulcet.server.media

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path

/**
 * Reads a song whole as soon as somebody starts it, for the system to keep in memory. An app on a slow line asks for it
 * piece by piece over minutes, and each piece would wait for the disks anew: with a backup on the same disks single
 * pieces then took longer than the seconds the app had left.
 */
internal class WholeSongs(private val songs: OpenSongs) {
    private val scope = CoroutineScope(Dispatchers.IO)
    private val turns = Semaphore(4)
    private val lately = LinkedHashMap<Path, Long>()

    /** Comes back once the song is open: ffmpeg, which opens it for itself, must not do so at the same moment ([OpenSongs]). */
    suspend fun read(path: Path) = withContext(Dispatchers.IO) {
        // A song that can't be opened is told by whoever answers the request.
        val song = try { songs.open(path) } catch (_: IOException) { return@withContext }
        val now = System.nanoTime()
        val first = synchronized(lately) {
            lately.values.removeIf { now - it > LATELY_NANOS }
            lately.putIfAbsent(path, now) == null
        }
        if (!first) return@withContext song.close()
        scope.launch {
            song.use {
                turns.withPermit {
                    runCatching {
                        if (Files.size(path) > MOST) return@runCatching
                        val piece = ByteBuffer.allocate(1 shl 20)
                        var position = 0L
                        while (true) {
                            val read = song.read(piece.clear(), position)
                            if (read < 0) break
                            position += read
                        }
                    }.onFailure { synchronized(lately) { lately.remove(path) } }
                }
            }
        }
        Unit
    }

    private companion object {
        /** After this the system may have given the memory to something else. Where it hasn't, reading again costs next to nothing. */
        const val LATELY_NANOS = 300_000_000_000L
        const val MOST = 200L shl 20
    }
}
