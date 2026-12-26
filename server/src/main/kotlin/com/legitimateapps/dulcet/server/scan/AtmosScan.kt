package com.legitimateapps.dulcet.server.scan

import com.legitimateapps.dulcet.server.UNKNOWN_ARTIST
import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.discover.SongTitles
import com.legitimateapps.dulcet.server.musicFile
import org.slf4j.LoggerFactory
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import kotlin.math.abs

/** Probe outside the catalog transaction, then match against the new track list inside it. */
internal class AtmosScan private constructor(
    private val removed: Set<String>,
    private val changed: List<TrackInfo>,
) {
    val hasChanges get() = removed.isNotEmpty() || changed.isNotEmpty()

    companion object {
        private val log = LoggerFactory.getLogger(AtmosScan::class.java)

        fun read(db: Db, folder: Path?, probe: Probe): AtmosScan? {
            val old = db.read {
                query("SELECT path,mtime,size FROM atmos_file") { it.string("path") to (it.long("mtime") to it.long("size")) }.toMap().toMutableMap()
            }
            if (folder == null) return if (old.isEmpty()) null else AtmosScan(old.keys, emptyList())
            val changed = mutableListOf<TrackInfo>()
            try {
                val root = folder.toRealPath()
                if (!Files.isDirectory(root) || !Files.isReadable(root)) return AtmosScan(emptySet(), emptyList())
                Files.walk(root).use { paths ->
                    for (path in paths) {
                        val name = path.fileName.toString()
                        if (name.substringAfterLast('.', "").lowercase() !in TrackInfo.AUDIO_SUFFIXES) continue
                        val file = musicFile(root, path) ?: continue
                        val attrs = Files.readAttributes(file, BasicFileAttributes::class.java)
                        val stamp = attrs.lastModifiedTime().toMillis() to attrs.size()
                        val key = path.toString()
                        if (old[key] == stamp) {
                            old.remove(key)
                            continue
                        }
                        val tags = try { probe.probe(file) } catch (_: FfprobeException) { continue }
                        changed += TrackInfo.from(key, "", name, stamp.first, stamp.second, tags, null)
                    }
                }
            } catch (_: IOException) {
                return AtmosScan(emptySet(), emptyList())
            } catch (_: UncheckedIOException) {
                return AtmosScan(emptySet(), emptyList())
            }
            return AtmosScan(old.keys, changed)
        }
    }

    private data class Recording(val id: String, val album: String, val duration: Double, val rate: Int)
    private fun Db.Row.recording(key: String) =
        (SongTitles.normalizeName(string("artist")) to SongTitles.version(string("title"))) to
            Recording(string(key), SongTitles.work(string("album")), double("duration"), intOrNull("bitrate") ?: 0)

    fun attach(db: Db.Session, now: Long) = with(db) {
        for (path in removed) execute("DELETE FROM atmos_file WHERE path=?", path)
        for (t in changed) {
            // A null artist caches a negative probe, including ordinary surround files.
            val artist = t.artistDisplay.takeIf { t.profile?.contains("Dolby Atmos", ignoreCase = true) == true }
            execute("INSERT INTO atmos_file VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                t.path, t.mtime, t.size, artist, t.title, t.album, t.duration, t.bitRate, t.suffix,
                t.contentType, t.codec, t.channels, t.sampleRate, t.bitDepth)
        }
        val old = query("SELECT track_id,path FROM atmos_copy") { it.string("track_id") to it.string("path") }.toMap()
        val mixes = query("SELECT * FROM atmos_file WHERE artist IS NOT NULL ORDER BY path") { it.recording("path") }
        val choices = mutableMapOf<String, Recording>()
        var unmatched = 0
        if (mixes.isNotEmpty()) {
            val songs = query("SELECT id,artist,title,album,duration,bitrate FROM track WHERE artist<>?", UNKNOWN_ARTIST) {
                it.recording("id")
            }.groupBy({ it.first }, { it.second })
            for ((key, mix) in mixes) {
                val fits = songs[key].orEmpty().filter { abs(it.duration - mix.duration) <= 8 }
                if (fits.isEmpty()) unmatched++
                val sameAlbum = fits.filter { it.album == mix.album }
                for (song in sameAlbum.ifEmpty { fits }) {
                    val best = choices[song.id]
                    if (best == null || compareValuesBy(mix, best, { it.album == song.album }, { it.rate }) > 0) {
                        choices[song.id] = mix
                    }
                }
            }
        }
        val next = choices.mapValues { it.value.id }
        for (id in old.keys + next.keys) {
            if (old[id] == next[id]) continue
            execute("DELETE FROM atmos_copy WHERE track_id=?", id)
            next[id]?.let { execute("INSERT INTO atmos_copy VALUES(?,?)", id, it) }
            execute("INSERT INTO api_journal(type,id,op,at) VALUES('track',?,'upsert',?)", id, now)
        }
        log.debug("scan Atmos: attached={} unmatched={}", next.size, unmatched)
    }
}
