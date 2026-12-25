package com.legitimateapps.dulcet.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

class ServerAdministrationTest {
    /** A server with one session at a time: refreshing spends the old token, and [end] ends it from elsewhere. */
    private class Server(var password: String = "right", var admin: Boolean = true, var offersSession: Boolean = true) : ServerAdminExchange {
        val sent = mutableListOf<ServerAdminRequest>()
        val asked get() = sent.map { "${it.method.value} ${it.path}" }
        var publishes: String = ""
        var encrypted = true
        var overrides: Map<String, Pair<Int, String>> = emptyMap()
        private var issued = 0
        private var access: String? = null
        private var refresh: String? = null
        fun end() { access = null; refresh = null }
        fun expireAccess() { access = null }
        private fun pair(): ServerAdminAnswer {
            issued++; access = "access-$issued"; refresh = "refresh-$issued"
            return answer(200, """{"access_token":"$access","refresh_token":"$refresh"}""")
        }
        private fun answer(status: Int, body: String) = ServerAdminAnswer(status, Json.parseToJsonElement(body) as JsonObject)
        override suspend fun send(request: ServerAdminRequest): ServerAdminAnswer {
            yield()
            if (request.encryptedOnly && !encrypted) throw ServerAdminFailure(ServerAdminFailureKind.Unencrypted)
            sent += request
            overrides["${request.method.value} ${request.path}"]?.let { return answer(it.first, it.second) }
            return when (request.path) {
                "/dulcet/v1/capabilities" -> answer(200, """{"capabilities":{${if (offersSession) "\"dulcet.session\":{\"versions\":[1]}" else ""}}}""")
                "/dulcet/v1/session" -> when {
                    request.json!!.getValue("password").jsonPrimitive.content != password -> answer(401, "{}")
                    "offline_access" !in request.json!!.getValue("scopes").toString() -> answer(200, """{"access_token":"$access"}""")
                    else -> pair()
                }
                "/oauth/revoke" -> { if (request.form!!.getValue("token") == refresh) end(); answer(200, "{}") }
                "/oauth/token" -> if (request.form!!.getValue("refresh_token") == refresh) pair() else answer(400, """{"error":"invalid_grant"}""")
                else -> if (request.bearer == null || request.bearer != access) answer(401, "{}") else when (request.path) {
                    "/dulcet/v1/admin/wish-delivery" -> answer(200, """{"to":"${request.json?.get("to")?.jsonPrimitive?.content ?: "off"}","approval":true,"from":"settings","waiting":0}""")
                    "/dulcet/v1/admin/connections/lidarr" -> answer(200, """{"url":"http://lidarr.test","hasKey":true,"rootFolder":"/music","qualityProfile":2,"metadataProfile":3,"from":"start"}""")
                    "/dulcet/v1/users" -> if (request.query["cursor"] == null)
                        answer(200, """{"items":[{"id":"u1","username":"robin","displayName":"Robin","roles":["admin"],"permissions":{"download":true$publishes}}],"nextCursor":"next"}""")
                        else answer(200, """{"items":[{"id":"u2","username":"kim","displayName":"","roles":[],"permissions":{"download":true}}],"nextCursor":null}""")
                    else -> answer(200, """{"id":"u/2","username":"kim","roles":[],"permissions":{"publishPlaylists":true}}""")
                }
            }
        }
        override suspend fun accountIsAdmin() = admin
        override fun close() = Unit
    }
    private val kept = mutableListOf<String?>()
    private fun client(server: Server, saved: String? = null, password: String = "right") =
        ServerAdministration(server, "robin", password, "Dulcet on iPhone", saved) { kept += it }

    @Test fun theFirstReadSignsInOnceAndKeepsOnlyTheRefreshToken() = runTest {
        val server = Server(); val client = client(server)
        val state = client.load()
        assertEquals(ServerWishDelivery("off", approval = true, setAtStart = false), state.delivery)
        assertEquals(ServerLidarrConnection("http://lidarr.test", true, "/music", 2, 3, setAtStart = true), state.lidarr)
        assertEquals(listOf(ServerPerson("u1", "Robin", true, null), ServerPerson("u2", "kim", false, null)), state.people)
        assertEquals(1, server.asked.count { it == "POST /dulcet/v1/session" })
        assertEquals(listOf<String?>("refresh-1"), kept)
        // A credential goes where it is asked for and nowhere else.
        assertTrue(server.sent.filter { it.path != "/dulcet/v1/session" }.none { "right" in it.json.toString() + it.query + it.form })
        assertTrue(server.sent.none { "access-" in it.path + it.query || "refresh-" in it.path + it.query })
        assertFalse("right" in server.sent.joinToString())
    }

    @Test fun albumsWithoutAMatchAreListedOnceEach() = runTest {
        val server = Server()
        fun wish(id: String, match: String, deezer: String) =
            """{"id":"$id","match":"$match","externalIds":{"deezerAlbumId":"$deezer"},"snapshot":{"title":"Title $deezer","artist":"Artist"}}"""
        server.overrides = mapOf("GET /dulcet/v1/admin/wishes" to
            (200 to """{"items":[${wish("w1", "none", "1")},${wish("w2", "none", "1")},${wish("w3", "found", "2")},{"id":"w4","snapshot":{"title":"Older"}}]}"""))
        assertEquals(listOf(ServerUnmatchedAlbum("w1", "Title 1", "Artist")), client(server).load().unmatched)
        server.overrides = mapOf("GET /dulcet/v1/admin/wishes" to (404 to "{}"))
        assertEquals(emptyList(), client(server).load().unmatched)
    }

    @Test fun aSavedSessionIsRefreshedInsteadOfSigningInAgain() = runTest {
        val server = Server(); client(server).load()
        server.expireAccess(); server.sent.clear()
        client(server, saved = "refresh-1", password = "wrong").load()
        assertEquals(listOf("POST /oauth/token"), server.asked.filter { "token" in it || "session" in it })
        assertEquals(listOf<String?>("refresh-1", "refresh-2"), kept)
    }

    @Test fun aSessionEndedOnTheServerIsForgottenAndThePasswordAskedForWhenItIsWrong() = runTest {
        val server = Server(); val client = client(server); client.load()
        server.end(); server.password = "new"
        assertEquals(ServerAdminFailureKind.PasswordNeeded, assertFailsWith<ServerAdminFailure> { client.load() }.kind)
        assertNull(kept.last())
        client.signIn("new")
        assertEquals("off", client.load().delivery?.to)
    }

    @Test fun requestsAtOnceShareOneSignIn() = runTest {
        val server = Server(); val client = client(server)
        List(5) { async { client.load() } }.awaitAll()
        assertEquals(1, server.asked.count { it == "POST /dulcet/v1/session" })
        server.expireAccess()
        List(5) { async { client.load() } }.awaitAll()
        assertEquals(1, server.asked.count { it == "POST /oauth/token" })
    }

    @Test fun anUnencryptedConnectionGetsThePasswordOnlyWhenItIsTyped() = runTest {
        val server = Server(); server.encrypted = false; val client = client(server)
        assertEquals(ServerAdminFailureKind.Unencrypted, assertFailsWith<ServerAdminFailure> { client.load() }.kind)
        assertEquals(emptyList(), server.sent)
        client.signIn("right"); client.load()
        assertEquals(1, server.asked.count { it == "POST /dulcet/v1/session" })
    }

    @Test fun anAnswerFromInBetweenNeitherEndsTheSessionNorSendsThePassword() = runTest {
        for (status in listOf(302, 400, 403, 502)) {
            kept.clear(); val server = Server(); val client = client(server); client.load()
            server.expireAccess(); server.sent.clear(); server.overrides = mapOf("POST /oauth/token" to (status to "{}"))
            assertEquals(ServerAdminFailureKind.Refused, assertFailsWith<ServerAdminFailure> { client.load() }.kind)
            assertEquals(listOf<String?>("refresh-1"), kept)
            assertFalse("POST /dulcet/v1/session" in server.asked)
        }
    }

    @Test fun removingTheAccountEndsTheSessionOnTheServer() = runTest {
        val server = Server(); val client = client(server); client.end()
        assertEquals(emptyList(), server.asked)
        client.load(); client.end()
        assertEquals("POST /oauth/revoke", server.asked.last())
        assertEquals(ServerAdminFailureKind.Refused, assertFailsWith<ServerAdminFailure> { client(server, saved = "refresh-1", password = "").also { server.overrides = mapOf("POST /dulcet/v1/session" to (422 to "{}")) }.load() }.kind)
    }

    @Test fun aBusyServerDoesNotCostTheSession() = runTest {
        val server = Server(); val client = client(server); client.load()
        server.expireAccess(); server.overrides = mapOf("POST /oauth/token" to (429 to "{}"))
        assertEquals(ServerAdminFailureKind.Busy, assertFailsWith<ServerAdminFailure> { client.load() }.kind)
        assertEquals(listOf<String?>("refresh-1"), kept)
        server.overrides = emptyMap(); client.load()
        assertEquals(1, server.asked.count { it == "POST /dulcet/v1/session" })
    }

    @Test fun thereIsNothingToShowWithoutTheSignInOrForSomeoneElse() = runTest {
        assertTrue(client(Server()).available())
        assertFalse(client(Server(admin = false)).available())
        val older = Server(offersSession = false)
        assertFalse(client(older).available())
        assertEquals(listOf("GET /dulcet/v1/capabilities"), older.asked)
    }

    @Test fun aServerWithoutWishesStillShowsItsPeople() = runTest {
        val server = Server(); server.publishes = ""","publishPlaylists":true"""
        server.overrides = mapOf("GET /dulcet/v1/admin/wish-delivery" to (404 to "{}"))
        val state = client(server).load()
        assertNull(state.delivery); assertNull(state.lidarr)
        assertEquals(true, state.people.first().publishesPlaylists)
    }

    @Test fun whatWasSetAtStartSaysSo() = runTest {
        val server = Server(); server.overrides = mapOf("PUT /dulcet/v1/admin/wish-delivery" to (409 to """{"type":"urn:dulcet:problem:set-at-start","status":409}"""))
        assertEquals(ServerAdminFailureKind.SetAtStart, assertFailsWith<ServerAdminFailure> { client(server).setDelivery("lidarr", false) }.kind)
    }

    @Test fun anIdStaysInItsOwnPathSegment() = runTest {
        val server = Server()
        assertEquals(true, client(server).setPublishesPlaylists("u/2?x", true).publishesPlaylists)
        assertEquals("/dulcet/v1/users/u%2F2%3Fx", server.sent.last().path)
    }

    @Test fun aConnectionTestNamesTheProblemAndTheChoices() = runTest {
        val server = Server(); val client = client(server); val path = "POST /dulcet/v1/admin/connections/lidarr/test"
        server.overrides = mapOf(path to (200 to """{"ok":false,"problem":"refused-key","rootFolders":[],"qualityProfiles":[],"metadataProfiles":[]}"""))
        val change = ServerLidarrChange("http://lidarr.test", "a-key")
        assertEquals("refused-key", client.testLidarr(change).problem)
        assertFalse("a-key" in change.toString())
        server.overrides = mapOf(path to (200 to """{"ok":true,"problem":null,"rootFolders":["/music"],"qualityProfiles":[{"id":1,"name":"Lossless"}],"metadataProfiles":[]}"""))
        assertEquals(ServerLidarrTest(null, listOf("/music"), listOf(ServerLidarrProfile(1, "Lossless")), emptyList()), client.testLidarr(change))
    }

    @Test fun aDevicesOwnKeyIsNeverSentAsAPassword() = runTest {
        for (stored in listOf("dulcet_dk_0a1b2c3d-0000-4000-8000-000000000000." + "k".repeat(43) + "@home", "dulcet_dk_damaged")) {
            val server = Server(password = stored)
            val page = ServerAdministration(server, "robin", stored, "Phone", null) {}
            assertEquals(ServerAdminFailureKind.PasswordNeeded, assertFailsWith<ServerAdminFailure> { page.load() }.kind)
            assertEquals(emptyList(), server.asked)
            server.password = "typed"
            page.signIn("typed")
            assertTrue(page.load().people.isNotEmpty())
        }
    }
}
