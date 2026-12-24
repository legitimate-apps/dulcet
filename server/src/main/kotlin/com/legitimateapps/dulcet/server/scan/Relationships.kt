package com.legitimateapps.dulcet.server.scan

import com.legitimateapps.dulcet.server.db.Db

/**
 * The songs, genres, credits and pictures of the albums and artists a scan changes. Paging and genres
 * depend on them even when an album's own row stays the same. Reading them for the whole catalog twice
 * is most of a scan's work, so each album and artist is read here just before the first change to it,
 * and once more at the end. **Whatever changes a song or a credit has to name it here first.**
 */
internal class Relationships(private val session: Db.Session) {
    private val albums = HashMap<String, Set<List<String?>>>()
    private val artists = HashMap<String, Set<List<String?>>>()

    /** Before the row, the genres or the credits of song [id] go. */
    fun song(id: String) {
        session.query("SELECT album_id FROM track WHERE id=?", id) { it.string("album_id") }.forEach(::album)
        session.query("SELECT DISTINCT artist_id FROM track_artist WHERE track_id=? AND role IN ('artist','albumartist')", id) { it.string("artist_id") }.forEach(::artist)
    }

    /** Before a song or a credit of album [id] comes, changes or goes. */
    fun album(id: String) {
        if (id in albums) return
        albums[id] = session.ofAlbum(id)
        // An artist shows the pictures inside the songs of these albums.
        session.query("SELECT artist_id FROM album_artist WHERE album_id=?", id) { it.string("artist_id") }.forEach(::artist)
    }

    /** Before artist [id] gets or loses a song or an album. */
    fun artist(id: String) { if (id !in artists) artists[id] = session.ofArtist(id) }

    /** Before all songs of album [from] go to album [to]. */
    fun merge(from: String, to: String) {
        album(from); album(to)
        session.query("SELECT DISTINCT ta.artist_id FROM track t JOIN track_artist ta ON ta.track_id=t.id WHERE t.album_id=? AND ta.role IN ('artist','albumartist')", from) { it.string("artist_id") }.forEach(::artist)
    }

    fun changedAlbums(): Set<String> = albums.filterTo(HashMap()) { (id, before) -> session.ofAlbum(id) != before }.keys
    fun changedArtists(): Set<String> = artists.filterTo(HashMap()) { (id, before) -> session.ofArtist(id) != before }.keys

    private fun Db.Session.ofAlbum(id: String): Set<List<String?>> = HashSet<List<String?>>().apply {
        query("SELECT id,COALESCE(disc_no,1) AS disc,track_no,has_embedded_art,path,mtime,size,updated FROM track WHERE album_id=?", id) {
            add(listOf("track", it.string("id"), it.string("disc"), it.stringOrNull("track_no")))
            if (it.bool("has_embedded_art")) add(listOf("embedded", it.string("id"), it.string("path"), it.string("mtime"), it.string("size"), it.string("updated")))
        }
        query("SELECT DISTINCT g.genre FROM track t JOIN track_genre g ON g.track_id=t.id WHERE t.album_id=?", id) { add(listOf("genre", it.string("genre"))) }
        query("SELECT artist_id,name,position FROM album_artist WHERE album_id=?", id) { add(listOf("credit", it.string("artist_id"), it.string("name"), it.string("position"))) }
    }

    private fun Db.Session.ofArtist(id: String): Set<List<String?>> = HashSet<List<String?>>().apply {
        query("""SELECT ta.track_id,ta.role,ta.name,ta.position,t.album_id,t.parent_dir
            FROM track_artist ta JOIN track t ON t.id=ta.track_id WHERE ta.artist_id=? AND ta.role IN ('artist','albumartist')""", id) {
            add(listOf(it.string("track_id"), it.string("role"), it.string("name"), it.string("position"), it.string("album_id"), it.string("parent_dir")))
        }
        // Artist artwork can inherit any visible album's embedded image. A retagged image
        // source must invalidate that reference even when counts and memberships stay equal.
        query("""SELECT t.album_id,t.id,t.path,t.mtime,t.size,t.updated
            FROM album_artist aa JOIN track t ON t.album_id=aa.album_id WHERE aa.artist_id=? AND t.has_embedded_art=1""", id) {
            add(listOf("embedded", it.string("album_id"), it.string("id"), it.string("path"), it.string("mtime"), it.string("size"), it.string("updated")))
        }
    }
}
