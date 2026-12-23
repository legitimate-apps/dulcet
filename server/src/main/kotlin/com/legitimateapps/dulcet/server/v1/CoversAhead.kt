package com.legitimateapps.dulcet.server.v1

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.media.RequestFiles
import com.legitimateapps.dulcet.server.musicFile
import com.legitimateapps.dulcet.server.scan.Scanner
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path

/**
 * Reads the covers nobody has asked for yet, so that opening an album does not wait for them. A new
 * picture is known by its file's identity from the last scan, so a file is touched only to read it, and
 * a pass that was cut short goes on where it stopped. One file at a time, and none while [busy].
 */
internal class CoversAhead(private val ctx: ServerContext, private val busy: () -> Boolean) : AutoCloseable {
    private val log = LoggerFactory.getLogger(javaClass)
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val wake = Object()
    @Volatile private var closed = false
    @Volatile private var requested = false
    private var running = false
    private val skipped = HashMap<String, Long>()

    /** After a start and after each scan. */
    fun request(): Unit = synchronized(wake) {
        if (closed) return
        requested = true
        wake.notifyAll()
        if (!running) {
            running = true
            Thread(::drain, "covers-ahead").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
        }
    }

    override fun close() = synchronized(wake) { closed = true; wake.notifyAll() }

    private fun drain() {
        while (true) {
            synchronized(wake) { requested = false }
            val finished = runCatching { pass() }.onFailure { if (!closed) log.warn("covers could not be read ahead: {}", it.toString()) }.getOrDefault(false)
            synchronized(wake) {
                if (!finished && !requested && !closed) { wake.wait(RETRY_MILLIS); requested = true }
                if (closed || !requested) { running = false; return }
            }
        }
    }

    private class Picture(val key: String, val file: Path, val embedded: Boolean, val album: String)

    /** False when it stopped because the drive or the disk has no use for more just now. */
    internal fun pass(): Boolean {
        while (!closed && busy()) Thread.sleep(PAUSE_MILLIS)
        val pictures = unread().filter { picture -> skipped[picture.key]?.let { System.nanoTime() < it } != true }
        if (pictures.isEmpty()) return true
        val started = System.nanoTime()
        val read = LinkedHashMap<String, RequestFiles.Art>()
        val none = ArrayList<String>()
        var total = 0
        var failed = 0
        var saved = started
        fun save() {
            if (read.isNotEmpty() || none.isNotEmpty()) ctx.apiMedia.saveAhead(read, none)
            read.clear(); none.clear(); saved = System.nanoTime()
        }
        try {
            for (picture in pictures) {
                // A scan has news, and the newest album goes first.
                if (closed || requested) return true
                while (!closed && busy()) Thread.sleep(PAUSE_MILLIS)
                if (closed) return true
                if (ctx.apiMedia.freeSpace() < SPARE_BYTES) {
                    log.warn("covers are not read ahead: the disk for them is nearly full")
                    return false
                }
                val before = System.nanoTime()
                val original = ctx.artwork.ahead(picture.file, picture.embedded)
                val art = original?.let { runCatching { ctx.apiMedia.readAhead(it) }.getOrNull() }
                if (art != null) { read[original.key] = art; total++; failed = 0 }
                // Read as far as it goes and still the same file: it has no picture. Anything else may pass.
                else if (original != null && readable(picture.file) && ctx.artwork.ahead(picture.file, picture.embedded)?.key == original.key) { none += original.key; failed = 0 }
                else {
                    // Others get their turn before this one is tried again.
                    skipped[picture.key] = System.nanoTime() + SKIP_NANOS
                    if (++failed == STOP_AFTER) return false
                }
                // Changed since the scan, or known by another identity there: the next scan has the last word.
                if (original != null && original.key != picture.key && (art != null || failed == 0)) none += picture.key
                val now = System.nanoTime()
                if (read.size + none.size >= 20 || now - saved > 5_000_000_000L) save()
                // As long again for everybody else.
                Thread.sleep(((now - before) / 1_000_000).coerceIn(PAUSE_MILLIS, 2_000))
            }
            return true
        } finally {
            // The database may be closing too, and then those few are read again.
            if (closed) runCatching { save() } else save()
            log.info("covers read ahead: {} of {} files in {} s", total, pictures.size, (System.nanoTime() - started) / 1_000_000_000)
        }
    }

    private fun readable(file: Path): Boolean = runCatching {
        Files.newInputStream(checkNotNull(musicFile(ctx.config.musicFolder, file))).use { it.readNBytes(64 * 1024) }.isNotEmpty()
    }.getOrDefault(false)

    /** The pictures that are not known yet, those of the newest and the most played albums first. */
    private fun unread(): List<Picture> = ctx.db.read {
        val root = ctx.config.musicFolder
        val folders = string("SELECT value FROM meta WHERE key=?", Scanner.FOLDER_ART_SOURCES)?.let { Json.parseToJsonElement(it).jsonObject }.orEmpty()
        val covers = query("SELECT id,folder_art FROM album WHERE folder_art IS NOT NULL") { it.string("id") to it.string("folder_art") }.mapNotNull { (album, art) ->
            val source = folders[art.substringBeforeLast('/', "")]?.jsonPrimitive?.contentOrNull
            source?.takeIf { it.startsWith(art.substringAfterLast('/') + ":") }?.let { Picture(it.substringAfterLast(':'), root.resolve(art), false, album) }
        }.distinctBy { it.key }.filter { long("SELECT EXISTS(SELECT 1 FROM api_artwork_source WHERE key=?) OR EXISTS(SELECT 1 FROM api_artwork_none WHERE key=?)", it.key, it.key) == 0L }
        val songs = query("""SELECT t.path,t.album_id,'embedded|'||i.identity AS key FROM track t JOIN track_file_identity_v2 i ON i.path=t.path WHERE t.has_embedded_art=1
            AND NOT EXISTS(SELECT 1 FROM api_artwork_source s WHERE s.key='embedded|'||i.identity) AND NOT EXISTS(SELECT 1 FROM api_artwork_none n WHERE n.key='embedded|'||i.identity)
            ORDER BY t.album_id,t.disc_no,t.track_no,t.id""") { Picture(it.string("key"), root.resolve(it.string("path")), true, it.string("album_id")) }
        if (covers.isEmpty() && songs.isEmpty()) return@read emptyList()
        val newest = query("SELECT id FROM album ORDER BY created DESC,id") { it.string("id") }.withIndex().associate { it.value to it.index }
        val played = query("""SELECT t.album_id AS id FROM annotation a JOIN track t ON t.id=a.item_id WHERE a.item_type='song' AND a.play_count>0
            GROUP BY t.album_id ORDER BY SUM(a.play_count) DESC,t.album_id""") { it.string("id") }.withIndex().associate { it.value to it.index }
        fun place(album: String) = minOf(newest[album] ?: Int.MAX_VALUE, played[album] ?: Int.MAX_VALUE)
        // Both lists are in order already and the sort keeps it: an album's own cover, then its songs'.
        // No more than are remembered, or a library larger than that would be read over and over.
        (covers + songs).sortedWith(compareBy({ place(it.album) }, { it.album })).let { all ->
            all.take((MOST - long("SELECT COUNT(*) FROM api_artwork_source WHERE key IN (SELECT 'embedded|'||identity FROM track_file_identity_v2)")).coerceIn(0, all.size.toLong()).toInt())
        }
    }

    private companion object {
        const val PAUSE_MILLIS = 50L
        const val RETRY_MILLIS = 600_000L
        const val STOP_AFTER = 5
        const val SKIP_NANOS = 3_600_000_000_000L
        const val SPARE_BYTES = 2_000_000_000L
        const val MOST = 80_000L
    }
}
