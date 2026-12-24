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

/** Why a file has no measurement, in words for the log and without its absolute path. */
internal class NotMeasured(reason: String, val unreadable: Boolean, val damaged: Boolean = false) : Exception(reason)

private const val FAILED = "ffmpeg failed"

/** At least this much of a damaged song must decode before its level counts. */
private const val ENOUGH = 0.9

/** True peaks of real songs end around 6 dB over full scale. More than that in a damaged file is noise. */
private const val HIGHEST_PEAK = 2.0

// The system's words for a file or share that went away. The C library decides them, and musl's differ.
private val UNREADABLE = listOf("Input/output error", "I/O error", "No such file", "No such device", "Permission denied",
    "Operation not permitted", "tale file handle", "tale NFS file handle", "Transport endpoint", "Socket not connected",
    "Host is down", "Host is unreachable", "No route to host", "Network", "timed out", "Connection ")

private val LOG_SOURCE = Regex("""\[[^\]]* @ [^\]]*] |\[(error|fatal|panic)] """)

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

    /** With [tolerant], a file the strict decode refuses is read once more without what cannot be decoded. */
    fun decode(path: String, duration: Double, size: Long, mtime: Long, tolerant: Boolean = false): Measurement {
        val attempt = Attempt(timeoutMillis)
        attempts.add(attempt)
        try {
            val job = pool.submit<Measurement> {
                val root = config.musicFolder
                val file = resolve(root, root.resolve(path)) ?: throw NotMeasured("the file is not there", unreadable = true)
                val before = Files.readAttributes(file, BasicFileAttributes::class.java)
                if (before.size() != size || before.lastModifiedTime().toMillis() != mtime)
                    throw NotMeasured("the file changed since it was scanned", unreadable = true)
                val measurement = try {
                    measure(attempt, file, duration)
                } catch (refused: NotMeasured) {
                    if (!tolerant || refused.unreadable || attempt.cancelled) throw refused
                    measureDamaged(attempt, file, duration, refused)
                }
                val there = resolve(root, root.resolve(path)) == file
                val after = if (there) Files.readAttributes(file, BasicFileAttributes::class.java) else null
                if (after == null || before.fileKey() != after.fileKey() || before.size() != after.size() ||
                    before.lastModifiedTime() != after.lastModifiedTime())
                    throw NotMeasured("the file changed while it was measured", unreadable = true)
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
        fun nearEnd(decoded: Long) = kotlin.math.abs(samples - decoded) * 2 <= rate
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
                check(digit < 128) { "no FLAC header" }
                length = length * 128 + digit
            }
            val footer = if ((marker and 255) == 4 && flags and 16 != 0) 10 else 0
            it.seek(it.filePointer + length + footer)
            marker = it.readInt()
        }
        check(marker == 0x664c6143 && (it.readInt() and Int.MAX_VALUE) == 34) { "no FLAC header" }
        it.seek(it.filePointer + 10)
        val packed = it.readLong()
        val rate = (packed ushr 44).toInt()
        check(rate > 0) { "no FLAC header" }
        StreamInfo(rate, packed and 0xfffffffffL)
    }

    /** What one ffmpeg run reports: the levels, how much audio they cover, and what went wrong. */
    private class Report(private val file: Path) {
        private var frames = 0
        private val blocks = mutableMapOf<Int, Int>()
        private var integrated: Double? = null
        private var peak: Double? = null
        var firstError: String? = null
            private set
        var flacError = false
            private set
        var firstUnreadable: String? = null
            private set
        val unreadable get() = firstUnreadable != null
        /** The container does not say how long it is, so the catalog's duration is a guess from the bitrate. */
        var estimated = false
            private set

        // ebur128 metadata emits one report per 100 ms, including blocks below the gate.
        val seconds get() = frames * 0.1

        fun read(line: String) {
            when {
                line.startsWith("[Parsed_ametadata_") && "lavfi.r128.M=" in line -> {
                    frames++
                    // ffmpeg may emit nan after a fade into digital silence. The interval
                    // still counts toward decoded duration but supplies no gated energy.
                    val value = line.substringAfter("lavfi.r128.M=")
                    if (value == "nan" || value == "-nan" || value == "-inf") return
                    val level = value.toDouble()
                    check(level.isFinite())
                    if (level >= -70) blocks.merge((level * 10).roundToInt(), 1, Int::plus)
                }
                "[error] " in line || "[fatal] " in line || "[panic] " in line -> {
                    val message = line.replace(file.toString(), "the file")
                    val said = message.replace(LOG_SOURCE, "").trim().take(200)
                    if (firstError == null) firstError = said
                    if (firstUnreadable == null && UNREADABLE.any { it in message }) firstUnreadable = said
                    // The decoder's own message can land inside an ashowinfo line and lose the
                    // name in front. The stream reports the same failure on lines of its own.
                    if (FLAC_ERROR_SOURCES.any { it in line }) flacError = true
                }
                "[warning] Estimating duration from bitrate" in line -> estimated = true
                line.startsWith("I:") && line.endsWith(" LUFS") ->
                    integrated = line.substringAfter(':').substringBefore(" LUFS").trim().toDouble()
                line.startsWith("Peak:") && line.endsWith(" dBFS") ->
                    peak = if ("-inf" in line) 0.0 else 10.0.pow(line.substringAfter(':').substringBefore(" dBFS").trim().toDouble() / 20)
            }
        }

        fun measurement(): Measurement {
            val loudness = checkNotNull(integrated) { "ffmpeg reported no loudness" }
            val gain = replayGain(loudness)
            check(blocks.isNotEmpty() || loudness == -70.0) { "ffmpeg reported no levels" }
            val ratio = checkNotNull(peak) { "ffmpeg reported no peak" }
            check(gain.isFinite() && ratio.isFinite()) { "ffmpeg reported no usable loudness" }
            check(frames > 0) { "no audio decoded" }
            return Measurement(gain, ratio, blocks.entries.joinToString(",") { "${it.key}:${it.value}" })
        }
    }

    /** Names the refusal of a check inside [read] by what ffmpeg said first, if it said anything. */
    private fun <T> explained(report: Report, read: () -> T): T = try {
        read()
    } catch (e: IllegalStateException) {
        val check = e.message.takeIf { it != FAILED || report.firstError == null }
        throw NotMeasured(listOfNotNull(report.firstError, check).joinToString("; "), report.unreadable)
    }

    private fun command(file: Path, flac: Boolean, strict: Boolean): List<String> {
        val monitor = if (flac && strict) "ashowinfo,asetpts=N/SR/TB," else ""
        // Without -xerror ffmpeg goes on after an error. In a FLAC "explode" then drops the damaged frame,
        // where the decoder would otherwise hand on noise at full scale. For an MP3 it changes nothing: the
        // few frames beside a gap can decode wrongly, too short to move the level but not the peak.
        return listOf("nice", "-n", "19", config.ffmpeg, "-nostdin", "-hide_banner", "-nostats", "-loglevel", "level+info") +
            (if (strict) listOf("-xerror") else emptyList()) +
            listOf("-err_detect", if (flac) "crccheck+explode" else "explode", "-threads", "1", "-filter_threads", "1") +
            (if (flac && strict) listOf("-copyts") else emptyList()) +
            // Do not infer frame boundaries from trailing bytes, even a possible ID3v1 tag.
            AUDIO_INPUT_ARGS + listOf("-i", file.toString(), "-map", "0:a:0",
                "-af", "${monitor}ebur128=metadata=1:peak=true:framelog=verbose,ametadata=print:key=lavfi.r128.M",
                "-f", "null", "-")
    }

    private fun isFlac(file: Path) = file.fileName.toString().endsWith(".flac", true)

    private fun measure(attempt: Attempt, file: Path, duration: Double): Measurement {
        val report = Report(file)
        return explained(report) {
            val info = if (isFlac(file)) streamInfo(file) else null
            var recoverySamples: Long? = null
            val measurement = runProcess(attempt, command(file, info != null, strict = true)) { process ->
                var samples = 0L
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
                    report.read(line)
                }
                val exit = process.waitFor()
                check(!attempt.cancelled) { "cancelled" }
                val failed = exit != 0 || report.firstError != null
                if (info != null && info.samples > 0) {
                    // Some encoders write a total a few samples, or most of a block, short of what they
                    // encoded. After an error such an overrun can be junk, without one it is the song.
                    check(if (failed) info.inTail(samples) else info.nearEnd(samples)) {
                        "FLAC stopped at $samples of ${info.samples} samples"
                    }
                    check(!failed || report.flacError) { FAILED }
                    if (failed) recoverySamples = samples
                } else {
                    check(!failed) { FAILED }
                }
                val measurement = report.measurement()
                // Allow padding and small container duration errors but reject premature EOF. A duration
                // guessed from the bitrate says nothing about that, and ffmpeg read this file to its end.
                check(report.estimated || report.seconds + maxOf(0.25, duration * 0.02) >= duration) { decodedPart(report.seconds, duration) }
                measurement
            }
            recoverySamples?.let { verifyExtent(attempt, file, checkNotNull(info), it) }
            measurement
        }
    }

    private fun decodedPart(seconds: Double, of: Double) = "only %.1f of %.1f s could be decoded".format(java.util.Locale.ROOT, seconds, of)

    // For a file that failed the strict decode over hours. The damaged frames are left out, and what is
    // left is the song's level when it is most of the song. A share that went away is not damage.
    private fun measureDamaged(attempt: Attempt, file: Path, duration: Double, refused: NotMeasured): Measurement {
        val report = Report(file)
        val exit = runProcess(attempt, command(file, isFlac(file), strict = false)) { process ->
            process.inputStream.bufferedReader().forEachLine { report.read(it.trim()) }
            process.waitFor()
        }
        fun refuse(why: String, damaged: Boolean): Nothing =
            throw NotMeasured(listOf(why, refused.message).distinct().joinToString("; "), report.unreadable, damaged)
        if (report.unreadable) refuse("the file could not be read to its end: ${report.firstUnreadable}", damaged = false)
        if (exit != 0 || attempt.cancelled) refuse("ffmpeg stopped with $exit", damaged = false)
        val total = if (report.estimated || duration <= 0) packetSeconds(attempt, file) else duration
        if (report.seconds < total * ENOUGH) refuse(decodedPart(report.seconds, total), damaged = true)
        return try {
            // What is left of a broken frame can still decode to a burst far above full scale.
            report.measurement().let { it.copy(peak = minOf(it.peak, HIGHEST_PEAK)) }
        } catch (e: IllegalStateException) {
            refuse(e.message.orEmpty(), damaged = true)
        }
    }

    /** How long the audio in the file is by its packets, decodable or not. */
    private fun packetSeconds(attempt: Attempt, file: Path): Double {
        val command = listOf("nice", "-n", "19", config.ffprobe, "-v", "quiet", "-select_streams", "a:0",
            "-show_entries", "packet=duration_time", "-of", "csv=p=0") + AUDIO_INPUT_ARGS + listOf("-i", file.toString())
        return runProcess(attempt, command) { process ->
            var seconds = 0.0
            process.inputStream.bufferedReader().forEachLine { line ->
                seconds += line.substringBefore(',').toDoubleOrNull() ?: 0.0
            }
            check(process.waitFor() == 0 && seconds > 0 && !attempt.cancelled) { "ffprobe found no audio" }
            seconds
        }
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
                check(fields.size == 3) { "ffprobe reported a frame without its place" }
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
                check(offset in 0 until size && samples > 0) { "FLAC frame outside the file" }
                val start = if (timestamp == "N/A" && end > 0) end else timestamp.toLong()
                check(start >= 0 && start <= info.samples - samples) { "FLAC frame exceeds declared total" }
                end = start + samples
                // Joined streams can restart their timestamps inside the declared range.
                observed += samples
                check(observed <= info.samples) { "FLAC decoded more audio than the declared total" }
                lastCount = samples
            }
            check(process.waitFor() == 0 && observed >= decoded && decoded > 0 && !attempt.cancelled) { "ffprobe could not confirm the length" }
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
