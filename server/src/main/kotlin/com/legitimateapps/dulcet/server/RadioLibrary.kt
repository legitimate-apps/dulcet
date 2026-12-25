package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.api.TopSongs
import com.legitimateapps.dulcet.server.discover.FirstReleases
import com.legitimateapps.dulcet.server.discover.SongTitles
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * What radio stations draw on: one entry per song of the folders an account may read, with the facts
 * a station is made from. Every copy of a song (its single, its album, a collection, a live take) is
 * one entry, so a station cannot play it twice. Holds nothing about any account.
 */
class RadioLibrary private constructor(
    /** Every song fit for a station. */
    val songs: List<Song>,
    /** The song each track is a copy of; a track that is too short, too long or an intro has none. */
    val songOf: Map<String, Song>,
    val artists: Map<String, Artist>,
    /** By [genreKey]. */
    val genres: Map<String, Genre>,
    /** Each album's own copies of its songs. */
    val albumTracks: Map<String, List<Pick>>,
    val albumOf: Map<String, String>,
) {
    class Song(
        val artistId: String, val albumArtistId: String,
        /** How many people listen to it worldwide, rounded so a weekly refresh of the figures seldom moves a station. */
        val listeners: Double,
        /** The year it first came out, or null when the library cannot tell. */
        val year: Int?, val genres: List<String>, val christmas: Boolean,
        /** 1, or less for a live take, demo or remix the library holds no original of. */
        val fit: Double,
        /** Its title for comparing, as [RadioLibrary.name] gives it. */
        val name: String,
    ) { lateinit var pick: Pick }
    /** One playable copy of a song. */
    class Pick(val id: String, val song: Song, val albumId: String, val album: String)
    class Artist(val id: String, val name: String, val mbid: String?, val songs: List<Song>) {
        /** What its best-known songs reach. */
        val fame = fame(songs)
        /** Share of its songs tagged with each genre, less for a song tagged with everything. */
        val genres: Map<String, Double> = HashMap<String, Double>().also { shares ->
            for (song in songs) for (genre in song.genres) shares.merge(genre, tagWeight(song) / songs.size, Double::plus)
        }
        /** The same with the narrower genres in each: Indie Rock is Rock too. */
        private val families: List<Pair<Set<String>, Double>> by lazy { genres.keys.map { words(it).let { wide -> wide to family(wide) } } }
        private fun family(wide: Set<String>) = genres.entries.sumOf { (key, share) -> if (words(key).containsAll(wide)) share else 0.0 }

        /**
         * 1 when no other genre is more this artist's than [genre], less the more another one is. Songs carry
         * several tags, so how many of them are [genre] says little by itself. One that [genre] is a kind of is no other.
         */
        fun atHome(genre: Genre): Double {
            val own = words(genre.key)
            val share = family(own)
            if (share == 0.0) return 0.0
            return share / maxOf(share, families.maxOf { (other, theirs) -> if (own.containsAll(other)) 0.0 else theirs })
        }
    }
    class Genre(val key: String, val title: String, val songs: List<Song>) { val christmas = christmasGenre.containsMatchIn(key) }

    private val rarity: Map<String, Double> by lazy {
        HashMap<String, Int>().also { counts -> artists.values.forEach { a -> a.genres.forEach { (g, share) -> if (share > 0.05) counts.merge(g, 1, Int::plus) } } }
            .mapValues { (_, n) -> log2(1 + artists.size.toDouble() / n) }
    }
    private val taste: Map<String, Map<String, Double>> by lazy {
        artists.mapValues { (_, artist) ->
            val raw = artist.genres.mapValues { (genre, share) -> share * (rarity[genre] ?: 0.0) }
            val length = sqrt(raw.values.sumOf { it * it })
            if (length == 0.0) emptyMap() else raw.mapValues { it.value / length }
        }
    }
    /** How alike two artists' genres are, from 0 to 1; a genre few artists share says more than Rock does. */
    fun likeness(a: String, b: String): Double {
        val one = taste[a] ?: return 0.0
        val two = taste[b] ?: return 0.0
        return one.entries.sumOf { (genre, weight) -> weight * (two[genre] ?: 0.0) }
    }
    fun prepare() { taste.size }
    private val alike = java.util.concurrent.ConcurrentHashMap<String, Map<String, Double>>()
    /** The [many] artists whose genres are most like [artist]'s, with [likeness]; worked out once per library. */
    fun alike(artist: String, many: Int): Map<String, Double> = alike.getOrPut("$many $artist") {
        artists.keys.asSequence().filter { it != artist }.map { it to likeness(artist, it) }.filter { it.second > 0 }
            .sortedWith(compareByDescending<Pair<String, Double>> { it.second }.thenBy { it.first }).take(many).toMap()
    }
    /** Artists by MusicBrainz id. */
    val byMbid: Map<String, List<Artist>> by lazy { artists.values.filter { it.mbid != null }.groupBy { it.mbid!! } }
    /** How many songs each decade holds. */
    val decades: Map<Int, Int> by lazy { songs.mapNotNull { it.year }.groupingBy { it / 10 * 10 }.eachCount() }

    companion object {
        const val LONGEST_SECONDS = 1200.0
        internal val between = Regex("\\b(intro|outro|interlude|skit|commentary|interview)\\b")
        private val versionNote = Regex("\\b(live|remix\\w*|mix|demos?|acoustic|instrumental|karaoke|a ?cappella|unplugged|rehearsal|outtakes?|take \\d+|alternate|session|sessions|re-?recorded|radio edit|edit|version|reprise)\\b")
        /** An edit or a named version is still the song; these are another performance of it. */
        internal val otherTakeNote = Regex("\\b(live|remix\\w*|(?<!original |extended |album |single )mix|demos?|instrumental|karaoke|a ?cappella|unplugged|rehearsal|outtakes?|take \\d+|alternate|sessions?|reprise)\\b")
        internal val liveAlbum = Regex("(\\b(live|recorded) (at|in|from|on)\\b|[(\\[:-] ?live\\b|\\blive$|\\b(unplugged|demos|remixes|instrumentals?|sessions|karaoke)\\b)")
        internal val collection = Regex("\\b(greatest hits|best of|the best|very best|essentials?|collection|anthology|hits|ultimate|definitive|complete|legends?|legendary|great songs|singles|box set|years)\\b")
        /** An album named as a later edition, whose own date is not its songs'. */
        internal val reissue = Regex("\\b(anniversary|remaster(ed)?|reissue|expanded|legacy edition)\\b")
        private val christmasGenre = Regex("\\b(christmas|xmas|holiday)\\b")

        private fun words(genre: String): Set<String> = genre.split(' ').toSet()
        fun genreKey(name: String): String = SongTitles.normalizeName(name)
        internal fun tagWeight(song: Song) = 1 / (1 + 0.08 * (song.genres.size - 1))
        internal fun fame(songs: List<Song>): Double = if (songs.isEmpty()) 0.0 else songs.asSequence().map { it.listeners }.sortedDescending().take(5).sum() / 5

        /** What is left of a title once its notes are cut: "Holiday - Demo", "Holiday (Live)" and "Holiday" are one song. */
        internal fun name(title: String): String {
            val note = title.lastIndexOf(" - ")
            return SongTitles.work(if (note > 0 && versionNote.containsMatchIn(fold(title.substring(note)))) title.substring(0, note) else title)
        }
        internal fun note(title: String): String {
            val at = listOf(title.indexOfAny(charArrayOf('(', '['), 1), title.lastIndexOf(" - ")).filter { it > 0 }.minOrNull() ?: return ""
            return fold(title.substring(at))
        }
        private fun rounded(listeners: Long) = if (listeners <= 0) 0.0 else 2.0.pow((log2(listeners.toDouble()) * 3).roundToInt() / 3.0)

        /** [visible] is the caller's catalog predicate over `track t`. */
        fun read(ctx: ServerContext, visible: String): RadioLibrary {
            class Album(val title: String, val collection: Boolean, val year: Int?, val known: Boolean, val full: Boolean, val live: Boolean, val reissue: Boolean)
            class Row(val id: String, val title: String, val albumId: String, val artistId: String, val albumArtistId: String, val seconds: Double, val year: Int?, val listeners: Long)
            fun year(date: String?) = date?.take(4)?.toIntOrNull()?.takeIf { it >= 1900 }
            val genreNames = HashMap<String, HashMap<String, Int>>()
            val genresOf = HashMap<String, MutableList<String>>()
            val albums = HashMap<String, Album>()
            val artistNames = HashMap<String, Pair<String, String?>>()
            val albumTags = HashMap<String, Pair<String, String>>()
            lateinit var rows: List<Row>
            ctx.db.read {
                val keys = HashMap<String, String>()
                query("SELECT g.track_id,g.genre FROM track_genre g JOIN track t ON t.id=g.track_id WHERE $visible") {
                    val genre = it.string("genre")
                    val key = keys.getOrPut(genre) { genreKey(genre) }
                    if (key.isNotEmpty()) {
                        genreNames.getOrPut(key) { HashMap() }.merge(genre, 1, Int::plus)
                        genresOf.getOrPut(it.string("track_id")) { ArrayList(4) }.let { tags -> if (key !in tags) tags.add(key) }
                    }
                }
                query(
                    """SELECT al.id,al.name,al.album_artist,al.compilation,al.song_count,f.released,f.compilation AS collected FROM album al
                        LEFT JOIN album_first_release f ON al.mbz_album_id<>'' AND f.mbz_album_id=lower(al.mbz_album_id)""",
                ) {
                    val title = fold(it.string("name"))
                    val collected = it.intOrNull("collected")
                    val released = it.stringOrNull("released")?.takeIf { date -> FirstReleases.lastDay(date) != null }
                    albumTags[it.string("id")] = it.string("name") to it.string("album_artist")
                    albums[it.string("id")] = Album(
                        SongTitles.work(it.string("name")), it.bool("compilation") || collected == 1 || (collected == null && collection.containsMatchIn(title)), year(released),
                        released != null, it.int("song_count") >= HomeStorefront.FULL_ALBUM_SONGS, liveAlbum.containsMatchIn(title), reissue.containsMatchIn(title),
                    )
                }
                query("SELECT id,name,lower(mbz_artist_id) AS mbid FROM artist") { artistNames[it.string("id")] = it.string("name") to it.stringOrNull("mbid")?.ifEmpty { null } }
                rows = query(
                    """SELECT t.id,t.title,t.album_id,t.artist_id,t.album_artist_id,t.duration,CAST(t.year AS TEXT) AS released,COALESCE(p.listeners,0) AS listeners
                        FROM track t LEFT JOIN track_popularity p ON p.track_id=t.id WHERE $visible ORDER BY t.album_id,COALESCE(t.disc_no,1),COALESCE(t.track_no,9999),t.id""",
                ) { Row(it.string("id"), it.string("title"), it.string("album_id"), it.string("artist_id"), it.string("album_artist_id"), it.double("duration"), year(it.stringOrNull("released")), it.long("listeners")) }
            }
            val christmasAlbums = rows.groupBy { it.albumId }.filter { (id, songs) ->
                val (name, artist) = albumTags[id] ?: return@filter false
                SeasonalAlbums.isSeasonal(name, artist, songs.flatMap { genresOf[it.id].orEmpty() }.toSet(), songs.map { it.title })
            }.keys
            val songs = ArrayList<Song>()
            val songOf = HashMap<String, Song>()
            val albumTracks = HashMap<String, MutableList<Pick>>()
            class Copy(val row: Row, val album: Album?) { val otherTake: Boolean = album?.live == true || otherTakeNote.containsMatchIn(note(row.title)) }
            rows.asSequence().filter { it.seconds in TopSongs.SHORT_SECONDS..LONGEST_SECONDS && !between.containsMatchIn(fold(it.title)) }
                .map { Copy(it, albums[it.albumId]) }.groupBy { it.row.artistId to name(it.row.title) }.values.forEach { copies ->
                    val best = copies.minWith(
                        compareBy<Copy>({ it.otherTake }, { it.album?.collection ?: true }, { it.row.albumArtistId != it.row.artistId }, { it.album?.full != true })
                            .thenByDescending { it.row.listeners }.thenBy { it.album?.year ?: it.row.year ?: 9999 }.thenBy { it.row.id },
                    )
                    val same = copies.filter { it.otherTake == best.otherTake }
                    // The earliest a copy could have come out. A collection's date says nothing about its songs.
                    val year = same.mapNotNull { copy -> if (copy.album == null || copy.album.collection) null else if (copy.album.known) copy.album.year else if (copy.album.reissue) null else copy.row.year }.minOrNull()
                    val song = Song(
                        best.row.artistId, best.row.albumArtistId, rounded(same.maxOf { it.row.listeners }), year, genresOf[best.row.id].orEmpty(),
                        best.row.albumId in christmasAlbums || SeasonalAlbums.isChristmasSong(best.row.title), if (best.otherTake) 0.2 else 1.0, name(best.row.title),
                    )
                    for (copy in copies) {
                        val pick = Pick(copy.row.id, song, copy.row.albumId, copy.row.albumArtistId + " " + (copy.album?.title ?: copy.row.albumId))
                        if (copy === best) song.pick = pick
                        songOf[copy.row.id] = song
                        albumTracks.getOrPut(copy.row.albumId) { ArrayList() }.add(pick)
                    }
                    songs.add(song)
                }
            val artists = songs.groupBy { it.artistId }.mapNotNull { (id, own) ->
                val (name, mbid) = artistNames[id] ?: return@mapNotNull null
                if (name == VARIOUS_ARTISTS || name == UNKNOWN_ARTIST) null else id to Artist(id, name, mbid, own)
            }.toMap()
            val byGenre = HashMap<String, MutableList<Song>>()
            for (song in songs) for (genre in song.genres) byGenre.getOrPut(genre) { ArrayList() }.add(song)
            val genres = byGenre.mapValues { (key, own) -> Genre(key, genreNames.getValue(key).entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key }).first().key, own) }
            return RadioLibrary(songs, songOf, artists, genres, albumTracks, rows.associate { it.id to it.albumId })
        }
    }
}
