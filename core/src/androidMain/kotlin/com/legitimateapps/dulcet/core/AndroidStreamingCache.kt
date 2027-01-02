package com.legitimateapps.dulcet.core

import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** One playback resource's cache write; common policy validates complete coverage and bytes. */
public interface AndroidStreamCacheWrite {
    public fun append(bytes: ByteArray, offset: Int, length: Int)
    public fun appendAt(bytes: ByteArray, offset: Int, length: Int, resourceOffset: Long) { append(bytes, offset, length) }
    public fun isComplete(): Boolean = false
    public fun finish()
    public fun abort()
}

/**
 * Tees only bytes Media3 consumes, including its validation prefix. The sink follows an immutable
 * playback resource across its range opens, so MP4 tail probes and seeks can fill holes without
 * another HTTP fetch. Only full coverage promotes; track teardown discards incomplete writes.
 */
internal class AndroidCachingPlaybackResource(
    private val upstream: AndroidPlaybackResource,
    private val plan: RemotePlaybackWirePlan,
    private val source: AndroidLocalPlaybackSource?,
) : AndroidPlaybackResource, AutoCloseable {
    private val lock = Any()
    private var writer: AndroidStreamCacheWrite? = null
    private var total: Long? = null
    private var begun = false
    private val terminal = AtomicBoolean()
    /** Bytes read and not yet given to [writer], which records every piece: the player reads a few hundred at a time. */
    private var gathered = ByteArray(0)
    private var gatheredCount = 0
    private var gatheredFrom = 0L

    override fun open(position: Long, length: Long): AndroidPlaybackResponse = open(position, length, null)
    override fun abortOpening() = upstream.abortOpening()

    override fun open(position: Long, length: Long, ifRange: String?): AndroidPlaybackResponse {
        val response = upstream.open(position, length, ifRange)
        val bodyLength = (response.headers.contentLength as? PlaybackContentLength.Exact)?.byteCount
        val range = if (response.status == 206) Regex("bytes (\\d+)-(\\d+)/(\\d+)")
            .matchEntire(response.headers.contentRange.orEmpty().trim())?.groupValues?.drop(1)?.map { it.toLongOrNull() } else null
        val fullLength = if (response.status == 200) bodyLength else range?.getOrNull(2)
        val valid = when (response.status) {
            200 -> position == 0L && length < 0
            206 -> range?.size == 3 && range.all { it != null } && range[0] == position &&
                range[1]!! >= position && range[1]!! < range[2]!! &&
                (bodyLength == null || bodyLength == range[1]!! - position + 1)
            else -> false
        }
        val createWriter = synchronized(lock) {
            if (!valid || (begun && total != fullLength)) abortLocked()
            if (valid && !begun && !terminal.get()) {
                // Reserve the one creation attempt before leaving the lock. Another range may
                // retire this resource meanwhile, but cannot start a second writer.
                begun = true; total = fullLength
                true
            } else false
        }
        if (createWriter) {
            // The source may need the main thread to open its download controller. Teardown on
            // that thread must be able to close this resource without waiting for the factory.
            val created = try { source?.beginStreamCacheWrite(plan, response.status,
                response.headers.contentType, fullLength, position) } catch (_: Exception) { null }
            val installed = synchronized(lock) {
                if (terminal.get()) false else { writer = created; true }
            }
            // The reader and deferred cleanup hand off the writer under the same lock.
            // A late writer cannot receive bytes or promote after the resource was retired.
            if (!installed) try { created?.abort() } catch (_: Exception) {}
        }
        var readBytes = 0L
        val input = object : InputStream() {
            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
            }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val count = try { response.input.read(buffer, offset, length) }
                    catch (failure: Exception) { this@AndroidCachingPlaybackResource.close(); throw failure }
                synchronized(lock) {
                    if (terminal.get()) return@synchronized
                    if (count > 0) {
                        val resourceOffset = position + readBytes
                        readBytes += count
                        if (bodyLength != null && readBytes > bodyLength) abortLocked()
                        else try {
                            gatherLocked(buffer, offset, count, resourceOffset)
                            if (bodyLength != null && readBytes == bodyLength) writeLocked()
                        } catch (_: Exception) { abortLocked() }
                    } else if (count < 0) {
                        if (bodyLength != null && readBytes != bodyLength) abortLocked()
                        else if (response.status == 200 && fullLength == null) finishLocked()
                        // Known-length writes with a hole survive this response's EOF.
                    }
                }
                return count
            }
        }
        return AndroidPlaybackResponse(response.status, response.headers, input, response.authorizeRead) {
            synchronized(lock) {
                if (terminal.get()) return@synchronized abortLocked()
                try { writeLocked() } catch (_: Exception) { abortLocked() }
                // Legacy sequential sinks need no extra EOF read after an exact complete200.
                if (response.status == 200 && bodyLength != null && readBytes == bodyLength) finishLocked()
                else if (bodyLength != null && readBytes < bodyLength && response.status == 200) abortLocked()
            }
            response.close()
        }.also { it.routeTransportFailure = response.routeTransportFailure }
    }

    private fun gatherLocked(bytes: ByteArray, offset: Int, count: Int, resourceOffset: Long) {
        if (writer == null) return
        if (gatheredCount > 0 && (gatheredFrom + gatheredCount != resourceOffset || gatheredCount + count > PIECE)) writeLocked()
        if (count >= PIECE) return appendLocked(bytes, offset, count, resourceOffset)
        if (gathered.isEmpty()) gathered = ByteArray(PIECE)
        if (gatheredCount == 0) gatheredFrom = resourceOffset
        bytes.copyInto(gathered, gatheredCount, offset, offset + count)
        gatheredCount += count
    }

    private fun writeLocked() {
        val count = gatheredCount
        gatheredCount = 0
        if (count > 0) appendLocked(gathered, 0, count, gatheredFrom)
    }

    private fun appendLocked(bytes: ByteArray, offset: Int, count: Int, resourceOffset: Long) {
        writer?.appendAt(bytes, offset, count, resourceOffset)
        if (writer?.isComplete() == true) finishLocked()
    }

    private fun finishLocked() {
        if (terminal.get()) return
        try { writeLocked() } catch (_: Exception) { return abortLocked() }
        if (!terminal.compareAndSet(false, true)) return
        val held = writer; writer = null
        try { held?.finish() } catch (_: Exception) { try { held?.abort() } catch (_: Exception) {} }
    }
    private fun abortLocked() {
        terminal.set(true)
        gatheredCount = 0
        val held = writer; writer = null
        try { held?.abort() } catch (_: Exception) {}
    }
    override fun close() {
        // A reader can hold the lock across a database call. Retire now, clean up after that read.
        if (terminal.compareAndSet(false, true)) {
            CoroutineScope(Dispatchers.IO).launch { synchronized(lock) { abortLocked() } }
        }
    }

    private companion object {
        /** A few seconds of music. */
        const val PIECE = 64 * 1024
    }
}
