package com.legitimateapps.dulcet.server.media

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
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
    private var waitingForBuild = false
    /** The block has its answer. What its transaction still does, such as telling others of the change, asks for no files: that would run a finished write again. */
    private var answered = false
    var coverStalled = false
        private set
    var lastRound = false
        private set
    val seed by lazy { UUID.randomUUID().toString() }

    inner class Lookup<K : Any, V>(private val permits: Semaphore) {
        private val results = ConcurrentHashMap<K, Result<V>>()

        fun get(key: K, read: () -> V): V {
            results[key]?.let {
                if (it.exceptionOrNull() is Stalled) {
                    coverStalled = true
                    throw Missing()
                }
                return it.getOrThrow()
            }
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
        waitingForBuild = true
        pending[key] = ready
        throw Missing()
    }

    private val kept = ConcurrentHashMap<Any, Result<Any>>()

    /**
     * What [work] gives. It is done once for the request and outside the transaction, and the answer starts over with it.
     * For what takes so long that nobody who writes should wait for it.
     */
    fun <T : Any> aside(key: Any, work: () -> T): T {
        @Suppress("UNCHECKED_CAST")
        kept[key]?.let { return it.getOrThrow() as T }
        waitFor(key) { kept[key] = runCatching(work) }
    }

    private class Stalled : RuntimeException(null, null, false, false)
    class Missing : RuntimeException(null, null, false, false)

    companion object {
        private val active = ThreadLocal<RequestFiles>()
        val current: RequestFiles? get() = active.get()?.takeUnless { it.answered }
        private val audioReads = Semaphore(4)
        private val lyricReads = Semaphore(4)
        private val covers = Semaphore(4)
        private val coverWorkers = CoroutineScope(Dispatchers.IO)

        // The first read after idle starts the clock. Only a finished worker resets it,
        // including when the request that started that worker has already given up.
        private var running = 0
        private var progress = 0L
        private const val STALL_MS = 5_000L

        private fun remainingMillis() = STALL_MS - (System.nanoTime() - progress) / 1_000_000

        private suspend fun <T : Any> whileProgressing(block: suspend () -> T): T? {
            var result: T? = null
            while (result == null) {
                val remaining = synchronized(covers) { if (running == 0) STALL_MS else remainingMillis() }
                if (remaining <= 0) return null
                // A timeout racing the return must not start a second worker.
                withTimeoutOrNull(remaining) { result = block() }
            }
            return result
        }

        // A filesystem call may ignore cancellation. Only the worker can return its permit.
        private suspend fun <V> cover(read: () -> V): Result<V> {
            fun startWorker(): Deferred<Result<V>> {
                synchronized(covers) {
                    // A previous stall may still hold some permits. Let free ones probe again.
                    if (running++ == 0 || remainingMillis() <= 0) progress = System.nanoTime()
                }
                return coverWorkers.async {
                    try { runCatching(read) } finally {
                        synchronized(covers) {
                            running--
                            progress = System.nanoTime()
                        }
                        covers.release()
                    }
                }
            }
            val worker = if (covers.tryAcquire()) startWorker() else whileProgressing {
                covers.acquire()
                startWorker()
            } ?: return Result.failure(Stalled())
            return whileProgressing { worker.await() } ?: Result.failure(Stalled())
        }

        fun <T> attempt(block: () -> T): T {
            val files = active.get()
            files?.apply {
                answered = false
                waitingForBuild = false
                coverStalled = false
                after.clear()
                aborted.clear()
                pending.clear()
            }
            return block().also { requireReady(); files?.answered = true }
        }

        fun afterAnswer(action: () -> Unit) {
            val files = current
            if (files == null) action() else files.after.add(action)
        }

        fun onAbort(action: (Throwable) -> Unit) {
            current?.aborted?.add(action)
        }

        /** A provisional write must roll back before fetching any missing files, and so must a refusal that shows what is there. */
        fun requireReady() {
            if (current?.pending?.isNotEmpty() == true) throw Missing()
        }

        suspend fun <T> answer(block: () -> T): T {
            val files = RequestFiles()
            // The longest chain is artist directory, file identity, then picture bytes.
            var round = 0
            while (true) {
                files.lastRound = round == 3
                files.after.clear()
                files.aborted.clear()
                active.set(files)
                val result = try { runCatching(block) } finally { active.remove() }
                val error = result.exceptionOrNull()
                if (error != null) {
                    files.aborted.forEach { it(error) }
                    if (error !is Missing || (files.lastRound && !files.waitingForBuild)) throw error
                } else if (files.pending.isEmpty()) {
                    files.after.forEach { it() }
                    return result.getOrThrow()
                }
                coroutineScope {
                    files.pending.values.map { read -> async(Dispatchers.IO) { read() } }.awaitAll()
                }
                if (!files.waitingForBuild) round++
                files.pending.clear()
            }
        }
    }
}
