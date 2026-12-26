package com.legitimateapps.dulcet.core

import com.legitimateapps.dulcet.core.ServerAdministration.Companion.pathSegment
import com.legitimateapps.dulcet.core.ServerAdministration.Companion.text
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** Why a device could not be let in, or the list of devices not be read. */
internal enum class DeviceAccessFailureKind {
    /** The server gives out no keys: an older one, or another kind. There the password is typed. */
    NotOffered,
    /** At this address stands another server than the one the other device named. */
    DifferentServer,
    /** Somebody said no, or the device that said yes was taken out before the key was fetched. */
    Refused,
    /** The request ran out, or the server doesn't know the code. */
    Gone,
    /** This device has to sign in again before it can let another one in. */
    SignInAgain,
    Busy,
    Unreachable,
    Failed,
}

internal class DeviceAccessFailure(val kind: DeviceAccessFailureKind) : Exception(kind.name)

private const val API = "/dulcet/v1"

/** Whether the server gives each device its own key, and which server it says it is. */
private suspend fun ServerAdminExchange.keysOffered(): Boolean {
    val answer = ask(ServerAdminRequest(HttpMethod.Get, "$API/capabilities"))
    if (answer.status == 429 || answer.status >= 500) throw DeviceAccessFailure(DeviceAccessFailureKind.Busy)
    return answer.status == 200 && (answer.body?.get("capabilities") as? JsonObject)?.get("dulcet.deviceKeys") is JsonObject
}

private suspend fun ServerAdminExchange.instanceId(): String? {
    val answer = ask(ServerAdminRequest(HttpMethod.Get, "/.well-known/dulcet"))
    if (answer.status == 429 || answer.status >= 500) throw DeviceAccessFailure(DeviceAccessFailureKind.Busy)
    return (answer.takeIf { it.status == 200 }?.body?.get("server") as? JsonObject)?.text("instanceId")
}

private suspend fun ServerAdminExchange.ask(request: ServerAdminRequest): ServerAdminAnswer = try { send(request) } catch (failure: ServerAdminFailure) {
    throw DeviceAccessFailure(if (failure.kind == ServerAdminFailureKind.Unreachable) DeviceAccessFailureKind.Unreachable else DeviceAccessFailureKind.Failed)
}

private fun refusal(status: Int) = DeviceAccessFailure(when (status) {
    401 -> DeviceAccessFailureKind.SignInAgain
    403 -> DeviceAccessFailureKind.Refused
    404 -> DeviceAccessFailureKind.Gone
    429, in 500..599 -> DeviceAccessFailureKind.Busy
    else -> DeviceAccessFailureKind.Failed
})

/** What a new device holds once it's in. [secret] is kept where a password would be ([DeviceKey]). */
internal class NewDeviceAccount(val serverUrl: String, val username: String, val secret: String, val account: ConnectedAccount) {
    override fun toString(): String = "NewDeviceAccount(<redacted>)"
}

/**
 * The new device's half: it asks the server for a key of its own, a signed-in device says yes to [ask]'s code, and [finish] fetches
 * the key. Nothing of this reaches the other device but that code. A device is in only when it has used its key once on the address
 * it will use: that finds a proxy that takes the header away. Otherwise the key ends again.
 */
internal class NewDeviceAccess(
    private val serverUrl: String,
    private val instanceId: String,
    private val allowLocalHttp: Boolean,
    private val exchange: ServerAdminExchange = HttpServerAdminExchange(AuthenticatedEndpointCredentials(serverUrl.trimEnd('/'), "", "", allowLocalHttp)),
    private val connect: suspend (AccountConnectionRequest) -> AccountConnectionResult = { AccountConnector().connect(it) },
) {
    private var secret: String? = null

    /** The code to hand to the signed-in device over the line the two have proven to each other. */
    suspend fun ask(name: String, kind: String): String {
        if (exchange.instanceId() != instanceId) throw DeviceAccessFailure(DeviceAccessFailureKind.DifferentServer)
        if (!exchange.keysOffered()) throw DeviceAccessFailure(DeviceAccessFailureKind.NotOffered)
        val answer = exchange.ask(ServerAdminRequest(HttpMethod.Post, "$API/device-requests", json = buildJsonObject { put("name", name.take(60)); put("kind", kind) }))
        if (answer.status != 201) throw refusal(answer.status)
        secret = answer.body?.text("secret")
        return answer.body?.text("code")?.takeIf { secret != null } ?: throw DeviceAccessFailure(DeviceAccessFailureKind.Failed)
    }

    /** Waits for the yes and takes the key. [username] is whom the other device named: a key for somebody else isn't used. */
    suspend fun finish(username: String): NewDeviceAccount {
        val asked = secret ?: throw DeviceAccessFailure(DeviceAccessFailureKind.Gone)
        var unanswered = 0
        while (true) {
            val answer = try { claim(asked) }
            // An answer that got lost: the server ends the key nobody received and gives another.
            catch (lost: DeviceAccessFailure) { if (++unanswered > 3) throw lost else null }
            when (answer?.status) {
                200 -> return enter(answer.body ?: throw DeviceAccessFailure(DeviceAccessFailureKind.Failed), username)
                409, 429, null -> delay(if (answer?.status == 429) 10_000 else 3_000)
                else -> throw refusal(answer.status)
            }
        }
    }

    /** Whoever gives up meanwhile still hears the answer: a key in it ends, or it would stand in the list with nobody holding it. */
    private suspend fun claim(asked: String): ServerAdminAnswer? {
        var answer: ServerAdminAnswer? = null
        withContext(NonCancellable) {
            answer = exchange.ask(ServerAdminRequest(HttpMethod.Post, "$API/device-requests/claim", json = buildJsonObject { put("secret", asked) }))
        }
        try { currentCoroutineContext().ensureActive() } catch (cancelled: CancellationException) {
            answer?.takeIf { it.status == 200 }?.body?.let { end(it.text("key").orEmpty(), it.text("id")) }
            throw cancelled
        }
        return answer
    }

    private suspend fun enter(body: JsonObject, username: String): NewDeviceAccount {
        secret = null
        val key = body.text("key").orEmpty()
        val stored = DeviceKey.stored(key, instanceId) ?: throw DeviceAccessFailure(DeviceAccessFailureKind.Failed)
        val owner = (body["user"] as? JsonObject)?.text("username")
        val result = try { if (owner != username) null else connect(AccountConnectionRequest(serverUrl, username, stored, allowLocalHttp)) }
            catch (cancelled: CancellationException) { end(key, body.text("id")); throw cancelled }
        val account = (result as? AccountConnectionResult.Connected)?.account
        if (account == null) {
            end(key, body.text("id"))
            throw DeviceAccessFailure(if ((result as? AccountConnectionResult.Failed)?.error?.isRouteTransportFailure() == true) DeviceAccessFailureKind.Unreachable else DeviceAccessFailureKind.Failed)
        }
        return NewDeviceAccount(serverUrl, username, stored, account)
    }

    private suspend fun end(key: String, id: String?) {
        if (id != null) withContext(NonCancellable) {
            try { if (exchange.instanceId() == instanceId) exchange.send(ServerAdminRequest(HttpMethod.Delete, "$API/me/tokens/${id.pathSegment()}", bearer = key)) }
            catch (_: ServerAdminFailure) {} catch (_: DeviceAccessFailure) {}
        }
    }

    fun close() = exchange.close()
}

/** A device that asks to be let in, as the server knows it. */
internal data class AskingDevice(val name: String, val kind: String)

/** One of the person's devices. [letInBy] is what let it in was called, [letInById] who that was; times are the server's, in ISO 8601. */
internal data class OwnDevice(val id: String, val name: String, val kind: String, val letInBy: String?, val addedAt: String?, val lastUsedAt: String?, val isThisOne: Boolean, val letInById: String?)

/**
 * What a signed-in device can do about the others: let one in, list them, take one out. With a key of its own it does that with the
 * key, which goes only to the server that gave it. Signed in with a password it opens a session for an hour, proving that it has the password without sending it.
 */
internal class DeviceAccess(
    private val exchange: ServerAdminExchange,
    private val username: String,
    private val password: String,
    private val deviceName: String,
) {
    private val signingIn = Mutex()
    private var session: String? = null

    /** The id of the server, for the new device to recognise it by; null where it gives out no keys. */
    suspend fun offeredBy(): String? = if (exchange.keysOffered()) DeviceKey.of(password)?.instanceId ?: exchange.instanceId() else null

    /** Whether the server still takes this device itself: one that was removed, or whose password changed, can let nobody in. The id it lets others in as. */
    suspend fun check(): String = ownId().orEmpty()

    suspend fun asking(code: String): AskingDevice {
        val body = call(HttpMethod.Get, "/me/device-requests/${code.pathSegment()}")
        return AskingDevice(body?.text("name") ?: throw DeviceAccessFailure(DeviceAccessFailureKind.Failed), body.text("kind") ?: "other")
    }

    suspend fun answer(code: String, letIn: Boolean) {
        call(HttpMethod.Post, "/me/device-requests/${code.pathSegment()}", buildJsonObject { put("approve", letIn) })
    }

    /** Newest first: somebody let in a moment ago stands on top. */
    suspend fun devices(): List<OwnDevice> {
        val own = if (DeviceKey.isKey(password)) ownId() else null
        val rows = (call(HttpMethod.Get, "/me/tokens", query = mapOf("limit" to "500"))?.get("items") as? JsonArray).orEmpty()
        return rows.mapNotNull { it as? JsonObject }.filter { it.text("kind") == "device" }.mapNotNull { row ->
            val id = row.text("id") ?: return@mapNotNull null
            OwnDevice(id, row.text("name").orEmpty(), row.text("deviceKind") ?: "other", row.text("letInByName"), row.text("createdAt"), row.text("lastUsedAt"), id == own, row.text("letInBy"))
        }.sortedByDescending { it.addedAt }
    }

    private suspend fun ownId(): String? = (call(HttpMethod.Get, "/me")?.get("token") as? JsonObject)?.text("id")

    suspend fun remove(id: String) { call(HttpMethod.Delete, "/me/tokens/${id.pathSegment()}") }

    /** This device signs out: its own key ends, and nobody else's. One try; the key also ends by itself after a year without use. */
    suspend fun leave() {
        if (DeviceKey.isKey(password)) try { ownId()?.let { remove(it) } } catch (_: DeviceAccessFailure) {}
        close()
    }

    /** The session ends with it. Not before the new device has its key: the yes counts only as long as who gave it is signed in. */
    suspend fun close() = withContext(NonCancellable) {
        // Also when the page that asked is gone: the session would go on for an hour.
        withTimeoutOrNull(5_000) {
            val token = signingIn.withLock { session.also { session = null } }
            if (token != null) try { exchange.send(ServerAdminRequest(HttpMethod.Post, "/oauth/revoke", form = mapOf("token" to token, "client_id" to ServerAdministration.CLIENT_ID))) }
                catch (_: ServerAdminFailure) {}
        }
        exchange.close()
    }

    private suspend fun call(method: HttpMethod, path: String, json: JsonObject? = null, query: Map<String, String> = emptyMap()): JsonObject? {
        val token = access(refused = null)
        var answer = exchange.ask(ServerAdminRequest(method, "$API$path", query, json, bearer = token))
        if (answer.status == 401 && !DeviceKey.isKey(password)) answer = exchange.ask(ServerAdminRequest(method, "$API$path", query, json, bearer = access(refused = token)))
        if (answer.status !in 200..299) throw refusal(answer.status)
        return answer.body
    }

    private suspend fun access(refused: String?): String {
        if (DeviceKey.isKey(password)) {
            val own = DeviceKey.of(password) ?: throw DeviceAccessFailure(DeviceAccessFailureKind.SignInAgain)
            // Asked every time: at the same address another machine may stand by now, or this device is in another network, and whoever gets the key can use it.
            if (exchange.instanceId() != own.instanceId) throw DeviceAccessFailure(DeviceAccessFailureKind.DifferentServer)
            return own.key
        }
        return signingIn.withLock { session?.takeIf { it != refused } ?: open().also { session = it } }
    }

    private suspend fun open(): String {
        val challenge = exchange.ask(ServerAdminRequest(HttpMethod.Post, "$API/session/challenge")).body?.text("challenge") ?: throw DeviceAccessFailure(DeviceAccessFailureKind.NotOffered)
        val proof = hmacSha256(password.encodeToByteArray(), "dulcet-session\n$challenge\n$username".encodeToByteArray()).toLowerHex()
        val answer = exchange.ask(ServerAdminRequest(HttpMethod.Post, "$API/session", json = buildJsonObject {
            put("username", username); put("challenge", challenge); put("proof", proof); put("clientId", ServerAdministration.CLIENT_ID); put("name", deviceName)
            putJsonArray("scopes") { SCOPES.forEach { add(JsonPrimitive(it)) } }
        }))
        if (answer.status != 200) throw refusal(answer.status)
        return answer.body?.text("access_token") ?: throw DeviceAccessFailure(DeviceAccessFailureKind.Failed)
    }

    private companion object {
        /** What a device's own key holds: nobody lets a device in with less. */
        val SCOPES = listOf("catalog:read", "media:read", "user:read", "user:write", "user:delete", "plays:write", "devices")
    }
}
