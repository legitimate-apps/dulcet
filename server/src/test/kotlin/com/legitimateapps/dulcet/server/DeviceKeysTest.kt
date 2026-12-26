package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.api.Handler
import com.legitimateapps.dulcet.server.api.RestApi
import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.v1.ApiAuth
import com.legitimateapps.dulcet.server.v1.j
import io.ktor.client.HttpClient
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.*
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.*
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlin.test.*

/** A device's own key (docs/dulcet-api, "A key for each device"): what it opens, what it never opens, and how it ends. */
class DeviceKeysTest {
    private var mount = ""
    private val api get() = "$mount/dulcet/v1"
    private suspend fun HttpResponse.json() = Json.parseToJsonElement(bodyAsText()).jsonObject
    private fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content
    private suspend fun HttpClient.send(method: String, path: String, bearer: String? = null, body: JsonObject? = null) = request("$api$path") {
        this.method = HttpMethod.parse(method)
        bearer?.let { header(HttpHeaders.Authorization, "Bearer $it") }
        body?.let { contentType(ContentType.Application.Json); setBody(it.toString()) }
    }
    private suspend fun HttpClient.restWith(key: String, method: String, vararg params: Pair<String, String>): JsonObject =
        get("/rest/$method") { header(HttpHeaders.Authorization, "Bearer $key"); (listOf("v" to "1.16.1", "c" to "test", "f" to "json") + params).forEach { parameter(it.first, it.second) } }
            .json()["subsonic-response"]!!.jsonObject
    private fun JsonObject.reason() = this["error"]?.jsonObject?.let { it["code"]!!.jsonPrimitive.int to it["reason"]?.jsonPrimitive?.contentOrNull }
    private suspend fun HttpClient.session(user: String, password: String, scopes: Set<String> = ApiAuth.DEVICE_SCOPES) = send("POST", "/session",
        body = j("username" to user, "password" to password, "clientId" to "dulcet-app", "name" to "$user's phone", "scopes" to scopes.toList())).json().text("access_token")
    private suspend fun HttpClient.letIn(approver: String, name: String = "Bedroom TV"): JsonObject {
        val asked = send("POST", "/device-requests", body = j("name" to name, "kind" to "tv")).json()
        assertEquals(204, send("POST", "/me/device-requests/${asked.text("code")}", approver, j("approve" to true)).status.value)
        return send("POST", "/device-requests/claim", body = j("secret" to asked.text("secret"))).json()
    }
    private suspend fun HttpClient.listed(bearer: String) = send("GET", "/me/tokens", bearer).json()["items"]!!.jsonArray.map { it.jsonObject }
    private fun world(test: suspend ApplicationTestBuilder.(ServerContext) -> Unit) = testApplication {
        val ctx = Fixtures.context(createTempDirectory("device-keys"))
        ctx.users.create("robin", "robin-password", true); ctx.users.create("sam", "sam-password", false)
        application { dulcetModule(ctx) }
        test(ctx); ctx.db.close()
    }

    @Test fun aNewDeviceGetsItsOwnKeyFromOneThatIsIn() = world {
        val phone = client.session("sam", "sam-password")
        val asked = client.send("POST", "/device-requests", body = j("name" to "Bedroom\u0007 TV", "kind" to "tv")).json()
        val claim = j("secret" to asked.text("secret"))
        assertEquals(409, client.send("POST", "/device-requests/claim", body = claim).status.value, "Nobody has said yes")
        val shown = client.send("GET", "/me/device-requests/${asked.text("code")}", phone).json()
        assertEquals("Bedroom TV" to "tv", shown.text("name") to shown.text("kind"))
        assertEquals(204, client.send("POST", "/me/device-requests/${asked.text("code")}", phone, j("approve" to true)).status.value)
        assertEquals(404, client.send("GET", "/me/device-requests/${asked.text("code")}", client.session("robin", "robin-password")).status.value, "It is Sam's now")
        val lost = client.send("POST", "/device-requests/claim", body = claim).json()
        assertEquals("sam", lost["user"]!!.jsonObject.text("username"))
        val key = client.send("POST", "/device-requests/claim", body = claim).json()
        assertEquals(44 to "sign-in-again", client.restWith(lost.text("key"), "ping").reason(), "An answer that got lost leaves no key behind")
        assertEquals("ok", client.restWith(key.text("key"), "getPlaylists").text("status"))
        assertEquals("sam", client.restWith(key.text("key"), "getUser", "username" to "sam")["user"]!!.jsonObject.text("username"))

        val tv = client.listed(key.text("key")).single { it.text("id") == key.text("id") }
        assertEquals("Bedroom TV" to "sam's phone", tv.text("name") to tv.text("letInByName"))

        val refused = client.send("POST", "/device-requests", body = j("name" to "Laptop", "kind" to "computer")).json()
        client.send("POST", "/me/device-requests/${refused.text("code")}", phone, j("approve" to false))
        assertEquals(403, client.send("POST", "/device-requests/claim", body = j("secret" to refused.text("secret"))).status.value)

        // Once the claimed key has been used or removed, the same pairing secret cannot mint another.
        assertEquals(403, client.send("POST", "/device-requests/claim", body = claim).status.value)
        val removedAsk = client.send("POST", "/device-requests", body = j("name" to "Spare", "kind" to "tv")).json()
        assertEquals(204, client.send("POST", "/me/device-requests/${removedAsk.text("code")}", phone, j("approve" to true)).status.value)
        val removed = client.send("POST", "/device-requests/claim", body = j("secret" to removedAsk.text("secret"))).json()
        assertEquals(204, client.send("DELETE", "/me/tokens/${removed.text("id")}", phone).status.value)
        assertEquals(403, client.send("POST", "/device-requests/claim", body = j("secret" to removedAsk.text("secret"))).status.value)
    }

    @Test fun aRemovedDeviceIsOutOfEveryCallAtOnceAndNobodyElseIs() = world { ctx ->
        val phone = client.letIn(client.session("sam", "sam-password"), "Old phone")
        val tv = client.letIn(phone.text("key"))
        assertEquals(204, client.send("DELETE", "/me/tokens/${phone.text("id")}", tv.text("key")).status.value)
        for (method in ctx.handlers().keys - "getOpenSubsonicExtensions")
            assertEquals(44 to "device-removed", client.restWith(phone.text("key"), method).reason(), method)
        assertEquals(401, client.send("GET", "/me", phone.text("key")).status.value)
        assertEquals("ok", client.restWith(tv.text("key"), "ping").text("status"), "The device it let in stays")
        assertEquals("ok", client.rest("ping", "sam", "sam-password").text("status"), "A key that keeps asking doesn't lock the address")
    }

    /** A lost phone may end the person's devices, not the apps, scripts and sessions they let in. Its own yes ends with it. */
    @Test fun aDevicesKeyReachesOnlyDevicesAndItsYesEndsWithIt() = world { ctx ->
        val session = client.session("sam", "sam-password", ApiAuth.DEVICE_SCOPES + "account")
        val phone = client.letIn(session, "Phone"); val tv = client.letIn(session)
        ctx.apiAuth.bootstrapPersonal(ctx.users.find("sam")!!, setOf("catalog:read"))
        assertEquals(setOf("device"), client.listed(phone.text("key")).map { it.text("kind") }.toSet())
        val all = client.listed(session)
        assertEquals(setOf("device", "oauth", "personal"), all.map { it.text("kind") }.toSet())
        for (other in all.filter { it.text("kind") != "device" }) assertEquals(403, client.send("DELETE", "/me/tokens/${other.text("id")}", phone.text("key")).status.value)
        assertEquals(all.size, client.listed(session).size)

        val asked = client.send("POST", "/device-requests", body = j("name" to "Laptop", "kind" to "computer")).json()
        assertEquals(204, client.send("POST", "/me/device-requests/${asked.text("code")}", phone.text("key"), j("approve" to true)).status.value)
        client.send("DELETE", "/me/tokens/${phone.text("id")}", tv.text("key"))
        assertEquals(403, client.send("POST", "/device-requests/claim", body = j("secret" to asked.text("secret"))).status.value)
    }

    /** At home most servers have no encryption. There a phone shows that it has the password and lets a TV in, without sending it. */
    @Test fun aPhoneWithAPasswordLetsADeviceInWithoutSendingIt() = world { ctx ->
        fun proof(password: String, challenge: String, user: String = "robin") = javax.crypto.Mac.getInstance("HmacSHA256").run {
            init(javax.crypto.spec.SecretKeySpec(password.toByteArray(), algorithm))
            doFinal("dulcet-session\n$challenge\n$user".toByteArray()).joinToString("") { "%02x".format(it) }
        }
        suspend fun challenge() = client.send("POST", "/session/challenge").json().text("challenge")
        suspend fun open(challenge: String, proof: String, scopes: Set<String> = ApiAuth.DEVICE_SCOPES, user: String = "robin") = client.send("POST", "/session",
            body = j("username" to user, "challenge" to challenge, "proof" to proof, "clientId" to "dulcet-app", "name" to "Robin's phone", "scopes" to scopes.toList()))
        val once = challenge()
        val answer = open(once, proof("robin-password", once)).json()
        assertNull(answer["refresh_token"])
        assertEquals("ok", client.restWith(client.letIn(answer.text("access_token")).text("key"), "ping").text("status"))
        assertEquals(401, open(once, proof("robin-password", once)).status.value, "Good once: nothing overheard opens another")
        for (wrong in listOf<suspend (String) -> HttpResponse>({ open(it, proof("wrong", it)) }, { open(it, proof("robin-password", it), user = "sam") },
            { open(it, proof("robin-password", it, "nobody"), user = "nobody") })) assertEquals(401, wrong(challenge()).status.value)
        assertEquals(401, open("made-up", proof("robin-password", "made-up")).status.value)
        for (more in listOf("admin", "account", "offline_access"))
            assertEquals(403, challenge().let { open(it, proof("robin-password", it), setOf("devices", more)) }.status.value, more)
        val grant = ctx.db.read { long("SELECT expires-created FROM api_grant WHERE name=?", "Robin's phone") }
        assertTrue(grant in 3_590_000..3_600_000, "$grant")
    }

    /** A year without use ends a key, so use has to be on record; every request would be too often. */
    @Test fun useIsWrittenDownOnceAnHour() = world { ctx ->
        val key = client.letIn(client.session("sam", "sam-password"))
        suspend fun after(minutes: Long): Long {
            val before = System.currentTimeMillis() - minutes * 60_000
            ctx.db.write { execute("UPDATE api_grant SET last_used=? WHERE id=?", before, key.text("id")) }
            client.restWith(key.text("key"), "ping"); delay(200)
            return ctx.db.read { long("SELECT last_used FROM api_grant WHERE id=?", key.text("id")) } - before
        }
        assertEquals(0, after(50)); assertTrue(after(70) > 0)
    }

    @Test fun onlyADeviceSomebodyTookOutIsCalledRemoved() = world {
        val phone = client.session("sam", "sam-password")
        val key = client.letIn(phone).text("key")
        val unknown = "dulcet_dk_${java.util.UUID.randomUUID()}.${key.substringAfter('.')}"
        for (other in listOf(unknown, key.dropLast(1) + if (key.last() == 'A') 'B' else 'A', "dulcet_dk_nonsense"))
            assertEquals(44 to "sign-in-again", client.restWith(other, "ping").reason(), "A server set back to an older copy may not know it")
        val pat = client.send("POST", "/me/tokens", client.session("sam", "sam-password", setOf("account", "catalog:read")), j("name" to "script", "scopes" to listOf("catalog:read"), "expiresInDays" to 7)).json().text("secret")
        val account = client.session("sam", "sam-password", setOf("account"))
        client.send("POST", "/me/password", account, j("currentPassword" to "sam-password", "newPassword" to "another-password", "keepTokens" to true))
        assertEquals("ok", client.restWith(key, "ping").text("status"), "Kept when asked to")
        assertEquals(200, client.send("GET", "/capabilities", pat).status.value, "API-created personal token survives keepTokens")
        client.send("POST", "/me/password", account, j("currentPassword" to "another-password", "newPassword" to "a-third-password"))
        assertEquals(44 to "sign-in-again", client.restWith(key, "ping").reason(), "A new password isn't a removal: nothing may be deleted for it")
        assertEquals(401, client.send("GET", "/capabilities", pat).status.value)
    }

    @Test fun aDevicesKeyNeverReachesWhatTakesThePassword() = world { ctx ->
        val key = client.letIn(client.session("robin", "robin-password", ApiAuth.SCOPES)).text("key")
        for ((method, path, body) in listOf(
            Triple("GET", "/users", null), Triple("POST", "/users", j("username" to "x", "password" to "long-enough")), Triple("POST", "/admin/scans", j()),
            Triple("POST", "/me/password", j("currentPassword" to "robin-password", "newPassword" to "long-enough")), Triple("DELETE", "/me", null),
            Triple("POST", "/me/tokens", j("name" to "x", "scopes" to listOf("catalog:read"), "expiresInDays" to 1)),
        )) assertEquals(403, client.send(method, path, key, body).status.value, "$method $path")
        assertEquals(43, client.restWith(key, "ping", "u" to "robin").reason()!!.first, "One way or the other")

        // Nobody lets a device in with more than they have, and no OAuth client gets to such a key.
        val asked = client.send("POST", "/device-requests", body = j("name" to "TV", "kind" to "tv")).json()
        val reader = ctx.apiAuth.bootstrapPersonal(ctx.users.find("sam")!!, setOf("catalog:read", "devices"))
        assertEquals(403, client.send("POST", "/me/device-requests/${asked.text("code")}", reader, j("approve" to true)).status.value)
        val page = client.get("/device") { parameter("user_code", asked.text("code")) }
        assertFalse("password" in page.bodyAsText(), "No page takes a password for a device's key")
        fun form(vararg values: Pair<String, String>) = FormDataContent(Parameters.build { values.forEach { append(it.first, it.second) } })
        assertEquals(400, client.post("/oauth/token") { setBody(form("grant_type" to "urn:ietf:params:oauth:grant-type:device_code", "client_id" to "", "device_code" to asked.text("secret"))) }.status.value)
        for (scope in listOf("devices", "device-key"))
            assertEquals(400, client.post("/oauth/device_authorization") { setBody(form("client_id" to "https://invalid.example/client.json", "scope" to scope)) }.status.value, scope)
    }

    /**
     * On `/rest` a device's key may do what the person may, so an administrator's opens these too. That a call is new is noticed in
     * [PlaylistAccessTest]; here, that it is for administrators. Nothing on `/rest` may ever change a password or an account.
     */
    @Test fun whatAnAdministratorsDeviceOpensOnRestIsKnown() = world { ctx ->
        val admin = client.letIn(client.session("robin", "robin-password")).text("key")
        val listener = client.letIn(client.session("sam", "sam-password")).text("key")
        val refused = ctx.handlers().keys.filter { method ->
            suspend fun code(key: String) = runCatching { client.restWith(key, method, "id" to "none", "username" to "robin", "query" to "x", "name" to "x").reason()?.first }.getOrNull()
            code(listener) == 50 && code(admin) != 50
        }
        assertEquals(setOf("getUser", "getUsers", "getPlaylists", "startScan"), refused.toSet(), "Of the others and by name, but for the scan")
        while (client.restWith(admin, "getScanStatus")["scanStatus"]!!.jsonObject["scanning"]!!.jsonPrimitive.boolean) delay(50)
    }

    /** The one call that insisted on the salted form: a key in the header does as well, and the server's other addresses follow from it. */
    @Test fun theDirectoryOfAddressesTakesAKeyToo() = testApplication {
        val plain = Fixtures.context(createTempDirectory("device-keys-routes"))
        val ctx = ServerContext(plain.config.copy(routes = listOf(ClientRoute("home", "https://home.example.test/music"))), plain.db)
        ctx.users.create("sam", "sam-password", false)
        application { dulcetModule(ctx) }
        val home = createClient { defaultRequest { url.protocol = URLProtocol.HTTPS; header(HttpHeaders.Host, "home.example.test") } }
        mount = "/music"
        val key = home.letIn(home.session("sam", "sam-password")).text("key")
        suspend fun directory(key: String, vararg more: Pair<String, String>) = home.post("/music/rest/getDulcetConnections.view") {
            header(HttpHeaders.Authorization, "Bearer $key")
            setBody(FormDataContent(Parameters.build { (listOf("v" to "1.16.1", "c" to "t", "f" to "json") + more).forEach { append(it.first, it.second) } }))
        }.json()["subsonic-response"]!!.jsonObject
        assertEquals("sam", directory(key)["dulcetConnections"]!!.jsonObject["principal"]!!.jsonObject.text("username"))
        assertEquals(44 to "sign-in-again", directory(key.dropLast(2) + "zz").reason())
        ctx.db.close()
    }

    @Test fun aSongThatIsBeingSentBreaksOffWhenItsDeviceIsRemoved() = world { ctx ->
        val file = ctx.config.musicFolder.resolve("album/song.flac")
        Fixtures.track(file); ctx.scanner.scan()
        Files.write(file, ByteArray(30_000_000), java.nio.file.StandardOpenOption.APPEND)
        val song = ctx.db.read { string("SELECT id FROM track LIMIT 1")!! }
        val phone = client.session("sam", "sam-password"); val key = client.letIn(phone)
        var received = 0L
        val outcome = runCatching {
            client.prepareGet("/rest/stream") { header(HttpHeaders.Authorization, "Bearer ${key.text("key")}"); listOf("v" to "1.16.1", "c" to "t", "f" to "json", "id" to song, "format" to "raw").forEach { parameter(it.first, it.second) } }.execute { answer ->
                assertEquals(HttpStatusCode.OK, answer.status)
                val body = answer.bodyAsChannel(); val buffer = ByteArray(64 * 1024)
                received += body.readAvailable(buffer, 0, buffer.size)
                client.send("DELETE", "/me/tokens/${key.text("id")}", phone)
                delay(2_300)
                while (true) { val count = body.readAvailable(buffer, 0, buffer.size); if (count < 0) break; received += count }
                body.closedCause?.let { throw it }
            }
        }
        assertTrue(received < 30_000_000, "$received bytes arrived")
        assertTrue(outcome.isFailure || received < 30_000_000)
    }

    @Test fun theKeyStandsInNoLog() {
        val output = ByteArrayOutputStream(); val before = System.err
        System.setErr(PrintStream(output, true, Charsets.UTF_8))
        val seen = mutableListOf<String>()
        try {
            testApplication {
                val ctx = Fixtures.context(createTempDirectory("device-keys-log")); ctx.users.create("sam", "sam-password", false)
                val failing = RestApi(ctx.users, mapOf<String, Handler>("fails" to { error("broken inside") }), emptySet(), ctx.db, auth = ctx.apiAuth)
                application { dulcetModule(ctx); routing { route("/broken") { failing.install(this) } } }
                val key = client.letIn(client.session("sam", "sam-password")).text("key"); seen += key
                for (method in listOf("getSong", "nothing", "stream", "getCoverArt")) runCatching { client.restWith(key, method, "id" to "none") }
                seen += client.get("/broken/rest/fails?v=1.16.1&c=t&f=json") { header(HttpHeaders.Authorization, "Bearer $key") }.bodyAsText()
                seen += client.restWith(key + "x", "ping").toString()
                seen += client.send("GET", "/users", key).bodyAsText()
            }
        } finally { System.setErr(before) }
        val secret = seen.first().substringAfter('.')
        assertTrue("broken inside" in output.toString(Charsets.UTF_8), "The failure itself is on record")
        assertFalse(secret in output.toString(Charsets.UTF_8) || seen.drop(1).any { secret in it })
    }
}
