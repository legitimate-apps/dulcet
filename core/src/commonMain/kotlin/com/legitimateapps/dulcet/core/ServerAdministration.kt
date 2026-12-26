package com.legitimateapps.dulcet.core

import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.Parameters
import io.ktor.http.contentType
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Why the server's settings could not be read or changed. */
internal enum class ServerAdminFailureKind {
    /** The server didn't take the password the app has: ask for it once. */
    PasswordNeeded,
    /** The stored password isn't sent over an unencrypted connection by itself: ask for it. */
    Unencrypted,
    NotAllowed,
    /** Set where the server is started, so not changeable from an app. */
    SetAtStart,
    Busy,
    Unreachable,
    Refused,
}

internal class ServerAdminFailure(val kind: ServerAdminFailureKind) : Exception(kind.name)

/** Where wishes go: [to] is `off`, `worker`, `lidarr`, or one a later server adds. */
internal data class ServerWishDelivery(val to: String, val approval: Boolean, val setAtStart: Boolean)

internal data class ServerLidarrConnection(
    val url: String?,
    val hasKey: Boolean,
    val rootFolder: String?,
    val qualityProfile: Int?,
    val metadataProfile: Int?,
    val setAtStart: Boolean,
)

internal data class ServerLidarrProfile(val id: Int, val name: String)

/** [problem] is `unreachable`, `refused-key`, `not-lidarr`, `too-old`, `no-recycle-bin`, one a later server adds, or null when it works. */
internal data class ServerLidarrTest(
    val problem: String?,
    val rootFolders: List<String>,
    val qualityProfiles: List<ServerLidarrProfile>,
    val metadataProfiles: List<ServerLidarrProfile>,
)

/** What is omitted keeps its stored value. Holds a key, so it is never rendered. */
internal data class ServerLidarrChange(
    val url: String?,
    val apiKey: String?,
    val rootFolder: String? = null,
    val qualityProfile: Int? = null,
    val metadataProfile: Int? = null,
) {
    override fun toString(): String = "ServerLidarrChange(<redacted>)"
}

/** [publishesPlaylists] is null from a server that doesn't have the permission yet. */
internal data class ServerPerson(val id: String, val name: String, val isAdmin: Boolean, val publishesPlaylists: Boolean?)

/** A requested album the server found no certain match for, so somebody has to say which one it is. */
internal data class ServerUnmatchedAlbum(val wishId: String, val title: String, val artist: String?)

/** [delivery] is null where the server takes no wishes. */
internal data class ServerAdminState(
    val delivery: ServerWishDelivery?,
    val lidarr: ServerLidarrConnection?,
    val people: List<ServerPerson>,
    val unmatched: List<ServerUnmatchedAlbum> = emptyList(),
)

/** One request to Dulcet API or its token endpoint. Holds credentials, so it is never rendered. */
internal class ServerAdminRequest(
    val method: HttpMethod,
    /** From the server's base address. */
    val path: String,
    val query: Map<String, String> = emptyMap(),
    val json: JsonObject? = null,
    val form: Map<String, String>? = null,
    val bearer: String? = null,
    /** Goes only over an encrypted connection; otherwise [ServerAdminFailureKind.Unencrypted] and nothing is sent. */
    val encryptedOnly: Boolean = false,
) {
    override fun toString(): String = "ServerAdminRequest(<redacted>)"
}

internal class ServerAdminAnswer(val status: Int, val body: JsonObject?) {
    override fun toString(): String = "ServerAdminAnswer($status)"
}

internal interface ServerAdminExchange {
    /** Throws [ServerAdminFailure] when no answer came. */
    suspend fun send(request: ServerAdminRequest): ServerAdminAnswer
    /** What the server says the account is, over the account's own connection. */
    suspend fun accountIsAdmin(): Boolean
    fun close()
}

/**
 * The server's own settings, for an administrator. They need Dulcet API's `admin` permission, which this gets
 * with the account's password the first time a page asks for something, and keeps through [keepSession]: one
 * rotating refresh token, or null when it stopped being good. The access token stays in memory.
 */
internal class ServerAdministration(
    private val exchange: ServerAdminExchange,
    private val username: String,
    private val password: String,
    private val deviceName: String,
    savedSession: String?,
    private val keepSession: (String?) -> Unit,
) {
    private val signingIn = Mutex()
    private var refreshToken = savedSession?.takeIf { it.isNotBlank() }
    private var accessToken: String? = null

    /** Whether there is anything to show: the server offers the sign-in, and this account administers it. */
    suspend fun available(): Boolean = try {
        val answer = exchange.send(ServerAdminRequest(HttpMethod.Get, "$API/capabilities"))
        answer.status == 200 && (answer.body?.get("capabilities") as? JsonObject)?.get("dulcet.session") is JsonObject &&
            exchange.accountIsAdmin()
    } catch (_: ServerAdminFailure) { false }

    /** Signs in with a password the person just typed, over whatever connection there is. */
    suspend fun signIn(typedPassword: String) { signingIn.withLock { openSession(typedPassword, typed = true) } }

    /** The account is being removed: ends the session on the server. One try; without it the session runs out by itself. */
    suspend fun end() {
        val token = signingIn.withLock { refreshToken.also { refreshToken = null; accessToken = null } } ?: return
        exchange.send(ServerAdminRequest(HttpMethod.Post, "/oauth/revoke", form = mapOf("token" to token, "client_id" to CLIENT_ID)))
    }

    suspend fun load(): ServerAdminState {
        val delivery = optional(HttpMethod.Get, "/admin/wish-delivery")?.let(::delivery)
        val lidarr = if (delivery == null) null else optional(HttpMethod.Get, "/admin/connections/lidarr")?.let(::connection)
        return ServerAdminState(delivery, lidarr, people(), if (delivery == null) emptyList() else unmatched())
    }

    suspend fun setDelivery(to: String, approval: Boolean): ServerWishDelivery =
        delivery(call(HttpMethod.Put, "/admin/wish-delivery", buildJsonObject { put("to", to); put("approval", approval) }))

    /** Asks the server to try the connection. Nothing is kept, there or in Lidarr. */
    suspend fun testLidarr(change: ServerLidarrChange): ServerLidarrTest {
        val body = call(HttpMethod.Post, "/admin/connections/lidarr/test", change.json())
        fun profiles(name: String) = (body[name] as? JsonArray).orEmpty().mapNotNull { row ->
            (row as? JsonObject)?.int("id")?.let { ServerLidarrProfile(it, row.text("name").orEmpty()) }
        }
        val ok = body.flag("ok") == true
        return ServerLidarrTest(
            problem = if (ok) null else body.text("problem") ?: "unreachable",
            rootFolders = (body["rootFolders"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
            qualityProfiles = profiles("qualityProfiles"), metadataProfiles = profiles("metadataProfiles"),
        )
    }

    suspend fun connectLidarr(change: ServerLidarrChange): ServerLidarrConnection =
        connection(call(HttpMethod.Put, "/admin/connections/lidarr", change.json()))

    /** [releaseGroupId] is MusicBrainz's id for the album. */
    suspend fun setAlbum(wishId: String, releaseGroupId: String) {
        call(HttpMethod.Patch, "/admin/wishes/${wishId.pathSegment()}", buildJsonObject {
            putJsonObject("externalIds") { put("musicbrainzReleaseGroupId", releaseGroupId) }
        })
    }

    suspend fun setPublishesPlaylists(userId: String, on: Boolean): ServerPerson =
        person(call(HttpMethod.Patch, "/users/${userId.pathSegment()}", buildJsonObject {
            putJsonObject("permissions") { put("publishPlaylists", on) }
        })) ?: throw ServerAdminFailure(ServerAdminFailureKind.Refused)

    fun close() = exchange.close()

    private suspend fun people(): List<ServerPerson> {
        val found = mutableListOf<ServerPerson>()
        var cursor: String? = null
        repeat(MAX_PAGES) {
            val page = call(HttpMethod.Get, "/users", query = mapOf("limit" to "500") + listOfNotNull(cursor?.let { "cursor" to it }))
            found += (page["items"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let(::person) }
            cursor = page.text("nextCursor") ?: return found
        }
        return found
    }

    /** Several people can wait for one album, or for one song's; giving it one answer settles them all. */
    private suspend fun unmatched(): List<ServerUnmatchedAlbum> {
        val page = optional(HttpMethod.Get, "/admin/wishes", mapOf("match" to "none", "limit" to "100")) ?: return emptyList()
        // A server from before `match` ignores it and answers with every wish.
        return (page["items"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.filter { it.text("match") == "none" }
            .distinctBy { wish -> (wish["externalIds"] as? JsonObject)?.let { it.text("deezerAlbumId") ?: it.text("isrc") } ?: wish.text("id") }
            .mapNotNull { wish ->
                val snapshot = wish["snapshot"] as? JsonObject
                ServerUnmatchedAlbum(wish.text("id") ?: return@mapNotNull null, snapshot?.text("title") ?: return@mapNotNull null, snapshot.text("artist"))
            }
    }

    /** Null where the server doesn't have the feature. */
    private suspend fun optional(method: HttpMethod, path: String, query: Map<String, String> = emptyMap()): JsonObject? {
        val answer = authorized(method, path, null, query)
        return if (answer.status == 404) null else answer.checked()
    }

    private suspend fun call(method: HttpMethod, path: String, json: JsonObject? = null, query: Map<String, String> = emptyMap()): JsonObject =
        authorized(method, path, json, query).checked()

    private suspend fun authorized(method: HttpMethod, path: String, json: JsonObject?, query: Map<String, String>): ServerAdminAnswer {
        val token = access(refused = null)
        val answer = exchange.send(ServerAdminRequest(method, "$API$path", query, json, bearer = token))
        if (answer.status != 401) return answer
        // Out of date, or ended from elsewhere: a new one, once.
        return exchange.send(ServerAdminRequest(method, "$API$path", query, json, bearer = access(refused = token)))
    }

    private fun ServerAdminAnswer.checked(): JsonObject = when {
        status in 200..299 -> body ?: throw ServerAdminFailure(ServerAdminFailureKind.Refused)
        status == 403 -> throw ServerAdminFailure(ServerAdminFailureKind.NotAllowed)
        status == 429 -> throw ServerAdminFailure(ServerAdminFailureKind.Busy)
        status == 409 && body?.text("type") == "urn:dulcet:problem:set-at-start" -> throw ServerAdminFailure(ServerAdminFailureKind.SetAtStart)
        else -> throw ServerAdminFailure(ServerAdminFailureKind.Refused)
    }

    private suspend fun access(refused: String?): String = signingIn.withLock {
        accessToken?.takeIf { it != refused } ?: refreshSession() ?: openSession(password, typed = false)
    }

    /** Null when there is no session to go on with; the token is given up only when the server says it is no good. */
    private suspend fun refreshSession(): String? {
        val token = refreshToken ?: return null
        val answer = exchange.send(ServerAdminRequest(HttpMethod.Post, "/oauth/token", form = mapOf(
            "grant_type" to "refresh_token", "refresh_token" to token, "client_id" to CLIENT_ID,
        )))
        if (answer.status == 429) throw ServerAdminFailure(ServerAdminFailureKind.Busy)
        if (answer.status == 200) return keep(answer)
        // Anything else, a proxy's own answer for one, says nothing about the session.
        if (answer.status != 400 || answer.body?.text("error") != "invalid_grant") throw ServerAdminFailure(ServerAdminFailureKind.Refused)
        forget()
        return null
    }

    private suspend fun openSession(password: String, typed: Boolean): String {
        // A device's own key never gets this far: administration takes the password, typed once.
        if (DeviceKey.isKey(password)) throw ServerAdminFailure(ServerAdminFailureKind.PasswordNeeded)
        val answer = exchange.send(ServerAdminRequest(HttpMethod.Post, "$API/session", json = buildJsonObject {
            put("username", username); put("password", password); put("clientId", CLIENT_ID); put("name", deviceName)
            // Without `offline_access` the server gives no refresh token, and the page would ask for the password again.
            putJsonArray("scopes") { add(JsonPrimitive("admin")); add(JsonPrimitive("offline_access")) }
        }, encryptedOnly = !typed))
        return when (answer.status) {
            200 -> keep(answer)
            401 -> throw ServerAdminFailure(ServerAdminFailureKind.PasswordNeeded)
            403 -> throw ServerAdminFailure(ServerAdminFailureKind.NotAllowed)
            429 -> throw ServerAdminFailure(ServerAdminFailureKind.Busy)
            else -> throw ServerAdminFailure(ServerAdminFailureKind.Refused)
        }
    }

    private fun keep(answer: ServerAdminAnswer): String {
        val access = answer.body?.text("access_token"); val refresh = answer.body?.text("refresh_token")
        if (access == null || refresh == null) throw ServerAdminFailure(ServerAdminFailureKind.Refused)
        accessToken = access; refreshToken = refresh
        keepSession(refresh)
        return access
    }

    private fun forget() { accessToken = null; refreshToken = null; keepSession(null) }

    private fun delivery(body: JsonObject) = ServerWishDelivery(
        body.text("to") ?: "off", body.flag("approval") == true, body.text("from") == "start")

    private fun connection(body: JsonObject) = ServerLidarrConnection(
        body.text("url"), body.flag("hasKey") == true, body.text("rootFolder"), body.int("qualityProfile"),
        body.int("metadataProfile"), body.text("from") == "start")

    private fun person(body: JsonObject): ServerPerson? {
        val id = body.text("id") ?: return null
        return ServerPerson(id, body.text("displayName") ?: body.text("username") ?: return null,
            isAdmin = (body["roles"] as? JsonArray).orEmpty().any { (it as? JsonPrimitive)?.contentOrNull == "admin" },
            publishesPlaylists = (body["permissions"] as? JsonObject)?.flag("publishPlaylists"))
    }

    private fun ServerLidarrChange.json() = buildJsonObject {
        url?.let { put("url", it) }; apiKey?.let { put("apiKey", it) }; rootFolder?.let { put("rootFolder", it) }
        qualityProfile?.let { put("qualityProfile", it) }; metadataProfile?.let { put("metadataProfile", it) }
    }

    companion object {
        private const val API = "/dulcet/v1"
        const val CLIENT_ID = "dulcet-app"
        private const val MAX_PAGES = 20
        fun JsonObject.text(name: String) = (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
        fun JsonObject.flag(name: String) = (get(name) as? JsonPrimitive)?.booleanOrNull
        fun JsonObject.int(name: String) = (get(name) as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
        /** An id is opaque: whatever it holds stays inside its own path segment. */
        fun String.pathSegment() = encodeToByteArray().joinToString("") { byte ->
            val c = byte.toInt().toChar()
            if (byte >= 0 && (c.isLetterOrDigit() || c in "-_~")) c.toString() else "%" + (byte.toInt() and 0xff).toString(16).uppercase().padStart(2, '0')
        }
    }
}

/**
 * Sends to the address the account uses now. No redirect is followed, a token rides only in the `Authorization`
 * header, and no request is recorded, logged or cached.
 */
internal class HttpServerAdminExchange(
    private val credentials: AuthenticatedEndpointCredentials,
    hostResolver: HostResolver = systemHostResolver(),
    clientTransport: AccountClientTransport = AccountClientTransport.Default(),
) : ServerAdminExchange {
    private val localHttpPolicy = LocalHttpConnectionPolicy(hostResolver)
    private val rest = lazy {
        AuthenticatedEndpointClient(credentials, "server.admin", hostResolver = hostResolver, clientTransport = clientTransport)
    }
    private val client = createAccountHttpClient(clientTransport) {
        expectSuccess = false
        followRedirects = false
        install(HttpTimeout) {
            connectTimeoutMillis = TIMEOUT_MILLIS; requestTimeoutMillis = TIMEOUT_MILLIS; socketTimeoutMillis = TIMEOUT_MILLIS
        }
    }

    override suspend fun send(request: ServerAdminRequest): ServerAdminAnswer {
        val (enrolled, lease) = ConnectionRouteRegistry.acquireSelection(credentials.normalizedBaseUrl, credentials.username)
        if (enrolled && lease == null) throw ServerAdminFailure(ServerAdminFailureKind.Unreachable)
        val base = (lease?.baseUrl ?: credentials.normalizedBaseUrl).trimEnd('/')
        try {
            // Before a token or a password proof goes there, like every other sign-in.
            val askedOn = if (lease == null) rest.value.askSavedAddress() else null
            val target = localHttpPolicy.targetFor(base + request.path, credentials.allowLocalHttp)
            if (request.encryptedOnly && !target.url.startsWith("https://", ignoreCase = true)) throw ServerAdminFailure(ServerAdminFailureKind.Unencrypted)
            return client.prepareRequest(target.url) {
                method = request.method
                askedOn?.let { attributes.put(ASKED_ON_ATTRIBUTE, it) }
                target.hostHeader?.let { header(HttpHeaders.Host, it) }
                request.query.forEach { (name, value) -> parameter(name, value) }
                request.bearer?.let { header(HttpHeaders.Authorization, "Bearer $it") }
                request.json?.let { contentType(ContentType.Application.Json); setBody(it.toString()) }
                request.form?.let { form -> setBody(FormDataContent(Parameters.build { form.forEach { (name, value) -> append(name, value) } })) }
            }.execute { response ->
                val bytes = ByteArray(MAX_BYTES + 1)
                var size = 0
                val channel = response.bodyAsChannel()
                while (size < bytes.size) {
                    val count = channel.readAvailable(bytes, size, bytes.size - size)
                    if (count < 0) break
                    size += count
                }
                if (size > MAX_BYTES) throw ServerAdminFailure(ServerAdminFailureKind.Refused)
                val body = try { Json.parseToJsonElement(bytes.copyOf(size).decodeToString()) as? JsonObject } catch (_: IllegalArgumentException) { null }
                ServerAdminAnswer(response.status.value, body)
            }
        } catch (failure: ServerAdminFailure) { throw failure }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Throwable) {
            // The cause can carry the address, so it stays here.
            lease?.let { ConnectionRouteRegistry.transportFailed(credentials.normalizedBaseUrl, credentials.username, it) }
            throw ServerAdminFailure(ServerAdminFailureKind.Unreachable)
        }
    }

    override suspend fun accountIsAdmin(): Boolean = try {
        val answer = rest.value.request("getUser", mapOf("username" to credentials.username))
        val envelope = (Json.parseToJsonElement(answer.body.decodeToString()) as? JsonObject)?.get("subsonic-response") as? JsonObject
        ((envelope?.get("user") as? JsonObject)?.get("adminRole") as? JsonPrimitive)?.booleanOrNull == true
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Throwable) { false }

    override fun close() {
        client.close()
        if (rest.isInitialized()) rest.value.close()
    }

    private companion object {
        const val TIMEOUT_MILLIS = 20_000L
        const val MAX_BYTES = 1024 * 1024
    }
}
