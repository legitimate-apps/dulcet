package com.legitimateapps.dulcet.server.api

import com.legitimateapps.dulcet.server.media.RequestFiles
import com.legitimateapps.dulcet.server.IGNORED_ARTICLES
import com.legitimateapps.dulcet.server.RadioStations
import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.fold
import com.legitimateapps.dulcet.server.indexLetter
import kotlinx.serialization.json.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.DelicateCoroutinesApi

/** Server information, folders, browsing by ID3 tags and by directory, search and album lists. */
fun browseHandlers(ctx: ServerContext): Map<String, Handler> {
    val catalog = ctx.catalog
    val db = ctx.db

    fun lastModified(): Long = ctx.lastScanMillis() ?: 0L

    fun indexed(call: Call, container: String, legacy: Boolean): Reply {
        val artists = catalog.artists(call.user.id, history = !legacy)
        return ok {
            child(container) {
                this["ignoredArticles"] = IGNORED_ARTICLES
                if (legacy) this["lastModified"] = lastModified() else this["lastModified"] = lastModified()
                artists.groupBy { indexLetter(it["name"] as String) }.toSortedMap(compareBy<String> { if (it == "#") "~" else it })
                    .forEach { (letter, members) ->
                        add("index") {
                            this["name"] = letter
                            members.forEach { add(it) }
                        }
                    }
            }
        }
    }

    fun requireSong(call: Call, id: String) = ctx.serviceSongs.takeIf { it.isId(id) }?.find(call.user.id, id)?.let { ctx.serviceSongs.node(it) } ?: catalog.song(call.user.id, id) ?: throw SubsonicError.notFound("Song")

    return mapOf(
        "getDulcetHome" to { call ->
            val shelf = call.required("shelf")
            val size = call.param("size")?.let { it.toIntOrNull() ?: throw SubsonicError.missing("size") } ?: 20
            if (size !in 1..50) throw SubsonicError.missing("size")
            val picks = ctx.home.shelf(call.user.id, shelf, size) ?: throw SubsonicError.notFound("Shelf")
            // One read for the whole shelf; a row that vanished since it was picked is left out.
            val rows = when (picks.type) {
                "album" -> catalog.albumsById(call.user.id, picks.ids)
                "playlist" -> picks.ids.mapNotNull { id -> ctx.db.read { playlistRows("p.id=?",id).firstOrNull()?.let { playlistNode(it,call.user.id,ctx) } } }
                else -> catalog.songsById(call.user.id, picks.ids, elementName = "song")
            }
            ok { child("dulcetHome") {
                this["id"] = picks.id; this["title"] = picks.title; this["reason"] = picks.reason
                emptyList("album"); emptyList("song"); emptyList("playlist")
                picks.seed?.let { seed -> emptyList("artist"); add("artist") { this["id"] = seed.id; this["name"] = seed.name } }
                rows.forEach { add(it) }
            } }
        },
        "searchDulcetLyrics" to { call ->
            val user = call.user.id
            val epoch = ctx.lyricsSearch.epoch()
            val hits = ctx.lyricsSearch.find(call.required("query"),
                call.param("count")?.let { it.toIntOrNull() ?: -1 } ?: 20,
                call.param("offset")?.let { it.toIntOrNull() ?: -1 } ?: 0,
                ctx.access.catalogPredicate(user, "track", "t"))
            val songs = db.read {
                if (epoch == ctx.lyricsSearch.epoch()) catalog.songsById(user, hits.keys.toList(), "song")
                else emptyList()
            }
            withListens(ctx, songs)
            ok { child("dulcetLyricsSearch") {
                emptyList("song")
                songs.forEach { song ->
                    song["line"] = hits[song["id"] as String]
                    add(song)
                }
            } }
        },
        "getDulcetRadio" to { call ->
            val sections = ctx.radio.page(call.user.id)
            ok { child("dulcetRadio") {
                emptyList("section")
                sections.forEach { section -> add("section") {
                    this["id"] = section.id; this["title"] = section.title
                    emptyList("station")
                    section.stations.forEach { station -> add("station") {
                        this["id"] = station.id; this["title"] = station.title; this["kind"] = station.kind
                        this["coverArt"] = station.coverArt; this["artistId"] = station.artistId
                    } }
                } }
            } }
        },
        "getDulcetStation" to { call ->
            fun number(name: String, default: Int, allowed: IntRange) =
                call.param(name)?.let { it.toIntOrNull()?.takeIf { n -> n in allowed } ?: throw SubsonicError.missing(name) } ?: default
            val artist = call.param("artistId")
            val offset = number("offset", 0, 0..RadioStations.MAX_OFFSET)
            if (offset > 0) ctx.serviceSongs.awaitFirst(call.user.id, artist?.let { "artist:$it" } ?: call.required("id"))
            db.read {
                if (!call.stillIn()) throw SubsonicError.notAuthorized()
                val page = ctx.radio.station(
                    call.user.id, if (artist == null) call.required("id") else null, artist, call.required("session").also { if (it.length > 200) throw SubsonicError.missing("session") },
                    offset, number("size", 25, 1..50),
                ) ?: throw SubsonicError.notFound("Station")
                ctx.serviceSongs.remember(call.user.id, page.songs, more = offset > 0)
                ok { child("dulcetStation") {
                    this["id"] = page.id; this["title"] = page.title; this["session"] = page.session
                    emptyList("song")
                    ctx.serviceSongs.nodes(call.user.id, page.songs, elementName = "song").forEach { add(it) }
                } }
            }
        },
        "ping" to { _ -> ok() },
        "getLicense" to { _ -> ok { child("license") { this["valid"] = true } } },
        "getOpenSubsonicExtensions" to { _ ->
            ok {
                ctx.extensions.forEach { (name, versions) ->
                    add("openSubsonicExtensions") {
                        this["name"] = name
                        numbers("versions", versions)
                    }
                }
            }
        },
        "getMusicFolders" to { call ->
            ok { child("musicFolders") {
                db.read { query("SELECT id,name FROM music_folder folder WHERE ${ctx.access.catalogPredicate(call.user.id,"source","folder")} ORDER BY id") { it.string("id") to it.string("name") } }
                    .forEach { (id,name) -> add("musicFolder") { this["id"]=id; this["name"]=name } }
            } }
        },
        "getArtists" to { call -> indexed(call, "artists", legacy = false) },
        "getIndexes" to { call -> indexed(call, "indexes", legacy = true) },
        "getArtist" to { call ->
            val id = call.required("id")
            val artist = catalog.artist(call.user.id, id) ?: throw SubsonicError.notFound("Artist")
            catalog.albums(call.user.id, "al.id IN (SELECT album_id FROM album_artist WHERE artist_id = ?)", listOf(id), order = "al.year, al.sort_name COLLATE NOCASE, al.id")
                .forEach { artist.add(it) }
            ok { put(artist) }
        },
        "getAlbum" to { call ->
            val id = call.required("id")
            val album = catalog.album(call.user.id, id) ?: throw SubsonicError.notFound("Album")
            catalog.songs(call.user.id, "t.album_id = ?", listOf(id), order = "COALESCE(t.disc_no, 0), COALESCE(t.track_no, 0), t.path").forEach { album.add(it) }
            ok { put(album) }
        },
        "getSong" to { call -> ok { put(requireSong(call, call.required("id"))) } },
        "getMusicDirectory" to { call ->
            val id = call.required("id")
            val userId = call.user.id
            when (catalog.kindOf(id)) {
                "artist" -> {
                    val artist = catalog.artist(userId, id) ?: throw SubsonicError.notFound("Directory")
                    ok {
                        child("directory") {
                            this["id"] = id
                            this["name"] = artist["name"]
                            catalog.albums(userId, "al.id IN (SELECT album_id FROM album_artist WHERE artist_id = ?)", listOf(id), elementName = "child", legacyChild = true).forEach { add(it) }
                        }
                    }
                }
                "album" -> {
                    val album = catalog.album(userId, id) ?: throw SubsonicError.notFound("Directory")
                    ok {
                        child("directory") {
                            this["id"] = id
                            this["name"] = album["name"]
                            this["parent"] = album["artistId"]
                            catalog.songs(userId, "t.album_id = ?", listOf(id), order = "COALESCE(t.disc_no, 0), COALESCE(t.track_no, 0), t.path", elementName = "child").forEach { add(it) }
                        }
                    }
                }
                else -> throw SubsonicError.notFound("Directory")
            }
        },
        "getGenres" to { call ->
            val genres = ctx.catalogCounts.genres(call.user.id)
            ok {
                child("genres") {
                    genres.forEach { add("genre") { this["songCount"] = it.songs; this["albumCount"] = it.albums; value = it.name } }
                }
            }
        },
        "getSongsByGenre" to { call ->
            val genre = call.required("genre")
            val songs = catalog.songs(call.user.id, "t.id IN (SELECT track_id FROM track_genre WHERE genre = ?)", listOf(genre), limit = call.size("count", 10), offset = call.int("offset", 0))
            ok { child("songsByGenre") { songs.forEach { add(it) } } }
        },
        "getRandomSongs" to { call ->
            val where = StringBuilder("1=1")
            val args = ArrayList<Any?>()
            call.param("genre")?.let { where.append(" AND t.id IN (SELECT track_id FROM track_genre WHERE genre = ?)"); args.add(it) }
            call.intOrNull("fromYear")?.let { where.append(" AND t.year >= ?"); args.add(it) }
            call.intOrNull("toYear")?.let { where.append(" AND t.year <= ?"); args.add(it) }
            val songs = catalog.songs(call.user.id, where.toString(), args, order = "RANDOM()", limit = call.size("size", 10))
            ok { child("randomSongs") { songs.forEach { add(it) } } }
        },
        "getAlbumList2" to { call -> albumList(ctx, call, "albumList2", legacy = false) },
        "getAlbumList" to { call -> albumList(ctx, call, "albumList", legacy = true) },
        "getStarred2" to { call -> starred(ctx, call, "starred2") },
        "getStarred" to { call -> starred(ctx, call, "starred") },
        "search3" to { call -> search(ctx, call, "searchResult3") },
        "search2" to { call -> search(ctx, call, "searchResult2") },
        "getScanStatus" to { call -> ok { put(scanStatus(ctx, call.user.id)) } },
        "startScan" to { call ->
            if (!call.user.isAdmin) throw SubsonicError.notAuthorized()
            RequestFiles.afterAnswer { ctx.requestScan() }
            ok { put(scanStatus(ctx, call.user.id).also { it["scanning"] = true }) }
        },
        "getUser" to { call ->
            val name = call.param("username") ?: call.user.name
            if (!name.equals(call.user.name, ignoreCase = true) && !call.user.isAdmin) throw SubsonicError.notAuthorized()
            val user = ctx.users.find(name) ?: throw SubsonicError.notFound("User")
            ok { put(userNode(user.name, user.isAdmin, ctx.access.download(user.id), ctx.access.sourceIds(user.id))) }
        },
        "getUsers" to { call ->
            if (!call.user.isAdmin) throw SubsonicError.notAuthorized()
            ok { child("users") { ctx.users.all().forEach { add(userNode(it.name, it.isAdmin, ctx.access.download(it.id), ctx.access.sourceIds(it.id))) } } }
        },
        "getNowPlaying" to { call ->
            val now = System.currentTimeMillis()
            val entries = db.read {
                query("SELECT n.track_id, n.client, n.at, u.name,n.user_id FROM now_playing n JOIN user u ON u.id = n.user_id WHERE n.at > ? ORDER BY n.at DESC", now - 30 * 60_000) {
                    listOf(it.string("track_id"), it.string("client"), it.long("at").toString(), it.string("name"),it.string("user_id"))
                }
            }
            ok {
                child("nowPlaying") {
                    entries.filter { entry ->
                        val owner=entry[4]
                        owner==call.user.id || call.user.isAdmin || (ctx.access.share(owner) && db.read { string("SELECT settings FROM api_profile WHERE user_id=?",owner) }?.let { kotlinx.serialization.json.Json.parseToJsonElement(it).jsonObject["shareNowPlaying"]?.jsonPrimitive?.booleanOrNull }==true)
                    }.forEach { (trackId, client, at, name) ->
                        catalog.song(call.user.id, trackId, "entry")?.let { entry ->
                            entry["username"] = name
                            entry["minutesAgo"] = ((now - at.toLong()) / 60_000).toInt()
                            entry["playerId"] = 0
                            entry["playerName"] = client
                            add(entry)
                        }
                    }
                }
            }
        },
        "getArtistInfo2" to { call -> artistInfo(ctx, call, "artistInfo2") },
        "getArtistInfo" to { call -> artistInfo(ctx, call, "artistInfo") },
        "getAlbumInfo2" to { call -> call.required("id"); ok { child("albumInfo") } },
        "getAlbumInfo" to { call -> call.required("id"); ok { child("albumInfo") } },
        "getTopSongs" to { call ->
            val ids = topSongIds(ctx, call.user.id, fold(call.required("artist")))
            val limit = call.size("count", 50)
            val byId = catalog.songsById(call.user.id, ids.take(limit), "song").associateBy { it["id"] as String }
            ok { child("topSongs") { ids.take(limit).forEach { id -> byId[id]?.let { add(it) } } } }
        },
        "getSimilarSongs2" to { call -> similarSongs(ctx, call, "similarSongs2") },
        "getSimilarSongs" to { call -> similarSongs(ctx, call, "similarSongs") },
        "getBookmarks" to { _ -> ok { child("bookmarks") } },
        "getInternetRadioStations" to { _ -> ok { child("internetRadioStations") } },
        "getPodcasts" to { _ -> ok { child("podcasts") } },
        "getNewestPodcasts" to { _ -> ok { child("newestPodcasts") } },
        "getShares" to { _ -> ok { child("shares") } },
    )
}

fun userNode(name: String, admin: Boolean, download: Boolean = true, sources: List<String> = listOf("1")): Node = Node("user").apply {
    this["username"] = name
    this["scrobblingEnabled"] = true
    this["adminRole"] = admin
    this["settingsRole"] = true
    this["downloadRole"] = download
    this["uploadRole"] = false
    this["playlistRole"] = true
    this["coverArtRole"] = true
    this["commentRole"] = false
    this["podcastRole"] = false
    this["streamRole"] = true
    this["jukeboxRole"] = false
    this["shareRole"] = false
    this["videoConversionRole"] = false
    sources.forEach { add(Node("folder").apply { value = it }) }
}

fun scanStatus(ctx: ServerContext, userId: String): Node = Node("scanStatus").apply {
    this["scanning"] = ctx.scanner.isScanning
    ctx.db.read {
        val predicate = ctx.access.catalogPredicate(userId, "track", "t")
        this@apply["count"] = long("SELECT COUNT(*) FROM track t WHERE $predicate")
        this@apply["folderCount"] = long("SELECT COUNT(DISTINCT parent_dir) FROM track t WHERE $predicate")
        string("SELECT value FROM meta WHERE key = 'last_scan'")?.let { this@apply["lastScan"] = it }
    }
}

internal fun dateOrder(column: String, ascending: Boolean): String =
    "NULLIF($column, 0) ${if (ascending) "ASC" else "DESC"} NULLS LAST"

/** By the year an album first came out, and within it by the day, where a song's date of that year gives one.
 * The first of January is what a file says that knows only the year. */
internal fun releaseOrder(ascending: Boolean): String {
    val day = """(SELECT MAX(d.release_date) FROM track d WHERE d.album_id = al.id AND length(d.release_date) = 10
        AND substr(d.release_date, 1, 4) = CAST(al.year AS TEXT)
        AND d.release_date NOT LIKE '%-01-01')"""
    return "${dateOrder("al.year", ascending)}, $day ${if (ascending) "ASC" else "DESC"} NULLS LAST"
}

private fun albumOrder(name: String): String {
    val title = "al.name_order, al.id"
    return when (name) {
        "title" -> title
        "titleDescending" -> "al.name_order DESC, al.id"
        "artist" -> "al.artist_order, $title"
        "artistDescending" -> "al.artist_order DESC, $title"
        "recentlyAdded", "recentlyAddedAscending" -> "${dateOrder("al.created", name == "recentlyAddedAscending")}, $title"
        "releaseDate", "releaseDateAscending" -> "${releaseOrder(name == "releaseDateAscending")}, $title"
        "mostPlayed" -> "COALESCE(a.play_count, 0) DESC, $title"
        "leastPlayed" -> "COALESCE(a.play_count, 0), $title"
        "lastPlayed" -> "COALESCE(a.played, 0) DESC, $title"
        "lastPlayedAscending" -> "COALESCE(a.played, 0), $title"
        else -> throw SubsonicError(0, "Unknown dulcetSort")
    }
}

private fun albumList(ctx: ServerContext, call: Call, container: String, legacy: Boolean): Reply {
    val sort = call.param("dulcetSort")
    if (sort != null && (legacy || call.param("type") != "alphabeticalByName")) {
        throw SubsonicError(0, "dulcetSort takes getAlbumList2 with type=alphabeticalByName")
    }
    val type = call.required("type")
    val size = call.size("size", 10)
    val offset = call.int("offset", 0)
    val args = ArrayList<Any?>()
    var where = "1=1"
    val order = when (type) {
        "random" -> "RANDOM()"
        "newest" -> "al.created DESC, al.sort_name COLLATE NOCASE, al.id"
        "highest" -> { where = "a.rating > 0"; "a.rating DESC, al.sort_name COLLATE NOCASE, al.id" }
        "frequent" -> { where = "a.play_count > 0"; "a.play_count DESC, al.id" }
        "recent" -> { where = "a.played > 0"; "a.played DESC, al.id" }
        "alphabeticalByName" -> albumOrder(sort ?: "title")
        "alphabeticalByArtist" -> "al.artist_order, al.year, al.name_order, al.id"
        "starred" -> { where = "a.starred IS NOT NULL"; "al.name_order, al.id" }
        "byYear" -> {
            val from = call.intOrNull("fromYear") ?: throw SubsonicError.missing("fromYear")
            val to = call.intOrNull("toYear") ?: throw SubsonicError.missing("toYear")
            where = "al.year BETWEEN ? AND ?"
            args.add(minOf(from, to)); args.add(maxOf(from, to))
            if (from <= to) "al.year, al.name_order, al.id" else "al.year DESC, al.name_order, al.id"
        }
        "byGenre" -> {
            val genre = call.param("genre") ?: throw SubsonicError.missing("genre")
            where = "al.id IN (SELECT t.album_id FROM track t JOIN track_genre g ON g.track_id = t.id WHERE g.genre = ? AND ${ctx.access.catalogPredicate(call.user.id, "track", "t")})"
            args.add(genre)
            "al.name_order, al.id"
        }
        else -> throw SubsonicError(0, "Invalid list type: $type")
    }
    val albums = ctx.catalog.albums(call.user.id, where, args, order, size, offset, elementName = "album", legacyChild = legacy)
    call.ktor.response.headers.append("X-Total-Count", ctx.catalog.countAlbums(call.user.id, where, args).toString())
    return ok { child(container) { albums.forEach { add(it) } } }
}

private fun starred(ctx: ServerContext, call: Call, container: String): Reply {
    val userId = call.user.id
    val artists = ctx.catalog.artists(userId, "a.starred IS NOT NULL", order = "a.starred DESC, ar.id")
    val albums = ctx.catalog.albums(userId, "a.starred IS NOT NULL", order = "a.starred DESC, al.id", legacyChild = container == "starred")
    val songs = ctx.catalog.songs(userId, "a.starred IS NOT NULL", order = "a.starred DESC, t.id")
    return ok {
        child(container) {
            artists.forEach { add(it) }
            albums.forEach { add(it) }
            songs.forEach { add(it) }
        }
    }
}

/**
 * Marks each song with `dulcetListens`, how well known it is worldwide, so a client can lead with the songs people know and
 * with the original of a title rather than a cover. Songs with no figure are left unmarked. It is the stored number of
 * listeners times [LISTENS]: apps remember these figures from earlier answers, which counted plays, and a remembered one
 * must not stand above a new one.
 */
private fun withListens(ctx: ServerContext, songs: List<Node>) {
    val listeners = songs.map { it["id"] as String }.chunked(500).flatMap { ids ->
        ctx.db.read { query("SELECT track_id,listeners FROM track_popularity WHERE track_id IN (${ids.joinToString(",") { "?" }})", *ids.toTypedArray()) { it.string("track_id") to it.long("listeners") } }
    }.toMap()
    withListens(ctx, songs, listeners)
}

/** Artists and albums in a search carry the listens of their songs together, so apps order equal matches as the server did. */
private fun withListens(ctx: ServerContext, items: List<Node>, listeners: Map<String, Long>) =
    items.forEach { item -> listeners[item["id"] as String]?.takeIf { it > 0 }?.let { item["dulcetListens"] = it * LISTENS } }

internal fun albumListeners(ctx: ServerContext, userId: String, ids: List<String>): Map<String, Long> = listenersOf(ctx, ids) {
    "SELECT t.album_id AS id,SUM(p.listeners) AS listeners FROM track t JOIN track_popularity p ON p.track_id=t.id WHERE t.album_id IN ($it) AND ${ctx.access.catalogPredicate(userId, "track", "t")} GROUP BY t.album_id"
}

/** By the albums that are the artist's own: a guest on somebody's hit is not known for it. */
internal fun artistListeners(ctx: ServerContext, userId: String, ids: List<String>): Map<String, Long> = listenersOf(ctx, ids) {
    "SELECT aa.artist_id AS id,SUM(p.listeners) AS listeners FROM album_artist aa JOIN track t ON t.album_id=aa.album_id JOIN track_popularity p ON p.track_id=t.id WHERE aa.artist_id IN ($it) AND ${ctx.access.catalogPredicate(userId, "track", "t")} GROUP BY aa.artist_id"
}

private fun listenersOf(ctx: ServerContext, ids: List<String>, select: (places: String) -> String): Map<String, Long> = ids.chunked(500).flatMap { some ->
    ctx.db.read { query(select(some.joinToString(",") { "?" }), *some.toTypedArray()) { it.string("id") to it.long("listeners") } }
}.toMap()
private const val LISTENS = 100

private suspend fun search(ctx: ServerContext, call: Call, container: String): Reply {
    call.param("dulcetSort")?.let { return sortedSongs(ctx, call, container, it) }
    val raw = (call.param("query") ?: "").trim().removeSurrounding("\"").trim()
    val words = nameWords(raw)
    val userId = call.user.id
    val artistCount = call.size("artistCount", 20)
    val albumCount = call.size("albumCount", 20)
    val songCount = call.size("songCount", 20)
    val artistOffset = call.int("artistOffset", 0)
    val albumOffset = call.int("albumOffset", 0)
    val songOffset = call.int("songOffset", 0)
    if (words.isEmpty() && artistCount == 0 && albumCount == 0 && songCount > 0) return songsInOrder(ctx, call, container, SongOrders.Sort.Title)
    val artists: List<Node>
    val albums: List<Node>
    val songs: List<Node>
    if (words.isEmpty()) {
        // No search at all: the whole library in its own order, page by page.
        artists = if (artistCount == 0) emptyList() else ctx.catalog.artists(userId, limit = artistCount, offset = artistOffset)
        albums = if (albumCount == 0) emptyList() else ctx.catalog.albums(userId, limit = albumCount, offset = albumOffset)
        songs = if (songCount == 0) emptyList() else ctx.catalog.songs(userId, order = "t.title_order, t.id", limit = songCount, offset = songOffset)
    } else {
        val finder = NameFinder(ctx, userId, words).let { typed -> if (typed.findsNothing()) typed.artistIn()?.let { NameFinder(ctx, userId, it) } ?: typed else typed }
        suspend fun page(table: String, count: Int, offset: Int) =
            if (count == 0) emptyList() else finder.ids(table, offset + count).drop(offset).take(count)
        artists = ctx.catalog.artistsById(userId, page("artist", artistCount, artistOffset))
        albums = ctx.catalog.albumsById(userId, page("album", albumCount, albumOffset))
        songs = ctx.catalog.songsById(userId, page("track", songCount, songOffset), elementName = "song")
    }
    withListens(ctx, songs)
    if (words.isNotEmpty()) {
        withListens(ctx, albums, albumListeners(ctx, userId, albums.map { it["id"] as String }))
        withListens(ctx, artists, artistListeners(ctx, userId, artists.map { it["id"] as String }))
    }
    return ok {
        child(container) {
            artists.forEach { add(it) }
            albums.forEach { add(it) }
            songs.forEach { add(it) }
        }
    }
}

@OptIn(DelicateCoroutinesApi::class)
internal fun launchBackground(block: () -> Unit) {
    GlobalScope.launch(Dispatchers.IO) { block() }
}

/**
 * The artist's song ids in play order (see [TopSongs]). Candidates are the songs the caller may
 * read, ranked on the artist's stored popularity ([ServerContext.artistPopularity]; never fetched
 * while the request waits) and the caller's own annotations: no other account's
 * listening is used. Without a popularity answer the order is the caller's listening, then the
 * spread across records.
 */
private fun topSongIds(ctx: ServerContext, userId: String, foldedArtist: String): List<String> {
    val ofArtist = "t.id IN (SELECT track_id FROM track_artist WHERE role = 'artist' AND artist_id IN (SELECT id FROM artist WHERE search = ?))"
    val visible = ctx.access.catalogPredicate(userId, "track", "t")
    val candidates = ctx.db.read {
        query(
            """SELECT t.id, t.title, t.mbz_recording_id, ${com.legitimateapps.dulcet.server.scan.TrackInfo.FIRST_OUT} AS released, t.album_id, al.name AS album_name, al.year AS album_year, al.song_count, t.disc_no, t.track_no, t.duration,
                      t.album_id IN (SELECT aa.album_id FROM album_artist aa WHERE aa.artist_id IN (SELECT id FROM artist WHERE search = ?)) AS own_album,
                      COALESCE(a.play_count, 0) AS plays, a.starred AS starred, COALESCE(a.rating, 0) AS rating
               FROM track t
               LEFT JOIN album al ON al.id = t.album_id
               LEFT JOIN annotation a ON a.user_id = ? AND a.item_type = 'song' AND a.item_id = t.id
               WHERE $ofArtist AND $visible""",
            foldedArtist, userId, foldedArtist,
        ) {
            TopSongs.Candidate(
                id = it.string("id"), title = it.string("title"), albumId = it.string("album_id"), albumName = it.stringOrNull("album_name") ?: it.string("album_id"),
                albumYear = it.intOrNull("album_year"), albumSongCount = it.int("song_count"), ownAlbum = it.bool("own_album"),
                disc = it.intOrNull("disc_no") ?: 1, track = it.intOrNull("track_no") ?: Int.MAX_VALUE, seconds = it.double("duration"),
                ownPlays = it.int("plays"), ownStarred = it.longOrNull("starred") != null, ownRating = it.int("rating"),
                recordingMbid = it.stringOrNull("mbz_recording_id"), released = it.stringOrNull("released"),
            )
        }
    }
    if (candidates.isEmpty()) return emptyList()
    val artists = ctx.db.read { query("SELECT id,lower(mbz_artist_id) AS mbid FROM artist WHERE search = ?", foldedArtist) { it.string("id") to it.stringOrNull("mbid")?.ifEmpty { null } } }
    // The artist's MusicBrainz id, when exactly one is tagged for the name: two artists sharing a
    // name are not guessed between.
    val mbid = artists.mapNotNull { it.second }.distinct().singleOrNull()
    // Only what is stored, never a wait for another service; what is missing is fetched in the background.
    val order = ctx.artistPopularity.order(artists.map { it.first }, mbid, candidates.map { it.held })
    return TopSongs.rank(TopSongs.withPopularity(candidates, order))
}
