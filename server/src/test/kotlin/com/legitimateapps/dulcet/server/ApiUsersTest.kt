package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.v1.*
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class ApiUsersTest {
    @Test fun accessChangesAreAtomicAndInvalidateExistingCursors() {
        val ctx = Fixtures.context(createTempDirectory("dulcet-user-access"))
        ctx.db.use {
            val user = ctx.users.create("listener", "test-password-one", false)
            assertEquals(listOf("1"), ctx.apiUsers.sourceIds(user.id))
            assertTrue(ctx.apiUsers.download(user.id))
            assertTrue(ctx.apiUsers.share(user.id))
            val cursor = ctx.journal.cursor(user.id, "track")
            val head = ctx.journal.head()
            assertFailsWith<IllegalStateException> {
                ctx.db.write { ctx.apiUsers.update(user.id, j("sourceIds" to emptyList<String>())); error("rollback") }
            }
            assertEquals(listOf("1"), ctx.apiUsers.sourceIds(user.id))
            assertEquals(head, ctx.journal.head())
            assertEquals(head, ctx.journal.decodeCursor(user.id, "track", cursor))
            ctx.apiUsers.update(user.id, j("sourceIds" to emptyList<String>(), "permissions" to j("download" to false, "futurePermission" to true)))
            assertEquals(emptyList(), ctx.apiUsers.sourceIds(user.id))
            assertFalse(ctx.apiUsers.download(user.id))
            assertTrue(ctx.apiUsers.share(user.id))
            assertEquals(JsonPrimitive(true), ctx.apiUsers.permissions(user.id)["futurePermission"])
            assertTrue(assertFailsWith<Journal.CursorException> { ctx.journal.decodeCursor(user.id, "track", cursor) }.expired)
            assertEquals("user", ctx.db.read { string("SELECT type FROM api_journal ORDER BY seq DESC LIMIT 1") })
            assertEquals(422, assertFailsWith<ApiProblem> { ctx.apiUsers.update(user.id, j("sourceIds" to listOf("unknown"))) }.status)
            assertEquals(emptyList(), ctx.apiUsers.sourceIds(user.id))
        }
    }

    @Test fun demotionAndPasswordResetRevokeDependentTokensButKeepUnrelatedGrants() {
        val ctx = Fixtures.context(createTempDirectory("dulcet-user-revoke"))
        ctx.db.use {
            ctx.users.create("other-admin", "other-admin-password", true)
            val user = ctx.users.create("changing-admin", "initial-password", true)
            val dependent = ctx.apiAuth.bootstrapPersonal(user, setOf("admin", "account"))
            val unrelated = ctx.apiAuth.bootstrapPersonal(user, setOf("user:read"))
            ctx.apiUsers.update(user.id, j("roles" to emptyList<String>()))
            assertNull(ctx.apiAuth.authenticate("Bearer $dependent"))
            assertNotNull(ctx.apiAuth.authenticate("Bearer $unrelated"))
            assertFalse(ctx.users.byId(user.id)!!.isAdmin)
            ctx.apiUsers.update(user.id, j("roles" to listOf("admin")))
            assertNull(ctx.apiAuth.authenticate("Bearer $dependent"))
            ctx.apiUsers.update(user.id, j("password" to "replacement-password"))
            assertNull(ctx.apiAuth.authenticate("Bearer $unrelated"))
            assertEquals(user.id, (ctx.users.authenticateDulcet(user.name, "replacement-password") as com.legitimateapps.dulcet.server.auth.AuthOutcome.Ok).user.id)
        }
    }

    @Test fun lastAdminCannotBeDeletedOrDemotedAndDeletedAccountsLoseLegacyHeartbeat() {
        val ctx = Fixtures.context(createTempDirectory("dulcet-user-delete"))
        ctx.db.use {
            val admin = ctx.users.create("administrator", "test-admin-password", true)
            assertEquals(409, assertFailsWith<ApiProblem> { ctx.apiUsers.remove(admin.id) }.status)
            assertEquals(409, assertFailsWith<ApiProblem> { ctx.apiUsers.update(admin.id, j("roles" to emptyList<String>())) }.status)
            val listener = ctx.apiUsers.create(j("username" to "listener", "password" to "test-listener-password", "sourceIds" to emptyList<String>()))
            val id = listener["id"]!!.jsonPrimitive.content
            ctx.db.write {
                execute("INSERT INTO now_playing VALUES(?,?,?,?)", id, "device", "track", 1)
                execute("INSERT INTO library_item VALUES(?,?,?,?)", id, "album", "album", 1)
            }
            ctx.apiUsers.remove(id)
            ctx.apiUsers.remove(id)
            assertNull(ctx.users.byId(id))
            assertEquals(0L, ctx.db.read { long("SELECT COUNT(*) FROM now_playing WHERE user_id=?", id) })
            assertNotNull(ctx.users.byId(admin.id))
        }
    }

    @Test fun administrativeRoutesRespectScopeAndExposeOnlyPublicAccountFields() = testApplication {
        val ctx = Fixtures.context(createTempDirectory("dulcet-admin-http"))
        val admin = ctx.users.create("administrator", "test-admin-password", true)
        val adminToken = ctx.apiAuth.bootstrapPersonal(admin, setOf("admin"))
        val insufficient = ctx.apiAuth.bootstrapPersonal(admin, setOf("user:read"))
        application { dulcetModule(ctx) }
        fun HttpRequestBuilder.auth(token: String = adminToken) { header(HttpHeaders.Authorization, "Bearer $token"); contentType(ContentType.Application.Json) }
        assertEquals(HttpStatusCode.Forbidden, client.get("/dulcet/v1/users") { auth(insufficient) }.status)
        val created = client.post("/dulcet/v1/users") {
            auth(); setBody(j("username" to "listener", "password" to "test-listener-password", "displayName" to "Listener", "permissions" to j("share" to false)).toString())
        }
        assertEquals(HttpStatusCode.Created, created.status)
        val body = Json.parseToJsonElement(created.bodyAsText()).jsonObject
        val id = body["id"]!!.jsonPrimitive.content
        assertEquals("/dulcet/v1/users/$id", created.headers[HttpHeaders.Location])
        assertEquals(JsonPrimitive(false), body["permissions"]!!.jsonObject["share"])
        assertEquals(JsonArray(listOf(JsonPrimitive("1"))), body["sourceIds"])
        assertFalse(body.keys.any { it.contains("password", true) })
        assertEquals(HttpStatusCode.Conflict, client.post("/dulcet/v1/users") { auth(); setBody(j("username" to "LISTENER", "password" to "another-password").toString()) }.status)
        val patched = client.patch("/dulcet/v1/users/$id") { auth(); contentType(ContentType.parse("application/merge-patch+json")); setBody(j("sourceIds" to emptyList<String>()).toString()) }
        assertEquals(HttpStatusCode.OK, patched.status)
        assertEquals(JsonArray(emptyList()), Json.parseToJsonElement(patched.bodyAsText()).jsonObject["sourceIds"])
        val deleted = client.delete("/dulcet/v1/users/$id") { auth() }
        assertEquals(HttpStatusCode.NoContent, deleted.status)
        assertEquals(HttpStatusCode.NotFound, client.get("/dulcet/v1/users/$id") { auth() }.status)
        ctx.db.close()
    }

    @Test fun onlyAnAdministratorGivesTheRightToPublishPlaylists() = testApplication {
        val ctx = Fixtures.context(createTempDirectory("dulcet-publish-right"))
        val admin = ctx.users.create("administrator", "test-admin-password", true)
        val listener = ctx.users.create("listener", "test-listener-password", false)
        val adminToken = ctx.apiAuth.bootstrapPersonal(admin, setOf("admin", "account"))
        val listenerToken = ctx.apiAuth.bootstrapPersonal(listener, API_SCOPES - setOf("admin", "wish:fulfil"))
        application { dulcetModule(ctx) }
        suspend fun send(method: HttpMethod, path: String, token: String, body: JsonObject? = null) = client.request("/dulcet/v1$path") {
            this.method = method; header(HttpHeaders.Authorization, "Bearer $token")
            if (body != null) { contentType(ContentType.Application.Json); setBody(body.toString()) }
        }
        suspend fun reported(path: String, token: String) = Json.parseToJsonElement(send(HttpMethod.Get, path, token).bodyAsText()).jsonObject["permissions"]!!.jsonObject["publishPlaylists"]!!.jsonPrimitive.boolean
        suspend fun inLibrary(user: String, password: String) = client.rest("getDulcetLibrary", user, password)["dulcetLibrary"]!!.jsonObject["publishesPlaylists"]
        val grant = j("permissions" to j("publishPlaylists" to true))
        assertFalse(reported("/me", listenerToken)); assertFalse(reported("/users/${listener.id}", adminToken)); assertFalse(reported("/capabilities", listenerToken))
        assertNull(inLibrary("listener", "test-listener-password"))
        assertTrue(reported("/me", adminToken)); assertTrue(reported("/users/${admin.id}", adminToken))
        assertEquals(JsonPrimitive(true), inLibrary("administrator", "test-admin-password"))

        val head = ctx.journal.head()
        for (id in listOf(listener.id, admin.id)) assertEquals(HttpStatusCode.Forbidden, send(HttpMethod.Patch, "/users/$id", listenerToken, grant).status)
        assertEquals(HttpStatusCode.Forbidden, send(HttpMethod.Post, "/users", listenerToken, JsonObject(grant + j("username" to "friend", "password" to "test-friend-password"))).status)
        assertNull(ctx.users.find("friend"))
        assertEquals(head, ctx.journal.head())
        // One's own account has no such field to send; what it does not know, it ignores.
        send(HttpMethod.Patch, "/me", listenerToken, JsonObject(grant + j("settings" to j("publishPlaylists" to true))))
        assertFalse(reported("/me", listenerToken))
        assertTrue(ctx.apiMcp.definitions.none { "publishPlaylists" in it.toString() || "permissions" in it["inputSchema"].toString() })

        val granted = send(HttpMethod.Patch, "/users/${listener.id}", adminToken, grant)
        assertEquals(j("download" to true, "share" to true, "publishPlaylists" to true), Json.parseToJsonElement(granted.bodyAsText()).jsonObject["permissions"])
        assertTrue(reported("/me", listenerToken)); assertTrue(reported("/capabilities", listenerToken))
        assertEquals(JsonPrimitive(true), inLibrary("listener", "test-listener-password"))
        send(HttpMethod.Patch, "/users/${listener.id}", adminToken, j("permissions" to j("download" to false)))
        assertTrue(reported("/me", listenerToken), "Fields not named stay as they are")
        val friend = Json.parseToJsonElement(send(HttpMethod.Post, "/users", adminToken, JsonObject(grant + j("username" to "friend", "password" to "test-friend-password"))).bodyAsText()).jsonObject
        assertEquals(JsonPrimitive(true), friend["permissions"]!!.jsonObject["publishPlaylists"])
        assertEquals(422, send(HttpMethod.Post, "/users", adminToken, j("username" to "second", "password" to "test-second-password", "roles" to listOf("admin"), "permissions" to j("publishPlaylists" to false))).status.value)
        assertNull(ctx.users.find("second"))
        ctx.db.close()
    }

    @Test fun theRightToPublishEndsWithTheRoleItCameFrom() {
        val ctx = Fixtures.context(createTempDirectory("dulcet-publish-role"))
        ctx.db.use {
            ctx.users.create("other-admin", "other-admin-password", true)
            val user = ctx.users.create("changing-admin", "initial-password", true)
            fun right() = ctx.apiUsers.permissions(user.id)["publishPlaylists"] == JsonPrimitive(true)
            ctx.apiUsers.update(user.id, j("permissions" to j("download" to false)))
            assertTrue(right())
            ctx.apiUsers.update(user.id, j("roles" to emptyList<String>()))
            assertFalse(right(), "Changing something else has not written the right into the account")
            assertFalse(ctx.apiUsers.download(user.id))
            val refused = { body: JsonObject ->
                val head = ctx.journal.head()
                val before = ctx.apiUsers.resource(user.id)
                val problem = assertFailsWith<ApiProblem> { ctx.apiUsers.update(user.id, body) }
                assertEquals(422 to "invalid-request", problem.status to problem.code)
                assertEquals(before, ctx.apiUsers.resource(user.id)); assertEquals(head, ctx.journal.head())
            }
            refused(j("displayName" to "New", "roles" to listOf("admin"), "permissions" to j("publishPlaylists" to false)))
            ctx.apiUsers.update(user.id, j("roles" to listOf("admin")))
            refused(j("displayName" to "New", "permissions" to j("publishPlaylists" to false, "download" to true)))
            ctx.apiUsers.update(user.id, j("roles" to emptyList<String>(), "permissions" to j("publishPlaylists" to false)))
            assertFalse(right())
            ctx.apiUsers.update(user.id, j("permissions" to j("publishPlaylists" to true)))
            ctx.apiUsers.update(user.id, j("roles" to listOf("admin")))
            ctx.apiUsers.update(user.id, j("roles" to emptyList<String>()))
            assertTrue(right(), "What an administrator set stays")
        }
    }
}
