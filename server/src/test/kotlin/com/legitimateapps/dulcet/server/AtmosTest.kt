package com.legitimateapps.dulcet.server

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.*

/**
 * Dolby Atmos copies: kept in a folder of their own, each attached to the stereo song it is a mix of.
 * The library holds the stereo song only, and the Atmos file is sent only to an app that asks for it.
 */
class AtmosTest {
    private val root = createTempDirectory("dulcet-atmos")
    private val music = root.resolve("music").also(Files::createDirectories)
    private val atmos = root.resolve("atmos").also(Files::createDirectories)

    /** ffmpeg cannot write Atmos, so E-AC-3 files are reported as Atmos unless their name says "plain". */
    private val ffprobe = root.resolve("ffprobe").also { script ->
        Files.writeString(
            script,
            """
            #!/bin/sh
            case "$*" in *plain*) exec "${Fixtures.ffprobe}" "$@" ;; esac
            "${Fixtures.ffprobe}" "$@" | sed -e 's/"codec_name": "eac3",/& "profile": "Dolby Digital Plus + Dolby Atmos",/'
            """.trimIndent() + "\n",
        )
        script.toFile().setExecutable(true)
    }

    private fun eac3(file: Path, title: String, artist: String = "Ada", album: String = "Blue", track: Int = 1, seconds: Double = 1.0) {
        Files.createDirectories(file.parent)
        val process = ProcessBuilder(
            Fixtures.ffmpeg, "-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi", "-i", "sine=frequency=440:duration=$seconds", "-ac", "6", "-c:a", "eac3", "-b:a", "384k",
            "-metadata", "title=$title", "-metadata", "artist=$artist", "-metadata", "album=$album", "-metadata", "track=$track", "-f", "mp4", file.toString(),
        ).redirectErrorStream(true).start()
        val output = process.inputStream.readBytes().decodeToString()
        check(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
    }

    private fun flac(title: String, track: Int, artist: String = "Ada", album: String = "Blue", seconds: Double = 1.0) =
        Fixtures.track(music.resolve("$artist/$album/%02d.flac".format(track)), seconds, mapOf("title" to title, "artist" to artist, "album" to album, "track" to "$track"))

    private fun server(folder: Path? = atmos): ServerContext = ServerContext(
        Config(
            musicFolder = music, dataFolder = Files.createTempDirectory(root, "data"), port = 0, bind = "127.0.0.1",
            ffmpeg = Fixtures.ffmpeg, ffprobe = ffprobe.toString(), lrclibUrl = null, scanOnStart = false,
            discover = com.legitimateapps.dulcet.server.discover.DiscoverSettings(enabled = false), atmosFolder = folder,
        ),
        com.legitimateapps.dulcet.server.db.Db.temporary(), null,
    ).also {
        it.scanner.scan()
        it.users.create("alice", "pw", isAdmin = true)
    }

    private fun ServerContext.id(title: String) = db.read { string("SELECT id FROM track WHERE title=?", title) } ?: error("no song $title")
    private suspend fun HttpClient.song(id: String) = rest("getSong", "alice", "pw", "id" to id)["song"]!!.jsonObject
    private fun JsonObject.isAtmos() = this["atmos"]?.jsonPrimitive?.boolean == true

    private val plays = """{"containers":["mp4","m4a"],"audioCodecs":["eac3"],"protocols":["http"],"maxAudioChannels":16}"""
    private val stereo = """{"containers":["flac"],"audioCodecs":["flac"],"protocols":["http"],"maxAudioChannels":2}"""
    private val mp3 = """"transcodingProfiles":[{"container":"mp3","audioCodec":"mp3","protocol":"http","maxAudioChannels":2}]"""
    private suspend fun HttpClient.decide(id: String, profile: String): JsonObject {
        val text = post("/rest/getTranscodeDecision?u=alice&p=pw&v=1.16.1&c=test&f=json&mediaType=song&mediaId=$id") {
            contentType(ContentType.Application.Json); setBody(profile)
        }.bodyAsText()
        return Json.parseToJsonElement(text).jsonObject["subsonic-response"]!!.jsonObject["transcodeDecision"]!!.jsonObject
    }
    private fun JsonObject.codec() = this["sourceStream"]!!.jsonObject["codec"]!!.jsonPrimitive.content
    private fun JsonObject.rendition() = this["rendition"]?.jsonPrimitive?.content
    private suspend fun HttpClient.bytes(method: String, id: String, extra: String = "", range: String? = null): HttpResponse =
        get("/rest/$method?u=alice&p=pw&v=1.16.1&c=test&f=json&id=$id$extra") { range?.let { header("Range", it) } }

    @Test
    fun anAtmosCopyMarksItsSongAndAddsNothingToTheLibrary() = testApplication {
        flac("First", 1); flac("Second", 2)
        eac3(atmos.resolve("anything/one.m4a"), "First")
        val ctx = server()
        application { dulcetModule(ctx) }
        assertTrue(client.song(ctx.id("First")).isAtmos())
        assertFalse(client.song(ctx.id("Second")).isAtmos())
        assertEquals("flac", client.song(ctx.id("First"))["suffix"]!!.jsonPrimitive.content)
        assertEquals(listOf(2L, 1L, 1L), listOf("track", "album", "artist").map { table -> ctx.db.read { long("SELECT COUNT(*) FROM $table") } })
        val album = client.rest("getAlbum", "alice", "pw", "id" to ctx.db.read { string("SELECT id FROM album")!! })["album"]!!.jsonObject
        assertEquals(listOf(true, false), album["song"]!!.jsonArray.map { it.jsonObject.isAtmos() })
        val found = client.rest("search3", "alice", "pw", "query" to "First")["searchResult3"]!!.jsonObject["song"]!!.jsonArray
        assertEquals(listOf(true), found.map { it.jsonObject.isAtmos() })
    }

    @Test
    fun theAtmosFileIsChosenOnlyWhenTheAppAsksAndCanPlayIt() = testApplication {
        flac("First", 1); flac("Second", 2)
        eac3(atmos.resolve("one.m4a"), "First")
        val ctx = server()
        application { dulcetModule(ctx) }
        val first = ctx.id("First")
        val asked = client.decide(first, """{"atmos":true,"directPlayProfiles":[$stereo,$plays],$mp3}""")
        assertEquals(listOf<Any?>(true, "atmos", "eac3"), listOf(asked["canDirectPlay"]!!.jsonPrimitive.boolean, asked.rendition(), asked.codec()))
        for ((why, profile) in mapOf(
            "not asked" to """{"directPlayProfiles":[$stereo,$plays],$mp3}""",
            "switched off" to """{"atmos":false,"directPlayProfiles":[$stereo,$plays],$mp3}""",
            "cannot play it" to """{"atmos":true,"directPlayProfiles":[$stereo],$mp3}""",
        )) {
            val answer = client.decide(first, profile)
            assertEquals(listOf<Any?>(true, null, "flac"), listOf(answer["canDirectPlay"]!!.jsonPrimitive.boolean, answer.rendition(), answer.codec()), why)
        }
        // A data cap under the Atmos file's rate falls back to the stereo song, as if Atmos were off.
        val capped = client.decide(first, """{"atmos":true,"maxAudioBitrate":128000,"directPlayProfiles":[$stereo,$plays],$mp3}""")
        assertEquals(listOf<Any?>(null, "flac"), listOf(capped.rendition(), capped.codec()))
        val other = client.decide(ctx.id("Second"), """{"atmos":true,"directPlayProfiles":[$stereo,$plays],$mp3}""")
        assertEquals(listOf<Any?>(null, "flac"), listOf(other.rendition(), other.codec()))
    }

    @Test
    fun theAtmosFileIsSentOnlyByItsName() = testApplication {
        flac("First", 1); flac("Second", 2)
        val file = atmos.resolve("one.m4a").also { eac3(it, "First") }
        val ctx = server()
        application { dulcetModule(ctx) }
        val first = ctx.id("First")
        val expected = Files.readAllBytes(file)
        val whole = client.bytes("stream", first, "&format=raw&rendition=atmos")
        assertEquals(HttpStatusCode.OK, whole.status)
        assertEquals("audio/mp4", whole.contentType()?.withoutParameters()?.toString())
        assertContentEquals(expected, whole.readRawBytes())
        val part = client.bytes("stream", first, "&format=raw&rendition=atmos", range = "bytes=100-199")
        assertEquals(HttpStatusCode.PartialContent, part.status)
        assertContentEquals(expected.copyOfRange(100, 200), part.readRawBytes())
        assertContentEquals(expected, client.bytes("download", first, "&rendition=atmos").readRawBytes())
        val plain = Files.readAllBytes(music.resolve("Ada/Blue/01.flac"))
        assertContentEquals(plain, client.bytes("stream", first, "&format=raw").readRawBytes())
        assertContentEquals(plain, client.bytes("download", first).readRawBytes())
        for (method in listOf("stream", "download")) {
            val missing = client.bytes(method, ctx.id("Second"), "&format=raw&rendition=atmos").bodyAsText()
            assertTrue("\"code\":70" in missing.replace(" ", ""), missing.take(200))
        }
        Files.delete(file)
        val gone = client.bytes("stream", first, "&format=raw&rendition=atmos").bodyAsText()
        assertTrue("\"code\":70" in gone.replace(" ", ""), gone.take(200))
    }

    @Test
    fun onlyTheSameRecordingIsAttached() = testApplication {
        flac("First", 1); flac("Long", 2); flac("Night (Live)", 3); flac("Plain", 4); flac("Shared", 5)
        flac("Shared", 1, artist = "Bea", album = "Red")
        eac3(atmos.resolve("a.m4a"), "First (Dolby Atmos)", album = "Blue (Dolby Atmos)", track = 7)
        eac3(atmos.resolve("b.m4a"), "Long", track = 2, seconds = 40.0)
        eac3(atmos.resolve("c.m4a"), "Night", track = 3)
        eac3(atmos.resolve("plain.m4a"), "Plain", track = 4)
        eac3(atmos.resolve("e.m4a"), "Shared", artist = "Bea", album = "Red")
        eac3(atmos.resolve("f.m4a"), "Nowhere", artist = "Nobody", album = "None")
        val ctx = server()
        application { dulcetModule(ctx) }
        val marked = ctx.db.read { query("SELECT id,title,artist FROM track ORDER BY artist,track_no") { Triple(it.string("id"), it.string("title"), it.string("artist")) } }
            .filter { client.song(it.first).isAtmos() }.map { it.second to it.third }
        assertEquals(listOf("First" to "Ada", "Shared" to "Bea"), marked)
    }

    @Test
    fun aCopyIsFollowedAsFilesComeAndGo() = testApplication {
        flac("First", 1)
        val ctx = server()
        application { dulcetModule(ctx) }
        val id = ctx.id("First")
        assertFalse(client.song(id).isAtmos())
        // The music itself is unchanged both times: a new Atmos file is noticed all the same.
        val file = atmos.resolve("late.m4a").also { eac3(it, "First") }
        ctx.scanner.scan(force = false)
        assertTrue(client.song(id).isAtmos())
        Files.delete(file)
        ctx.scanner.scan(force = false)
        assertFalse(client.song(id).isAtmos())
        assertEquals(id, ctx.id("First"))
    }

    @Test
    fun aMissingFolderDropsNothingAndNoFolderMeansNoAtmos() = testApplication {
        flac("First", 1)
        eac3(atmos.resolve("one.m4a"), "First")
        val ctx = server()
        application { dulcetModule(ctx) }
        val id = ctx.id("First")
        // An unmounted disk looks like a missing folder; the copies it held are not forgotten.
        Files.move(atmos, root.resolve("away"))
        ctx.scanner.scan()
        Files.move(root.resolve("away"), atmos)
        assertTrue(client.song(id).isAtmos())
        assertFalse(server(folder = null).let { plain -> plain.db.read { long("SELECT COUNT(*) FROM track") } != 1L })
    }

    @Test
    fun anAtmosSongInTheLibraryItselfSaysSo() = testApplication {
        eac3(music.resolve("Ada/Blue/01.m4a"), "Only")
        eac3(music.resolve("Ada/Blue/02 plain.m4a"), "Surround", track = 2)
        val ctx = server()
        application { dulcetModule(ctx) }
        assertTrue(client.song(ctx.id("Only")).isAtmos())
        assertFalse(client.song(ctx.id("Surround")).isAtmos())
        val extensions = client.get("/rest/getOpenSubsonicExtensions?f=json").bodyAsText()
        assertTrue("\"dulcetAtmos\"" in extensions, extensions)
    }
}
