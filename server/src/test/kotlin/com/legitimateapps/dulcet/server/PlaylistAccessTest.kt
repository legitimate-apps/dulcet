package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.auth.User
import com.legitimateapps.dulcet.server.v1.*
import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.routing.*
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.runTestApplication
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.util.UUID
import kotlin.io.path.createTempDirectory
import kotlin.test.*
import kotlin.time.Duration.Companion.minutes

/**
 * Who may see and change a playlist, over every way in. The paths come from the servers' own route, handler
 * and tool tables: a new one fails here until somebody has decided what it may show or change.
 */
class PlaylistAccessTest {
    /** The people of the rule. [right] is whether they may publish; an administrator always may. */
    private enum class Role(val right: Boolean) { MakerWithRight(true), MakerWithout(false), MemberWithRight(true), MemberWithout(false), Administrator(false), Stranger(true) }
    private enum class State { Private, Shared, Public }

    private class World(val ctx: ServerContext, val people: Map<Role, User>, val tokens: Map<Role, String>) {
        val sessions = HashMap<Role, String>()
        /** A new playlist with two songs, made by [asking] when they are a maker. Its name is in no other answer. */
        fun playlist(state: State, asking: Role, now: Long = 1000): Pair<String, String> {
            val id = UUID.randomUUID().toString()
            val name = "Canary $id"
            val maker = people.getValue(if (asking == Role.MakerWithout) asking else Role.MakerWithRight).id
            ctx.db.write {
                execute("INSERT INTO playlist VALUES(?,?,?,?,?,?,?)", id, maker, name, "Canary comment", state == State.Public, now, now)
                listOf("track", "track2").forEachIndexed { at, track ->
                    execute("INSERT INTO playlist_track VALUES(?,?,?)", id, at, track)
                    execute("INSERT INTO api_playlist_entry VALUES(?,?,?,?,?)", id, at, track, "$id-$at", now)
                }
                if (state != State.Private) for (member in listOf(Role.MemberWithRight, Role.MemberWithout))
                    execute("INSERT INTO playlist_member(playlist_id,user_id,added,added_by) VALUES(?,?,?,?)", id, people.getValue(member).id, now, maker)
            }
            return id to name
        }
        fun stored(id: String): List<Any?> = ctx.db.read {
            listOf(query("SELECT name,comment,public FROM playlist WHERE id=?", id) { listOf(it.string("name"), it.string("comment"), it.bool("public")) },
                query("SELECT track_id FROM playlist_track WHERE playlist_id=? ORDER BY position", id) { it.string("track_id") })
        }
    }

    private fun world(): World {
        val ctx = Fixtures.context(createTempDirectory("dulcet-playlist-access"))
        ctx.dulcetApi.limiter.maxRequests = Int.MAX_VALUE
        ctx.db.write {
            for (id in listOf("track", "track2", "track3")) execute("""INSERT INTO track(id,path,folder_id,parent_dir,mtime,size,title,album,album_id,artist,artist_id,album_artist,album_artist_id,duration,bitrate,suffix,content_type,created,updated,search)
                VALUES('$id','$id.flac',1,'',0,100,'Song','Album','album','Artist','artist','Artist','artist',300,100000,'flac','audio/flac',1,1,'song')""")
        }
        val people = Role.entries.associateWith { ctx.users.create(it.name.lowercase(), PASSWORD, it == Role.Administrator) }
        people.forEach { (role, user) -> if (role != Role.Administrator) ctx.apiUsers.update(user.id, j("permissions" to j(RIGHT to role.right, "share" to !role.right))) }
        return World(ctx, people, people.mapValues { (role, user) -> ctx.apiAuth.bootstrapPersonal(user, if (role == Role.Administrator) API_SCOPES else API_SCOPES - setOf("admin", "wish:fulfil")) })
    }

    /** The table of the rule, written out: who reads a playlist in each state. */
    private fun reads(role: Role, state: State) = when (state) {
        State.Private -> role in MAKERS
        State.Shared -> role in MAKERS + MEMBERS
        State.Public -> true
    }

    private enum class Act { ChangeSongs, ChangeDetails, Publish, Withdraw, Delete }
    private fun changes(role: Role, state: State, act: Act) = when (act) {
        Act.ChangeSongs -> when (state) {
            State.Private -> role in MAKERS
            State.Shared -> role in MAKERS + MEMBERS
            State.Public -> role in setOf(Role.MakerWithRight, Role.MemberWithRight, Role.Administrator)
        }
        Act.ChangeDetails -> if (state == State.Public) role in setOf(Role.MakerWithRight, Role.Administrator) else role in MAKERS
        Act.Publish -> role == Role.MakerWithRight
        Act.Withdraw -> role in MAKERS + Role.Administrator
        Act.Delete -> role in MAKERS
    }

    private suspend fun HttpClient.api(world: World, role: Role, method: HttpMethod, path: String, body: JsonObject? = null, tag: String? = null): HttpResponse =
        request("/dulcet/v1$path") {
            this.method = method; bearerAuth(world.tokens.getValue(role))
            if (tag != null) header(HttpHeaders.IfMatch, tag)
            if (body != null) { contentType(ContentType.Application.Json); setBody(body.toString()) }
        }

    private suspend fun HttpClient.tool(world: World, role: Role, name: String, args: JsonObject): JsonObject {
        suspend fun rpc(session: String?, method: String, params: JsonObject) = post("/dulcet/v1/mcp") {
            bearerAuth(world.tokens.getValue(role)); contentType(ContentType.Application.Json)
            if (session != null) header("Mcp-Session-Id", session)
            setBody(j("jsonrpc" to "2.0", "id" to 1, "method" to method, "params" to params).toString())
        }
        val session = world.sessions[role] ?: rpc(null, "initialize", j("protocolVersion" to "2025-11-25")).headers["Mcp-Session-Id"]!!.also { world.sessions[role] = it }
        return Json.parseToJsonElement(rpc(session, "tools/call", j("name" to name, "arguments" to args)).bodyAsText()).jsonObject
    }
    private fun JsonObject.refused() = this["result"]?.jsonObject?.get("isError") == JsonPrimitive(true)

    private suspend fun HttpClient.restText(world: World, role: Role, method: String, vararg params: Pair<String, String>): String {
        val all = listOf("u" to world.people.getValue(role).name, "p" to PASSWORD, "v" to "1.16.1", "c" to "test", "f" to "json") + params
        return get("/rest/$method?" + all.joinToString("&") { "${it.first}=${java.net.URLEncoder.encode(it.second, Charsets.UTF_8)}" }).bodyAsText()
    }

    /** `METHOD /path` of everything under /dulcet/v1, from the routing tree itself. */
    private fun operations(root: RoutingNode): Set<String> = buildSet {
        fun walk(node: RoutingNode, path: String) {
            val here = when (val s = node.selector) {
                is PathSegmentConstantRouteSelector -> "$path/${s.value}"
                is PathSegmentParameterRouteSelector -> "$path/{${s.name}}"
                is PathSegmentTailcardRouteSelector -> "$path/{...}"
                is HttpMethodRouteSelector -> { add("${s.method.value} $path"); path }
                else -> path
            }
            node.children.forEach { walk(it, here) }
        }
        walk(root, "")
    }.filter { " /dulcet/v1/" in it && "/admin/test/" !in it && "{...}" !in it }.map { it.replace(" /dulcet/v1", " ") }.toSet()

    /** As testApplication, with five minutes instead of its one: this many calls take longer on a slow computer. */
    private fun patiently(test: suspend ApplicationTestBuilder.() -> Unit) = runBlocking { withTimeout(5.minutes) { runTestApplication { test() } } }

    @Test fun everyWayToReadShowsAPlaylistToItsReadersAndToNobodyElse() = patiently {
        val world = world()
        val ctx = world.ctx
        lateinit var tree: RoutingNode
        application { dulcetModule(ctx); tree = routing { } }
        startApplication()
        val everybody = Role.entries.toSet()

        // What each path that can show a playlist must show, given its id and name; everything else shows it to no one.
        val rest = mapOf<String, List<(String, String) -> Array<Pair<String, String>>>>(
            "getPlaylists" to listOf({ _, _ -> emptyArray() }),
            "getPlaylist" to listOf({ id, _ -> arrayOf("id" to id) }),
            "getDulcetHome" to listOf({ _, _ -> arrayOf("shelf" to "recentPlaylists", "size" to "50") }),
            // What a new playlist would be made from, starting from this one.
            "getDulcetPlaylistIngredients" to listOf({ id, _ -> arrayOf("request" to "More like this", "seed" to "playlist:$id") }),
        )
        val api = mapOf<String, (String, String) -> String>(
            "GET /playlists" to { _, _ -> "/playlists?limit=500" },
            "GET /playlists/{playlistId}" to { id, _ -> "/playlists/$id" },
            "GET /search" to { _, name -> "/search?q=${name.encodeURLParameter()}" },
            "GET /me/library" to { _, _ -> "/me/library?limit=500" },
            "GET /me/favorites" to { _, _ -> "/me/favorites?limit=500" },
            "GET /sync/changes" to { _, _ -> "/sync/changes?start=snapshot&types=playlist&limit=500" },
            "GET /recommendations/home" to { _, _ -> "/recommendations/home?limit=50" },
        )
        val mcp = mapOf<String, (String, String) -> JsonObject>(
            "search_catalog" to { _, name -> j("query" to name) },
            "list_my_library" to { _, _ -> j("limit" to 100) },
            "list_favorites" to { _, _ -> j("limit" to 100) },
            "list_playlists" to { _, _ -> j("limit" to 100) },
            "get_playlist" to { id, _ -> j("id" to id) },
        )
        // Decided: these never carry what a playlist is called. They are called for everyone who may not read it.
        val quietRest = setOf("ping", "getLicense", "getOpenSubsonicExtensions", "getMusicFolders", "getArtists", "getIndexes", "getArtist", "getAlbum", "getSong",
            "getMusicDirectory", "getGenres", "getSongsByGenre", "getRandomSongs", "getAlbumList2", "getAlbumList", "getStarred2", "getStarred", "search3", "search2",
            "getScanStatus", "getUser", "getUsers", "getNowPlaying", "getArtistInfo2", "getArtistInfo", "getAlbumInfo2", "getAlbumInfo", "getTopSongs",
            "getSimilarSongs2", "getSimilarSongs", "getBookmarks", "getInternetRadioStations", "getPodcasts", "getNewestPodcasts", "getShares", "stream", "download",
            "getTranscodeDecision", "getTranscodeStream", "getLyricsBySongId", "getLyrics", "getDulcetLibrary", "searchDulcetLyrics", "getDulcetRadio", "getDulcetStation",
            "searchDulcetDiscover", "getDulcetDiscoverShelf", "getDulcetDiscoverArtist", "getDulcetDiscoverArtistAlbums", "getDulcetDiscoverAlbum",
            "getDulcetDiscoverAlbumTracks", "getDulcetCompleteAlbum", "searchDulcetDiscoverPlaylists", "getDulcetDiscoverPlaylist", "getDulcetDiscoverCoverArt", "getDulcetWishlist", "getDulcetWish",
            "getDulcetDjChanges", "getDulcetDjOrder", "getDulcetDjNext", "getDulcetPlaylistMaker", "getDulcetPlaylistRecipes", "getDulcetPlaylistRecipe", "getDulcetPlaylistPeople", "getDulcetSmartPlaylist")
        val quietApi = setOf("/capabilities", "/me/wishes", "/me/wishes/{wishId}", "/admin/wishes", "/discover/search", "/discover/shelves/{shelfId}", "/discover/artists/{mbid}",
            "/discover/artists/{mbid}/albums", "/discover/albums/{mbid}", "/discover/albums/{mbid}/tracks", "/discover/playlists", "/discover/playlists/{mbid}", "/discover/artwork/{artworkId}", "/openapi.yaml", "/me", "/me/tokens", "/me/device-requests/{code}", "/me/plays", "/me/devices", "/me/queue", "/me/queue/entries", "/me/queue/playback",
            "/now-playing", "/users", "/users/{userId}", "/artists", "/artists/{id}", "/artists/{id}/albums", "/albums", "/albums/{id}", "/tracks", "/tracks/{id}",
            "/tracks/{id}/lyrics", "/genres", "/sources", "/webhooks", "/webhooks/{webhookId}", "/admin/scans", "/admin/scans/{scanId}", "/mcp",
            "/me/playlist-maker", "/me/playlist-recipes", "/me/playlist-recipes/{recipeId}", "/me/playlist-recipes/{recipeId}/ingredients", "/me/playlist-folders", "/me/smart-playlists/{playlistId}", "/playlist-jobs/{jobId}/mcp", "/wish-jobs", "/wish-jobs/{jobId}", "/admin/wish-delivery", "/admin/connections/lidarr").map { "GET $it" }.toSet()
        // Pictures, songs and one's own copy follow below; what reaches /events is in PlaylistMembershipTest.
        val apart = setOf("GET /playlists/{playlistId}/items", "GET /me/export", "GET /artwork/{artworkId}", "GET /media/{grant}", "GET /events")
        val quietTools = setOf("get_artist", "get_album", "get_track", "get_lyrics", "list_recent_plays", "get_listening_stats", "get_now_playing", "get_queue", "search_discover", "list_wishes")

        assertEquals(ctx.handlers().keys - WRITING_REST, rest.keys + quietRest + "getCoverArt", "Every /rest method that reads needs a decision here")
        val gets = operations(tree).filter { it.startsWith("GET ") }.toSet()
        assertEquals(gets, api.keys + quietApi + apart, "Every GET under /dulcet/v1 needs a decision here")
        assertEquals(ctx.apiMcp.definitions.filter { it["x-dulcet-scope"]!!.jsonPrimitive.content.endsWith(":read") }.map { it["name"]!!.jsonPrimitive.content }.toSet(),
            mcp.keys + quietTools, "Every MCP tool that reads needs a decision here")

        for (state in State.entries) for (role in everybody) {
            val (id, name) = world.playlist(state, role)
            val person = world.people.getValue(role).id
            // They once played it, kept it and made it a favourite, whatever they may see of it today.
            ctx.db.write { execute("INSERT INTO library_item VALUES(?,'playlist',?,1000)", person, id); execute("INSERT INTO annotation(user_id,item_type,item_id,starred,played) VALUES(?,'playlist',?,1000,1000)", person, id) }
            val may = reads(role, state)
            fun check(path: String, text: String, expected: Boolean = may) = assertEquals(expected, name in text, "$role, $state: $path answered $text")

            rest.forEach { (method, calls) -> calls.forEach { check(method, client.restText(world, role, method, *it(id, name))) } }
            val maker = world.people.getValue(if (role == Role.MakerWithout) role else Role.MakerWithRight).name
            // Somebody else's list by name is an administrator's question, and still answers only what they may read.
            check("getPlaylists of the maker", client.restText(world, role, "getPlaylists", "username" to maker), may && (role in MAKERS || role == Role.Administrator))
            for (cover in listOf(id, "pl-$id")) assertEquals(may, "\"code\":70" !in client.restText(world, role, "getCoverArt", "id" to cover), "$role, $state: cover of $cover")
            if (!may) quietRest.forEach { method -> check(method, client.restText(world, role, method, "id" to id, "mediaId" to id, "query" to name, "size" to "50", "type" to "newest", "shelf" to "topPlaylists", "artist" to name, "title" to name, "genre" to name), false) }

            api.forEach { (operation, path) -> check(operation, client.api(world, role, HttpMethod.Get, path(id, name)).bodyAsText()) }
            if (!may) quietApi.forEach { operation -> check(operation, client.api(world, role, HttpMethod.Get, operation.removePrefix("GET ").replace(Regex("\\{[^}]*}"), id)).bodyAsText(), false) }
            assertEquals(if (may) 200 else 404, client.api(world, role, HttpMethod.Get, "/playlists/$id").status.value, "$role, $state: playlist")
            val items = client.api(world, role, HttpMethod.Get, "/playlists/$id/items")
            assertEquals(if (may) 200 else 404, items.status.value, "$role, $state: items")
            assertEquals(may, "track2" in items.bodyAsText(), "$role, $state: items")
            // A picture only this playlist has, directly and by a signed address.
            val picture = "picture-$id"
            Files.write(ctx.config.dataFolder.resolve("cache/api-artwork").also(Files::createDirectories).resolve(picture), byteArrayOf(1, 2, 3))
            ctx.db.write { execute("INSERT INTO api_artwork VALUES(?,'image/jpeg')", picture); execute("INSERT INTO api_artwork_item VALUES(?,'playlist',?)", picture, id) }
            assertEquals(if (may) 200 else 404, client.api(world, role, HttpMethod.Get, "/artwork/$picture").status.value, "$role, $state: artwork")
            val signed = client.api(world, role, HttpMethod.Post, "/media/urls", j("requests" to listOf(j("kind" to "artwork", "id" to picture))))
            assertEquals(if (may) 200 else 404, signed.status.value, "$role, $state: signed artwork")
            if (may) {
                val address = Json.parseToJsonElement(signed.bodyAsText()).jsonObject["urls"]!!.jsonArray.single().jsonObject["url"]!!.jsonPrimitive.content
                assertEquals(200, client.get("/$address").status.value, "$role, $state: the signed address")
                ctx.db.write { execute("DELETE FROM api_artwork_item WHERE artwork_id=?", picture) }
                assertEquals(404, client.get("/$address").status.value, "$role, $state: a signed address asks again")
            }
            // Their own data: the playlists they made, not those they were let into.
            check("GET /me/export", client.api(world, role, HttpMethod.Get, "/me/export").bodyAsText(), role in MAKERS)

            mcp.forEach { (tool, args) -> check(tool, client.tool(world, role, tool, args(id, name)).toString()) }
            if (!may) quietTools.forEach { tool -> check(tool, client.tool(world, role, tool, j("id" to id, "trackId" to id, "query" to name, "kind" to "artist").let { all ->
                val known = ctx.apiMcp.definitions.single { it["name"] == JsonPrimitive(tool) }["inputSchema"]!!.jsonObject["properties"]!!.jsonObject.keys
                JsonObject(all.filterKeys { it in known })
            }).toString(), false) }
            // Only one playlist at a time, so that pages never hide one.
            ctx.db.write { execute("DELETE FROM annotation WHERE item_type='playlist'"); execute("DELETE FROM playlist WHERE id=?", id) }
        }
        ctx.db.close()
    }

    @Test fun everyWayToChangeAPlaylistFollowsTheRule() = patiently {
        val world = world()
        val ctx = world.ctx
        lateinit var tree: RoutingNode
        application { dulcetModule(ctx); tree = routing { } }
        startApplication()

        /** One way to do [act]; answers whether the server took it, and with which refusal otherwise. */
        class Way(val path: String, val act: Act, val run: suspend (Role, String) -> String)
        suspend fun restCode(role: Role, method: String, vararg params: Pair<String, String>): String {
            val envelope = Json.parseToJsonElement(client.restText(world, role, method, *params)).jsonObject["subsonic-response"]!!.jsonObject
            return when (envelope["error"]?.jsonObject?.get("code")?.jsonPrimitive?.int) { null -> "done"; 50 -> "refused"; 70 -> "unknown"; else -> envelope.toString() }
        }
        suspend fun apiCode(role: Role, method: HttpMethod, path: String, body: JsonObject? = null, tag: String? = null): String {
            val answer = client.api(world, role, method, path, body, tag)
            return when (answer.status.value) { 200, 201, 204 -> "done"; 403 -> "refused"; 404 -> "unknown"; else -> "${answer.status} ${answer.bodyAsText()}" }
        }
        suspend fun toolCode(role: Role, name: String, args: JsonObject): String {
            val answer = client.tool(world, role, name, args)
            if (!answer.refused() && answer["error"] == null) return "done"
            return listOf("not-found" to "unknown", "forbidden" to "refused", "permission-denied" to "refused").firstOrNull { it.first in answer.toString() }?.second ?: answer.toString()
        }
        fun revision(role: Role, id: String) = ctx.apiUserData.resource("playlist", id, Principal(world.people.getValue(role), "", null, API_SCOPES))?.get("revision")?.jsonPrimitive?.content ?: "none"
        val songs = j("itemIds" to listOf("track3"))
        val ways = listOf(
            Way("createPlaylist", Act.ChangeSongs) { role, id -> restCode(role, "createPlaylist", "playlistId" to id, "songId" to "track3") },
            Way("createPlaylist", Act.ChangeDetails) { role, id -> restCode(role, "createPlaylist", "playlistId" to id, "name" to "Changed") },
            Way("updatePlaylist", Act.ChangeSongs) { role, id -> restCode(role, "updatePlaylist", "playlistId" to id, "songIdToAdd" to "track3") },
            Way("updatePlaylist", Act.ChangeSongs) { role, id -> restCode(role, "updatePlaylist", "playlistId" to id, "songIndexToRemove" to "0") },
            Way("updatePlaylist", Act.ChangeDetails) { role, id -> restCode(role, "updatePlaylist", "playlistId" to id, "name" to "Changed") },
            Way("updatePlaylist", Act.ChangeDetails) { role, id -> restCode(role, "updatePlaylist", "playlistId" to id, "comment" to "Changed") },
            Way("updatePlaylist", Act.Publish) { role, id -> restCode(role, "updatePlaylist", "playlistId" to id, "public" to "true") },
            Way("updatePlaylist", Act.Withdraw) { role, id -> restCode(role, "updatePlaylist", "playlistId" to id, "public" to "false") },
            Way("deletePlaylist", Act.Delete) { role, id -> restCode(role, "deletePlaylist", "id" to id) },
            Way("PUT /playlists/{playlistId}/items", Act.ChangeSongs) { role, id -> apiCode(role, HttpMethod.Put, "/playlists/$id/items", songs, "\"${revision(role, id)}\"") },
            Way("POST /playlists/{playlistId}/items", Act.ChangeSongs) { role, id -> apiCode(role, HttpMethod.Post, "/playlists/$id/items", songs) },
            Way("PATCH /playlists/{playlistId}/items/{entryId}", Act.ChangeSongs) { role, id -> apiCode(role, HttpMethod.Patch, "/playlists/$id/items/$id-0", j()) },
            Way("DELETE /playlists/{playlistId}/items/{entryId}", Act.ChangeSongs) { role, id -> apiCode(role, HttpMethod.Delete, "/playlists/$id/items/$id-0") },
            Way("PATCH /playlists/{playlistId}", Act.ChangeDetails) { role, id -> apiCode(role, HttpMethod.Patch, "/playlists/$id", j("name" to "Changed")) },
            Way("PATCH /playlists/{playlistId}", Act.ChangeDetails) { role, id -> apiCode(role, HttpMethod.Patch, "/playlists/$id", j("description" to "Changed")) },
            Way("PATCH /playlists/{playlistId}", Act.Publish) { role, id -> apiCode(role, HttpMethod.Patch, "/playlists/$id", j("visibility" to "public")) },
            Way("PATCH /playlists/{playlistId}", Act.Withdraw) { role, id -> apiCode(role, HttpMethod.Patch, "/playlists/$id", j("visibility" to "private")) },
            Way("DELETE /playlists/{playlistId}", Act.Delete) { role, id -> apiCode(role, HttpMethod.Delete, "/playlists/$id") },
            Way("add_to_playlist", Act.ChangeSongs) { role, id -> toolCode(role, "add_to_playlist", j("playlistId" to id, "itemIds" to listOf("track3"))) },
            Way("remove_from_playlist", Act.ChangeSongs) { role, id -> toolCode(role, "remove_from_playlist", j("playlistId" to id, "entryIds" to listOf("$id-0"), "revision" to revision(role, id))) },
            Way("delete_playlist", Act.Delete) { role, id -> toolCode(role, "delete_playlist", j("playlistId" to id, "revision" to revision(role, id))) },
        )
        // Decided: these change something of the caller's own. The first set names a playlist and needs one they may read.
        val aboutOne = setOf("scrobble", "addToDulcetLibrary", "removeFromDulcetLibrary", "PUT /me/library/{itemId}", "add_to_my_library", "PUT /me/favorites/{itemId}", "PUT /me/ratings/{itemId}", "POST /me/batch", "set_favorite", "set_rating", "POST /playlists/{playlistId}/copy", "seenDulcetPlaylist",
            // Who may name people, take them off and leave is in PlaylistPeopleTest.
            "updateDulcetPlaylistPeople")
        val elsewhere = setOf("star", "unstar", "setRating", "setDulcetLibraryShows", "addToDulcetWishlist", "removeFromDulcetWishlist",
            "rejectDulcetDiscoverMatch", "startScan", "POST /playlists", "create_playlist", "PATCH /me", "POST /me/password", "DELETE /me", "POST /me/tokens", "DELETE /me/tokens/{tokenId}",
            "DELETE /me/library/{itemId}", "DELETE /me/favorites/{itemId}", "DELETE /me/ratings/{itemId}", "POST /me/plays", "DELETE /me/plays/{playId}",
            "PUT /me/now-playing", "DELETE /me/now-playing", "remove_from_my_library", "add_to_queue", "control_playback", "delete_play", "add_wish", "DELETE /mcp", "POST /mcp", "POST /media/urls", "POST /playback/decisions", "POST /admin/scans", "POST /users", "PATCH /users/{userId}", "DELETE /users/{userId}",
            "PUT /me/devices/{deviceId}", "DELETE /me/devices/{deviceId}", "PUT /me/queue", "PATCH /me/queue", "POST /me/queue/commands", "POST /me/queue/entries", "PATCH /me/queue/entries/{entryId}",
            "DELETE /me/queue/entries/{entryId}", "PUT /me/queue/playback", "POST /me/queue/transfer", "POST /webhooks", "PATCH /webhooks/{webhookId}", "DELETE /webhooks/{webhookId}", "POST /webhooks/{webhookId}/test",
            "POST /me/wishes", "POST /me/wishes/cancellations", "DELETE /me/wishes/{wishId}", "POST /me/wishes/{wishId}/reject-match", "PATCH /admin/wishes/{wishId}", "POST /discover/rejected-matches",
            // Requests for playlists and what a worker makes of them are the caller's own; what they do to a made one is in PlaylistMakerTest.
            "setDulcetPlaylistMaker", "saveDulcetPlaylistRecipe", "removeDulcetPlaylistRecipe", "askDulcetPlaylistQuestions", "makeDulcetPlaylist", "cancelDulcetPlaylist", "undoDulcetPlaylist",
            "PATCH /me/playlist-maker", "POST /me/playlist-maker/listening", "DELETE /me/playlist-maker/listening/{source}", "POST /me/playlist-recipes", "PATCH /me/playlist-recipes/{recipeId}", "DELETE /me/playlist-recipes/{recipeId}",
            "POST /me/playlist-recipes/{recipeId}/make", "POST /me/playlist-recipes/{recipeId}/questions", "POST /me/playlist-recipes/{recipeId}/cancel", "POST /me/playlist-recipes/{recipeId}/undo",
            // Folders are the caller's own, and what may go into them is in PlaylistFoldersTest.
            "createDulcetPlaylistFolder", "updateDulcetPlaylistFolder", "deleteDulcetPlaylistFolder", "moveDulcetPlaylists", "POST /me/playlist-folders", "PATCH /me/playlist-folders/{folderId}", "DELETE /me/playlist-folders/{folderId}",
            "PUT /me/playlist-folders/{folderId}/playlists/{playlistId}", "DELETE /me/playlist-folders/{folderId}/playlists/{playlistId}",
            // Rules are their maker's alone; who else may see or change what is in SmartPlaylistsTest.
            "createDulcetSmartPlaylist", "updateDulcetSmartPlaylist", "previewDulcetSmartPlaylist", "POST /me/smart-playlists", "POST /me/smart-playlists/preview", "PUT /me/smart-playlists/{playlistId}",
            "POST /session", "POST /session/challenge", "POST /device-requests", "POST /device-requests/claim", "POST /me/device-requests/{code}", "POST /playlist-jobs/claim", "POST /playlist-jobs/{jobId}/alive", "POST /playlist-jobs/{jobId}/finish", "POST /playlist-jobs/{jobId}/mcp", "DELETE /playlist-jobs/{jobId}/mcp",
            "POST /dj/rows/claim", "POST /dj/rows/{row}", "PUT /dj/files/{id}", "POST /dj/questions/claim", "POST /dj/questions/{question}",
            "POST /wish-jobs/claim", "PATCH /wish-jobs/{jobId}", "POST /wish-jobs/{jobId}/alive", "POST /wish-jobs/{jobId}/finish", "claim_wish_job", "update_wish_job", "finish_wish_job", "list_wish_jobs",
            "PUT /admin/wish-delivery", "POST /admin/wishes/{wishId}/approve", "PUT /admin/connections/lidarr", "DELETE /admin/connections/lidarr", "POST /admin/connections/lidarr/test")
        val paths = ways.map { it.path }.toSet()
        assertEquals(WRITING_REST, (paths + aboutOne + elsewhere).filter { " " !in it && "_" !in it }.toSet(), "Every /rest method that writes needs a decision here")
        val others = operations(tree).filter { !it.startsWith("GET ") && !it.startsWith("HEAD ") }.toSet()
        assertEquals(emptySet(), others - paths - aboutOne - elsewhere, "Every operation under /dulcet/v1 that writes needs a decision here")
        assertEquals(emptySet(), ctx.apiMcp.definitions.filterNot { it["x-dulcet-scope"]!!.jsonPrimitive.content.endsWith(":read") }.map { it["name"]!!.jsonPrimitive.content }.toSet() - paths - aboutOne - elsewhere,
            "Every MCP tool that writes needs a decision here")

        for (state in State.entries) for (role in Role.entries) {
            val may = reads(role, state)
            for (way in ways) {
                if ((way.act == Act.Publish && state == State.Public) || (way.act == Act.Withdraw && state != State.Public)) continue
                val (id, _) = world.playlist(state, role)
                val before = world.stored(id)
                val head = ctx.journal.head()
                val answer = way.run(role, id)
                val allowed = changes(role, state, way.act)
                val case = "$role, $state: ${way.act} by ${way.path}"
                // Deleting an id that is not there succeeds in Dulcet API, so one they may not know of does too.
                val hidden = if (way.act == Act.Delete && way.path in setOf("DELETE /playlists/{playlistId}", "delete_playlist")) "done" else "unknown"
                assertEquals(if (allowed) "done" else if (may) "refused" else hidden, answer, case)
                if (allowed) assertNotEquals(before, world.stored(id), case) else {
                    assertEquals(before, world.stored(id), case)
                    assertEquals(head, ctx.journal.head(), "$case: a refusal leaves nothing behind")
                }
                ctx.db.write { execute("DELETE FROM playlist WHERE id=?", id) }
            }
            // What they are told they may do is the same table that the writes were just held against.
            if (may) {
                val told = world.playlist(state, role).first
                fun allowed(act: Act) = changes(role, state, act)
                val flip = allowed(if (state == State.Public) Act.Withdraw else Act.Publish)
                val shared = role in MEMBERS
                val rest = Json.parseToJsonElement(client.restText(world, role, "getPlaylist", "id" to told)).jsonObject["subsonic-response"]!!.jsonObject["playlist"]!!.jsonObject
                val flags = mapOf("dulcetMayRename" to allowed(Act.ChangeDetails), "dulcetMayPublish" to flip, "dulcetMayDelete" to allowed(Act.Delete), "dulcetShared" to shared)
                assertEquals(!allowed(Act.ChangeSongs), rest.getValue("readonly").jsonPrimitive.boolean, "$role, $state")
                val people = if (state == State.Private || role !in MEMBERS && role !in MAKERS) null else 3
                assertEquals(listOf(people, people), listOf(rest["dulcetPeople"], Json.parseToJsonElement(client.api(world, role, HttpMethod.Get, "/playlists/$told").bodyAsText()).jsonObject["peopleCount"]).map { it?.jsonPrimitive?.int }, "$role, $state: how many people")
                for ((field, so) in flags) assertEquals(if (so) JsonPrimitive(true) else null, rest[field], "$role, $state: $field")
                val listed = client.restText(world, role, "getPlaylists")
                assertTrue(JsonObject(rest - "entry").toString() in listed, "$role, $state: the list says the same: $listed")
                val resource = Json.parseToJsonElement(client.api(world, role, HttpMethod.Get, "/playlists/$told").bodyAsText()).jsonObject
                assertEquals(j("readOnly" to !allowed(Act.ChangeSongs), "sharedWithMe" to shared, "permissions" to j("editDetails" to allowed(Act.ChangeDetails), "changeVisibility" to flip, "delete" to allowed(Act.Delete), "editRules" to false)),
                    JsonObject(resource.filterKeys { it in setOf("readOnly", "sharedWithMe", "permissions") }), "$role, $state")
                ctx.db.write { execute("DELETE FROM playlist WHERE id=?", told) }
            }
            // Sending back what is already so is no change, needs no say over it and writes nothing for a reader.
            val (id, name) = world.playlist(state, role)
            val before = world.stored(id)
            val expected = if (may) "done" else "unknown"
            assertEquals(expected, restCode(role, "updatePlaylist", "playlistId" to id, "name" to name, "comment" to "Canary comment", "public" to "${state == State.Public}"), "$role, $state")
            assertEquals(expected, apiCode(role, HttpMethod.Patch, "/playlists/$id", j("name" to name, "description" to "Canary comment", "visibility" to if (state == State.Public) "public" else "private")), "$role, $state")
            assertEquals(before, world.stored(id))
            // What they keep about a playlist of their own accord takes one they may read.
            assertEquals(expected, apiCode(role, HttpMethod.Put, "/me/favorites/$id"), "$role, $state: favourite")
            assertEquals(expected, apiCode(role, HttpMethod.Put, "/me/ratings/$id", j("rating" to 8)), "$role, $state: rating")
            assertEquals(expected, toolCode(role, "set_favorite", j("itemId" to id, "favorite" to true)), "$role, $state: set_favorite")
            assertEquals(expected, toolCode(role, "set_rating", j("itemId" to id, "rating" to 8)), "$role, $state: set_rating")
            val batch = client.api(world, role, HttpMethod.Post, "/me/batch", j("operations" to listOf(j("op" to "favorite", "itemId" to id)))).bodyAsText()
            assertEquals(may, "\"status\":200" in batch, "$role, $state: $batch")
            assertEquals(expected, restCode(role, "addToDulcetLibrary", "playlistId" to id), "$role, $state: kept")
            assertEquals(expected, apiCode(role, HttpMethod.Put, "/me/library/$id"), "$role, $state: kept")
            assertEquals(expected, toolCode(role, "add_to_my_library", j("itemId" to id)), "$role, $state: kept")
            assertEquals("done", restCode(role, "removeFromDulcetLibrary", "playlistId" to id), "$role, $state: let go")
            assertEquals(expected, apiCode(role, HttpMethod.Post, "/playlists/$id/copy", j("name" to "Copy")), "$role, $state: copied")
            assertEquals(expected, restCode(role, "seenDulcetPlaylist", "id" to id), "$role, $state: seen")
            // Letting go is always possible, and says nothing about whether there is such a playlist.
            assertEquals("done", apiCode(role, HttpMethod.Delete, "/me/favorites/$id"), "$role, $state: unfavourite")
            val person = world.people.getValue(role).id
            ctx.db.write { execute("DELETE FROM annotation WHERE item_id=?", id) }
            assertEquals("done", restCode(role, "scrobble", "id" to "track", "time" to "5000", "dulcetContextType" to "playlist", "dulcetContextId" to id))
            assertEquals(if (may) 1L else 0L, ctx.db.read { long("SELECT COUNT(*) FROM annotation WHERE user_id=? AND item_type='playlist' AND item_id=?", person, id) }, "$role, $state: play context")
            ctx.db.write { execute("DELETE FROM playlist WHERE id=?", id) }
        }
        // A new playlist starts in the Server Library only with the right.
        for (role in Role.entries) assertEquals(if (role.right || role == Role.Administrator) "done" else "refused",
            apiCode(role, HttpMethod.Post, "/playlists", j("name" to "New", "visibility" to "public")), "$role: created public")
        ctx.db.close()
    }

    companion object {
        /** The account permission that lets somebody publish. */
        private const val RIGHT = "publishPlaylists"
        private const val PASSWORD = "playlist-access-password"
        private val MAKERS = setOf(Role.MakerWithRight, Role.MakerWithout)
        private val MEMBERS = setOf(Role.MemberWithRight, Role.MemberWithout)
        private val WRITING_REST = setOf("createDulcetPlaylistFolder", "updateDulcetPlaylistFolder", "deleteDulcetPlaylistFolder", "moveDulcetPlaylists", "star", "unstar", "setRating", "scrobble", "createPlaylist", "updatePlaylist", "deletePlaylist", "setDulcetLibraryShows",
            "addToDulcetLibrary", "removeFromDulcetLibrary", "addToDulcetWishlist", "removeFromDulcetWishlist", "rejectDulcetDiscoverMatch", "startScan",
            "setDulcetPlaylistMaker", "saveDulcetPlaylistRecipe", "removeDulcetPlaylistRecipe", "askDulcetPlaylistQuestions", "makeDulcetPlaylist", "cancelDulcetPlaylist", "undoDulcetPlaylist",
            "updateDulcetPlaylistPeople", "seenDulcetPlaylist", "createDulcetSmartPlaylist", "updateDulcetSmartPlaylist", "previewDulcetSmartPlaylist")
    }
}
