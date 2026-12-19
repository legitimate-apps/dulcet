package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.RadioLibrary.Pick
import com.legitimateapps.dulcet.server.RadioLibrary.Song
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * The stations of `dulcetRadio`, made from the music on the server and the caller's own plays, stars,
 * ratings and library; another account's listening is never read, and nothing waits on the network.
 *
 * A station is an endless order of songs worked out again for every page: the session says which
 * order. The caller's listening is read as it stood when the session began ([Session.since]), or a
 * song heard on page one would leave the pool and move page two.
 */
class RadioStations(private val ctx: ServerContext, private val zone: ZoneId = ZoneId.systemDefault()) {
    class Tile(val id: String, val title: String, val kind: String, val coverArt: String? = null, val artistId: String? = null)
    class Section(val id: String, val title: String, val stations: List<Tile>)
    class Page(val id: String, val title: String, val session: String, val songs: List<String>)

    companion object {
        /** A personal station needs this many songs to be offered. */
        const val MIN_SONGS = 25
        const val MIN_DECADE = 100
        const val MIN_GENRE = 50
        const val SHELF = 20
        const val ALBUM_GAP = 20
        const val ARTIST_GAP = 8
        const val MAX_OFFSET = 100_000
        private const val OWN_ARTISTS = 10
        /** How many of the caller's artists bring similar ones into Your Station. */
        private const val SEEDS = 16
        /** With fewer similar artists than this, artists of the same genres join them. */
        private const val ENOUGH_SIMILAR = 15
        private const val UNHEARD_SONGS = 3000
        /** The phone's clock may run behind the server's, so a station's first play can be dated just before it. */
        private const val CLOCK_SLACK = 120_000L
        private const val FIGURES_AGE = 3_600_000L
        private val token = Regex("(.*)~([0-9a-z]{1,12})\\.([0-9a-z]{1,13})", RegexOption.DOT_MATCHES_ALL)
    }

    /** What the app's session string means. [similar] has a bit for each seed whose similar artists were known at the start. */
    private class Session(val random: String, val since: Long, val similar: Long?) {
        fun seed(station: String, part: Int): Long =
            MessageDigest.getInstance("SHA-256").digest("$random~$since $station $part".toByteArray()).take(8).fold(0L) { n, byte -> (n shl 8) or (byte.toLong() and 0xff) }
        fun text(similar: Long) = "$random~${since.toString(36)}.${similar.toString(36)}"
    }

    // ---- the library ---------------------------------------------------------------------------

    private class Held(val library: RadioLibrary, val catalog: String, val figures: String, val at: Long)
    private val held = object : LinkedHashMap<String, Held>(8, 0.75f, true) { override fun removeEldestEntry(eldest: Map.Entry<String, Held>) = size > 4 }

    /**
     * The songs of the folders [user] may read. Kept until a scan changes them; new popularity figures
     * and release dates, which arrive a few at a time for a while after startup, wait for an hour to pass.
     */
    private fun library(user: String): RadioLibrary {
        val visible = ctx.access.catalogPredicate(user, "track", "t")
        val (catalog, figures) = ctx.db.read {
            "${string("SELECT value FROM meta WHERE key='last_scan'")} ${long("SELECT COUNT(*) FROM track")}" to
                "${long("SELECT SUM(listeners) FROM track_popularity")} ${long("SELECT COUNT(compilation) FROM album_first_release")}"
        }
        synchronized(held) {
            held[visible]?.takeIf { it.catalog == catalog && (it.figures == figures || System.currentTimeMillis() - it.at < FIGURES_AGE) }?.let { return it.library }
            return RadioLibrary.read(ctx, visible).also { it.prepare(); held[visible] = Held(it, catalog, figures, System.currentTimeMillis()) }
        }
    }

    /** Reads the library ahead of the first request; called after a scan commits and at startup. */
    fun prepare() { ctx.users.all().firstOrNull { ctx.access.isUnrestricted(it.id) }?.let { library(it.id) } }

    // ---- the caller ----------------------------------------------------------------------------

    private inner class Listener(val library: RadioLibrary, user: String, since: Long) {
        /** How much the caller likes each song, from its plays and stars; only songs they know. */
        val liked = HashMap<Song, Double>()
        val heard = HashSet<Song>()
        val known = HashSet<Song>()
        val refused = HashSet<Song>()
        val startedAlbums = LinkedHashMap<String, Long>()
        val artists = HashMap<String, Double>()

        init {
            ctx.db.read {
                query("SELECT item_type,item_id,play_count,COALESCE(played,0) AS played,COALESCE(starred,0) AS starred,rating FROM annotation WHERE user_id=?", user) {
                    val id = it.string("item_id")
                    val played = it.long("played")
                    // The table holds a count and the last time, so a play since the session began is taken off the count.
                    val plays = it.int("play_count") - if (played > since) 1 else 0
                    val starred = it.long("starred").let { at -> at in 1..since }
                    val rating = it.int("rating")
                    val liking = (if (starred) 20 else 0) + (if (rating >= 4) 4 * (rating - 3) else 0)
                    when (it.string("item_type")) {
                        "song" -> library.songOf[id]?.let { song ->
                            if (plays > 0) heard.add(song)
                            if (plays > 0 || starred || rating > 0) known.add(song)
                            if (rating in 1..2) refused.add(song)
                            if (plays + liking > 0) liked.merge(song, plays.toDouble() + liking, Double::plus)
                            if (plays > 0) library.albumOf[id]?.let { album -> startedAlbums.merge(album, played, ::maxOf) }
                        }
                        "artist" -> if (id in library.artists) { if (liking > 0) artists.merge(id, liking.toDouble(), Double::plus); if (rating in 1..2) artists.merge(id, -1e9, Double::plus) }
                        "album" -> library.albumTracks[id]?.firstOrNull()?.let { if (liking > 0) artists.merge(it.song.artistId, liking.toDouble(), Double::plus) }
                        else -> Unit
                    }
                }
                query("SELECT item_type,item_id FROM library_item WHERE user_id=? AND added<=?", user, since) {
                    val id = it.string("item_id")
                    when (it.string("item_type")) {
                        "song" -> library.songOf[id]?.let { song -> known.add(song); liked.merge(song, 1.0, Double::plus) }
                        "album" -> library.albumTracks[id]?.let { own -> own.forEach { pick -> known.add(pick.song) }; own.firstOrNull()?.let { pick -> artists.merge(pick.song.artistId, 2.0, Double::plus) } }
                        "artist" -> if (id in library.artists) artists.merge(id, 2.0, Double::plus)
                        else -> Unit
                    }
                }
            }
            liked.forEach { (song, liking) -> if (song !in refused) artists.merge(song.artistId, liking, Double::plus) }
            artists.keys.retainAll { it in library.artists && artists.getValue(it) > 0 }
        }
        /** The caller's artists, strongest first. */
        val ranked: List<String> = artists.entries.sortedWith(compareByDescending<Map.Entry<String, Double>> { it.value }.thenBy { it.key }).map { it.key }
    }

    /** Held artists similar to [seed], each with how close it is, up to 1. [answered] is whether the stored answer may be used. */
    private fun similar(library: RadioLibrary, seed: RadioLibrary.Artist, answer: List<String>?): Map<String, Double> {
        val found = LinkedHashMap<String, Double>()
        if (answer != null) {
            val byMbid = library.artists.values.groupBy { it.mbid }
            // People who play one well-known act play every other, so an act of quite another kind counts for less.
            answer.asSequence().flatMap { byMbid[it].orEmpty() }.filter { it.id != seed.id }.forEachIndexed { place, artist ->
                found.putIfAbsent(artist.id, (0.15 + library.likeness(seed.id, artist.id)).coerceAtMost(1.0) / (1 + place / 12.0))
            }
        }
        if (found.size < ENOUGH_SIMILAR) {
            library.artists.values.asSequence().filter { it.id != seed.id && it.id !in found }.map { it.id to library.likeness(seed.id, it.id) }
                .filter { it.second > 0 }.sortedWith(compareByDescending<Pair<String, Double>> { it.second }.thenBy { it.first }).take(ENOUGH_SIMILAR + 5 - found.size)
                .forEach { (id, likeness) -> found[id] = likeness * likeness * if (answer == null) 1.0 else 0.5 }
        }
        return found
    }

    private fun answer(library: RadioLibrary, artistId: String): List<String>? = library.artists[artistId]?.mbid?.let(ctx.similarArtists::cached)

    // ---- orders --------------------------------------------------------------------------------

    /** One supply of songs a station draws from, with how often each should come up. */
    private class Lane(val picks: List<Pick>, val weight: (Pick) -> Double, val artistGap: Int, val albumGap: Int = ALBUM_GAP)

    /**
     * Shares the lane out between artists before songs, so a thousand songs by one artist are not a
     * thousand chances: an artist comes up by [artist] (its id, and the fame of the songs it has here),
     * and then one of its songs by how many people know it, more so the higher [hits].
     */
    private fun lane(picks: List<Pick>, hits: Double, christmas: Boolean, songs: (Song) -> Double = { 1.0 }, artist: (String, Double) -> Double): Lane {
        val weights = HashMap<Pick, Double>(picks.size * 2)
        val own = picks.filter { christmas || !it.song.christmas }.groupBy { it.song.artistId }
        for ((id, theirs) in own) {
            val share = artist(id, RadioLibrary.fame(theirs.map { it.song }))
            val each = theirs.map { (it.song.listeners + 20).pow(hits) * it.song.fit * songs(it.song) * if (it.song.christmas && theirs.size > 1) 0.3 else 1.0 }
            val total = each.sum()
            if (share > 0 && total > 0) theirs.forEachIndexed { i, pick -> weights[pick] = share * each[i] / total }
        }
        return Lane(weights.keys.toList(), weights::getValue, minOf(ARTIST_GAP, own.size / 2))
    }

    /**
     * The first [count] songs. [turn] names the lane to prefer at each place; a lane that has nothing
     * that fits is passed over, and the gaps give way only when no lane has. Every song plays once
     * before any plays again.
     */
    private fun play(session: Session, station: String, lanes: List<Lane>, count: Int, opening: Set<Pick> = emptySet(), turn: (Int) -> Int = { 0 }): List<String> {
        if (lanes.all { it.picks.isEmpty() }) return emptyList()
        val out = ArrayList<Pick>(count)
        val artistAt = HashMap<String, Int>()
        val albumAt = HashMap<String, Int>()
        var lap = 0
        while (out.size < count) {
            val order = DailyTurn(session.seed(station, lap))
            val left = lanes.map { lane -> order.order(lane.picks, { it.id }, lane.weight).toMutableList() }
            // A station opens on something its name promises.
            if (lap == 0) left[0].indexOfFirst { it in opening }.takeIf { it > 0 }?.let { left[0].add(0, left[0].removeAt(it)) }
            while (out.size < count && left.any { it.isNotEmpty() }) {
                val at = out.size
                val first = turn(at)
                val lanesNow = lanes.indices.sortedBy { if (it == first) -1 else it }
                fun since(map: Map<String, Int>, key: String) = map[key]?.let { at - it } ?: Int.MAX_VALUE
                fun artistSince(pick: Pick) = minOf(since(artistAt, pick.song.artistId), since(artistAt, pick.song.albumArtistId))
                fun find(fits: (Lane, Pick) -> Boolean): Pair<Int, Int>? {
                    for (i in lanesNow) left[i].indexOfFirst { fits(lanes[i], it) }.let { if (it >= 0) return i to it }
                    return null
                }
                val (from, index) = find { lane, pick -> artistSince(pick) > lane.artistGap && since(albumAt, pick.album) >= lane.albumGap }
                    ?: find { lane, pick -> artistSince(pick) > 1 && since(albumAt, pick.album) >= lane.albumGap }
                    ?: lanesNow.flatMap { i -> left[i].mapIndexed { n, pick -> Triple(i, n, pick) } }
                        .let { all -> all.filter { artistSince(it.third) > 1 }.ifEmpty { all } }.maxBy { since(albumAt, it.third.album) }.let { it.first to it.second }
                val pick = left[from].removeAt(index)
                out.add(pick)
                artistAt[pick.song.artistId] = at; artistAt[pick.song.albumArtistId] = at; albumAt[pick.album] = at
            }
            lap++
        }
        return out.map { it.id }
    }

    private fun best(picks: List<Pick>, many: Int) = picks.sortedWith(compareByDescending<Pick> { it.song.listeners * it.song.fit }.thenBy { it.id }).take(many).toSet()

    private inner class Station(val id: String, val title: String, val play: (Session, Int) -> Pair<List<String>, Long>)

    private fun christmas(since: Long) = HomeStorefront.inSeason(LocalDate.ofInstant(Instant.ofEpochMilli(since), zone))

    /** About one song in three by the artist, opening on one of its best known, the rest by similar ones. */
    private fun artistStation(library: RadioLibrary, artist: RadioLibrary.Artist) = Station("artist:${artist.id}", artist.name) { session, count ->
        val answer = answer(library, artist.id).takeIf { session.similar != 0L }
        val season = christmas(session.since)
        val mine = artist.songs.map { it.pick }
        val own = lane(mine, 0.6, season) { _, _ -> 1.0 }.let { Lane(it.picks, it.weight, 1, minOf(ALBUM_GAP, 2 * (it.picks.map(Pick::album).distinct().size - 1))) }
        val closeness = similar(library, artist, answer)
        val others = lane(closeness.keys.flatMap { id -> library.artists.getValue(id).songs.map { it.pick } }, 0.9, season) { id, fame -> closeness.getValue(id) * (fame + 100).pow(0.3) }
        val places = DailyTurn(session.seed(id(artist.id), -1)).let { order ->
            val taken = HashSet<Int>()
            var at = 0
            while (at < count) { taken.add(at); at += order.order(listOf(2, 3, 3, 4), { "$at $it" }).first() }
            taken
        }
        play(session, id(artist.id), listOf(own, others), count, best(own.picks, 5)) { if (it in places) 0 else 1 } to if (answer == null) 0L else 1L
    }
    private fun id(artistId: String) = "artist:$artistId"

    /** Near half what the caller plays and the songs beside it, the rest by artists similar to theirs. */
    private fun yourStation(library: RadioLibrary, user: String) = Station("you", "Your Station") { session, count ->
        val listener = Listener(library, user, session.since)
        val season = christmas(session.since)
        val seeds = listener.ranked.take(SEEDS)
        var known = 0L
        val closeness = HashMap<String, Double>()
        seeds.forEachIndexed { i, seed ->
            val answer = if (session.similar != null && session.similar shr i and 1L == 0L) null else answer(library, seed)
            if (answer != null) known = known or (1L shl i)
            similar(library, library.artists.getValue(seed), answer).forEach { (id, close) -> if (id !in listener.artists) closeness.merge(id, close * sqrt(listener.artists.getValue(seed)), Double::plus) }
        }
        fun picks(artists: Collection<String>) = artists.flatMap { id -> library.artists.getValue(id).songs }.filter { it !in listener.refused }.map { it.pick }
        val familiar = lane(picks(listener.ranked), 0.5, season, { 1 + 2 * sqrt(listener.liked[it] ?: 0.0) }) { id, _ -> sqrt(listener.artists.getValue(id)) }
        val others = lane(picks(closeness.keys), 0.9, season) { id, fame -> closeness.getValue(id) * (fame + 100).pow(0.3) }
        val turn = DailyTurn(session.seed("you", -1))
        play(session, "you", listOf(familiar, others), count, familiar.picks.filter { it.song in listener.liked }.toSet()) { if (it == 0) 0 else turn.order(listOf(0, 0, 0, 0, 0, 1, 1, 1, 1, 1, 1), { lane -> "$it $lane" }, { 1.0 }).first() } to known
    }

    /** Well-known songs the caller has not played, starred, rated or added in any version. */
    private fun unheardSongs(library: RadioLibrary, listener: Listener): List<Pick> =
        library.songs.asSequence().filter { it.listeners > 0 && it.fit == 1.0 && it !in listener.known }.sortedWith(compareByDescending<Song> { it.listeners }.thenBy { it.pick.id }).take(UNHEARD_SONGS).map { it.pick }.toList()

    private fun unheard(library: RadioLibrary, user: String) = Station("unheard", "Unheard") { session, count ->
        val listener = Listener(library, user, session.since)
        val seeds = listener.ranked.take(SEEDS)
        // A lean towards the caller's kind of music, not a limit to it.
        fun lean(artist: String) = 1 + 3 * (seeds.maxOfOrNull { library.likeness(it, artist) } ?: 0.0)
        play(session, "unheard", listOf(lane(unheardSongs(library, listener), 1.0, christmas(session.since)) { id, fame -> fame.pow(0.6) * lean(id) }), count) to 0L
    }

    /** What is left of every album the caller has played a song of. */
    private fun leftSongs(library: RadioLibrary, listener: Listener): List<Pick> =
        listener.startedAlbums.keys.flatMap { library.albumTracks[it].orEmpty() }.filter { it.song !in listener.heard && it.song !in listener.refused }.distinctBy { it.song }

    private fun rest(library: RadioLibrary, user: String) = Station("rest", "Keep Going") { session, count ->
        val left = leftSongs(library, Listener(library, user, session.since))
        play(session, "rest", listOf(lane(left, 0.5, christmas(session.since)) { _, _ -> 1.0 }), count) to 0L
    }

    private fun genreStation(genre: RadioLibrary.Genre, library: RadioLibrary) = Station("genre:${genre.key}", title(genre)) { session, count ->
        val season = christmas(session.since)
        val songs = lane(genre.songs.map { it.pick }, 0.9, season, { RadioLibrary.tagWeight(it) }) { id, fame ->
            (fame + 50).pow(0.6) * (library.artists[id]?.genres?.get(genre.key) ?: 0.05).pow(1.5)
        }
        play(session, "genre:${genre.key}", listOf(songs), count) to 0L
    }

    private fun decadeSongs(library: RadioLibrary, decade: Int) = library.songs.filter { it.year != null && it.year / 10 * 10 == decade }.map { it.pick }

    private fun decadeStation(library: RadioLibrary, decade: Int) = Station("decade:$decade", "${decade}s") { session, count ->
        play(session, "decade:$decade", listOf(lane(decadeSongs(library, decade), 0.9, christmas(session.since)) { _, fame -> (fame + 50).pow(0.6) }), count) to 0L
    }

    // ---- requests ------------------------------------------------------------------------------

    /** Null when there is no such station for this caller. */
    fun station(user: String, id: String?, artistId: String?, session: String, offset: Int, size: Int, now: Long = System.currentTimeMillis()): Page? {
        require(size in 1..50 && offset in 0..MAX_OFFSET)
        val library = library(user)
        val known = token.matchEntire(session)
        val pinned = if (known == null) Session(session, now - CLOCK_SLACK, null)
            else Session(known.groupValues[1], minOf(known.groupValues[2].toLong(36), now), known.groupValues[3].toLong(36))
        val wanted = artistId ?: id?.takeIf { it.startsWith("artist:") }?.removePrefix("artist:")
        val station = when {
            wanted != null -> library.artists[wanted]?.let { artistStation(library, it) }
            id == "you" -> yourStation(library, user)
            id == "unheard" -> unheard(library, user)
            id == "rest" -> rest(library, user)
            id?.startsWith("genre:") == true -> library.genres[id.removePrefix("genre:")]?.let { genreStation(it, library) }
            id?.startsWith("decade:") == true -> id.removePrefix("decade:").toIntOrNull()?.takeIf { decadeSongs(library, it).isNotEmpty() }?.let { decadeStation(library, it) }
            else -> null
        } ?: return null
        val (songs, similar) = station.play(pinned, offset + size)
        return Page(station.id, station.title, pinned.text(pinned.similar ?: similar), songs.drop(offset))
    }

    fun page(user: String, now: Long = System.currentTimeMillis()): List<Section> {
        val library = library(user)
        val listener = Listener(library, user, now)
        val season = christmas(now)
        return listOf(
            Section("yours", "Made for You", yours(library, listener)),
            Section("artists", "Artist Stations", artists(library, listener)),
            genres(library, listener, season).let { Section("genres", "Stations by Genre", it.map(::tile)) },
            Section("decades", "Stations by Decade", library.songs.mapNotNull { it.year }.groupingBy { it / 10 * 10 }.eachCount().filter { it.value >= MIN_DECADE }.keys.sortedDescending().map { Tile("decade:$it", "${it}s", "decade") }),
            genres(library, listener, season).toSet().let { shown ->
                Section("moreGenres", "More Genres", library.genres.values.filter { it.songs.size >= MIN_GENRE && it !in shown && (season || !it.christmas) }.map(::tile).sortedBy { fold(it.title) })
            },
        )
    }

    private fun cover(artist: RadioLibrary.Artist) = ctx.catalog.artistCoverArt(artist.id, artist.mbid)

    private fun yours(library: RadioLibrary, listener: Listener): List<Tile> = buildList {
        listener.ranked.firstOrNull()?.let(library.artists::get)?.let { top ->
            val beside = similar(library, top, answer(library, top.id)).keys.sumOf { library.artists.getValue(it).songs.size }
            if (listener.ranked.sumOf { library.artists.getValue(it).songs.size } + beside >= MIN_SONGS) add(Tile("you", "Your Station", "you", cover(top)))
        }
        val unheard = unheardSongs(library, listener)
        if (unheard.size >= MIN_SONGS) add(Tile("unheard", "Unheard", "unheard", "al-${unheard.first().albumId}"))
        if (leftSongs(library, listener).size >= MIN_SONGS) add(Tile("rest", "Keep Going", "rest", listener.startedAlbums.maxBy { it.value }.key.let { "al-$it" }))
    }

    private fun artists(library: RadioLibrary, listener: Listener): List<Tile> {
        val offered = library.artists.values.filter { it.songs.size >= 5 }
        val ids = offered.mapTo(HashSet()) { it.id }
        val mine = listener.ranked.filter { it in ids }.take(OWN_ARTISTS)
        val closeness = HashMap<String, Double>()
        // Asking for each one's similar artists here also fetches the ones not stored, ahead of the tap.
        for (seed in mine) similar(library, library.artists.getValue(seed), answer(library, seed)).forEach { (id, close) -> closeness.merge(id, close * sqrt(listener.artists.getValue(seed)), Double::plus) }
        val near = closeness.entries.filter { it.key in ids && it.key !in listener.artists }.sortedWith(compareByDescending<Map.Entry<String, Double>> { it.value }.thenBy { it.key }).take(6).map { it.key }
        val famous = DailyTurn.spread(
            offered.sortedWith(compareByDescending<RadioLibrary.Artist> { it.fame }.thenBy { it.id }).asSequence().filter { it.id !in mine && it.id !in near },
            SHELF, 3, group = { artist -> artist.genres.maxWithOrNull(compareBy<Map.Entry<String, Double>> { it.value }.thenBy { it.key })?.key ?: "" },
        ).map { it.id }
        return (mine + near + famous).distinct().take(SHELF).map { id -> library.artists.getValue(id).let { Tile(id(it.id), it.name, "artist", cover(it), it.id) } }
    }

    private fun tile(genre: RadioLibrary.Genre) = Tile("genre:${genre.key}", title(genre), "genre")
    private val initials = Regex("\\b(Edm|Idm|Uk|Us|Dj|Mpb|Ebm|Aor)\\b")
    private fun title(genre: RadioLibrary.Genre) = initials.replace(genre.title) { it.value.uppercase() }

    /**
     * Broad genres first: one whose name is not a longer form of another's here, as Indie Rock is of
     * Rock. The caller's own move up, and a genre never sits beside one it shares a word with.
     */
    private fun genres(library: RadioLibrary, listener: Listener, season: Boolean): List<RadioLibrary.Genre> {
        val all = library.genres.values.filter { it.songs.size >= MIN_GENRE && (season || !it.christmas) }
        val words = all.associateWith { it.key.split(' ').toSet() }
        val broad = all.filterTo(HashSet()) { genre -> all.none { it !== genre && it.songs.size > genre.songs.size && words.getValue(genre).containsAll(words.getValue(it)) } }
        val taste = HashMap<String, Double>()
        for (id in listener.ranked) library.artists.getValue(id).genres.forEach { (genre, share) -> taste.merge(genre, share * sqrt(listener.artists.getValue(id)), Double::plus) }
        val most = taste.values.maxOrNull() ?: 1.0
        val left = all.sortedWith(compareByDescending<RadioLibrary.Genre> { sqrt(it.songs.size.toDouble()) * (1 + 2 * (taste[it.key] ?: 0.0) / most) * if (it in broad) 1.0 else 0.3 }.thenBy { it.key }).toMutableList()
        return buildList {
            while (size < SHELF && left.isNotEmpty()) {
                val beside = lastOrNull()?.let(words::getValue).orEmpty()
                add(left.removeAt(left.indexOfFirst { words.getValue(it).none(beside::contains) }.coerceAtLeast(0)))
            }
        }
    }
}
