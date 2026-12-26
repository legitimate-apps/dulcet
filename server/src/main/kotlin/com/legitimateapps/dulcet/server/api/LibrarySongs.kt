package com.legitimateapps.dulcet.server.api

import com.legitimateapps.dulcet.server.auth.AccountAccess
import com.legitimateapps.dulcet.server.db.Db

/**
 * One song of a person's library as `dulcetLibrary` version 3 lists it: [own] is when it was added by
 * itself, [album] when its album was; at least one is set.
 */
internal class LibrarySong(val id: String, val albumId: String, val own: Long?, val album: Long?) {
    /** When it came into the library: its own time when it has one, else its album's. */
    val added: Long get() = own ?: album!!
}

internal class LibrarySnapshots(private val db: Db, private val access: AccountAccess) {
    class Snapshot(val songs: List<LibrarySong>, val artists: Int, val albums: Int) {
        val set = songSet(songs.map { it.id })
    }

    private data class Key(val user: String, val visible: String, val scan: String, val changed: String?)
    private val kept = LinkedHashMap<Key, Snapshot>(8, 0.75f, true)

    fun of(userId: String): Snapshot = db.read {
        val scan = string("SELECT value FROM meta WHERE key='discover_scan_stamp'")
        // A writer can still roll back. Only share snapshots of committed scans.
        val key = if (scan == null || !isReader) null else Key(userId, access.catalogPredicate(userId, "track", "t"), scan,
            string("SELECT value FROM meta WHERE key=?", "library_changed:$userId"))
        if (key != null) synchronized(kept) { kept[key] }?.let { return@read it }
        val snapshot = Snapshot(librarySongs(access, userId), countLibraryRows(access, userId, "artist"), countLibraryRows(access, userId, "album"))
        if (key != null) synchronized(kept) {
            kept.keys.removeIf { it.user == userId }
            kept[key] = snapshot
            if (kept.size > 8) kept.remove(kept.keys.first())
        }
        snapshot
    }
}

/** Direct and inherited songs, each once, newest addition first, limited to the person's folders. */
internal fun Db.Session.librarySongs(access: AccountAccess, userId: String): List<LibrarySong> = query(
    """SELECT t.id AS id, t.album_id AS album_id, MAX(m.own) AS own, MAX(m.via) AS via FROM (
         SELECT item_id AS track_id, added AS own, NULL AS via FROM library_item WHERE user_id = ? AND item_type = 'song'
         UNION ALL
         SELECT s.id, NULL, l.added FROM library_item l CROSS JOIN track s ON s.album_id = l.item_id WHERE l.user_id = ? AND l.item_type = 'album'
       ) m CROSS JOIN track t ON t.id = m.track_id WHERE ${access.catalogPredicate(userId, "track", "t")} GROUP BY t.id""",
    userId, userId,
) { LibrarySong(it.string("id"), it.string("album_id"), it.longOrNull("own"), it.longOrNull("via")) }
    .sortedWith(compareByDescending<LibrarySong> { it.added }.thenBy { it.id })

/**
 * `songSet`: a figure that is the same for the same set of song ids in any order, and different for
 * another set of the same size. The 64-bit FNV-1a hash of each id's UTF-8 bytes, summed modulo 2^64,
 * as 16 hexadecimal digits. The client works out the same figure over the songs it holds.
 * `playlistSet` is made the same way, of lines about the playlists, and a client only compares it.
 */
internal fun songSet(ids: Iterable<String>): String {
    var sum = 0uL
    for (id in ids) {
        var hash = 0xcbf29ce484222325uL
        for (byte in id.encodeToByteArray()) hash = (hash xor byte.toUByte().toULong()) * 0x100000001b3uL
        sum += hash
    }
    return sum.toString(16).padStart(16, '0')
}

/** How many of [userId]'s own library rows of [type] name something in the catalog they may see. */
internal fun Db.Session.countLibraryRows(access: AccountAccess, userId: String, type: String): Int {
    val table = if (type == "song") "track" else type
    return long(
        "SELECT COUNT(*) FROM library_item li CROSS JOIN $table item ON item.id = li.item_id WHERE li.user_id = ? AND li.item_type = ? AND ${access.catalogPredicate(userId, type, "item")}",
        userId, type,
    ).toInt()
}

/**
 * Takes one song out and nothing else. When its album is in the library too, the album's row gives
 * way to a row for each other song of it the person can see, with the time the album was added.
 * What was added after [until] stays.
 */
internal fun Db.Session.removeLibrarySong(access: AccountAccess, userId: String, songId: String, until: Long) {
    execute("DELETE FROM library_item WHERE user_id = ? AND item_type = 'song' AND item_id = ? AND added <= ?", userId, songId, until)
    if (long("SELECT COUNT(*) FROM library_item WHERE user_id = ? AND item_type = 'song' AND item_id = ?", userId, songId) > 0) return
    val visible = access.catalogPredicate(userId, "track", "t")
    val (albumId, added) = single(
        "SELECT t.album_id AS album_id, li.added AS added FROM track t JOIN library_item li ON li.user_id = ? AND li.item_type = 'album' AND li.item_id = t.album_id WHERE t.id = ? AND li.added <= ? AND $visible",
        userId, songId, until,
    ) { it.string("album_id") to it.long("added") } ?: return
    execute(
        "INSERT OR IGNORE INTO library_item(user_id, item_type, item_id, added) SELECT ?, 'song', t.id, ? FROM track t WHERE t.album_id = ? AND t.id <> ? AND $visible",
        userId, added, albumId, songId,
    )
    execute("DELETE FROM library_item WHERE user_id = ? AND item_type = 'album' AND item_id = ?", userId, albumId)
}

/** Takes an album out with every song of it, also the songs that were added by themselves. What was added after [until] stays. */
internal fun Db.Session.removeLibraryAlbum(userId: String, albumId: String, until: Long) {
    execute("DELETE FROM library_item WHERE user_id = ? AND item_type = 'song' AND item_id IN (SELECT id FROM track WHERE album_id = ?) AND added <= ?", userId, albumId, until)
    execute("DELETE FROM library_item WHERE user_id = ? AND item_type = 'album' AND item_id = ? AND added <= ?", userId, albumId, until)
}
