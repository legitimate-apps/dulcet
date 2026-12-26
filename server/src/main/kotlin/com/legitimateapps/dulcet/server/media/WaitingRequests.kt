package com.legitimateapps.dulcet.server.media

import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.path
import java.util.concurrent.ConcurrentHashMap

/** Who is being answered right now, for work that gives way to people. */
internal class WaitingRequests {
    private val since = ConcurrentHashMap<Any, Long>()

    @Volatile private var last = System.nanoTime() - 1_000_000_000L

    // A ready range may come and go between two checks of the encoder.
    fun active(): Boolean = since.isNotEmpty() || System.nanoTime() - last < 1_000_000_000L

    suspend fun during(call: ApplicationCall, answer: suspend () -> Unit) {
        // These stay open for as long as an app does, and wait for no file.
        if (call.request.path().let { it.endsWith("/events") || it.endsWith("/mcp") }) return answer()
        val key = Any()
        last = System.nanoTime()
        since[key] = last
        try { answer() } finally { since.remove(key) }
    }

    /** One that takes long, such as a player that fetches a song as it plays, has its file open and counts for half a minute. */
    fun any(): Boolean = System.nanoTime().let { now -> since.values.any { now - it < 30_000_000_000L } }
}
