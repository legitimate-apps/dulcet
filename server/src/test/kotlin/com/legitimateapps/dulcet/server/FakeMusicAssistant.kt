package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.streaming.MusicAssistantSettings
import com.legitimateapps.dulcet.server.streaming.Players
import com.legitimateapps.dulcet.server.streaming.text
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList

/** Answers the commands that lead up to a song and hands its address straight to the player. */
internal class FakeMusicAssistant : AutoCloseable {
    private val threads = java.util.concurrent.Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val url = "http://127.0.0.1:${server.address.port}"
    val settings = MusicAssistantSettings(url, null, "admin", setOf("listener"))
    private val sources = listOf("tidal-a", "tidal-b").associateWith {
        """{"instance_id":"$it","domain":"tidal","type":"music","enabled":true,"status":"loaded","access":{"owner":"member"}}"""
    }
    private lateinit var players: Players
    private val playing = java.util.concurrent.ConcurrentHashMap<String, String>()
    val reloads = CopyOnWriteArrayList<String>()
    val clears = CopyOnWriteArrayList<String>()
    val plays = CopyOnWriteArrayList<String>()
    @Volatile var setup: (String, JsonObject) -> Pair<Int, String>? = { _, _ -> null }
    @Volatile var owner = "member"
    @Volatile var provider: (String) -> String = { it }
    @Volatile var reads = 0
    @Volatile var longSong = false
    @Volatile var disconnected = false
    @Volatile var refusal = "{}"
    @Volatile var status: (String) -> Int = { 200 }

    init {
        server.executor = threads
        server.createContext("/info") { it.answer("""{"server_id":"test"}""") }
        server.createContext("/api") { command(it) }
        server.createContext("/song") {
            reads++
            val end = if (it.requestHeaders.getFirst("Range") == "bytes=0-1") 1 else 255
            if (longSong && end != 1) {
                it.sendResponseHeaders(206, 0)
                val part = "x".repeat(16384).toByteArray()
                try {
                    it.responseBody.use { out -> repeat(2048) { out.write(part); out.flush(); Thread.sleep(5) } }
                } catch (_: java.io.IOException) { disconnected = true }
                return@createContext
            }
            it.responseHeaders.add("Content-Range", "bytes 0-$end/256")
            it.answer("x".repeat(end + 1), 206)
        }
        server.start()
    }

    suspend fun connect(ctx: ServerContext) {
        players = ctx.serviceSongs.players!!
        players.all.forEach { it.queue = it.number.toString() }
        ctx.serviceSongs.services!!.look()
    }

    private fun command(call: HttpExchange) {
        val request = Json.parseToJsonElement(call.requestBody.reader().readText()).jsonObject
        val args = request.getValue("args").jsonObject
        setup(request.text("command")!!, args)?.let { (status, body) -> return call.answer(body, status) }
        val queue = args.text("queue_id").orEmpty()
        call.answer(when (request.text("command")) {
            "auth/me" -> if (call.requestHeaders.getFirst("Authorization") == "Bearer listener") """{"user_id":"member"}""" else "{}"
            "auth/user/create" -> """{"user_id":"member"}"""
            "auth/users" -> """[{"user_id":"member"}]"""
            "auth/token/create" -> "\"listener\""
            "config/providers" -> sources.values.joinToString(",", "[", "]")
            "config/providers/reload" -> { reloads += args.text("instance_id")!!; "null" }
            "config/providers/get" -> sources.getValue(args.text("instance_id")!!).replace("member", owner)
            "config/providers/get_entries", "providers/manifests" -> "[]"
            "player_queues/play_media" -> {
                if (call.requestHeaders.getFirst("Authorization") != "Bearer listener") return call.answer("{}", 403)
                val uri = args.text("media")!!
                plays += uri
                val code = status(uri)
                if (code != 200) return call.answer(refusal, code)
                playing[queue] = uri.substringBefore("://")
                val player = players.all.single { it.queue == queue }
                player.address = URI("$url/song")
                player.handed?.complete(Unit)
                "null"
            }
            "player_queues/get" -> """{"current_item":{"streamdetails":{"provider":"${provider(playing.getValue(queue))}"}}}"""
            "player_queues/clear" -> { playing.remove(queue); clears += queue; "null" }
            else -> return call.answer("{}", 400)
        })
    }

    private fun HttpExchange.answer(body: String, status: Int = 200) {
        val bytes = body.toByteArray()
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    override fun close() { server.stop(0); threads.shutdownNow() }
}
