package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.api.*
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.runBlocking
import java.net.Socket
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import kotlin.test.*

/** A song that ends before its time must look like one: the connection closes short of the length that was promised. */
class CutStreamTest {
    @Test fun aSongCutOffByASignOutEndsShortOfItsLength() {
        val ctx = Fixtures.context(Files.createTempDirectory("cut-stream"))
        val file = ctx.config.musicFolder.resolve("0.flac")
        Fixtures.track(file, tags = mapOf("title" to "Long", "album" to "Album", "artist" to "Artist", "track" to "1"))
        Files.write(file, ByteArray(60_000_000), StandardOpenOption.APPEND)
        ctx.scanner.scan()
        val user = ctx.users.create("listener", "password", false)
        val token = ctx.apiAuth.bootstrapPersonal(user, setOf("media:read"))
        val id = ctx.db.read { string("SELECT id FROM track LIMIT 1")!! }
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) { dulcetModule(ctx) }.start(wait = false)
        try {
            val port = runBlocking { server.engine.resolvedConnectors().single().port }
            fun send(head: String, body: String = ""): Socket = Socket("127.0.0.1", port).apply {
                soTimeout = 15_000
                getOutputStream().write("$head\r\nHost: 127.0.0.1:$port\r\n$body".toByteArray())
            }
            val profile = """{"trackId":"$id","startMs":0,"profile":{"directPlay":[{"container":"flac","codec":"flac"}]}}"""
            val plan = send("POST /dulcet/v1/playback/decisions HTTP/1.1",
                "Authorization: Bearer $token\r\nContent-Type: application/json\r\nConnection: close\r\nContent-Length: ${profile.length}\r\n\r\n$profile")
                .use { it.getInputStream().readBytes().decodeToString() }
            val url = assertNotNull(Regex("dulcet/v1/media/[A-Za-z0-9_.-]+").find(plan), plan.take(400)).value
            send("GET /$url HTTP/1.1", "\r\n").use { socket ->
                val input = socket.getInputStream()
                val head = StringBuilder()
                while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
                assertTrue(head.startsWith("HTTP/1.1 200"), head.toString())
                val length = Regex("(?i)content-length: (\\d+)").find(head)!!.groupValues[1].toLong()
                var got = input.readNBytes(1_000_000).size.toLong()
                ctx.db.write { execute("UPDATE api_grant SET scopes='' WHERE user_id=?", user.id) }
                Thread.sleep(2_500)
                val buffer = ByteArray(65_536)
                // A server that kept the connection open would leave this read waiting until its timeout.
                while (true) { val n = try { input.read(buffer) } catch (_: java.net.SocketException) { -1 }; if (n < 0) break; got += n }
                assertTrue(got in 1_000_000 until length, "$got of $length")
            }
        } finally { server.stop(0, 0); ctx.db.close() }
    }
}
