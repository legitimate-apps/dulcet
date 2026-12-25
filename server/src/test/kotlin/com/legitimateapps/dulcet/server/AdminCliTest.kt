package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.auth.Users
import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.db.Schema
import com.legitimateapps.dulcet.server.v1.ApiAuth
import com.legitimateapps.dulcet.server.v1.Journal
import com.legitimateapps.dulcet.server.v1.j
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class AdminCliTest {
    private data class CliResult(val code: Int, val out: String, val err: String)

    private fun cli(
        vararg args: String,
        env: Map<String, String> = emptyMap(),
        promptPassword: (() -> String?)? = null,
        busyTimeoutMillis: Int = Db.COMMAND_BUSY_TIMEOUT_MILLIS,
    ): CliResult {
        val outBytes = ByteArrayOutputStream()
        val errBytes = ByteArrayOutputStream()
        val code = runCli(
            argv = arrayOf(*args),
            env = env,
            out = PrintStream(outBytes, true, StandardCharsets.UTF_8),
            err = PrintStream(errBytes, true, StandardCharsets.UTF_8),
            promptPassword = promptPassword,
            busyTimeoutMillis = busyTimeoutMillis,
        )
        return CliResult(code, outBytes.toString(StandardCharsets.UTF_8), errBytes.toString(StandardCharsets.UTF_8))
    }

    private fun spawnCli(vararg args: String, env: Map<String, String> = emptyMap()): CliResult {
        val javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val classpath = System.getProperty("java.class.path")
        val process = ProcessBuilder(listOf(javaBin, "-cp", classpath, "com.legitimateapps.dulcet.server.MainKt") + args)
            .apply { environment().putAll(env) }
            .start()
        val out = CompletableFuture.supplyAsync { process.inputStream.readAllBytes().toString(StandardCharsets.UTF_8) }
        val err = CompletableFuture.supplyAsync { process.errorStream.readAllBytes().toString(StandardCharsets.UTF_8) }
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Child CLI process timed out")
        return CliResult(process.exitValue(), out.get(5, TimeUnit.SECONDS), err.get(5, TimeUnit.SECONDS))
    }

    private fun assertNoStackTrace(text: String) {
        assertFalse("Exception" in text || "\tat " in text, "Unexpected stack trace in output:\n$text")
    }

    private fun fileContext(root: Path): ServerContext {
        val config = Config(
            musicFolder = root.resolve("music").also(Files::createDirectories),
            dataFolder = root.resolve("data").also(Files::createDirectories),
            discover = com.legitimateapps.dulcet.server.discover.DiscoverSettings(enabled = false),
            port = 0, bind = "127.0.0.1", ffmpeg = Fixtures.ffmpeg, ffprobe = Fixtures.ffprobe, lrclibUrl = null, scanOnStart = false,
        )
        return ServerContext(config, Db.open(config.dataFolder.resolve("dulcet.db")))
    }

    @Test
    fun userCommandsWorkBesideRunningServerAndPasswordChangeEndsActiveSessions() {
        val root = createTempDirectory("dulcet-admin-running")
        val ctx = fileContext(root)
        val data = ctx.config.dataFolder
        val initialInstance = ctx.journal.instanceId
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") { dulcetModule(ctx) }.start(wait = false)
        val http = HttpClient.newHttpClient()
        try {
            val port = runBlocking { server.engine.resolvedConnectors().first().port }
            val base = "http://127.0.0.1:$port"

            fun rest(method: String, user: String, password: String, useToken: Boolean = false): JsonObject {
                val auth = if (useToken) {
                    val salt = "salty123"
                    "u=${URLEncoder.encode(user, StandardCharsets.UTF_8)}&t=${Users.md5Hex(password + salt)}&s=$salt"
                } else {
                    "u=${URLEncoder.encode(user, StandardCharsets.UTF_8)}&p=${URLEncoder.encode(password, StandardCharsets.UTF_8)}"
                }
                val resp = http.send(
                    HttpRequest.newBuilder(URI.create("$base/rest/$method?$auth&v=1.16.1&c=test&f=json")).GET().build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                return Json.parseToJsonElement(resp.body()).jsonObject["subsonic-response"]!!.jsonObject
            }

            fun restWithDeviceKey(method: String, key: String): JsonObject {
                val resp = http.send(
                    HttpRequest.newBuilder(URI.create("$base/rest/$method?v=1.16.1&c=test&f=json"))
                        .header("Authorization", "Bearer $key").GET().build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                return Json.parseToJsonElement(resp.body()).jsonObject["subsonic-response"]!!.jsonObject
            }

            fun api(method: String, path: String, bearer: String? = null, body: JsonObject? = null): HttpResponse<String> {
                val builder = HttpRequest.newBuilder(URI.create("$base/dulcet/v1$path"))
                bearer?.let { builder.header("Authorization", "Bearer $it") }
                if (body != null) {
                    builder.header("Content-Type", "application/json")
                    builder.method(method, HttpRequest.BodyPublishers.ofString(body.toString()))
                } else {
                    builder.method(method, HttpRequest.BodyPublishers.noBody())
                }
                return http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
            }

            // Hold the server's writer lock for 1.5s while a second OS process adds a user and lists users.
            val writing = CountDownLatch(1)
            val release = CountDownLatch(1)
            val writer = thread {
                ctx.db.write {
                    execute("UPDATE music_folder SET name='Music' WHERE id=1")
                    writing.countDown()
                    release.await(15, TimeUnit.SECONDS)
                }
            }
            assertTrue(writing.await(5, TimeUnit.SECONDS))
            val addFuture = CompletableFuture.supplyAsync {
                spawnCli("user", "add", "anna", "--data=$data", env = mapOf("DULCET_USER_PASSWORD" to "first-secret-1"))
            }
            // user list is a pure WAL read and completes promptly while the writer is held.
            val listedDuringWrite = CompletableFuture.supplyAsync { cli("user", "list", "--data=$data") }.get(5, TimeUnit.SECONDS)
            assertEquals(0, listedDuringWrite.code, listedDuringWrite.err)
            Thread.sleep(600)
            release.countDown()
            writer.join(10_000)

            val added = addFuture.get(15, TimeUnit.SECONDS)
            assertEquals(0, added.code, added.err)
            assertTrue("user anna ready" in added.out, added.out)

            val listed = cli("user", "list", "--data=$data")
            assertEquals(0, listed.code, listed.err)
            assertEquals("anna", listed.out.trim())

            // Anna signs in on the already-running server via REST, API session (with refresh), personal token, device key, and SSE.
            assertEquals("ok", rest("ping", "anna", "first-secret-1")["status"]!!.jsonPrimitive.content)
            assertEquals("ok", rest("ping", "anna", "first-secret-1", useToken = true)["status"]!!.jsonPrimitive.content)

            val sessionResp = api(
                "POST", "/session",
                body = j(
                    "username" to "anna",
                    "password" to "first-secret-1",
                    "clientId" to "dulcet-app",
                    "name" to "Phone",
                    "scopes" to (ApiAuth.DEVICE_SCOPES + "offline_access").toList(),
                ),
            )
            assertEquals(200, sessionResp.statusCode(), sessionResp.body())
            val sessionJson = Json.parseToJsonElement(sessionResp.body()).jsonObject
            val accessToken = sessionJson["access_token"]!!.jsonPrimitive.content
            val refreshToken = sessionJson["refresh_token"]!!.jsonPrimitive.content

            // Mint a personal token beside the running server.
            val tokenRes = cli("user", "token", "anna", "--data=$data", "--scopes=catalog:read,user:read")
            assertEquals(0, tokenRes.code, tokenRes.err)
            val pat = tokenRes.out.trim()
            assertTrue(pat.startsWith("dulcet_pat_"), pat)

            // Warm verifiedBearers cache for both tokens.
            assertEquals(200, api("GET", "/me", bearer = accessToken).statusCode())
            assertEquals(200, api("GET", "/me", bearer = pat).statusCode())

            // Obtain a device key and leave a second device request approved-but-unclaimed.
            val req1 = Json.parseToJsonElement(api("POST", "/device-requests", body = j("name" to "TV", "kind" to "tv")).body()).jsonObject
            assertEquals(204, api("POST", "/me/device-requests/${req1["code"]!!.jsonPrimitive.content}", bearer = accessToken, body = j("approve" to true)).statusCode())
            val deviceKey = Json.parseToJsonElement(api("POST", "/device-requests/claim", body = j("secret" to req1["secret"]!!.jsonPrimitive.content)).body()).jsonObject["key"]!!.jsonPrimitive.content
            assertEquals("ok", restWithDeviceKey("ping", deviceKey)["status"]!!.jsonPrimitive.content)
            assertEquals(200, api("GET", "/me", bearer = deviceKey).statusCode())

            val pendingReq = Json.parseToJsonElement(api("POST", "/device-requests", body = j("name" to "Tablet", "kind" to "tablet")).body()).jsonObject
            assertEquals(204, api("POST", "/me/device-requests/${pendingReq["code"]!!.jsonPrimitive.content}", bearer = accessToken, body = j("approve" to true)).statusCode())

            // Open an SSE stream so we verify it is revoked after password change.
            val sseResponse = http.send(
                HttpRequest.newBuilder(URI.create("$base/dulcet/v1/events?types=changes"))
                    .header("Authorization", "Bearer $pat").GET().build(),
                HttpResponse.BodyHandlers.ofInputStream(),
            )
            assertEquals(200, sseResponse.statusCode())
            val sseReader = sseResponse.body().bufferedReader()
            fun nextEvent(): String = CompletableFuture.supplyAsync {
                var event = ""
                while (true) {
                    val line = sseReader.readLine() ?: error("SSE closed before event")
                    if (line.startsWith("event: ")) event = line.removePrefix("event: ")
                    if (line.isEmpty() && event.isNotEmpty()) return@supplyAsync event
                }
                @Suppress("UNREACHABLE_CODE") ""
            }.get(5, TimeUnit.SECONDS)
            assertEquals("heartbeat", nextEvent())

            // Change library display setting beside the running server.
            val libRes = cli("user", "library", "anna", "everything", "--data=$data")
            assertEquals(0, libRes.code, libRes.err)
            assertEquals("anna: everything", libRes.out.trim())
            assertEquals("everything", rest("getDulcetLibrary", "anna", "first-secret-1")["dulcetLibrary"]!!.jsonObject["shows"]!!.jsonPrimitive.content)

            // Now change Anna's password via CLI while the server is running.
            val changed = spawnCli("user", "add", "anna", "--data=$data", env = mapOf("DULCET_USER_PASSWORD" to "second-secret-2"))
            assertEquals(0, changed.code, changed.err)

            // Every old credential is refused immediately on the running server.
            assertEquals("failed", rest("ping", "anna", "first-secret-1")["status"]!!.jsonPrimitive.content)
            assertEquals("failed", rest("ping", "anna", "first-secret-1", useToken = true)["status"]!!.jsonPrimitive.content)
            assertEquals(401, api("POST", "/session", body = j("username" to "anna", "password" to "first-secret-1", "clientId" to "dulcet-app", "name" to "Phone", "scopes" to listOf("catalog:read"))).statusCode())
            assertEquals(401, api("GET", "/me", bearer = accessToken).statusCode(), "Cached OAuth token must stop working")
            assertEquals(401, api("GET", "/me", bearer = pat).statusCode(), "Cached personal token must stop working")
            assertEquals(401, api("GET", "/me", bearer = deviceKey).statusCode(), "Device key must stop working on v1")
            val deviceRest = restWithDeviceKey("ping", deviceKey)
            assertEquals("failed", deviceRest["status"]!!.jsonPrimitive.content)
            assertEquals(44, deviceRest["error"]!!.jsonObject["code"]!!.jsonPrimitive.content.toInt())

            val refreshResp = http.send(
                HttpRequest.newBuilder(URI.create("$base/oauth/token"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("grant_type=refresh_token&client_id=dulcet-app&refresh_token=$refreshToken"))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(400, refreshResp.statusCode(), "Refresh token must be revoked")
            assertEquals(404, api("POST", "/device-requests/claim", body = j("secret" to pendingReq["secret"]!!.jsonPrimitive.content)).statusCode(), "Pending device approval must be deleted")
            assertEquals("revoked", nextEvent(), "Open SSE stream must receive revoked")
            sseResponse.body().close()

            // New password works immediately on the running server.
            assertEquals("ok", rest("ping", "anna", "second-secret-2")["status"]!!.jsonPrimitive.content)
            assertEquals("ok", rest("ping", "anna", "second-secret-2", useToken = true)["status"]!!.jsonPrimitive.content)
            assertEquals(200, api("POST", "/session", body = j("username" to "anna", "password" to "second-secret-2", "clientId" to "dulcet-app", "name" to "Phone", "scopes" to listOf("catalog:read"))).statusCode())
        } finally {
            server.stop(100, 1000)
            ctx.close()
            ctx.db.close()
        }

        // Restarting the server preserves the timeline instanceId even after CLI writes.
        Db.open(data.resolve("dulcet.db")).use { reopened ->
            assertEquals(initialInstance, Journal(reopened, data).instanceId)
        }
        root.toFile().deleteRecursively()
    }

    @Test
    fun userCommandsNeverMigrateOtherSchemaVersions() {
        val root = createTempDirectory("dulcet-admin-schema")
        val data = root.resolve("data")
        val dbFile = data.resolve("dulcet.db")
        Db.open(dbFile).use { db ->
            db.write { execute("PRAGMA user_version = ${Schema.VERSION - 1}") }
        }
        for (args in listOf(
            arrayOf("user", "list", "--data=$data"),
            arrayOf("user", "add", "anna", "--data=$data"),
            arrayOf("user", "token", "anna", "--data=$data"),
            arrayOf("user", "library", "anna", "--data=$data"),
        )) {
            val result = cli(*args, env = mapOf("DULCET_USER_PASSWORD" to "secret-123"))
            assertEquals(1, result.code, "Expected refusal for ${args.joinToString(" ")}")
            assertTrue("schema version" in result.err && "serve" in result.err, result.err)
            assertNoStackTrace(result.err)
        }
        DriverManager.getConnection("jdbc:sqlite:$dbFile").use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery("PRAGMA user_version").use { rs ->
                    assertTrue(rs.next())
                    assertEquals(Schema.VERSION - 1, rs.getInt(1), "Schema version must stay untouched")
                }
            }
        }

        // Newer schema version is refused with a plain sentence too.
        DriverManager.getConnection("jdbc:sqlite:$dbFile").use { conn ->
            conn.createStatement().use { it.execute("PRAGMA user_version = ${Schema.VERSION + 5}") }
        }
        val newer = cli("user", "list", "--data=$data")
        assertEquals(1, newer.code)
        assertTrue("newer schema version" in newer.err, newer.err)
        assertNoStackTrace(newer.err)
        root.toFile().deleteRecursively()
    }

    @Test
    fun scanAndImportRefuseToRunBesideRunningServer() {
        val root = createTempDirectory("dulcet-admin-lock")
        val data = root.resolve("data")
        val music = root.resolve("music").also { Files.createDirectories(it) }
        Db.open(data.resolve("dulcet.db")).use { }
        ServerLock.tryAcquire(data)!!.use {
            val scan = cli("scan", "--data=$data", "--music=$music")
            assertEquals(1, scan.code)
            assertTrue("running" in scan.err && "/dulcet/v1/admin/scans" in scan.err, scan.err)
            assertNoStackTrace(scan.err)

            val imp = cli(
                "import", "navidrome",
                "--data=$data", "--url=http://127.0.0.1:4533", "--user=u", "--password=p", "--into=anna",
            )
            assertEquals(1, imp.code)
            assertTrue("running" in imp.err && "stop" in imp.err, imp.err)
            assertNoStackTrace(imp.err)

            val secondServe = cli("serve", "--data=$data", "--music=$music")
            assertEquals(1, secondServe.code)
            assertTrue("already running" in secondServe.err, secondServe.err)
            assertNoStackTrace(secondServe.err)

            // Verified from a real second OS process too.
            val remoteScan = spawnCli("scan", "--data=$data", "--music=$music")
            assertEquals(1, remoteScan.code)
            assertTrue("running" in remoteScan.err, remoteScan.err)
            assertNoStackTrace(remoteScan.err)
        }
        root.toFile().deleteRecursively()
    }

    @Test
    fun helpExitCodesPasswordInputAndErrorsHaveNoStackTraces() {
        val root = createTempDirectory("dulcet-admin-help")
        val data = root.resolve("data")

        // `user` alone or unknown subcommand -> exit 2, short help with DULCET_USER_PASSWORD & prompt shown first.
        for (args in listOf(arrayOf("user"), arrayOf("user", "bogus"))) {
            val res = cli(*args)
            assertEquals(2, res.code)
            assertNoStackTrace(res.err)
            val envIndex = res.err.indexOf("DULCET_USER_PASSWORD")
            val promptIndex = res.err.indexOf("prompt")
            val argIndex = res.err.indexOf("argument")
            assertTrue(envIndex in 0 until argIndex && promptIndex in 0 until argIndex, res.err)
            assertTrue("user add" in res.err && "user list" in res.err && "user token" in res.err && "user library" in res.err, res.err)
        }

        // No terminal and no DULCET_USER_PASSWORD -> one plain sentence, exit 2.
        val noTty = cli("user", "add", "anna", "--data=$data", promptPassword = null)
        assertEquals(2, noTty.code)
        assertEquals(1, noTty.err.trim().lines().size, noTty.err)
        assertTrue("DULCET_USER_PASSWORD" in noTty.err, noTty.err)
        assertNoStackTrace(noTty.err)

        // Interactive prompt works on a fresh folder (before first serve).
        val prompted = cli("user", "add", "anna", "--admin", "--data=$data", promptPassword = { "typed-secret" })
        assertEquals(0, prompted.code, prompted.err)
        assertEquals("anna (admin)", cli("user", "list", "--data=$data").out.trim())

        // Empty password, unknown user, bad scope, non-admin admin scope, bad library value -> clean messages, no stack traces.
        assertEquals(2, cli("user", "add", "anna", "--data=$data", env = mapOf("DULCET_USER_PASSWORD" to "")).also { assertNoStackTrace(it.err) }.code)
        assertEquals(2, cli("user", "add", "--data=$data").also { assertNoStackTrace(it.err) }.code)
        assertEquals(2, cli("user", "library", "anna", "wrong", "--data=$data").also { assertNoStackTrace(it.err) }.code)
        assertEquals(2, cli("user", "token", "anna", "--scopes=nope", "--data=$data").also { assertNoStackTrace(it.err) }.code)
        assertEquals(1, cli("user", "library", "nobody", "--data=$data").also { assertNoStackTrace(it.err) }.code)

        // Missing database for `user list` does not create a stray file.
        val emptyDir = root.resolve("empty")
        val missing = cli("user", "list", "--data=$emptyDir")
        assertEquals(1, missing.code)
        assertNoStackTrace(missing.err)
        assertFalse(Files.exists(emptyDir.resolve("dulcet.db")))

        // Non-admin cannot mint an admin token; busy timeout produces one plain sentence.
        val ctx = fileContext(root.resolve("srv"))
        try {
            val srvData = ctx.config.dataFolder
            assertEquals(0, cli("user", "add", "bob", "--data=$srvData", env = mapOf("DULCET_USER_PASSWORD" to "bob-pass-1")).code)
            val denied = cli("user", "token", "bob", "--scopes=admin", "--data=$srvData")
            assertEquals(1, denied.code)
            assertTrue("administrator" in denied.err, denied.err)
            assertNoStackTrace(denied.err)

            val locked = CountDownLatch(1)
            val done = CountDownLatch(1)
            val holder = thread {
                ctx.db.write {
                    execute("UPDATE music_folder SET name='Music' WHERE id=1")
                    locked.countDown()
                    done.await(10, TimeUnit.SECONDS)
                }
            }
            assertTrue(locked.await(5, TimeUnit.SECONDS))
            try {
                val timedOut = cli("user", "add", "carol", "--data=$srvData", env = mapOf("DULCET_USER_PASSWORD" to "carol-pass"), busyTimeoutMillis = 200)
                assertEquals(1, timedOut.code)
                assertTrue("busy" in timedOut.err.lowercase(), timedOut.err)
                assertNoStackTrace(timedOut.err)
            } finally {
                done.countDown()
                holder.join(5_000)
            }
        } finally {
            ctx.close()
            ctx.db.close()
        }
        root.toFile().deleteRecursively()
    }
}
