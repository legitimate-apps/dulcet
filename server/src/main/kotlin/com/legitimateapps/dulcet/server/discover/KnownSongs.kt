package com.legitimateapps.dulcet.server.discover

import com.legitimateapps.dulcet.server.SeasonalAlbums
import com.legitimateapps.dulcet.server.UNKNOWN_ARTIST
import com.legitimateapps.dulcet.server.VARIOUS_ARTISTS
import com.legitimateapps.dulcet.server.db.Db
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

/**
 * The songs most people know an artist for, as Deezer lists them, for the artists held here. Kept for a month in a table
 * of its own, also when Deezer doesn't know the artist, so that a restart asks nothing again. Only the artist's name goes out.
 */
class KnownSongs(private val db: Db, private val deezer: DeezerClient, private val clock: () -> Long = System::currentTimeMillis) {
    init { db.write { execute("CREATE TABLE IF NOT EXISTS artist_known_songs(artist_id TEXT PRIMARY KEY, asked INTEGER NOT NULL, titles TEXT NOT NULL) WITHOUT ROWID") } }

    /** Titles as Deezer spells them, best known first; empty when it wasn't asked or doesn't know the artist. */
    fun of(artistId: String): List<String> = db.read { string("SELECT titles FROM artist_known_songs WHERE artist_id=?", artistId) }
        ?.let { Json.parseToJsonElement(it).jsonArray.map { title -> title.jsonPrimitive.content } }.orEmpty()

    /** Artists of [among], or all, to ask about, those with the most songs first. One song has no order to find. */
    fun due(among: List<String>? = null): List<String> = db.read {
        val which = among?.let { "ar.id IN (${it.joinToString(",") { "?" }}) AND" }.orEmpty()
        query(
            """SELECT ar.id FROM artist ar LEFT JOIN artist_known_songs k ON k.artist_id=ar.id
                WHERE $which ar.song_count>1 AND ar.name NOT IN (?,?) AND (k.asked IS NULL OR k.asked<?) ORDER BY ar.song_count DESC,ar.id""",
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
        val titles = theirs(name, held("t.title"), held("t.album"))
        db.write { execute("INSERT OR REPLACE INTO artist_known_songs(artist_id,asked,titles) VALUES(?,?,?)", artistId, clock(), JsonArray(titles.map(::JsonPrimitive)).toString()) }
    }

    /**
     * The list of the artist who is ours, or nothing. Artists share names, and a wrong list is worse than none, so
     * enough of the songs and albums held here must be theirs: two, or more where more is held.
     */
    internal suspend fun theirs(name: String, songs: List<String>, albums: List<String>): List<String> {
        val held = songs.filterNot(SeasonalAlbums::isChristmasSong).mapTo(HashSet(), SongTitles::song) - ANYBODYS
        val records = albums.mapTo(HashSet(), SongTitles::album) - ANYBODYS
        val enough = (held.size / 10).coerceIn(2, 5)
        var found = emptyList<String>()
        var most = 0
        for (id in deezer.artistsCalled(name).take(NAMESAKES)) {
            val titles = deezer.knownSongs(id)
            var same = titles.mapTo(HashSet(), SongTitles::song).count { it in held }
            if (same == 0) continue
            if (same < enough) same += deezer.albumNames(id).mapTo(HashSet(), SongTitles::album).count { it in records }
            if (same >= enough && same > most) { found = titles; most = same }
            if (most >= SURE) break
        }
        return found
    }

    private companion object {
        const val KEPT = 30 * DiscoverCache.DAY
        const val NAMESAKES = 3
        const val SURE = 8
        /** Names of songs and records that say nothing about whose they are. */
        val ANYBODYS = listOf("Intro", "Outro", "Interlude", "Prelude", "Skit", "Untitled", "Live", "Greatest Hits", "Best Of", "The Best Of", "Christmas", "Demo", "Demos", "Singles", "EP")
            .flatMapTo(HashSet()) { listOf(SongTitles.song(it), SongTitles.album(it)) }
    }
}
