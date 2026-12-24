package com.legitimateapps.dulcet.server.media

import com.legitimateapps.dulcet.server.db.Db

/** Its album's, so that a list needs one picture for all songs of an album and not one from every song file; its own only in an album of [own]. */
internal fun songCoverArt(song: String, album: String, embedded: Boolean, own: Set<String>): String = if (embedded && album in own) "mf-$song" else "al-$album"

/**
 * The albums whose songs hold different pictures, such as a collection of singles. Only there does a song
 * have a cover of its own; everywhere else it shows its album's. Known from the pictures read so far
 * ([com.legitimateapps.dulcet.server.v1.CoversAhead]), and until a second one differs an album counts as having one.
 */
internal class SongPictures(private val db: Db) {
    @Volatile private var albums: Set<String>? = null

    fun albums(): Set<String> = albums ?: refresh()

    fun refresh(): Set<String> = db.read {
        query("""SELECT t.album_id FROM track t JOIN track_file_identity_v2 i ON i.path=t.path JOIN api_artwork_source s ON s.key='embedded|'||i.identity
            WHERE t.has_embedded_art=1 GROUP BY t.album_id HAVING COUNT(DISTINCT s.artwork_id)>1""") { it.string("album_id") }.toSet()
    }.also { albums = it }
}
