package com.legitimateapps.dulcet.server.media

import com.legitimateapps.dulcet.server.Config
import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.musicFile
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

internal const val EFFECTIVE_GAINS = """
    coalesce(t.rg_track_gain,t.measured_track_gain) AS effective_track_gain,
    coalesce(t.rg_track_peak,t.measured_track_peak) AS effective_track_peak,
    coalesce(t.rg_album_gain,t.measured_album_gain) AS effective_album_gain,
    coalesce(t.rg_album_peak,t.measured_album_peak) AS effective_album_peak"""

// ffmpeg reports -70 LUFS when no block clears the absolute gate. Leave that audio alone.
internal fun replayGain(lufs: Double) = if (lufs <= -70.0) 0.0 else -18.0 - lufs

// Pool 400 ms momentary blocks at 100 ms intervals, binned in tenths of a LU.
// Apply the absolute gate first and the relative gate once across the whole record.
internal fun albumGain(blocks: Map<Int, Int>): Double {
    fun integrated(gate: Double): Double {
        var energy = 0.0
        var count = 0L
        for ((level, n) in blocks) if (level / 10.0 >= gate) {
            energy += n * 10.0.pow(level / 100.0)
            count += n
        }
        return if (count == 0L) -70.0 else 10 * log10(energy / count)
    }
    return replayGain(integrated(maxOf(-70.0, integrated(-70.0) - 10)))
}

internal class Loudness(private val db: Db, private val config: Config, private val busy: () -> Boolean = { false }) : AutoCloseable {
    private val log = LoggerFactory.getLogger(javaClass)
    private val processes = ConcurrentHashMap.newKeySet<Process>()
    @Volatile private var closed = false
    private var requested = false
    private var running = false

    @Synchronized fun request() {
        if (closed || config.loudnessWorkers == 0) return
        requested = true
        if (running) return
        running = true
        Thread({
            while (takeRequest()) {
                runCatching { runPass() }.onFailure { log.warn("Loudness pass interrupted", it) }
            }
        }, "loudness").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
    }

    @Synchronized private fun takeRequest(): Boolean {
        running = requested && !closed
        requested = false
        return running
    }

    @Synchronized override fun close() {
        closed = true
        processes.forEach { it.destroyForcibly() }
    }

    private data class Song(val id: String, val path: String, val key: String?)

    internal fun runPass(): Int {
        val albums = ConcurrentLinkedQueue(db.read {
            query("SELECT DISTINCT album_id FROM track WHERE measured_album_gain IS NULL") { it.string("album_id") }
        })
        if (albums.isEmpty() || config.loudnessWorkers == 0) return 0
        val pool = Executors.newFixedThreadPool(config.loudnessWorkers)
        try {
            val workers = List(config.loudnessWorkers) {
                pool.submit<Int> {
                    var count = 0
                    while (!closed) {
                        val album = albums.poll() ?: break
                        val songs = db.read {
                            query("SELECT id,path,measurement_key FROM track WHERE album_id=? AND measured_track_gain IS NULL", album) {
                                Song(it.string("id"), it.string("path"), it.stringOrNull("measurement_key"))
                            }
                        }
                        for (song in songs) {
                            while (!closed && busy()) Thread.sleep(500)
                            if (closed) break
                            val file = musicFile(config.musicFolder, config.musicFolder.resolve(song.path)) ?: continue
                            try {
                                count += measure(song, file)
                            } catch (_: Exception) {
                                if (!closed) log.warn("Could not measure track {}", song.id)
                            }
                        }
                        if (!closed) finishAlbum(album)
                    }
                    count
                }
            }
            return workers.sumOf { it.get() }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun measure(song: Song, file: Path): Int {
        val command = listOf("nice", "-n", "19", config.ffmpeg, "-nostdin", "-hide_banner", "-nostats",
            "-threads", "1", "-filter_threads", "1") + AUDIO_INPUT_ARGS + listOf("-i", file.toString(),
            "-map", "0:a:0", "-af", "ebur128=metadata=1:peak=true:framelog=verbose,ametadata=print:key=lavfi.r128.M",
            "-f", "null", "-")
        val process = synchronized(this) {
            if (closed) return 0
            ProcessBuilder(command).redirectErrorStream(true).apply { environment()["AV_LOG_FORCE_NOCOLOR"] = "1" }
                .start().also { processes.add(it) }
        }
        try {
            process.onExit().orTimeout(30, TimeUnit.MINUTES).exceptionally { process.destroyForcibly() }
            val blocks = mutableMapOf<Int, Int>()
            var integrated: Double? = null
            var peak: Double? = null
            process.inputStream.bufferedReader().forEachLine { raw ->
                val line = raw.trim()
                when {
                    line.startsWith("[Parsed_ametadata_") && "lavfi.r128.M=" in line -> {
                        val level = line.substringAfter("lavfi.r128.M=").toDouble()
                        if (level >= -70) blocks.merge((level * 10).roundToInt(), 1, Int::plus)
                    }
                    line.startsWith("I:") && line.endsWith(" LUFS") ->
                        integrated = line.substringAfter(':').substringBefore(" LUFS").trim().toDouble()
                    line.startsWith("Peak:") && line.endsWith(" dBFS") ->
                        peak = if ("-inf" in line) 0.0 else 10.0.pow(line.substringAfter(':').substringBefore(" dBFS").trim().toDouble() / 20)
                }
            }
            check(process.waitFor() == 0 && !closed)
            val gain = replayGain(checkNotNull(integrated))
            check(blocks.isNotEmpty() || integrated == -70.0)
            val ratio = checkNotNull(peak)
            check(gain.isFinite() && ratio.isFinite())
            val histogram = blocks.entries.joinToString(",") { "${it.key}:${it.value}" }
            // A scan may have replaced this row while ffmpeg was reading, even retaining its id.
            return db.write {
                execute("""UPDATE track SET measured_track_gain=?, measured_track_peak=?, loudness_blocks=?
                    WHERE id=? AND measurement_key IS ? AND measured_track_gain IS NULL""",
                    gain, ratio, histogram, song.id, song.key)
            }
        } finally {
            processes.remove(process)
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private fun finishAlbum(album: String) = db.write {
        val rows = query("SELECT loudness_blocks, measured_track_peak FROM track WHERE album_id=?", album) {
            it.stringOrNull("loudness_blocks") to it.doubleOrNull("measured_track_peak")
        }
        if (rows.isEmpty() || rows.any { it.first == null }) return@write
        val blocks = mutableMapOf<Int, Int>()
        for ((histogram, _) in rows) {
            if (histogram.isNullOrEmpty()) continue
            for (bin in histogram.split(',')) blocks.merge(bin.substringBefore(':').toInt(), bin.substringAfter(':').toInt(), Int::plus)
        }
        execute("UPDATE track SET measured_album_gain=?, measured_album_peak=? WHERE album_id=? AND measured_album_gain IS NULL",
            albumGain(blocks), rows.maxOf { it.second!! }, album)
        Unit
    }
}
