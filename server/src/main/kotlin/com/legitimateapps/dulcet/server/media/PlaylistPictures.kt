package com.legitimateapps.dulcet.server.media

import com.legitimateapps.dulcet.server.auth.AccountAccess
import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.v1.hash

/** What a playlist's picture is put together from ([Artwork]). */
internal class PlaylistPictures(private val db: Db, private val access: AccountAccess, private val own: SongPictures) {
    /**
     * The covers of its first four albums that have one, as cover art ids in the order of its songs: the same ones the
     * apps show on the playlist's own page. A song that [userId] may not hear lends it none.
     */
    fun covers(playlistId: String, userId: String): List<String> {
        val own = own.albums()
        return db.read {
            query("""SELECT t.id, t.album_id, t.has_embedded_art, al.folder_art IS NOT NULL AS in_folder, al.art_track_id, MIN(pt.position) AS place
                FROM playlist_track pt JOIN track t ON t.id = pt.track_id JOIN album al ON al.id = t.album_id
                WHERE pt.playlist_id = ? AND (al.folder_art IS NOT NULL OR al.art_track_id IS NOT NULL) AND ${access.catalogPredicate(userId, "track", "t")}
                GROUP BY t.album_id ORDER BY place""", playlistId) {
                val song = it.string("id")
                val cover = songCoverArt(song, it.string("album_id"), it.bool("has_embedded_art"), own)
                // With the song whose file it is in.
                cover to if (cover == "mf-$song") song else if (it.bool("in_folder")) null else it.string("art_track_id")
            }.asSequence().filter { (_, song) -> song == null || !hasNone(song) }.map { it.first }.take(4).toList()
        }
    }

    /** Its file was said to hold a picture, and gave none when it was read ahead. */
    private fun Db.Session.hasNone(song: String): Boolean =
        long("SELECT EXISTS(SELECT 1 FROM track t JOIN track_file_identity_v2 i ON i.path=t.path JOIN api_artwork_none n ON n.key='embedded|'||i.identity WHERE t.id=?)", song) > 0

    fun coverArt(playlistId: String, userId: String): String = playlistCoverArt(playlistId, covers(playlistId, userId))
}

/** A playlist's `coverArt` id. Clients keep the picture of an id for good, so the id changes with the [covers]. */
internal fun playlistCoverArt(playlistId: String, covers: List<String>): String =
    "pl-$playlistId" + if (covers.isEmpty()) "" else "_" + hash(covers.joinToString("\n")).take(10)
