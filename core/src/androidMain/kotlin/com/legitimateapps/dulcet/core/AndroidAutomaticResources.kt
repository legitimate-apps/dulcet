package com.legitimateapps.dulcet.core

import android.os.Looper
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Measures real HTTP payload speed on [upstream] in 32 KiB windows (spec §12.5). Wrapping the
 * HTTP resource beneath caching/prefetch/ahead layers guarantees local files and disk-buffered
 * bytes are never mistaken for network throughput.
 */
internal class AndroidMeasuredPlaybackResource(
    private val upstream: AndroidPlaybackResource,
    private val enableOpeningTimeout: Boolean,
    private val onSample: (kbps: Double, totalBytes: Long) -> Unit,
    private val clock: () -> SpeedClockReading = SpeedClockReading::now,
) : AndroidPlaybackResource, AutoCloseable {
    private val activeWindows = CopyOnWriteArraySet<PlaybackTransferWindow>()
    private val openingWindowPending = AtomicBoolean(enableOpeningTimeout)
    private val openingTimeoutScheduled = AtomicBoolean(false)
    @Volatile private var openingTimeoutFuture: ScheduledFuture<*>? = null
    @Volatile private var closed = false

    /** Drops only the in-flight partial window so a pause or path hiccup doesn't blind the rest of the song. */
    fun resetMeasurementWindows() {
        openingWindowPending.set(false)
        openingTimeoutFuture?.cancel(false)
        openingTimeoutFuture = null
        activeWindows.forEach { it.resetWindow() }
    }

    fun discardMeasurementWindows() {
        openingWindowPending.set(false)
        openingTimeoutFuture?.cancel(false)
        openingTimeoutFuture = null
        activeWindows.forEach { it.discard() }
    }

    override fun abortOpening() = upstream.abortOpening()

    override fun open(position: Long, length: Long): AndroidPlaybackResponse = open(position, length, null)

    override fun open(position: Long, length: Long, ifRange: String?): AndroidPlaybackResponse {
        val response = upstream.open(position, length, ifRange)
        if (closed || (response.status != 200 && response.status != 206)) return response
        val total = responseTotalLength(response)
        val window = PlaybackTransferWindow(clock)
        activeWindows += window
        var lastReturned: SpeedClockReading? = null
        val input = object : InputStream() {
            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (length == 0) return 0
                val before = clock()
                val prev = lastReturned
                // Gap between reads means the player paused draining (full buffer or held); drop
                // the partial window so idle wait time does not skew network speed.
                if (prev != null) {
                    val gap = prev.elapsedTo(before)
                    if (gap == null || gap > IDLE_GAP_SECONDS) window.resetWindow()
                }
                val n = response.input.read(buffer, offset, length)
                if (n > 0) {
                    val after = clock()
                    lastReturned = after
                    val sample = window.measure(n, after)
                    if (sample != null) {
                        clearOpeningTimeout()
                        if (!closed) onSample(sample, total)
                    } else if (openingWindowPending.get()) {
                        if (n >= PlaybackTransferWindow.WINDOW_BYTES) {
                            clearOpeningTimeout()
                        } else if (total > PlaybackTransferWindow.WINDOW_BYTES &&
                            openingTimeoutScheduled.compareAndSet(false, true)
                        ) {
                            scheduleOpeningTimeout(window, after, total)
                        }
                    }
                }
                return n
            }
        }
        return AndroidPlaybackResponse(response.status, response.headers, input, response.authorizeRead) {
            activeWindows.remove(window)
            response.close()
        }.also { it.routeTransportFailure = response.routeTransportFailure }
    }

    private fun scheduleOpeningTimeout(window: PlaybackTransferWindow, startedAt: SpeedClockReading, total: Long) {
        openingTimeoutFuture = TIMER.schedule({
            if (closed || !window.measuresSpeed) return@schedule
            if (startedAt.elapsedTo(clock()) == null) return@schedule
            if (openingWindowPending.compareAndSet(true, false)) {
                onSample(PlaybackTransferWindow.OPENING_TIMEOUT_KBPS, total)
            }
        }, (PlaybackTransferWindow.OPENING_TIMEOUT_SECONDS * 1_000).toLong(), TimeUnit.MILLISECONDS)
    }

    private fun clearOpeningTimeout() {
        openingWindowPending.set(false)
        openingTimeoutFuture?.cancel(false)
        openingTimeoutFuture = null
    }

    override fun close() {
        closed = true
        discardMeasurementWindows()
        activeWindows.clear()
    }

    companion object {
        private const val IDLE_GAP_SECONDS = 0.25
        private val CONTENT_RANGE_TOTAL = Regex("bytes\\s+\\d+-\\d+/(\\d+)", RegexOption.IGNORE_CASE)
        private val TIMER = ScheduledThreadPoolExecutor(1, ThreadFactory { r ->
            Thread(r, "dulcet-speed-timer").apply { isDaemon = true }
        }).apply { removeOnCancelPolicy = true }

        internal fun responseTotalLength(response: AndroidPlaybackResponse): Long {
            if (response.status == 206) {
                CONTENT_RANGE_TOTAL.matchEntire(response.headers.contentRange.orEmpty().trim())
                    ?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { return it }
            }
            return (response.headers.contentLength as? PlaybackContentLength.Exact)?.byteCount ?: 0L
        }
    }
}

/**
 * Reads a lighter MP3 representation ahead (header at 0 + body chunks starting just before the
 * playing original's buffered end) while the original plays out its buffer (spec §12.5). Once
 * promoted, ExoPlayer reads the header and starting audio instantaneously from the temp file and
 * continues transparently from [upstream] past the pre-read range.
 */
internal class AndroidLighterAheadResource(
    private val upstream: AndroidPlaybackResource,
    private val acceptedContainers: List<AudioContainer>,
    private val targetAudioOffsetBytes: Long,
    private val prefetchDir: File,
    private val readyAudioOffsetBytes: Long = targetAudioOffsetBytes + MIN_READY_BYTES,
) : AndroidPlaybackResource, AutoCloseable {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    @Volatile private var promoted = false
    @Volatile private var readyForSwap = false
    private var closed = false
    private var failed = false
    private var opened = false
    private var totalLength = 0L
    private var headerEnd = 0L
    private var aheadStart = 0L
    private var aheadEnd = 0L
    private var baseHeaders: AuthenticatedEndpointResponseHeaders? = null
    private var etag: String? = null
    private var authorizeRead: () -> Unit = {}
    private var routeTransportFailure: (() -> Unit)? = null
    private var tempFile: File? = null
    private var writerFile: RandomAccessFile? = null
    private val readerFiles = mutableSetOf<RandomAccessFile>()
    private var activeBgResponse: AndroidPlaybackResponse? = null

    val isReadyForSwap: Boolean get() = readyForSwap && !closed && !failed

    fun markPromoted() {
        val bg = lock.withLock {
            promoted = true
            changed.signalAll()
            activeBgResponse.also { activeBgResponse = null }
        }
        if (bg != null) {
            val closeBg = Runnable { runCatching { bg.close() } }
            if (Looper.myLooper() == Looper.getMainLooper()) Dispatchers.IO.dispatch(EmptyCoroutineContext, closeBg)
            else closeBg.run()
        }
    }

    override fun abortOpening() = upstream.abortOpening()

    /** Runs on IO: reads the MP3 header (32 KiB) then 64 KiB body chunks from [targetAudioOffsetBytes]. */
    fun readAhead(onReadyForSwap: () -> Unit, onFailed: () -> Unit) {
        var signaledReady = false
        var readyGoal = 0L
        try {
            val headerResp = upstream.open(0L, HEADER_CHUNK_BYTES)
            lock.withLock {
                if (closed) { runCatching { headerResp.close() }; return }
                activeBgResponse = headerResp
            }
            try {
                headerResp.authorizeRead()
                if (headerResp.status != 206 && headerResp.status != 200) {
                    throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
                }
                val total = AndroidMeasuredPlaybackResource.responseTotalLength(headerResp)
                if (total <= 0L) throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
                val prefix = readAndValidatePlaybackPrefix(acceptedContainers, headerResp, requiresSignature = true)
                val expectedHeaderEnd = if (headerResp.status == 206) minOf(HEADER_CHUNK_BYTES, total) else total
                val headerBuf = java.io.ByteArrayOutputStream(expectedHeaderEnd.toInt().coerceAtMost(HEADER_CHUNK_BYTES.toInt()))
                headerBuf.write(prefix.bytes)
                val scratch = ByteArray(16_384)
                if (!prefix.hitEof) {
                    while (headerBuf.size().toLong() < expectedHeaderEnd) {
                        if (lock.withLock { closed }) return
                        headerResp.authorizeRead()
                        val want = minOf(scratch.size.toLong(), expectedHeaderEnd - headerBuf.size()).toInt()
                        val n = headerResp.input.read(scratch, 0, want)
                        if (n < 0) break
                        if (n > 0) headerBuf.write(scratch, 0, n)
                    }
                }
                val headerBytes = headerBuf.toByteArray()
                val audioStart = id3v2TagSize(headerBytes)
                val start = maxOf(headerBytes.size.toLong(), minOf(total, audioStart + targetAudioOffsetBytes.coerceAtLeast(0L)))
                readyGoal = minOf(total, maxOf(start + MIN_READY_BYTES, audioStart + readyAudioOffsetBytes.coerceAtLeast(0L)))
                lock.withLock {
                    if (closed) return
                    writeLocked(0L, headerBytes, 0, headerBytes.size)
                    totalLength = total
                    headerEnd = headerBytes.size.toLong()
                    aheadStart = start
                    aheadEnd = start
                    baseHeaders = headerResp.headers
                    etag = strongEtag(headerResp.headers.etag)
                    authorizeRead = headerResp.authorizeRead
                    routeTransportFailure = headerResp.routeTransportFailure
                    opened = true
                    changed.signalAll()
                }
            } finally {
                lock.withLock { if (activeBgResponse === headerResp) activeBgResponse = null }
                runCatching { headerResp.close() }
            }
        } catch (_: Exception) {
            val notify = lock.withLock {
                if (closed || promoted) false else { failed = true; changed.signalAll(); true }
            }
            if (notify) onFailed()
            return
        }

        if (lock.withLock { aheadStart >= totalLength }) {
            readyForSwap = true
            onReadyForSwap()
            return
        }

        val buf = ByteArray(16_384)
        var retryDelayMs = 1_000L
        while (true) {
            val (cursor, total, tag) = lock.withLock {
                if (closed || promoted || aheadEnd >= totalLength || (aheadEnd - aheadStart) >= MAX_AHEAD_BYTES) {
                    return
                }
                Triple(aheadEnd, totalLength, etag)
            }
            val len = minOf(AHEAD_CHUNK_BYTES, total - cursor)
            try {
                val resp = upstream.open(cursor, len, tag)
                lock.withLock {
                    if (closed || promoted) { runCatching { resp.close() }; return }
                    activeBgResponse = resp
                }
                try {
                    if (resp.status != 206) throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
                    val gotTotal = AndroidMeasuredPlaybackResource.responseTotalLength(resp)
                    if (gotTotal != total) throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
                    var readThisChunk = 0L
                    while (readThisChunk < len) {
                        if (lock.withLock { closed || promoted }) return
                        resp.authorizeRead()
                        val n = resp.input.read(buf, 0, minOf(buf.size.toLong(), len - readThisChunk).toInt())
                        if (n < 0) break
                        if (n > 0) {
                            val reachedReady = lock.withLock {
                                if (closed || promoted) return
                                writeLocked(cursor + readThisChunk, buf, 0, n)
                                readThisChunk += n
                                aheadEnd = cursor + readThisChunk
                                changed.signalAll()
                                aheadEnd >= readyGoal || aheadEnd >= totalLength
                            }
                            if (!signaledReady && reachedReady) {
                                signaledReady = true
                                readyForSwap = true
                                onReadyForSwap()
                            }
                        }
                    }
                    if (readThisChunk < len) throw AndroidPlaybackIOException(DomainError.Transport.Unreachable)
                    retryDelayMs = 1_000L
                } finally {
                    lock.withLock { if (activeBgResponse === resp) activeBgResponse = null }
                    runCatching { resp.close() }
                }
            } catch (_: Exception) {
                val keepRetrying = lock.withLock {
                    if (closed || promoted) return
                    if (!readyForSwap) {
                        failed = true
                        changed.signalAll()
                        false
                    } else {
                        true
                    }
                }
                if (!keepRetrying) {
                    onFailed()
                    return
                }
                // Once ready, retry the next piece after a pause rather than exiting while the original stays held.
                val deadline = System.nanoTime() + retryDelayMs * 1_000_000L
                retryDelayMs = (retryDelayMs * 2).coerceAtMost(10_000L)
                lock.withLock {
                    while (!closed && !promoted) {
                        val remaining = deadline - System.nanoTime()
                        if (remaining <= 0L) break
                        try { changed.awaitNanos(remaining) }
                        catch (_: InterruptedException) { Thread.currentThread().interrupt(); return }
                    }
                    if (closed || promoted) return
                }
            }
        }
    }

    override fun open(position: Long, length: Long): AndroidPlaybackResponse = open(position, length, null)

    override fun open(position: Long, length: Long, ifRange: String?): AndroidPlaybackResponse {
        val snap = lock.withLock {
            if (closed) throw AndroidPlaybackIOException(DomainError.Transport.Cancelled)
            if (!opened) return@withLock null
            val inHeader = position in 0L until headerEnd
            val inAhead = position in aheadStart until aheadEnd
            if (!inHeader && !inAhead) return@withLock null
            Snapshot(totalLength, if (inHeader) headerEnd else aheadEnd, inHeader, baseHeaders!!, etag, authorizeRead, routeTransportFailure)
        } ?: return upstream.open(position, length, ifRange)

        snap.authorizeRead()
        val total = snap.total
        if (position < 0L || position >= total) throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
        val whole = position == 0L && length < 0L
        val endExclusive = if (whole) total else minOf(total, if (length >= 0L) position + length else total)
        val status = if (whole) 200 else 206
        val headers = snap.headers.copy(
            contentLength = PlaybackContentLength.Exact(endExclusive - position),
            contentRange = if (status == 206) "bytes $position-${endExclusive - 1}/$total" else null,
            acceptRanges = "bytes",
        )
        val fileReader = lock.withLock {
            tempFile?.takeIf(File::exists)?.let { RandomAccessFile(it, "r").also { r -> readerFiles += r } }
        } ?: return upstream.open(position, length, ifRange)

        val streamLock = Any()
        var streamClosed = false
        var cursor = position
        var tailResp: AndroidPlaybackResponse? = null
        val input = object : InputStream() {
            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
            }

            override fun read(buffer: ByteArray, offset: Int, len: Int): Int {
                if (len == 0) return 0
                if (cursor >= endExclusive) return -1
                snap.authorizeRead()
                // Once the upstream tail is open, read exclusively from it so a racing background
                // write can never shift localLimit past cursor and repeat bytes.
                val currentTail = synchronized(streamLock) {
                    if (streamClosed) throw AndroidPlaybackIOException(DomainError.Transport.Cancelled)
                    tailResp
                }
                if (currentTail == null) {
                    val localLimit = lock.withLock {
                        if (closed) throw AndroidPlaybackIOException(DomainError.Transport.Cancelled)
                        if (snap.inHeader) headerEnd else aheadEnd
                    }
                    if (cursor < localLimit) {
                        val want = minOf(len.toLong(), minOf(endExclusive, localLimit) - cursor).toInt()
                        val n = synchronized(fileReader) { fileReader.seek(cursor); fileReader.read(buffer, offset, want) }
                        if (n <= 0) throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
                        cursor += n
                        return n
                    }
                }
                val activeTail = currentTail ?: run {
                    val reqLen = endExclusive - cursor
                    val openedTail = upstream.open(cursor, reqLen, snap.etag)
                    if (openedTail.status != 206) {
                        runCatching { openedTail.close() }
                        throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
                    }
                    val installed = synchronized(streamLock) {
                        if (streamClosed || lock.withLock { closed }) false
                        else { tailResp = openedTail; true }
                    }
                    if (!installed) {
                        runCatching { openedTail.close() }
                        throw AndroidPlaybackIOException(DomainError.Transport.Cancelled)
                    }
                    openedTail
                }
                activeTail.authorizeRead()
                val want = minOf(len.toLong(), endExclusive - cursor).toInt()
                val n = activeTail.input.read(buffer, offset, want)
                if (n > 0) cursor += n
                return n
            }
        }
        return AndroidPlaybackResponse(status, headers, input, snap.authorizeRead) {
            val tailToClose = synchronized(streamLock) {
                streamClosed = true
                tailResp.also { tailResp = null }
            }
            tailToClose?.let { runCatching { it.close() } }
            lock.withLock { readerFiles.remove(fileReader) }
            runCatching { fileReader.close() }
        }.also { it.routeTransportFailure = snap.routeTransportFailure }
    }

    private data class Snapshot(
        val total: Long,
        val localEnd: Long,
        val inHeader: Boolean,
        val headers: AuthenticatedEndpointResponseHeaders,
        val etag: String?,
        val authorizeRead: () -> Unit,
        val routeTransportFailure: (() -> Unit)?,
    )

    private fun writeLocked(offset: Long, buffer: ByteArray, srcOffset: Int, len: Int) {
        val file = writerFile ?: run {
            prefetchDir.mkdirs()
            val created = File(prefetchDir, "dulcet-lighter-${UUID.randomUUID()}.tmp")
            activePrefetchFiles += created
            tempFile = created
            RandomAccessFile(created, "rw").also { writerFile = it }
        }
        file.seek(offset)
        file.write(buffer, srcOffset, len)
    }

    override fun close() {
        var bg: AndroidPlaybackResponse? = null
        var readers = emptyList<RandomAccessFile>()
        var writer: RandomAccessFile? = null
        var file: File? = null
        lock.withLock {
            if (closed) return
            closed = true
            bg = activeBgResponse; activeBgResponse = null
            readers = readerFiles.toList(); readerFiles.clear()
            writer = writerFile; writerFile = null
            file = tempFile; tempFile = null
            changed.signalAll()
        }
        upstream.abortOpening()
        val cleanup = Runnable {
            bg?.let { runCatching { it.close() } }
            readers.forEach { runCatching { it.close() } }
            writer?.let { runCatching { it.close() } }
            file?.let { it.delete(); activePrefetchFiles -= it }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) Dispatchers.IO.dispatch(EmptyCoroutineContext, cleanup)
        else cleanup.run()
    }

    companion object {
        const val HEADER_CHUNK_BYTES: Long = 32L * 1024
        const val AHEAD_CHUNK_BYTES: Long = 64L * 1024
        const val MIN_READY_BYTES: Long = 16L * 1024
        const val MAX_AHEAD_BYTES: Long = 64L * AHEAD_CHUNK_BYTES

        internal fun id3v2TagSize(bytes: ByteArray): Long {
            if (bytes.size < 10) return 0L
            if (bytes[0] != 'I'.code.toByte() || bytes[1] != 'D'.code.toByte() || bytes[2] != '3'.code.toByte()) return 0L
            val b6 = bytes[6].toInt() and 0x7F
            val b7 = bytes[7].toInt() and 0x7F
            val b8 = bytes[8].toInt() and 0x7F
            val b9 = bytes[9].toInt() and 0x7F
            val footer = if ((bytes[5].toInt() and 0x10) != 0) 10L else 0L
            return 10L + ((b6 shl 21) or (b7 shl 14) or (b8 shl 7) or b9).toLong() + footer
        }
    }
}
