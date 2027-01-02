package com.legitimateapps.dulcet.core

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.*
import kotlinx.coroutines.runBlocking

/** A device's own key on real connections: where it goes, where it never goes, and what its end means. */
class DeviceKeyTest {
    private class Asked(val path: String, val query: String, val body: String, val authorization: String?)
    private class Server(var instance: String = "home") : AutoCloseable {
        val asked = CopyOnWriteArrayList<Asked>()
        var rest = """{"subsonic-response":{"status":"ok","version":"1.16.1","type":"dulcet","serverVersion":"1","openSubsonic":true,
            "openSubsonicExtensions":[{"name":"formPost","versions":[1]}],"user":{"username":"sam"}}}"""
        var refuseSalt = false
        var status = 200
        var discovery = 200
        var redirect: String? = null
        private val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { call ->
                asked += Asked(call.requestURI.path, call.requestURI.rawQuery.orEmpty(), call.requestBody.readBytes().decodeToString(),
                    call.requestHeaders.getFirst("Authorization"))
                val found = call.requestURI.path == "/.well-known/dulcet"
                val to = redirect?.takeIf { !found && call.requestURI.path.startsWith("/rest") }
                to?.let { call.responseHeaders.add("Location", it) }
                val refused = refuseSalt && asked.last().query.contains("t=")
                val body = (if (refused) """{"subsonic-response":{"status":"failed","error":{"code":40}}}"""
                    else if (found) """{"standard":"dulcet","server":{"instanceId":"$instance"}}""" else rest).encodeToByteArray()
                call.sendResponseHeaders(if (to != null) 307 else if (found) discovery else status, body.size.toLong())
                call.responseBody.use { it.write(body) }
            }
            start()
        }
        val base = "http://127.0.0.1:${http.address.port}"
        fun failed(code: Int, reason: String) { rest = """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":$code,"message":"no","reason":"$reason"}}}""" }
        override fun close() = http.stop(0)
    }

    private val secret = "k".repeat(42) + "_"
    private val key = "dulcet_dk_0a1b2c3d-0000-4000-8000-000000000000.$secret"
    private val stored = assertNotNull(DeviceKey.stored(key, "home"))
    private fun request(server: Server) = AccountConnectionRequest(server.base, "sam", stored, true)
    private fun connect(server: Server) = runBlocking { AccountConnector().connect(request(server)) }
    private fun reconnect(server: Server) = runBlocking { AccountConnector().identify(request(server)) }
    private fun AccountConnectionResult.error() = assertIs<AccountConnectionResult.Failed>(this).error

    @Test fun itRidesInTheHeaderOfEveryKindOfRequestAndNowhereElse() = Server().use { server ->
        val client = AuthenticatedEndpointClient(AuthenticatedEndpointCredentials(server.base, "sam", stored, true), "test")
        runBlocking {
            val traced = client.request("getSong", mapOf("id" to "1")).requestTrace
            assertEquals(AuthenticationLocation.Header, traced.authenticationLocation)
            client.request("stream", mapOf("id" to "1"))
            client.requestRepeated("updatePlaylist", listOf("songIdToAdd" to "1"), formPost = true)
            client.postJson("getTranscodeDecision", emptyMap(), "{}")
            val prepared = client.prepareGetRequest("stream", mapOf("id" to "1"))
            assertEquals("Bearer $key", prepared.authorization)
            assertFalse(secret in prepared.url || secret in prepared.toString() || secret in traced.toString())
            // The server answers a redirect to itself, as a proxy that adds a prefix does.
            server.redirect = "${server.base}/music/rest/ping.view"
            client.request("ping", emptyMap())
        }
        client.close()
        assertIs<AccountConnectionResult.Connected>(Server().use { other -> connect(other).also { server.asked += other.asked } })
        assertTrue(server.asked.size > 8)
        for (asked in server.asked) {
            val open = asked.path == "/.well-known/dulcet" || asked.path == "/rest/getOpenSubsonicExtensions.view"
            assertEquals(if (open) null else "Bearer $key", asked.authorization, asked.path)
            val sent = (asked.query + "&" + asked.body).split("&").map { it.substringBefore("=") }
            assertTrue(sent.none { it in setOf("u", "t", "s", "p", "apiKey") } && secret !in asked.query + asked.body, asked.path)
        }
    }

    @Test fun onlyAnAdvertisedPlayerKeyReplacesARefusedPasswordAndSignsMediaAlone() = Server().use { server ->
        server.refuseSalt = true
        server.rest = """{"subsonic-response":{"status":"ok","version":"1.16.1","type":"navidrome",
            "openSubsonicExtensions":[],"tokenInfo":{"username":"listener"},"user":{"username":"listener"}}}"""
        val input = request(server).copy(password = "nds_fixture")
        fun signIn() = runBlocking { AccountConnector().connect(input) }
        assertEquals(DomainError.Auth.InvalidCredentials, signIn().error())
        assertTrue(server.asked.none { "apiKey" in it.query })
        server.rest = server.rest.replace("[]", """[{"name":"apiKeyAuthentication","versions":[1]}]""")
        val account = assertIs<AccountConnectionResult.Connected>(signIn()).account
        assertEquals("listener", account.canonicalUsername)
        val saved = account.passwordPrefix + input.password
        val client = AuthenticatedEndpointClient(AuthenticatedEndpointCredentials(server.base, "listener", saved, true), "test")
        val media = try { runBlocking { client.prepareGetRequest("stream", mapOf("id" to "1")).url } } finally { client.close() }
        for (query in server.asked.takeLast(3).map { it.query } + media.substringAfter('?')) {
            assertTrue("apiKey=nds_fixture" in query)
            assertTrue(query.split("&").none { it.substringBefore("=") in setOf("u", "t", "s", "p") })
        }
    }

    @Test fun anotherServerAtTheAddressNeverSeesIt() = Server(instance = "somebody else's").use { server ->
        assertEquals(DomainError.Protocol.ServerIdentityChanged, connect(server).error())
        assertEquals(DomainError.Protocol.ServerIdentityChanged, reconnect(server).error())
        server.discovery = 404
        connect(server).error()
        assertTrue(server.asked.isNotEmpty() && server.asked.all { it.path == "/.well-known/dulcet" && it.authorization == null })
        server.discovery = 503
        assertEquals(DomainError.Server.HttpStatus(503), reconnect(server).error(), "A gateway's page means later, not another server")
    }

    @Test fun theServerSaysThatThisDeviceWasRemoved() = Server().use { server ->
        server.failed(44, "device-removed")
        assertEquals(DomainError.Auth.DeviceRemoved, connect(server).error())
        assertEquals(DomainError.Auth.DeviceRemoved, reconnect(server).error())
        server.failed(44, "sign-in-again")
        assertEquals(DomainError.Auth.InvalidCredentials, reconnect(server).error())
        server.rest = "<html>proxy</html>"; server.status = 401
        assertEquals(DomainError.Auth.InvalidCredentials, reconnect(server).error())
        server.instance = "somebody else's"; server.failed(44, "device-removed"); server.status = 200
        assertEquals(DomainError.Protocol.ServerIdentityChanged, reconnect(server).error())
    }

    @Test fun onlyAWholeKeyWithItsServerCounts() {
        for (other in listOf("a password", key, "$key@", "${key}x@home", "dulcet_dk_x@home", " $stored")) assertNull(DeviceKey.of(other), other)
        assertNull(DeviceKey.stored("a password", "home")); assertNull(DeviceKey.stored(key, "a\nb"))
        assertEquals("a@b", DeviceKey.of("$key@a@b")?.instanceId)
        assertFalse(secret in DeviceKey.of(stored).toString() || secret in request(Server().also { it.close() }).toString())
    }
}
