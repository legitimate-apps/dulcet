package com.legitimateapps.dulcet.server.media

import com.legitimateapps.dulcet.server.Config
import com.legitimateapps.dulcet.server.musicFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.*
import kotlin.math.pow
import kotlin.math.roundToInt

internal data class Measurement(val gain: Double, val peak: Double, val histogram: String)

internal class LoudnessDecoder(
    private val config: Config,
    private val busy: () -> Boolean,
    private val timeoutMillis: Long = TimeUnit.MINUTES.toMillis(30),
    private val resolve: (Path, Path) -> Path? = ::musicFile,
) : AutoCloseable {
    // A kernel filesystem wait may ignore interruption. Leave spare daemon slots for healthy
    // files, but never queue up unbounded blocked lookups if the whole mount disappears.
    internal val pool = ThreadPoolExecutor(0, 8, 5, TimeUnit.SECONDS, SynchronousQueue()) { job ->
        Thread(job, "loudness-io").apply { isDaemon = true }
    }
    private val attempts = ConcurrentHashMap.newKeySet<Attempt>()

    fun atCapacity() = pool.activeCount >= pool.maximumPoolSize

    private class Attempt(timeoutMillis: Long) {
        private var deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        private var pausedAt: Long? = null

        @Synchronized fun pause() { pausedAt = System.nanoTime() }

        @Synchronized fun resume() {
            deadline += System.nanoTime() - checkNotNull(pausedAt)
            pausedAt = null
        }

        @Synchronized fun remaining(): Long =
            if (pausedAt != null) TimeUnit.MILLISECONDS.toNanos(250) else deadline - System.nanoTime()

        @Volatile var cancelled = false
        @Volatile var process: Process? = null

        fun cancel() {
            cancelled = true
            process?.toHandle()?.destroyForcibly()
        }
    }

    override fun close() {
        pool.shutdownNow()
        attempts.forEach { it.cancel() }
    }

    fun decode(path: String, duration: Double, size: Long, mtime: Long): Measurement {
        val attempt = Attempt(timeoutMillis)
        attempts.add(attempt)
        try {
            val job = pool.submit<Measurement> {
                val root = config.musicFolder
                val file = checkNotNull(resolve(root, root.resolve(path)))
                val before = Files.readAttributes(file, BasicFileAttributes::class.java)
                check(before.size() == size && before.lastModifiedTime().toMillis() == mtime)
                val measurement = measure(attempt, file, duration, before.size())
                check(resolve(root, root.resolve(path)) == file)
                val after = Files.readAttributes(file, BasicFileAttributes::class.java)
                check(before.fileKey() == after.fileKey() && before.size() == after.size() &&
                    before.lastModifiedTime() == after.lastModifiedTime())
                measurement
            }
            try {
                while (true) {
                    val remaining = attempt.remaining()
                    if (remaining <= 0) throw TimeoutException()
                    try {
                        return job.get(remaining, TimeUnit.NANOSECONDS)
                    } catch (_: TimeoutException) {
                        // Admission may have extended the deadline while get was waiting.
                    }
                }
            } finally {
                attempt.cancel()
                job.cancel(true)
            }
        } finally {
            attempts.remove(attempt)
        }
    }

    // The FLAC demuxer can send an ID3v1 trailer to the decoder as a corrupt audio frame.
    // Limit the local input to bytes before a recognized trailer, retaining strict audio errors.
    private fun measure(attempt: Attempt, file: Path, duration: Double, size: Long): Measurement {
        val flac = file.fileName.toString().endsWith(".flac", ignoreCase = true)
        val trailer = flac && size > 128 && java.io.RandomAccessFile(file.toFile(), "r").use {
            it.seek(size - 128)
            it.read() == 'T'.code && it.read() == 'A'.code && it.read() == 'G'.code
        }
        val end = if (trailer) size - 128 else size
        val input = if (trailer) range(file, end) else AUDIO_INPUT_ARGS + listOf("-i", file.toString())
        return try {
            strict(attempt, input, duration)
        } catch (error: FlacFrameError) {
            if (!flac) throw error
            val last = lastPacket(attempt, range(file, end), end)
            strict(attempt, range(file, last), duration)
        }
    }

    private class FlacFrameError : Exception()

    private fun range(file: Path, end: Long) = listOf("-protocol_whitelist", "subfile,file",
        "-format_whitelist", "flac", "-f", "flac", "-end", end.toString(), "-i", "subfile:$file")

    // Require contiguous packets through both physical EOF and the declared final sample.
    // A lost sync header can otherwise make several frames look like one last packet.
    private fun lastPacket(attempt: Attempt, input: List<String>, end: Long): Long {
        val command = listOf("nice", "-n", "19", config.ffprobe, "-v", "error", "-select_streams", "a:0",
            "-show_entries", "packet=pts,duration,size,pos:stream=duration_ts", "-of", "compact=p=0") + input
        return runProcess(attempt, command) { process ->
            var samples = 0L
            var next = 0L
            var last = 0L
            var total = 0L
            process.inputStream.bufferedReader().forEachLine { line ->
                val fields = line.split('|').associate { it.substringBefore('=') to it.substringAfter('=').toLong() }
                if ("duration_ts" in fields) {
                    total = fields.getValue("duration_ts")
                } else {
                    last = fields.getValue("pos")
                    check((next == 0L || last == next) && fields.getValue("pts") == samples)
                    next = last + fields.getValue("size")
                    samples += fields.getValue("duration")
                }
            }
            check(process.waitFor() == 0 && next == end && last in 1 until end && samples == total && total > 0)
            last
        }
    }

    private fun strict(attempt: Attempt, input: List<String>, duration: Double): Measurement {
        val command = listOf("nice", "-n", "19", config.ffmpeg, "-nostdin", "-hide_banner", "-nostats",
            "-loglevel", "level+info", "-xerror", "-err_detect", "explode", "-threads", "1", "-filter_threads", "1") +
            input + listOf("-map", "0:a:0",
                "-af", "ebur128=metadata=1:peak=true:framelog=verbose,ametadata=print:key=lavfi.r128.M",
                "-f", "null", "-")
        return runProcess(attempt, command) { process ->
            var frames = 0
            var decodeError = false
            var flacError = false
            val blocks = mutableMapOf<Int, Int>()
            var integrated: Double? = null
            var peak: Double? = null
            process.inputStream.bufferedReader().forEachLine { raw ->
                val line = raw.trim()
                when {
                    line.startsWith("[Parsed_ametadata_") && "lavfi.r128.M=" in line -> {
                        frames++
                        // ffmpeg may emit nan after a fade into digital silence. The interval
                        // still counts toward decoded duration but supplies no gated energy.
                        val value = line.substringAfter("lavfi.r128.M=")
                        if (value == "nan" || value == "-nan" || value == "-inf") return@forEachLine
                        val level = value.toDouble()
                        check(level.isFinite())
                        if (level >= -70) blocks.merge((level * 10).roundToInt(), 1, Int::plus)
                    }
                    "[error] " in line || "[fatal] " in line || "[panic] " in line -> {
                        decodeError = true
                        if (line.startsWith("[flac @") || "[dec:flac @" in line) flacError = true
                    }
                    line.startsWith("I:") && line.endsWith(" LUFS") ->
                        integrated = line.substringAfter(':').substringBefore(" LUFS").trim().toDouble()
                    line.startsWith("Peak:") && line.endsWith(" dBFS") ->
                        peak = if ("-inf" in line) 0.0 else 10.0.pow(line.substringAfter(':').substringBefore(" dBFS").trim().toDouble() / 20)
                }
            }
            val exit = process.waitFor()
            check(!attempt.cancelled)
            // A tool failure alone is no evidence of a damaged audio packet.
            if (flacError) throw FlacFrameError()
            check(exit == 0 && !decodeError)
            val gain = replayGain(checkNotNull(integrated))
            check(blocks.isNotEmpty() || integrated == -70.0)
            val ratio = checkNotNull(peak)
            check(gain.isFinite() && ratio.isFinite())
            val histogram = blocks.entries.joinToString(",") { "${it.key}:${it.value}" }
            // ebur128 metadata emits one report per 100 ms, including blocks below the gate.
            // Allow padding and small container duration errors but reject premature EOF.
            check(frames > 0 && frames * 0.1 + maxOf(0.25, duration * 0.02) >= duration)
            Measurement(gain, ratio, histogram)
        }
    }

    private fun <T> runProcess(attempt: Attempt, command: List<String>, read: (Process) -> T): T {
        val builder = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["AV_LOG_FORCE_NOCOLOR"] = "1"
        }
        if (!attempt.cancelled && !pool.isShutdown && busy()) {
            attempt.pause()
            try {
                do {
                    Thread.sleep(250)
                } while (!attempt.cancelled && !pool.isShutdown && busy())
            } finally {
                attempt.resume()
            }
        }
        check(!attempt.cancelled && !pool.isShutdown)
        val process = builder.start()
        attempt.process = process
        try {
            check(!attempt.cancelled && !pool.isShutdown)
            return read(process)
        } finally {
            if (process.isAlive) process.toHandle().destroyForcibly()
            attempt.process = null
        }
    }
}
