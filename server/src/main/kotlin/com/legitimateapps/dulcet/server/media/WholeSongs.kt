package com.legitimateapps.dulcet.server.media

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.RandomAccessFile
import java.nio.file.Path

/**
 * Reads a song whole as soon as somebody starts it, for the system to keep in memory. An app on a slow line asks for it
 * piece by piece over minutes, and each piece would wait for the disks anew: with a backup on the same disks single
 * pieces then took longer than the seconds the app had left.
 */
internal class WholeSongs {
    private val scope = CoroutineScope(Dispatchers.IO)
    private val turns = Semaphore(4)
    private val lately = LinkedHashMap<Path, Long>()

    fun read(path: Path) {
        val now = System.nanoTime()
        synchronized(lately) {
            lately.values.removeIf { now - it > LATELY_NANOS }
            if (lately.putIfAbsent(path, now) != null) return
        }
        scope.launch {
            turns.withPermit {
                runCatching {
                    RandomAccessFile(path.toFile(), "r").use { file ->
                        if (file.length() > MOST) return@use
                        val piece = ByteArray(1 shl 20)
                        while (file.read(piece) >= 0) Unit
                    }
                }.onFailure { synchronized(lately) { lately.remove(path) } }
            }
        }
    }

    private companion object {
        /** After this the system may have given the memory to something else. Where it hasn't, reading again costs next to nothing. */
        const val LATELY_NANOS = 300_000_000_000L
        const val MOST = 200L shl 20
    }
}
