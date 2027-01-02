package com.legitimateapps.dulcet.server.api

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.auth.AccountAccess
import com.legitimateapps.dulcet.server.catalogSortKey
import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.media.RequestFiles
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking

/**
 * The orders all songs can be listed in (`dulcetSongSort`). An order is worked out once and kept as
 * the row numbers of its songs; pages are cut from it, so a page deep in the list costs what the first
 * does and the pages of one order do not shift against each other.
 *
 * An order is kept for exactly what an account may see ([AccountAccess.catalogPredicate] is part of its
 * key) and for one scan: both are read again in the same snapshot as every page.
 */
internal class SongOrders(
    private val db: Db,
    private val access: AccountAccess,
    /** Milliseconds that only ever go forward. */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    enum class Sort(val wireName: String, val personal: Boolean = false) {
        Title("title"), TitleDescending("titleDescending"),
        Time("time"), TimeDescending("timeDescending"),
        Artist("artist"), ArtistDescending("artistDescending"),
        Album("album"), AlbumDescending("albumDescending"),
        Genre("genre"), GenreDescending("genreDescending"),
        RecentlyAdded("recentlyAdded"), RecentlyAddedAscending("recentlyAddedAscending"),
        ReleaseDate("releaseDate"), ReleaseDateAscending("releaseDateAscending"),
        MostPlayed("mostPlayed", personal = true), LeastPlayed("leastPlayed", personal = true),
        RecentlyPlayed("lastPlayed", personal = true), LeastRecentlyPlayed("lastPlayedAscending", personal = true);

        companion object { fun named(name: String): Sort? = entries.firstOrNull { it.wireName == name } }
    }

    class Page(val ids: List<String>, val total: Int)

    private data class Key(val sort: Sort, val visible: String, val userId: String?)
    private class Order(val scan: String?, val rows: IntArray)
    private class Kept {
        /** Written before [order], which is null while it is being worked out. */
        @Volatile var madeAt = 0L
        @Volatile var order: Order? = null
        val done = CompletableDeferred<Unit>()
    }

    /** Least recently used first. */
    private val kept = LinkedHashMap<Key, Kept>(16, 0.75f, true)

    /** Who last looked at a list, and in which order. */
    @Volatile private var lastAsked: Pair<String, Sort>? = null

    /** How many orders have been worked out. */
    @Volatile internal var made = 0
        private set

    /**
     * After a scan every kept order is out of date: works out the one asked for last, before it is asked for again.
     * It takes its reader first: nobody should wait for an order that is itself waiting for a reader.
     */
    fun prepare() { lastAsked?.let { (userId, sort) -> db.read { page(userId, sort, 0, 0) } } }

    fun page(userId: String, sort: Sort, offset: Int, limit: Int): Page {
        lastAsked = userId to sort
        // A scan or a change of the account's folders can fall between working an order out and cutting from it.
        repeat(ATTEMPTS) { attempt ->
            val visible = access.catalogPredicate(userId, "track", "t")
            val key = Key(sort, visible, userId.takeIf { sort.personal })
            val order = order(key, fresh = sort.personal && offset == 0 && attempt == 0)
            val page = db.read {
                if (scan() != order.scan || access.catalogPredicate(userId, "track", "t") != visible) null
                else Page(ids(order.rows, offset, limit, visible), order.rows.size)
            }
            if (page != null) return page
            synchronized(kept) { if (kept[key]?.order != null) kept.remove(key) }
        }
        // Scans that end faster than an order is made: what was asked for, from one snapshot, kept for no one.
        return db.read {
            val visible = access.catalogPredicate(userId, "track", "t")
            val rows = workOut(Key(sort, visible, userId.takeIf { sort.personal }))
            Page(ids(rows, offset, limit, visible), rows.size)
        }
    }

    /** The kept order, or a new one. Whoever asks for one that is being worked out waits for it. */
    private fun order(key: Key, fresh: Boolean): Order {
        while (true) {
            val now = clock()
            val (entry, isMine) = synchronized(kept) {
                // Only plays change an order between scans; a scan or other folders are seen by [page].
                kept.entries.removeIf { (key, it) -> key.sort.personal && it.order != null && now - it.madeAt >= KEPT_MILLIS }
                val held = kept[key]
                // A person's plays change with every song, so the first page of those orders is made anew.
                if (held != null && !(fresh && held.order != null && now - held.madeAt >= FRESH_MILLIS)) {
                    held to false
                } else {
                    val mine = Kept()
                    kept[key] = mine
                    while (kept.size > MOST_KEPT) kept.remove(kept.keys.first())
                    mine to true
                }
            }
            if (isMine) {
                try {
                    val order = db.read { Order(scan(), workOut(key)) }
                    // Counted from here: whoever waited for it starts over and must find it fresh.
                    entry.madeAt = clock()
                    entry.order = order
                    return order
                } finally {
                    if (entry.order == null) synchronized(kept) { if (kept[key] === entry) kept.remove(key) }
                    entry.done.complete(Unit)
                }
            }
            entry.order?.let { return it }
            // A request gives its reader back, and starts over on a new snapshot once the order is there.
            RequestFiles.current?.waitFor(entry) { entry.done.await() }
            runBlocking { entry.done.await() }
        }
    }

    private fun Db.Session.scan(): String? = string("SELECT value FROM meta WHERE key = 'discover_scan_stamp'")

    private fun Db.Session.workOut(key: Key): IntArray {
        made += 1
        val byTitle = "t.title_order, t.id"
        fun rows(sql: String, vararg args: Any?): IntArray = query(sql, *args) { Math.toIntExact(it.long(1)) }.toIntArray()
        fun all(order: String, join: String = "") = rows("SELECT t.rowid FROM track t $join WHERE ${key.visible} ORDER BY $order")
        /** The songs with a history in the order of it, and all others by title. */
        fun byHistory(column: String, descending: Boolean): IntArray {
            val heard = rows(
                """SELECT t.rowid FROM annotation a JOIN track t ON t.id = a.item_id
                   WHERE a.user_id = ? AND a.item_type = 'song' AND a.$column > 0 AND ${key.visible}
                   ORDER BY a.$column ${if (descending) "DESC" else "ASC"}, $byTitle""",
                key.userId,
            )
            val known = heard.toHashSet()
            val others = all(byTitle).filterNot(known::contains).toIntArray()
            return if (descending) heard + others else others + heard
        }
        /** Genres have no stored sort name. Songs without one are last either way. */
        fun byGenre(descending: Boolean): IntArray {
            class Row(val row: Int, val genre: String)
            val songs = query("SELECT t.rowid AS row, t.genre AS genre FROM track t WHERE ${key.visible} ORDER BY $byTitle") {
                Row(Math.toIntExact(it.long("row")), it.string("genre").trim())
            }
            val keys = songs.mapTo(HashSet()) { it.genre }.associateWith(::catalogSortKey)
            val places = keys.values.toSortedSet().withIndex().associate { it.value to it.index }
            val placeOf = keys.mapValues { (genre, sorted) ->
                if (genre.isEmpty()) Int.MAX_VALUE else places.getValue(sorted).let { if (descending) -it else it }
            }
            return songs.sortedBy { placeOf.getValue(it.genre) }.map { it.row }.toIntArray()
        }
        // An album's songs stay together and in the album's own order, whichever way the albums run.
        val withinAlbum = "t.album_id, COALESCE(t.disc_no, 0), COALESCE(t.track_no, 0), t.id"
        val artists = "LEFT JOIN artist ar ON ar.id = t.artist_id"
        val albums = "LEFT JOIN album al ON al.id = t.album_id"
        // Whole seconds, which is what a client is told.
        val seconds = "CAST(t.duration AS INTEGER)"
        return when (key.sort) {
            Sort.Title -> all(byTitle)
            Sort.TitleDescending -> all("t.title_order DESC, t.id")
            Sort.Time -> all("$seconds, $byTitle")
            Sort.TimeDescending -> all("$seconds DESC, $byTitle")
            Sort.Artist -> all("ar.name_order, $byTitle", artists)
            Sort.ArtistDescending -> all("ar.name_order DESC, $byTitle", artists)
            Sort.Album -> all("al.name_order, $withinAlbum", albums)
            Sort.AlbumDescending -> all("al.name_order DESC, $withinAlbum", albums)
            Sort.Genre, Sort.GenreDescending -> byGenre(descending = key.sort == Sort.GenreDescending)
            Sort.RecentlyAdded, Sort.RecentlyAddedAscending ->
                all("${dateOrder("t.created", key.sort == Sort.RecentlyAddedAscending)}, al.name_order, $withinAlbum", albums)
            Sort.ReleaseDate, Sort.ReleaseDateAscending ->
                all("${releaseOrder(key.sort == Sort.ReleaseDateAscending)}, al.name_order, $withinAlbum", albums)
            Sort.MostPlayed -> byHistory("play_count", descending = true)
            Sort.LeastPlayed -> byHistory("play_count", descending = false)
            Sort.RecentlyPlayed -> byHistory("played", descending = true)
            Sort.LeastRecentlyPlayed -> byHistory("played", descending = false)
        }
    }

    private fun Db.Session.ids(rows: IntArray, offset: Int, limit: Int, visible: String): List<String> {
        val from = offset.coerceIn(0, rows.size)
        val cut = rows.copyOfRange(from, (from + limit.coerceAtLeast(0)).coerceAtMost(rows.size))
        if (cut.isEmpty()) return emptyList()
        val ids = query("SELECT t.rowid AS row, t.id AS id FROM track t WHERE t.rowid IN (${cut.joinToString(",")}) AND $visible") {
            Math.toIntExact(it.long("row")) to it.string("id")
        }.toMap()
        return cut.toList().mapNotNull(ids::get)
    }

    private companion object {
        const val ATTEMPTS = 3
        const val KEPT_MILLIS = 10 * 60_000L
        const val FRESH_MILLIS = 2_000L
        /** 4 bytes a song each: at 44,000 songs all of them are 11 MB. */
        const val MOST_KEPT = 64
    }
}

/** `search3` for every song, in the order `dulcetSort` names. */
internal fun sortedSongs(ctx: ServerContext, call: Call, container: String, name: String): Reply {
    val sort = SongOrders.Sort.named(name) ?: throw SubsonicError(0, "Unknown dulcetSort")
    val words = (call.param("query") ?: "").trim().removeSurrounding("\"").trim()
    if (words.isNotEmpty() || call.size("artistCount", 20) != 0 || call.size("albumCount", 20) != 0) {
        throw SubsonicError(0, "dulcetSort lists every song: it takes an empty query, artistCount=0 and albumCount=0")
    }
    return songsInOrder(ctx, call, container, sort)
}

/** One page of every song, cut from the kept order: deep in the list it costs what the first does. */
internal fun songsInOrder(ctx: ServerContext, call: Call, container: String, sort: SongOrders.Sort): Reply {
    val page = ctx.songOrders.page(call.user.id, sort, call.int("songOffset", 0), call.size("songCount", 20))
    val songs = ctx.catalog.songsById(call.user.id, page.ids, "song")
    call.ktor.response.headers.append("X-Total-Count", page.total.toString())
    return ok { child(container) { songs.forEach { add(it) } } }
}
