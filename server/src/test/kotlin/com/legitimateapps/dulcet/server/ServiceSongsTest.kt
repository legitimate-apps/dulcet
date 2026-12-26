package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.streaming.ServiceSong
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class ServiceSongsTest {
    private class Station(val ctx: ServerContext, val assistant: FakeMusicAssistant, val client: HttpClient, val user: String) {
        fun song(track: String, instance: String = "tidal-a") = ctx.serviceSongs.keep(ServiceSong(
            "", user, "tidal", "$instance://track/$track", track, "artist", "", 100.0, null, null, null, false, null,
        ))
        suspend fun play(id: String) = client.get("/rest/stream?u=listener&p=password&v=1.16.1&c=test&f=json&id=$id")
    }

    private fun station(block: suspend Station.() -> Unit) {
        val root = createTempDirectory("service-songs")
        try {
            FakeMusicAssistant().use { assistant ->
                val config = Config(root, root, 0, "127.0.0.1", Fixtures.ffmpeg, Fixtures.ffprobe, null, musicAssistant = assistant.settings)
                Db.temporary().use { db -> ServerContext(config, db).use { ctx ->
                    val user = ctx.users.create("listener", "password", false)
                    testApplication {
                        application { routing { ctx.restApi().install(this) } }
                        assistant.connect(ctx)
                        Station(ctx, assistant, client, user.id).block()
                    }
                } }
            }
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun `a busy connection makes room without disturbing another on the same service`() = station {
        val first = song("first")
        val other = song("other", "tidal-b")
        assistant.status = { if (it.endsWith("/busy")) 409 else 200 }
        assertEquals("x".repeat(256), play(first).bodyAsText())
        assertEquals("x".repeat(256), play(other).bodyAsText())
        assertEquals(HttpStatusCode.TooManyRequests, play(song("busy")).status)
        assertEquals("x".repeat(256), play(other).bodyAsText())
        assertEquals("x".repeat(256), play(first).bodyAsText())
        assertEquals(listOf("first", "other", "busy", "first"), assistant.plays.map { it.substringAfterLast('/') })
    }
}
