package com.legitimateapps.dulcet.server.dj

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.auth.User
import com.legitimateapps.dulcet.server.v1.*
import java.util.UUID
import kotlin.math.roundToLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

internal data class Neighbours(val from: String, val to: String)
internal data class DjRequest(val songs: List<String>, val keep: Int, val show: Int, val from: Long?, val gain: Double?, val mix: String? = null) {
    val pairs = songs.zipWithNext(::Neighbours)
}

internal class Dj(private val ctx: ServerContext) {
    val files = DjFiles(ctx.config)
    val questions = DjQuestions(ctx, this)
    /** One player: two of one person's devices name the same app, and each has its own song playing. */
    private data class Client(val user: String, val name: String, val playing: String?)
    private class Row(val user: String, val request: DjRequest, var seen: Long) {
        val id = UUID.randomUUID().toString().replace("-", "")
        var claimed: Long? = null
        var answer: Map<Int, JsonObject>? = null
    }

    private val rows = linkedMapOf<Client, Row>()
    private val workers = mutableMapOf<Principal, Long>()
    private val revision = MutableStateFlow(0L)
    internal fun now() = System.nanoTime() / 1_000_000

    private fun forget(at: Long) {
        rows.values.removeIf { at - it.seen >= 180_000 }
        workers.values.removeIf { at - it >= 90_000 }
    }

    private fun online(user: String) = workers.keys.any { p ->
        val worker = ctx.apiAuth.currentPrincipal(p)
        worker != null && MAKE in worker.scopes && (worker.user.isAdmin || worker.user.id == user)
    }

    internal fun workerOnline(user: String) = synchronized(rows) { forget(now()); online(user) }

    internal fun seeWorker(p: Principal, asked: Long) = synchronized(rows) {
        forget(now())
        workers[p] = maxOf(asked, workers[p] ?: asked)
    }

    private class Song(val title: String, val artist: String, val album: String, val disc: Int?, val track: Int?, val duration: Long, val path: String) {
        fun followedBy(next: Song) = album == next.album && disc == next.disc && track != null && next.track == track + 1
    }

    private fun songs(user: String, request: DjRequest) = ctx.db.read {
        val visible = ctx.access.catalogPredicate(user, "track", "t")
        request.songs.distinct().associateWith { id ->
            if (ctx.serviceSongs.isId(id)) null else single("SELECT title,artist,album_id,disc_no,track_no,duration,path FROM track t WHERE id=? AND $visible", id) {
                Song(it.string("title"), it.string("artist"), it.string("album_id"), it.intOrNull("disc_no"), it.intOrNull("track_no"),
                    (it.double("duration") * 1000).roundToLong(), it.string("path"))
            }
        }
    }

    fun changes(user: String, name: String, request: DjRequest): JsonObject {
        val client = Client(user, name, request.songs.firstOrNull())
        val (worker, answer) = ctx.db.read {
            synchronized(rows) {
                val at = now()
                forget(at)
                val online = online(user)
                if (request.songs.isEmpty()) return@synchronized online to null
                val previous = rows[client]
                if (previous?.request == request) {
                    previous.seen = at
                    return@synchronized online to previous.answer
                }
                rows.remove(client)
                if (request.pairs.isNotEmpty()) {
                    if (rows.size >= 200) rows.remove(rows.minBy { it.value.seen }.key)
                    rows[client] = Row(user, request, at)
                    revision.value++
                }
                online to null
            }
        }
        val songs = if (worker && request.pairs.isNotEmpty()) songs(user, request) else emptyMap()
        val changes = request.pairs.mapIndexed { index, pair ->
            val first = songs[pair.from]
            val next = songs[pair.to]
            val change = answer?.get(index)
            val id = change?.get("id")?.jsonPrimitive?.content
            fun state(value: String) = j("from" to pair.from, "to" to pair.to, "state" to value)
            when {
                first == null || next == null || pair.from == pair.to || first.followedBy(next) -> state("none")
                change == null || id != null && !files.has(id, pair) -> state("making")
                else -> change
            }
        }
        return j("worker" to worker, "change" to changes)
    }

    private fun Row.forWorker(admin: Boolean): JsonObject {
        val tracks = songs(user, request)
        // Keep gaps in the order. A hidden song must neither disclose metadata nor create a new pair.
        val list = request.songs.map { id ->
            val song = tracks[id]
            j("id" to id, "title" to song?.title, "artist" to song?.artist, "albumId" to song?.album,
                "disc" to song?.disc, "track" to song?.track, "duration" to song?.duration, "path" to song?.path?.takeIf { admin })
        }
        return j("row" to id, "songs" to list, "keep" to request.keep, "show" to request.show, "from" to request.from, "gain" to request.gain, "mix" to request.mix)
    }

    suspend fun claim(p: Principal, wait: Int): JsonObject? {
        val asked = now()
        val until = asked + wait * 1000L
        do {
            val before = revision.value
            var wake = until
            val work = ctx.db.read {
                val user = ctx.apiAuth.live(p, MAKE).user
                val row = synchronized(rows) {
                    val at = now()
                    forget(at)
                    workers[p] = maxOf(asked, workers[p] ?: asked)
                    rows.values.lastOrNull {
                        if (it.answer != null || !user.isAdmin && it.user != user.id) return@lastOrNull false
                        val retry = it.claimed?.plus(60_000) ?: return@lastOrNull true
                        if (retry > at) wake = minOf(wake, retry)
                        retry <= at
                    }?.also { it.claimed = at }
                }
                row?.forWorker(user.isAdmin)
            }
            if (work != null) return work
            // A replacement during the lookup also wakes this claim.
            withTimeoutOrNull(wake - now()) { revision.first { it != before } }
        } while (now() < until)
        return null
    }

    fun answer(user: User, id: String, changes: List<JsonObject>): JsonObject {
        val missing = linkedSetOf<String>()
        synchronized(rows) {
            forget(now())
            val row = rows.values.find { it.id == id && (user.isAdmin || it.user == user.id) }
                ?: return j("wanted" to false, "missing" to emptyList<String>())
            val answer = mutableMapOf<Int, JsonObject>()
            for (change in changes) {
                val pair = Neighbours(change.getValue("from").jsonPrimitive.content, change.getValue("to").jsonPrimitive.content)
                val index = row.request.pairs.indices.firstOrNull { it !in answer && row.request.pairs[it] == pair }
                    ?: throw ApiProblem(400, "invalid-request", "Expected neighbouring songs")
                answer[index] = change
                change["id"]?.jsonPrimitive?.content?.let { if (!files.has(it, pair)) missing.add(it) }
            }
            row.answer = answer
        }
        return j("wanted" to true, "missing" to missing)
    }

    companion object {
        const val MAKE = "dj:make"
    }
}
