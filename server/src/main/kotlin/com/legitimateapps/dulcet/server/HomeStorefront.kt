package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.api.TopSongs
import com.legitimateapps.dulcet.server.discover.FirstReleases
import com.legitimateapps.dulcet.server.discover.SongOrder
import com.legitimateapps.dulcet.server.discover.SongTitles
import java.time.Instant
import java.time.LocalDate
import java.time.MonthDay
import java.time.ZoneId

/**
 * The version 2 shelves of `dulcetHome`: what is new, well known or in season on the server, and
 * ways from the caller's own music into the rest of it. They rank on worldwide listeners
 * ([com.legitimateapps.dulcet.server.discover.SongPopularity]) and on the caller's own plays, stars
 * and library; another account's listening is never read. Nothing here waits on the network.
 */
class HomeStorefront(private val ctx: ServerContext, private val zone: ZoneId = ZoneId.systemDefault()) {
    companion object {
        const val NEW_RELEASE_DAYS = 120L
        /** Below this an album is a single or an EP, whose median is its one hit: those are left out where albums are ranked by popularity. */
        const val FULL_ALBUM_SONGS = 7
        const val SEEDS = 3
        const val MIN_SIMILAR = 4
        /** An artist among the first this many of one "Because You Play" shelf is not repeated on the next. */
        const val SEED_SPREAD = 20
        /** How many of the caller's most played artists are tried for the three shelves. */
        const val SEED_CANDIDATES = 24
        /** A shelf with a daily turn draws on this many of the best that qualify, and opens with [TURN_LEAD] of the [TURN_LEAD_POOL] most popular. */
        const val TURN_POOL = 60
        const val TURN_LEAD = 5
        const val TURN_LEAD_POOL = 20
        /** Songs of one artist among Top Songs. */
        const val PER_ARTIST = 2
        private val seasonStart = MonthDay.of(11, 15)
        fun inSeason(today: LocalDate) = MonthDay.from(today) >= seasonStart
        private val becauseIds = List(SEEDS) { "because${it + 1}" }
    }

    private val between = Regex("\\b(intro|outro|interlude|skit|prelude)\\b")
    private class Album(val id: String, val artistId: String, val title: String)

    /** Null when [id] is not one of these shelves. */
    fun shelf(user: String, id: String, limit: Int, now: Long): HomeRecommendations.Shelf? {
        require(limit in 1..50)
        val today = LocalDate.ofInstant(Instant.ofEpochMilli(now), zone)
        fun of(title: String, reason: String, type: String, ids: List<String>) = HomeRecommendations.Shelf(id, title, reason, type, ids)
        return when (id) {
            "newReleases" -> of("New Releases", "Albums released in the last four months", "album", newReleases(user, today, limit))
            "newSongs" -> of("Best New Songs", "The most popular song from each new release", "track", newSongs(user, today, limit))
            "essentials" -> of("Essentials You Haven't Played", "Well-known albums you have not played or added", "album", essentials(user, today, limit))
            "topSongs" -> of("Top Songs", "The most popular songs on your server", "track", topSongs(user, today, limit))
            "christmas" -> of("Christmas", "Christmas and holiday albums", "album", if (inSeason(today)) christmas(user, limit) else emptyList())
            "hiRes" -> of("Hi-Res Lossless", "Albums above CD quality: 24-bit, over 48 kHz", "album", hiRes(user, today, limit))
            "hearTheRest" -> of("Hear the Rest", "Albums you have some songs from", "album", hearTheRest(user, limit))
            in becauseIds -> becauseYouPlay(user).getOrNull(becauseIds.indexOf(id)).let { found ->
                HomeRecommendations.Shelf(
                    id, found?.let { "Because You Play ${it.first.name}" } ?: "Because You Play",
                    "Albums by artists similar to one you play often", "album", found?.second.orEmpty().take(limit), found?.first,
                )
            }
            else -> null
        }
    }

    private fun tracksVisible(user: String) = ctx.access.catalogPredicate(user, "track", "t")
    private fun albumsVisible(user: String) = ctx.access.catalogPredicate(user, "album", "al")
    private fun albumSongCount(user: String) = if (ctx.access.isUnrestricted(user)) "al.song_count" else "(SELECT COUNT(*) FROM track t WHERE t.album_id=al.id AND ${tracksVisible(user)})"

    /**
     * Albums dated in full within the window, newest first. The date is the edition's, so an album that
     * first came out over a year before it is a reissue and left out; one not known to be is kept.
     */
    private fun newReleases(user: String, today: LocalDate, limit: Int = Int.MAX_VALUE): List<String> = ctx.db.read {
        query(
            """SELECT n.album_id AS id,n.released,f.released AS first FROM (SELECT t.album_id,MAX(t.release_date) AS released FROM track t
                WHERE t.release_date>=? AND t.release_date<=? AND length(t.release_date)=10 AND ${tracksVisible(user)} GROUP BY t.album_id) n
                JOIN album al ON al.id=n.album_id LEFT JOIN album_popularity p ON p.album_id=al.id
                LEFT JOIN album_first_release f ON f.mbz_album_id=lower(al.mbz_album_id)
                ORDER BY n.released DESC,COALESCE(p.listeners,0) DESC,al.sort_name COLLATE NOCASE,al.id""",
            today.minusDays(NEW_RELEASE_DAYS).toString(), today.toString(),
        ) { Triple(it.string("id"), fullDate(it.string("released")), it.stringOrNull("first")) }
    }.filter { (_, released, first) -> released != null && first?.let(FirstReleases::lastDay)?.plusYears(1)?.isBefore(released) != true }.take(limit).map { it.first }

    private fun newSongs(user: String, today: LocalDate, limit: Int): List<String> {
        val albums = newReleases(user, today)
        if (albums.isEmpty()) return emptyList()
        class Song(val id: String, val albumId: String, val work: Pair<String, String>, val listeners: Long, val whole: Boolean)
        // The album artist's own songs go before a guest's, which can be far better known for other music.
        val songs = ctx.db.read {
            query(
                """SELECT t.id,t.album_id,t.artist_id,t.title,t.duration,COALESCE(p.listeners,0) AS listeners FROM track t LEFT JOIN track_popularity p ON p.track_id=t.id
                    WHERE t.album_id IN (${albums.joinToString(",") { "?" }}) AND ${tracksVisible(user)}
                    ORDER BY t.artist_id<>t.album_artist_id,COALESCE(p.listeners,0) DESC,COALESCE(t.disc_no,1),COALESCE(t.track_no,9999),t.path""", *albums.toTypedArray(),
            ) {
                val title = it.string("title")
                Song(it.string("id"), it.string("album_id"), it.string("artist_id") to SongTitles.work(title), it.long("listeners"), it.double("duration") >= TopSongs.SHORT_SECONDS && !between.containsMatchIn(fold(title)))
            }
        }.groupBy { it.albumId }.mapValues { (_, own) ->
            // A record nobody has figures for yet is in track order, and its first track is often an intro.
            if (own.any { it.listeners > 0 }) own else own.filter { it.whole }.ifEmpty { own }
        }
        // A song also held on a record from over a year ago is not new: the album reissued, or its single's remixes.
        val artists = songs.values.flatten().map { it.work.first }.distinct()
        val old = ctx.db.read {
            query(
                "SELECT t.artist_id,t.title FROM track t WHERE t.artist_id IN (${artists.joinToString(",") { "?" }}) AND t.release_date<? AND ${tracksVisible(user)}",
                *artists.toTypedArray(), today.minusYears(1).toString(),
            ) { it.string("artist_id") to SongTitles.work(it.string("title")) }.toHashSet()
        }
        // A single and the album it came from would otherwise give the same song twice.
        val used = HashSet<Pair<String, String>>()
        return albums.mapNotNull { album ->
            val own = songs[album].orEmpty().filter { it.work !in used }
            (own.firstOrNull { it.work !in old } ?: own.firstOrNull())?.also { used.add(it.work) }
        }.sortedWith(compareBy<Song> { it.work in old }.thenByDescending { it.listeners }).take(limit).map { it.id }
    }

    /** Every full album by a named artist that anyone listens to, most popular first; Christmas records have their own shelf. */
    private fun popularAlbums(user: String, from: String = "album al"): List<Album> = ctx.db.read {
        query(
            """SELECT al.id,al.artist_id,al.name FROM $from JOIN album_popularity p ON p.album_id=al.id
                WHERE p.listeners>0 AND ${albumSongCount(user)}>=$FULL_ALBUM_SONGS AND al.album_artist<>? AND al.compilation=0 AND ${albumsVisible(user)}
                ORDER BY p.listeners DESC,al.id""", VARIOUS_ARTISTS,
        ) { Album(it.string("id"), it.string("artist_id"), it.string("name")) }
    }.let { albums -> val seasonal = seasonalAlbums(); albums.filter { it.id !in seasonal } }

    /**
     * A test for "the caller already knows this album": they played, starred, rated or added it or
     * any of its songs, or did so with another edition of the same title by the same artist.
     */
    private fun known(user: String): (Album) -> Boolean {
        val touched = "user_id=? AND (play_count>0 OR starred IS NOT NULL OR rating>0)"
        val mine = ctx.db.read {
            query(
                """SELECT al.id,al.artist_id,al.name FROM album al WHERE al.id IN (
                    SELECT item_id FROM annotation WHERE item_type='album' AND $touched
                    UNION SELECT item_id FROM library_item WHERE item_type='album' AND user_id=?
                    UNION SELECT t.album_id FROM annotation a JOIN track t ON t.id=a.item_id WHERE a.item_type='song' AND a.$touched
                    UNION SELECT t.album_id FROM library_item l JOIN track t ON t.id=l.item_id WHERE l.item_type='song' AND l.user_id=?)""",
                user, user, user, user,
            ) { Album(it.string("id"), it.string("artist_id"), it.string("name")) }
        }
        val ids = mine.mapTo(HashSet()) { it.id }
        val editions = mine.mapTo(HashSet()) { it.artistId to SongTitles.work(it.title) }
        return { it.id in ids || (it.artistId to SongTitles.work(it.title)) in editions }
    }

    private fun essentials(user: String, today: LocalDate, limit: Int): List<String> {
        val known = known(user)
        return turn(popularAlbums(user).filterNot(known), today, limit)
    }

    /**
     * [albums] (most popular first) as today's selection, one per artist: the same all day and
     * different tomorrow, so a shelf of favourites is not the same row until something is played.
     */
    private fun turn(albums: List<Album>, today: LocalDate, limit: Int): List<String> {
        val pool = albums.distinctBy { it.artistId }.take(TURN_POOL).map { it.id }
        val turn = DailyTurn(today).order(pool, { it })
        val best = pool.take(TURN_LEAD_POOL).toSet()
        val lead = turn.filter { it in best }.take(TURN_LEAD)
        return (lead + (turn - lead.toSet())).take(limit)
    }

    private fun topSongs(user: String, today: LocalDate, limit: Int): List<String> =
        // One order or the other for the whole shelf: while the ranks come in, artist by artist, it would change all the time.
        if (ctx.artistPopularity.rankedThroughout()) bestKnown(user, today, limit) else mostListened(user, limit)

    /**
     * What most people know, across genres: by Deezer's rank, which compares songs of different artists. ListenBrainz's
     * listeners prefer rock. A list of what is played now is full of new songs and, in December, of Christmas songs. So
     * those said to be Christmas songs are left out, and one that may be, or came out within the last year, stands at
     * most [SongOrder.LIFT] places above its place by listeners, as within an artist. An artist Deezer doesn't know has
     * only that place.
     */
    private fun bestKnown(user: String, today: LocalDate, limit: Int): List<String> {
        class Song(val id: String, val artistId: String, val title: String, val albumId: String, val released: String?, val listed: Boolean, val credits: Set<String>, val figure: Long)
        class Entry(val copies: List<Song>, val place: Int)
        val seasonal = seasonalAlbums()
        fun chosen(rows: Int): List<String> {
            fun by(table: String, figure: String) = ctx.db.read {
                query(
                    """SELECT t.id,t.artist_id,t.title,t.album_id,COALESCE(t.release_date,t.year) AS released,p.$figure AS figure,
                        (SELECT group_concat(x.artist_id,' ') FROM track_artist x WHERE x.track_id=t.id AND x.role='artist') AS credits
                        FROM (SELECT track_id,$figure FROM $table ORDER BY $figure DESC,track_id LIMIT ?) p JOIN track t ON t.id=p.track_id WHERE ${tracksVisible(user)} ORDER BY p.$figure DESC,t.id""", rows,
                ) {
                    Song(it.string("id"), it.string("artist_id"), it.string("title"), it.string("album_id"), it.stringOrNull("released"), ctx.artistPopularity.isListed(it.string("artist_id")),
                        it.stringOrNull("credits").orEmpty().split(' ').toSet() + it.string("artist_id"), it.long("figure"))
                }
            }.groupBy { it.artistId to SongTitles.work(it.title) }
            fun festive(copies: List<Song>) = copies.any { it.albumId in seasonal || SeasonalAlbums.isChristmasSong(it.title) }
            val ranked = by("track_rank", "rank").filterValues { !festive(it) }
            val heard = by("track_popularity", "listeners")
            val heardAt = heard.keys.withIndex().associate { it.value to it.index }
            val entries = ranked.entries.mapIndexedNotNull { place, (song, copies) ->
                val heldBack = copies.any { SongOrder.season.containsMatchIn(it.title) } || SongOrder.isNew(copies.map { it.released }, today)
                if (heldBack) heardAt[song]?.let { Entry(copies, maxOf(place, it - SongOrder.LIFT)) } else Entry(copies, place)
            } + heard.values.mapIndexedNotNull { place, copies -> if (copies.first().listed || festive(copies)) null else Entry(copies, place) }
            val perArtist = HashMap<String, Int>()
            val taken = HashMap<String, MutableList<Song>>()
            return entries.sortedBy { it.place }.asSequence()
                .filter { entry ->
                    // Two artists' one song may be held under either's name. Another song of that title has other artists and another rank.
                    val song = entry.copies.first()
                    val same = taken.getOrPut(SongTitles.work(song.title)) { ArrayList() }
                    val new = same.none { other -> other.credits.any(song.credits::contains) || other.listed && song.listed && other.figure == song.figure } &&
                        song.credits.all { (perArtist[it] ?: 0) < PER_ARTIST }
                    if (new) { same.add(song); song.credits.forEach { perArtist.merge(it, 1, Int::plus) } }
                    new
                }.take(limit)
                .map { entry -> bestCopy(entry.copies.filter { SongTitles.sameVersion(it.title, entry.copies.first().title) }.map { it.id }) }.toList()
        }
        // Enough rows of each list for 50 songs in an ordinary library; all of them when the caller may see too few of those.
        return chosen(500).takeIf { it.size == limit } ?: chosen(-1)
    }

    private fun mostListened(user: String, limit: Int): List<String> {
        class Song(val id: String, val artistId: String, val title: String)
        // Enough rows for any shelf size in an ordinary library; all of them when the caller may see too few of those.
        fun ranked(rows: Int): List<String> {
            val songs = ctx.db.read {
                query(
                    """SELECT t.id,t.artist_id,t.title FROM (SELECT track_id,listeners FROM track_popularity ORDER BY listeners DESC,track_id LIMIT ?) p
                        JOIN track t ON t.id=p.track_id WHERE ${tracksVisible(user)} ORDER BY p.listeners DESC,t.id""", rows,
                ) { Song(it.string("id"), it.string("artist_id"), it.string("title")) }
            }
            val perArtist = HashMap<String, Int>()
            return songs.groupBy { it.artistId to SongTitles.work(it.title) }.values.asSequence()
                .filter { perArtist.merge(it.first().artistId, 1, Int::plus)!! <= PER_ARTIST }.take(limit)
                .map { copies -> bestCopy(copies.filter { SongTitles.sameVersion(it.title, copies.first().title) }.map { it.id }) }.toList()
        }
        return ranked(1500).takeIf { it.size == limit } ?: ranked(-1)
    }

    /** Of one song's copies, the one on the artist's own full album, earliest first, before a collection, an EP or a single. */
    private fun bestCopy(copies: List<String>): String = copies.singleOrNull() ?: ctx.db.read {
        string(
            """SELECT t.id FROM track t JOIN album al ON al.id=t.album_id WHERE t.id IN (${copies.joinToString(",") { "?" }})
                ORDER BY al.compilation,t.album_artist_id<>t.artist_id,al.song_count<$FULL_ALBUM_SONGS,COALESCE(t.year,9999),COALESCE(t.release_date,'9'),t.id LIMIT 1""", *copies.toTypedArray(),
        )!!
    }

    // Titles change only with a scan, so which albums are seasonal is worked out once per scan for
    // the whole catalog; visibility is applied to every answer.
    @Volatile private var seasonal: Pair<String?, Set<String>>? = null

    fun prepare() { seasonalAlbums() }

    private fun seasonalAlbums(): Set<String> {
        val scan = ctx.db.read { string("SELECT value FROM meta WHERE key='last_scan'") }
        seasonal?.takeIf { it.first == scan }?.let { return it.second }
        class Row(val id: String, val title: String, val artist: String)
        val (albums, songs, genres) = ctx.db.read {
            Triple(
                query("SELECT id,name,album_artist FROM album") { Row(it.string("id"), it.string("name"), it.string("album_artist")) },
                query("SELECT album_id,title FROM track") { it.string("album_id") to it.string("title") }.groupBy({ it.first }, { it.second }),
                query("SELECT DISTINCT t.album_id,g.genre FROM track_genre g JOIN track t ON t.id=g.track_id") { it.string("album_id") to it.string("genre") }.groupBy({ it.first }, { it.second }),
            )
        }
        return albums.filter { SeasonalAlbums.isSeasonal(it.title, it.artist, genres[it.id].orEmpty(), songs[it.id].orEmpty()) }.mapTo(HashSet()) { it.id }
            .also { seasonal = scan to it }
    }

    private fun christmas(user: String, limit: Int): List<String> {
        val seasonal = seasonalAlbums()
        // Two editions of one record are one entry, the better known.
        return ctx.db.read {
            query("SELECT al.id,al.artist_id,al.name FROM album al LEFT JOIN album_popularity p ON p.album_id=al.id WHERE ${albumsVisible(user)} ORDER BY COALESCE(p.listeners,0) DESC,al.sort_name COLLATE NOCASE,al.id") { Album(it.string("id"), it.string("artist_id"), it.string("name")) }
        }.filter { it.id in seasonal }.distinctBy { it.artistId to SongTitles.work(it.title) }.take(limit).map { it.id }
    }

    /** More than half the album's songs, so one high-resolution bonus track does not qualify a record. */
    private fun hiRes(user: String, today: LocalDate, limit: Int): List<String> = turn(popularAlbums(
        user,
        "album al JOIN (SELECT t.album_id,COUNT(*) AS songs FROM track t WHERE t.bit_depth>=24 AND t.sample_rate>48000 AND ${tracksVisible(user)} GROUP BY t.album_id) h ON h.album_id=al.id AND h.songs*2>${albumSongCount(user)}",
    ), today, limit)

    /** Adding an album adds the whole of it, so only albums known by their songs can be part-owned. */
    private fun hearTheRest(user: String, limit: Int): List<String> = ctx.db.read {
        query(
            """SELECT m.album_id AS id FROM (SELECT t.album_id,COUNT(*) AS held,MAX(MAX(l.added,COALESCE(a.played,0))) AS at FROM library_item l JOIN track t ON t.id=l.item_id
                LEFT JOIN annotation a ON a.user_id=l.user_id AND a.item_type='song' AND a.item_id=t.id
                WHERE l.user_id=? AND l.item_type='song' AND ${tracksVisible(user)} GROUP BY t.album_id) m
                LEFT JOIN annotation aa ON aa.user_id=? AND aa.item_type='album' AND aa.item_id=m.album_id
                WHERE m.held<(SELECT COUNT(*) FROM track t WHERE t.album_id=m.album_id AND ${tracksVisible(user)})
                AND NOT EXISTS(SELECT 1 FROM library_item l WHERE l.user_id=? AND l.item_type='album' AND l.item_id=m.album_id)
                ORDER BY MAX(m.at,COALESCE(aa.played,0)) DESC,m.album_id LIMIT ?""",
            user, user, user, limit,
        ) { it.string("id") }
    }

    /**
     * Up to three of the caller's most played artists, each with one album from every similar artist
     * held here, most similar first. An artist with fewer than [MIN_SIMILAR] is passed over for the
     * next, so the shelves are the best three rather than the first three with gaps. Each album is the
     * artist's most popular that the caller does not know; an artist they know all of is left out.
     */
    private fun becauseYouPlay(user: String): List<Pair<HomeRecommendations.Seed, List<String>>> {
        class Seed(val id: String, val name: String, val mbid: String)
        val seeds = ctx.db.read {
            query(
                """SELECT ar.id,ar.name,lower(ar.mbz_artist_id) AS mbid FROM annotation a JOIN track t ON t.id=a.item_id JOIN artist ar ON ar.id=t.artist_id
                    WHERE a.user_id=? AND a.item_type='song' AND a.play_count>0 AND COALESCE(ar.mbz_artist_id,'')<>'' AND ${tracksVisible(user)}
                    GROUP BY ar.id ORDER BY SUM(a.play_count) DESC,MAX(COALESCE(a.played,0)) DESC,ar.id LIMIT $SEED_CANDIDATES""", user,
            ) { Seed(it.string("id"), it.string("name"), it.string("mbid")) }
        }
        if (seeds.isEmpty()) return emptyList()
        val held = ctx.db.read { query("SELECT id,lower(mbz_artist_id) AS mbid FROM artist WHERE COALESCE(mbz_artist_id,'')<>''") { it.string("mbid") to it.string("id") } }.groupBy({ it.first }, { it.second })
        val known = known(user)
        val albumOf = popularAlbums(user).filterNot(known).distinctBy { it.artistId }.associate { it.artistId to it.id }
        val shown = HashSet<String>()
        return buildList {
            for (seed in seeds) {
                if (size == SEEDS) break
                val similar = ctx.similarArtists.cached(seed.mbid).orEmpty().flatMap { held[it].orEmpty() }.distinct()
                    .filter { it != seed.id && it !in shown && it in albumOf }
                if (similar.size < MIN_SIMILAR) continue
                shown += similar.take(SEED_SPREAD)
                add(HomeRecommendations.Seed(seed.id, seed.name) to similar.map { albumOf.getValue(it) })
            }
        }
    }
}
