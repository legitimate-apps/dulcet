package com.legitimateapps.dulcet.server.media

import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.nio.file.Files
import java.nio.file.Path
import java.io.IOException
import java.io.OutputStream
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

    // Every block starts a fresh encoder, including its own 600 ms of lead-in after a seek.
    inner class Part(private val number: Long) {
        private val skip = if (number == 0L) 0 else 25
        val startMillis = maxOf(0L, number * 3000 - 600)
        val size = minOf(length - number * block, block.toLong()).toInt()
        val frames = skip + size / frame + 2

        fun audio(output: ByteArray): ByteArray {
            val start = skip * frame
            if (output.size <= start || output.size % frame != 0)
                throw IOException("Failed or empty MP3 block")
            for (i in output.indices step frame) {
                if ((0..2).any { output[i + it] != silence[it] })
                    throw IOException("Invalid MP3 frame")
            }
            val count = minOf(output.size - start, size)
            if (count < size && (number + 1) * block < length)
                throw IOException("Short interior MP3 block")
            return ByteArray(size).also { bytes ->
                output.copyInto(bytes, 0, start, start + count)
                for (i in count until size step frame) silence.copyInto(bytes, i)
            }
        }
    }

    companion object {
        val rates = listOf(32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
    }
}

internal class Mp3Cache(private val transcoder: Transcoder) : AutoCloseable {
    // One inode holds both the sparse audio and a readiness byte per block after
    // the audio extent. Every request pins that same handle through its last read.
    private class Entry(val file: RandomAccessFile) {
        var users = 0
        val pending = mutableMapOf<Long, CompletableDeferred<ByteArray>>()
    }

    internal data class Usage(val total: Long, val flac: Long, val light: Long)

    internal companion object {
        fun light(path: Path): Path = path.resolveSibling("${path.fileName}.light")
        const val DEFAULT_LIMIT = 16L * 1024 * 1024 * 1024
        private const val PART_STALE_MILLIS = 60L * 60 * 1000
        private val entries = mutableMapOf<Path, Entry>()
    }

    private class Cached(val path: Path, val attrs: BasicFileAttributes) {
        val light = path.fileName.toString().endsWith(".light")
        var bytes = attrs.size()
    }

    // The length of a sparse file includes the entire song even for a single three-second piece.
    // Java exposes no allocated block count. Ask du in batches, falling back to file lengths if unavailable.
    private fun inventory(root: Path, sweep: Boolean = false, stop: () -> Boolean = { false }): List<Cached> {
        if (!Files.isDirectory(root)) return emptyList()
        val cutoff = System.currentTimeMillis() - PART_STALE_MILLIS
        val files = Files.walk(root, 2).use { paths ->
            paths.iterator().asSequence().mapNotNull { path ->
                if (stop()) throw TranscodeBusyException()
                val name = path.fileName.toString()
                if (name.startsWith(".")) return@mapNotNull null
                val attrs = try {
                    Files.readAttributes(path, BasicFileAttributes::class.java, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                } catch (_: IOException) { return@mapNotNull null }
                if (!attrs.isRegularFile) return@mapNotNull null
                if (name.endsWith(".part")) {
                    if (sweep && attrs.lastModifiedTime().toMillis() < cutoff) runCatching { Files.deleteIfExists(path) }
                    return@mapNotNull null
                }
                Cached(path, attrs)
            }.toList()
        }
        for (batch in files.chunked(256)) {
            if (stop()) throw TranscodeBusyException()
            val names = batch.associateBy { it.path.toAbsolutePath().toString() }
            val du = try {
                ProcessBuilder(listOf("du", "-k") + names.keys).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            } catch (_: IOException) { break }
            try {
                du.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        val kb = line.substringBefore('\t').trim().toLongOrNull() ?: continue
                        names[line.substringAfter('\t')]?.bytes = kb * 1024
                    }
                }
                du.waitFor()
            } finally { du.destroyForcibly() }
        }
        return files
    }

    internal fun usage(root: Path, stop: () -> Boolean = { false }): Usage {
        val files = inventory(root, stop = stop)
        return Usage(files.sumOf { it.bytes }, files.sumOf { if (it.path.toString().endsWith(".flac")) it.bytes else 0L },
            files.sumOf { if (it.light) it.bytes else 0L })
    }

    // Bound outstanding responses that can need another encode after sending headers.
    // Reserve two admissions for concurrent foreground listeners.
    private var streaming = 0
    private var closed = false
    override fun close() = synchronized(entries) { closed = true }

    // Directory traversal and ordering are maintenance work only. Temporary outputs
    // are still being encoded and become eligible only after their atomic rename,
    // except stale ones left behind by an interrupted process.
    fun sweep(root: Path, limit: Long = DEFAULT_LIMIT) {
        val files = inventory(root, sweep = true)
        var bytes = files.sumOf { it.bytes }
        if (bytes <= limit) return
        // Even a busy light file must never cost a listener a cached song.
        var light = files.sumOf { if (it.light) it.bytes else 0L }
        for (file in files.sortedWith(compareBy({ !it.light }, { it.attrs.lastAccessTime() }))) {
            val path = file.path
            val attrs = file.attrs
            if (bytes <= limit || !file.light && bytes - light <= limit) break
            synchronized(entries) {
                if (path in entries) return@synchronized
                try {
                    FileChannel.open(path, StandardOpenOption.WRITE, java.nio.file.LinkOption.NOFOLLOW_LINKS).use { channel ->
                        channel.tryLock() ?: return@use
                        // Another request may have read or replaced it during the walk.
                        val current = Files.readAttributes(path, BasicFileAttributes::class.java)
                        if (current.fileKey() == attrs.fileKey() && current.lastAccessTime() == attrs.lastAccessTime()
                            && Files.deleteIfExists(path)) {
                            bytes -= file.bytes
                            if (file.light) light -= file.bytes
                        }
                    }
                } catch (_: IOException) {
                    // A disappearing or unwritable entry need not stop the sweep.
                }
            }
        }
    }

    suspend fun serveCached(path: Path, send: suspend (FileChannel) -> Unit): Boolean {
        val entry = try { acquire(path, readOnly = true) } catch (_: java.io.FileNotFoundException) { return false }
        try { send(entry.file.channel) } finally { release(path, entry) }
        return true
    }

    private fun acquire(path: Path, readOnly: Boolean = false): Entry = synchronized(entries) {
        check(!closed)
        entries.getOrPut(path) {
            val file = RandomAccessFile(path.toFile(), if (readOnly) "r" else "rw")
            try {
                if (file.channel.tryLock(0, Long.MAX_VALUE, readOnly) == null || !Files.exists(path)) throw TranscodeBusyException()
                Entry(file)
            } catch (e: Exception) {
                file.close()
                if (e is java.nio.channels.OverlappingFileLockException) throw TranscodeBusyException()
                throw e
            }
        }.also { it.users++ }
    }

    private fun release(path: Path, entry: Entry) = synchronized(entries) {
        if (--entry.users == 0) {
            entries.remove(path)
            entry.file.close()
        }
    }

    internal fun ready(path: Path, layout: Mp3Layout, blocks: Int): Boolean {
        if (!Files.exists(path)) return false
        val entry = acquire(path)
        try {
            return synchronized(entry) {
                entry.file.seek(layout.length)
                (0 until blocks).all { entry.file.read() == 1 }
            }
        } finally { release(path, entry) }
    }

    /** One ffmpeg process may be writing the same piece at several rates. Finish that
     * piece for a listener even when the rest of the preparation has to yield. */
    internal class Preparing {
        val bytes = CompletableDeferred<ByteArray?>()
        @Volatile var wanted = false
    }

    private val preparing = java.util.concurrent.ConcurrentHashMap<Pair<Path, Long>, Preparing>()

    internal fun prepare(paths: List<Path>, number: Long, encode: (Map<Path, Preparing>) -> Unit) {
        val parts = paths.associateWith { Preparing() }
        try {
            for ((path, part) in parts) preparing[path to number] = part
            encode(parts)
        } finally {
            for ((path, part) in parts) {
                preparing.remove(path to number, part)
                part.bytes.complete(null)
            }
        }
    }

    inner class File(
        val source: Path, val path: Path, val layout: Mp3Layout,
        private val identity: SourceIdentity = SourceIdentity.read(source),
        private val beforeEncode: () -> Unit = {},
    ) : AutoCloseable {
        private val entry = acquire(path)
        private val prepared = runCatching { acquire(light(path), readOnly = true) }.getOrNull()

        private var admitted = false
        private var foreground = false

        fun admitIfNeeded(start: Long, end: Long, foreground: Boolean) {
            val first = start / layout.block
            val last = end / layout.block
            if (first == last || (prepared?.file?.length() ?: 0L) > end) return
            val ready = synchronized(entry) {
                entry.file.seek(layout.length + first)
                (first..last).all { entry.file.read() == 1 }
            }
            if (!ready) admitStream(foreground)
        }

        fun admitStream(foreground: Boolean) = synchronized(entries) {
            if (streaming >= (if (foreground) 16 else 14)) throw TranscodeBusyException()
            this.foreground = foreground
            streaming++
            admitted = true
        }

        override fun close() = synchronized(entries) {
            if (admitted) streaming--
            prepared?.let { release(light(path), it) }
            release(path, entry)
        }

        // Headers have already been committed. Only admitted requests may wait for
        // another block, and only while the request coroutine is still alive.
        suspend fun continuation(position: Long): ByteArray {
            if (!admitted) return block(position, foreground = false)
            while (true) {
                try {
                    return block(position, foreground)
                } catch (_: TranscodeBusyException) {
                    delay(25)
                }
            }
        }

        private fun verifySource() {
            if (SourceIdentity.read(source) != identity) throw IOException("Source changed during stream")
        }

        // Only the request that wins admission encodes, in its own coroutine.
        // Cancellation can leave at most this block running. Followers share its result.
        suspend fun block(position: Long, foreground: Boolean): ByteArray {
            currentCoroutineContext().ensureActive()
            verifySource()
            val number = position / layout.block
            val base = number * layout.block
            val part = layout.Part(number)
            val size = part.size
            val mark = layout.length + number
            val mine = CompletableDeferred<ByteArray>()
            var retryAdmission = foreground
            while (true) {
                val existing = synchronized(entry) {
                    val file = entry.file
                    file.seek(mark)
                    if (file.read() == 1) {
                        file.seek(base)
                        return ByteArray(size).also { file.readFully(it) }
                    }
                    entry.pending.putIfAbsent(number, mine)
                } ?: break
                try {
                    return existing.await()
                } catch (busy: TranscodeBusyException) {
                    // A rejected prefetch cannot deny a foreground follower its own slot.
                    if (!retryAdmission) throw busy
                    retryAdmission = false
                }
            }
            try {
                // Only the parts actually asked for graduate to the ordinary cache.
                val bytes = prepared?.let {
                    synchronized(it) {
                        if (it.file.length() < base + size) null else {
                            it.file.seek(base)
                            ByteArray(size).also { bytes -> it.file.readFully(bytes) }
                        }
                    }
                } ?: preparing[light(path) to number]?.let {
                    it.wanted = true
                    it.bytes.await()?.also { verifySource() }
                } ?: run {
                    beforeEncode()
                    encode(part, foreground).also { verifySource() }
                }
                synchronized(entry) {
                    try {
                        entry.file.seek(base)
                        entry.file.write(bytes)
                        entry.file.seek(mark)
                        entry.file.write(1)
                    } catch (_: IOException) {
                        // Keep serving the encoded block even when the cache cannot be written.
                    }
                    entry.pending.remove(number)
                }
                mine.complete(bytes)
                return bytes
            } catch (error: Throwable) {
                synchronized(entry) { entry.pending.remove(number) }
                mine.completeExceptionally(error)
                throw error
            }
        }

        private fun encode(part: Mp3Layout.Part, foreground: Boolean): ByteArray {
            val process = transcoder.mp3Block(source, layout.rate, part.startMillis, part.frames, foreground)
            try {
                // A final input packet can bring extra frames. Drain them so ffmpeg can exit.
                val output = process.inputStream.use { input ->
                    input.readNBytes(part.frames * layout.frame).also { input.transferTo(OutputStream.nullOutputStream()) }
                }
                if (process.waitFor() != 0) throw IOException("Failed MP3 block")
                return part.audio(output)
            } finally {
                process.destroyForcibly()
            }
        }
    }
}
