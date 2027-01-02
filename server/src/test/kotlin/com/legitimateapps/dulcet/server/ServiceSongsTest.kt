package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.streaming.AskedAlbum
import com.legitimateapps.dulcet.server.streaming.AskedSong
import com.legitimateapps.dulcet.server.streaming.ServiceSong
import com.legitimateapps.dulcet.server.streaming.text
import com.legitimateapps.dulcet.server.v1.j
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class ServiceSongsTest {
    private class Station(val ctx: ServerContext, val assistant: FakeMusicAssistant, val client: HttpClient, val user: String) {
        fun song(track: String, instance: String = "tidal-a") = ctx.serviceSongs.keep(ServiceSong(
            "", user, "tidal", "$instance://track/$track", track, "artist", "", 100.0, null, null, null, false, null,
        ))
        suspend fun play(id: String, ahead: Boolean = false) = client.get("/rest/stream?u=listener&p=password&v=1.16.1&c=test&f=json&id=$id") { if (ahead) header("Purpose", "prefetch") }
        suspend fun errorCode(id: String) = client.rest("stream", "listener", "password", "id" to id)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int
    }

    private fun station(routes: List<ClientRoute> = emptyList(), block: suspend Station.() -> Unit) {
        val root = createTempDirectory("service-songs")
        try {
            FakeMusicAssistant().use { assistant ->
                val config = Config(root, root, 0, "127.0.0.1", Fixtures.ffmpeg, Fixtures.ffprobe, null, musicAssistant = assistant.settings, routes = routes)
                Db.temporary().use { db -> ServerContext(config, db).use { ctx ->
                    val user = ctx.users.create("listener", "password", false)
                    testApplication {
                        application {
                            if (routes.isEmpty()) routing { ctx.restApi().install(this); ctx.serviceSongs.services!!.install(this) }
                            else dulcetModule(ctx)
                        }
                        assistant.connect(ctx)
                        Station(ctx, assistant, client, user.id).block()
                    }
                } }
            }
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun `the phone opens the public route the listener can use and returns there`() = station(listOf(
        ClientRoute("home", "https://home.test/music"),
        ClientRoute("admin", "https://admin.test", role = "public", audience = "admin"),
        ClientRoute("away", "https://away.test/listen", role = "public"),
    )) {
        val state = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("https://internal.test/setup_flow/callback/1".toByteArray())
        val page = j("flow_id" to "one", "type" to "external", "url" to "https://service.test/?state=$state")
        assistant.setup = { command, _ -> if (command in setOf("config/providers/setup", "config/flows/get")) 200 to page.toString() else null }
        val reply = client.get("https://localhost/music/rest/connectDulcetStreaming?u=listener&p=password&v=1.16.1&c=test&f=json&service=tidal") { header("Host", "home.test") }
        val step = Json.parseToJsonElement(reply.bodyAsText()).jsonObject.getValue("subsonic-response").jsonObject.getValue("dulcetStreamingStep").jsonObject
        val short = step.text("shortUrl")!!
        assertTrue(short.startsWith("https://away.test/listen/streaming/open/"))
        val target = step.text("url")!!
        assertTrue(target in client.get(short.replace("away.test", "localhost")) { header("Host", "away.test") }.bodyAsText())
        val callback = java.util.Base64.getUrlDecoder().decode(target.substringAfter("state=")).decodeToString()
        assertTrue(callback.startsWith("https://away.test/listen/streaming/callback/"))
        assertEquals(HttpStatusCode.OK, client.get(callback.replace("away.test", "localhost")) { header("Host", "away.test") }.status)
    }

    @Test fun `a scanned sign-in belongs to one person and expires when they change steps`() = station {
        val other = ctx.users.create("second", "password", false)
        ctx.db.write {
            for (id in listOf(user, other.id)) execute("INSERT OR REPLACE INTO api_profile(user_id,display_name) VALUES(?, 'Family')", id)
        }
        var page = j("flow_id" to "sign-in", "type" to "external", "url" to "https://music.example/", "copy_text" to "1234")
        assistant.setup = { command, _ -> if (command in setOf("config/providers/setup", "config/flows/get")) 200 to page.toString() else null }
        val services = ctx.serviceSongs.services!!
        var now = System.currentTimeMillis()
        services.ticketTime = { now }
        val first = services.connect(user, "tidal", "https://home.example/music")
        val short = first.text("shortUrl")!!
        assertEquals(short, services.step(user, "sign-in", "https://home.example/music").text("shortUrl"))
        val path = short.removePrefix("https://home.example/music")
        assertTrue(path.startsWith("/streaming/open/"))
        repeat(2) {
            val html = client.get(path).bodyAsText()
            assertTrue("Family (listener)" in html && "1234" in html && "https://music.example/" in html)
        }
        now += 6 * 60_000L
        val fresh = services.step(user, "sign-in", "https://home.example/music").text("shortUrl")!!.removePrefix("https://home.example/music")
        assertNotEquals(path, fresh)
        assertEquals(HttpStatusCode.OK, client.get(path).status)
        now += 4 * 60_000L
        assertTrue("Scan" in client.get(path).bodyAsText())
        assertEquals(HttpStatusCode.OK, client.get(fresh).status)
        page = j("type" to "progress")
        services.step(user, "sign-in", "https://home.example/music")
        assertEquals(HttpStatusCode.NotFound, client.get(fresh).status)
    }

    @Test fun `a phone can correct a rejected key but cannot answer the next question with its ticket`() = station {
        val key = "soloist_api_key"
        fun form(field: String, error: String? = null) = j("flow_id" to "paste", "type" to "form", "step_id" to field,
            "entries" to listOf(j("key" to field, "required" to true, "type" to "secure_string", "help_link" to "https://service.test/")),
            "errors" to j(field to error))
        var page = form(key)
        val sent = mutableListOf<String?>()
        assistant.setup = { command, args -> when (command) {
            "config/providers/setup", "config/flows/get" -> 200 to page.toString()
            "config/flows/submit" -> {
                sent += args.getValue("values").jsonObject.text(key)
                page = if (sent.size == 1) form(key, "soloist_api_key_invalid") else form("password")
                200 to page.toString()
            }
            else -> null
        } }
        val services = ctx.serviceSongs.services!!
        val path = services.connect(user, "spotify", "").text("shortUrl")!!
        assertTrue("https://developer.spotify.com/" in client.get(path).bodyAsText())
        suspend fun send(value: String) = client.post(path) { setBody(FormDataContent(Parameters.build { append("answer", value) })) }
        assertTrue("Copy the entire key" in send("partial").bodyAsText())
        assertEquals(HttpStatusCode.OK, send("complete").status)
        assertEquals(HttpStatusCode.NotFound, send("again").status)
        assertEquals(listOf<String?>("partial", "complete"), sent)
        assertNull(services.step(user, "paste", "").text("shortUrl"))
    }

    @Test fun `two performers on a compilation get their own recordings of the same title`() = station {
        fun item(id: String, artist: String, track: Int) = j("name" to "Home", "artists" to listOf(j("name" to artist)),
            "provider_mappings" to listOf(j("provider_instance" to "tidal-a", "item_id" to id)), "track_number" to track, "disc_number" to 1, "duration" to 180)
        assistant.setup = { command, _ -> when (command) {
            "music/search" -> 200 to j("albums" to listOf(item("album", "Various", 0))).toString()
            "music/albums/album_tracks" -> 200 to listOf(item("a", "First", 1), item("b", "Second", 2), item("c", "First", 3)).toString()
            else -> null
        } }
        val rows = listOf(AskedSong("two", "Second", "Home", null, null), AskedSong("three", "First", "Home", null, null, track = 3))
        val answer = ctx.serviceSongs.look(user, rows, AskedAlbum("Home", "Various", 3))
        assertEquals(listOf("b", "c"), answer.found.map { it.second.uri.substringAfterLast('/') })
        val other = AskedSong("one", "Another", "Home", 180, null, disc = 1, track = 1)
        suspend fun match(song: AskedSong) = ctx.serviceSongs.look(user, listOf(song), AskedAlbum("Home", "Various", 3)).found
        assertTrue(match(other.copy(disc = null)).isEmpty())
        assertTrue(match(other.copy(seconds = 200)).isEmpty())
        assertEquals("a", match(other).single().second.uri.substringAfterLast('/'))
    }

    @Test fun `a late library count cannot bring back listening history after disconnect`() = station {
        val services = ctx.serviceSongs.services!!
        assistant.setup = { command, _ -> if (command == "config/providers") 200 to
            """[{"instance_id":"mine","domain":"apple_music","type":"music","enabled":true,"status":"loaded","access":{"owner":"member"}}]""" else null }
        services.look()
        fun count() = ctx.db.read { long("SELECT COUNT(*) FROM service_taste WHERE user_id=?", user) }
        services.plays(user, mapOf("artist" to 1.0))
        assertEquals(1L, count())
        assistant.setup = { _, _ -> null }
        services.look()
        services.plays(user, mapOf("artist" to 1.0))
        assertEquals(0L, count())
    }

    @Test fun `opening ahead neither starts a restricted song nor takes the current song's place`() = station {
        val first = song("first")
        val next = song("next")
        assertEquals("x".repeat(256), play(first).bodyAsText())
        play(next, ahead = true).bodyAsText()
        assertEquals(1, assistant.plays.size)
        ctx.db.write { execute("UPDATE service_song SET service='soundcloud' WHERE id=?", next) }
        assistant.status = { 409 }
        play(next, ahead = true).bodyAsText()
        assertEquals("x".repeat(256), play(first).bodyAsText())
        assertEquals(listOf("first", "next"), assistant.plays.map { it.substringAfterLast('/') })
    }

    @Test fun `a seek shares the fetch and the last reader releases both fetch and player`() = station {
        val id = song("long")
        assistant.longSong = true
        ctx.db.write { execute("UPDATE service_song SET size=33554432 WHERE id=?", id) }
        suspend fun range(start: Int) = client.get("/rest/stream?u=listener&p=password&v=1.16.1&c=test&id=$id") {
            header("Range", "bytes=$start-${start + 15}")
        }.bodyAsText()
        assertEquals("x".repeat(16), range(0))
        ctx.serviceSongs.expire(System.nanoTime() + 60_000_000_000L)
        assertEquals("x".repeat(16), range(32768))
        assertEquals(1, assistant.reads)
        ctx.serviceSongs.expire(System.nanoTime() + 80_000_000_000L)
        withTimeout(5_000) { while (!assistant.disconnected || assistant.clears.isEmpty()) delay(10) }
    }

    @Test fun `a busy connection makes room without disturbing another on the same service`() = station {
        val first = song("first")
        val other = song("other", "tidal-b")
        assistant.status = { if (it.endsWith("/busy")) 409 else 200 }
        assertEquals("x".repeat(256), play(first).bodyAsText())
        assertEquals("x".repeat(256), play(other).bodyAsText())
        val busy = play(song("busy"))
        assertEquals(HttpStatusCode.TooManyRequests, busy.status)
        assertEquals("service-busy", busy.headers["Dulcet-Reason"])
        assertEquals("x".repeat(256), play(other).bodyAsText())
        assertEquals("x".repeat(256), play(first).bodyAsText())
        assertEquals(listOf("first", "other", "busy", "first"), assistant.plays.map { it.substringAfterLast('/') })
    }

    @Test fun `another device is named only when the service confirms it`() = station {
        assistant.status = { 409 }
        assistant.refusal = """{"translation_key":"provider_stream_held"}"""
        val error = client.rest("stream", "listener", "password", "id" to song("busy"))["error"]!!.jsonObject
        assertEquals("service-playing-elsewhere", error["reason"]!!.jsonPrimitive.content)
        assertTrue(error["message"]!!.jsonPrimitive.content.contains("TIDAL"))
    }

    @Test fun `only a missing recording is a missing song`() = station {
        assistant.status = { 404 }
        assertEquals(70, errorCode(song("gone")))
        assertEquals(1, assistant.plays.size)
        assistant.status = { if (assistant.plays.size == 2) 503 else 200 }
        assertEquals("x".repeat(256), play(song("back")).bodyAsText())
        assertEquals(3, assistant.plays.size)
    }

    @Test fun `a service in trouble has each song tried again before the next one and new songs keep coming`() = station {
        val next = song("next")
        ctx.db.write { execute("INSERT INTO service_pick(user_id,song_id,weight,seen) VALUES(?,?,1,?)", user, next, System.currentTimeMillis()) }
        for (code in listOf(429, 502)) {
            assistant.status = { code }
            val song = song("$code")
            assertEquals(HttpStatusCode.TooManyRequests, play(song).status)
            assertEquals(91, errorCode(song))
        }
        assertEquals(8, assistant.plays.size)
        assertEquals(listOf(next), ctx.serviceSongs.station(user, "discovery", "now", 1, 0, 1, { emptyList() }, { emptyList() }))
        assertTrue(assistant.reloads.isEmpty())
    }

    @Test fun `connections fail independently and each song has its own retry`() = station {
        val first = song("first")
        val other = song("other", "tidal-b")
        assistant.status = { 409 }
        val busy = listOf(first, song("third"), other)
        for (id in busy) assertEquals(HttpStatusCode.TooManyRequests, play(id).status)
        for (id in busy) assertEquals(92, errorCode(id))
        assistant.status = { 401 }
        for (id in listOf(first, other)) assertEquals(95, errorCode(id))
        assertFalse(ctx.serviceSongs.quiet(user, "tidal-b"))
        assertEquals(95, errorCode(song("second")))
        assertTrue(ctx.serviceSongs.quiet(user, "tidal-a"))
        ctx.db.write {
            for (id in listOf(first, other)) execute("INSERT INTO service_pick(user_id,song_id,weight,seen) VALUES(?,?,1,?)", user, id, System.currentTimeMillis())
        }
        assertEquals(listOf(other), ctx.serviceSongs.station(user, "discovery", "now", 1, 0, 2, { emptyList() }, { emptyList() }))
    }

    @Test fun `two different songs refused at sign-in have their connection checked`() = station {
        assistant.status = { 401 }
        val first = song("first")
        repeat(2) { assertEquals(95, errorCode(first)) }
        assertTrue(assistant.reloads.isEmpty())
        assertEquals(95, errorCode(song("second")))
        withTimeout(5_000) { while (assistant.reloads.isEmpty()) delay(10) }
        assertEquals(listOf("tidal-a"), assistant.reloads.toList())
    }

    @Test fun `a connection given to someone else never gets a play request`() = station {
        assistant.owner = "another"
        assertEquals(95, errorCode(song("first")))
        assertTrue(assistant.plays.isEmpty())
    }

    @Test fun `a substitute account is refused before the first request and again when sound arrives`() = station {
        assistant.provider = { "another" }
        assertEquals(95, errorCode(song("first")))
        assertEquals(1, assistant.clears.size)
        assertEquals(0, assistant.reads)
        assistant.provider = { if (assistant.reads == 0) it else "another" }
        val next = song("next")
        ctx.db.write { execute("UPDATE service_song SET size=256 WHERE id=?", next) }
        assertEquals(95, errorCode(next))
        assertEquals(2, assistant.clears.size)
        assertEquals(2, assistant.plays.size)
        assertEquals(1, assistant.reads)
    }

    @Test fun `a song moved to a different connection leaves the old stream behind`() = station {
        val id = song("moved")
        assertEquals("x".repeat(256), play(id).bodyAsText())
        ctx.db.write { execute("UPDATE service_song SET uri='tidal-b://track/moved' WHERE id=?", id) }
        assertEquals("x".repeat(256), play(id).bodyAsText())
        assertEquals(listOf("tidal-a://track/moved", "tidal-b://track/moved"), assistant.plays.toList())
    }
}
