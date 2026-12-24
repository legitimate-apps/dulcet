package com.legitimateapps.dulcet.server.v1

import com.legitimateapps.dulcet.server.SERVER_VERSION
import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.auth.User
import com.legitimateapps.dulcet.server.playlists.Elsewhere
import com.legitimateapps.dulcet.server.playlists.PlaylistMaker
import com.legitimateapps.dulcet.server.playlists.PlaylistSeed
import com.legitimateapps.dulcet.server.playlists.PlaylistTools
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** The routes of [PlaylistMaker]: a person's own requests, and the jobs a worker fetches for them. */
class ApiPlaylistMaker(private val ctx: ServerContext) {
    private val maker get() = ctx.playlistMaker

    fun install(route: Route) {
        with(route.whole(ctx)) {
            get("/me/playlist-maker") { val p = call.principal(ctx, "user:read"); call.send(maker.taste(p.user)) }
            patch("/me/playlist-maker") {
                val p = call.principal(ctx, "user:write"); call.send(describe(p.user, call.body()))
            }
            post("/me/playlist-maker/listening") {
                val p = call.principal(ctx, "user:write"); val body = call.body()
                val songs = body.list("items", 5000)?.map { it as? JsonObject ?: refuse("items holds objects") } ?: refuse("items is required")
                call.send(maker.bring(p.user, id(body.text("source", 40)) ?: refuse("source is required"), songs.map { song ->
                    fun number(name: String) = song[name]?.takeIf { it != JsonNull }?.let { (it as? JsonPrimitive)?.takeUnless { n -> n.isString }?.intOrNull?.takeIf { n -> n in 0..1_000_000 } ?: refuse("$name is a number") } ?: 0
                    Elsewhere(song.text("artist", 500) ?: refuse("artist is required"), song.text("title", 500) ?: refuse("title is required"), number("plays"), song.time("lastPlayedAt"), song.time("addedAt"), song.flag("favorite"))
                }))
            }
            delete("/me/playlist-maker/listening/{source}") { val p = call.principal(ctx, "user:delete"); maker.forget(p.user, call.parameters["source"]!!); call.send(JsonNull, 204) }

            get("/me/playlist-recipes") { val p = call.principal(ctx, "user:read"); call.send(j("items" to maker.list(p.user))) }
            post("/me/playlist-recipes") {
                val p = call.principal(ctx, "user:write"); val body = call.body(); val made = maker.create(p.user, change(body)); val id = made.getValue("id").jsonPrimitive.content
                call.header(HttpHeaders.Location, call.apiLocation("/dulcet/v1/me/playlist-recipes/$id"))
                call.send(if (body.flag("make")) maker.make(p.user, id, change(j())) else made, 201)
            }
            get("/me/playlist-recipes/{recipeId}") { val p = call.principal(ctx, "user:read"); call.send(maker.get(p.user, call.recipe())) }
            patch("/me/playlist-recipes/{recipeId}") { val p = call.principal(ctx, "user:write"); call.send(maker.change(p.user, call.recipe(), change(call.body()))) }
            delete("/me/playlist-recipes/{recipeId}") { val p = call.principal(ctx, "user:delete"); maker.pass(p.user, call.recipe()); call.send(JsonNull, 204) }
            post("/me/playlist-recipes/{recipeId}/make") { val p = call.principal(ctx, "user:write"); call.send(maker.make(p.user, call.recipe(), change(call.body())), 202) }
            post("/me/playlist-recipes/{recipeId}/questions") { val p = call.principal(ctx, "user:write"); call.send(maker.ask(p.user, call.recipe()), 202) }
            post("/me/playlist-recipes/{recipeId}/cancel") { val p = call.principal(ctx, "user:write"); call.send(maker.cancel(p.user, call.recipe())) }
            post("/me/playlist-recipes/{recipeId}/undo") { val p = call.principal(ctx, "user:write"); call.send(maker.undo(p.user, call.recipe())) }
            post("/playlists/{playlistId}/copy") {
                val p = call.principal(ctx, "user:write"); val copy = ctx.apiUserData.copy(p, call.parameters["playlistId"]!!, call.body().text("name", 200))
                call.header(HttpHeaders.Location, call.apiLocation("/dulcet/v1/playlists/${copy.getValue("id").jsonPrimitive.content}")); call.send(copy, 201)
            }
        }
        // These read the whole library first, or may wait for it, so they stay out of a transaction.
        route.get("/me/playlist-recipes/{recipeId}/ingredients") { val p = call.principal(ctx, "user:read"); call.send(withContext(Dispatchers.IO) { maker.ingredients(p.user, call.recipe(), change(j())) }) }
        route.post("/playlist-jobs/claim") {
            val p = call.principal(ctx, PlaylistMaker.MAKE)
            val offered = call.body().list("makers", 8)?.map { it as? JsonObject ?: refuse("makers holds objects") }?.map { PlaylistMaker.MakerName(id(it.text("id", 40)) ?: refuse("A maker needs an id"), it.text("name", 80) ?: refuse("A maker needs a name")) }?.distinctBy { it.id }?.ifEmpty { null } ?: refuse("makers is required")
            val job = withContext(Dispatchers.IO) { maker.claim(p.user, p.tokenId, offered) { ctx.apiAuth.currentPrincipal(p)?.scopes.orEmpty().contains(PlaylistMaker.MAKE) } }
            if (job == null) return@post call.send(JsonNull, 204)
            val tools = job["tools"] as? JsonObject
            call.response.headers.append(HttpHeaders.CacheControl, "no-store")
            call.send(if (tools == null) job else JsonObject(job + j("tools" to j("url" to "${call.origin()}${tools.getValue("path").jsonPrimitive.content}", "token" to tools["token"]))), cacheable = false)
        }
        route.post("/playlist-jobs/{jobId}/alive") { val p = call.principal(ctx, PlaylistMaker.MAKE); call.send(j("state" to maker.alive(p.user, call.parameters["jobId"]!!))) }
        route.post("/playlist-jobs/{jobId}/finish") {
            val p = call.principal(ctx, PlaylistMaker.MAKE); val body = call.body()
            val outcome = body.text("outcome", 20).also { if (it !in setOf("done", "failed", "full")) refuse("outcome is done, failed or full") }
            call.send(j("state" to withContext(Dispatchers.IO) { maker.finish(p.user, call.parameters["jobId"]!!, outcome == "done", body.text("text", 100_000, empty = true).orEmpty(), isFull = outcome == "full") }))
        }
        route.post("/playlist-jobs/{jobId}/mcp") { tools(call) }
        for (method in listOf(HttpMethod.Get, HttpMethod.Delete)) route.route("/playlist-jobs/{jobId}/mcp", method) { handle { call.response.headers.append(HttpHeaders.Allow, "POST"); call.respond(HttpStatusCode.MethodNotAllowed) } }
    }

    /** The tools of one job over streamable HTTP, without a session: its token says which job this is, and opens nothing else. */
    private suspend fun tools(call: ApplicationCall) {
        ctx.apiMcp.validateOrigin(call)
        val token = call.request.headers[HttpHeaders.Authorization]?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)?.trim().orEmpty()
        val session = maker.session(call.parameters["jobId"]!!, token) ?: throw ApiProblem(401, "unauthenticated")
        val message = try { call.body() } catch (_: ApiProblem) { return call.send(failure(JsonNull, -32700, "Parse error")) }
        val id = message["id"] ?: return call.respond(HttpStatusCode.Accepted)
        val params = message["params"] as? JsonObject ?: j()
        val result = when ((message["method"] as? JsonPrimitive)?.contentOrNull) {
            "initialize" -> j("protocolVersion" to (params["protocolVersion"] as? JsonPrimitive)?.contentOrNull.takeIf { it in protocols }.let { it ?: protocols.last() }, "capabilities" to j("tools" to j("listChanged" to false)), "serverInfo" to j("name" to "Dulcet Server", "version" to SERVER_VERSION))
            "ping" -> j()
            "tools/list" -> j("tools" to PlaylistTools.definitions)
            "tools/call" -> {
                val (text, failed) = withContext(Dispatchers.IO) { maker.call(session, (params["name"] as? JsonPrimitive)?.contentOrNull.orEmpty(), params["arguments"] as? JsonObject ?: j()) }
                j("content" to listOf(j("type" to "text", "text" to text)), "isError" to failed)
            }
            else -> return call.send(failure(id, -32601, "Method not found"))
        }
        call.send(j("jsonrpc" to "2.0", "id" to id, "result" to result))
    }
    private fun failure(id: JsonElement, code: Int, message: String) = j("jsonrpc" to "2.0", "id" to id, "error" to j("code" to code, "message" to message))

    // ---- what comes in -----------------------------------------------------------------------------------------

    private fun refuse(detail: String): Nothing = throw ApiProblem(400, "invalid-request", detail)
    private fun ApplicationCall.recipe() = parameters["recipeId"]!!
    private fun id(value: String?) = value?.also { if (!plainId.matches(it)) refuse("An id is made of lowercase letters, digits, dots and dashes") }
    private fun JsonObject.text(name: String, most: Int, empty: Boolean = false): String? {
        val value = get(name)?.takeIf { it != JsonNull } ?: return null
        val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim() ?: refuse("$name is text")
        if (text.length > most || text.isEmpty() && !empty) refuse("$name has 1 to $most characters")
        return text
    }
    private fun JsonObject.list(name: String, most: Int): JsonArray? = get(name)?.takeIf { it != JsonNull }?.let { (it as? JsonArray)?.takeIf { list -> list.size <= most } ?: refuse("$name is a list of at most $most") }
    private fun JsonObject.flag(name: String): Boolean = get(name)?.takeIf { it != JsonNull }?.let { (it as? JsonPrimitive)?.takeUnless { flag -> flag.isString }?.booleanOrNull ?: refuse("$name is true or false") } ?: false
    private fun JsonObject.time(name: String): Long? = text(name, 40)?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() ?: refuse("$name is a time") }
    internal fun describe(user: User, body: JsonObject): JsonObject {
        val zone = body.text("timeZone", 80)?.also { if (runCatching { ZoneId.of(it) }.isFailure) refuse("Unknown time zone") }
        return maker.describe(user, body.text("about", 10_000, empty = true), body.list("never", 500)?.map { (it as? JsonPrimitive)?.takeIf { name -> name.isString }?.content?.trim()?.takeIf { name -> name.length in 1..200 } ?: refuse("never holds names of artists") }, zone)
    }
    internal fun change(body: JsonObject) = PlaylistMaker.Change(body.text("title", 200), body.text("request", 2000), body.list("seeds", 12)?.map { seed ->
        PlaylistSeed((seed as? JsonObject)?.text("type", 10)?.takeIf { it in setOf("artist", "album", "track", "playlist") } ?: refuse("A seed is an artist, an album, a track or a playlist"), seed.text("id", 200) ?: refuse("A seed needs an id"))
    }, id(body.text("maker", 40)))

    private companion object {
        val plainId = Regex("[a-z0-9][a-z0-9.-]*")
        val protocols = listOf("2025-03-26", "2025-06-18", "2025-11-25")
    }
}
