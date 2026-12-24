package com.legitimateapps.dulcet.server.api

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.streaming.MusicAssistantFailure
import com.legitimateapps.dulcet.server.streaming.StreamingServices
import com.legitimateapps.dulcet.server.v1.j
import com.legitimateapps.dulcet.server.v1.origin
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

/**
 * `dulcetStreaming` (docs/dulcet-server/dulcet-streaming-extension.md): the streaming services a person
 * has connected, in the order they are asked, and the steps that connect another one. What somebody
 * types into a step comes in a request's body (`formPost`), never in an address.
 */
fun streamingHandlers(ctx: ServerContext): Map<String, Handler> {
    val services = ctx.serviceSongs.services ?: return emptyMap()
    fun handler(block: suspend (Call) -> Reply): Handler = { call -> extensionCall { try { block(call) } catch (_: MusicAssistantFailure) { throw SubsonicError(0, "Music Assistant did not answer", "upstream-unavailable") } } }
    fun answer(call: Call) = extensionReply("dulcetStreaming", j(
        "service" to services.of(call.user.id).map { source -> JsonObject(j("id" to source.instance, "service" to source.service, "account" to source.account, "own" to source.own, "working" to source.working).filterValues { it != JsonNull }) },
        "available" to StreamingServices.SERVICES,
    ))
    fun step(value: JsonObject) = extensionReply("dulcetStreamingStep", value)
    return mapOf(
        "getDulcetStreaming" to handler { c -> answer(c) },
        "orderDulcetStreaming" to handler { c -> services.order(c.user.id, c.params("id")); answer(c) },
        "disconnectDulcetStreaming" to handler { c -> services.disconnect(c.user.id, c.required("id")); answer(c) },
        "connectDulcetStreaming" to handler { c -> step(services.connect(c.user.id, c.required("service"), c.ktor.origin())) },
        "getDulcetStreamingStep" to handler { c -> step(services.step(c.user.id, c.required("id"), c.ktor.origin())) },
        "answerDulcetStreamingStep" to handler { c ->
            val values = runCatching { Json.parseToJsonElement(c.required("values")) as JsonObject }.getOrElse { throw SubsonicError(0, "values is a JSON object", "invalid-request") }
            step(services.answer(c.user.id, c.required("id"), values, c.ktor.origin()))
        },
        "setDulcetStreamingTaste" to handler { c ->
            val said = runCatching { Json.parseToJsonElement(c.required("artists")) as JsonObject }.getOrNull()?.takeIf { it.size <= 200 } ?: throw SubsonicError(0, "artists is a JSON object of up to 200 names", "invalid-request")
            services.plays(c.user.id, said.mapValues { (name, weight) ->
                (weight as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull?.takeIf { it > 0 && it.isFinite() && name.isNotBlank() && name.length <= 200 } ?: throw SubsonicError(0, "each artist has a weight above 0", "invalid-request")
            })
            ok()
        },
        "cancelDulcetStreamingStep" to handler { c -> services.cancel(c.user.id, c.required("id")); ok() },
    )
}
