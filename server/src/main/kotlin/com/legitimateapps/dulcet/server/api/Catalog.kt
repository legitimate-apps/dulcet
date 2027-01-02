package com.legitimateapps.dulcet.server.api

import com.legitimateapps.dulcet.server.db.Db
import java.time.Instant

/**
 * Reads catalog rows joined with one user's annotations and My Library membership and maps them to
 * OpenSubsonic `Child`, `AlbumID3` and `ArtistID3` elements. Field names follow the OpenSubsonic
 * spec; the extra `dulcetInLibrary` flag is the `dulcetLibrary` extension's membership marker.
 */
class Catalog(private val db: Db, private val access: com.legitimateapps.dulcet.server.auth.AccountAccess) {
    /** The version of an artist's Connections photo by its id here and its MusicBrainz id (see [com.legitimateapps.dulcet.server.integrations.Integrations.artistImageVersion]); null when there is none. */
    @Volatile var artistImageVersion: (String, String?) -> String? = { _, _ -> null }

    /** Whether there is a photo of the artist, and not only a cover to stand in for one. */
    fun hasArtistPhoto(id: String, musicBrainzId: String?): Boolean = artistImageVersion(id, musicBrainzId?.takeIf(String::isNotBlank)) != null

    /** An artist's `coverArt` id: `ar-<id>`, plus `_<version>` once a Connections photo is known, so the id changes
     * when the picture behind it does (as Navidrome's `ar-<id>_<updated>` does). [Artwork] accepts both forms. */
    fun artistCoverArt(id: String, musicBrainzId: String?): String =
        "ar-$id" + (artistImageVersion(id, musicBrainzId?.takeIf(String::isNotBlank))?.let { "_$it" } ?: "")


    // ---- songs -------------------------------------------------------------------------------

    private val songSelect = """
        SELECT t.id, t.path, t.title, t.sort_title, t.album, t.album_id, t.artist, t.artist_id, t.album_artist, t.album_artist_id,
               t.track_no, t.disc_no, t.year, t.release_date, t.genre, t.duration, t.bitrate, t.sample_rate, t.channels, t.bit_depth,
               t.suffix, t.content_type, t.size, t.created, t.mbz_recording_id, t.mbz_track_id, t.has_embedded_art, t.comment, t.bpm,
               ${com.legitimateapps.dulcet.server.media.EFFECTIVE_GAINS}, t.codec,
               a.starred AS u_starred, a.rating AS u_rating, a.play_count AS u_play_count, a.played AS u_played,
               li.added AS u_added, al.art_track_id AS al_art_track, al.folder_art AS al_folder_art
        FROM track t
        LEFT JOIN annotation a ON a.user_id = ? AND a.item_type = 'song' AND a.item_id = t.id
        LEFT JOIN library_item li ON li.user_id = ? AND li.item_type = 'song' AND li.item_id = t.id
        LEFT JOIN album al ON al.id = t.album_id
    """.trimIndent()

    fun songs(userId: String, where: String = "1=1", args: List<Any?> = emptyList(), order: String = "t.album, t.disc_no, t.track_no, t.path", limit: Int = -1, offset: Int = 0, elementName: String = "song"): List<Node> {
        val rows = db.read {
            query("$songSelect WHERE ($where) AND ${access.catalogPredicate(userId,"track","t")} ORDER BY $order LIMIT ? OFFSET ?", userId, userId, *args.toTypedArray(), limit, offset) { SongRow.from(it) }
        }
        return songNodes(rows, elementName)
    }

    fun countSongs(userId: String, where: String = "1=1", args: List<Any?> = emptyList()): Long = db.read {
        long("SELECT COUNT(*) FROM track t WHERE ($where) AND ${access.catalogPredicate(userId, "track", "t")}", *args.toTypedArray())
    }

    fun song(userId: String, id: String, elementName: String = "song"): Node? = songs(userId, "t.id = ?", listOf(id), elementName = elementName).firstOrNull()

    /** Songs in a given id order (playlists, queues), skipping ids that no longer exist. */
    fun songsById(userId: String, ids: List<String>, elementName: String = "entry"): List<Node> {
        if (ids.isEmpty()) return emptyList()
        val byId = ids.distinct().chunked(500).flatMap { chunk ->
            songs(userId, "t.id IN (${chunk.joinToString(",") { "?" }})", chunk, elementName = elementName)
        }.associateBy { it["id"] as String }
        return ids.mapNotNull { id -> byId[id] }
    }


    class SongRow(val values: Map<String, Any?>) {
        operator fun get(key: String): Any? = values[key]
        val id: String get() = values["id"] as String

        companion object {
            private val COLUMNS = listOf(
                "id", "path", "title", "sort_title", "album", "album_id", "artist", "artist_id", "album_artist", "album_artist_id",
                "track_no", "disc_no", "year", "release_date", "genre", "duration", "bitrate", "sample_rate", "channels", "bit_depth",
                "suffix", "content_type", "size", "created", "mbz_recording_id", "mbz_track_id", "has_embedded_art", "comment", "bpm",
                "effective_track_gain", "effective_track_peak", "effective_album_gain", "effective_album_peak", "u_starred", "u_rating", "u_play_count", "u_played",
                "u_added", "al_art_track", "al_folder_art", "codec",
            )
            private val INTS = setOf("track_no", "disc_no", "year", "bitrate", "sample_rate", "channels", "bit_depth", "bpm", "u_rating", "u_play_count")
            private val LONGS = setOf("size", "created", "u_starred", "u_played", "u_added")
            private val DOUBLES = setOf("duration", "effective_track_gain", "effective_track_peak", "effective_album_gain", "effective_album_peak")

            fun from(row: Db.Row): SongRow = SongRow(
                COLUMNS.associateWith { column ->
                    when (column) {
                        in INTS -> row.intOrNull(column)
                        in LONGS -> row.longOrNull(column)
                        in DOUBLES -> row.doubleOrNull(column)
                        "has_embedded_art" -> row.bool(column)
                        else -> row.stringOrNull(column)
                    }
                },
            )
        }
    }

    private fun songNodes(rows: List<SongRow>, elementName: String): List<Node> {
        if (rows.isEmpty()) return emptyList()
        val ids = rows.map { it.id }
        val atmos = HashSet<String>()
        val credits = HashMap<String, MutableList<Triple<String, String, String>>>()
        val genres = HashMap<String, MutableList<String>>()
        db.read {
            ids.chunked(500).forEach { chunk ->
                val marks = chunk.joinToString(",") { "?" }
                query("SELECT track_id FROM atmos_track WHERE track_id IN ($marks)", *chunk.toTypedArray()) { atmos.add(it.string("track_id")) }
                query("SELECT track_id, role, artist_id, name FROM track_artist WHERE track_id IN ($marks) ORDER BY position", *chunk.toTypedArray()) {
                    credits.getOrPut(it.string("track_id")) { ArrayList() }.add(Triple(it.string("role"), it.string("artist_id"), it.string("name")))
                }
                query("SELECT track_id, genre FROM track_genre WHERE track_id IN ($marks)", *chunk.toTypedArray()) {
                    genres.getOrPut(it.string("track_id")) { ArrayList() }.add(it.string("genre"))
                }
            }
        }
        return rows.map { row -> songNode(row, elementName, credits[row.id].orEmpty(), genres[row.id].orEmpty()).apply { if (row.id in atmos) this["atmos"] = true } }
    }

    private fun songNode(r: SongRow, elementName: String, credits: List<Triple<String, String, String>>, genres: List<String>): Node = Node(elementName).apply {
        this["id"] = r.id
        this["parent"] = r["album_id"]
        this["isDir"] = false
        this["title"] = r["title"]
        this["album"] = r["album"]
        this["artist"] = r["artist"]
        this["track"] = r["track_no"]
        this["year"] = r["year"]
        this["genre"] = r["genre"]
        this["coverArt"] = com.legitimateapps.dulcet.server.media.songCoverArt(r.id, r["album_id"] as String, r["has_embedded_art"] == true, ownPictures())
        this["size"] = r["size"]
        this["contentType"] = r["content_type"]
        this["suffix"] = r["suffix"]
        this["duration"] = ((r["duration"] as Double?) ?: 0.0).toInt()
        this["bitRate"] = r["bitrate"]
        this["path"] = r["path"]
        this["discNumber"] = r["disc_no"]
        this["created"] = iso(r["created"] as Long?)
        this["albumId"] = r["album_id"]
        this["artistId"] = r["artist_id"]
        this["type"] = "music"
        this["isVideo"] = false
        (r["u_played"] as Long?)?.takeIf { it > 0 }?.let { this["played"] = iso(it) }
        this["bpm"] = r["bpm"] ?: 0
        this["comment"] = r["comment"] ?: ""
        this["sortName"] = r["sort_title"] ?: ""
        this["mediaType"] = "song"
        this["musicBrainzId"] = r["mbz_recording_id"] ?: ""
        genres.forEach { genre -> add("genres") { this["name"] = genre } }
        child("replayGain") {
            r["effective_track_gain"]?.let { this["trackGain"] = it }
            r["effective_album_gain"]?.let { this["albumGain"] = it }
            r["effective_track_peak"]?.let { this["trackPeak"] = it }
            r["effective_album_peak"]?.let { this["albumPeak"] = it }
        }
        this["channelCount"] = r["channels"]
        this["samplingRate"] = r["sample_rate"]
        this["bitDepth"] = r["bit_depth"] ?: 0
        credits.filter { it.first == "artist" }.forEach { (_, id, name) -> add("artists") { this["id"] = id; this["name"] = name } }
        this["displayArtist"] = r["artist"]
        credits.filter { it.first == "albumartist" }.forEach { (_, id, name) -> add("albumArtists") { this["id"] = id; this["name"] = name } }
        this["displayAlbumArtist"] = r["album_artist"]
        credits.filter { it.first == "composer" }.forEach { (_, id, name) ->
            add("contributors") { this["role"] = "composer"; child("artist") { this["id"] = id; this["name"] = name } }
        }
        this["displayComposer"] = credits.filter { it.first == "composer" }.joinToString(" • ") { it.third }
        this["explicitStatus"] = ""
        (r["u_starred"] as Long?)?.let { this["starred"] = iso(it) }
        (r["u_rating"] as Int?)?.takeIf { it > 0 }?.let { this["userRating"] = it }
        this["playCount"] = (r["u_play_count"] as Int?) ?: 0
        if (r["u_added"] != null) this["dulcetInLibrary"] = true
    }

    /** The albums whose songs are known to hold different pictures ([com.legitimateapps.dulcet.server.media.SongPictures]). */
    @Volatile internal var ownPictures: () -> Set<String> = { emptySet() }

    // ---- albums ------------------------------------------------------------------------------

    private val albumSelect = """
        SELECT al.*, a.starred AS u_starred, a.rating AS u_rating, a.play_count AS u_play_count, a.played AS u_played, li.added AS u_added
        FROM album al
        LEFT JOIN annotation a ON a.user_id = ? AND a.item_type = 'album' AND a.item_id = al.id
        LEFT JOIN library_item li ON li.user_id = ? AND li.item_type = 'album' AND li.item_id = al.id
    """.trimIndent()

    fun albums(userId: String, where: String = "1=1", args: List<Any?> = emptyList(), order: String = "al.name_order, al.id", limit: Int = -1, offset: Int = 0, elementName: String = "album", legacyChild: Boolean = false): List<Node> {
        data class AlbumRow(val v: Map<String, Any?>)
        val unrestricted = access.isUnrestricted(userId) && access.sourceIds(userId).isNotEmpty()
        val albumProjection = if (unrestricted) {
            "SELECT al.*, al.song_count AS visible_count, al.duration AS visible_duration"
        } else {
            "SELECT al.*, (SELECT COUNT(*) FROM track vt WHERE vt.album_id=al.id AND ${access.catalogPredicate(userId,"track","vt")}) AS visible_count, (SELECT COALESCE(SUM(vt.duration),0) FROM track vt WHERE vt.album_id=al.id AND ${access.catalogPredicate(userId,"track","vt")}) AS visible_duration"
        }
        val rows = db.read {
            query("${albumSelect.replace("SELECT al.*", albumProjection)} WHERE ($where) AND ${access.catalogPredicate(userId,"album","al")} ORDER BY $order LIMIT ? OFFSET ?", userId, userId, *args.toTypedArray(), limit, offset) { row ->
                AlbumRow(
                    mapOf(
                        "id" to row.string("id"), "name" to row.string("name"), "sort_name" to row.string("sort_name"),
                        "album_artist" to row.string("album_artist"), "artist_id" to row.string("artist_id"), "year" to row.intOrNull("year"),
                        "genre" to row.stringOrNull("genre"), "compilation" to row.bool("compilation"), "song_count" to row.int("visible_count"),
                        "duration" to row.double("visible_duration"), "created" to row.long("created"), "mbz" to row.stringOrNull("mbz_album_id"),
                        "u_starred" to row.longOrNull("u_starred"), "u_rating" to row.intOrNull("u_rating"), "u_play_count" to row.intOrNull("u_play_count"),
                        "u_played" to row.longOrNull("u_played"), "u_added" to row.longOrNull("u_added"),
                    ),
                )
            }
        }
        if (rows.isEmpty()) return emptyList()
        val ids = rows.map { it.v["id"] as String }
        val artists = HashMap<String, MutableList<Pair<String, String>>>()
        val genres = HashMap<String, MutableSet<String>>()
        val discs = HashMap<String, MutableMap<Int, String?>>()
        val released = HashMap<String, java.time.LocalDate>()
        db.read {
            ids.chunked(500).forEach { chunk ->
                val marks = chunk.joinToString(",") { "?" }
                query("SELECT album_id, artist_id, name FROM album_artist WHERE album_id IN ($marks) ORDER BY position", *chunk.toTypedArray()) {
                    artists.getOrPut(it.string("album_id")) { ArrayList() }.add(it.string("artist_id") to it.string("name"))
                }
                query("SELECT DISTINCT t.album_id, g.genre FROM track t JOIN track_genre g ON g.track_id = t.id WHERE t.album_id IN ($marks) AND ${access.catalogPredicate(userId,"track","t")}", *chunk.toTypedArray()) {
                    genres.getOrPut(it.string("album_id")) { LinkedHashSet() }.add(it.string("genre"))
                }
                query("SELECT album_id, MAX(release_date) AS released FROM track t WHERE album_id IN ($marks) AND length(release_date)=10 AND ${access.catalogPredicate(userId,"track","t")} GROUP BY album_id", *chunk.toTypedArray()) {
                    com.legitimateapps.dulcet.server.fullDate(it.string("released"))?.let { date -> released[it.string("album_id")] = date }
                }
                query("SELECT album_id, disc_no, MAX(disc_subtitle) AS sub FROM track t WHERE album_id IN ($marks) AND ${access.catalogPredicate(userId,"track","t")} AND disc_no IS NOT NULL GROUP BY album_id, disc_no", *chunk.toTypedArray()) {
                    discs.getOrPut(it.string("album_id")) { sortedMapOf() }[it.int("disc_no")] = it.stringOrNull("sub")
                }
            }
        }
        return rows.map { row ->
            val v = row.v
            val id = v["id"] as String
            Node(elementName).apply {
                this["id"] = id
                if (legacyChild) {
                    this["parent"] = v["artist_id"]
                    this["isDir"] = true
                    this["title"] = v["name"]
                    this["album"] = v["name"]
                } else {
                    this["name"] = v["name"]
                }
                this["artist"] = v["album_artist"]
                this["artistId"] = v["artist_id"]
                this["coverArt"] = "al-$id"
                this["songCount"] = v["song_count"]
                this["duration"] = (v["duration"] as Double).toInt()
                this["playCount"] = (v["u_play_count"] as Int?) ?: 0
                (v["u_played"] as Long?)?.takeIf { it > 0 }?.let { this["played"] = iso(it) }
                this["created"] = iso(v["created"] as Long)
                this["year"] = v["year"]
                // The edition's own date (the scanner reads the `date` tag first), so never sent as originalReleaseDate.
                released[id]?.let { date -> child("releaseDate") { this["year"] = date.year; this["month"] = date.monthValue; this["day"] = date.dayOfMonth } }
                this["genre"] = if (unrestricted) v["genre"] else genres[id]?.let { visible -> (v["genre"] as String?)?.takeIf { it in visible } ?: visible.firstOrNull() }
                (v["u_starred"] as Long?)?.let { this["starred"] = iso(it) }
                (v["u_rating"] as Int?)?.takeIf { it > 0 }?.let { this["userRating"] = it }
                genres[id].orEmpty().forEach { genre -> add("genres") { this["name"] = genre } }
                this["musicBrainzId"] = v["mbz"] ?: ""
                this["isCompilation"] = v["compilation"]
                this["sortName"] = v["sort_name"]
                discs[id].orEmpty().filter { it.key > 0 }.takeIf { it.size > 1 || it.values.any { sub -> sub != null } }?.forEach { (disc, title) ->
                    add("discTitles") { this["disc"] = disc; this["title"] = title ?: "" }
                }
                artists[id].orEmpty().forEach { (artistId, name) -> add("artists") { this["id"] = artistId; this["name"] = name } }
                this["displayArtist"] = v["album_artist"]
                this["explicitStatus"] = ""
                if (v["u_added"] != null) this["dulcetInLibrary"] = true
            }
        }
    }

    fun countAlbums(userId: String, where: String, args: List<Any?>): Long = db.read {
        if (where == "1=1" && args.isEmpty() && access.isUnrestricted(userId) && access.sourceIds(userId).isNotEmpty()) {
            long("SELECT COUNT(*) FROM album")
        } else {
            long("SELECT COUNT(*) FROM ($albumSelect WHERE ($where) AND ${access.catalogPredicate(userId,"album","al")})", userId, userId, *args.toTypedArray())
        }
    }

    /** Albums in a given id order, skipping ids that no longer exist or the caller may not see. */
    fun albumsById(userId: String, ids: List<String>): List<Node> {
        if (ids.isEmpty()) return emptyList()
        val byId = albums(userId, "al.id IN (${ids.joinToString(",") { "?" }})", ids).associateBy { it["id"] as String }
        return ids.mapNotNull { byId[it] }
    }

    fun album(userId: String, id: String): Node? = albums(userId, "al.id = ?", listOf(id)).firstOrNull()

    // ---- artists -----------------------------------------------------------------------------

    fun artistsById(userId: String, ids: List<String>): List<Node> {
        if (ids.isEmpty()) return emptyList()
        val byId = artists(userId, "ar.id IN (${ids.joinToString(",") { "?" }})", ids).associateBy { it["id"] as String }
        return ids.mapNotNull { byId[it] }
    }

    fun artists(userId: String, where: String = "ar.album_count > 0", args: List<Any?> = emptyList(), order: String = "ar.name_order, ar.id", limit: Int = -1, offset: Int = 0, elementName: String = "artist", history: Boolean = false): List<Node> = db.read {
        val unrestricted = access.isUnrestricted(userId) && access.sourceIds(userId).isNotEmpty()
        val newest = if (!history) emptyMap() else query(
            """SELECT aa.artist_id, MAX(al.created) AS newest FROM album_artist aa JOIN album al ON al.id = aa.album_id
               WHERE ${access.catalogPredicate(userId, "album", "al")} GROUP BY aa.artist_id""",
        ) { it.string("artist_id") to it.long("newest") }.toMap()
        // An artist's saved total can include plays from a folder the account has since lost.
        val visiblePlays = if (!history || unrestricted) null else query(
            """SELECT t.artist_id, MAX(s.played) AS played, SUM(s.play_count) AS plays
               FROM annotation s JOIN track t ON t.id = s.item_id
               WHERE s.user_id = ? AND s.item_type = 'song' AND ${access.catalogPredicate(userId, "track", "t")}
               GROUP BY t.artist_id""", userId,
        ) { it.string("artist_id") to (it.longOrNull("played") to it.long("plays")) }.toMap()
        val filter = if (!unrestricted && where == "ar.album_count > 0")
            "EXISTS(SELECT 1 FROM album_artist aa JOIN track vt ON vt.album_id=aa.album_id WHERE aa.artist_id=ar.id AND ${access.catalogPredicate(userId,"track","vt")})"
        else where
        val countProjection = if (unrestricted) {
            "ar.album_count AS visible_album_count, ar.song_count AS visible_song_count,"
        } else {
            """(SELECT COUNT(DISTINCT vt.album_id) FROM track vt WHERE vt.album_id IN (SELECT album_id FROM album_artist WHERE artist_id=ar.id) AND ${access.catalogPredicate(userId,"track","vt")}) AS visible_album_count,
               (SELECT COUNT(DISTINCT vt.id) FROM track vt JOIN track_artist va ON va.track_id=vt.id WHERE va.artist_id=ar.id AND ${access.catalogPredicate(userId,"track","vt")}) AS visible_song_count,"""
        }
        query(
            """SELECT ar.*,
               $countProjection
               a.starred AS u_starred, a.rating AS u_rating, a.played, a.play_count, li.added AS u_added FROM artist ar
               LEFT JOIN annotation a ON a.user_id = ? AND a.item_type = 'artist' AND a.item_id = ar.id
               LEFT JOIN library_item li ON li.user_id = ? AND li.item_type = 'artist' AND li.item_id = ar.id
               WHERE ($filter) AND ${access.catalogPredicate(userId,"artist","ar")} ORDER BY $order LIMIT ? OFFSET ?""",
            userId, userId, *args.toTypedArray(), limit, offset,
        ) { row ->
            Node(elementName).apply {
                this["id"] = row.string("id")
                this["name"] = row.string("name")
                this["coverArt"] = artistCoverArt(row.string("id"), row.stringOrNull("mbz_artist_id"))
                this["albumCount"] = row.int("visible_album_count")
                if (history) {
                    val id = row.string("id")
                    val plays = if (visiblePlays == null) row.longOrNull("played") to row.longOrNull("play_count") else visiblePlays[id]
                    this["dulcetNewest"] = iso(newest[id]?.takeIf { it > 0 })
                    this["dulcetPlayed"] = iso(plays?.first?.takeIf { it > 0 })
                    this["dulcetPlays"] = plays?.second?.takeIf { it > 0 }
                }
                row.longOrNull("u_starred")?.let { this["starred"] = iso(it) }
                row.intOrNull("u_rating")?.takeIf { it > 0 }?.let { this["userRating"] = it }
                this["musicBrainzId"] = row.stringOrNull("mbz_artist_id") ?: ""
                this["sortName"] = row.string("sort_name")
                strings("roles", buildList { if (row.int("visible_album_count") > 0) add("albumartist"); if (row.int("visible_song_count") > 0) add("artist") })
                if (row.longOrNull("u_added") != null) this["dulcetInLibrary"] = true
            }
        }
    }

    fun artist(userId: String, id: String): Node? = artists(userId, "ar.id = ?", listOf(id)).firstOrNull()

    // ---- lookups -----------------------------------------------------------------------------

    /** What kind of catalog item an opaque id names, or null when it names nothing. */
    fun kindOf(id: String): String? = db.read {
        when {
            long("SELECT COUNT(*) FROM track WHERE id = ?", id) > 0 -> "song"
            long("SELECT COUNT(*) FROM album WHERE id = ?", id) > 0 -> "album"
            long("SELECT COUNT(*) FROM artist WHERE id = ?", id) > 0 -> "artist"
            else -> null
        }
    }

    companion object {
        fun iso(epochMillis: Long?): String? = epochMillis?.let { Instant.ofEpochMilli(it).toString() }
    }
}
