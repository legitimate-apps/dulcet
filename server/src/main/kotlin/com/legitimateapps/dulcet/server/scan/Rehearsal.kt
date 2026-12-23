package com.legitimateapps.dulcet.server.scan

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
            "track", "track_artist", "track_genre", "track_identity", "track_vanished_v1", "track_profile",
            "album", "album_artist", "artist", "api_album_issued", "api_group_identity", "atmos_file", "atmos_copy", "meta",
        )
        private val NOT_COPIED = setOf("embedded_lyrics", "loudness_blocks")
        /** Written by the scan and, among the rows others make, read only for albums merged or split. */
        private val JOURNAL = listOf("api_journal", "api_identity")

        private fun Db.Session.basis() = string("SELECT value FROM meta WHERE key='discover_scan_stamp'")

        fun <T> of(db: Db, work: Db.Session.() -> T): Rehearsal<T> = db.scratch { scratch, live ->
            val started = System.nanoTime()
            val steps = ArrayList<Db.Step>()
            val copy = Db.Session(scratch)
            val names = (TABLES + JOURNAL).joinToString { "'$it'" }
            val definitions = copy.query("SELECT type,name,sql FROM $live.sqlite_master WHERE tbl_name IN ($names) AND type IN ('table','index') AND sql IS NOT NULL") {
                Triple(it.string("type"), it.string("name"), it.string("sql"))
            }
            // Tables, rows, then indexes: a filled table is indexed faster than an indexed one is filled.
            definitions.filter { it.first == "table" }.forEach { copy.execute(it.third) }
            for (table in TABLES) {
                val columns = copy.query("PRAGMA main.table_info($table)") { it.string("name") }
                copy.execute("INSERT INTO main.$table(${columns.joinToString()}) SELECT ${columns.joinToString { if (it in NOT_COPIED) "NULL" else it }} FROM $live.$table")
            }
            copy.execute("INSERT INTO main.api_identity SELECT * FROM $live.api_identity WHERE type='album' AND reason IN ('merged','split')")
            val basis = copy.basis()
            // An open snapshot would keep the write-ahead log from being folded back while the work goes on.
            scratch.commit()
            definitions.filter { it.first == "index" }.forEach { copy.execute(it.third) }
            LoggerFactory.getLogger(Rehearsal::class.java).debug("catalog copied in {} ms", (System.nanoTime() - started) / 1_000_000)
            Rehearsal(Db.Session(scratch, steps = steps).work(), steps, basis)
        }
    }
}
