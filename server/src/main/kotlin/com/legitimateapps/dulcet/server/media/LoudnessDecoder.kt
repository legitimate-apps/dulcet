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

/** How FFmpeg names the FLAC decoder in front of an error: itself, or the audio stream it decodes. */
private val FLAC_ERROR_SOURCES = listOf("[flac @", "[dec:flac @", "[aist#0:0/flac @")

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
                val measurement = measure(attempt, file, duration)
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

    private data class StreamInfo(val rate: Int, val samples: Long) {
        fun inTail(decoded: Long) = samples > 0 && decoded <= samples && (samples - decoded) * 2 <= rate
    }

    // FLAC STREAMINFO stores a 20-bit rate and a 36-bit sample count in bytes 10..17.
    private fun streamInfo(file: Path) = java.io.RandomAccessFile(file.toFile(), "r").use {
        var marker = it.readInt()
        // Some native FLAC files have a leading ID3v2 tag. Its size is four
        // seven-bit digits excluding the header and optional v2.4 footer.
        while (marker ushr 8 == 0x494433) {
            it.readUnsignedByte()
            val flags = it.readUnsignedByte()
            var length = 0
            repeat(4) { _ ->
                val digit = it.readUnsignedByte()
                check(digit < 128)
                length = length * 128 + digit
            }
            val footer = if ((marker and 255) == 4 && flags and 16 != 0) 10 else 0
            it.seek(it.filePointer + length + footer)
            marker = it.readInt()
        }
        check(marker == 0x664c6143 && (it.readInt() and Int.MAX_VALUE) == 34)
        it.seek(it.filePointer + 10)
        val packed = it.readLong()
        val rate = (packed ushr 44).toInt()
        check(rate > 0)
        StreamInfo(rate, packed and 0xfffffffffL)
    }

    private fun measure(attempt: Attempt, file: Path, duration: Double): Measurement {
        val info = if (file.fileName.toString().endsWith(".flac", true)) streamInfo(file) else null
        // Do not infer frame boundaries from trailing bytes, even a possible ID3v1 tag.
        val input = AUDIO_INPUT_ARGS + listOf("-i", file.toString())
        val detection = if (info == null) "explode" else "crccheck+explode"
        val monitor = if (info == null) "" else "ashowinfo,asetpts=N/SR/TB,"
        val command = listOf("nice", "-n", "19", config.ffmpeg, "-nostdin", "-hide_banner", "-nostats",
            "-loglevel", "level+info", "-xerror", "-err_detect", detection, "-threads", "1", "-filter_threads", "1") +
            (if (info == null) emptyList() else listOf("-copyts")) + input + listOf("-map", "0:a:0",
                "-af", "${monitor}ebur128=metadata=1:peak=true:framelog=verbose,ametadata=print:key=lavfi.r128.M",
                "-f", "null", "-")
        var recoverySamples: Long? = null
        val measurement = runProcess(attempt, command) { process ->
            var frames = 0
            var decodeError = false
            var flacError = false
            var samples = 0L
            val blocks = mutableMapOf<Int, Int>()
            var integrated: Double? = null
            var peak: Double? = null
            process.inputStream.bufferedReader().forEachLine { raw ->
                val line = raw.trim()
                // The decoder and filter log concurrently. Drain all frames accepted before
                // -xerror stopped the decoder, even if their reports follow its diagnostic.
                if (info != null && "[Parsed_ashowinfo_" in line && " nb_samples:" in line) {
                    val pts = line.substringAfter(" pts:").substringBefore(' ').toLong()
                    // Some final frames have a backward timestamp. Keep their verified PCM,
                    // but never use a timestamp jump to reach the half-second boundary.
                    check(pts == samples || (samples > 0 && info.inTail(samples))) { "FLAC discontinuity at $samples, next $pts" }
                    samples += line.substringAfter(" nb_samples:").substringBefore(' ').toLong()
                }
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
                        // The decoder's own message can land inside an ashowinfo line and lose the
                        // name in front. The stream reports the same failure on lines of its own.
                        if (FLAC_ERROR_SOURCES.any { it in line }) flacError = true
                    }
                    line.startsWith("I:") && line.endsWith(" LUFS") ->
                        integrated = line.substringAfter(':').substringBefore(" LUFS").trim().toDouble()
                    line.startsWith("Peak:") && line.endsWith(" dBFS") ->
                        peak = if ("-inf" in line) 0.0 else 10.0.pow(line.substringAfter(':').substringBefore(" dBFS").trim().toDouble() / 20)
                }
            }
            val exit = process.waitFor()
            check(!attempt.cancelled)
            val failed = exit != 0 || decodeError
            if (info != null && info.samples > 0) {
                check(info.inTail(samples)) {
                    "FLAC stopped at $samples of ${info.samples} samples (decoder error=$flacError)"
                }
                check(!failed || flacError)
                if (failed) recoverySamples = samples
            } else {
                check(!failed)
            }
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
        recoverySamples?.let { verifyExtent(attempt, file, checkNotNull(info), it) }
        return measurement
    }

    // The catalog duration and STREAMINFO can agree on an understated total. Let ffprobe
    // continue past the strict decoder's first error and inspect actual decoded frames.
    // Packet durations alone can describe a full block for a shorter final frame.
    private fun verifyExtent(attempt: Attempt, file: Path, info: StreamInfo, decoded: Long) {
        val command = listOf("nice", "-n", "19", config.ffprobe, "-v", "quiet", "-threads", "1",
            "-select_streams", "a:0", "-show_entries", "frame=pts,pkt_pos,nb_samples", "-of", "csv=p=0") +
            AUDIO_INPUT_ARGS + listOf("-i", file.toString())
        val size = Files.size(file)
        runProcess(attempt, command) { process ->
            var end = 0L
            var observed = 0L
            var lastCount = 0L
            var eofRepeat = false
            process.inputStream.bufferedReader().forEachLine { line ->
                check(!eofRepeat) { "Unexpected data after FLAC EOF" }
                val fields = line.split(',')
                check(fields.size == 3)
                val (timestamp, position, count) = fields
                val offset = position.toLong()
                val samples = count.toLong()
                // FFmpeg 6 can report the final frame once more at the byte past the file.
                // An untimed frame inside the file is still real audio and must count.
                if (offset == size && timestamp == "N/A" && end == info.samples &&
                    observed == info.samples && samples == lastCount) {
                    eofRepeat = true
                    return@forEachLine
                }
                check(offset in 0 until size && samples > 0)
                val start = if (timestamp == "N/A" && end > 0) end else timestamp.toLong()
                check(start >= 0 && start <= info.samples - samples) { "FLAC frame exceeds declared total" }
                end = start + samples
                // Joined streams can restart their timestamps inside the declared range.
                observed += samples
                check(observed <= info.samples) { "FLAC decoded more audio than the declared total" }
                lastCount = samples
            }
            check(process.waitFor() == 0 && observed >= decoded && decoded > 0 && !attempt.cancelled)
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
