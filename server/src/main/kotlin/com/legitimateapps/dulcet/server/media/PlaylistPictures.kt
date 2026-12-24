package com.legitimateapps.dulcet.server.media

import com.legitimateapps.dulcet.server.auth.AccountAccess
import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.v1.hash
import com.legitimateapps.dulcet.server.v1.json

/** What a playlist's picture is put together from ([Artwork]). */
internal class PlaylistPictures(private val db: Db, private val access: AccountAccess, private val own: SongPictures) {
    /**
     * The covers of its first four albums that have one, as cover art ids in the order of its songs: the same ones the
     * apps show on the playlist's own page. A song that [userId] may not hear lends it none.
     *
     * Asked for every playlist of a list, so it reads the songs in their order and only as far as the fourth album.
     */
    fun covers(playlistId: String, userId: String): List<String> =
        firstFour("SELECT pt.position AS place,pt.track_id AS song FROM playlist_track pt WHERE pt.playlist_id=?", playlistId, access.catalogPredicate(userId, "track", "t"))

    /** The same of [songs] that are no playlist yet, and that whoever asks may hear. */
    fun covers(songs: List<String>): List<String> = firstFour("SELECT key AS place,value AS song FROM json_each(?)", json(songs).toString(), "1")

    private fun firstFour(list: String, of: String, mayHear: String): List<String> {
        val own = own.albums()
        return db.read {
            val albums = HashSet<String>()
            val covers = ArrayList<String>()
            var place = -1
            do {
                val songs = query("""SELECT l.place, t.id, t.album_id, t.has_embedded_art, al.folder_art IS NOT NULL AS in_folder, al.art_track_id
                    FROM ($list) l JOIN track t ON t.id = l.song JOIN album al ON al.id = t.album_id
                    WHERE l.place > ? AND (al.folder_art IS NOT NULL OR al.art_track_id IS NOT NULL) AND $mayHear
                    ORDER BY l.place LIMIT $AT_ONCE""", of, place) {
                    val song = it.string("id")
                    val album = it.string("album_id")
                    val cover = songCoverArt(song, album, it.bool("has_embedded_art"), own)
                    // With the song whose file it is in.
                    Shown(it.int("place"), album, cover, if (cover == "mf-$song") song else if (it.bool("in_folder")) null else it.string("art_track_id"))
                }
                for (song in songs) if (covers.size < MOST && albums.add(song.album) && (song.file == null || !hasNone(song.file))) covers += song.cover
                place = songs.lastOrNull()?.place ?: break
            } while (covers.size < MOST && songs.size == AT_ONCE)
            covers
        }
    }

    private class Shown(val place: Int, val album: String, val cover: String, val file: String?)

    /** Its file was said to hold a picture, and gave none when it was read ahead. */
    private fun Db.Session.hasNone(song: String): Boolean =
        long("SELECT EXISTS(SELECT 1 FROM track t JOIN track_file_identity_v2 i ON i.path=t.path JOIN api_artwork_none n ON n.key='embedded|'||i.identity WHERE t.id=?)", song) > 0

    fun coverArt(playlistId: String, userId: String): String = playlistCoverArt(playlistId, covers(playlistId, userId))

    private companion object {
        const val MOST = 4
        const val AT_ONCE = 100
    }
}

/** A playlist's `coverArt` id. Clients keep the picture of an id for good, so the id changes with the [covers]. */
internal fun playlistCoverArt(playlistId: String, covers: List<String>): String =
    "pl-$playlistId" + if (covers.isEmpty()) "" else "_" + hash(covers.joinToString("\n")).take(10)
