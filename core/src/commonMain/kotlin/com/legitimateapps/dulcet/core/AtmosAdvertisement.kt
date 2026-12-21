package com.legitimateapps.dulcet.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The server's half of asking for a song's Dolby Atmos mix (spec §29.4): a request asks for it
 * only where the server advertises `dulcetAtmos` v1. A song's `atmos` mark says the server has a
 * mix; this says the server is one that serves mixes, so no other server is ever sent `rendition`.
 *
 * Automatic and Atmos share one discovery result. A successful answer is kept
 * for the life of the client. A failed read is not an answer: that request plays in stereo and the
 * next one asks again.
 */
internal class AtmosAdvertisement(
    /** The server's extensions; empty for a server with none, null when the read failed. */
    private val readExtensions: suspend () -> Map<String, Set<Int>>?,
) {
    private val lock = Mutex()
    private var extensions: Map<String, Set<Int>>? = null

    suspend fun discover(): Map<String, Set<Int>>? = lock.withLock {
        extensions ?: try {
            readExtensions()?.also { extensions = it }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            null
        }
    }

    suspend fun gate(request: PlaybackResolveRequest): PlaybackResolveRequest {
        if (!request.atmos) return request
        val versions = discover()?.get(DULCET_ATMOS_EXTENSION).orEmpty()
        return if (DULCET_ATMOS_VERSION in versions) request else request.copy(atmos = false)
    }

    companion object {
        const val DULCET_ATMOS_EXTENSION: String = "dulcetAtmos"
        const val DULCET_ATMOS_VERSION: Int = 1
    }
}
