package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.streaming.StreamingServices
import com.legitimateapps.dulcet.server.streaming.TasteArtist
import com.legitimateapps.dulcet.server.discover.SongTitles
import com.legitimateapps.dulcet.server.RadioLibrary.Pick
import com.legitimateapps.dulcet.server.RadioLibrary.Song
import com.legitimateapps.dulcet.server.media.RequestFiles
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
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
    private val log = org.slf4j.LoggerFactory.getLogger("dulcet-radio")
    /** A genre or decade is pictured by [artistId], one of its artists, or by an album's [coverArt] alone. */
    class Tile(val id: String, val title: String, val kind: String, val coverArt: String? = null, val artistId: String? = null)
    class Section(val id: String, val title: String, val stations: List<Tile>)
    class Page(val id: String, val title: String, val session: String, val songs: List<String>)

    companion object {
        /** A personal station needs this many songs to be offered. */
        const val MIN_SONGS = 25
        private val MIXED = setOf("you", "discovery", "artist", "genre")
        const val MIN_DECADE = 100
        const val MIN_GENRE = 50
        const val SHELF = 20
        /** From here on an artist is one of a genre's own, see [RadioLibrary.Artist.atHome]. */
        private const val AT_HOME = 0.6
        private const val FEW = 4
        /** The part of an artist's songs that carry a genre nobody is at home in, to look by it all the same. */
        private const val OFTEN = 0.3
        /** Listeners an artist's best known songs have, below which its tags are nobody's but the file's. */
        private const val KNOWN = 500.0
        /** An artist with fewer songs here pictures no genre or decade. */
        private const val FACE_SONGS = 3
        /** The least part of an artist's songs that make a decade theirs. */
        private const val FACE_BELONGS = 0.35
        private const val FACE_PLAYS = 3.0
        const val ALBUM_GAP = 20
        const val ARTIST_GAP = 8
        /** On an artist station, places between two of the artist's own songs from one album. */
        const val OWN_ALBUM_GAP = 7
        /**
         * How strongly a song's worldwide listeners count against the artist's other songs. An artist's
         * long tail is many songs, so below this its deep cuts together outweigh its hits.
         */
        private const val HITS = 1.5
        /** The same for an artist's own songs on its station: a band whose album tracks are nearly as played as its hits still opens with them. */
        private const val OWN_HITS = 2.5
        /** How strongly an artist's fame counts on a genre or decade station, where small acts are many. */
        private const val FAME = 0.8
        /** A station opens on one of this many of its best-known songs. */
        private const val OPENERS = 60
        /** How much more an artist somebody plays a lot comes up in Your Station: 1 would be by the plays alone, 0 all the same. */
        private const val LOYALTY = 0.75
        /** What a starred or well-rated song says, in songs played nine times. */
        private const val STAR = 3.0
        /** What a song added to the library says, beside the artist they play most. */
        private const val ADDED = 0.01
        /** One more place in eight (without a service, in eleven) for songs they come back to for each this many of them. */
        private const val SONGS_A_TURN = 25
        /** The same for each this many artists, or two would take turns all day. */
        private const val ARTISTS_A_TURN = 5
        /** How many of the library's songs stand between two songs they love by one artist: about two of an artist in an hour at most. */
        private const val LOVED_GAP = 5
        /** Below this, what somebody plays again and again is too little to outweigh all they added: ten songs played three times are 17. */
        private const val SOLID = 10.0
        /** A song heard this lately rests. */
        private const val REST_MILLIS = 20 * 3_600_000L
        /** Your Station opens on one of this many artists. */
        private const val OPENING_ARTISTS = 12
        private const val ONCE = 0.25
        private const val OUTSIDE = 20.0
        private const val SEVERAL = 4
        private const val HALF_LIFE = 45.0 * 86_400_000
        const val MAX_OFFSET = 100_000
        private const val OWN_ARTISTS = 10
        /** How many of the caller's artists bring similar ones into Your Station. */
        private const val SEEDS = 16
        /** How many artists of the most alike genres an artist's similar ones always include. */
        private const val NEAR = 20
        private const val UNHEARD_SONGS = 3000
        /** After an artist, this many of the nearest others may always follow; one further off only when at least [FAR] as close as the nearest. */
        private const val NEAREST = 12
        private const val FAR = 0.15
        /** The phone's clock may run behind the server's, so a station's first play can be dated just before it. */
        private const val CLOCK_SLACK = 120_000L
        private const val FIGURES_AGE = 3_600_000L
        private const val GIVE_WAY_NANOS = 60_000_000_000L
        private val token = Regex("(.*)~([0-9a-z]{1,12})\\.([0-9a-z]{1,13})", RegexOption.DOT_MATCHES_ALL)
    }

    /** When each session began. An app that gets no answer asks for its first page again, and the same songs have to come. */
    private val began = object : LinkedHashMap<String, Long>(32, 0.75f, true) { override fun removeEldestEntry(eldest: Map.Entry<String, Long>) = size > 200 }

    /** What the app's session string means. [similar] has a bit for each seed whose similar artists were known at the start. */
    private class Session(val random: String, val since: Long, val similar: Long?) {
        fun seed(station: String, part: Int): Long =
            MessageDigest.getInstance("SHA-256").digest("$random~$since $station $part".toByteArray()).take(8).fold(0L) { n, byte -> (n shl 8) or (byte.toLong() and 0xff) }
        fun text(similar: Long) = "$random~${since.toString(36)}.${similar.toString(36)}"
    }

    // ---- the library ---------------------------------------------------------------------------

    private class Held(val library: RadioLibrary, val catalog: String, val figures: String, val at: Long)
    private val building = HashMap<String, CompletableDeferred<Unit>>()
    private val held = object : LinkedHashMap<String, Held>(8, 0.75f, true) { override fun removeEldestEntry(eldest: Map.Entry<String, Held>) = size > 4 }

    private fun visible(user: String) = ctx.access.catalogPredicate(user, "track", "t")
    private fun catalog() = ctx.db.read { "${string("SELECT value FROM meta WHERE key='last_scan'")} ${long("SELECT COUNT(*) FROM track")}" }
    private fun figures() = ctx.db.read { "${string("SELECT value FROM meta WHERE key='${com.legitimateapps.dulcet.server.discover.SongPopularity.STAMP}'")} ${long("SELECT COUNT(compilation) FROM album_first_release")}" }

    /**
     * The songs of the folders [user] may read. Read again after a scan changed them; new popularity figures
     * and release dates, which arrive a few at a time for a while after startup, wait for an hour to pass.
     * That takes seconds, so answers come from the one there is until the next is ready, unless [current]
     * asks for that one. Null when there is none yet and the caller would not [wait] for it.
     */
    private fun library(user: String, wait: Boolean = true, current: Boolean = false): RadioLibrary? {
        while (true) {
            lateinit var ready: CompletableDeferred<Unit>
            var old = false
            val library = ctx.db.read {
                val visible = visible(user)
                val catalog = catalog()
                val figures = figures()
                synchronized(held) {
                    held[visible]?.let {
                        old = it.catalog != catalog || (it.figures != figures && System.currentTimeMillis() - it.at >= FIGURES_AGE)
                        if (!old || !current) return@read it.library
                    }
                    if (!wait) { old = true; return@read null }
                    building[visible]?.let {
                        ready = it
                        return@read null
                    }
                    ready = CompletableDeferred()
                    building[visible] = ready
                }
                old = false
                try {
                    RadioLibrary.read(ctx, visible).also {
                        it.prepare()
                        synchronized(held) { held[visible] = Held(it, catalog, figures, System.currentTimeMillis()) }
                    }
                } finally {
                    synchronized(held) { building.remove(visible) }
                    ready.complete(Unit)
                }
            }
            if (old) readAhead(user)
            if (library != null || !wait) return library
            // A request must unwind its outer transaction too. Recheck visibility on retry.
            RequestFiles.current?.waitFor(ready) { ready.await() }
            check(!ctx.db.heldByCurrentThread())
            runBlocking { ready.await() }
        }
    }
    private fun library(user: String): RadioLibrary = library(user, wait = true)!!

    private val ahead = HashSet<String>()

    /** Reads [user]'s library in the background, once people have what they asked for, or after a minute of that. */
    private fun readAhead(user: String) {
        val visible = visible(user)
        if (!synchronized(ahead) { ahead.add(visible) }) return
        Thread({
            try {
                val from = System.nanoTime()
                while ((ctx.scanner.isScanning || ctx.transcoder.active || ctx.waiting.any()) && System.nanoTime() - from < GIVE_WAY_NANOS) Thread.sleep(500)
                library(user, current = true)
            } catch (error: Exception) {
                log.warn("the stations' library was not read ahead: {}", error.plain())
            } finally { synchronized(ahead) { ahead.remove(visible) } }
        }, "radio-library").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
    }

    /** Reads the library ahead of the first request; called after a scan commits and at startup. */
    fun prepare() { ctx.users.all().firstOrNull { ctx.access.isUnrestricted(it.id) }?.let { readAhead(it.id) } }

    // ---- the caller ----------------------------------------------------------------------------

    private inner class Listener(val library: RadioLibrary, user: String, since: Long) {
        /** How much the caller likes each song, from its plays and stars; only songs they know. */
        val liked = HashMap<Song, Double>()
        val heard = HashSet<Song>()
        val known = HashSet<Song>()
        val refused = HashSet<Song>()
        val startedAlbums = LinkedHashMap<String, Long>()
        val artists = HashMap<String, Double>()
        /**
         * Whose artists these are, the most played at 1: what is played here again and again, starred or
         * rated, and as much again for what is known of their listening elsewhere. A single added song
         * counts [ADDED]. One heard once was as likely a station's choice, and says nothing until they
         * come back to the artist or hear several of its songs.
         */
        val loyalty = HashMap<String, Double>()
        /** The songs they come back to, here or elsewhere, and how much; less for one heard in the last hours. */
        val loved = HashMap<Song, Double>()
        private val again = HashMap<String, Double>()
        private val once = HashMap<String, Int>()
        private val added = HashMap<String, Double>()

        init {
            val playsThrough = since - CLOCK_SLACK
            ctx.db.read {
                query("SELECT item_type,item_id,play_count,COALESCE(played,0) AS played,COALESCE(starred,0) AS starred,rating FROM annotation WHERE user_id=?", user) {
                    val id = it.string("item_id")
                    val played = it.long("played")
                    // The table holds a count and the last time, so a play since the session began is taken off the count.
                    val plays = it.int("play_count") - if (played > playsThrough) 1 else 0
                    val starred = it.long("starred").let { at -> at in 1..since }
                    val rating = it.int("rating")
                    val liking = (if (starred) 20 else 0) + (if (rating >= 4) 4 * (rating - 3) else 0)
                    when (it.string("item_type")) {
                        "song" -> library.songOf[id]?.let { song ->
                            if (plays > 0) heard.add(song)
                            if (plays > 0 || starred || rating > 0) known.add(song)
                            if (rating in 1..2) refused.add(song)
                            if (plays + liking > 0) liked.merge(song, plays.toDouble() + liking, Double::plus)
                            if (rating !in 1..2 && !song.christmas) {
                                val weight = (if (plays > 1) sqrt(plays.toDouble()) else 0.0) + if (liking > 0) STAR else 0.0
                                if (weight > 0) loved.merge(song, if (playsThrough - played in 0..REST_MILLIS) weight / 20 else weight, Double::plus)
                                if (weight > 0) again.merge(song.artistId, weight, Double::plus) else if (plays == 1) once.merge(song.artistId, 1, Int::plus)
                            }
                            if (plays > 0) library.albumOf[id]?.let { album -> startedAlbums.merge(album, played, ::maxOf) }
                        }
                        "artist" -> if (id in library.artists) { if (liking > 0) { artists.merge(id, liking.toDouble(), Double::plus); again.merge(id, STAR, Double::plus) }; if (rating in 1..2) artists.merge(id, -1e9, Double::plus) }
                        "album" -> library.albumTracks[id]?.firstOrNull()?.let { if (liking > 0) { artists.merge(it.song.artistId, liking.toDouble(), Double::plus); again.merge(it.song.artistId, STAR, Double::plus) } }
                        else -> Unit
                    }
                }
                query("SELECT item_type,item_id FROM library_item WHERE user_id=? AND added<=?", user, since) {
                    val id = it.string("item_id")
                    when (it.string("item_type")) {
                        "song" -> library.songOf[id]?.let { song -> known.add(song); liked.merge(song, 1.0, Double::plus); added.merge(song.artistId, 1.0, Double::plus) }
                        "album" -> library.albumTracks[id]?.let { own -> own.forEach { pick -> known.add(pick.song) }; own.firstOrNull()?.let { pick -> artists.merge(pick.song.artistId, 2.0, Double::plus); added.merge(pick.song.artistId, 2.0, Double::plus) } }
                        "artist" -> if (id in library.artists) { artists.merge(id, 2.0, Double::plus); added.merge(id, 2.0, Double::plus) }
                        else -> Unit
                    }
                }
            }
            liked.forEach { (song, liking) -> if (song !in refused) artists.merge(song.artistId, liking, Double::plus) }
            // What is known of their listening outside this server says as much about their artists as what they play here.
            val outside = ctx.serviceSongs.outside(user)
            if (outside.isNotEmpty()) {
                val scale = maxOf(OUTSIDE, artists.values.maxOrNull() ?: 0.0) / outside.values.max()
                library.artists.values.forEach { artist -> outside[SongTitles.artist(artist.name)]?.let { artists.merge(artist.id, it * scale, Double::plus) } }
            }
            artists.keys.retainAll { it in library.artists && artists.getValue(it) > 0 }
            for ((artist, songs) in once) if (artist in again || songs >= SEVERAL) again.merge(artist, ONCE * songs, Double::plus)
            again.values.maxOrNull()?.coerceAtLeast(SOLID)?.let { most -> again.forEach { (artist, weight) -> loyalty.merge(artist, weight / most, Double::plus) } }
            outside.values.maxOrNull()?.coerceAtLeast(SOLID)?.let { most -> library.artists.values.forEach { artist -> outside[SongTitles.artist(artist.name)]?.let { loyalty.merge(artist.id, it / most, Double::plus) } } }
            ctx.serviceSongs.lovedOutside(user).forEach { (id, weight) -> library.songOf[id]?.let { song -> if (song !in refused) loved.merge(song, weight, Double::plus) } }
            added.forEach { (artist, songs) -> loyalty.merge(artist, ADDED * sqrt(songs), Double::plus) }
            loyalty.keys.retainAll { it in artists }
            // Somebody who has only heard this and that: then that is what is known.
            if (loyalty.isEmpty()) artists.forEach { (artist, weight) -> loyalty[artist] = weight }
        }
        /** The artists they play, strongest first. */
        val loyal: List<String> = loyalty.entries.sortedWith(compareByDescending<Map.Entry<String, Double>> { it.value }.thenBy { it.key }).map { it.key }
        /** The caller's artists, strongest first. */
        val ranked: List<String> = artists.entries.sortedWith(compareByDescending<Map.Entry<String, Double>> { it.value }.thenBy { it.key }).map { it.key }
    }

    /**
     * Held artists similar to [seed], each with how close it is, up to about 1. [answer] is the stored
     * list of similar artists, most similar first, or null while there is none.
     *
     * Its genres decide first. The stored list comes from what people play together, and people who
     * play one well-known act play every other (Radiohead stands fourth beside Johnny Cash), so it
     * only lifts an artist that already sounds alike, and an artist missing from it still counts.
     */
    private fun similar(library: RadioLibrary, seed: RadioLibrary.Artist, answer: List<String>?): Map<String, Double> {
        val listed = HashMap<String, Double>()
        answer?.forEachIndexed { place, mbid -> library.byMbid[mbid]?.forEach { if (it.id != seed.id) listed.putIfAbsent(it.id, 1 / (1 + place / 12.0)) } }
        val tagged = library.likeness(seed.id, seed.id) > 0
        val alike = library.alike(seed.id, NEAR)
        return (alike.keys + listed.keys).associateWith { id ->
            // An artist with no genre tags has only the stored list to go by.
            val like = if (tagged) alike[id] ?: library.likeness(seed.id, id) else 0.3
            like * like + 0.5 * like * (listed[id] ?: 0.0)
        }.filterValues { it > 0 }
    }

    /**
     * Held artists beside [seeds] (artist id and how much it counts), each with how often it should come up. What
     * stands beside several of them stands closer. Whoever hears one artist expects the nearest next, so closeness
     * counts for more here than on a station, which has hours to fill, and far ones stay out where there are nearer.
     */
    private fun beside(library: RadioLibrary, seeds: Map<String, Double>): Map<String, Double> {
        val closeness = HashMap<String, Double>()
        for ((id, weight) in seeds) similar(library, library.artists.getValue(id), answer(library, id)).forEach { (other, close) -> if (other !in seeds) closeness.merge(other, close * weight, Double::plus) }
        val nearest = closeness.entries.sortedWith(compareByDescending<Map.Entry<String, Double>> { it.value }.thenBy { it.key })
        return nearest.filterIndexed { place, it -> place < NEAREST || it.value >= nearest[0].value * FAR }
            .associate { (id, close) -> id to close.pow(1.5) * (library.artists.getValue(id).fame + 100).pow(0.25) }
    }

    /**
     * Up to [count] songs to follow [seeds], another order every time: two by similar artists to one by the
     * seeds themselves, never two in a row by the same. Without the songs [without] names, in any version.
     * None while the library has not been read yet: what plays next can't wait for that.
     */
    internal fun following(user: String, seeds: Map<String, Double>, without: Set<String>, count: Int): List<String> {
        val library = library(user, wait = false) ?: return emptyList()
        val known = seeds.entries.filter { it.key in library.artists }.sortedWith(compareByDescending<Map.Entry<String, Double>> { it.value }.thenBy { it.key }).take(SEEDS).associate { it.key to it.value }
        if (known.isEmpty()) return emptyList()
        val others = beside(library, known)
        val gone = without.mapNotNullTo(HashSet()) { library.songOf[it] }
        fun picks(artists: Collection<String>) = artists.flatMap { library.artists.getValue(it).songs }.filter { it !in gone }.map { it.pick }
        val season = christmas(System.currentTimeMillis())
        val own = own(picks(known.keys), season, known::getValue)
        val near = lane(picks(others.keys), HITS, season) { id, _ -> others.getValue(id) }
        val session = Session(java.util.UUID.randomUUID().toString(), 0, null)
        return play(session, "following", listOf(near, own), minOf(count, own.picks.size + near.picks.size)) { if (it % 3 == 1) 1 else 0 }
    }

    /** The held artists most like [artistId], the closest and best known first. */
    internal fun similarArtists(user: String, artistId: String, count: Int): List<String> {
        val library = library(user, wait = false) ?: return emptyList()
        if (artistId !in library.artists) return emptyList()
        return beside(library, mapOf(artistId to 1.0)).entries.sortedWith(compareByDescending<Map.Entry<String, Double>> { it.value }.thenBy { it.key }).take(count).map { it.key }
    }

    private fun answer(library: RadioLibrary, artistId: String): List<String>? = library.artists[artistId]?.mbid?.let(ctx.similarArtists::cached)

    /**
     * The caller's artists by what they play these days, strongest first: a play counts half as much
     * for every [HALF_LIFE] since the song was last heard, so what somebody left behind years ago
     * no longer speaks for them.
     */
    internal fun taste(user: String, now: Long = System.currentTimeMillis()): List<TasteArtist> {
        val library = library(user)
        val weights = HashMap<String, Double>()
        val once = HashMap<String, MutableList<Double>>()
        ctx.db.read {
            query("SELECT item_id,play_count,COALESCE(played,0) AS played,COALESCE(starred,0) AS starred,rating FROM annotation WHERE user_id=? AND item_type='song'", user) {
                val song = library.songOf[it.string("item_id")] ?: return@query
                fun fading(at: Long) = 0.5.pow((now - at).coerceAtLeast(0).toDouble() / HALF_LIFE)
                if (song.christmas || it.int("rating") in 1..2) return@query
                val plays = it.int("play_count")
                val starred = it.long("starred")
                val weight = (if (plays > 1) sqrt(plays.toDouble()) * fading(it.long("played")) else 0.0) + if (starred > 0) 3 * fading(starred) else 0.0
                if (weight > 0) weights.merge(song.artistId, weight, Double::plus)
                else if (plays == 1) once.getOrPut(song.artistId) { ArrayList() }.add(ONCE * fading(it.long("played")))
            }
        }
        // A song heard once was as likely a station's choice as theirs. It counts where they came back to the artist, or heard several of its songs.
        for ((artist, songs) in once) if (artist in weights || songs.size >= SEVERAL) weights.merge(artist, songs.sum(), Double::plus)
        val strongest = weights.values.maxOrNull() ?: return emptyList()
        return weights.entries.filter { it.value >= strongest / 200 }.sortedWith(compareByDescending<Map.Entry<String, Double>> { it.value }.thenBy { it.key })
            .mapNotNull { (id, weight) -> library.artists[id]?.let { TasteArtist(it.name, weight) } }
    }

    /** Those of [songs] the caller's library has, by their ids here. A live take or a remix is not the song itself. */
    internal fun held(user: String, songs: List<StreamingServices.Played>): Map<String, Double> {
        val byArtist = library(user).artists.values.groupBy { SongTitles.artist(it.name) }
        val found = HashMap<String, Double>()
        for (played in songs) {
            val credit = byArtist[SongTitles.artist(played.artist)] ?: SongTitles.artists(played.artist).flatMap { byArtist[it].orEmpty() }
            val name = RadioLibrary.name(played.title)
            val otherTake = RadioLibrary.otherTakeNote.containsMatchIn(RadioLibrary.note(played.title))
            val song = credit.firstNotNullOfOrNull { artist -> artist.songs.firstOrNull { it.name == name && (it.fit < 1) == otherTake } } ?: continue
            found.merge(song.pick.id, played.weight, Double::plus)
        }
        return found
    }

    /** For somebody whose plays say nothing yet: the artists they added to their library, else those the server has most songs by. */
    internal fun ownedArtists(user: String): List<TasteArtist> {
        val library = library(user)
        val weights = HashMap<String, Double>()
        ctx.db.read {
            query("SELECT item_type,item_id FROM library_item WHERE user_id=?", user) {
                val id = it.string("item_id")
                when (it.string("item_type")) {
                    "song" -> library.songOf[id]?.let { song -> weights.merge(song.artistId, 1.0, Double::plus) }
                    "album" -> library.albumTracks[id]?.firstOrNull()?.let { pick -> weights.merge(pick.song.artistId, 2.0, Double::plus) }
                    "artist" -> weights.merge(id, 2.0, Double::plus)
                    else -> Unit
                }
            }
        }
        weights.keys.retainAll(library.artists.keys)
        if (weights.isEmpty()) library.artists.values.forEach { artist -> artist.songs.count { !it.christmas }.let { if (it > 0) weights[artist.id] = sqrt(it.toDouble()) } }
        return weights.map { (id, weight) -> TasteArtist(library.artists.getValue(id).name, weight) }
    }

    // ---- orders --------------------------------------------------------------------------------

    /** One supply of songs a station draws from, with how often each should come up. */
    private class Lane(val picks: List<Pick>, val weight: (Pick) -> Double, val artistGap: Int, val albumGap: Int = ALBUM_GAP) {
        fun resting(rest: Map<Song, Double>) = if (rest.isEmpty()) this else Lane(picks, { weight(it) * (rest[it.song] ?: 1.0) }, artistGap, albumGap)
    }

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
            // A band's fans play its album tracks too, so its hits stand barely above them by count; its own ten best known come up more.
            val place = theirs.sortedWith(compareByDescending<Pick> { it.song.listeners }.thenBy { it.id }).withIndex().associate { (i, pick) -> pick to i }
            val each = theirs.map {
                val standing = when (place.getValue(it)) { in 0 until 10 -> 4.0; in 10 until 25 -> 2.0; else -> 1.0 }
                (it.song.listeners + 20).pow(hits) * standing * it.song.fit * songs(it.song) * if (it.song.christmas && theirs.size > 1) 0.3 else 1.0
            }
            val total = each.sum()
            if (share > 0 && total > 0) theirs.forEachIndexed { i, pick -> weights[pick] = share * each[i] / total }
        }
        return Lane(weights.keys.toList(), weights::getValue, minOf(ARTIST_GAP, own.size / 2))
    }

    /** Songs of the artists it is about. They need not wait twenty places for another album, or their hits would give way to every record they made. */
    private fun own(picks: List<Pick>, christmas: Boolean, artist: (String) -> Double): Lane =
        lane(picks, OWN_HITS, christmas) { id, _ -> artist(id) }.let { Lane(it.picks, it.weight, 1, minOf(OWN_ALBUM_GAP, 2 * (it.picks.map(Pick::album).distinct().size - 1))) }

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
            if (lap == 0) left[turn(0)].let { own -> own.indexOfFirst { it in opening }.takeIf { it > 0 }?.let { own.add(0, own.removeAt(it)) } }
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

    /** The [many] best-known of [picks] that are also among their artist's three best known here, so a band whose every song is played does not open on an album track. */
    private fun best(picks: List<Pick>, many: Int): Set<Pick> {
        val order = compareByDescending<Pick> { it.song.listeners * it.song.fit }.thenBy { it.id }
        return picks.groupBy { it.song.artistId }.values.flatMap { it.sortedWith(order).take(3) }.sortedWith(order).take(many).toSet()
    }

    private inner class Station(val id: String, val title: String, val play: (Session, Int) -> Pair<List<String>, Long>)

    private fun christmas(since: Long) = HomeStorefront.inSeason(LocalDate.ofInstant(Instant.ofEpochMilli(since), zone))

    /** About one song in three by the artist, opening on one of its best known, the rest by similar ones. */
    private fun artistStation(library: RadioLibrary, artist: RadioLibrary.Artist) = Station("artist:${artist.id}", artist.name) { session, count ->
        val answer = answer(library, artist.id).takeIf { session.similar != 0L }
        val season = christmas(session.since)
        val mine = artist.songs.map { it.pick }
        val own = own(mine, season) { 1.0 }
        val closeness = similar(library, artist, answer)
        val others = lane(closeness.keys.flatMap { id -> library.artists.getValue(id).songs.map { it.pick } }, HITS, season) { id, fame -> closeness.getValue(id) * (fame + 100).pow(0.3) }
        val places = DailyTurn(session.seed(id(artist.id), -1)).let { order ->
            val taken = HashSet<Int>()
            var at = 0
            while (at < count) { taken.add(at); at += order.order(listOf(2, 3, 3, 4), { "$at $it" }).first() }
            taken
        }
        play(session, id(artist.id), listOf(own, others), count, best(own.picks, 5)) { if (it in places) 0 else 1 } to if (answer == null) 0L else 1L
    }
    private fun id(artistId: String) = "artist:$artistId"

    /**
     * Near half what the caller plays and the songs beside it, the rest by artists similar to theirs.
     * Where a service brings songs they have never heard, those are every other one already, and what
     * the library adds is nearly all theirs: otherwise three songs in four would be strangers.
     */
    private fun yourStation(library: RadioLibrary, user: String) = Station("you", "Your Station") { session, count ->
        val listener = Listener(library, user, session.since)
        val season = christmas(session.since)
        val seeds = listener.loyal.take(SEEDS)
        var known = 0L
        val closeness = HashMap<String, Double>()
        seeds.forEachIndexed { i, seed ->
            val answer = if (session.similar != null && session.similar shr i and 1L == 0L) null else answer(library, seed)
            if (answer != null) known = known or (1L shl i)
            similar(library, library.artists.getValue(seed), answer).forEach { (id, close) -> if (id !in listener.artists) closeness.merge(id, close * sqrt(listener.loyalty.getValue(seed)), Double::plus) }
        }
        fun picks(artists: Collection<String>) = artists.flatMap { id -> library.artists.getValue(id).songs }.filter { it !in listener.refused }.map { it.pick }
        // What they waved off lately rests. Only from before the session, so its order stays as it is.
        val rest = ctx.radioSkips.of(user, session.since).entries.mapNotNull { (id, skipped) -> library.songOf[id]?.let { it to RadioSkips.own(skipped, session.since) } }.toMap()
        // The songs they come back to have a lane of their own, as wide as there are enough of them not to hear the same ones every day.
        val brings = ctx.serviceSongs.brings(user)
        val theirs = picks(listener.loyal)
        val again = theirs.filter { it.song in listener.loved && (season || !it.song.christmas) }
        val wide = minOf(if (brings) 5 else 3, again.size / SONGS_A_TURN, again.distinctBy { it.song.artistId }.size / ARTISTS_A_TURN)
        // A hundred artists with one added song each must not drown out the ten somebody plays every day.
        fun share(id: String) = listener.loyalty.getValue(id).pow(LOYALTY)
        // Here an artist counts by those songs alone, or the one song heard twice would come as often as twenty favourites of another's.
        val most = again.groupBy { it.song.artistId }.mapValues { (_, own) -> own.sumOf { listener.loved.getValue(it.song) } }
        val loved = Lane(if (wide > 0) again else emptyList(), { (rest[it.song] ?: 1.0) * listener.loved.getValue(it.song) / most.getValue(it.song.artistId).pow(1 - LOYALTY) }, minOf(LOVED_GAP, most.size / 2))
        val familiar = lane(if (wide > 0) theirs.filter { it.song !in listener.loved } else theirs, 1.0, season, { 1 + 2 * sqrt(listener.liked[it] ?: 0.0) }) { id, _ -> share(id) }.resting(rest)
        val others = lane(picks(closeness.keys), HITS, season) { id, fame -> closeness.getValue(id) * (fame + 100).pow(0.3) }.resting(rest)
        val turn = DailyTurn(session.seed("you", -1))
        val parts = if (brings) listOf(wide, 7 - wide, 1) else listOf(wide, 5 - wide, 6)
        // It opens on a song by one of the artists they play most: one they come back to, or one the artist is known for.
        val favourites = listener.loyal.take(OPENING_ARTISTS).toSet()
        val opening = loved.picks.filterTo(HashSet<Pick>()) { it.song.artistId in favourites }.ifEmpty {
            theirs.filter { it.song.artistId in favourites }.groupBy { it.song.artistId }.values.flatMapTo(HashSet()) { own -> own.filter { it.song in listener.loved } + best(own, 3) }
        }
        play(session, "you", listOf(loved, familiar, others), count, opening) { if (it == 0) (if (loved.picks.isEmpty()) 1 else 0) else turn.order(parts.indices.filter { lane -> parts[lane] > 0 }, { lane -> "$it $lane" }, { lane -> parts[lane].toDouble() }).first() } to known
    }

    /** Well-known songs the caller has not played, starred, rated or added in any version. */
    private fun unheardSongs(library: RadioLibrary, listener: Listener): List<Pick> =
        library.songs.asSequence().filter { it.listeners > 0 && it.fit == 1.0 && it !in listener.known }.sortedWith(compareByDescending<Song> { it.listeners }.thenBy { it.pick.id }).take(UNHEARD_SONGS).map { it.pick }.toList()

    private fun unheard(library: RadioLibrary, user: String) = Station("unheard", "Unheard") { session, count ->
        val listener = Listener(library, user, session.since)
        val seeds = listener.ranked.take(SEEDS)
        // A lean towards the caller's kind of music, not a limit to it.
        fun lean(artist: String) = 1 + 3 * (seeds.maxOfOrNull { library.likeness(it, artist) } ?: 0.0)
        val songs = lane(unheardSongs(library, listener), HITS, christmas(session.since)) { id, fame -> fame.pow(0.6) * lean(id) }
        play(session, "unheard", listOf(songs), count, best(songs.picks, OPENERS)) to 0L
    }

    /** What is left of every album the caller has played a song of. */
    private fun leftSongs(library: RadioLibrary, listener: Listener): List<Pick> =
        listener.startedAlbums.keys.flatMap { library.albumTracks[it].orEmpty() }.filter { it.song !in listener.heard && it.song !in listener.refused }.distinctBy { it.song }

    private fun rest(library: RadioLibrary, user: String) = Station("rest", "Keep Going") { session, count ->
        val left = leftSongs(library, Listener(library, user, session.since))
        play(session, "rest", listOf(lane(left, 0.5, christmas(session.since)) { _, _ -> 1.0 }), count) to 0L
    }

    /**
     * The share of an artist's genre tags that are [genre] or a kind of it (Indie Rock for Rock). A
     * pop act whose songs are also tagged Rock is not a rock act, though most of its songs carry it.
     */
    private fun centrality(artist: RadioLibrary.Artist?, genre: RadioLibrary.Genre): Double {
        val genres = artist?.genres ?: return 0.0
        val words = genre.key.split(' ')
        val total = genres.values.sum()
        return if (total == 0.0) 0.0 else genres.entries.sumOf { (key, share) -> if (key.split(' ').containsAll(words)) share else 0.0 } / total
    }

    private fun genreStation(genre: RadioLibrary.Genre, library: RadioLibrary) = Station("genre:${genre.key}", title(genre)) { session, count ->
        val season = christmas(session.since)
        val songs = lane(genre.songs.map { it.pick }, HITS, season, { RadioLibrary.tagWeight(it) }) { id, fame ->
            (fame + 50).pow(FAME) * centrality(library.artists[id], genre).coerceAtLeast(0.02).pow(2)
        }
        play(session, "genre:${genre.key}", listOf(songs), count, best(songs.picks.filter { centrality(library.artists[it.song.artistId], genre) >= 0.3 }, OPENERS)) to 0L
    }

    private fun decadeSongs(library: RadioLibrary, decade: Int) = library.songs.filter { it.year != null && it.year / 10 * 10 == decade }.map { it.pick }

    private fun decadeStation(library: RadioLibrary, decade: Int) = Station("decade:$decade", "${decade}s") { session, count ->
        val songs = lane(decadeSongs(library, decade), HITS, christmas(session.since)) { _, fame -> (fame + 50).pow(FAME) }
        play(session, "decade:$decade", listOf(songs), count, best(songs.picks, OPENERS)) to 0L
    }

    /** The library's part of Discovery, for when new songs run low: Your Station's, or for who has not played enough here for one, everybody's, the better known first. */
    private fun discovery(library: RadioLibrary, user: String) = Station("discovery", "Discovery") { session, count ->
        yourStation(library, user).play(session, count).takeIf { it.first.size == count } ?: run {
            val songs = lane(library.songs.map { it.pick }, HITS, christmas(session.since)) { _, fame -> (fame + 50).pow(FAME) }
            play(session, "discovery", listOf(songs), count, best(songs.picks, OPENERS)) to 0L
        }
    }

    // ---- requests ------------------------------------------------------------------------------

    /** Null when there is no such station for this caller. */
    fun station(user: String, id: String?, artistId: String?, session: String, offset: Int, size: Int, now: Long = System.currentTimeMillis()): Page? {
        require(size in 1..50 && offset in 0..MAX_OFFSET)
        // An artist a scan has just brought is not in the library the others still hear from.
        return station(library(user), user, id, artistId, session, offset, size, now) ?: station(library(user, current = true)!!, user, id, artistId, session, offset, size, now)
    }

    private fun station(library: RadioLibrary, user: String, id: String?, artistId: String?, session: String, offset: Int, size: Int, now: Long): Page? {
        val known = token.matchEntire(session)
        val pinned = if (known == null) Session(session, synchronized(began) { began.getOrPut(user + session) { now } }, null)
            else Session(known.groupValues[1], minOf(known.groupValues[2].toLong(36), now), known.groupValues[3].toLong(36))
        val wanted = artistId ?: id?.takeIf { it.startsWith("artist:") }?.removePrefix("artist:")
        val station = when {
            wanted != null -> library.artists[wanted]?.let { artistStation(library, it) }
            id == "you" -> yourStation(library, user)
            id == "discovery" -> discovery(library, user)
            id == "unheard" -> unheard(library, user)
            id == "rest" -> rest(library, user)
            id?.startsWith("genre:") == true -> library.genres[id.removePrefix("genre:")]?.let { genreStation(it, library) }
            id?.startsWith("decade:") == true -> id.removePrefix("decade:").toIntOrNull()?.takeIf { decadeSongs(library, it).isNotEmpty() }?.let { decadeStation(library, it) }
            else -> null
        } ?: return null
        var similar = 0L
        fun mine(count: Int) = station.play(pinned, count).also { similar = it.second }.first
        // Unheard, Keep Going and the decades are the library's own; the others also bring songs from the services, to those who have them.
        val songs = if (!brings(station.id)) mine(offset + size).drop(offset)
            else ctx.serviceSongs.station(user, station.id, "${pinned.random}~${pinned.since}", pinned.seed(station.id, -2), offset, size, { leading(library, station.id) }, ::mine)
        ctx.radioSkips.given(user, station.id, pinned.random, offset, songs)
        return Page(station.id, station.title, pinned.text(pinned.similar ?: similar), songs)
    }

    /** Whether a station with this [id] also plays songs of streaming services, to those who have one. */
    fun brings(id: String) = id.substringBefore(':') in MIXED

    /** Songs the library doesn't have that this station plays with a streaming service, or would play; none where a station is the library's own. */
    suspend fun shown(user: String, id: String): List<com.legitimateapps.dulcet.server.streaming.ServiceSongs.Shown> =
        if (!brings(id)) emptyList() else ctx.serviceSongs.shown(user, id) { leading(library(user), id) }

    /** The artists an artist's or a genre's station is about, strongest first. */
    private fun leading(library: RadioLibrary, station: String): List<TasteArtist> {
        library.artists[station.removePrefix("artist:")]?.let { return listOf(TasteArtist(it.name, 1.0)) }
        val genre = library.genres[station.removePrefix("genre:")] ?: return emptyList()
        return own(library, genre).take(12).mapIndexed { place, artist -> TasteArtist(artist.name, 1 / (1 + 0.1 * place)) }
    }

    /** The artists [genre] is about, strongest first. */
    private fun own(library: RadioLibrary, genre: RadioLibrary.Genre): List<RadioLibrary.Artist> {
        // One song is too often tagged wrong to say what else belongs there, and so is an artist hardly anyone knows
        // while there are others.
        val counts = genre.songs.groupingBy { it.artistId }.eachCount().filterValues { it >= FEW }
        val theirs = counts.keys.mapNotNull(library.artists::get).sortedBy { it.id }
        val known = theirs.filter { it.fame >= KNOWN }.ifEmpty { theirs }
        // Many a narrow genre is nobody's own; then it goes by those it comes nearest to.
        fun near(artists: List<RadioLibrary.Artist>) = artists.map { it to it.atHome(genre) }.sortedByDescending { it.second }
            .filterIndexed { place, (_, home) -> home >= AT_HOME || place < FEW && home >= AT_HOME / 2 }.map { it.first }
        // Jazz Rap is only ever a second name for Hip Hop: there it is those who carry it on many of their songs,
        // two at least: one alone brought club pop to Glam Rock.
        fun often() = if (genre.christmas) emptyList() else known.map { it to counts.getValue(it.id).toDouble() / it.songs.size }
            .filter { it.second >= OFTEN }.sortedByDescending { it.second }.take(FEW).map { it.first }.takeIf { it.size > 1 }.orEmpty()
        return near(known).ifEmpty { near(theirs) }.ifEmpty { often() }
            .sortedWith(compareByDescending<RadioLibrary.Artist> { centrality(it, genre) * it.fame.pow(0.5) }.thenBy { it.id })
    }

    fun page(user: String, now: Long = System.currentTimeMillis()): List<Section> {
        val library = library(user)
        val listener = Listener(library, user, now)
        val season = christmas(now)
        val genres = genres(library, listener, season)
        val shown = genres.toSet()
        val artists = artists(library, listener)
        // What the library has most of comes first: an app shows the first few and keeps the others behind Show All.
        val more = library.genres.values.filter { it.songs.size >= MIN_GENRE && it !in shown && (season || !it.christmas) }
            .sortedWith(compareByDescending<RadioLibrary.Genre> { it.songs.size }.thenBy { it.key })
        val faces = Faces(library, listener, artists.mapNotNull { it.artistId })
        return listOf(
            Section("yours", "Made for You", yours(library, listener, user)),
            Section("artists", "Artist Stations", artists),
            Section("genres", "Stations by Genre", genres.map(faces::tile)),
            Section("decades", "Stations by Decade", library.decades.filter { it.value >= MIN_DECADE }.keys.sortedDescending().map(faces::tile)),
            Section("moreGenres", "More Genres", more.map(faces::tile)),
        )
    }

    /**
     * What a page's genres and decades are pictured by: a photo of one of their own artists, one the listener plays
     * before a well-known one, or else a cover. Nobody and no album is on the page twice, and the tiles seen first
     * choose first, so they are to be asked for in the page's order.
     */
    private inner class Faces(private val library: RadioLibrary, private val listener: Listener, shown: List<String>) {
        /** Artists, albums and photos: a library may hold one band as two artists. */
        private val taken = shown.flatMapTo(HashSet()) { id -> listOfNotNull(id, library.artists[id]?.let(::photo)) }
        private val most = listener.artists.values.maxOrNull()?.coerceAtLeast(1.0) ?: 1.0

        fun tile(genre: RadioLibrary.Genre): Tile {
            val own = own(library, genre)
            return tile("genre:${genre.key}", title(genre), "genre", genre.songs, own.associateWith { centrality(it, genre) * it.fame.pow(0.5) })
        }

        fun tile(decade: Int): Tile {
            val songs = decadeSongs(library, decade).map { it.song }
            val own = songs.groupingBy { it.artistId }.eachCount().mapNotNull { (id, count) -> library.artists[id]?.takeIf { count >= FACE_SONGS }?.let { it to count } }.mapNotNull { (artist, count) ->
                val share = count.toDouble() / artist.songs.size
                (artist to share * share * artist.fame.pow(0.5)).takeIf { share >= FACE_BELONGS }
            }.toMap()
            return tile("decade:$decade", "${decade}s", "decade", songs, own)
        }

        private fun tile(id: String, title: String, kind: String, songs: List<Song>, own: Map<RadioLibrary.Artist, Double>): Tile {
            val face = own.entries.map { (artist, weight) -> artist to weight * (1 + 4 * plays(artist)) }
                .sortedWith(compareByDescending<Pair<RadioLibrary.Artist, Double>> { it.second }.thenBy { it.first.id }).map { it.first }
                .firstOrNull { artist -> artist.id !in taken && photo(artist)?.let { it !in taken } == true }
            if (face != null) return Tile(id, title, kind, cover(face), face.id).also { taken.addAll(listOfNotNull(face.id, photo(face))) }
            val named = own.keys.mapTo(HashSet()) { it.id }
            val album = songs.sortedWith(compareByDescending<Song> { it.artistId in named }.thenByDescending { it.listeners }.thenBy { it.pick.id })
                .map { it.pick.albumId }.distinct().firstOrNull { it !in taken }
            return Tile(id, title, kind, album?.also(taken::add)?.let { "al-$it" })
        }

        /** What names the artist's photo, or null where only a cover stands in for one. */
        private fun photo(artist: RadioLibrary.Artist): String? =
            if (ctx.catalog.hasArtistPhoto(artist.id, artist.mbid)) cover(artist).substringAfterLast('_') else null

        /** A song heard once makes nobody's artist. */
        private fun plays(artist: RadioLibrary.Artist) = (listener.artists[artist.id] ?: 0.0).takeIf { it >= FACE_PLAYS }?.let { sqrt(it / most) } ?: 0.0
    }

    private fun cover(artist: RadioLibrary.Artist) = ctx.catalog.artistCoverArt(artist.id, artist.mbid)

    private fun yours(library: RadioLibrary, listener: Listener, user: String): List<Tile> = buildList {
        listener.ranked.firstOrNull()?.let(library.artists::get)?.let { top ->
            val beside = similar(library, top, answer(library, top.id)).keys.sumOf { library.artists.getValue(it).songs.size }
            if (listener.ranked.sumOf { library.artists.getValue(it).songs.size } + beside >= MIN_SONGS) {
                // Not the face of `top`: that one stands right below, on the artist's own station. Nor the album of Keep Going beside it.
                val begun = listener.startedAlbums.maxByOrNull { it.value }?.key
                val best = listener.liked.entries.filter { it.key.pick.albumId != begun }.sortedWith(compareByDescending<Map.Entry<Song, Double>> { it.value }.thenBy { it.key.pick.id }).firstOrNull()?.key
                add(Tile("you", "Your Station", "you", best?.let { "al-${it.pick.albumId}" } ?: cover(top)))
            }
        }
        // It needs nothing of the library's: whoever is new here has played nothing of it yet.
        ctx.serviceSongs.discovery(user)?.let { add(Tile("discovery", "Discovery", "discovery", it)) }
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

    private val initials = Regex("\\b(Edm|Idm|Uk|Us|Dj|Mpb|Ebm|Aor)\\b")
    private val possessive = Regex("'S\\b")
    private fun title(genre: RadioLibrary.Genre) = initials.replace(genre.title) { it.value.uppercase() }.replace(possessive, "'s")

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
