package com.legitimateapps.dulcet.server.discover

import com.legitimateapps.dulcet.server.SeasonalAlbums
import com.legitimateapps.dulcet.server.UNKNOWN_ARTIST
import com.legitimateapps.dulcet.server.VARIOUS_ARTISTS
import com.legitimateapps.dulcet.server.db.Db
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

/** A song as Deezer lists it. [rank], up to about a million, says how much it is played, and unlike a place on the list it compares songs of different artists. */
class KnownSong(val title: String, val rank: Int, val seconds: Int? = null)

/** What Deezer has of the artist who is ours: [photo] names their picture there. */
internal class KnownArtist(val songs: List<KnownSong>, val photo: String?)

/**
 * The songs most people know an artist for, as Deezer lists them, for the artists held here. Kept for a month in a table
 * of its own, also when Deezer doesn't know the artist, so that a restart asks nothing again. Only the artist's name goes out.
 */
class KnownSongs(private val db: Db, private val deezer: DeezerClient, private val clock: () -> Long = System::currentTimeMillis) {
    init {
        db.write {
            execute("CREATE TABLE IF NOT EXISTS artist_known_songs(artist_id TEXT PRIMARY KEY, asked INTEGER NOT NULL, titles TEXT NOT NULL) WITHOUT ROWID")
            // The ranks of the titles, in their order. The version before writes a row without them, which makes the artist due again.
            val columns = query("PRAGMA table_info(artist_known_songs)") { it.string("name") }
            if ("ranks" !in columns) execute("ALTER TABLE artist_known_songs ADD COLUMN ranks TEXT")
            // The name of the artist's picture at Deezer: '' for none, and NULL where nobody looked.
            if ("photo" !in columns) execute("ALTER TABLE artist_known_songs ADD COLUMN photo TEXT")
        }
    }

    /** Titles as Deezer spells them, best known first; empty when it wasn't asked or doesn't know the artist. */
    fun of(artistId: String): List<String> = db.read { string("SELECT titles FROM artist_known_songs WHERE artist_id=?", artistId) }
        ?.let { Json.parseToJsonElement(it).jsonArray.map { title -> title.jsonPrimitive.content } }.orEmpty()

    /** The same list with each song's rank; empty also while only the titles are known. */
    fun ranked(artistId: String): List<KnownSong> = db.read { query("SELECT titles,ranks FROM artist_known_songs WHERE artist_id=? AND ranks IS NOT NULL", artistId) { it.string("titles") to it.string("ranks") } }.firstOrNull()
        ?.let { (titles, ranks) -> Json.parseToJsonElement(titles).jsonArray.zip(Json.parseToJsonElement(ranks).jsonArray) { title, rank -> KnownSong(title.jsonPrimitive.content, rank.jsonPrimitive.int) } }.orEmpty()

    /** For each artist whose ranks were asked for, whether Deezer knows them. Kept in memory: the lists are long, and a page asks for this every time. */
    private val answered by lazy {
        java.util.concurrent.ConcurrentHashMap(db.read { query("SELECT artist_id,titles<>'[]' AS listed FROM artist_known_songs WHERE ranks IS NOT NULL") { it.string("artist_id") to it.bool("listed") } }.toMap())
    }

    /** Whether the artist's songs can have ranks. */
    fun isListed(artistId: String): Boolean = answered[artistId] == true

    /** Whether ranks are in for nearly all artists here, those Deezer doesn't know included: enough to compare the whole library by them. */
    fun rankedThroughout(): Boolean {
        val artists = db.read { query("SELECT ar.id FROM artist ar WHERE $ASKABLE", VARIOUS_ARTISTS, UNKNOWN_ARTIST) { it.string("id") } }
        return artists.count { answered.containsKey(it) } * 100 >= artists.size * THROUGHOUT
    }

    /** The name of the artist's picture at Deezer. [mbid] stands in where only that is known of an artist held here. */
    fun photo(artistId: String?, mbid: String?): String? = db.read {
        string("SELECT k.photo FROM artist ar JOIN artist_known_songs k ON k.artist_id=ar.id WHERE (ar.id=? OR lower(ar.mbz_artist_id)=?) AND k.photo<>'' ORDER BY ar.id IS NOT ?,ar.song_count DESC LIMIT 1", artistId, mbid?.lowercase(), artistId)
    }

    /** Artists Deezer knows, asked about before their picture was kept; those with albums first. */
    fun withoutPhotoAnswer(): List<String> = db.read {
        query("SELECT ar.id FROM artist ar JOIN artist_known_songs k ON k.artist_id=ar.id WHERE $ASKABLE AND k.titles<>'[]' AND k.photo IS NULL ORDER BY ar.album_count=0,ar.song_count DESC,ar.id", VARIOUS_ARTISTS, UNKNOWN_ARTIST) { it.string("id") }
    }

    /** Artists of [among], or all, to ask about, those with the most songs first. */
    fun due(among: List<String>? = null): List<String> = db.read {
        val which = among?.let { "ar.id IN (${it.joinToString(",") { "?" }}) AND" }.orEmpty()
        query(
            """SELECT ar.id FROM artist ar LEFT JOIN artist_known_songs k ON k.artist_id=ar.id
                WHERE $which $ASKABLE AND (k.ranks IS NULL OR k.asked<?) ORDER BY ar.song_count DESC,ar.id""",
            *among.orEmpty().toTypedArray(), VARIOUS_ARTISTS, UNKNOWN_ARTIST, stale(),
        ) { it.string("id") }
    }

    /** Answers from before this are asked for again: a month, and none from December stays past the holidays. */
    private fun stale(): Long {
        val now = java.time.Instant.ofEpochMilli(clock()).atZone(java.time.ZoneOffset.UTC)
        val holidaysOver = now.toLocalDate().withDayOfYear(6).atStartOfDay(now.zone).toInstant().toEpochMilli()
        return maxOf(clock() - KEPT, holidaysOver.takeIf { it <= clock() } ?: 0)
    }

    /** Asks Deezer about one artist. Throws when it doesn't answer; what was known then stays. */
    suspend fun ask(artistId: String) {
        val name = db.read { string("SELECT name FROM artist WHERE id=?", artistId) } ?: return
        fun held(what: String) = db.read {
            query("SELECT DISTINCT $what AS name FROM track_artist a JOIN track t ON t.id=a.track_id WHERE a.artist_id=? AND a.role='artist'", artistId) { it.string("name") }
        }
        val lengths = db.read { query("SELECT t.title,t.duration FROM track_artist a JOIN track t ON t.id=a.track_id WHERE a.artist_id=? AND a.role='artist'", artistId) { it.string("title") to it.double("duration") } }
        keep(artistId, theirs(name, held("t.title"), held("t.album"), lengths))
    }

    /** Many artists have a "Little Things": where one title is all there is to go by, a face also takes a song of the same length. */
    private fun oneOfOurs(known: List<KnownSong>, held: Set<String>, lengths: List<Pair<String, Double>>): Boolean = known.any { song ->
        val title = SongTitles.song(song.title)
        song.seconds != null && title in held && lengths.any { (name, seconds) -> SongTitles.song(name) == title && kotlin.math.abs(seconds - song.seconds) <= SAME_LENGTH }
    }
    private fun keep(artistId: String, found: KnownArtist) = keep(artistId, found.songs, found.photo.orEmpty())
    internal fun keep(artistId: String, songs: List<KnownSong>, photo: String? = null) {
        db.write { execute("INSERT OR REPLACE INTO artist_known_songs(artist_id,asked,titles,ranks,photo) VALUES(?,?,?,?,?)", artistId, clock(), JsonArray(songs.map { JsonPrimitive(it.title) }).toString(), JsonArray(songs.map { JsonPrimitive(it.rank) }).toString(), photo) }
        answered[artistId] = songs.isNotEmpty()
    }

    /**
     * What Deezer has of the artist who is ours, or nothing. Artists share names, and a wrong list or face is worse than none, so
     * enough of the songs and albums held here must be theirs: two, or more where more is held. Where one song is held, it and the name are all there is to go by.
     */
    internal suspend fun theirs(name: String, songs: List<String>, albums: List<String>, lengths: List<Pair<String, Double>> = emptyList()): KnownArtist {
        val held = songs.filterNot(SeasonalAlbums::isChristmasSong).mapTo(HashSet(), SongTitles::song) - ANYBODYS
        val records = albums.mapTo(HashSet(), SongTitles::album) - ANYBODYS
        val enough = if (held.size == 1) 1 else (held.size / 10).coerceIn(2, 5)
        var found = KnownArtist(emptyList(), null)
        var most = 0
        for (artist in deezer.artistsCalled(name).take(NAMESAKES)) {
            val known = deezer.knownSongs(artist.id)
            var same = known.mapTo(HashSet()) { SongTitles.song(it.title) }.count { it in held }
            if (same == 0) continue
            if (same < enough) same += deezer.albumNames(artist.id).mapTo(HashSet(), SongTitles::album).count { it in records }
            if (same >= enough && same > most) { found = KnownArtist(known, artist.picture.takeIf { same > 1 || oneOfOurs(known, held, lengths) }); most = same }
            if (most >= SURE) break
        }
        return found
    }

    private companion object {
        const val KEPT = 30 * DiscoverCache.DAY
        /** Seconds two copies of one song may differ by. */
        const val SAME_LENGTH = 3
        const val NAMESAKES = 3
        const val SURE = 8
        /** Percent. */
        const val THROUGHOUT = 95
        const val ASKABLE = "ar.song_count>0 AND ar.name NOT IN (?,?)"
        /** Names of songs and records that say nothing about whose they are. */
        val ANYBODYS = listOf("Intro", "Outro", "Interlude", "Prelude", "Skit", "Untitled", "Live", "Greatest Hits", "Best Of", "The Best Of", "Christmas", "Demo", "Demos", "Singles", "EP")
            .flatMapTo(HashSet()) { listOf(SongTitles.song(it), SongTitles.album(it)) }
    }
}
