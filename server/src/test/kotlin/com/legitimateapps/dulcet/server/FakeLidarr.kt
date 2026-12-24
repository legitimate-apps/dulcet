package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.v1.j
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.*
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/** As much of Lidarr's v1 API as adding an album takes, with what it holds and what it was asked. */
class FakeLidarr(val key: String = "canary-lidarr-key-7731") : AutoCloseable {
    class Request(val method: String, val path: String, val query: Map<String, String>, val key: String?, val body: JsonObject?)
    val requests = CopyOnWriteArrayList<Request>()
    val albums = CopyOnWriteArrayList<JsonObject>()
    val searched = CopyOnWriteArrayList<Int>()
    /** Albums it is downloading, and whether that is going well. */
    val queue = mutableMapOf<Int, String>()
    /** Whether it monitors an artist; one that isn't here is monitored. */
    val artists = mutableMapOf<Int, Boolean>()
    /** What its own catalogue knows, by release group. */
    val catalogue = mutableMapOf<String, JsonObject>()
    @Volatile var appName = "Lidarr"
    @Volatile var version = "3.1.0.4875"
    @Volatile var recycleBin = "/bin"
    /** Answers this to every request instead. */
    @Volatile var refuse: Int? = null
    /** Refuses only to add an album. */
    @Volatile var refuseAdding = false
    /** Runs before the next answer to `GET album`. */
    @Volatile var beforeAlbum: (() -> Unit)? = null
    /** Takes the next album and then hangs up without an answer. */
    @Volatile var loseAnswer = false
    private val executor = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = this@FakeLidarr.executor
        createContext("/") { x ->
            val query = x.requestURI.rawQuery.orEmpty().split('&').filter(String::isNotEmpty).associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8) }
            val body = x.requestBody.readAllBytes().takeIf { it.isNotEmpty() }?.let { Json.parseToJsonElement(it.decodeToString()).jsonObject }
            val sent = x.requestHeaders.getFirst("X-Api-Key"); val path = x.requestURI.path.removePrefix("/api/v1/")
            requests += Request(x.requestMethod, path, query, sent, body)
            if (x.requestMethod == "GET" && path == "album") beforeAlbum?.let { beforeAlbum = null; it() }
            val (status, answer) = (refuse ?: 500.takeIf { refuseAdding && x.requestMethod == "POST" && path == "album" })?.let { it to j("message" to "secret words from the other side") } ?: if (sent != key) 401 to j() else answer(x.requestMethod, path, query, body)
            if (x.requestMethod == "POST" && path == "album" && loseAnswer) { loseAnswer = false; x.close(); return@createContext }
            val bytes = answer.toString().toByteArray()
            x.sendResponseHeaders(status, bytes.size.toLong()); x.responseBody.use { it.write(bytes) }; x.close()
        }
        start()
    }
    val url = "http://127.0.0.1:${server.address.port}"
    fun knows(mbid: String, title: String, artist: String, artistId: Int = 0) {
        catalogue[mbid] = j("title" to title, "foreignAlbumId" to mbid, "releaseDate" to "2021-11-05T00:00:00Z", "monitored" to false,
            "artist" to j("id" to artistId, "artistName" to artist, "foreignArtistId" to "22222222-2222-4222-8222-222222222222", "monitored" to (artists[artistId] ?: (artistId > 0))))
    }
    fun writes() = requests.filter { it.method != "GET" }
    private fun answer(method: String, path: String, query: Map<String, String>, body: JsonObject?): Pair<Int, JsonElement> = when ("$method $path") {
        "GET config/mediamanagement" -> 200 to j("recycleBin" to recycleBin)
        "GET system/status" -> 200 to j("appName" to appName, "version" to version)
        "GET queue/details" -> query.getValue("albumIds").toInt().let { id -> 200 to JsonArray(listOfNotNull(queue[id]?.let { j("albumId" to id, "trackedDownloadStatus" to it) })) }
        "GET rootfolder" -> 200 to JsonArray(listOf(j("id" to 1, "path" to "/music")))
        "GET qualityprofile" -> 200 to JsonArray(listOf(j("id" to 4, "name" to "Lossless")))
        "GET metadataprofile" -> 200 to JsonArray(listOf(j("id" to 1, "name" to "Standard")))
        "GET album" -> 200 to JsonArray(albums.filter { it["foreignAlbumId"]!!.jsonPrimitive.content == query["foreignAlbumId"] })
        "GET album/lookup" -> query.getValue("term").let { term -> 200 to JsonArray(if (term.startsWith("lidarr:")) listOfNotNull(catalogue[term.removePrefix("lidarr:")]) else catalogue.values.filter { term.lowercase() in it["title"]!!.jsonPrimitive.content.lowercase() }) }
        "POST album" -> if (albums.any { it["foreignAlbumId"] == body!!["foreignAlbumId"] }) 400 to JsonArray(emptyList()) else {
            albums += JsonObject(body!! + j("id" to 100 + albums.size)); 201 to albums.last()
        }
        "PUT album/monitor" -> {
            val ids = body!!["albumIds"]!!.jsonArray.map { it.jsonPrimitive.int }
            albums.replaceAll { if (it["id"]!!.jsonPrimitive.int in ids) JsonObject(it + ("monitored" to body["monitored"]!!)) else it }; 202 to JsonArray(emptyList())
        }
        "POST command" -> { searched += body!!["albumIds"]!!.jsonArray.map { it.jsonPrimitive.int }; 201 to j("id" to 1) }
        else -> if (method == "GET" && path.startsWith("artist/")) path.removePrefix("artist/").toInt().let { 200 to j("id" to it, "monitored" to (artists[it] ?: true)) } else 404 to j()
    }
    override fun close() { server.stop(0); executor.shutdownNow() }
}
