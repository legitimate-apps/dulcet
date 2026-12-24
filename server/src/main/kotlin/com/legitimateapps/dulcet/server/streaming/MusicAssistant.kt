package com.legitimateapps.dulcet.server.streaming

import com.legitimateapps.dulcet.server.integrations.ServiceEndpoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * Where Music Assistant runs, the separate program that plays the streaming services people connect.
 * [playerUrl] is this server's own address as Music Assistant reaches it: Dulcet signs on there as
 * players and is handed the address of each song.
 */
data class MusicAssistantSettings(
    val endpoint: ServiceEndpoint, val playerUrl: String,
    /** The names of the accounts that get songs from its services; nobody else does. */
    val users: Set<String> = emptySet(),
) {
    override fun toString() = "MusicAssistantSettings(configured)"
    companion object {
        fun load(value: (String, String?) -> String?): MusicAssistantSettings? {
            fun text(name: String) = value("integration-music-assistant-$name", null)?.trim()?.trimEnd('/')?.takeIf(String::isNotEmpty)
            val all = listOf("url", "api-key", "player-url").map(::text)
            if (all.all { it == null }) return null
            require(all.none { it == null }) { "integration-music-assistant-url, -api-key and -player-url are set together" }
            com.legitimateapps.dulcet.server.discover.DiscoverSettings.validateBase(all[2]!!)
            return MusicAssistantSettings(ServiceEndpoint(all[0]!!, all[1]!!), all[2]!!, text("users").orEmpty().split(',').map(String::trim).filter(String::isNotEmpty).toSet())
        }
    }
}

/** Music Assistant answered with an error, or did not answer. [status] is its HTTP status, 0 without one; its own words are in [details], which no log gets. */
internal class MusicAssistantFailure(val status: Int, message: String, val details: String = "") : Exception(message)

/** Music Assistant's command interface: every command is a POST to `/api`, the token rides in a header. */
internal class MusicAssistant(private val endpoint: ServiceEndpoint) {
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun call(command: String, timeout: Duration = Duration.ofSeconds(30), arguments: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}): JsonElement {
        val body = buildJsonObject { put("message_id", "1"); put("command", command); put("args", buildJsonObject(arguments)) }
        val request = HttpRequest.newBuilder(URI("${endpoint.url}/api")).timeout(timeout)
            .header("Content-Type", "application/json").header("Authorization", "Bearer ${endpoint.key()}")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build()
        val response = try {
            http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).await()
        } catch (error: java.io.IOException) {
            throw MusicAssistantFailure(0, "$command: ${error.javaClass.simpleName}")
        }
        if (response.statusCode() !in 200..299) {
            val details = runCatching { (json.parseToJsonElement(response.body()) as JsonObject).text("details") }.getOrNull()
            throw MusicAssistantFailure(response.statusCode(), "$command: status ${response.statusCode()}", details.orEmpty())
        }
        return withContext(Dispatchers.Default) { if (response.body().isBlank()) JsonNull else runCatching { json.parseToJsonElement(response.body()) }.getOrElse { throw MusicAssistantFailure(0, "$command: no JSON") } }
    }
}

internal fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull
internal fun JsonElement?.objects(): List<JsonObject> = (this as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
