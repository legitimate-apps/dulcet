package com.legitimateapps.dulcet

import com.legitimateapps.dulcet.search.SearchAccount
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Our demo server, for people who have none yet. Its address is used only when somebody taps
 * "Try with demo music": the address field stays empty, and no build connects anywhere by itself (spec §22.3).
 */
public object DemoMusic {
    public const val HOST: String = "dulcet-demo.legitimateapps.com"
    public const val SERVER_URL: String = "https://$HOST"
    public const val TIMEOUT_MILLIS: Int = 15_000
    private const val MAX_RESPONSE_BYTES: Int = 4_096

    private val json = Json { ignoreUnknownKeys = true }

    public sealed class Refusal : Exception() {
        public data object Full : Refusal() {
            override val message: String = "demo_full"
        }

        public data object Unreachable : Refusal() {
            override val message: String = "demo_unreachable"
        }
    }

    /** A guest account returned by the demo server. Never exposes its credentials in [toString]. */
    public class Guest(
        public val username: String,
        public val password: String,
    ) {
        override fun toString(): String = "Guest(<redacted>)"
    }

    @Serializable
    private class WireGuest(
        val username: String,
        val password: String,
    ) {
        override fun toString(): String = "WireGuest(<redacted>)"
    }

    /** The account "demo" on the same server is an ordinary account. */
    public fun isGuest(serverUrl: String, username: String?): Boolean {
        if (username == null || !username.startsWith("guest-")) return false
        val host = runCatching { URI(serverUrl.trim()).host }.getOrNull() ?: return false
        return host.equals(HOST, ignoreCase = true)
    }

    /**
     * Requests a guest account on the demo server: POST with an empty body, 15 s timeout, no cache,
     * no cookies. Nothing of the response reaches a log or an exception text.
     */
    public suspend fun newGuest(
        endpoint: String = "$SERVER_URL/guest",
        timeoutMillis: Int = TIMEOUT_MILLIS,
    ): Guest = withTimeoutOrNull(timeoutMillis.toLong()) {
        withContext(Dispatchers.IO) {
            val connection = try {
                (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = timeoutMillis
                    readTimeout = timeoutMillis
                    useCaches = false
                    setRequestProperty("Cache-Control", "no-store")
                    doOutput = true
                    setFixedLengthStreamingMode(0)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                throw Refusal.Unreachable
            }
            val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
                if (cause != null) runCatching { connection.disconnect() }
            }
            try {
                connection.outputStream.close()
                val status = connection.responseCode
                if (status == 503 || status == 429) throw Refusal.Full
                if (status != 200) throw Refusal.Unreachable
                val body = connection.inputStream.use { stream ->
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(1024)
                    var total = 0
                    while (true) {
                        val read = stream.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > MAX_RESPONSE_BYTES) throw Refusal.Unreachable
                        output.write(buffer, 0, read)
                    }
                    output.toString(Charsets.UTF_8.name())
                }
                val parsed = json.decodeFromString<WireGuest>(body)
                if (parsed.username.isBlank() || parsed.password.isBlank()) throw Refusal.Unreachable
                Guest(parsed.username, parsed.password)
            } catch (refusal: Refusal) {
                throw refusal
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                if (coroutineContext.isActive) throw Refusal.Unreachable else throw CancellationException()
            } finally {
                cancelHandle?.dispose()
                runCatching { connection.disconnect() }
            }
        }
    } ?: throw Refusal.Unreachable
}

public val StoredAccount.isDemoGuest: Boolean
    get() = DemoMusic.isGuest(serverUrl, username)

public val SearchAccount.isDemoGuest: Boolean
    get() = DemoMusic.isGuest(normalizedBaseUrl, username)
