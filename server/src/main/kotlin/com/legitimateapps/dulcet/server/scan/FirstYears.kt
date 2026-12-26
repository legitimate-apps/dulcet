package com.legitimateapps.dulcet.server.scan

import com.legitimateapps.dulcet.server.plain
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
 * restart. The years are written at the end and only where they differ, so clients hear of it once or twice. A scan
 * would be the wrong way: it reads all the audio of a file it takes in again.
 */
internal class FirstYears(
    private val db: Db,
    private val musicFolder: Path,
    private val probe: Probe,
    private val missingWait: Long = TimeUnit.MINUTES.toMillis(10),
    private val busy: () -> Boolean = { false },
    private val written: () -> Unit = {},
) : AutoCloseable {
    private val log = LoggerFactory.getLogger(javaClass)
    private val threads = Executors.newFixedThreadPool(READERS) { work -> Thread(work, "first-years").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    @Volatile private var closed = false
    private val refused = ConcurrentHashMap.newKeySet<String>()

    fun start() {
        if (db.read { string("SELECT value FROM meta WHERE key=?", DONE) } != null) return
        Thread({ runCatching { run() }.onFailure { if (!closed) log.warn("Reading first years stopped, it goes on at the next start: {}", it.plain()) } }, "first-years-all").apply { isDaemon = true }.start()
    }

    override fun close() { closed = true; threads.shutdownNow() }

    private data class File(val path: String, val mtime: Long, val size: Long, val year: Int?)

    /** Returns once every song's file was asked for and the years are written. */
    internal fun run() {
        val began = System.currentTimeMillis()
        db.write { execute("CREATE TABLE IF NOT EXISTS track_first_year(path TEXT PRIMARY KEY,mtime INTEGER NOT NULL,size INTEGER NOT NULL,year INTEGER)") }
        var missing = round()
        // A file that wasn't there or couldn't be read is asked for once more, or the next scan takes its song out.
        if (missing > 0 && !closed) { Thread.sleep(missingWait); missing = round() }
        if (!closed) write(began, missing)
    }

    /** Reads the files that weren't read yet, and returns how many of them couldn't be. */
    private fun round(): Int {
        var after = ""
        var missing = 0
        while (!closed) {
            val files = db.read {
                query("""SELECT t.path,t.mtime,t.size,t.year FROM track t LEFT JOIN track_first_year y ON y.path=t.path AND y.mtime=t.mtime AND y.size=t.size
                    WHERE y.path IS NULL AND t.path>? ORDER BY t.path LIMIT 200""", after) { File(it.string("path"), it.long("mtime"), it.long("size"), it.intOrNull("year")) }
            }
            if (files.isEmpty()) break
            val read = files.map { file -> threads.submit<List<Any?>?> { read(file) } }.mapNotNull { it.get() }
            missing += files.size - read.size
            db.write { batch("INSERT OR REPLACE INTO track_first_year(path,mtime,size,year) VALUES(?,?,?,?)", read) }
            after = files.last().path
        }
        return missing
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

    /**
     * A few hundred songs at a time, whole albums together: a star or a play that arrives meanwhile waits for one such
     * write. What a stop leaves over follows at the next start, and so do files that were still [missing].
     */
    private fun write(began: Long, missing: Int) {
        // A scan at work would have to start over.
        while (busy() && !closed) Thread.sleep(1_000)
        data class Song(val id: String, val album: String, val mtime: Long, val size: Long, val year: Int?)
        val songs = db.read {
            query("""SELECT t.id,t.album_id,t.mtime,t.size,y.year FROM track t JOIN track_first_year y ON y.path=t.path AND y.mtime=t.mtime AND y.size=t.size
                WHERE y.year IS NOT t.year""") { Song(it.string("id"), it.string("album_id"), it.long("mtime"), it.long("size"), it.intOrNull("year")) }
        }
        val pieces = mutableListOf<MutableList<Song>>()
        for (album in songs.groupBy { it.album }.values) {
            if (pieces.isEmpty() || pieces.last().size + album.size > TOGETHER) pieces.add(mutableListOf())
            pieces.last().addAll(album)
        }
        var albums = 0
        for (piece in pieces) {
            if (closed) return
            albums += db.write {
                batch("UPDATE track SET year=? WHERE id=? AND mtime=? AND size=?", piece.map { listOf(it.year, it.id, it.mtime, it.size) })
                // What was counted, sorted or worked out before holds the old years.
                execute("UPDATE meta SET value=? WHERE key='discover_scan_stamp'", UUID.randomUUID().toString())
                Schema.renewAlbumYears(this, piece.mapTo(LinkedHashSet()) { it.album })
            }
            // Whoever waits to write goes first: the lock keeps no order.
            Thread.sleep(100)
        }
        if (missing == 0) db.write { execute("DROP TABLE track_first_year"); execute("INSERT OR REPLACE INTO meta(key,value) VALUES(?,'1')", DONE) }
        log.info("first years: songs={} albums={} changed, missing={}, read in {} s", songs.size, albums, missing, TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis() - began))
        if (songs.isNotEmpty()) written()
    }

    internal companion object {
        const val DONE = "first_years"
        private const val READERS = 2
        private const val TOGETHER = 300
    }
}
