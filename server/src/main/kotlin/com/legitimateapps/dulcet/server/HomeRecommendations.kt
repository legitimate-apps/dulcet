package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.discover.SongTitles
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.sqrt

/** Bounded, explainable recommendations over this user's imported and live annotations. */
class HomeRecommendations(private val ctx: ServerContext) {
    data class Shelf(val id: String, val title: String, val reason: String, val type: String, val ids: List<String>, val seed: Seed? = null)
    /** The artist a shelf is built from. */
    data class Seed(val id: String, val name: String)

    private class Song(val id: String, val title: String, val artistId: String, val album: String, val albumArtistId: String)
    private class Candidate(val id: String, val affinity: Long)
    private companion object {
        const val MAX_ITEMS = 50
        const val SONGS_PER_ALBUM = 2
        const val DETAIL_ROWS = 100
    }

    private val storefront = HomeStorefront(ctx)

    /** Works out ahead of a request what changes only with a scan; called after one commits and at startup. */
    fun prepare() = storefront.prepare()

    /** One shelf by id, of either version; null when the id is unknown. */
    fun shelf(user: String, id: String, limit: Int = 20, now: Long = System.currentTimeMillis()): Shelf? =
        storefront.shelf(user, id, limit, now) ?: shelves(user, limit, now, only = id).firstOrNull()

    internal fun recentPlaylists(user: String, limit: Int = -1): Map<String, Long> = ctx.db.read {
        val visible = ctx.access.catalogPredicate(user, "track", "t")
        query("""SELECT p.id, MAX(h.played) AS last_played FROM (
            SELECT json_extract(payload,'$.context.id') AS playlist_id,started_at AS played FROM api_play
            WHERE user_id=? AND payload IS NOT NULL AND json_extract(payload,'$.context.type')='playlist'
            UNION ALL SELECT item_id,played FROM annotation WHERE user_id=? AND item_type='playlist' AND played>0
            ) h JOIN playlist p ON p.id=h.playlist_id
            WHERE ${ctx.access.playlists.readable(user,"p")}
            AND EXISTS (SELECT 1 FROM playlist_track pt JOIN track t ON t.id=pt.track_id WHERE pt.playlist_id=p.id AND $visible)
            GROUP BY p.id ORDER BY last_played DESC,p.id LIMIT ?""", user,user,limit) { it.string("id") to it.long("last_played") }.toMap()
    }

    fun shelves(user: String, limit: Int = 20, now: Long = System.currentTimeMillis(), only: String? = null): List<Shelf> {
        require(limit in 1..MAX_ITEMS)
        val turn = DailyTurn(LocalDate.ofInstant(Instant.ofEpochMilli(now), ZoneId.systemDefault()))
        val visible = ctx.access.catalogPredicate(user, "track", "t")
        // Starts from what this person has played, starred or rated, a few hundred rows, and never
        // from the library: that read every song on each shelf, 100-250 ms warm and seconds cold.
        // MAX avoids counting the same scrobble both on its album and its songs. Imported song-only
        // history still contributes, including its original last-played timestamp.
        val albums = """SELECT al.id, al.created, al.sort_name,
            MAX(COALESCE(a.play_count,0), COALESCE(SUM(s.play_count),0)) AS plays,
            MAX(COALESCE(a.played,0), COALESCE(MAX(s.played),0)) AS played,
            MAX(COALESCE(a.rating,0), COALESCE(MAX(s.rating),0)) AS rating,
            MAX(COALESCE(a.starred,0), COALESCE(MAX(s.starred),0)) AS starred
            FROM (SELECT item_id AS id FROM annotation WHERE user_id=? AND item_type='album'
                UNION SELECT h.album_id FROM annotation n CROSS JOIN track h ON h.id=n.item_id WHERE n.user_id=? AND n.item_type='song') heard
            CROSS JOIN album al ON al.id=heard.id CROSS JOIN track t ON t.album_id=al.id
            LEFT JOIN annotation a ON a.user_id=? AND a.item_type='album' AND a.item_id=al.id
            LEFT JOIN annotation s ON s.user_id=? AND s.item_type='song' AND s.item_id=t.id
            WHERE $visible GROUP BY al.id"""
        fun albumIds(where: String, order: String, vararg args: Any?) = ctx.db.read {
            query("SELECT id FROM ($albums) WHERE $where ORDER BY $order, id LIMIT ?", user, user, user, user, *args, limit) { it.string("id") }
        }
        // A song's explicit rating wins over its album/artist. Zero means unrated, and a low
        // rating is a veto for new personal picks, even when old plays or inherited stars exist.
        val rating = "COALESCE(NULLIF(a.rating,0), NULLIF(aa.rating,0), NULLIF(ar.rating,0), 0)"
        val eligible = "$rating NOT IN (1,2)"
        val affinity = """(COALESCE(a.play_count,0) + CASE WHEN $rating>=4 THEN 4*($rating-3) ELSE 0 END +
            CASE WHEN a.starred IS NOT NULL OR aa.starred IS NOT NULL OR ar.starred IS NOT NULL THEN 20 ELSE 0 END)"""
        val signals = """LEFT JOIN annotation a ON a.user_id=a_user.id AND a.item_type='song' AND a.item_id=t.id
            LEFT JOIN annotation aa ON aa.user_id=a_user.id AND aa.item_type='album' AND aa.item_id=t.album_id
            LEFT JOIN annotation ar ON ar.user_id=a_user.id AND ar.item_type='artist' AND ar.item_id=t.artist_id"""
        // Bind the user once for every annotation join, including album/artist-only favourites.
        val trackSource = "track t JOIN user a_user ON a_user.id=? $signals"
        // The only songs that can carry any affinity: played, starred or rated, or on an album or
        // by an artist that is starred or rated. A play counts for the song alone.
        val likedSource = """(SELECT item_id AS id FROM annotation WHERE user_id=? AND item_type='song'
            UNION SELECT h.id FROM annotation n CROSS JOIN track h ON h.album_id=n.item_id
                WHERE n.user_id=? AND n.item_type='album' AND (n.starred IS NOT NULL OR n.rating>0)
            UNION SELECT h.id FROM annotation n CROSS JOIN track h ON h.artist_id=n.item_id
                WHERE n.user_id=? AND n.item_type='artist' AND (n.starred IS NOT NULL OR n.rating>0)) liked_id
            CROSS JOIN track t ON t.id=liked_id.id JOIN user a_user ON a_user.id=? $signals"""
        val likedUser = arrayOf<Any?>(user, user, user, user)
        // Today's turn through every song that qualifies. Places are worked out for the largest shelf, so a
        // longer answer starts with the shorter one.
        fun tracks(where: String, vararg args: Any?, liked: Boolean = false, weight: (Candidate) -> Double = { 1.0 }): List<String> {
            val source = if (liked) likedSource else trackSource
            val users = if (liked) likedUser else arrayOf<Any?>(user)
            val pool = ctx.db.read {
                query("SELECT t.id,$affinity FROM $source WHERE ($where) AND $eligible AND $visible", *users, *args) { Candidate(it.stringOrNull(1)!!, it.long(2)) }
            }
            // A genre can hold a third of the library, so titles are read only as far down the order as the shelf needs.
            val songs = turn.order(pool, Candidate::id, weight).asSequence().chunked(DETAIL_ROWS).flatMap { part ->
                val found = ctx.db.read {
                    query("SELECT id,title,artist_id,album,album_artist_id FROM track WHERE id IN (${part.joinToString(",") { "?" }})", *part.map { it.id }.toTypedArray()) {
                        Song(it.string("id"), it.string("title"), it.string("artist_id"), it.string("album"), it.string("album_artist_id"))
                    }
                }.associateBy { it.id }
                part.mapNotNull { found[it.id] }
            }
            return DailyTurn.spread(
                songs, MAX_ITEMS, SONGS_PER_ALBUM,
                group = { it.albumArtistId to SongTitles.work(it.album) }, same = { it.artistId to SongTitles.version(it.title) },
            ).take(limit).map { it.id }
        }
        val topArtist by lazy { ctx.db.read {
            string("SELECT t.artist_id FROM $likedSource WHERE $visible AND $eligible AND $affinity>0 GROUP BY t.artist_id ORDER BY SUM($affinity) DESC,t.artist_id LIMIT 1", *likedUser)
        } }
        val topGenre by lazy { ctx.db.read {
            // Finds the liked songs first: joined directly, SQLite starts from every genre tag and looks each song up.
            string("""WITH liked AS MATERIALIZED (SELECT t.id,$affinity AS affinity FROM $likedSource WHERE $visible AND $eligible AND $affinity>0)
                SELECT g.genre FROM liked l CROSS JOIN track_genre g ON g.track_id=l.id GROUP BY g.genre ORDER BY SUM(l.affinity) DESC,g.genre LIMIT 1""", *likedUser)
        } }
        return buildList {
            fun pick(id: String, title: String, reason: String, type: String, ids: () -> List<String>) {
                if (only == null || only == id) add(Shelf(id, title, reason, type, ids()))
            }
            pick("recent", "Recently Played", "Albums you played most recently", "album") { albumIds("played>0", "played DESC") }
            pick("recentPlaylists", "Recently Played Playlists", "Playlists named in your listening history", "playlist") {
                recentPlaylists(user, limit).keys.toList()
            }
            pick("frequent", "Heavy Rotation", "Albums with the most plays", "album") { albumIds("plays>0", "plays DESC, played DESC") }
            pick("newest", "New on Your Server", "Recently added to your server", "album") {
                ctx.db.read {
                    query("""SELECT al.id FROM album al WHERE EXISTS(SELECT 1 FROM track t WHERE t.album_id=al.id AND $visible)
                        ORDER BY al.created DESC, al.sort_name COLLATE NOCASE, al.id LIMIT ?""", limit) { it.string("id") }
                }
            }
            pick("rediscover", "Rediscover", "Loved, highly rated or played often; unheard for 30 days", "album") {
                albumIds("(starred>0 OR rating>=4 OR plays>=3) AND played<?", "played ASC, plays DESC", now-30L*86_400_000)
            }
            pick("dailyMix", "Daily Mix", "A daily rotation of your plays, stars and ratings", "track") { tracks("$affinity>0", liked = true) { sqrt(it.affinity.toDouble()) } }
            pick("favourites", "Favourites Mix", "Tracks you starred or rated four stars and above", "track") { tracks("a.starred IS NOT NULL OR aa.starred IS NOT NULL OR ar.starred IS NOT NULL OR $rating>=4", liked = true) }
            pick("artistStation", "From Your Artists", "More from an artist you play, star or rate", "track") {
                topArtist?.let { tracks("t.artist_id=?", it) } ?: emptyList()
            }
            pick("genreStation", "From Your Genres", "More from a genre you play, star or rate", "track") {
                topGenre?.let { tracks("t.id IN (SELECT track_id FROM track_genre WHERE genre=?)", it) } ?: emptyList()
            }
            pick("random", "Explore Your Server", "A selection from your server", "album") {
                class Album(val id: String, val artistId: String)
                val held = ctx.db.read { query("SELECT al.id,al.artist_id FROM album al WHERE ${ctx.access.catalogPredicate(user, "album", "al")}") { Album(it.string("id"), it.string("artist_id")) } }
                DailyTurn.spread(turn.order(held, Album::id).asSequence(), MAX_ITEMS, 1, { it.artistId }).take(limit).map { it.id }
            }
        }
    }
}
