package com.legitimateapps.dulcet.server.v1

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.playlists.SmartRules
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.routing.*
import java.util.UUID
import kotlinx.serialization.json.*

/** The rules of the requesting user's own playlists. The playlist itself is at `/playlists/{id}` with all others. */
class ApiSmartPlaylists(private val ctx: ServerContext) {
    private val smart get() = ctx.smartPlaylists

    fun install(route: Route) = with(route.whole(ctx)) {
        post("/me/smart-playlists") {
            val p = call.principal(ctx, "user:write"); val body = call.body()
            val id = smart.create(p.user.id, UUID.randomUUID().toString(), body.name() ?: throw ApiProblem(400, "invalid-request", "name is required"), body.rules())
            call.header(HttpHeaders.Location, call.apiLocation("/dulcet/v1/playlists/$id")); call.send(ctx.apiUserData.resource("playlist", id, p)!!, 201)
        }
        post("/me/smart-playlists/preview", write = false) {
            val p = call.principal(ctx, "user:read"); val now = smart.preview(p.user.id, call.body().rules(), null)
            call.send(j("itemCount" to now.songs, "durationMs" to now.seconds * 1000))
        }
        get("/me/smart-playlists/{playlistId}") {
            val p = call.principal(ctx, "user:read"); call.send(j("rules" to smart.rules(p.user.id, call.playlist())))
        }
        put("/me/smart-playlists/{playlistId}") {
            val p = call.principal(ctx, "user:write"); val body = call.body()
            smart.change(p.user.id, call.playlist(), body.name(), body.rules()); call.send(ctx.apiUserData.resource("playlist", call.playlist(), p)!!)
        }
    }

    private fun ApplicationCall.playlist() = parameters["playlistId"]!!
    private fun JsonObject.rules() = SmartRules.read(get("rules") as? JsonObject ?: throw ApiProblem(400, "invalid-request", "rules is an object"))
    private fun JsonObject.name(): String? = get("name")?.takeIf { it != JsonNull }?.let { value ->
        (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw ApiProblem(400, "invalid-request", "name is text")
    }
}
