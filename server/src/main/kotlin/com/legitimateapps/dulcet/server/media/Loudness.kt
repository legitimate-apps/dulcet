package com.legitimateapps.dulcet.server.media

import com.legitimateapps.dulcet.server.plain
import com.legitimateapps.dulcet.server.Config
import com.legitimateapps.dulcet.server.db.Db
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import kotlin.math.log10
import kotlin.math.pow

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

/** Strict tries before a refused file may count as damaged. The try after them comes six hours later. */
private const val STRICT_TRIES = 3

internal class Loudness(
    private val db: Db,
    private val config: Config,
    private val clock: () -> Long = System::currentTimeMillis,
    timeoutMillis: Long = TimeUnit.MINUTES.toMillis(30),
    private val busy: () -> Boolean = { false },
) : AutoCloseable {
    private val log = LoggerFactory.getLogger(javaClass)
    internal val decoder = LoudnessDecoder(config, busy, timeoutMillis)
    @Volatile private var closed = false
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val wake = Object()
    @Volatile internal var saturated = false
        private set
    private var requested = false
    private var running = false
    private val told = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun request(): Unit = synchronized(wake) {
        if (closed || config.loudnessWorkers == 0) return
        requested = true
        wake.notifyAll()
        if (!running) {
            running = true
            Thread(::drain, "loudness").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
        }
    }

    private fun drain() {
        while (true) {
            synchronized(wake) {
                if (closed) return
                requested = false
            }
            val retry = runCatching {
                runPass()
                // Only songs the next pass would take: a row left from one that has its level would wake this again and again.
                if (saturated) 0L else db.read {
                    long("SELECT coalesce(min(r.due),0) FROM loudness_retry r JOIN track t ON t.id=r.track_id WHERE t.measured_track_gain IS NULL AND t.measured_album_gain IS NULL")
                }
            }.onFailure { if (!closed) log.warn("Loudness pass interrupted: {}", it.plain()) }.getOrDefault(0L)
            synchronized(wake) {
                // Avoid reading the catalog repeatedly during a prolonged mount outage.
                if (saturated && !closed) {
                    do {
                        wake.wait(5_000)
                    } while (!closed && decoder.atCapacity())
                    requested = true
                }
                if (closed || (!requested && retry == 0L)) {
                    running = false
                    return
                }
                // At least a second, whatever a row says. The clock can be set, so look at it now and then.
                do {
                    if (!requested) wake.wait((retry - clock()).coerceIn(1_000, 120_000))
                } while (!closed && !requested && clock() < retry)
            }
        }
    }

    override fun close() {
        synchronized(wake) { closed = true; wake.notifyAll() }
        decoder.close()
    }

    private data class Song(val id: String, val path: String, val key: String?, val duration: Double,
                            val size: Long, val mtime: Long, val attempts: Int)

    internal fun runPass(): Int {
        if (closed || config.loudnessWorkers == 0) return 0
        saturated = false
        val albums = ConcurrentLinkedQueue(db.read {
            query("SELECT DISTINCT album_id FROM track WHERE measured_album_gain IS NULL ORDER BY album_id") { it.string("album_id") }
        })
        if (albums.isEmpty()) return 0
        return joinedWorkers(config.loudnessWorkers) {
            var count = 0
            while (!closed && !saturated && !Thread.currentThread().isInterrupted) {
                val album = albums.poll() ?: break
                val songs = db.read {
                    query("""SELECT t.id,t.path,t.measurement_key,t.duration,t.size,t.mtime,coalesce(r.attempts,0) AS attempts
                        FROM track t LEFT JOIN loudness_retry r ON t.id=r.track_id
                        WHERE t.album_id=? AND t.measured_track_gain IS NULL AND coalesce(r.due,0)<=?""", album, clock()) {
                        Song(it.string("id"), it.string("path"), it.stringOrNull("measurement_key"), it.double("duration"),
                            it.long("size"), it.long("mtime"), it.int("attempts"))
                    }
                }
                val batch = mutableListOf<Outcome>()
                var started = System.nanoTime()
                for (song in songs) {
                    while (!closed && busy()) Thread.sleep(250)
                    if (closed || saturated) break
                    val result = try {
                        decoder.decode(song.path, song.duration, song.size, song.mtime, tolerant = song.attempts >= STRICT_TRIES)
                            .also { told.remove(song.id) }
                            .let { Outcome(song, it) }
                    } catch (_: java.util.concurrent.RejectedExecutionException) {
                        // All isolated slots are still stuck. Do not quarantine untried songs.
                        saturated = true
                        if (!closed) log.debug("Waiting for disk access to measure loudness")
                        break
                    } catch (e: InterruptedException) {
                        throw e
                    } catch (e: Exception) {
                        val reason = reason(e)
                        // Once for each song and reason, not at every try.
                        if (!closed && told.put(song.id, reason) != reason)
                            log.warn("Could not measure the loudness of track {} ({}): {}", song.id, song.path, reason)
                        Outcome(song, null, damaged = ((e.cause ?: e) as? NotMeasured)?.damaged == true)
                    }
                    batch.add(result)
                    if (batch.size == 8 || System.nanoTime() - started >= TimeUnit.SECONDS.toNanos(5)) {
                        count += flush(batch)
                        batch.clear()
                        started = System.nanoTime()
                    }
                }
                count += flush(batch)
                if (!closed) finishAlbum(album)
            }
            count
        }
    }

    private class Outcome(val song: Song, val measurement: Measurement?, val damaged: Boolean = false)

    private fun reason(e: Exception): String = when (val cause = if (e is java.util.concurrent.ExecutionException) e.cause ?: e else e) {
        is NotMeasured -> cause.message!!
        is java.util.concurrent.TimeoutException -> "it took too long"
        // The message of a file error is the absolute path.
        else -> cause.javaClass.simpleName
    }

    private fun flush(batch: List<Outcome>): Int {
        if (closed || batch.isEmpty()) return 0
        return db.write {
            markMeasurementBatch()
            var count = 0
            for (outcome in batch) {
                val song = outcome.song
                val result = outcome.measurement
                if (result == null) {
                    val delay = when {
                        song.attempts == 0 -> 10_000L
                        song.attempts == 1 -> 60_000L
                        // Even without its damaged parts it has no level. Only another file changes that.
                        outcome.damaged -> TimeUnit.DAYS.toMillis(7)
                        else -> TimeUnit.HOURS.toMillis(6)
                    }
                    val due = clock() + delay + kotlin.random.Random.nextLong(delay / 5)
                    execute("""INSERT OR REPLACE INTO loudness_retry(track_id,attempts,due)
                        SELECT id,?,? FROM track WHERE id=? AND measurement_key IS ? AND measured_track_gain IS NULL""",
                        song.attempts + 1, due, song.id, song.key)
                } else {
                    val changed = execute("""UPDATE track SET measured_track_gain=?, measured_track_peak=?, loudness_blocks=?
                        WHERE id=? AND measurement_key IS ? AND measured_track_gain IS NULL""",
                        result.gain, result.peak, result.histogram, song.id, song.key)
                    if (changed > 0 && song.attempts > 0) execute("DELETE FROM loudness_retry WHERE track_id=?", song.id)
                    count += changed
                }
            }
            count
        }
    }

    private fun Db.Session.scanStamp() = string("SELECT value FROM meta WHERE key='discover_scan_stamp'")

    private fun finishAlbum(album: String) {
        val (stamp, rows) = db.read {
            scanStamp() to query("SELECT id,loudness_blocks,measured_track_peak FROM track WHERE album_id=?", album) {
                Triple(it.string("id"), it.stringOrNull("loudness_blocks"), it.doubleOrNull("measured_track_peak"))
            }
        }
        if (rows.isEmpty() || rows.any { it.second == null }) return
        val blocks = mutableMapOf<Int, Int>()
        for ((_, histogram, _) in rows) {
            if (histogram.isNullOrEmpty()) continue
            for (bin in histogram.split(',')) blocks.merge(bin.substringBefore(':').toInt(), bin.substringAfter(':').toInt(), Int::plus)
        }
        val gain = albumGain(blocks)
        val peak = rows.maxOf { it.third!! }
        // Any intervening catalog commit requests another pass with fresh membership.
        for (chunk in rows.chunked(32)) {
            if (closed) return
            db.write {
                if (scanStamp() != stamp) return@write
                markMeasurementBatch()
                batch("UPDATE track SET measured_album_gain=?, measured_album_peak=? WHERE id=? AND album_id=? AND measured_album_gain IS NULL",
                    chunk.map { listOf(gain, peak, it.first, album) })
            }
        }
    }
}
