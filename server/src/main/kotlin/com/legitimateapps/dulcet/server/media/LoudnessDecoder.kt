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
    private val pool = ThreadPoolExecutor(0, 8, 5, TimeUnit.SECONDS, SynchronousQueue()) { job ->
        Thread(job, "loudness-io").apply { isDaemon = true }
    }
    private val attempts = ConcurrentHashMap.newKeySet<Attempt>()

    private class Attempt {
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
        val attempt = Attempt()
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
                return job.get(timeoutMillis, TimeUnit.MILLISECONDS)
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
    private fun input(file: Path, size: Long): List<String> {
        if (size > 128 && file.fileName.toString().endsWith(".flac", ignoreCase = true)) {
            val trailer = java.io.RandomAccessFile(file.toFile(), "r").use {
                it.seek(size - 128)
                it.read() == 'T'.code && it.read() == 'A'.code && it.read() == 'G'.code
            }
            if (trailer) return listOf("-protocol_whitelist", "subfile,file", "-format_whitelist", "flac",
                "-f", "flac", "-end", (size - 128).toString(), "-i", "subfile:$file")
        }
        return AUDIO_INPUT_ARGS + listOf("-i", file.toString())
    }

    private fun measure(attempt: Attempt, file: Path, duration: Double, size: Long): Measurement {
        val command = listOf("nice", "-n", "19", config.ffmpeg, "-nostdin", "-hide_banner", "-nostats",
            "-loglevel", "level+info", "-xerror", "-err_detect", "explode", "-threads", "1", "-filter_threads", "1") +
            input(file, size) + listOf("-map", "0:a:0",
                "-af", "ebur128=metadata=1:peak=true:framelog=verbose,ametadata=print:key=lavfi.r128.M",
                "-f", "null", "-")
        val builder = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["AV_LOG_FORCE_NOCOLOR"] = "1"
        }
        while (!attempt.cancelled && !pool.isShutdown && busy()) Thread.sleep(250)
        check(!attempt.cancelled && !pool.isShutdown)
        val process = builder.start()
        attempt.process = process
        try {
            check(!attempt.cancelled && !pool.isShutdown)
            var frames = 0
            var decodeError = false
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
                    "[error] " in line || "[fatal] " in line || "[panic] " in line -> decodeError = true
                    line.startsWith("I:") && line.endsWith(" LUFS") ->
                        integrated = line.substringAfter(':').substringBefore(" LUFS").trim().toDouble()
                    line.startsWith("Peak:") && line.endsWith(" dBFS") ->
                        peak = if ("-inf" in line) 0.0 else 10.0.pow(line.substringAfter(':').substringBefore(" dBFS").trim().toDouble() / 20)
                }
            }
            check(process.waitFor() == 0 && !decodeError && !attempt.cancelled)
            val gain = replayGain(checkNotNull(integrated))
            check(blocks.isNotEmpty() || integrated == -70.0)
            val ratio = checkNotNull(peak)
            check(gain.isFinite() && ratio.isFinite())
            val histogram = blocks.entries.joinToString(",") { "${it.key}:${it.value}" }
            // ebur128 metadata emits one report per 100 ms, including blocks below the gate.
            // Allow padding and small container duration errors but reject premature EOF.
            check(frames > 0 && frames * 0.1 + maxOf(0.25, duration * 0.02) >= duration)
            return Measurement(gain, ratio, histogram)
        } finally {
            if (process.isAlive) process.toHandle().destroyForcibly()
            attempt.process = null
        }
    }
}
