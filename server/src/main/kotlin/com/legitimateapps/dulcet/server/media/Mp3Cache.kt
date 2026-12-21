package com.legitimateapps.dulcet.server.media

import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil
import kotlin.math.roundToLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive

/** MPEG-1 Layer III at 48 kHz: 1152 samples = 24 ms, exactly 3 bytes per kb/s.
 * Reserve one flush frame for LAME. The representation is defined in whole frames even
 * if the demuxer's duration was rounded or a damaged input ends early. */
internal class Mp3Layout(val rate: Int, duration: Double) {
    private val index = rates.indexOf(rate) + 1
    val frame = rate * 3
    val block = 125 * frame // three seconds
    val length = (ceil((duration * 48000).roundToLong() / 1152.0).toLong() + 1) * frame
    // MPEG-1, layer III, no CRC, 48 kHz, stereo. Zero side info means zero granule data.
    val silence = ByteArray(frame).apply {
        this[0] = 0xff.toByte()
        this[1] = 0xfb.toByte()
        this[2] = ((index shl 4) or 4).toByte()
    }

    companion object {
        val rates = listOf(32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
    }
}

internal class Mp3Cache(private val transcoder: Transcoder) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pending = ConcurrentHashMap<Pair<Path, Long>, Block>()
    override fun close() = scope.cancel()

    private class Progress(val bytes: Int, val failure: Throwable? = null)
    private class Block {
        val promoted = CompletableDeferred<Unit>()
        val progress = MutableStateFlow(Progress(0))
    }

    /** One sparse file, one completion byte per block. A hole is never readable.
     * A cancelled subscriber leaves at most the current block running. */
    inner class File(val source: Path, val path: Path, val layout: Mp3Layout) {
        private val ready = path.resolveSibling("${path.fileName}.ready")

        private fun complete(number: Long, end: Long): Boolean {
            if (!Files.exists(path) || Files.size(path) < end || !Files.exists(ready)) return false
            return RandomAccessFile(ready.toFile(), "r").use { it.seek(number); it.read() == 1 }
        }

        suspend fun available(position: Long, opening: Boolean): Int {
            val number = position / layout.block
            val base = number * layout.block
            val size = minOf(layout.length - base, layout.block.toLong()).toInt()
            val offset = (position - base).toInt()
            val key = path to number
            val block = pending[key] ?: run {
                if (complete(number, base + size)) return size - offset
                val fresh = Block().also { if (opening) it.promoted.complete(Unit) }
                pending.putIfAbsent(key, fresh) ?: fresh.also {
                    scope.async {
                        if (complete(number, base + size)) fresh.progress.value = Progress(size)
                        else fill(number, base, size, fresh)
                    }.invokeOnCompletion { failure ->
                        if (failure != null) fresh.progress.value = Progress(0, failure)
                        pending.remove(key, fresh)
                    }
                }
            }
            if (opening) block.promoted.complete(Unit)
            val state = block.progress.first { it.failure != null || it.bytes > offset }
            state.failure?.let { throw it }
            return state.bytes - offset
        }

        private suspend fun fill(number: Long, base: Long, size: Int, block: Block) {
            Files.createDirectories(path.parent)
            // A cache eviction may remove the audio before its index. Reset stale
            // completion flags before a distant write can make the sparse file look full.
            synchronized(pending) {
                if (!Files.exists(path)) {
                    Files.deleteIfExists(ready)
                    Files.createFile(path)
                }
            }
            // Start 600 ms early (25 complete frames) to prime filters and encoder.
            // Encode past the boundary so only the real end can flush LAME's delay.
            val skip = if (number == 0L) 0 else 25
            val process = transcoder.mp3Block(source, layout.rate, maxOf(0L, number * 3000 - 600),
                skip + size / layout.frame + 2, block.promoted)
            try {
                RandomAccessFile(path.toFile(), "rw").use { file ->
                    file.seek(base)
                    process.inputStream.use { input ->
                        input.readNBytes(skip * layout.frame)
                        var written = 0
                        val buffer = ByteArray(layout.frame * 8)
                        while (written < size && scope.isActive) {
                            val count = input.readNBytes(buffer, 0, minOf(buffer.size, size - written))
                            var valid = 0
                            while (valid + layout.frame <= count &&
                                buffer[valid] == layout.silence[0] && buffer[valid + 1] == layout.silence[1] &&
                                buffer[valid + 2] == layout.silence[2]) valid += layout.frame
                            if (valid > 0) file.write(buffer, 0, valid)
                            written += valid
                            if (count == 0 || valid != count) {
                                while (written < size) {
                                    file.write(layout.silence)
                                    written += layout.frame
                                }
                            }
                            block.progress.value = Progress(written)
                        }
                        if (written == size) RandomAccessFile(ready.toFile(), "rw").use {
                            it.seek(number)
                            it.write(1)
                        }
                    }
                }
            } finally {
                process.destroyForcibly()
            }
        }
    }
}
