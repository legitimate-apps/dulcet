package com.legitimateapps.dulcet.server.auth

import java.security.MessageDigest

/**
 * Counts failed password attempts per account across every sign-in endpoint, keyed by the
 * SHA-256 of the lowercased name so caller-supplied text is never retained.
 */
class AccountGuesses(
    private val limit: Int = 300,
    private val capacity: Int = 4096,
    private val windowNanos: Long = 60_000_000_000L,
    private val clock: () -> Long = System::nanoTime,
) {
    private val counts = LinkedHashMap<String, Pair<Int, Long>>()

    /** Seconds left in the window if [account] has reached the limit, or null when allowed. */
    fun retryAfterSeconds(account: String): Long? = synchronized(counts) {
        val key = key(account)
        val entry = counts[key] ?: return@synchronized null
        val now = clock()
        if (now - entry.second >= windowNanos) { counts.remove(key); null }
        else if (entry.first >= limit) secondsLeft(entry.second, now) else null
    }

    /** Records a failed attempt for [account] and returns seconds to wait if the limit is reached. */
    fun recordFailure(account: String): Long? = synchronized(counts) {
        val key = key(account)
        val now = clock()
        if (counts.size >= capacity && key !in counts) evict(now)
        val prior = counts[key]?.takeIf { now - it.second < windowNanos }
        val next = ((prior?.first ?: 0) + 1) to (prior?.second ?: now)
        counts[key] = next
        if (next.first >= limit) secondsLeft(next.second, now) else null
    }

    private fun evict(now: Long) {
        counts.entries.removeIf { now - it.value.second >= windowNanos }
        if (counts.size < capacity) return
        val victim = counts.entries.minWithOrNull(compareBy<Map.Entry<String, Pair<Int, Long>>> { it.value.first }.thenBy { it.value.second })
        if (victim != null) counts.remove(victim.key)
    }

    private fun secondsLeft(started: Long, now: Long): Long =
        ((windowNanos - (now - started) + 999_999_999L) / 1_000_000_000L).coerceIn(1L, 60L)

    companion object {
        fun key(name: String): String =
            MessageDigest.getInstance("SHA-256").digest(name.lowercase().toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
