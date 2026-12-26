package com.legitimateapps.dulcet.core

import android.content.Context
import android.net.ConnectivityManager
import android.os.Looper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.coroutines.EmptyCoroutineContext

internal const val MAX_WHOLE_PREFETCH_BYTES = 48L * 1024 * 1024
internal const val BEGINNING_PREFETCH_BYTES = 4L * 1024 * 1024
internal const val DATA_SAVER_BEGINNING_BYTES = 512L * 1024

internal val activePrefetchFiles = ConcurrentHashMap.newKeySet<File>()
private val CONTENT_RANGE_PATTERN = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)")

internal fun pruneStalePrefetchFiles(dir: File) {
    dir.listFiles()?.forEach { file -> if (file.isFile && file !in activePrefetchFiles) file.delete() }
}

internal fun isAndroidDataSaverActive(context: Context): Boolean = runCatching {
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
    manager.isActiveNetworkMetered && manager.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
}.getOrDefault(false)

/** Verifies a downloaded file's length and signature before appending it as a gapless preload. */
internal fun verifyLocalPlaybackPrefix(plan: AndroidLocalPlaybackPlan): Boolean {
    val file = File(plan.local.absolutePath)
    if (!file.isFile || file.length() != plan.local.exactByteLength) return false
    return try {
        val opened = AndroidLocalFilePlaybackResource(file, plan.local.exactByteLength)
            .open(0L, minOf(plan.local.exactByteLength, 65_536L))
        try { readAndValidatePlaybackPrefix(listOf(plan.local.container), opened, requiresSignature = true); true }
        finally { opened.close() }
    } catch (_: Exception) { false }
}

/**
 * Single-pump file-backed read-ahead for a preloaded remote song. The main thread writes the read
 * limit via [setReadLimit] / [markPromoted]; this resource never calls back into ExoPlayer. Media3
 * readers consume from the file, passing through to [upstream] past [contiguousEnd] or after a
 * terminal post-handover pump error.
 */
internal class AndroidPrefetchPlaybackResource(
    private val upstream: AndroidPlaybackResource,
    private val acceptedContainers: List<AudioContainer>,
    private val isTranscoded: Boolean,
    private val prefetchDir: File,
    private val onBackgroundFailure: (DomainError) -> Unit = {},
    private val onRateLimited: (DomainError.Server.Busy) -> Unit = {},
    private val maxWholeBytes: Long = MAX_WHOLE_PREFETCH_BYTES,
    private val beginningBytes: Long = BEGINNING_PREFETCH_BYTES,
) : AndroidPlaybackResource, AutoCloseable {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    @Volatile private var readLimitBytes = 0L
    @Volatile private var promoted = false
    private var closed = false; private var opened = false; private var eofReached = false; private var pumpRunning = false
    private var headers: AuthenticatedEndpointResponseHeaders? = null
    private var authorizeRead: () -> Unit = {}
    private var routeTransportFailure: (() -> Unit)? = null
    private var totalLength: Long? = null; private var contiguousEnd = 0L; private var readerPosition = 0L
    private var passedThrough = false
    private var etag: String? = null
    private var terminalError: AndroidPlaybackIOException? = null; private var retryDelayMs = 2_000L
    private var tempFile: File? = null; private var writerFile: RandomAccessFile? = null
    private val readerFiles = mutableSetOf<RandomAccessFile>()
    private var openResponse: AndroidPlaybackResponse? = null

    val isComplete: Boolean get() = lock.withLock { eofReached }
    val contiguousBytes: Long get() = lock.withLock { contiguousEnd }
    val unreadContiguousBytes: Long get() = lock.withLock { (contiguousEnd - readerPosition).coerceAtLeast(0L) }
    val hasUnreadLocalBytes: Boolean get() = lock.withLock { opened && !passedThrough && (contiguousEnd > readerPosition || eofReached) }
    override fun abortOpening() = upstream.abortOpening()
    fun setReadLimit(limitBytes: Long) { readLimitBytes = limitBytes; lock.withLock { changed.signalAll() } }
    fun markPromoted(limitBytes: Long) { promoted = true; readLimitBytes = limitBytes; lock.withLock { changed.signalAll() } }

    private fun effectiveGoalLocked(): Long {
        val limit = readLimitBytes; val total = totalLength
        if (limit <= 0L) return 0L
        if (promoted) {
            val desired = if (readerPosition > Long.MAX_VALUE - limit) Long.MAX_VALUE else readerPosition + limit
            return total?.let { minOf(it, desired) } ?: desired
        }
        return if (limit >= maxWholeBytes && total != null && total > maxWholeBytes) beginningBytes else minOf(limit, total ?: limit)
    }

    /** Opens and validates leading bytes off-main before ExoPlayer attaches the item. */
    fun prefetchOpening(): DomainError? {
        lock.withLock { if (closed) return DomainError.Transport.Cancelled; if (opened) return null; pumpRunning = true }
        var response: AndroidPlaybackResponse? = null
        try {
            val loaded = upstream.open(0L, -1L).also { response = it }
            lock.withLock {
                if (closed) { runCatching { loaded.close() }; return DomainError.Transport.Cancelled }
                openResponse = loaded
            }
            loaded.authorizeRead()
            val prefix = readAndValidatePlaybackPrefix(acceptedContainers, loaded, requiresSignature = true)
            if (loaded.status != 200) throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
            val total = (loaded.headers.contentLength as? PlaybackContentLength.Exact)?.byteCount
            val size = prefix.bytes.size.toLong()
            if (prefix.hitEof && total != null && size != total) throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
            val completeNow = prefix.hitEof || (total != null && size >= total)
            lock.withLock {
                if (closed) { runCatching { loaded.close() }; return DomainError.Transport.Cancelled }
                writeLocked(0L, prefix.bytes, 0, prefix.bytes.size)
                contiguousEnd = size; headers = loaded.headers; authorizeRead = loaded.authorizeRead
                etag = strongEtag(loaded.headers.etag)
                routeTransportFailure = loaded.routeTransportFailure; totalLength = total; eofReached = completeNow
                if (completeNow) { openResponse = null; runCatching { loaded.close() } }
                response = null; opened = true; changed.signalAll()
            }
            return null
        } catch (error: AndroidPlaybackIOException) { return error.error }
        catch (_: Exception) { return DomainError.Transport.Unreachable }
        finally { response?.let(::dropOpen); lock.withLock { pumpRunning = false; changed.signalAll() } }
    }

    /** Reads ahead up to [readLimitBytes], keeping the response open while idle and reopening if it drops. */
    fun pump() {
        lock.withLock { if (closed || !opened || eofReached || terminalError != null || pumpRunning) return; pumpRunning = true }
        val buf = ByteArray(16_384); var reopenedOnDrop = false; var activeRef: AndroidPlaybackResponse? = null
        try {
            while (true) {
                var goal = 0L; var cursor = 0L; var current: AndroidPlaybackResponse? = null
                val shouldWait = lock.withLock {
                    if (closed || eofReached || terminalError != null) return
                    goal = effectiveGoalLocked()
                    if (contiguousEnd >= goal) {
                        if (!promoted || readLimitBytes <= 0L) return
                        try { changed.await(200, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return }
                        true
                    } else { cursor = contiguousEnd; current = openResponse; false }
                }
                if (shouldWait) continue
                val reused = current != null
                val active = current ?: run {
                    if (cursor > 0L && isTranscoded) { failPump(DomainError.Transport.Unreachable); return }
                    try { reopenAt(cursor) } catch (failure: Exception) {
                        val error = (failure as? AndroidPlaybackIOException)?.error ?: DomainError.Transport.Unreachable
                        if (backoffPump(error)) continue else return
                    }
                }
                activeRef = active
                val n = try {
                    active.authorizeRead(); active.input.read(buf, 0, minOf(buf.size.toLong(), goal - cursor).toInt())
                } catch (failure: Exception) {
                    activeRef = null; dropOpen(active)
                    val error = (failure as? AndroidPlaybackIOException)?.error ?: DomainError.Transport.Unreachable
                    if (reused && !isTranscoded && !reopenedOnDrop) { reopenedOnDrop = true; continue }
                    if (isTranscoded && cursor > 0L) { failPump(error); return }
                    if (backoffPump(error)) continue else return
                }
                if (n < 0) {
                    activeRef = null; dropOpen(active)
                    val truncated = lock.withLock {
                        val total = totalLength
                        if (total == null || contiguousEnd >= total) { eofReached = true; changed.signalAll(); false } else true
                    }
                    if (!truncated) return
                    if (reused && !isTranscoded && !reopenedOnDrop) { reopenedOnDrop = true; continue }
                    if (isTranscoded) { failPump(DomainError.Transport.Unreachable); return }
                    if (backoffPump(DomainError.Transport.Unreachable)) continue else return
                }
                if (n > 0) {
                    reopenedOnDrop = false; retryDelayMs = 2_000L
                    lock.withLock {
                        if (closed) return
                        writeLocked(cursor, buf, 0, n); contiguousEnd = cursor + n
                        if (totalLength != null && contiguousEnd >= totalLength!!) {
                            eofReached = true; if (openResponse === active) openResponse = null; runCatching { active.close() }
                        }
                        changed.signalAll()
                    }
                }
                activeRef = null
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            activeRef?.let(::dropOpen)
            val ioError = (failure as? AndroidPlaybackIOException) ?: AndroidPlaybackIOException(DomainError.Transport.Unreachable)
            lock.withLock { terminalError = ioError; changed.signalAll() }
        } finally { lock.withLock { pumpRunning = false; changed.signalAll() } }
    }

    private fun backoffPump(error: DomainError): Boolean {
        if (promoted || error is DomainError.Auth) { failPump(error); return false }
        val waitMs = if (error is DomainError.Server.Busy) {
            onRateLimited(error)
            maxOf(retryDelayMs, (error.retryAfter?.inWholeMilliseconds ?: 5_000L).coerceAtLeast(1_000L))
        } else retryDelayMs
        retryDelayMs = (retryDelayMs * 2).coerceAtMost(30_000L)
        val deadline = System.nanoTime() + waitMs * 1_000_000L
        return lock.withLock {
            while (!closed && !promoted && readLimitBytes > 0L && terminalError == null) {
                val remaining = deadline - System.nanoTime(); if (remaining <= 0L) break
                try { changed.awaitNanos(remaining) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return@withLock false }
            }
            !closed && !eofReached && terminalError == null && (promoted || readLimitBytes > 0L)
        }
    }

    private fun reopenAt(cursor: Long): AndroidPlaybackResponse {
        val loaded = upstream.open(cursor, -1L, if (cursor > 0L) etag else null)
        if (loaded.status != (if (cursor > 0L) 206 else 200)) {
            try { readAndValidatePlaybackPrefix(acceptedContainers, loaded, requiresSignature = false) }
            finally { runCatching { loaded.close() } }
            throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
        }
        if (cursor > 0L && CONTENT_RANGE_PATTERN.matchEntire(loaded.headers.contentRange.orEmpty().trim())
                ?.groupValues?.getOrNull(1)?.toLongOrNull() != cursor) {
            runCatching { loaded.close() }; throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
        }
        lock.withLock {
            if (closed) { runCatching { loaded.close() }; throw AndroidPlaybackIOException(DomainError.Transport.Cancelled) }
            openResponse = loaded
        }
        return loaded
    }

    private fun dropOpen(response: AndroidPlaybackResponse) {
        lock.withLock { if (openResponse === response) openResponse = null }; runCatching { response.close() }
    }

    private fun failPump(error: DomainError) {
        if (promoted) lock.withLock { terminalError = AndroidPlaybackIOException(error); changed.signalAll() }
        else onBackgroundFailure(error)
    }

    override fun open(position: Long, length: Long): AndroidPlaybackResponse = open(position, length, null)

    override fun open(position: Long, length: Long, ifRange: String?): AndroidPlaybackResponse {
        var baseHeaders = AuthenticatedEndpointResponseHeaders(null, null, null, null, null)
        var authCheck: () -> Unit = {}; var routeFailure: (() -> Unit)? = null; var total: Long? = null; var passthrough = false
        lock.withLock {
            if (closed) throw AndroidPlaybackIOException(DomainError.Transport.Cancelled)
            passthrough = !opened || (!eofReached && (position > contiguousEnd || (terminalError != null && (position == contiguousEnd || totalLength == null))))
            if (passthrough && position > readerPosition) readerPosition = position
            passedThrough = passthrough
            headers?.let { baseHeaders = it }; authCheck = authorizeRead; routeFailure = routeTransportFailure; total = totalLength
        }
        if (passthrough) return upstream.open(position, length, ifRange)
        authCheck()
        if (total != null && (position < 0 || position >= total)) throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
        val whole = position == 0L && length < 0L
        val endExclusive = if (whole) total ?: Long.MAX_VALUE else minOf(total ?: Long.MAX_VALUE, if (length >= 0L) position + length else Long.MAX_VALUE)
        val status = if (whole) 200 else 206
        val respHeaders = baseHeaders.copy(
            contentLength = if (endExclusive == Long.MAX_VALUE) null else PlaybackContentLength.Exact(endExclusive - position),
            contentRange = if (status == 206 && total != null) "bytes $position-${endExclusive - 1}/$total" else null,
        )
        val reader = lock.withLock { tempFile?.takeIf(File::exists)?.let { RandomAccessFile(it, "r").also { r -> readerFiles += r } } }
        var cursor = position
        val input = object : InputStream() {
            override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 255 }
            override fun read(buffer: ByteArray, offset: Int, len: Int): Int {
                if (len == 0) return 0; if (cursor >= endExclusive) return -1
                val maxWant = minOf(len.toLong(), endExclusive - cursor).toInt()
                while (true) {
                    authCheck()
                    val available = lock.withLock {
                        if (closed) throw AndroidPlaybackIOException(DomainError.Transport.Cancelled)
                        val avail = contiguousEnd - cursor
                        if (avail > 0L) avail else {
                            terminalError?.let { throw it }
                            if (eofReached) -1L else {
                                try { changed.await(200, TimeUnit.MILLISECONDS) }
                                catch (_: InterruptedException) { Thread.currentThread().interrupt(); throw AndroidPlaybackIOException(DomainError.Transport.Cancelled) }
                                0L
                            }
                        }
                    }
                    if (available < 0L) return -1; if (available == 0L) continue
                    val handle = reader ?: throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
                    val n = synchronized(handle) { handle.seek(cursor); handle.read(buffer, offset, minOf(maxWant.toLong(), available).toInt()) }
                    if (n <= 0) throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
                    cursor += n
                    lock.withLock { if (cursor > readerPosition) { readerPosition = cursor; if (promoted && readLimitBytes > 0L) changed.signalAll() } }
                    return n
                }
            }
        }
        return AndroidPlaybackResponse(status, respHeaders, input, authCheck) {
            reader?.let { lock.withLock { readerFiles.remove(it) }; runCatching { it.close() } }
        }.also { it.routeTransportFailure = routeFailure }
    }

    private fun writeLocked(offset: Long, buffer: ByteArray, srcOffset: Int, len: Int) {
        val file = writerFile ?: run {
            prefetchDir.mkdirs()
            val created = File(prefetchDir, "dulcet-prefetch-${UUID.randomUUID()}.tmp")
            activePrefetchFiles += created; tempFile = created
            RandomAccessFile(created, "rw").also { writerFile = it }
        }
        file.seek(offset); file.write(buffer, srcOffset, len)
    }

    override fun close() {
        var resp: AndroidPlaybackResponse? = null; var readers = emptyList<RandomAccessFile>()
        var writer: RandomAccessFile? = null; var file: File? = null
        lock.withLock {
            if (closed) return
            closed = true; resp = openResponse; openResponse = null; readers = readerFiles.toList(); readerFiles.clear()
            writer = writerFile; writerFile = null; file = tempFile; tempFile = null; changed.signalAll()
        }
        val cleanup = Runnable {
            resp?.let { runCatching { it.close() } }; readers.forEach { runCatching { it.close() } }
            writer?.let { runCatching { it.close() } }; file?.let { it.delete(); activePrefetchFiles -= it }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) Dispatchers.IO.dispatch(EmptyCoroutineContext, cleanup) else cleanup.run()
    }
}
