package com.legitimateapps.dulcet.server.scan

import com.legitimateapps.dulcet.server.UNKNOWN_ALBUM
import com.legitimateapps.dulcet.server.UNKNOWN_ARTIST
import com.legitimateapps.dulcet.server.VARIOUS_ARTISTS
import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.discover.mbidOrNull
import com.legitimateapps.dulcet.server.fold
import java.util.UUID

// Pair before comparing names. A legacy lead id alone says nothing about a list of credits.
private fun pairs(display: String, ids: String?): List<Pair<String, String>> {
    if (ids.isNullOrBlank()) return emptyList()
    val names = display.split(TrackInfo.DISPLAY_JOIN)
    val values = ids.split(';')
    if (values.size != names.size || UNKNOWN_ARTIST in names) return emptyList()
    // Some taggers put a store's id, or several ids in one, where MusicBrainz's belongs. Neither says who somebody is.
    return names.indices.mapNotNull { i ->
        if (names[i].equals(VARIOUS_ARTISTS, ignoreCase = true)) null
        else mbidOrNull(values[i].trim())?.let { TrackInfo.artistName(names[i]) to it }
    }
}

private fun Db.Row.pairs() =
    pairs(string("artist"), stringOrNull("mbz_artist_ids") ?: stringOrNull("mbz_artist_id")) +
    pairs(string("album_artist"), stringOrNull("mbz_album_artist_ids") ?: stringOrNull("mbz_album_artist_id"))

/** Keep only distinct pairings across parts of a first import. Most names need no second look. */
internal class ArtistTags {
    private val ids = HashMap<String, MutableSet<String>>()

    private fun add(tags: List<Pair<String, String>>) {
        for ((name, id) in tags) ids.getOrPut(name) { HashSet() }.add(id)
    }

    fun add(track: TrackInfo) {
        add(pairs(track.artistDisplay, track.mbzArtistIds))
        add(pairs(track.albumArtistDisplay, track.mbzAlbumArtistIds))
    }

    fun read(db: Db.Session) {
        db.query("""SELECT DISTINCT artist,album_artist,mbz_artist_ids,mbz_artist_id,mbz_album_artist_ids,mbz_album_artist_id
            FROM track WHERE mbz_artist_ids IS NOT NULL OR mbz_album_artist_ids IS NOT NULL OR mbz_artist_id IS NOT NULL OR mbz_album_artist_id IS NOT NULL""") { add(it.pairs()) }
    }

    private val aliases by lazy {
        val sameId = ids.keys.filter { ids.getValue(it).size == 1 }.groupBy { ids.getValue(it).single() }
        buildMap<String, String> {
            for (group in sameId.values) if (group.size > 1) {
                val first = group.min()
                for (name in group) put(name, first)
            }
        }
    }

    fun candidates() = ids.filterValues { it.size > 1 }.keys + aliases.keys

    private data class Member(val track: String, val role: String, val position: Int, val old: String, val name: String,
                              val album: String?, val tag: String?)

    private data class Group(val name: String, val tag: String? = null, val primary: Boolean = true)

    private fun groups(name: String, credits: List<Member>): Map<Group, List<Member>> {
        val main = Group(aliases[name] ?: name)
        if (ids[name].orEmpty().size < 2) return mapOf(main to credits)
        // A song can credit the same person as both performer and album artist. Count it once.
        val songs = credits.filter { it.role != "composer" }.distinctBy { it.track }
        val whole = songs.filter { it.album != null }.groupBy { it.album }.values.mapNotNull { album ->
            album.map { it.tag }.distinct().singleOrNull()
        }.toSet()
        if (whole.size < 2) return mapOf(main to credits)
        val counts = songs.groupingBy { it.tag }.eachCount()
        val largest = whole.minWith(compareBy<String> { -counts.getValue(it) }.thenBy { it })
        return credits.groupBy {
            val tag = it.tag?.takeIf { id -> id in whole } ?: largest
            Group(name, tag, tag == largest)
        }
    }

    fun resolve(db: Db.Session, relationships: Relationships, upgrade: Boolean): Map<String, String> = with(db) {
        val names = candidates().toMutableSet()
        val existing = query("SELECT DISTINCT artist_id,name FROM track_artist") {
            val raw = it.string("name")
            val name = TrackInfo.artistName(raw)
            if (upgrade && name != fold(raw)) names.add(name)
            it.string("artist_id") to name
        }.distinct()
        // Also reconsider an old split or alias when the last tag supporting it went away.
        val byName = existing.groupBy({ it.second }, { it.first })
        names.addAll(byName.filterValues { it.size > 1 }.keys)
        for (group in existing.groupBy({ it.first }, { it.second }).values) if (group.size > 1) names.addAll(group)
        if (names.isEmpty()) return@with emptyMap()
        val members = names.flatMap { byName[it].orEmpty() }.distinct().flatMap { old ->
            query("""SELECT c.*,t.artist,t.album_artist,t.album,t.mbz_album_id,t.mbz_artist_ids,t.mbz_artist_id,
                t.mbz_album_artist_ids,t.mbz_album_artist_id,a.inherited FROM track_artist c JOIN track t ON t.id=c.track_id
                LEFT JOIN track_album_credit a ON a.track_id=t.id
                WHERE c.artist_id=?""", old) {
                val name = TrackInfo.artistName(it.string("name"))
                val tag = it.pairs().filter { pair -> pair.first == name }.map { pair -> pair.second }.distinct().singleOrNull()
                // A provisional compilation can change as more songs arrive. Use the original album credit.
                val display = it.string(if (it.bool("inherited")) "artist" else "album_artist")
                val album = if (ids[name].orEmpty().size < 2) null else it.stringOrNull("mbz_album_id")
                    ?: it.string("album").takeUnless { title -> title == UNKNOWN_ALBUM }
                        ?.let { title -> TrackInfo.namedAlbumId(display.split(TrackInfo.DISPLAY_JOIN), title) }
                Member(it.string("track_id"), it.string("role"), it.int("position"), old, name, album, tag)
            }
        }
        val parts = LinkedHashMap<Group, MutableList<Member>>()
        for ((name, credits) in members.groupBy { it.name }) {
            for ((group, part) in groups(name, credits)) parts.getOrPut(group) { ArrayList() }.addAll(part)
        }
        // The name key follows the larger share. Once both people exist, keep their public
        // ids even if the balance tips and only the untagged songs need to move.
        val previous = query("SELECT id,mbz_artist_id FROM artist") { it.string("id") to it.stringOrNull("mbz_artist_id")?.lowercase() }.toMap()
        val taken = HashSet<String>()
        val confirmed = HashMap<String, String>()
        val moves = HashMap<String, MutableList<Pair<Member, String>>>()
        for ((group, credits) in parts.entries.sortedWith(compareBy({ !it.key.primary }, { -it.value.size }, { it.key.name }, { it.key.tag }))) {
            val counts = credits.groupingBy { it.old }.eachCount()
            val id = counts.keys.filter { it !in taken }.minWithOrNull(compareBy<String>(
                { it !in previous }, { group.tag != null && previous[it] != group.tag }, { -counts.getValue(it) }, { it }
            )) ?: UUID.randomUUID().toString()
            taken.add(id)
            if (group.tag != null) confirmed[id] = group.tag
            if (group.primary) for (name in credits.map { it.name }.distinct()) {
                execute("""INSERT INTO api_group_identity VALUES('artist',?,?)
                    ON CONFLICT(type,key) DO UPDATE SET id=excluded.id WHERE id<>excluded.id""", TrackInfo.artistId(name), id)
            }
            for (credit in credits) if (id != credit.old) moves.getOrPut(credit.track) { ArrayList() }.add(credit to id)
        }
        for ((track, changes) in moves) {
            relationships.song(track)
            for ((credit, id) in changes) {
                relationships.artist(id)
                execute("UPDATE OR REPLACE track_artist SET artist_id=? WHERE track_id=? AND role=? AND position=?", id, track, credit.role, credit.position)
            }
            val artist = changes.firstOrNull { it.first.role == "artist" && it.first.position == 0 }?.second
            val album = changes.firstOrNull { it.first.role == "albumartist" && it.first.position == 0 }?.second
            // One track revision also covers a change to a featured credit.
            execute("UPDATE track SET artist_id=COALESCE(?,artist_id),album_artist_id=COALESCE(?,album_artist_id) WHERE id=?", artist, album, track)
        }
        confirmed
    }
}
