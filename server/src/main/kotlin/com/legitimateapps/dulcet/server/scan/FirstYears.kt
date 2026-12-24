package com.legitimateapps.dulcet.server.scan

import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.db.Schema
import com.legitimateapps.dulcet.server.musicFile
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Songs read by an earlier version have the year of their edition, not the one they first came out in. This reads the
 * tags of their files once more, a few at a time while nothing else needs the disk, and picks up where it was after a
 * restart. The years are written together at the end, and only where they differ, so clients hear of it once. A scan
 * would be the wrong way: it reads all the audio of a file it takes in again.
 */
internal class FirstYears(
    private val db: Db,
    private val musicFolder: Path,
    private val probe: Probe,
    private val busy: () -> Boolean = { false },
    private val written: () -> Unit = {},
) : AutoCloseable {
    private val log = LoggerFactory.getLogger(javaClass)
    private val threads = Executors.newFixedThreadPool(READERS) { work -> Thread(work, "first-years").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    @Volatile private var closed = false
    private val refused = ConcurrentHashMap.newKeySet<String>()

    fun start() {
        if (db.read { string("SELECT value FROM meta WHERE key=?", DONE) } != null) return
        Thread({ runCatching { run() }.onFailure { if (!closed) log.warn("Reading first years stopped, it goes on at the next start", it) } }, "first-years-all").apply { isDaemon = true }.start()
    }

    override fun close() { closed = true; threads.shutdownNow() }

    private data class File(val path: String, val mtime: Long, val size: Long, val year: Int?)

    /** Returns once every song's file was read and the years are written. */
    internal fun run() {
        val began = System.currentTimeMillis()
        db.write { execute("CREATE TABLE IF NOT EXISTS track_first_year(path TEXT PRIMARY KEY,mtime INTEGER NOT NULL,size INTEGER NOT NULL,year INTEGER)") }
        var after = ""
        var isMissing = false
        while (!closed) {
            val files = db.read {
                query("""SELECT t.path,t.mtime,t.size,t.year FROM track t LEFT JOIN track_first_year y ON y.path=t.path AND y.mtime=t.mtime AND y.size=t.size
                    WHERE y.path IS NULL AND t.path>? ORDER BY t.path LIMIT 200""", after) { File(it.string("path"), it.long("mtime"), it.long("size"), it.intOrNull("year")) }
            }
            if (files.isEmpty()) {
                if (after.isEmpty()) return write(began)
                // A file that wasn't there or couldn't be read is asked for once more, or the next scan takes its song out.
                if (isMissing) Thread.sleep(MISSING_WAIT)
                after = ""; isMissing = false
                continue
            }
            val read = files.map { file -> threads.submit<List<Any?>?> { read(file) } }.mapNotNull { it.get() }
            isMissing = isMissing || read.size < files.size
            db.write { batch("INSERT OR REPLACE INTO track_first_year(path,mtime,size,year) VALUES(?,?,?,?)", read) }
            after = files.last().path
        }
    }

    private fun read(file: File): List<Any?>? {
        while (busy() && !closed) Thread.sleep(1_000)
        val root = musicFolder.toRealPath()
        val source = musicFile(root, root.resolve(file.path)) ?: return null
        val year = try { TrackInfo.yearOf(probe.probe(source)) } catch (_: FfprobeException) {
            // Gone meanwhile, or on a share that faltered, it is asked for again. Damaged, it keeps the year it has.
            if (musicFile(root, source) == null || refused.add(file.path)) return null
            file.year
        }
        return listOf(file.path, file.mtime, file.size, year)
    }

    private fun write(began: Long) {
        // A scan at work would have to start over.
        while (busy() && !closed) Thread.sleep(1_000)
        if (closed) return
        val (songs, albums) = db.write {
            data class Song(val id: String, val album: String, val year: Int?)
            val songs = query("""SELECT t.id,t.album_id,y.year FROM track t JOIN track_first_year y ON y.path=t.path AND y.mtime=t.mtime AND y.size=t.size
                WHERE y.year IS NOT t.year""") { Song(it.string("id"), it.string("album_id"), it.intOrNull("year")) }
            batch("UPDATE track SET year=? WHERE id=?", songs.map { listOf(it.year, it.id) })
            val albums = Schema.renewAlbumYears(this, songs.mapTo(LinkedHashSet()) { it.album })
            // What was counted, sorted or worked out before holds the old years.
            if (songs.isNotEmpty()) execute("UPDATE meta SET value=? WHERE key='discover_scan_stamp'", UUID.randomUUID().toString())
            execute("DROP TABLE track_first_year")
            execute("INSERT OR REPLACE INTO meta(key,value) VALUES(?,'1')", DONE)
            songs.size to albums
        }
        log.info("first years: songs={} albums={} changed, read in {} s", songs, albums, TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis() - began))
        if (songs > 0) written()
    }

    internal companion object {
        const val DONE = "first_years"
        private const val READERS = 2
        private val MISSING_WAIT = TimeUnit.MINUTES.toMillis(10)
    }
}
