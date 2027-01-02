package com.legitimateapps.dulcet.server.dj

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.api.Node
import com.legitimateapps.dulcet.server.auth.User
import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.v1.Principal
import com.legitimateapps.dulcet.server.v1.j
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

internal data class DjNextAnswer(val worker: Boolean, val state: String, val songs: List<Node>)

internal class DjQuestions(private val ctx: ServerContext, private val dj: Dj) {
    internal var waitMillis: Long = 4_000L
    internal var maxQuestions: Int = 50

    private class Question(
        val user: String,
        val kind: String,
        val songs: List<String>,
        val count: Int? = null,
        val not: List<String> = emptyList(),
    ) {
        val id = UUID.randomUUID().toString().replace("-", "")
        var claimed = false
        val result = CompletableDeferred<List<String>?>()

        fun forWorker(): JsonObject = if (kind == "next") {
            j("question" to id, "kind" to kind, "songs" to songs, "count" to count, "not" to not)
        } else {
            j("question" to id, "kind" to kind, "songs" to songs)
        }
    }

    private val questions = linkedMapOf<String, Question>()
    private val revision = MutableStateFlow(0L)
    internal fun openCount() = synchronized(questions) { questions.size }

    private fun Db.Session.visibleIds(user: String, ids: Collection<String>): Set<String> {
        val candidates = ids.asSequence().filterNot(ctx.serviceSongs::isId).distinct().toList()
        if (candidates.isEmpty()) return emptySet()
        val visible = ctx.access.catalogPredicate(user, "track", "t")
        val found = HashSet<String>(candidates.size)
        for (chunk in candidates.chunked(500)) {
            val marks = chunk.joinToString(",") { "?" }
            query("SELECT id FROM track t WHERE id IN ($marks) AND $visible", *chunk.toTypedArray()) {
                found.add(it.string("id"))
            }
        }
        return found
    }

    private suspend fun ask(question: Question): List<String>? {
        synchronized(questions) {
            while (questions.size >= maxQuestions) {
                val oldest = questions.entries.first()
                questions.remove(oldest.key)
                oldest.value.result.complete(null)
            }
            questions[question.id] = question
            revision.value++
        }
        return try {
            withTimeoutOrNull(waitMillis) { question.result.await() }
        } finally {
            synchronized(questions) {
                questions.remove(question.id)
                question.result.complete(null)
            }
        }
    }

    suspend fun order(user: String, requested: List<String>): JsonObject {
        fun none(worker: Boolean) = j("worker" to worker, "state" to "none", "song" to emptyList<JsonObject>())
        val (worker, visibleSongs) = withContext(Dispatchers.IO) {
            ctx.db.read {
                if (!dj.workerOnline(user)) return@read false to emptyList()
                val visible = visibleIds(user, requested)
                true to requested.filter { it in visible }.distinct()
            }
        }
        if (!worker || visibleSongs.size < 3) return none(worker)
        val answer = ask(Question(user, "order", visibleSongs)) ?: return none(true)
        if (answer.isEmpty()) return none(true)
        val visibleNow = withContext(Dispatchers.IO) { ctx.db.read { visibleIds(user, requested) } }
        if (visibleNow.size < 3) return none(true)
        return j("worker" to true, "state" to "ready", "song" to mergeOrder(requested, answer, visibleNow).map { j("id" to it) })
    }

    suspend fun next(user: String, id: String, count: Int, not: List<String>): DjNextAnswer {
        fun none(worker: Boolean) = DjNextAnswer(worker, "none", emptyList())
        val (worker, seedVisible) = withContext(Dispatchers.IO) {
            ctx.db.read {
                if (!dj.workerOnline(user)) return@read false to false
                true to (id in visibleIds(user, listOf(id)))
            }
        }
        if (!worker || !seedVisible) return none(worker)
        val excluded = not.distinct()
        val answer = ask(Question(user, "next", listOf(id), count, excluded)) ?: return none(true)
        if (answer.isEmpty()) return none(true)
        val skip = HashSet<String>(excluded.size + 1).apply { add(id); addAll(excluded) }
        val candidates = answer.asSequence().filter { it !in skip && !ctx.serviceSongs.isId(it) }.distinct().toList()
        if (candidates.isEmpty()) return none(true)
        val nodes = withContext(Dispatchers.IO) {
            ctx.db.read {
                val visible = visibleIds(user, listOf(id) + candidates)
                if (id !in visible) return@read emptyList()
                val picked = candidates.filter { it in visible }.take(count)
                if (picked.isEmpty()) emptyList() else ctx.catalog.songsById(user, picked, "song")
            }
        }
        return if (nodes.isEmpty()) none(true) else DjNextAnswer(true, "ready", nodes)
    }

    suspend fun claim(p: Principal, wait: Int): JsonObject? {
        val asked = dj.now()
        val until = asked + wait * 1000L
        do {
            val before = revision.value
            val user = withContext(Dispatchers.IO) { ctx.db.read { ctx.apiAuth.live(p, Dj.MAKE).user } }
            dj.seeWorker(p, asked)
            val question = synchronized(questions) {
                questions.values.lastOrNull { !it.claimed && (user.isAdmin || it.user == user.id) }
                    ?.also { it.claimed = true }
            }
            if (question != null) return question.forWorker()
            val remaining = until - dj.now()
            if (remaining <= 0) break
            withTimeoutOrNull(remaining) { revision.first { it != before } }
        } while (dj.now() < until)
        return null
    }

    fun answer(user: User, id: String, songs: List<String>): JsonObject {
        val question = synchronized(questions) {
            val q = questions[id]
            if (q == null || (!user.isAdmin && q.user != user.id)) null
            else questions.remove(id)
        } ?: return j("wanted" to false)
        return j("wanted" to question.result.complete(songs))
    }

    companion object {
        internal fun mergeOrder(requested: List<String>, answer: List<String>, visible: Set<String>): List<String> {
            val out = ArrayList<String>(requested.size)
            val first = requested.first()
            out.add(first)
            val remaining = HashMap<String, Int>()
            for (i in 1 until requested.size) remaining.merge(requested[i], 1, Int::plus)
            // The playing song stays first, so its first mention in the worker's answer stands for place 0.
            var skipFirst = first in visible
            for (id in answer) {
                if (skipFirst && id == first) { skipFirst = false; continue }
                if (id !in visible) continue
                val left = remaining[id] ?: continue
                if (left > 0) {
                    out.add(id)
                    remaining[id] = left - 1
                }
            }
            // Left-out, invisible and extra repeated places keep their asked order at the end.
            val placed = HashMap<String, Int>()
            for (i in 1 until out.size) placed.merge(out[i], 1, Int::plus)
            for (i in 1 until requested.size) {
                val id = requested[i]
                val used = placed[id] ?: 0
                if (used > 0) placed[id] = used - 1 else out.add(id)
            }
            return out
        }
    }
}
