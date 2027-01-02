package com.legitimateapps.dulcet.server.v1

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.dj.*
import io.ktor.http.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

internal class ApiDj(private val ctx: ServerContext) {
    fun install(route: Route) {
        route.post("/dj/rows/claim") {
            val p = call.principal(ctx, Dj.MAKE)
            val body = call.body()
            val wait = if ("wait" in body) body.integer("wait").also { require(it in 0..30) }.toInt() else 0
            val row = withContext(Dispatchers.IO) { ctx.dj.claim(p, wait) }
            call.response.headers.append(HttpHeaders.CacheControl, "no-store")
            if (row == null) call.send(JsonNull, 204) else call.send(row)
        }
        route.post("/dj/rows/{row}") {
            val p = call.principal(ctx, Dj.MAKE)
            val changes = call.body()["changes"] as? JsonArray ?: invalid()
            require(changes.size <= 11)
            val answer = changes.map { change(it as? JsonObject ?: invalid()) }
            val id = call.pathParameters["row"]!!
            call.send(withContext(Dispatchers.IO) {
                ctx.db.read { ctx.dj.answer(ctx.apiAuth.live(p, Dj.MAKE).user, id, answer) }
            })
        }
        route.put("/dj/files/{id}") {
            val p = call.principal(ctx, Dj.MAKE)
            val id = call.pathParameters["id"]!!
            require(DjFiles.valid.matches(id))
            val query = call.request.queryParameters
            val pair = Neighbours(query["from"] ?: invalid(), query["to"] ?: invalid())
            fun allowed() = ctx.db.read {
                val user = ctx.apiAuth.live(p, Dj.MAKE).user
                for (song in listOf(pair.from, pair.to)) {
                    if (ctx.serviceSongs.isId(song) || !ctx.access.canReadCatalog(user.id, "track", song)) throw ApiProblem(404, "not-found")
                }
            }
            allowed()
            if ((call.request.contentLength() ?: 0) > DjFiles.MAX_BYTES) throw ApiProblem(413, "invalid-request")
            require(call.request.contentType().match(ContentType.parse("audio/flac")))
            val created = withContext(Dispatchers.IO) { ctx.dj.files.put(id, pair, call.receiveChannel(), ::allowed) }
            call.respond(if (created) HttpStatusCode.Created else HttpStatusCode.OK)
        }
        route.post("/dj/questions/claim") {
            val p = call.principal(ctx, Dj.MAKE)
            val body = call.body()
            val wait = if ("wait" in body) body.integer("wait").also { require(it in 0..30) }.toInt() else 0
            val question = ctx.dj.questions.claim(p, wait)
            call.response.headers.append(HttpHeaders.CacheControl, "no-store")
            if (question == null) call.send(JsonNull, 204) else call.send(question)
        }
        route.post("/dj/questions/{question}") {
            val p = call.principal(ctx, Dj.MAKE)
            val songs = call.body()["songs"] as? JsonArray ?: invalid()
            require(songs.size <= 2000)
            val ids = songs.map { (it as? JsonPrimitive)?.takeIf { item -> item.isString && item.content.isNotEmpty() }?.content ?: invalid() }
            val id = call.pathParameters["question"]!!
            call.send(withContext(Dispatchers.IO) {
                ctx.db.read { ctx.dj.questions.answer(ctx.apiAuth.live(p, Dj.MAKE).user, id, ids) }
            })
        }
    }

    private fun invalid(): Nothing = throw ApiProblem(400, "invalid-request")
    private fun JsonObject.text(name: String) = (get(name) as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotEmpty() }?.content ?: invalid()
    private fun JsonObject.number(name: String) = (get(name) as? JsonPrimitive)?.takeUnless { it.isString } ?: invalid()
    private fun JsonObject.integer(name: String) = number(name).content.toLongOrNull() ?: invalid()

    private fun change(value: JsonObject): JsonObject {
        val state = value.text("state")
        val pair = j("from" to value.text("from"), "to" to value.text("to"), "state" to state)
        if (state == "none" || state == "making") return pair
        require(state == "ready" && DjFiles.valid.matches(value.text("id")))
        val way = value.text("way")
        require(way.length <= 64 && way.none(Char::isWhitespace))
        val gain = value.number("gain").doubleOrNull?.takeIf { it.isFinite() } ?: invalid()
        fun time(key: String) = value.integer(key).also { require(it >= 0) }
        return JsonObject(pair + j("id" to value["id"], "exitAt" to time("exitAt"), "offset" to value.integer("offset"),
            "showsAt" to time("showsAt"), "duration" to time("duration"), "gain" to gain, "way" to way))
    }
}
