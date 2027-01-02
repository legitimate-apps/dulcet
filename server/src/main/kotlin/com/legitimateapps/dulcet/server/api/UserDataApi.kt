package com.legitimateapps.dulcet.server.api

import com.legitimateapps.dulcet.server.Ids
import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.auth.PlaylistAction
import com.legitimateapps.dulcet.server.auth.PlaylistAnswer
import com.legitimateapps.dulcet.server.auth.namesAmong
import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.v1.PlaylistEntry
import com.legitimateapps.dulcet.server.v1.matchEntries
import com.legitimateapps.dulcet.server.v1.playlistEntries
import com.legitimateapps.dulcet.server.v1.savePlaylistEntries
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** Per-user state: stars, ratings, plays, now playing, playlists and the `dulcetLibrary` extension. */
fun userDataHandlers(ctx: ServerContext): Map<String, Handler> {
    val db = ctx.db
    val catalog = ctx.catalog

    /** (type, id) targets of star/unstar/library calls: `id` is resolved; `albumId`/`artistId` are typed. */
    fun targets(call: Call): List<Pair<String, String>> {
        val result = ArrayList<Pair<String, String>>()
        for (id in call.params("id").filter(String::isNotEmpty)) {
            result.add((catalog.kindOf(id) ?: throw SubsonicError.notFound("Item")) to id)
        }
        for (id in call.params("albumId").filter(String::isNotEmpty)) {
            if (catalog.kindOf(id) != "album") throw SubsonicError.notFound("Album")
            result.add("album" to id)
        }
        for (id in call.params("artistId").filter(String::isNotEmpty)) {
            if (catalog.kindOf(id) != "artist") throw SubsonicError.notFound("Artist")
            result.add("artist" to id)
        }
        if (result.isEmpty()) throw SubsonicError.missing("id")
        if(result.any { (type,id) -> !ctx.access.canReadCatalog(call.user.id,type,id) }) throw SubsonicError.notFound()
        return result
    }

    fun star(call: Call, starred: Boolean): Reply {
        val now = System.currentTimeMillis()
        db.write {
            for ((type, id) in targets(call)) {
                ensureAnnotation(call.user.id, type, id)
                execute("UPDATE annotation SET starred = ? WHERE user_id = ? AND item_type = ? AND item_id = ?", if (starred) now else null, call.user.id, type, id)
            }
        }
        return ok()
    }

    return mapOf(
        "star" to { call -> star(call, true) },
        "unstar" to { call -> star(call, false) },
        "setRating" to { call ->
            val id = call.required("id")
            val rating = call.required("rating").toIntOrNull()?.takeIf { it in 0..5 } ?: throw SubsonicError(0, "Invalid rating")
            val type = catalog.kindOf(id) ?: throw SubsonicError.notFound("Item")
            db.write {
                if(!ctx.access.canReadCatalog(call.user.id,type,id)) throw SubsonicError.notFound()
                ensureAnnotation(call.user.id, type, id)
                execute("UPDATE annotation SET rating = ? WHERE user_id = ? AND item_type = ? AND item_id = ?", rating, call.user.id, type, id)
            }
            ok()
        },
        "scrobble" to { call ->
            val ids = call.params("id").filter(String::isNotEmpty).ifEmpty { throw SubsonicError.missing("id") }
            val times = call.params("time").map { it.toLongOrNull() }
            val submission = call.bool("submission", true)
            val playlistContext = call.param("dulcetContextId")?.takeIf {
                call.param("dulcetContextType") == "playlist" && it.isNotEmpty()
            }
            val now = System.currentTimeMillis()
            val client = call.param("c") ?: ""
            // Two devices of one kind on one line look the same here; a device that changes its line looks like another, and then nothing is concluded.
            val device = "$client ${ctx.config.clientAddresses.resolve(call.ktor)} ${call.ktor.request.headers["User-Agent"]}"
            db.write {
                if (submission) { ctx.serviceSongs.heard(this, call.user.id, ids, now); ctx.radioSkips.heard(this, call.user.id, ids) }
                else ids.lastOrNull()?.let { ctx.radioSkips.started(this, call.user.id, device, it, now) }
                ids.forEachIndexed { index, id ->
                    if(catalog.kindOf(id)!=null && !ctx.access.canReadCatalog(call.user.id,"track",id)) throw SubsonicError.notFound()
                    // An id this server does not hold is accepted and dropped, as other servers do.
                    val track = single("SELECT album_id, artist_id FROM track WHERE id = ?", id) { it.string("album_id") to it.string("artist_id") }
                        ?: return@forEachIndexed
                    if (submission) {
                        val at = times.getOrNull(index) ?: now
                        val playlist = playlistContext?.let { context ->
                            string("""SELECT p.id FROM playlist p JOIN playlist_track pt ON pt.playlist_id=p.id
                                WHERE p.id=? AND pt.track_id=? AND ${ctx.access.playlists.readable(call.user.id, "p")} LIMIT 1""",
                                context, id)
                        }
                        with(ctx.apiUserData) { keepReportedPlay(call.user.id, id, times.getOrNull(index), client, playlist, track.first, track.second) }
                        // Optional dulcetHome context accompanies an actual submitted play. A
                        // deleted/private playlist or an unrelated queued song drops only this
                        // context, preserving ordinary REST scrobble delivery and its response.
                        if (playlist != null) {
                            ensureAnnotation(call.user.id, "playlist", playlist)
                            // MAX makes ranking stable on durable retries, without claiming a
                            // playlist play count or changing track scrobble deduplication.
                            execute("UPDATE annotation SET played=NULLIF(MAX(COALESCE(played,0),?),0) WHERE user_id=? AND item_type='playlist' AND item_id=?",
                                at, call.user.id, playlist)
                        }
                    } else {
                        execute(
                            "INSERT INTO now_playing(user_id, client, track_id, at) VALUES (?,?,?,?) ON CONFLICT(user_id, client) DO UPDATE SET track_id = excluded.track_id, at = excluded.at",
                            call.user.id, client, id, now,
                        )
                    }
                }
            }
            ok()
        },
        "getPlaylists" to { call ->
            val owner = call.param("username")?.let { name ->
                if (!name.equals(call.user.name, true) && !call.user.isAdmin) throw SubsonicError.notAuthorized()
                ctx.users.find(name) ?: throw SubsonicError.notFound("User")
            }
            val readable = ctx.access.playlists.readable(call.user.id, "p")
            val rows = db.read { if (owner != null) playlistRows("p.owner_id = ? AND $readable", owner.id) else playlistRows(readable) }
            val played = ctx.home.recentPlaylists(call.user.id)
            ok { child("playlists") {
                rows.forEach { row ->
                    add(playlistNode(row, call.user.id, ctx).apply { this["dulcetPlayed"] = Catalog.iso(played[row.id]) })
                }
                emptyList("dulcetFolders")
                ctx.playlistFolders.list(call.user.id).forEach { add("dulcetFolders") { describe(it) } }
            } }
        },
        "getPlaylist" to { call ->
            val id = call.required("id")
            requirePlaylist(ctx, call, id, PlaylistAction.Read)
            ctx.smartPlaylists.bringUpToDate(id)
            db.read {
                val row = playlistRows("p.id = ?", id).first()
                ok { put(playlistWithEntries(ctx, call, row)) }
            }
        },
        "createPlaylist" to { call ->
            val songIds = call.params("songId").filter(String::isNotEmpty)
            val existingId = call.param("playlistId")?.takeIf(String::isNotEmpty)
            val now = System.currentTimeMillis()
            // Who may and what they do are one transaction: a right taken away in between lets nothing through.
            db.write {
                val id = if (existingId != null) {
                    requirePlaylist(ctx, call, existingId, PlaylistAction.Read)
                    val row = playlistRows("p.id = ?", existingId).first()
                    val name = call.param("name")?.takeIf { it.isNotEmpty() && it != row.name }
                    if (name != null) requirePlaylist(ctx, call, existingId, PlaylistAction.ChangeDetails)
                    if (songIds.isNotEmpty() || name == null) requirePlaylist(ctx, call, existingId, PlaylistAction.ChangeSongs)
                    // Drop unknown or unreadable song ids silently (spec §18.6); never reveal which were dropped.
                    val readableSongIds = songIds.filter { ctx.access.canReadCatalog(call.user.id, "track", it) }
                    name?.let { execute("UPDATE playlist SET name = ? WHERE id = ?", it, existingId) }
                    // A replace with no songId leaves the entries alone. A replace names only the entries
                    // getPlaylist showed this caller; rows it hid keep their place (spec §18.6).
                    if (songIds.isNotEmpty()) {
                        val rows = playlistTrackRows(ctx, call.user.id, existingId)
                        val base = call.params("dulcetBaseEntryId")
                        val positions = call.params("dulcetEntryPosition")
                        if (base.isEmpty() && positions.isEmpty()) {
                            savePlaylistEntries(existingId, replaceVisibleRows(rows, readableSongIds, call.user.id))
                        } else {
                            val visible = rows.filter { it.visible }.map { it.entry }
                            if (base != visible.map { it.id } || positions.size != songIds.size || readableSongIds != songIds)
                                throw SubsonicError(0, "Playlist changed")
                            val used = HashSet<Int>()
                            val next = positions.mapIndexed { at, value ->
                                val position = value.toIntOrNull() ?: throw SubsonicError(0, "Invalid position")
                                if (position < 0) PlaylistEntry.new(songIds[at], call.user.id)
                                else visible.getOrNull(position)?.takeIf { used.add(position) && it.track == songIds[at] }
                                    ?: throw SubsonicError(0, "Invalid entry")
                            }
                            savePlaylistEntries(existingId, keepHiddenRows(rows, next))
                        }
                    }
                    execute("UPDATE playlist SET changed = ? WHERE id = ?", now, existingId)
                    existingId
                } else {
                    val name = call.required("name")
                    val newId = Ids.of("playlist", call.user.id, name, now.toString(), System.nanoTime().toString())
                    // Drop unknown or unreadable song ids silently (spec §18.6); never reveal which were dropped.
                    val readableSongIds = songIds.filter { ctx.access.canReadCatalog(call.user.id, "track", it) }
                    execute("INSERT INTO playlist(id, owner_id, name, comment, public, created, changed) VALUES (?,?,?,?,?,?,?)", newId, call.user.id, name, "", false, now, now)
                    savePlaylistEntries(newId, readableSongIds.map { PlaylistEntry.new(it, call.user.id, now) })
                    newId
                }
                val row = playlistRows("p.id = ?", id).first()
                ok { put(playlistWithEntries(ctx, call, row)) }
            }
        },
        "updatePlaylist" to { call ->
            val id = call.required("playlistId")
            // Who may and what they do are one transaction, as in createPlaylist.
            db.write {
                requirePlaylist(ctx, call, id, PlaylistAction.Read)
                val row = playlistRows("p.id = ?", id).first()
                // A client may send back what it was shown: only a value that differs is a change, and needs the say over it.
                val name = call.param("name")?.takeIf { it.isNotEmpty() && it != row.name }
                val comment = call.param("comment")?.takeIf { it != row.comment.orEmpty() }
                val public = call.bool("public", row.public).takeIf { it != row.public }
                val add = call.params("songIdToAdd").filter(String::isNotEmpty)
                val remove = call.params("songIndexToRemove").mapNotNull { it.toIntOrNull() }.toSet()
                val removeIds = call.params("dulcetEntryIdToRemove").toSet()
                val asked = buildSet {
                    if (add.isNotEmpty() || remove.isNotEmpty() || removeIds.isNotEmpty()) add(PlaylistAction.ChangeSongs)
                    if (name != null || comment != null) add(PlaylistAction.ChangeDetails)
                    if (public != null) add(if (public) PlaylistAction.Publish else PlaylistAction.Withdraw)
                }
                asked.forEach { requirePlaylist(ctx, call, id, it) }
                if (asked.isEmpty() && !ctx.access.playlists.may(call.user.id, id, PlaylistAction.ChangeSongs)) return@write ok()
                // Drop unknown or unreadable song ids silently (spec §18.6); never reveal which were dropped.
                val readableAdd = add.filter { ctx.access.canReadCatalog(call.user.id, "track", it) }
                name?.let { execute("UPDATE playlist SET name = ? WHERE id = ?", it, id) }
                comment?.let { execute("UPDATE playlist SET comment = ? WHERE id = ?", it, id) }
                public?.let { execute("UPDATE playlist SET public = ? WHERE id = ?", it, id) }
                if (readableAdd.isNotEmpty() || remove.isNotEmpty() || removeIds.isNotEmpty()) {
                    // songIndexToRemove counts the entries getPlaylist showed this caller, in that order.
                    // Rows it hid (a track no longer in the catalog, or one outside the caller's folders)
                    // are never removed by index and keep their place (spec §18.6).
                    var visibleIndex = 0
                    val rows = playlistTrackRows(ctx, call.user.id, id)
                    if (removeIds.isNotEmpty() && (remove.isNotEmpty() || rows.count { it.visible && it.entry.id in removeIds } != removeIds.size))
                        throw SubsonicError(0, "Playlist changed")
                    val kept = rows.filter { row -> !row.visible || (visibleIndex++ !in remove && row.entry.id !in removeIds) }
                    savePlaylistEntries(id, kept.map { it.entry } + readableAdd.map { PlaylistEntry.new(it, call.user.id) })
                }
                execute("UPDATE playlist SET changed = ? WHERE id = ?", System.currentTimeMillis(), id)
                ok()
            }
        },
        "deletePlaylist" to { call ->
            val id = call.required("id")
            db.write {
                requirePlaylist(ctx, call, id, PlaylistAction.Delete)
                execute("DELETE FROM playlist WHERE id = ?", id)
            }
            ok()
        },
        // ---- dulcetLibrary v1 to v4 (docs/dulcet-server/dulcet-library-extension.md) ----
        "getDulcetLibrary" to { call ->
            val type = call.param("type")
            if (type != null && type !in setOf("artist", "album", "song")) throw SubsonicError(0, "Invalid type: $type")
            val size = call.size("size", 500, max = 5000)
            val offset = call.int("offset", 0)
            val userId = call.user.id
            val since = call.long("since")
            // Version 3: the songs of added albums belong to the library's songs.
            val albumSongs = call.bool("albumSongs", false)
            // API offline additions retain action time in `added`; receipt time keeps them visible
            // to legacy readers even after journal pruning, so equal totals cannot hide a replacement.
            val sinceClause = if (since != null) " AND (li.added > ? OR EXISTS (SELECT 1 FROM api_library_receipt r WHERE r.user_id=li.user_id AND r.item_id=li.item_id AND r.at > ?))" else ""
            val sinceArgs = if(since!=null) listOf(since,since) else emptyList()
            // One read, so the totals, the clock and the lists are of the same moment.
            db.read {
                val everything = ctx.catalogCounts.totals(userId)
                val publicPlaylists = ctx.catalogCounts.publicPlaylists()
                val snapshot = if (albumSongs) ctx.librarySnapshots.of(userId) else null
                val songs = snapshot?.songs
                val shows = libraryShows(userId)
                val changed = string("SELECT value FROM meta WHERE key = ?", "library_changed:$userId")
                val publishes = ctx.access.publishPlaylists(userId)
                // What getPlaylists says and can change. Of each playlist: itself, whose library it is in, who is in it, and whether it is new to
                // the caller. Of all of them: what people are called, what the caller may do, and which folders they made.
                val playlists = query("""SELECT p.id||' '||p.changed||' '||p.public||' '||(${ctx.access.playlists.collected(userId, "p")})||' '||
                    (SELECT COUNT(*)||' '||COALESCE(SUM(m.added),0)||' '||COALESCE(SUM(m.user_id=? AND m.seen IS NULL),0) FROM playlist_member m WHERE m.playlist_id=p.id) AS state
                    FROM playlist p WHERE ${ctx.access.playlists.readable(userId, "p")}""", userId) { it.string("state") } +
                    query("SELECT u.id||' '||u.name||' '||u.is_admin||' '||COALESCE(a.display_name,'') AS person FROM user u LEFT JOIN api_profile a ON a.user_id=u.id") { it.string("person") } +
                    "publishes $publishes" + ctx.playlistFolders.state(userId)
                /** When each listed item came into the library, which only version 3 says. */
                fun List<Node>.dated(itemType: String): List<Node> {
                    if (songs == null || isEmpty()) return this
                    val added = query("SELECT item_id, added FROM library_item WHERE user_id = ? AND item_type = ?", userId, itemType) { it.string("item_id") to it.long("added") }.toMap()
                    return onEach { node -> node["dulcetAdded"] = Catalog.iso(added[node["id"] as String]) }
                }
                ok {
                    child("dulcetLibrary") {
                        this["artistCount"] = snapshot?.artists ?: countLibraryRows(ctx.access, userId, "artist")
                        this["albumCount"] = snapshot?.albums ?: countLibraryRows(ctx.access, userId, "album")
                        this["songCount"] = songs?.size ?: countLibraryRows(ctx.access, userId, "song")
                        this["shows"] = shows
                        changed?.let { this["changed"] = Catalog.iso(it.toLong()) }
                        if (publishes) this["publishesPlaylists"] = true
                        this["playlistSet"] = songSet(playlists)
                        child("server") {
                            this["artistCount"] = everything.artists
                            this["albumCount"] = everything.albums
                            this["songCount"] = everything.songs
                            this["genreCount"] = everything.genres
                            this["playlistCount"] = publicPlaylists
                            this["albumSet"] = everything.albumSet
                        }
                        if (snapshot != null) this["songSet"] = snapshot.set
                        if (type == null || type == "artist") catalog.artists(userId, "li.added IS NOT NULL$sinceClause", sinceArgs, order = "li.added DESC, ar.id", limit = size, offset = offset).dated("artist").forEach { add(it) }
                        if (type == null || type == "album") catalog.albums(userId, "li.added IS NOT NULL$sinceClause", sinceArgs, order = "li.added DESC, al.id", limit = size, offset = offset).dated("album").forEach { add(it) }
                        if (type == null || type == "song") {
                            if (songs == null) catalog.songs(userId, "li.added IS NOT NULL$sinceClause", sinceArgs, order = "li.added DESC, t.id", limit = size, offset = offset).forEach { add(it) }
                            else {
                                val received = if (since == null) emptySet() else query("SELECT item_id FROM api_library_receipt WHERE user_id = ? AND at > ?", userId, since) { it.string("item_id") }.toSet()
                                val page = if (since == null) {
                                    val start = offset.coerceAtMost(songs.size)
                                    songs.subList(start, start + minOf(size, songs.size - start))
                                } else songs.asSequence().filter {
                                    (it.own != null && (it.own > since || it.id in received)) || (it.album != null && (it.album > since || it.albumId in received))
                                }.drop(offset).take(size).toList()
                                catalog.songsById(userId, page.map { it.id }, "song").zip(page).forEach { (node, song) ->
                                    node["dulcetAdded"] = Catalog.iso(song.added)
                                    if (song.own == null) node["dulcetInLibraryByAlbum"] = true
                                    add(node)
                                }
                            }
                        }
                    }
                }
            }
        },
        "setDulcetLibraryShows" to { call ->
            val shows = call.required("shows")
            if (shows !in LIBRARY_SHOWS_VALUES) throw SubsonicError(0, "Invalid shows: $shows")
            db.write {
                setLibraryShows(call.user.id, shows, System.currentTimeMillis())
            }
            ok()
        },
        "addToDulcetLibrary" to { call ->
            val now = System.currentTimeMillis()
            db.write {
                keepPlaylists(ctx, call, now)
                if (onlyPlaylists(call)) return@write
                targets(call).forEach { (type, id) -> execute("INSERT OR IGNORE INTO library_item(user_id, item_type, item_id, added) VALUES (?,?,?,?)", call.user.id, type, id, now) }
                markLibraryChanged(call.user.id, now)
            }
            ok()
        },
        "removeFromDulcetLibrary" to { call ->
            // Removal accepts ids the catalog no longer has, so a member whose file vanished can still go.
            val items = call.params("id").map { (catalog.kindOf(it) ?: "") to it } +
                call.params("albumId").map { "album" to it } + call.params("artistId").map { "artist" to it }
            if (items.isEmpty() && !onlyPlaylists(call)) throw SubsonicError.missing("id")
            // Version 3: a song leaves alone, also out of an added album; an album leaves with its songs.
            val albumSongs = call.bool("albumSongs", false)
            // An age, not a time: the device's clock and this one need not agree.
            val until = call.long("removedAgo")?.let { System.currentTimeMillis() - it.coerceAtLeast(0) } ?: Long.MAX_VALUE
            db.write {
                letPlaylistsGo(ctx, call, until)
                if (onlyPlaylists(call)) return@write
                items.forEach { (type, id) ->
                    if (albumSongs && type == "song") removeLibrarySong(ctx.access, call.user.id, id, until)
                    else if (albumSongs && type == "album") removeLibraryAlbum(call.user.id, id, until)
                    else if (type.isEmpty()) execute("DELETE FROM library_item WHERE user_id = ? AND item_id = ? AND added <= ?", call.user.id, id, until)
                    else execute("DELETE FROM library_item WHERE user_id = ? AND item_type = ? AND item_id = ? AND added <= ?", call.user.id, type, id, until)
                }
                markLibraryChanged(call.user.id, System.currentTimeMillis())
            }
            ok()
        },
    )
}

internal val LIBRARY_SHOWS_VALUES = setOf("added", "everything")
internal const val DEFAULT_LIBRARY_SHOWS = "added"

internal fun normalizedUserSettings(raw: String?): JsonObject {
    val stored = raw?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() } ?: JsonObject(emptyMap())
    return JsonObject(
        mapOf(
            "shareNowPlaying" to JsonPrimitive(false),
        ) + stored + ("libraryShows" to JsonPrimitive(libraryShowsIn(stored))),
    )
}

/** The stored choice; anything this version does not know reads as the default. */
private fun libraryShowsIn(settings: JsonObject): String =
    (settings["libraryShows"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it in LIBRARY_SHOWS_VALUES } ?: DEFAULT_LIBRARY_SHOWS

internal fun Db.Session.libraryShows(userId: String): String {
    val raw = string("SELECT settings FROM api_profile WHERE user_id = ?", userId) ?: return DEFAULT_LIBRARY_SHOWS
    return runCatching { libraryShowsIn(Json.parseToJsonElement(raw).jsonObject) }.getOrDefault(DEFAULT_LIBRARY_SHOWS)
}

internal fun Db.Session.setLibraryShows(userId: String, shows: String, now: Long) {
    require(shows in LIBRARY_SHOWS_VALUES)
    val previous = libraryShows(userId)
    execute("INSERT OR IGNORE INTO api_profile(user_id) VALUES (?)", userId)
    val current = string("SELECT settings FROM api_profile WHERE user_id = ?", userId)?.let {
        runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull()
    } ?: JsonObject(emptyMap())
    execute("UPDATE api_profile SET settings = ? WHERE user_id = ?", JsonObject(current + ("libraryShows" to JsonPrimitive(shows))).toString(), userId)
    if (previous != shows) markLibraryChanged(userId, now)
}

internal fun Db.Session.markLibraryChanged(userId: String, now: Long) {
    execute("INSERT INTO meta(key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = CAST(MAX(CAST(value AS INTEGER) + 1, CAST(excluded.value AS INTEGER)) AS TEXT)", "library_changed:$userId", now.toString())
}

internal fun Db.Session.ensureAnnotation(userId: String, type: String, id: String) {
    execute("INSERT OR IGNORE INTO annotation(user_id, item_type, item_id) VALUES (?,?,?)", userId, type, id)
}

data class PlaylistRow(
    val id: String, val ownerId: String, val owner: String, val name: String, val comment: String?, val public: Boolean,
    val created: Long, val changed: Long,
)

internal fun Db.Session.playlistRows(where: String, vararg args: Any?): List<PlaylistRow> = query(
    "SELECT p.*, u.name AS owner_name FROM playlist p JOIN user u ON u.id = p.owner_id WHERE $where ORDER BY p.name COLLATE NOCASE, p.id",
    *args,
) {
    PlaylistRow(
        it.string("id"), it.string("owner_id"), it.string("owner_name"), it.string("name"), it.stringOrNull("comment"), it.bool("public"),
        it.long("created"), it.long("changed"),
    )
}

internal fun playlistNode(row: PlaylistRow, viewerId: String, ctx: ServerContext): Node = Node("playlist").apply {
    this["id"] = row.id
    this["name"] = row.name
    row.comment?.takeIf(String::isNotEmpty)?.let { this["comment"] = it }
    val totals=ctx.db.read { single("SELECT COUNT(*) AS n,COALESCE(SUM(t.duration),0) AS duration FROM playlist_track pt JOIN track t ON t.id=pt.track_id WHERE pt.playlist_id=? AND ${ctx.access.catalogPredicate(viewerId,"track","t")}",row.id) { it.int("n") to it.double("duration") }!! }
    this["songCount"] = totals.first
    this["duration"] = totals.second.toInt()
    this["public"] = row.public
    this["owner"] = row.owner
    this["created"] = Catalog.iso(row.created)
    this["changed"] = Catalog.iso(row.changed)
    this["coverArt"] = ctx.playlistPictures.coverArt(row.id, viewerId)
    val may = ctx.access.playlists.allowed(viewerId, row.id)
    this["readonly"] = PlaylistAction.ChangeSongs !in may
    ctx.db.read { string("SELECT display_name FROM api_profile WHERE user_id = ?", row.ownerId) }?.let { this["dulcetOwnerName"] = it }
    if (ctx.db.read { long("SELECT COUNT(*) FROM playlist p WHERE p.id = ? AND ${ctx.access.playlists.collected(viewerId, "p")}", row.id) } > 0) {
        this["dulcetInLibrary"] = true
        ctx.playlistFolders.place(viewerId, row.id)?.let { this["dulcetFolder"] = it }
    }
    if (PlaylistAction.Leave in may) this["dulcetShared"] = true
    val people = ctx.access.playlists.people(viewerId, row.id)
    if (people.isNotEmpty()) this["dulcetPeople"] = people.size
    val names = namesAmong(people)
    people.take(5).forEach { person -> add("dulcetPeopleNames") { this["id"] = person.id; this["name"] = names[person.id]; if (person.id == viewerId) this["me"] = true } }
    if (people.any { it.id == viewerId && !it.opened }) this["dulcetNew"] = true
    if (PlaylistAction.ChangeDetails in may) this["dulcetMayRename"] = true
    if ((if (row.public) PlaylistAction.Withdraw else PlaylistAction.Publish) in may) this["dulcetMayPublish"] = true
    if (PlaylistAction.Delete in may) this["dulcetMayDelete"] = true
    if (ctx.smartPlaylists.isSmart(row.id)) {
        this["dulcetSmart"] = true
        if (ctx.smartPlaylists.mayEditRules(viewerId, row.id)) this["dulcetMayEditRules"] = true
    }
}

/** Error 70 for a playlist the caller may not know about, 50 for one they may only look at. */
internal fun requirePlaylist(ctx: ServerContext, call: Call, id: String, action: PlaylistAction) = when (ctx.access.playlists.answer(call.user.id, id, action)) {
    PlaylistAnswer.Yes -> Unit
    PlaylistAnswer.Unknown -> throw SubsonicError.notFound("Playlist")
    PlaylistAnswer.No, PlaylistAnswer.NeedsRight -> throw SubsonicError.notAuthorized()
}

/** Puts each `playlistId` into the caller's library. One's own and a shared one are there already, for as long as they are. */
private fun Db.Session.keepPlaylists(ctx: ServerContext, call: Call, now: Long) = call.params("playlistId").forEach { id ->
    requirePlaylist(ctx, call, id, PlaylistAction.Read)
    if (!ctx.access.playlists.belongs(call.user.id, id)) execute("INSERT OR IGNORE INTO library_item(user_id, item_type, item_id, added) VALUES (?,'playlist',?,?)", call.user.id, id, now)
}

/** Takes no reading right, and says nothing about whether there is such a playlist. */
private fun Db.Session.letPlaylistsGo(ctx: ServerContext, call: Call, until: Long) = call.params("playlistId").forEach { id ->
    if (!ctx.access.playlists.belongs(call.user.id, id)) execute("DELETE FROM library_item WHERE user_id = ? AND item_type = 'playlist' AND item_id = ? AND added <= ?", call.user.id, id, until)
}

/** The triggers on `library_item` move the library clock for playlists, and only when something changed. */
private fun onlyPlaylists(call: Call) = call.params("playlistId").isNotEmpty() && listOf("id", "albumId", "artistId").all { call.params(it).isEmpty() }

/** One entry of a playlist and whether `getPlaylist` shows it to the caller. */
internal data class PlaylistTrackRow(val entry: PlaylistEntry, val visible: Boolean)

/** The playlist's entries in order. One is visible when its track exists and the user can read it. */
internal fun Db.Session.playlistTrackRows(ctx: ServerContext, userId: String, playlistId: String, entries: List<PlaylistEntry> = playlistEntries(playlistId)): List<PlaylistTrackRow> {
    val visible = query("SELECT t.id FROM track t WHERE t.id IN (SELECT track_id FROM playlist_track WHERE playlist_id = ?) AND ${ctx.access.catalogPredicate(userId, "track", "t")}", playlistId) { it.string("id") }.toSet()
    return entries.map { PlaylistTrackRow(it, it.track in visible) }
}

/**
 * Replaces the visible entries with [visibleTrackIds], where a new one is added by [userId], and keeps every hidden row.
 * Each hidden row travels with the visible entry it followed: it goes immediately after the nearest visible entry before
 * it that survives in the new list, as [matchEntries] tells. Rows anchored to the same entry keep their order; rows with
 * no surviving visible entry before them go first, in their original order. When visible entries are reordered, hidden
 * rows anchored to different entries move with them, so `[A, h1, B, h2]` replaced with `[B, A]` becomes `[B, h2, A, h1]`.
 */
internal fun replaceVisibleRows(rows: List<PlaylistTrackRow>, visibleTrackIds: List<String>, userId: String): List<PlaylistEntry> {
    val next = matchEntries(rows.filter { it.visible }.map { it.entry }, visibleTrackIds) { PlaylistEntry.new(it, userId) }
    return keepHiddenRows(rows, next)
}

private fun keepHiddenRows(rows: List<PlaylistTrackRow>, next: List<PlaylistEntry>): List<PlaylistEntry> {
    val surviving = next.mapTo(HashSet()) { it.id }
    val leading = ArrayList<PlaylistEntry>()
    val after = HashMap<String, MutableList<PlaylistEntry>>()
    var anchor: String? = null // the nearest earlier visible entry that survives
    for ((entry, visible) in rows) {
        if (visible) { if (entry.id in surviving) anchor = entry.id }
        else anchor?.let { after.getOrPut(it, ::ArrayList).add(entry) } ?: leading.add(entry)
    }
    return leading + next.flatMap { listOf(it) + after[it.id].orEmpty() }
}

internal fun playlistWithEntries(ctx: ServerContext, call: Call, row: PlaylistRow): Node = ctx.db.read {
    val entries = playlistEntries(row.id)
    // Who added what is between the people of the playlist, not for everyone who may read it.
    val names = if (!ctx.access.playlists.belongs(call.user.id, row.id)) emptyMap() else query(
        "SELECT u.id, COALESCE(p.display_name, u.name) AS name FROM user u LEFT JOIN api_profile p ON p.user_id = u.id WHERE u.id IN (SELECT user_id FROM api_playlist_adder WHERE playlist_id = ?)", row.id,
    ) { it.string("id") to it.string("name") }.toMap()
    val songs = ctx.catalog.songsById(call.user.id, entries.map { it.track }.distinct(), "entry").associateBy { it["id"] }
    playlistNode(row, call.user.id, ctx).apply {
        for (entry in entries) add((songs[entry.track] ?: continue).copy().apply {
            this["dulcetEntryId"] = entry.id
            names[entry.addedBy]?.let { this["dulcetAddedBy"] = it; this["dulcetAddedById"] = entry.addedBy; if (entry.addedBy == call.user.id) this["dulcetAddedByMe"] = true }
        })
    }
}
