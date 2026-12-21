package com.legitimateapps.dulcet.server.media

import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.nio.file.Files
import java.nio.file.Path
import java.io.IOException
import java.nio.file.attribute.BasicFileAttributes
import kotlin.math.ceil
import kotlin.math.roundToLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay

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

internal data class SourceIdentity(val size: Long, val modified: java.nio.file.attribute.FileTime) {
    companion object {
        fun read(path: Path) = Files.readAttributes(path, BasicFileAttributes::class.java).let {
            SourceIdentity(it.size(), it.lastModifiedTime())
        }
    }
}

internal class Mp3Cache(private val transcoder: Transcoder) : AutoCloseable {
    // One inode holds both the sparse audio and a readiness byte per block after
    // the audio extent. Every request pins that same handle through its last read.
    private class Entry(val file: RandomAccessFile) {
        var users = 0
        val pending = mutableMapOf<Long, CompletableDeferred<ByteArray>>()
    }
    private companion object {
        val entries = mutableMapOf<Path, Entry>()
    }
    // Bound outstanding responses that can need another encode after sending headers.
    // One admission is reserved for a new song, even under scattered range requests.
    private var streaming = 0
    private var closed = false
    override fun close() = synchronized(entries) { closed = true }

    // A stable shard lock closes the cross-process open-before-lock race with
    // unlink. Never hold it while waiting for an encode or sending the response.
    private inline fun <T> withShardLock(path: Path, action: () -> T): T {
        Files.createDirectories(path.parent)
        return FileChannel.open(path.parent.resolve(".owner"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            .use { channel -> channel.lock().use { action() } }
    }

    private fun acquire(path: Path): Entry = synchronized(entries) {
        check(!closed)
        entries.getOrPut(path) {
            withShardLock(path) {
                val file = RandomAccessFile(path.toFile(), "rw")
                try {
                    if (file.channel.tryLock() == null) throw TranscodeBusyException()
                    Entry(file)
                } catch (e: Exception) {
                    file.close()
                    if (e is java.nio.channels.OverlappingFileLockException) throw TranscodeBusyException()
                    throw e
                }
            }
        }.also { it.users++ }
    }

    /** Evict both the audio and its completion map, only while exclusively owned. */
    fun evict(path: Path): Boolean = synchronized(entries) {
        if (path in entries) return false
        withShardLock(path) {
            if (!Files.exists(path)) return false
            FileChannel.open(path, StandardOpenOption.WRITE).use { channel ->
                val lock = channel.tryLock() ?: return false
                lock.use { Files.deleteIfExists(path) }
            }
        }
    }

    inner class File(
        val source: Path, val path: Path, val layout: Mp3Layout,
        private val identity: SourceIdentity = SourceIdentity.read(source),
        private val encoder: Transcoder.EncoderBuild? = null
    ) : AutoCloseable {
        private val entry = acquire(path)

        private var admitted = false

        fun admitStream(opening: Boolean) = synchronized(entries) {
            if (streaming >= (if (opening) 16 else 15)) throw TranscodeBusyException()
            streaming++
            admitted = true
        }

        override fun close() = synchronized(entries) {
            if (admitted) streaming--
            if (--entry.users == 0) {
                entries.remove(path)
                // Denied or failed admission must not accumulate empty cache entries.
                try {
                    if (entry.file.length() == 0L) withShardLock(path) { Files.deleteIfExists(path) }
                } finally {
                    entry.file.close()
                }
            }
        }

        // Headers have already been committed. Only admitted requests may wait for
        // another block, and only while the request coroutine is still alive.
        suspend fun continuation(position: Long): ByteArray {
            check(admitted)
            while (true) {
                try {
                    return block(position, opening = false)
                } catch (_: TranscodeBusyException) {
                    delay(25)
                }
            }
        }

        private fun verifySource() {
            if (SourceIdentity.read(source) != identity) throw IOException("Source changed during stream")
            if (encoder != null && SourceIdentity.read(encoder.executable) != encoder.identity)
                throw IOException("Encoder changed during stream")
        }

        // Only the request that wins admission encodes, in its own coroutine.
        // Cancellation can leave at most this block running. Followers share its result.
        suspend fun block(position: Long, opening: Boolean): ByteArray {
            currentCoroutineContext().ensureActive()
            verifySource()
            val number = position / layout.block
            val base = number * layout.block
            val size = minOf(layout.length - base, layout.block.toLong()).toInt()
            val mark = layout.length + number
            val mine = CompletableDeferred<ByteArray>()
            val existing = synchronized(entry) {
                val file = entry.file
                file.seek(mark)
                if (file.read() == 1) {
                    file.seek(base)
                    return ByteArray(size).also { file.readFully(it) }
                }
                entry.pending.putIfAbsent(number, mine)
            }
            if (existing != null) return existing.await()
            try {
                val bytes = encode(number, size, opening)
                verifySource()
                synchronized(entry) {
                    entry.file.seek(base)
                    entry.file.write(bytes)
                    entry.file.seek(mark)
                    entry.file.write(1)
                }
                mine.complete(bytes)
                return bytes
            } catch (error: Throwable) {
                mine.completeExceptionally(error)
                throw error
            } finally {
                synchronized(entry) { entry.pending.remove(number) }
            }
        }

        private fun encode(number: Long, size: Int, opening: Boolean): ByteArray {
            val skip = if (number == 0L) 0 else 25
            val frames = skip + size / layout.frame + 2
            val process = transcoder.mp3Block(source, layout.rate, maxOf(0L, number * 3000 - 600), frames, opening)
            try {
                // Drain the priming and lookahead frames before checking the exit code.
                val output = process.inputStream.use { it.readNBytes((frames + 8) * layout.frame + 1) }
                val start = skip * layout.frame
                if (process.waitFor() != 0 || output.size <= start || output.size % layout.frame != 0)
                    throw IOException("Failed or empty MP3 block")
                for (i in output.indices step layout.frame) {
                    if ((0..2).any { output[i + it] != layout.silence[it] })
                        throw IOException("Invalid MP3 frame")
                }
                val count = minOf(output.size - start, size)
                if (count < size && (number + 1) * layout.block < layout.length)
                    throw IOException("Short interior MP3 block")
                return ByteArray(size).also { bytes ->
                    output.copyInto(bytes, 0, start, start + count)
                    for (i in count until size step layout.frame) layout.silence.copyInto(bytes, i)
                }
            } finally {
                process.destroyForcibly()
            }
        }
    }
}
