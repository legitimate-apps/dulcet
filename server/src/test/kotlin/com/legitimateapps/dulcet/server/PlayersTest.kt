package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.integrations.ServiceEndpoint
import com.legitimateapps.dulcet.server.streaming.MusicAssistant
import com.legitimateapps.dulcet.server.streaming.MusicAssistantSettings
import com.legitimateapps.dulcet.server.streaming.Players
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.Executors
import kotlin.test.*

/** A song given up while Music Assistant is still opening it must not lend its address to the player's next one. */
class PlayersTest {
    @Test fun `the address of a song that was given up is never taken for the next song's`() {
        val threads = Executors.newCachedThreadPool()
        val scope = CoroutineScope(Dispatchers.IO)
        lateinit var player: Players.Player
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = threads
            createContext("/api") { x ->
                val song = Regex("\"media\":\"(\\w+)\"").find(x.requestBody.reader().readText())?.groupValues?.get(1)
                if (song == "slow") Thread.sleep(1_500)
                if (song != null) { player.address = URI("http://127.0.0.1/$song"); player.handed?.complete(Unit) }
                val answer = "null".toByteArray()
                runCatching { x.sendResponseHeaders(200, answer.size.toLong()); x.responseBody.use { it.write(answer) } }
            }
            start()
        }
        try {
            val endpoint = ServiceEndpoint("http://127.0.0.1:${server.address.port}", "key")
            val players = Players(MusicAssistant(endpoint), MusicAssistantSettings(endpoint, "http://127.0.0.1"), "secret", 1, scope)
            player = players.all.single().also { it.queue = "queue" }
            runBlocking {
                val slow = launch(Dispatchers.IO) { players.play(player, "slow") }
                delay(500)
                slow.cancel()
                assertEquals(URI("http://127.0.0.1/next"), players.play(player, "next").address)
                delay(1_500)
                assertEquals(URI("http://127.0.0.1/next"), player.address)
            }
        } finally { scope.cancel(); server.stop(0); threads.shutdownNow() }
    }
}
