package com.legitimateapps.dulcet.server.media

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** File results and the random sort seed survive a retry. Each pass checks permissions and selects paths anew. */
internal class RequestFiles {
    private val pending = LinkedHashMap<Any, suspend () -> Unit>()
    private val after = LinkedHashSet<() -> Unit>()
    private val aborted = ArrayList<(Throwable) -> Unit>()
    var lastRound = false
        private set
    val seed by lazy { UUID.randomUUID().toString() }

    inner class Lookup<K : Any, V>(private val permits: Semaphore) {
        private val results = ConcurrentHashMap<K, Result<V>>()

        fun get(key: K, read: () -> V): V {
            results[key]?.let { return it.getOrThrow() }
            if (!lastRound) pending[this to key] = {
                results[key] = if (permits === covers) cover(read) else permits.withPermit { runCatching(read) }
            }
            throw Missing()
        }
    }

    val stamps = Lookup<Path, String?>(covers)
    val folders = Lookup<Path, Path?>(covers)
    val lyrics = Lookup<String, String?>(lyricReads)
    val audio = Lookup<Path, Pair<Path, Long>?>(audioReads)
    class Art(val id: String, val mime: String)
    val pictures = Lookup<String, Art>(covers)

    fun waitFor(key: Any, ready: suspend () -> Unit): Nothing {
        pending[key] = ready
        throw Missing()
    }

    class Missing : RuntimeException(null, null, false, false)

    companion object {
        private val active = ThreadLocal<RequestFiles>()
        val current: RequestFiles? get() = active.get()
        private val audioReads = Semaphore(4)
        private val lyricReads = Semaphore(4)
        private val covers = Semaphore(4)
        private val coverWorkers = CoroutineScope(Dispatchers.IO)

        // A filesystem call may ignore cancellation. Only the worker can return its permit.
        private suspend fun <V> cover(read: () -> V): Result<V> {
            val worker = withTimeoutOrNull(2_000) {
                covers.acquire()
                coverWorkers.async {
                    try { runCatching(read) } finally { covers.release() }
                }
            } ?: return Result.failure(Missing())
            return withTimeoutOrNull(5_000) { worker.await() } ?: Result.failure(Missing())
        }

        fun <T> attempt(block: () -> T): T {
            current?.apply {
                after.clear()
                aborted.clear()
                pending.clear()
            }
            return block().also { requireReady() }
        }

        fun afterAnswer(action: () -> Unit) {
            val files = current
            if (files == null) action() else files.after.add(action)
        }

        fun onAbort(action: (Throwable) -> Unit) {
            current?.aborted?.add(action)
        }

        /** A provisional write must roll back before fetching any missing files. */
        private fun requireReady() {
            if (current?.pending?.isNotEmpty() == true) throw Missing()
        }

        suspend fun <T> answer(block: () -> T): T {
            val files = RequestFiles()
            // The longest chain is artist directory, file identity, then picture bytes.
            for (round in 0..3) {
                files.lastRound = round == 3
                files.after.clear()
                files.aborted.clear()
                active.set(files)
                val result = try { runCatching(block) } finally { active.remove() }
                val error = result.exceptionOrNull()
                if (error != null) {
                    files.aborted.forEach { it(error) }
                    if (error !is Missing || files.lastRound) throw error
                } else if (files.pending.isEmpty()) {
                    files.after.forEach { it() }
                    return result.getOrThrow()
                }
                coroutineScope {
                    files.pending.values.map { read -> async(Dispatchers.IO) { read() } }.awaitAll()
                }
                files.pending.clear()
            }
            error("Unfinished file lookup")
        }
    }
}
