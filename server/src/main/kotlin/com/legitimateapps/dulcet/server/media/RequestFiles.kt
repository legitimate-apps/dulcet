package com.legitimateapps.dulcet.server.media

import kotlinx.coroutines.Dispatchers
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
    private val pending = LinkedHashMap<Any, () -> Unit>()
    private val after = LinkedHashSet<() -> Unit>()
    private val aborted = ArrayList<(Throwable) -> Unit>()
    var lastRound = false
        private set
    val seed by lazy { UUID.randomUUID().toString() }

    inner class Lookup<K : Any, V> {
        private val results = ConcurrentHashMap<K, Result<V>>()

        fun get(key: K, read: () -> V): V {
            results[key]?.let { return it.getOrThrow() }
            if (!lastRound) pending[this to key] = { results[key] = runCatching(read) }
            throw Missing()
        }
    }

    val stamps = Lookup<Path, String?>()
    val folders = Lookup<Path, Path?>()
    val lyrics = Lookup<String, String?>()
    val audio = Lookup<Path, Pair<Path, Long>?>()
    class Art(val id: String, val mime: String)
    val pictures = Lookup<String, Art>()

    class Missing : RuntimeException(null, null, false, false)

    companion object {
        private val active = ThreadLocal<RequestFiles>()
        val current: RequestFiles? get() = active.get()
        private val reading = Semaphore(4)

        fun afterAnswer(action: () -> Unit) {
            val files = current
            if (files == null) action() else files.after.add(action)
        }

        fun onAbort(action: (Throwable) -> Unit) {
            current?.aborted?.add(action)
        }

        /** A provisional write must roll back before fetching any missing files. */
        fun requireReady() {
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
                    files.pending.values.map { read -> async(Dispatchers.IO) { reading.withPermit { read() } } }.awaitAll()
                }
                files.pending.clear()
            }
            error("Unfinished file lookup")
        }
    }
}
