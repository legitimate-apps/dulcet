package com.legitimateapps.dulcet.server.scan

import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.media.Ahead
import com.legitimateapps.dulcet.server.media.trackFileIdentity
import com.legitimateapps.dulcet.server.musicFile
import java.nio.file.Path

/**
 * A fingerprint is made from all the audio of a file, its tags from a small part of it, so a first import leaves the
 * fingerprints out and the songs are there sooner. This makes them afterwards, the newest songs first, one file at a time
 * and none while [busy]. Until a song has one, the size of its file stands in its place ([waitingFor]).
 */
internal class FingerprintsAhead(private val db: Db, private val musicFolder: Path, private val probe: Probe, busy: () -> Boolean) : Ahead("fingerprints-ahead", busy) {
    private class Song(val path: String, val size: Long, val sampleRate: Int?, val channels: Int?, val identity: String?)

    override fun pass(): Boolean {
        waitWhileBusy()
        stopped = true
        skipped.values.removeIf { System.nanoTime() >= it }
        val waiting = db.read {
            query("""SELECT t.path,t.size,t.sample_rate,t.channels,f.identity FROM track_identity i JOIN track t ON t.path=i.path LEFT JOIN track_file_identity_v2 f ON f.path=t.path
                WHERE i.fingerprint LIKE '$WAITING%' ORDER BY t.created DESC,t.path""") { Song(it.string("path"), it.long("size"), it.intOrNull("sample_rate"), it.intOrNull("channels"), it.stringOrNull("identity")) }
        }
        skipped.keys.retainAll(waiting.mapTo(HashSet()) { it.path })
        val songs = waiting.filter { it.path !in skipped }
        if (songs.isEmpty()) { stopped = false; return skipped.isEmpty() }
        val started = System.nanoTime()
        var made = 0
        var failed = 0
        try {
            for (song in songs) {
                // A scan has news, and what it brought may go first.
                if (closed || requested) return true
                waitWhileBusy()
                if (closed) return true
                val before = System.nanoTime()
                val fingerprint = runCatching { read(song) }.getOrNull()
                if (fingerprint != null) {
                    // Changed or gone in the meantime: then a scan has written something else there, and that stays.
                    db.write { execute("UPDATE track_identity SET fingerprint=? WHERE path=? AND fingerprint=?", fingerprint, song.path, waitingFor(song.size)) }
                    made++; failed = 0
                } else {
                    skipped[song.path] = System.nanoTime() + SKIP_NANOS
                    if (++failed == STOP_AFTER) return false
                }
                // As long again for everybody else.
                pause(((System.nanoTime() - before) / 1_000_000).coerceIn(PAUSE_MILLIS, 2_000))
            }
            stopped = false
            return skipped.isEmpty()
        } finally {
            log.info("fingerprints made: {} of {} in {} s", made, songs.size, (System.nanoTime() - started) / 1_000_000_000)
        }
    }

    /** Null unless the file is, before and after, the one the last scan has seen. */
    private fun read(song: Song): String? {
        val file = musicFile(musicFolder, musicFolder.resolve(song.path)) ?: return null
        fun same() = trackFileIdentity(file).stamp == song.identity
        if (!same()) return null
        return probe.fingerprint(file, song.sampleRate, song.channels).takeIf { same() }
    }

    companion object {
        const val WAITING = "waits:"
        fun waitingFor(size: Long) = "$WAITING$size"
    }
}
