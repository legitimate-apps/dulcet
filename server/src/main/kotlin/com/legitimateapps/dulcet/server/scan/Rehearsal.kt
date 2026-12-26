package com.legitimateapps.dulcet.server.scan

import com.legitimateapps.dulcet.server.UNKNOWN_ALBUM
import com.legitimateapps.dulcet.server.VARIOUS_ARTISTS
import com.legitimateapps.dulcet.server.db.Db
import org.slf4j.LoggerFactory

/**
 * Works out what a scan changes without holding anyone up. Bringing the catalog in step reads all of
 * it several times over, and done inside the write that kept every play count, favourite and playlist
 * edit waiting for as long as it took. So the work runs on a private copy of the catalog tables, and
 * the write only makes again the statements that changed a row there. Nobody but the scanner writes
 * these tables; what others write too goes through [Db.Session.live].
 */
internal class Rehearsal<T> private constructor(val result: T, private val steps: List<Db.Step>, private val basis: String?) {

    val size get() = steps.size

    /** False, with nothing written, when the catalog is no longer the one that was copied. */
    fun perform(session: Db.Session): Boolean {
        if (session.basis() != basis) return false
        session.repeat(steps)
        return true
    }

    companion object {
        /** What the copy holds of each table; a null value stands in for a column that is large and not looked at. */
        private val TABLES = listOf(
            "track", "track_artist", "track_genre", "track_identity", "track_vanished_v1", "track_profile", "track_album_credit",
            "album", "album_artist", "artist", "api_album_issued", "api_group_identity", "atmos_file", "atmos_copy", "meta",
        )
        private val NOT_COPIED = setOf("embedded_lyrics", "loudness_blocks")
        /** Written by the scan and, among the rows others make, read only for albums merged or split. */
        private val JOURNAL = listOf("api_journal", "api_identity")

        private fun Db.Session.basis() = string("SELECT value FROM meta WHERE key='discover_scan_stamp'")

        // A clean first import can only add to albums. There is no old audio to match,
        // and copying every earlier part into memory would dwarf the part being written.
        private fun Db.Session.additions(live: String, tracks: List<TrackInfo>, artists: Set<String>): Map<String, String> {
            execute("CREATE TEMP TABLE wanted(type TEXT,key TEXT,PRIMARY KEY(type,key))")
            batch("INSERT OR IGNORE INTO wanted VALUES(?,?)", tracks.flatMap { t ->
                listOf(listOf("album", t.albumId)) + (t.artists + t.albumArtists + t.composers).map { listOf("artist", it.id) }
            })
            execute("""INSERT INTO api_group_identity SELECT g.* FROM wanted w CROSS JOIN $live.api_group_identity g
                WHERE g.type=w.type AND g.key=w.key""")
            // Only the last part needs earlier albums that may confirm a split or an alias.
            for (name in artists) execute("""INSERT OR IGNORE INTO api_group_identity SELECT * FROM $live.api_group_identity
                WHERE type='album' AND id IN (SELECT t.album_id FROM $live.api_group_identity g
                JOIN $live.track_artist c ON g.id=c.artist_id JOIN $live.track t ON t.id=c.track_id
                WHERE g.type='artist' AND g.key=?)""", TrackInfo.artistId(name))
            val inherited = tracks.filter { it.inheritsArtist && it.album != UNKNOWN_ALBUM }
            if (inherited.isNotEmpty()) {
                // An earlier part may have shown the first song under its performer.
                execute("CREATE TEMP TABLE titles(folder TEXT,title TEXT,PRIMARY KEY(folder,title))")
                batch("INSERT OR IGNORE INTO titles VALUES(?,?)", inherited.map { listOf(it.parentDir, it.album) })
                execute("""INSERT OR IGNORE INTO api_group_identity SELECT * FROM $live.api_group_identity WHERE type='album' AND id IN (
                    SELECT t.album_id FROM titles f CROSS JOIN $live.track t JOIN $live.track_album_credit c ON t.id=c.track_id
                    WHERE t.folder_id=1 AND t.parent_dir=f.folder AND t.album=f.title AND c.inherited=1)""")
                execute("INSERT OR IGNORE INTO api_group_identity SELECT * FROM $live.api_group_identity WHERE type='artist' AND key=?",
                    TrackInfo.artistId(VARIOUS_ARTISTS))
            }
            val albums = "SELECT id FROM api_group_identity WHERE type='album'"
            val songs = " WHERE track_id IN (SELECT id FROM main.track)"
            val album = " WHERE id IN ($albums)"
            return mapOf(
                "track" to " WHERE album_id IN ($albums)", "track_artist" to songs, "track_genre" to songs, "track_album_credit" to songs,
                "album" to album, "album_artist" to " WHERE album_id IN ($albums)", "api_album_issued" to album,
                "artist" to " WHERE id IN (SELECT id FROM api_group_identity WHERE type='artist' UNION SELECT artist_id FROM main.track_artist)",
                "meta" to "",
            )
        }

        fun <T> of(db: Db, additions: List<TrackInfo>?, artists: Set<String>, work: Db.Session.() -> T): Rehearsal<T> = db.scratch { scratch, live ->
            val started = System.nanoTime()
            val steps = ArrayList<Db.Step>()
            val copy = Db.Session(scratch)
            val names = (TABLES + JOURNAL).joinToString { "'$it'" }
            val definitions = copy.query("SELECT type,name,sql FROM $live.sqlite_master WHERE tbl_name IN ($names) AND type IN ('table','index') AND sql IS NOT NULL") {
                Triple(it.string("type"), it.string("name"), it.string("sql"))
            }
            // Tables, rows, then indexes: a filled table is indexed faster than an indexed one is filled.
            definitions.filter { it.first == "table" }.forEach { copy.execute(it.third) }
            val filters = additions?.let { copy.additions(live, it, artists) }
            for (table in TABLES) {
                val filter = if (filters == null) "" else filters[table] ?: continue
                val columns = copy.query("PRAGMA main.table_info($table)") { it.string("name") }
                copy.execute("INSERT INTO main.$table(${columns.joinToString()}) SELECT ${columns.joinToString { if (it in NOT_COPIED) "NULL" else it }} FROM $live.$table$filter")
            }
            if (filters != null) definitions.filter { it.first == "index" }.forEach { copy.execute(it.third) }
            if (filters != null) {
                copy.execute("""INSERT OR IGNORE INTO api_group_identity SELECT * FROM $live.api_group_identity
                    WHERE type='artist' AND id IN (SELECT id FROM main.artist)""")
                // Keep just the counts from the artist's albums outside this part.
                copy.execute("""CREATE TEMP TABLE other_credits AS SELECT id,name,mbz_artist_id,
                    song_count-(SELECT COUNT(*) FROM track_artist WHERE artist_id=a.id AND role='artist') AS songs,
                    album_count-(SELECT COUNT(*) FROM album_artist WHERE artist_id=a.id) AS albums FROM artist a""")
            } else copy.execute("INSERT INTO main.api_identity SELECT * FROM $live.api_identity WHERE type='album' AND reason IN ('merged','split')")
            val basis = copy.basis()
            // An open snapshot would keep the write-ahead log from being folded back while the work goes on.
            scratch.commit()
            if (filters == null) definitions.filter { it.first == "index" }.forEach { copy.execute(it.third) }
            LoggerFactory.getLogger(Rehearsal::class.java).debug("catalog copied in {} ms", (System.nanoTime() - started) / 1_000_000)
            Rehearsal(Db.Session(scratch, steps = steps).work(), steps, basis)
        }
    }
}
