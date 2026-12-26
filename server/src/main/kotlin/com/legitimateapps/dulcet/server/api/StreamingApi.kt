package com.legitimateapps.dulcet.server.api

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.legacyBase
import com.legitimateapps.dulcet.server.streaming.AskedAlbum
import com.legitimateapps.dulcet.server.streaming.AskedSong
import com.legitimateapps.dulcet.server.streaming.MusicAssistantFailure
import com.legitimateapps.dulcet.server.streaming.Players
import com.legitimateapps.dulcet.server.streaming.ServiceKind
import com.legitimateapps.dulcet.server.streaming.ServiceWords
import com.legitimateapps.dulcet.server.streaming.StreamingServices
import com.legitimateapps.dulcet.server.v1.j
import com.legitimateapps.dulcet.server.v1.origin
import io.ktor.http.HttpMethod
import io.ktor.server.request.httpMethod
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.doubleOrNull

/**
 * `dulcetStreaming` (docs/dulcet-server/dulcet-streaming-extension.md): the streaming services a person
 * has connected, in the order they are asked, and the steps that connect another one. What somebody
 * types into a step comes in a request's body (`formPost`), never in an address.
 */
fun streamingHandlers(ctx: ServerContext): Map<String, Handler> {
    val services = ctx.serviceSongs.services ?: return emptyMap()
    fun handler(block: suspend (Call) -> Reply): Handler = { call -> extensionCall {
        try { block(call) } catch (error: MusicAssistantFailure) {
            val problem = ServiceWords.failure(error)
            throw SubsonicError(0, problem.message, problem.reason)
        }
    } }
    fun person(call: Call) = j("person" to call.user.id, "personName" to (services.personName(call.user.id) ?: call.user.name))
    fun answer(call: Call): Reply {
        val more = services.more
        return extensionReply("dulcetStreaming", JsonObject(person(call) + j(
            "service" to services.of(call.user.id).map { source -> JsonObject(j("id" to source.instance, "service" to source.service, "label" to source.label, "own" to source.own, "working" to source.working).filterValues { it != JsonNull }) },
            "available" to StreamingServices.OFFERED,
            "more" to more.keys,
            "about" to (ServiceKind.ALL + more).values.map { kind ->
                JsonObject(j("service" to kind.id, "name" to kind.name, "color" to kind.color, "needs" to kind.needs, "needsApp" to true.takeIf { StreamingServices.needsApp(kind.id) }, "tried" to kind.tried, "symbol" to kind.symbol).filterValues { it != JsonNull })
            },
        )))
    }
    fun step(call: Call, value: JsonObject): Reply {
        val local = if ("shortUrl" in value && ctx.connections.publicSignIn(call.user)?.startsWith("https://") != true) j("homeOnly" to true) else emptyMap()
        return extensionReply("dulcetStreamingStep", JsonObject(value + person(call) + local))
    }
    fun origin(call: Call): String {
        val here = call.ktor.legacyBase() ?: call.ktor.origin()
        if (!here.startsWith("https://") && (call.ktor.legacyBase() != null || ctx.config.publicUrl?.startsWith("https://") != true) && !Players.fromHome(call.ktor)) {
            throw SubsonicError(0, "Connect at home or use the server's HTTPS address.", "https-required")
        }
        return ctx.connections.publicSignIn(call.user) ?: here
    }
    return mapOf(
        "getDulcetStreaming" to handler { c -> answer(c) },
        "getDulcetStreamingFinds" to handler { c ->
            extensionReply("dulcetStreamingFinds", j(
                "brings" to ctx.radio.brings(c.required("station")),
                "song" to ctx.radio.shown(c.user.id, c.required("station")).map { j("id" to it.id, "title" to it.title, "artist" to it.artist, "coverArt" to it.id, "playable" to ctx.serviceSongs.isId(it.id)) },
            ))
        },
        "findDulcetStreamingSongs" to handler { c ->
            val asked = runCatching { (Json.parseToJsonElement(c.required("songs")) as JsonArray).map { it as JsonObject; AskedSong.of(it) } }.getOrNull()?.takeIf { it.size in 1..25 }
                ?: throw SubsonicError(0, "songs is a JSON array of 1 to 25, each with key, artist and title", "invalid-request")
            val album = c.param("album")?.let { text ->
                runCatching { AskedAlbum.of(Json.parseToJsonElement(text) as JsonObject) }.getOrElse { throw SubsonicError(0, "album is a JSON object with title and artist", "invalid-request") }
            }
            val answer = ctx.serviceSongs.look(c.user.id, asked, album)
            extensionReply("dulcetStreamingSongs", j(
                "found" to answer.found.map { (key, song) -> j("key" to key, "song" to ctx.serviceSongs.node(song).toJson()) },
                "waiting" to answer.waiting, "missing" to answer.missing, *listOfNotNull(answer.albumFound?.let { "albumFound" to it }).toTypedArray(),
            ))
        },
        "orderDulcetStreaming" to handler { c -> services.order(c.user.id, c.params("id")); answer(c) },
        "disconnectDulcetStreaming" to handler { c -> services.disconnect(c.user.id, c.required("id")); answer(c) },
        "connectDulcetStreaming" to handler { c ->
            val service = c.required("service")
            // Said as a step that failed, so the person reads why where they tapped.
            step(c, try { services.connect(c.user.id, service, origin(c), c.param("app")) } catch (error: MusicAssistantFailure) {
                val problem = ServiceWords.failure(error)
                j("id" to "", "service" to service, "type" to "failed", "error" to problem.message, "reason" to problem.reason)
            } catch (error: SubsonicError) {
                if (error.reason != "https-required") throw error
                j("id" to "", "service" to service, "type" to "failed", "error" to "Only at home: this server has no https address yet", "reason" to error.reason)
            })
        },
        "getDulcetStreamingStep" to handler { c -> step(c, services.step(c.user.id, c.required("id"), origin(c))) },
        "answerDulcetStreamingStep" to handler { c ->
            if (c.ktor.request.httpMethod != HttpMethod.Post || c.ktor.request.queryParameters["values"] != null) throw SubsonicError(0, "values belong in the body of a POST", "invalid-request")
            val values = runCatching { Json.parseToJsonElement(c.required("values")) as JsonObject }.getOrElse { throw SubsonicError(0, "values is a JSON object", "invalid-request") }
            step(c, services.answer(c.user.id, c.required("id"), values, origin(c)))
        },
        "setDulcetStreamingTaste" to handler { c ->
            val said = runCatching { Json.parseToJsonElement(c.required("artists")) as JsonObject }.getOrNull()?.takeIf { it.size <= 200 } ?: throw SubsonicError(0, "artists is a JSON object of up to 200 names", "invalid-request")
            if (c.ktor.request.queryParameters["songs"] != null) throw SubsonicError(0, "songs belong in the body of a POST", "invalid-request")
            val songs = c.param("songs")?.let { text ->
                runCatching { (Json.parseToJsonElement(text) as JsonArray).map { it as JsonObject; StreamingServices.Played((it["artist"] as JsonPrimitive).content, (it["title"] as JsonPrimitive).content, (it["weight"] as JsonPrimitive).double) } }.getOrNull()
                    ?.takeIf { all -> all.size <= 300 && all.all { it.weight > 0 && it.weight.isFinite() && it.artist.length in 1..200 && it.title.length in 1..300 } }
                    ?: throw SubsonicError(0, "songs is a JSON array of up to 300, each with artist, title and a weight above 0", "invalid-request")
            }.orEmpty()
            services.plays(c.user.id, said.mapValues { (name, weight) ->
                (weight as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull?.takeIf { it > 0 && it.isFinite() && name.isNotBlank() && name.length <= 200 } ?: throw SubsonicError(0, "each artist has a weight above 0", "invalid-request")
            }, songs)
            ok()
        },
        "cancelDulcetStreamingStep" to handler { c -> services.cancel(c.user.id, c.required("id")); ok() },
    )
}
