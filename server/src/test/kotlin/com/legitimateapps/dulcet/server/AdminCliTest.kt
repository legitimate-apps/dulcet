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
import java.sql.SQLException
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
        serveLockWaitMillis: Long = 60_000L,
    ): CliResult {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val code = runCli(
            argv = arrayOf(*args),
            env = env,
            out = PrintStream(out, true, StandardCharsets.UTF_8),
            err = PrintStream(err, true, StandardCharsets.UTF_8),
            promptPassword = promptPassword,
            busyTimeoutMillis = busyTimeoutMillis,
            serveLockWaitMillis = serveLockWaitMillis,
        )
        return CliResult(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8))
    }

    private fun spawnCli(vararg args: String, env: Map<String, String> = emptyMap()): CliResult {
        val javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(listOf(javaBin, "-cp", System.getProperty("java.class.path"), "com.legitimateapps.dulcet.server.MainKt") + args)
            .apply { environment().putAll(env) }.start()
        val out = CompletableFuture.supplyAsync { process.inputStream.readAllBytes().toString(StandardCharsets.UTF_8) }
        val err = CompletableFuture.supplyAsync { process.errorStream.readAllBytes().toString(StandardCharsets.UTF_8) }
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Child CLI process timed out")
        return CliResult(process.exitValue(), out.get(5, TimeUnit.SECONDS), err.get(5, TimeUnit.SECONDS))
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

    private fun assertNoStackTrace(text: String) {
        assertFalse("Exception" in text || "\tat " in text, "Unexpected stack trace:\n$text")
    }

    @Test
    fun busyWriteRecoversAutoCommitHooksAndTimeline() {
        val root = createTempDirectory("dulcet-busy-recover")
        val data = root.resolve("data")
        val file = data.resolve("dulcet.db")
        Db.open(file).use { it.write { execute("INSERT INTO music_folder VALUES(1,'Before','music')") } }
        Db.openExisting(file, busyTimeoutMillis = 150).use { db ->
            val journal = Journal(db, data)
            val markerBefore = Files.readString(data.resolve("api-timeline"))
            var beforeCalls = 0
            var afterCalls = 0
            db.beforeCommit { beforeCalls++ }
            db.afterCommit { afterCalls++ }

            // Another connection holds an immediate write lock until after db's busy_timeout expires.
            DriverManager.getConnection("jdbc:sqlite:$file").use { blocker ->
                blocker.createStatement().use { it.execute("BEGIN IMMEDIATE") }
                try {
                    assertFailsWith<SQLException> { db.write { execute("UPDATE music_folder SET name='Blocked'") } }
                } finally {
                    blocker.createStatement().use { it.execute("ROLLBACK") }
                }
            }

            // Next write must not fall into the savepoint branch: hooks fire and api-timeline advances.
            db.write { execute("UPDATE music_folder SET name='After'") }
            assertEquals("After", db.read { string("SELECT name FROM music_folder WHERE id=1") })
            assertEquals(1, beforeCalls)
            assertEquals(1, afterCalls)
            assertNotEquals(markerBefore, Files.readString(data.resolve("api-timeline")))
            assertTrue(journal.head() > 0)
        }
        root.toFile().deleteRecursively()
    }

    @Test
    fun userCommandsWorkBesideRunningServerPasswordEndsSessionsAndTimelineSurvives() {
        val root = createTempDirectory("dulcet-admin-running")
        val ctx = fileContext(root)
        val data = ctx.config.dataFolder
        val initialInstance = ctx.journal.instanceId
        val marker = data.resolve("api-timeline")
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") { dulcetModule(ctx) }.start(wait = false)
        val http = HttpClient.newHttpClient()
        try {
            val port = runBlocking { server.engine.resolvedConnectors().first().port }
            val base = "http://127.0.0.1:$port"

            fun rest(method: String, user: String, password: String, useToken: Boolean = false): JsonObject {
                val auth = if (useToken) "u=${URLEncoder.encode(user, StandardCharsets.UTF_8)}&t=${Users.md5Hex(password + "salt1")}&s=salt1"
                else "u=${URLEncoder.encode(user, StandardCharsets.UTF_8)}&p=${URLEncoder.encode(password, StandardCharsets.UTF_8)}"
                val resp = http.send(HttpRequest.newBuilder(URI.create("$base/rest/$method?$auth&v=1.16.1&c=test&f=json")).GET().build(), HttpResponse.BodyHandlers.ofString())
                return Json.parseToJsonElement(resp.body()).jsonObject["subsonic-response"]!!.jsonObject
            }
            fun restWithDeviceKey(method: String, key: String): JsonObject {
                val resp = http.send(HttpRequest.newBuilder(URI.create("$base/rest/$method?v=1.16.1&c=test&f=json")).header("Authorization", "Bearer $key").GET().build(), HttpResponse.BodyHandlers.ofString())
                return Json.parseToJsonElement(resp.body()).jsonObject["subsonic-response"]!!.jsonObject
            }
            fun api(method: String, path: String, bearer: String? = null, body: JsonObject? = null): HttpResponse<String> {
                val b = HttpRequest.newBuilder(URI.create("$base/dulcet/v1$path"))
                bearer?.let { b.header("Authorization", "Bearer $it") }
                if (body != null) { b.header("Content-Type", "application/json"); b.method(method, HttpRequest.BodyPublishers.ofString(body.toString())) }
                else b.method(method, HttpRequest.BodyPublishers.noBody())
                return http.send(b.build(), HttpResponse.BodyHandlers.ofString())
            }

            // Second OS process adds a user while the server holds the write lock; user list still answers immediately.
            val writing = CountDownLatch(1)
            val release = CountDownLatch(1)
            val writer = thread {
                ctx.db.write { execute("UPDATE music_folder SET name='Music' WHERE id=1"); writing.countDown(); release.await(15, TimeUnit.SECONDS) }
            }
            assertTrue(writing.await(5, TimeUnit.SECONDS))
            val addFuture = CompletableFuture.supplyAsync { spawnCli("user", "add", "anna", "--data=$data", env = mapOf("DULCET_USER_PASSWORD" to "first-secret-1")) }
            assertEquals(0, CompletableFuture.supplyAsync { cli("user", "list", "--data=$data") }.get(5, TimeUnit.SECONDS).code)
            Thread.sleep(500)
            release.countDown()
            writer.join(10_000)

            val added = addFuture.get(15, TimeUnit.SECONDS)
            assertEquals(0, added.code, added.err)
            assertEquals("anna", cli("user", "list", "--data=$data").out.trim())

            // Sign in across REST, API session + refresh, PAT, device key, pending device request, and SSE.
            assertEquals("ok", rest("ping", "anna", "first-secret-1")["status"]!!.jsonPrimitive.content)
            assertEquals("ok", rest("ping", "anna", "first-secret-1", useToken = true)["status"]!!.jsonPrimitive.content)
            val session = Json.parseToJsonElement(api("POST", "/session", body = j("username" to "anna", "password" to "first-secret-1", "clientId" to "app", "name" to "Phone", "scopes" to (ApiAuth.DEVICE_SCOPES + "offline_access").toList())).body()).jsonObject
            val accessToken = session["access_token"]!!.jsonPrimitive.content
            val refreshToken = session["refresh_token"]!!.jsonPrimitive.content
            val pat = cli("user", "token", "anna", "--data=$data", "--scopes=catalog:read,user:read").also { assertEquals(0, it.code, it.err) }.out.trim()
            assertEquals(200, api("GET", "/me", bearer = accessToken).statusCode())
            assertEquals(200, api("GET", "/me", bearer = pat).statusCode())

            val req = Json.parseToJsonElement(api("POST", "/device-requests", body = j("name" to "TV", "kind" to "tv")).body()).jsonObject
            assertEquals(204, api("POST", "/me/device-requests/${req["code"]!!.jsonPrimitive.content}", bearer = accessToken, body = j("approve" to true)).statusCode())
            val deviceKey = Json.parseToJsonElement(api("POST", "/device-requests/claim", body = j("secret" to req["secret"]!!.jsonPrimitive.content)).body()).jsonObject["key"]!!.jsonPrimitive.content
            assertEquals("ok", restWithDeviceKey("ping", deviceKey)["status"]!!.jsonPrimitive.content)

            val pending = Json.parseToJsonElement(api("POST", "/device-requests", body = j("name" to "Tab", "kind" to "tablet")).body()).jsonObject
            assertEquals(204, api("POST", "/me/device-requests/${pending["code"]!!.jsonPrimitive.content}", bearer = accessToken, body = j("approve" to true)).statusCode())

            val sse = http.send(HttpRequest.newBuilder(URI.create("$base/dulcet/v1/events?types=changes")).header("Authorization", "Bearer $pat").GET().build(), HttpResponse.BodyHandlers.ofInputStream())
            val sseReader = sse.body().bufferedReader()
            fun nextEvent() = CompletableFuture.supplyAsync {
                var ev = ""
                while (true) {
                    val line = sseReader.readLine() ?: error("SSE closed")
                    if (line.startsWith("event: ")) ev = line.removePrefix("event: ")
                    if (line.isEmpty() && ev.isNotEmpty()) return@supplyAsync ev
                }
                @Suppress("UNREACHABLE_CODE") ""
            }.get(5, TimeUnit.SECONDS)
            assertEquals("heartbeat", nextEvent())

            assertEquals("anna: everything", cli("user", "library", "anna", "everything", "--data=$data").out.trim())
            assertEquals("everything", rest("getDulcetLibrary", "anna", "first-secret-1")["dulcetLibrary"]!!.jsonObject["shows"]!!.jsonPrimitive.content)

            // Change password while server is open: every old credential fails immediately.
            assertEquals(0, spawnCli("user", "add", "anna", "--data=$data", env = mapOf("DULCET_USER_PASSWORD" to "second-secret-2")).code)

            assertEquals("failed", rest("ping", "anna", "first-secret-1")["status"]!!.jsonPrimitive.content)
            assertEquals("failed", rest("ping", "anna", "first-secret-1", useToken = true)["status"]!!.jsonPrimitive.content)
            assertEquals(401, api("POST", "/session", body = j("username" to "anna", "password" to "first-secret-1", "clientId" to "app", "name" to "Phone", "scopes" to listOf("catalog:read"))).statusCode())
            assertEquals(401, api("GET", "/me", bearer = accessToken).statusCode())
            assertEquals(401, api("GET", "/me", bearer = pat).statusCode())
            assertEquals(401, api("GET", "/me", bearer = deviceKey).statusCode())
            assertEquals(44, restWithDeviceKey("ping", deviceKey)["error"]!!.jsonObject["code"]!!.jsonPrimitive.content.toInt())
            val refreshed = http.send(HttpRequest.newBuilder(URI.create("$base/oauth/token")).header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString("grant_type=refresh_token&client_id=app&refresh_token=$refreshToken")).build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(400, refreshed.statusCode())
            assertEquals(404, api("POST", "/device-requests/claim", body = j("secret" to pending["secret"]!!.jsonPrimitive.content)).statusCode())
            assertEquals("revoked", nextEvent())
            sse.body().close()

            assertEquals("ok", rest("ping", "anna", "second-secret-2")["status"]!!.jsonPrimitive.content)
            assertEquals(200, api("POST", "/session", body = j("username" to "anna", "password" to "second-secret-2", "clientId" to "app", "name" to "Phone", "scopes" to listOf("catalog:read"))).statusCode())

            // Server's own beforeCommit clears api_journal_opened; a final CLI write while server is open then survives restart.
            ctx.db.write { execute("UPDATE music_folder SET name='Music' WHERE id=1") }
            assertNull(ctx.db.read { string("SELECT value FROM meta WHERE key='api_journal_opened'") })
            assertEquals(0, cli("user", "add", "carol", "--data=$data", env = mapOf("DULCET_USER_PASSWORD" to "carol-pass")).code)
        } finally {
            server.stop(100, 1000); ctx.close(); ctx.db.close()
        }

        // Restart after CLI write while server was open keeps instanceId.
        Db.open(data.resolve("dulcet.db")).use { reopened ->
            assertEquals(initialInstance, Journal(reopened, data).instanceId)
        }
        // Offline CLI write never touches api-timeline and keeps instanceId on next start.
        val markerOffline = Files.readString(marker)
        assertEquals(0, cli("user", "add", "dave", "--data=$data", env = mapOf("DULCET_USER_PASSWORD" to "dave-pass")).code)
        assertEquals(markerOffline, Files.readString(marker), "CLI must never write api-timeline")
        Db.open(data.resolve("dulcet.db")).use { reopened ->
            assertEquals(initialInstance, Journal(reopened, data).instanceId)
        }
        root.toFile().deleteRecursively()
    }

    @Test
    fun lockBehaviorForServeScanImportAndImportWrongPassword() {
        val root = createTempDirectory("dulcet-admin-lock")
        val data = root.resolve("data")
        val music = root.resolve("music").also { Files.createDirectories(it) }
        Db.open(data.resolve("dulcet.db")).use { }

        // scan and import refuse at once while lock is held (in-process and across OS processes).
        tryServerLock(data)!!.use {
            val scan = cli("scan", "--data=$data", "--music=$music")
            assertEquals(1, scan.code); assertTrue("running" in scan.err, scan.err); assertNoStackTrace(scan.err)

            val imp = cli("import", "navidrome", "--data=$data", "--url=http://127.0.0.1:4533", "--user=u", "--password=p", "--into=anna")
            assertEquals(1, imp.code); assertTrue("running" in imp.err, imp.err); assertNoStackTrace(imp.err)

            val remoteScan = spawnCli("scan", "--data=$data", "--music=$music")
            assertEquals(1, remoteScan.code); assertTrue("running" in remoteScan.err, remoteScan.err); assertNoStackTrace(remoteScan.err)

            // serve waits for a held lock, logs one line, then gives up with a plain sentence.
            val waited = cli("serve", "--data=$data", "--music=$music", serveLockWaitMillis = 300)
            assertEquals(1, waited.code)
            assertTrue("Waiting" in waited.err && "still running" in waited.err, waited.err)
            assertNoStackTrace(waited.err)
        }

        // serve acquires the lock if the previous holder stops within the wait window.
        val holder = tryServerLock(data)!!
        thread { Thread.sleep(200); holder.close() }
        val waitErr = ByteArrayOutputStream()
        acquireServeLock(data, PrintStream(waitErr, true, StandardCharsets.UTF_8), waitMillis = 5_000).use { }
        assertTrue("Waiting" in waitErr.toString(StandardCharsets.UTF_8))

        // An IOException on server.lock warns and lets serve proceed.
        val brokenDir = root.resolve("broken-lock").also { Files.createDirectories(it.resolve("server.lock")) }
        acquireServeLock(brokenDir, PrintStream(ByteArrayOutputStream()), waitMillis = 500).use { }

        // Wrong import password prints a plain message with no stack trace.
        val remote = fileContext(root.resolve("remote"))
        remote.users.create("someone", "right-pass", false)
        val srv = embeddedServer(CIO, port = 0, host = "127.0.0.1") { dulcetModule(remote) }.start(wait = false)
        try {
            val port = runBlocking { srv.engine.resolvedConnectors().first().port }
            val local = fileContext(root.resolve("local")).also { it.users.create("me", "local-pass", false); it.close(); it.db.close() }
            val bad = cli("import", "navidrome", "--data=${local.config.dataFolder}", "--music=${local.config.musicFolder}", "--url=http://127.0.0.1:$port", "--user=someone", "--password=wrong", "--into=me")
            assertEquals(1, bad.code)
            assertTrue("Wrong username or password" in bad.err, bad.err)
            assertNoStackTrace(bad.err)
        } finally {
            srv.stop(100, 1000); remote.close(); remote.db.close()
        }
        root.toFile().deleteRecursively()
    }

    @Test
    fun versionMismatchNeverMigratesHelpTextAndCleanErrors() {
        val root = createTempDirectory("dulcet-admin-help")
        val data = root.resolve("data")
        val dbFile = data.resolve("dulcet.db")
        Db.open(dbFile).use { it.write { execute("PRAGMA user_version = ${Schema.VERSION - 1}") } }

        for (args in listOf(arrayOf("user", "list", "--data=$data"), arrayOf("user", "add", "anna", "--data=$data"))) {
            val res = cli(*args, env = mapOf("DULCET_USER_PASSWORD" to "secret-123"))
            assertEquals(1, res.code)
            assertTrue("schema version" in res.err && "serve" in res.err, res.err)
            assertNoStackTrace(res.err)
        }
        DriverManager.getConnection("jdbc:sqlite:$dbFile").use { c ->
            c.createStatement().use { st -> st.executeQuery("PRAGMA user_version").use { assertTrue(it.next()); assertEquals(Schema.VERSION - 1, it.getInt(1)) } }
            c.createStatement().use { it.execute("PRAGMA user_version = ${Schema.VERSION + 3}") }
        }
        val newer = cli("user", "list", "--data=$data")
        assertEquals(1, newer.code); assertTrue("newer schema version" in newer.err, newer.err); assertNoStackTrace(newer.err)

        // Help text on `user` alone or bad subcommand: exit 2, shows DULCET_USER_PASSWORD & prompt before positional arg.
        for (args in listOf(arrayOf("user"), arrayOf("user", "bogus"))) {
            val res = cli(*args)
            assertEquals(2, res.code); assertNoStackTrace(res.err)
            val envAt = res.err.indexOf("DULCET_USER_PASSWORD")
            val promptAt = res.err.indexOf("prompt")
            val argAt = res.err.indexOf("argument")
            assertTrue(envAt in 0 until argAt && promptAt in 0 until argAt, res.err)
        }

        // No terminal and no variable -> one plain sentence, exit 2.
        val fresh = root.resolve("fresh")
        val noTty = cli("user", "add", "anna", "--data=$fresh", promptPassword = null)
        assertEquals(2, noTty.code); assertEquals(1, noTty.err.trim().lines().size, noTty.err); assertNoStackTrace(noTty.err)

        // Interactive prompt works on a fresh folder; file I/O errors give a readable message, not a bare path.
        assertEquals(0, cli("user", "add", "anna", "--admin", "--data=$fresh", promptPassword = { "typed-secret" }).code)
        // A key can be made before the server has ever started.
        assertTrue(cli("user", "token", "anna", "--data=$fresh").out.startsWith("dulcet_pat_"))
        val blocked = root.resolve("not-a-dir").also { Files.writeString(it, "x") }
        val ioErr = cli("user", "add", "bob", "--data=${blocked.resolve("sub")}", env = mapOf("DULCET_USER_PASSWORD" to "pw"))
        assertEquals(1, ioErr.code)
        assertTrue(ioErr.err.trim() != blocked.resolve("sub").toString() && ioErr.err.isNotBlank(), ioErr.err)
        assertNoStackTrace(ioErr.err)
        root.toFile().deleteRecursively()
    }
}
