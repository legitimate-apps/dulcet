package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.api.RestApi
import com.legitimateapps.dulcet.server.api.ok
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class CredentialSafetyTest {
    @Test fun keyCreationRefusesFilesystemsWithoutOwnerOnlyPermissions() {
        val root = createTempDirectory("key-permissions")
        val archive = java.net.URI.create("jar:" + root.resolve("data.zip").toUri())
        java.nio.file.FileSystems.newFileSystem(archive, mapOf("create" to "true")).use { fs ->
            assertFailsWith<UnsupportedOperationException> {
                com.legitimateapps.dulcet.server.auth.PasswordVault.keyFromDataFolder(fs.getPath("/data"))
            }
            assertFalse(java.nio.file.Files.exists(fs.getPath("/data/secret.key")))
        }
        val key = com.legitimateapps.dulcet.server.auth.PasswordVault.keyFromDataFolder(root)
        assertEquals(32, key.size)
        assertEquals(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"), java.nio.file.Files.getPosixFilePermissions(root.resolve("secret.key")))
    }

    @Test fun jsonpRejectsExecutableCallbacks() = testApplication {
        val ctx = Fixtures.context(createTempDirectory("jsonp"))
        application { dulcetModule(ctx) }
        val bad = client.get("/rest/getOpenSubsonicExtensions?f=jsonp&callback=alert%281%29%3B%2F%2F").bodyAsText()
        assertFalse(bad.startsWith("alert(1);//"), bad)
        val good = client.get("/rest/getOpenSubsonicExtensions?f=jsonp&callback=app.callbacks.done").bodyAsText()
        assertTrue(good.startsWith("app.callbacks.done("), good)
    }
    @Test fun repeatedFailedLoginsThrottleWithRetryAfterAndRecover() = testApplication {
        val ctx = Fixtures.context(createTempDirectory("throttle"))
        ctx.users.create("reader", "pw", false)
        var now = 1_000_000_000L
        val api = RestApi(ctx.users, mapOf("ping" to { ok() }), emptySet(), ctx.db, clock = { now })
        application { routing { api.install(this) } }
        repeat(10) { assertEquals("failed", client.rest("ping", "reader", "wrong")["status"]!!.toString().trim('"')) }
        val limited = client.get("/rest/ping?u=reader&p=pw&v=1.16.1&c=test&f=json")
        assertEquals(HttpStatusCode.TooManyRequests, limited.status)
        assertTrue((limited.headers[HttpHeaders.RetryAfter]?.toLongOrNull() ?: 0L) in 1L..60L)
        now += 61_000_000_000L
        assertEquals("ok", client.rest("ping", "reader", "pw")["status"]!!.toString().trim('"'))
        ctx.db.close()
    }

    @Test fun oversizedRestAndSignInBodiesAreRefused() = testApplication {
        val ctx = Fixtures.context(createTempDirectory("body-limits"))
        application { dulcetModule(ctx) }
        val huge = "a".repeat(2 * 1024 * 1024 + 16)
        assertEquals(HttpStatusCode.NotFound, client.post("/rest/noSuchMethod") { contentType(ContentType.Application.FormUrlEncoded); setBody(huge) }.status)
        assertEquals(HttpStatusCode.PayloadTooLarge, client.post("/rest/ping") { contentType(ContentType.Application.FormUrlEncoded); setBody("u=$huge") }.status)
        assertEquals(HttpStatusCode.BadRequest, client.post("/rest/ping") { contentType(ContentType.Application.FormUrlEncoded); setBody((1..101).joinToString("&") { "k$it=1" }) }.status)
        assertEquals(HttpStatusCode.PayloadTooLarge, client.post("/oauth/token") { contentType(ContentType.Application.FormUrlEncoded); setBody("client_id=" + "a".repeat(65537)) }.status)
        ctx.db.close()
    }
}
