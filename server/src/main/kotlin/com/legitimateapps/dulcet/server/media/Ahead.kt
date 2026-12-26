package com.legitimateapps.dulcet.server.media

import com.legitimateapps.dulcet.server.plain
import org.slf4j.LoggerFactory

/**
 * Work that prepares files ahead of time: one lowest-priority thread, paused while [busy], picking up
 * after a scan or a restart, and trying failures again later.
 */
internal abstract class Ahead(private val name: String, private val busy: () -> Boolean) : AutoCloseable {
    protected val log = LoggerFactory.getLogger(javaClass)
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val wake = Object()
    @Volatile protected var closed = false
        private set
    @Volatile protected var requested = false
        private set
    private var running = false
    /** Those that could not be prepared, and when each is tried again. Only [pass] and the thread that calls it. */
    protected val skipped = HashMap<String, Long>()
    protected var stopped = false

    /** After a start and after each scan. */
    fun request(): Unit = synchronized(wake) {
        if (closed) return
        requested = true
        wake.notifyAll()
        if (!running) {
            running = true
            Thread(::drain, name).apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
        }
    }

    override fun close() = synchronized(wake) { closed = true; wake.notifyAll() }

    /** False when items are left to be prepared later. */
    internal abstract fun pass(): Boolean

    protected fun waitWhileBusy() {
        while (!closed && busy()) sleep(PAUSE_MILLIS, interruptOnRequest = false)
    }

    protected fun pause(millis: Long) {
        if (millis > 0) sleep(millis, interruptOnRequest = true)
    }

    private fun sleep(millis: Long, interruptOnRequest: Boolean) {
        val until = System.nanoTime() + millis * 1_000_000L
        synchronized(wake) {
            while (!closed && (!interruptOnRequest || !requested)) {
                val left = (until - System.nanoTime() + 999_999L) / 1_000_000L
                if (left <= 0) break
                wake.wait(left)
            }
        }
    }

    private fun drain() {
        while (true) {
            synchronized(wake) { requested = false }
            val finished = runCatching { pass() }.onFailure { if (!closed) log.warn("{} failed: {}", name, it.plain()) }.getOrDefault(false)
            synchronized(wake) {
                if (!finished && !requested && !closed) {
                    // Those left over have a time of their own; a drive or disk that has none for us is asked sooner.
                    val left = skipped.values.minOrNull()?.let { (it - System.nanoTime()) / 1_000_000 + 1 }
                    wake.wait(if (stopped || left == null) RETRY_MILLIS else left.coerceIn(RETRY_MILLIS, SKIP_NANOS / 1_000_000))
                    requested = true
                }
                if (closed || !requested) { running = false; return }
            }
        }
    }

    protected companion object {
        const val PAUSE_MILLIS = 50L
        const val RETRY_MILLIS = 600_000L
        const val STOP_AFTER = 5
        const val SKIP_NANOS = 3_600_000_000_000L
        const val SPARE_BYTES = 2_000_000_000L
    }
}
