package com.legitimateapps.dulcet.server.api

import com.legitimateapps.dulcet.server.auth.AccountAccess
import com.legitimateapps.dulcet.server.db.Db

/**
 * Every genre with its songs and albums, as `getGenres` lists them. Counting them reads every song (about
 * a second for 44,000), so what an account may see is counted once for each finished scan.
 */
internal class GenreCounts(private val db: Db, private val access: AccountAccess) {
    class Genre(val name: String, val songs: Int, val albums: Int)
    private class Kept(val scan: String, val genres: List<Genre>)

    /** By what may be seen, least recently used first. */
    private val kept = LinkedHashMap<String, Kept>(16, 0.75f, true)

    /** How many times they have been counted. */
    @Volatile internal var made = 0
        private set

    fun of(userId: String): List<Genre> = db.read {
        val visible = access.catalogPredicate(userId, "track", "t")
        val scan = string("SELECT value FROM meta WHERE key = 'discover_scan_stamp'")
        synchronized(kept) { kept[visible] }?.takeIf { it.scan == scan }?.let { return@read it.genres }
        made += 1
        // (track_id, genre) is PRIMARY KEY on track_genre, so COUNT(g.track_id) == COUNT(DISTINCT g.track_id)
        // without a second temp B-tree; track_id_album_folder covers the track join.
        val genres = query(
            """SELECT g.genre, COUNT(g.track_id) AS songs, COUNT(DISTINCT t.album_id) AS albums
               FROM track_genre g JOIN track t ON t.id = g.track_id WHERE $visible
               GROUP BY g.genre ORDER BY g.genre COLLATE NOCASE""",
        ) { Genre(it.string("genre"), it.int("songs"), it.int("albums")) }
        // Before the first scan has ended nothing says how old a count is.
        if (scan != null) synchronized(kept) {
            kept[visible] = Kept(scan, genres)
            while (kept.size > MOST_KEPT) kept.remove(kept.keys.first())
        }
        genres
    }

    private companion object { const val MOST_KEPT = 16 }
}
