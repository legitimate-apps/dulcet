package com.legitimateapps.dulcet.server.integrations

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.v1.ApiProblem
import com.legitimateapps.dulcet.server.discover.*
import com.legitimateapps.dulcet.server.v1.j
import com.legitimateapps.dulcet.server.wishlist.WishJobs
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.*

/**
 * The server's own worker for [WishJobs]: it takes requested albums to Lidarr. It uses the jobs exactly as a
 * worker outside does, and is the only thing here that knows how Lidarr is asked for an album.
 *
 * It looks before it adds, and after a lost answer it looks again and never repeats an addition blindly.
 */
class LidarrWishes(private val ctx: ServerContext) : AutoCloseable {
    private val me = WishJobs.Worker("lidarr")
    private val clock: () -> Long = System::currentTimeMillis
    private var looked = 0L
    private val wakeups = Channel<Unit>(Channel.CONFLATED)
    private val log = org.slf4j.LoggerFactory.getLogger(LidarrWishes::class.java)

    init { ctx.wishJobs.onWaiting = { wakeups.trySend(Unit) } }
    fun start(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            while (isActive) {
                try { work() } catch (e: CancellationException) { throw e } catch (e: Exception) { log.warn("requests for Lidarr deferred: {}", e::class.simpleName) }
                if (withTimeoutOrNull(LOOK_EVERY) { wakeups.receiveCatching() }?.isClosed == true) return@launch
            }
        }
    }
    override fun close() { wakeups.close() }

    /** Takes every album that waits now, one after another, then sees what became of those handed over before. */
    suspend fun work() { handOverWaiting(); if (clock() - looked >= LOOK_AFTER) { looked = clock(); lookAfter() } }

    /**
     * Whoever asked sees when nothing is found: an album that isn't on its way after a while is reported so, and it is
     * looked for all the same. Lidarr turns down everything that turns up by itself for an artist it doesn't monitor; only
     * a search goes past that. What is monitored there is the household's own choice and stays, so that one album is
     * searched for again, a day after the request and then each time twice as late, at most eight days apart. An hour tells whether a search found it. For a monitored artist it may take a day.
     */
    internal suspend fun lookAfter() {
        if (!ctx.config.discover.wishlistEnabled || ctx.wishJobs.delivery().to != WishJobs.LIDARR) return
        val jobs = ctx.wishJobs.handedOn(me).ifEmpty { return }
        val lidarr = Lidarr.of(ctx.discoverHttp, ctx.wishJobs.connection()) ?: return
        try {
            lidarr.status()
            for (job in jobs) {
                val album = lidarr.album(job.mbid); val id = album?.number("id")
                if (album?.complete() == true) continue
                if (id != null && lidarr.onItsWay(id)) { report(job.id, "searching"); continue }
                val byItself = album?.artistId()?.let { lidarr.artist(it).monitored() } == true
                if (id != null && album.monitored() && !byItself && clock() - job.searched >= (job.searched - job.since).coerceIn(DiscoverCache.DAY, 8 * DiscoverCache.DAY)) { lidarr.search(id); ctx.wishJobs.searchedAgain(me, job.id) }
                if (clock() - job.since >= if (byItself) DiscoverCache.DAY else DiscoverCache.HOUR) report(job.id, "unavailable")
            }
        } catch (e: CancellationException) { throw e }
          catch (e: Exception) { log.warn("Lidarr can't be asked about requests now: {}", (e as? Lidarr.Refused)?.why ?: "no answer") }
    }
    /** The wish may have been taken back or asked for anew meanwhile; then there is nothing to report. */
    private fun report(id: String, state: String) { try { ctx.wishJobs.update(me, id, state, null, false) } catch (_: ApiProblem) { } }

    private suspend fun handOverWaiting() {
        if (!ctx.config.discover.wishlistEnabled || ctx.wishJobs.delivery().to != WishJobs.LIDARR) return
        while (true) {
            val connection = ctx.wishJobs.connection()
            val lidarr = Lidarr.of(ctx.discoverHttp, connection) ?: return
            val root = connection.rootFolder ?: return; val quality = connection.qualityProfile ?: return; val metadata = connection.metadataProfile ?: return
            if (!ctx.wishJobs.waiting()) return
            // A Lidarr that is away or refuses the key says nothing about an album, so none is taken and none counts as failed.
            // Without a recycle bin what an import replaces is gone for good, so nothing is asked for then.
            try { lidarr.status(); if (!lidarr.hasRecycleBin()) { log.warn("Lidarr gets no requests: it has no recycle bin"); return } } catch (e: CancellationException) { throw e }
                catch (e: Exception) { log.warn("Lidarr can't take requests now: {}", (e as? Lidarr.Refused)?.why ?: "no answer"); return }
            val job = ctx.wishJobs.claim(me, "lidarr", "Lidarr") ?: return
            val id = job.getValue("id").jsonPrimitive.content
            val outcome = try { handOver(lidarr, job.getValue("album").jsonObject.getValue("musicbrainzReleaseGroupId").jsonPrimitive.content, root, quality, metadata) { ctx.wishJobs.delivery().to == WishJobs.LIDARR && ctx.wishJobs.alive(me, id) == "working" } }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { log.warn("Lidarr did not take a request: {}", (e as? Lidarr.Refused)?.why ?: "no answer"); Outcome("failed") }
            if (outcome.result == "withdrawn") continue
            if (ctx.wishJobs.finish(me, id, outcome.result, outcome.reference, null) == "taken") ctx.wishJobs.update(me, id, "searching", null, false)
        }
    }

    private class Outcome(val result: String, val reference: String? = null)

    private suspend fun handOver(lidarr: Lidarr, mbid: String, root: String, quality: Int, metadata: Int, wanted: () -> Boolean): Outcome {
        val there = lidarr.album(mbid)
        if (!wanted()) return Outcome("withdrawn")
        if (there != null) return search(lidarr, there)
        val found = lidarr.lookup(mbid) ?: return Outcome("unavailable")
        if (!wanted()) return Outcome("withdrawn")
        val problem = try { lidarr.add(newAlbum(found, mbid, root, quality, metadata)); null } catch (e: CancellationException) { throw e } catch (e: Exception) { e }
        // Whatever the answer was, or if none came: what counts is whether the album is there now.
        val added = lidarr.album(mbid) ?: throw problem ?: Lidarr.Refused("not-added")
        return Outcome("taken", added.number("id")?.toString())
    }

    /** Lidarr knows the album already: only this one is switched on, and looked for unless all of it is there. */
    private suspend fun search(lidarr: Lidarr, album: JsonObject): Outcome {
        val id = album.number("id") ?: throw Lidarr.Refused("no-id")
        if (!album.monitored()) lidarr.monitor(listOf(id), true)
        if (!album.complete()) lidarr.search(id)
        return Outcome("taken", id.toString())
    }

    private fun JsonObject.monitored() = (get("monitored") as? JsonPrimitive)?.booleanOrNull == true
    private fun JsonObject.complete() = ((get("statistics") as? JsonObject)?.get("percentOfTracks") as? JsonPrimitive)?.doubleOrNull?.let { it >= 100 } == true
    private fun JsonObject.artistId() = (number("artistId") ?: (get("artist") as? JsonObject)?.number("id"))?.takeIf { it > 0 }

    companion object {
        private const val LOOK_EVERY = 60_000L
        private const val LOOK_AFTER = 5 * 60_000L

        /**
         * The body that adds one album. Lidarr takes nothing later for an album whose artist it doesn't monitor, so a new
         * artist is monitored, with this album alone and nothing that comes out later. One that is there stays as it is.
         */
        internal fun newAlbum(found: JsonObject, mbid: String, root: String, quality: Int, metadata: Int): JsonObject {
            val artist = found["artist"] as? JsonObject ?: throw Lidarr.Refused("no-artist")
            val known = (artist.number("id") ?: 0) > 0
            val body = if (known) artist else JsonObject(artist + j(
                "monitored" to true, "monitorNewItems" to "none", "rootFolderPath" to root, "qualityProfileId" to quality, "metadataProfileId" to metadata,
                "addOptions" to j("monitor" to "none", "albumsToMonitor" to listOf(mbid), "searchForMissingAlbums" to false)))
            return JsonObject(found + j("monitored" to true, "artist" to body, "addOptions" to j("searchForNewAlbum" to true)))
        }

        /** What an administrator sees before connecting. Reads only, and says what is wrong in this server's own words. */
        suspend fun test(http: PoliteHttp, connection: WishJobs.Connection): JsonObject {
            fun result(problem: String?, version: String? = null, roots: List<String> = emptyList(), quality: List<JsonObject> = emptyList(), metadata: List<JsonObject> = emptyList()) =
                j("ok" to (problem == null), "problem" to problem, "version" to version, "rootFolders" to roots, "qualityProfiles" to quality, "metadataProfiles" to metadata)
            val lidarr = Lidarr.of(http, connection) ?: return result(if (connection.url == null) "unreachable" else "refused-key")
            return try {
                val status = lidarr.status()
                if (!status.text("appName").equals("Lidarr", true)) return result("not-lidarr")
                val version = status.text("version")?.takeIf { it.matches(Regex("[0-9.]{1,40}")) }
                if ((version?.substringBefore('.')?.toIntOrNull() ?: 0) < 1) return result("too-old", version)
                if (!lidarr.hasRecycleBin()) return result("no-recycle-bin", version)
                fun profiles(rows: List<JsonObject>) = rows.mapNotNull { row -> row.number("id")?.let { j("id" to it, "name" to row.text("name").orEmpty().take(200)) } }
                coroutineScope { result(null, version, lidarr.rows("rootfolder").mapNotNull { it.text("path")?.take(500) }, profiles(lidarr.rows("qualityprofile")), profiles(lidarr.rows("metadataprofile"))) }
            } catch (e: CancellationException) { throw e }
              catch (e: Lidarr.Refused) { result(e.why) }
              catch (_: Exception) { result("unreachable") }
        }
    }
}

/** The few calls of Lidarr's v1 API that adding one album takes. The key travels only in a header, to the configured address. */
internal class Lidarr private constructor(private val http: PoliteHttp, private val url: String, key: String) {
    /** [why] is one of this server's own words; text from the other side is never passed on. */
    class Refused(val why: String) : RuntimeException(why)
    private val auth = mapOf("X-Api-Key" to key)

    suspend fun status(): JsonObject = parse(ask("GET", "system/status")) as? JsonObject ?: throw Refused("not-lidarr")
    suspend fun hasRecycleBin(): Boolean = !((parse(ask("GET", "config/mediamanagement")) as? JsonObject)?.text("recycleBin").isNullOrBlank())
    suspend fun rows(what: String, query: Map<String, String> = emptyMap(), timeoutSeconds: Long = 45): List<JsonObject> = (parse(ask("GET", what, query, timeoutSeconds = timeoutSeconds)) as? JsonArray ?: throw Refused("not-lidarr")).mapNotNull { it as? JsonObject }
    suspend fun album(mbid: String): JsonObject? = rows("album", mapOf("foreignAlbumId" to mbid)).firstOrNull { it.text("foreignAlbumId").equals(mbid, true) && (it.number("id") ?: 0) > 0 }
    suspend fun lookup(mbid: String): JsonObject? = rows("album/lookup", mapOf("term" to "lidarr:$mbid")).firstOrNull { it.text("foreignAlbumId").equals(mbid, true) }
    suspend fun add(album: JsonObject) { ask("POST", "album", body = album) }
    suspend fun monitor(ids: List<Int>, on: Boolean) { ask("PUT", "album/monitor", body = j("albumIds" to ids, "monitored" to on)) }
    suspend fun artist(id: Int): JsonObject = parse(ask("GET", "artist/$id")) as? JsonObject ?: throw Refused("not-lidarr")
    /** Whether the album is downloading or being put in place. A download that got stuck there isn't. */
    suspend fun onItsWay(id: Int): Boolean = rows("queue/details", mapOf("albumIds" to id.toString())).any { it.number("albumId") == id && it.text("trackedDownloadStatus").let { status -> status == null || status.equals("ok", true) } }
    suspend fun search(id: Int) { ask("POST", "command", body = j("name" to "AlbumSearch", "albumIds" to listOf(id))) }

    private suspend fun ask(method: String, path: String, query: Map<String, String> = emptyMap(), body: JsonObject? = null, timeoutSeconds: Long = 45): UpstreamResponse {
        // Lidarr answers an addition and a lookup only after asking its own catalogue.
        val answer = http.send(method, url, "/api/v1/$path", query, body?.toString()?.toByteArray(), auth, timeoutSeconds)
        when (answer.status) {
            in 200..299 -> return answer
            401, 403 -> throw Refused("refused-key")
            in 300..399, 404 -> throw Refused("not-lidarr")
            else -> throw Refused("refused")
        }
    }
    private fun parse(answer: UpstreamResponse): JsonElement = try { Json.parseToJsonElement(answer.body.decodeToString()) } catch (_: Exception) { throw Refused("not-lidarr") }

    companion object { fun of(http: PoliteHttp, connection: WishJobs.Connection): Lidarr? = connection.url?.let { url -> connection.key()?.let { Lidarr(http, url, it) } } }
}
