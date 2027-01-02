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
 * players and is handed the address of each song. Null has the server find it out ([ownAddress]).
 */
data class MusicAssistantSettings(
    val url: String, val playerUrl: String?,
    /** An administrator's token; null where Dulcet Server is to set a new Music Assistant up by itself. */
    internal val apiKey: String? = null,
    /** The names of the accounts that get songs from its services; nobody else does. */
    val users: Set<String> = emptySet(),
    /** Where Music Assistant finds the helper YouTube Music needs beside it; null where there is none, and then nobody is offered it. */
    val youTubeHelper: String? = null,
) {
    override fun toString() = "MusicAssistantSettings(configured)"
    companion object {
        fun load(value: (String, String?) -> String?): MusicAssistantSettings? {
            fun text(name: String) = value("integration-music-assistant-$name", null)?.trim()?.trimEnd('/')?.takeIf(String::isNotEmpty)
            val url = text("url")
            val key = text("api-key")
            val playerUrl = text("player-url")
            if (url == null && key == null && playerUrl == null) return null
            require(url != null) { "integration-music-assistant-url is missing" }
            playerUrl?.let(com.legitimateapps.dulcet.server.discover.DiscoverSettings::validateBase)
            // Checks both the way every other address and key is.
            ServiceEndpoint(url, key ?: "none")
            return MusicAssistantSettings(url, playerUrl, key, text("users").orEmpty().split(',').map(String::trim).filter(String::isNotEmpty).toSet(), text("youtube-helper-url"))
        }
    }
}

/**
 * This server's address on the network that leads to [url]: right for two containers beside each other and for two programs in one
 * home, wrong only where something between them translates addresses. An address and not a name, because Music Assistant keeps a
 * "no such name" it once got. Connecting a datagram socket sends nothing; it only has the system choose the way.
 */
internal fun ownAddress(url: String, port: Int): String = java.net.DatagramSocket().use { socket ->
    val there = java.net.URI(url)
    socket.connect(java.net.InetSocketAddress(java.net.InetAddress.getByName(there.host.trim('[', ']')), there.port.takeIf { it > 0 } ?: 80))
    val own = socket.localAddress
    "http://${if (own is java.net.Inet6Address) "[${own.hostAddress.substringBefore('%')}]" else own.hostAddress}:$port"
}

/** Music Assistant answered with an error, or did not answer. [status] is its HTTP status, 0 without one; its own words are in [details], which no log gets. */
internal class MusicAssistantFailure(val status: Int, message: String, val details: String = "", val translationKey: String? = null,
    /** Its own number for the fault, 0 without one. */ val code: Int = 0) : Exception(message)

/** Music Assistant's command interface: every command is a POST to `/api`, the token rides in a header. */
internal class MusicAssistant(private val url: String, @Volatile var token: String?) {
    /** Gets another token once this one is refused; null where none can be got. A token lasts a year. */
    @Volatile var renew: (suspend (old: String) -> String?)? = null
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun call(command: String, timeout: Duration = Duration.ofSeconds(30), arguments: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}): JsonElement {
        val used = token ?: throw MusicAssistantFailure(0, "Music Assistant is not set up yet")
        return try { send(used, command, timeout, arguments) } catch (error: MusicAssistantFailure) {
            if (error.status != 401) throw error
            val next = token.takeIf { it != used } ?: renew?.invoke(used) ?: throw error
            token = next
            send(next, command, timeout, arguments)
        }
    }

    /** What [name] says in the answer from [address]: empty where it says nothing, null where nobody there has such a page. */
    suspend fun header(address: String, name: String): String? = try {
        http.sendAsync(HttpRequest.newBuilder(URI(address)).timeout(Duration.ofSeconds(3)).build(), HttpResponse.BodyHandlers.discarding()).await()
            .takeIf { it.statusCode() == 200 }?.headers()?.firstValue(name)?.orElse("")
    } catch (_: java.io.IOException) { null }

    private suspend fun send(token: String, command: String, timeout: Duration, arguments: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonElement {
        val body = buildJsonObject { put("message_id", "1"); put("command", command); put("args", buildJsonObject(arguments)) }
        val request = HttpRequest.newBuilder(URI("$url/api")).timeout(timeout)
            .header("Content-Type", "application/json").header("Authorization", "Bearer $token")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build()
        val response = try {
            http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).await()
        } catch (error: java.io.IOException) {
            throw MusicAssistantFailure(0, "$command: ${error.javaClass.simpleName}")
        }
        if (response.statusCode() !in 200..299) {
            val error = runCatching { json.parseToJsonElement(response.body()) as JsonObject }.getOrNull()
            throw MusicAssistantFailure(response.statusCode(), "$command: status ${response.statusCode()}", error?.text("details").orEmpty(),
                error?.text("translation_key"), error?.text("error_code")?.toIntOrNull() ?: 0)
        }
        return withContext(Dispatchers.Default) { if (response.body().isBlank()) JsonNull else runCatching { json.parseToJsonElement(response.body()) }.getOrElse { throw MusicAssistantFailure(0, "$command: no JSON") } }
    }
}

internal fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull
internal fun JsonElement?.objects(): List<JsonObject> = (this as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
