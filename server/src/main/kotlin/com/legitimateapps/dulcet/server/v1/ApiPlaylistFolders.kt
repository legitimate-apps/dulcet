package com.legitimateapps.dulcet.server.v1

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.playlists.PlaylistFolder
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.routing.*
import java.util.UUID
import kotlinx.serialization.json.*

/** The routes of the requesting user's own playlist folders. */
class ApiPlaylistFolders(private val ctx: ServerContext) {
    private val folders get() = ctx.playlistFolders

    fun install(route: Route) = with(route.whole(ctx)) {
        get("/me/playlist-folders") {
            val p = call.principal(ctx, "user:read"); call.send(j("items" to all(p.user.id)))
        }
        post("/me/playlist-folders") {
            val p = call.principal(ctx, "user:write"); val body = call.body()
            // Unlike a device that comes back online, whoever asks here can be told that the folder around it is gone.
            val parent = body.words("parentId")?.also { id -> if (folders.list(p.user.id).none { it.id == id }) throw ApiProblem(404, "not-found") }
            val made = folders.create(p.user.id, UUID.randomUUID().toString(), body.words("name") ?: throw ApiProblem(400, "invalid-request", "name is required"), parent)
            call.header(HttpHeaders.Location, call.apiLocation("/dulcet/v1/me/playlist-folders/${made.id}")); call.send(described(made), 201)
        }
        patch("/me/playlist-folders/{folderId}") {
            val p = call.principal(ctx, "user:write"); val body = call.body()
            call.send(described(folders.change(p.user.id, call.folder(), body.words("name"), if (body["parentId"] == JsonNull) "" else body.words("parentId"))))
        }
        delete("/me/playlist-folders/{folderId}") { val p = call.principal(ctx, "user:delete"); folders.delete(p.user.id, call.folder()); call.send(JsonNull, 204) }
        put("/me/playlist-folders/{folderId}/playlists/{playlistId}") {
            val p = call.principal(ctx, "user:write")
            if (folders.move(p.user.id, listOf(call.playlist()), call.folder()) == 0) throw ApiProblem(404, "not-found")
            call.send(JsonNull, 204)
        }
        delete("/me/playlist-folders/{folderId}/playlists/{playlistId}") {
            val p = call.principal(ctx, "user:write")
            if (folders.place(p.user.id, call.playlist()) == call.folder()) folders.move(p.user.id, listOf(call.playlist()), null)
            call.send(JsonNull, 204)
        }
    }

    /** Every folder of theirs with the playlists directly in it. */
    fun all(userId: String): List<JsonObject> {
        val inside = folders.places(userId).entries.groupBy({ it.value }, { it.key })
        return folders.list(userId).map { JsonObject(described(it) + j("playlistIds" to inside[it.id].orEmpty())) }
    }

    private fun described(folder: PlaylistFolder) = j("id" to folder.id, "name" to folder.name, "parentId" to folder.parent)
    private fun ApplicationCall.folder() = parameters["folderId"]!!
    private fun ApplicationCall.playlist() = parameters["playlistId"]!!
    private fun JsonObject.words(name: String): String? = get(name)?.takeIf { it != JsonNull }?.let { value ->
        (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw ApiProblem(400, "invalid-request", "$name is text")
    }
}
