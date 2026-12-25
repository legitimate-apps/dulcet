package com.legitimateapps.dulcet.server.api

import com.legitimateapps.dulcet.server.auth.AccountAccess
import com.legitimateapps.dulcet.server.db.Db

/**
 * How much music an account may see: the totals `getDulcetLibrary` states, and every genre with its songs
 * and albums for `getGenres`. Counting the genres' songs reads every song (about a second for 44,000), so
 * each answer is counted once for a finished scan and for exactly what may be seen
 * ([AccountAccess.catalogPredicate] is part of its key).
 */
internal class CatalogCounts(private val db: Db, private val access: AccountAccess, private val catalog: Catalog) {
    class Genre(val name: String, val songs: Int, val albums: Int)
    /** [albumSet] is another one when an album came, went or reads differently in a list ([songSet]). */
    class Totals(val artists: Long, val albums: Long, val songs: Long, val genres: Long, val albumSet: String)

    /** Least recently used first. */
    private inner class PerScan<T>(private val count: Db.Session.(userId: String, visible: String) -> T) {
        private val kept = LinkedHashMap<String, Pair<String, T>>(16, 0.75f, true)
        @Volatile var made = 0
            private set

        fun of(userId: String): T = db.read {
            val visible = access.catalogPredicate(userId, "track", "t")
            val scan = string("SELECT value FROM meta WHERE key = 'discover_scan_stamp'")
            synchronized(kept) { kept[visible] }?.takeIf { it.first == scan }?.let { return@read it.second }
            made += 1
            val counted = count(userId, visible)
            // Before the first scan has ended nothing says how old a count is.
            if (scan != null) synchronized(kept) {
                kept[visible] = scan to counted
                while (kept.size > MOST_KEPT) kept.remove(kept.keys.first())
            }
            counted
        }
    }

    private val genreLists = PerScan { _, visible ->
        // (track_id, genre) is PRIMARY KEY on track_genre, so COUNT(g.track_id) == COUNT(DISTINCT g.track_id)
        // without a second temp B-tree; track_id_album_folder covers the track join.
        query(
            """SELECT g.genre, COUNT(g.track_id) AS songs, COUNT(DISTINCT t.album_id) AS albums
               FROM track_genre g JOIN track t ON t.id = g.track_id WHERE $visible
               GROUP BY g.genre ORDER BY g.genre COLLATE NOCASE""",
        ) { Genre(it.string("genre"), it.int("songs"), it.int("albums")) }
    }

    /** Each as its own list counts itself. */
    private val totalCounts = PerScan { userId, visible ->
        Totals(
            artists = long("SELECT COUNT(*) FROM artist ar WHERE EXISTS(SELECT 1 FROM album_artist aa JOIN track t ON t.album_id=aa.album_id WHERE aa.artist_id=ar.id AND $visible) AND ${access.catalogPredicate(userId, "artist", "ar")}"),
            albums = catalog.countAlbums(userId, "1=1", emptyList()),
            songs = catalog.countSongs(userId),
            genres = long("SELECT COUNT(*) FROM (SELECT DISTINCT genre FROM track_genre) g WHERE EXISTS (SELECT 1 FROM track_genre s JOIN track t ON t.id = s.track_id WHERE s.genre = g.genre AND $visible)"),
            albumSet = songSet(query(
                """SELECT al.id, al.name, al.sort_name, al.album_artist, al.artist_id, al.year, al.genre, al.compilation, al.created,
                   COUNT(*) AS songs, CAST(SUM(t.duration) AS INTEGER) AS seconds, MAX(t.release_date) AS released
                   FROM album al JOIN track t ON t.album_id = al.id WHERE $visible GROUP BY al.id""",
            ) { row -> ALBUM_FIELDS.joinToString("\u001f") { row.stringOrNull(it).orEmpty() } }),
        )
    }

    /** How many times each has been counted. */
    internal val genreCountsMade get() = genreLists.made
    internal val totalCountsMade get() = totalCounts.made

    fun genres(userId: String): List<Genre> = genreLists.of(userId)
    fun totals(userId: String): Totals = totalCounts.of(userId)

    /** Playlists everybody can see. Counted when asked, since they change between scans. */
    fun publicPlaylists(): Long = db.read { long("SELECT COUNT(*) FROM playlist WHERE public = 1") }

    private companion object {
        const val MOST_KEPT = 16
        val ALBUM_FIELDS = listOf("id", "name", "sort_name", "album_artist", "artist_id", "year", "genre", "compilation", "created", "songs", "seconds", "released")
    }
}
