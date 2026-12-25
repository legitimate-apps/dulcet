package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.media.FlacsAhead
import com.legitimateapps.dulcet.server.media.OutputFormat
import com.legitimateapps.dulcet.server.media.SourceIdentity
import com.legitimateapps.dulcet.server.media.transcodeFile
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class FlacsAheadTest {
    private val root = createTempDirectory("flacs-ahead")
    private val music = Files.createDirectories(root.resolve("music")).toRealPath()
    private val data = Files.createDirectories(root.resolve("data"))
    private val calls = root.resolve("calls")
    private val http = HttpClient.newHttpClient()

    private fun wrapper(extra: String = ""): Path {
        val script = root.resolve("ffmpeg")
        Files.writeString(
            script,
            "#!/bin/sh\nprev=''\nfor a; do if [ \"\$prev\" = -i ]; then src=\"\$a\"; fi; prev=\"\$a\"; done\necho \"\$src\" >> '$calls'\n$extra\nexec '${Fixtures.ffmpeg}' \"\$@\"\n",
        )
        script.toFile().setExecutable(true)
        return script
    }

    private fun open(ffmpeg: Path = wrapper()): ServerContext {
        val config = Config(
            musicFolder = music, dataFolder = data, scanOnStart = false, port = 0, bind = "127.0.0.1",
            ffmpeg = ffmpeg.toString(), ffprobe = Fixtures.ffprobe, lrclibUrl = null,
            discover = com.legitimateapps.dulcet.server.discover.DiscoverSettings(enabled = false),
        )
        return ServerContext(config, Db.open(data.resolve("library.db")))
    }

    private fun serve(ctx: ServerContext, test: (String) -> Unit) {
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) { dulcetModule(ctx) }.start(wait = false)
        try {
            val port = runBlocking { server.engine.resolvedConnectors().first().port }
            test("http://127.0.0.1:$port")
        } finally {
            server.stop(100, 1000)
        }
    }

    private fun get(url: String, range: String? = null): HttpResponse<ByteArray> {
        val req = HttpRequest.newBuilder(URI(url)).GET().apply { range?.let { header("Range", it) } }.build()
        return http.send(req, HttpResponse.BodyHandlers.ofByteArray())
    }

    private fun postJson(url: String, body: String): HttpResponse<String> {
        val req = HttpRequest.newBuilder(URI(url)).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build()
        return http.send(req, HttpResponse.BodyHandlers.ofString())
    }

    private fun mka(file: Path, title: String) {
        Files.createDirectories(file.parent)
        val p = ProcessBuilder(
            Fixtures.ffmpeg, "-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi",
            "-i", "sine=frequency=440:duration=0.4", "-c:a", "flac", "-metadata", "title=$title",
            "-f", "matroska", file.toString(),
        ).redirectErrorStream(true).start()
        val out = p.inputStream.readBytes().decodeToString()
        check(p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0) { out }
    }

    private fun loggedCalls(): List<String> =
        if (Files.exists(calls)) Files.readAllLines(calls).also { Files.delete(calls) } else emptyList()

    private fun flacSamples(bytes: ByteArray): Long =
        ByteBuffer.wrap(bytes, 0, 42).getLong(18) and 0xfffffffffL

    private fun awaitThat(what: String, condition: () -> Boolean) {
        val until = System.nanoTime() + 60_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < until) { "Timed out: $what" }
            Thread.sleep(10)
        }
    }

    @Test
    fun wavPackIsReadyAfterScanAndRangeRequestFindsItWithoutFfmpeg() {
        val wv = music.resolve("rare/song.wv")
        Fixtures.track(wv, 0.5, mapOf("title" to "Rare", "artist" to "Ada", "album" to "One"))
        Fixtures.track(music.resolve("played/a.mp3"), 0.4, mapOf("title" to "Mp3", "artist" to "Ada", "album" to "One"))
        Fixtures.track(music.resolve("played/b.flac"), 0.4, mapOf("title" to "Flac", "artist" to "Ada", "album" to "One"))
        Fixtures.track(music.resolve("played/c.m4a"), 0.4, mapOf("title" to "M4a", "artist" to "Ada", "album" to "One"))
        mka(music.resolve("atmos/mix.mka"), "Atmos")

        val ctx = open()
        try {
            ctx.users.create("alice", "pw", false)
            ctx.scanner.scan()
            val atmosId = ctx.db.read { string("SELECT id FROM track WHERE title='Atmos'")!! }
            ctx.db.write { execute("INSERT INTO track_profile VALUES(?,'Dolby Digital Plus + Dolby Atmos')", atmosId) }
            val wvId = ctx.db.read { string("SELECT id FROM track WHERE title='Rare'")!! }
            val expected = transcodeFile(ctx.transcodeCache, wv.toRealPath(), SourceIdentity.read(wv), OutputFormat.FLAC, 0, null).path

            ctx.startFlacsAhead()
            ctx.scanner.scan(force = false)
            awaitThat("WavPack FLAC ready") { Files.exists(expected) }
            assertTrue(FlacsAhead(ctx) { false }.pass())
            val made = loggedCalls()
            assertEquals(1, made.size, "Only the WavPack song should be converted: $made")
            assertTrue(made.single().endsWith("song.wv"))

            serve(ctx) { base ->
                val profile = """{"directPlayProfiles":[{"containers":["mp3","mp4","wav","flac","ogg","aac"],"protocols":["http"]}],"transcodingProfiles":[{"container":"flac","audioCodec":"flac","protocol":"http","maxAudioChannels":2}]}"""
                val decision = postJson("$base/rest/getTranscodeDecision?u=alice&p=pw&v=1.16.1&c=t&f=json&mediaType=song&mediaId=$wvId", profile).body()
                val params = Json.parseToJsonElement(decision).jsonObject["subsonic-response"]!!.jsonObject["transcodeDecision"]!!.jsonObject["transcodeParams"]!!.jsonPrimitive.content

                for (url in listOf(
                    "$base/rest/getTranscodeStream?u=alice&p=pw&v=1.16.1&c=t&mediaType=song&mediaId=$wvId&transcodeParams=$params",
                    "$base/rest/stream?u=alice&p=pw&v=1.16.1&c=t&id=$wvId&format=flac",
                )) {
                    val response = get(url, range = "bytes=0-63")
                    assertEquals(206, response.statusCode(), url)
                    assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("audio/flac"))
                    val bytes = response.body()
                    assertEquals(64, bytes.size)
                    assertEquals("fLaC", bytes.decodeToString(0, 4))
                    assertTrue(flacSamples(bytes) > 0, "FLAC header must carry sample count")
                }
                assertEquals(emptyList(), loggedCalls(), "Player range requests must not invoke ffmpeg")
            }
        } finally {
            ctx.close(); ctx.db.close()
        }
    }

    @Test
    fun requestDuringMakingWaitsForItWithoutSecondFfmpeg() {
        val wv = music.resolve("rare/wait.wv")
        Fixtures.track(wv, 0.5, mapOf("title" to "Wait", "artist" to "Ada", "album" to "One"))
        val started = root.resolve("started")
        val ctx = open(wrapper("touch '$started'\nsleep 0.6"))
        try {
            ctx.users.create("alice", "pw", false)
            ctx.scanner.scan()
            val id = ctx.db.read { string("SELECT id FROM track WHERE title='Wait'")!! }

            serve(ctx) { base ->
                val ahead = FlacsAhead(ctx) { false }
                val worker = thread(isDaemon = true) { ahead.pass() }
                awaitThat("ffmpeg started by FlacsAhead") { Files.exists(started) }

                val ranged = CompletableFuture.supplyAsync { get("$base/rest/stream?u=alice&p=pw&v=1.16.1&c=t&id=$id&format=flac", range = "bytes=0-63") }
                val plain = CompletableFuture.supplyAsync { get("$base/rest/stream?u=alice&p=pw&v=1.16.1&c=t&id=$id&format=flac") }
                val r1 = ranged.get(30, TimeUnit.SECONDS)
                val r2 = plain.get(30, TimeUnit.SECONDS)
                worker.join(30_000)

                assertEquals(206, r1.statusCode())
                assertEquals(200, r2.statusCode())
                val part = r1.body()
                val full = r2.body()
                assertEquals("fLaC", part.decodeToString(0, 4))
                assertTrue(flacSamples(full) > 0)
                assertContentEquals(part, full.copyOfRange(0, 64))
                assertEquals(1, loggedCalls().size, "In-flight making and concurrent requests must share one ffmpeg")
            }
        } finally {
            ctx.close(); ctx.db.close()
        }
    }

    @Test
    fun roomShareNewestFirstAndSweptIsNotRemadeAheadUntilSourceChanges() {
        for (name in listOf("old", "mid", "new")) {
            Fixtures.track(music.resolve("$name.wv"), 0.4, mapOf("title" to name, "artist" to "Ada", "album" to name))
        }
        val ffmpeg = wrapper()
        open(ffmpeg).use { ctx ->
            try {
                ctx.scanner.scan()
                ctx.db.write {
                    execute("UPDATE track SET created=1 WHERE title='old'")
                    execute("UPDATE track SET created=2 WHERE title='mid'")
                    execute("UPDATE track SET created=3 WHERE title='new'")
                }
                // Limit 3_000 -> share 1_000: allows only the newest song, then stops before the second.
                assertTrue(FlacsAhead(ctx, cacheLimit = 3_000L) { false }.pass())
                assertEquals(listOf("new.wv"), loggedCalls().map { Path.of(it).fileName.toString() })

                // Sweep deletes the FLAC while leaving the .ahead-<key> mark behind.
                ctx.mp3Cache.sweep(ctx.transcodeCache, limit = 0)
            } finally {
                ctx.db.close()
            }
        }
        // Reopen on the same data folder: new.wv is not remade ahead; mid and old are made newest first.
        open(ffmpeg).use { ctx ->
            try {
                assertTrue(FlacsAhead(ctx) { false }.pass())
                assertEquals(listOf("mid.wv", "old.wv"), loggedCalls().map { Path.of(it).fileName.toString() })

                // A changed source gets a new key and no mark, so it is made ahead again.
                Fixtures.track(music.resolve("new.wv"), 0.5, mapOf("title" to "new", "artist" to "Ada", "album" to "new"))
                assertTrue(FlacsAhead(ctx) { false }.pass())
                assertEquals(listOf("new.wv"), loggedCalls().map { Path.of(it).fileName.toString() })
            } finally {
                ctx.db.close()
            }
        }
    }

    @Test
    fun missingDriveRecoversAndPausesAtLeastAsLongAsConversion() {
        for (i in 1..2) Fixtures.track(music.resolve("$i.wv"), 0.4, mapOf("title" to "S$i", "artist" to "Ada", "album" to "A$i"))
        open(wrapper("sleep 0.25")).use { ctx ->
            try {
                ctx.scanner.scan()
                val away = root.resolve("away")
                Files.move(music, away); Files.createDirectory(music)
                assertFalse(FlacsAhead(ctx) { false }.pass())
                assertEquals(emptyList(), loggedCalls())

                Files.delete(music); Files.move(away, music)
                val started = System.nanoTime()
                assertTrue(FlacsAhead(ctx) { false }.pass())
                val elapsedMillis = (System.nanoTime() - started) / 1_000_000L
                assertEquals(2, loggedCalls().size)
                assertTrue(elapsedMillis >= 700, "Expected >= 700 ms (2 conversions + pause >= conversion), got $elapsedMillis ms")
            } finally {
                ctx.db.close()
            }
        }
    }
}
