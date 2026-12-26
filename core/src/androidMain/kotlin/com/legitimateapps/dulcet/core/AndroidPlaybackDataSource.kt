package com.legitimateapps.dulcet.core

import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** No platform exception/cause or signed URI may cross into Media3's own diagnostics. */
internal class AndroidPlaybackIOException(
    val error: DomainError,
    val restartAtMediaTime: Boolean = false,
    /** We cut it ourselves for a better line: asking again at once is right, and it's no loss of the old one. */
    val cutByUs: Boolean = false,
) : IOException("Playback resource rejected")

internal object AndroidPlaybackOutagePolicy {
    const val OUTAGE_MAX_MS = 30L * 60 * 1_000
    const val OUTAGE_SLOW_AFTER_MS = 10L * 60 * 1_000
    const val OUTAGE_SLOW_INTERVAL_MS = 60_000L
    const val TLS_MAX_MS = 60_000L
    const val SILENCE_TIMEOUT_MS = 5_000L

    fun nextDataSourceDelayMs(losses: Int, elapsedMs: Long): Long? {
        if (elapsedMs >= OUTAGE_MAX_MS) return null
        if (losses <= 0) return 0L
        val base = when { losses <= 4 -> 250L shl losses; losses <= 19 -> 5_000L; else -> 15_000L }
        val delay = if (elapsedMs >= OUTAGE_SLOW_AFTER_MS) maxOf(base, OUTAGE_SLOW_INTERVAL_MS) else base
        return delay.takeIf { elapsedMs + it <= OUTAGE_MAX_MS }
    }

    fun nextRouteRecoveryDelayMs(attemptCount: Int, elapsedMs: Long, isTls: Boolean, immediate: Boolean): Long? {
        val remaining = (if (isTls) TLS_MAX_MS else OUTAGE_MAX_MS) - elapsedMs
        if (remaining <= 0L) return null
        if (isTls) {
            val scheduled = (2_000L shl minOf(attemptCount, 4)).coerceAtMost(30_000L)
            return when (val d = PlaybackRetryPolicy.decide(DomainError.Transport.Unreachable,
                scheduled.milliseconds, Duration.ZERO, elapsedMs.milliseconds)) {
                is PlaybackRetryDecision.RetryAfter -> if (immediate) 0L else d.delay.inWholeMilliseconds
                PlaybackRetryDecision.SurfaceFailure -> if (remaining > 2_000L) (if (immediate) 0L else remaining - 1_000L) else null
            }
        }
        if (immediate) return 0L
        val ramp = when (attemptCount) { 0 -> 2_000L; 1 -> 4_000L; 2 -> 8_000L; else -> 15_000L }
        return minOf(if (elapsedMs >= OUTAGE_SLOW_AFTER_MS) OUTAGE_SLOW_INTERVAL_MS else ramp, remaining)
    }

    fun isConnectivityLoss(error: DomainError): Boolean =
        error == DomainError.Transport.Unreachable || error == DomainError.Transport.Timeout

    fun isGatewayWithoutServer(status: Int, contentType: String?): Boolean =
        (status in 502..504 || status in 520..524 || status == 530) &&
            contentType?.lowercase().orEmpty().let { "json" !in it && "xml" !in it }
}

internal fun strongEtag(value: String?): String? = value?.trim()?.takeIf { tag ->
    tag.length >= 2 && tag.first() == '"' && tag.last() == '"' &&
        (1 until tag.lastIndex).all { i -> tag[i].code.let { it == 33 || it in 35..126 || it >= 128 } }
}

internal class AndroidPlaybackResponse(
    val status: Int,
    val headers: AuthenticatedEndpointResponseHeaders,
    val input: InputStream,
    val close: () -> Unit,
) {
    var authorizeRead: () -> Unit = {}
        private set
    /** Present only for an enrolled route; no caller receives a credential-bearing URL. */
    var routeTransportFailure: (() -> Unit)? = null

    constructor(status: Int, headers: AuthenticatedEndpointResponseHeaders, input: InputStream,
        authorizeRead: () -> Unit, close: () -> Unit) : this(status, headers, input, close) {
        this.authorizeRead = authorizeRead
    }
}

internal fun interface AndroidPlaybackResource {
    fun open(position: Long, length: Long): AndroidPlaybackResponse
    fun open(position: Long, length: Long, ifRange: String?): AndroidPlaybackResponse = open(position, length)
    fun abortOpening() {}
}

/**
 * The factory belongs to an immutable attempt, including its signature witness. The resource is
 * the server's for a streamed plan and the promoted file's for a downloaded one; either way no byte
 * reaches the player before the prefix has matched the signature of one of [acceptedContainers].
 * There is more than one only where a server may ignore a legacy format hint and send the original
 * (spec §12.5). The container the first response proved is recorded in [arrivedContainer], and
 * every later range must be that same container.
 */
internal class AndroidPlaybackDataSourceFactory(
    private val acceptedContainers: List<AudioContainer>,
    private val resource: AndroidPlaybackResource,
    private val observed: (Long) -> Unit = {},
    private val boundedOriginalRecovery: Boolean = false,
    private val allowByteResume: Boolean = false,
    private val isPaused: () -> Boolean = { false },
) : DataSource.Factory {
    constructor(expectedContainer: AudioContainer, resource: AndroidPlaybackResource, observed: (Long) -> Unit = {}) :
        this(listOf(expectedContainer), resource, observed)

    constructor(plan: RemotePlaybackWirePlan, resource: AndroidPlaybackResource, observed: (Long) -> Unit = {}) :
        this(plan.acceptedContainers(), resource, observed, allowByteResume = !plan.isTranscoded())

    constructor(plan: RemotePlaybackWirePlan, resource: AndroidPlaybackResource, observed: (Long) -> Unit = {},
        boundedOriginalRecovery: Boolean, isPaused: () -> Boolean = { false },
        allowByteResume: Boolean = !plan.isTranscoded()) :
        this(plan.acceptedContainers(), resource, observed, boundedOriginalRecovery && !plan.isTranscoded(),
            allowByteResume = allowByteResume, isPaused = isPaused)

    init {
        require(acceptedContainers.isNotEmpty())
    }

    @Volatile private var signatureValidated = false
    @Volatile private var streamEtag: String? = null
    @Volatile private var streamTotalLength: Long? = null
    @Volatile internal var outageStartedAtMillis: Long? = null
        private set
    private val restartAtMediaTimeFlag = AtomicBoolean(false)
    private val activeSources = CopyOnWriteArraySet<ResumableDataSource>()

    /** The container the stream's leading bytes proved; null until they have. */
    @Volatile internal var arrivedContainer: AudioContainer? = null
        private set

    fun consumeRestartAtMediaTime(): Boolean = restartAtMediaTimeFlag.getAndSet(false)
    fun outageExhausted(): Boolean = outageStartedAtMillis?.let {
        SystemClock.elapsedRealtime() - it >= AndroidPlaybackOutagePolicy.OUTAGE_MAX_MS
    } == true
    fun wakeRetries(topologyChanged: Boolean, abortOpening: Boolean = topologyChanged) {
        activeSources.forEach { it.wakeRetries(topologyChanged, abortOpening) }
    }
    @Volatile private var transfersHeld = false
    val isHeld: Boolean get() = transfersHeld
    fun holdTransfers(hold: Boolean) {
        transfersHeld = hold
        activeSources.forEach { it.setTransfersHeld(hold) }
    }
    fun setPlaybackPaused(paused: Boolean) { activeSources.forEach { it.setPlaybackPaused(paused) } }
    fun abortAll() { activeSources.forEach { it.abort() } }

    override fun createDataSource(): DataSource = ResumableDataSource()

    private data class OpenedSegment(
        val response: AndroidPlaybackResponse,
        val prefix: ByteArray,
        val exactRemaining: Long?,
        val total: Long?,
    )

    private inner class ResumableDataSource : BaseDataSource(true) {
        private val stateLock = ReentrantLock()
        private val wakeSignal = stateLock.newCondition()
        private var response: AndroidPlaybackResponse? = null
        private var reader: SegmentReader? = null
        private var spec: DataSpec? = null
        private var prefix = byteArrayOf()
        private var prefixOffset = 0
        private var remaining = C.LENGTH_UNSET.toLong()
        private var exactRemaining: Long? = null
        private var started = false
        private var deliveredThisOpen = 0L
        @Volatile private var aborted = false
        @Volatile private var closed = false
        @Volatile private var paused = isPaused()
        @Volatile private var held = transfersHeld
        private var wakePending = false
        private var topologyWoken = false
        private var besideFuture: Future<*>? = null
        private var besideResponse: AndroidPlaybackResponse? = null
        private var hedgedWin: OpenedSegment? = null
        private var hedgedError: AndroidPlaybackIOException? = null
        private var segmentGen = 0L

        private fun canResumeInPlace(): Boolean =
            allowByteResume && signatureValidated && streamEtag != null && streamTotalLength != null

        private fun hasUnreadLocalBytes(): Boolean =
            (resource as? AndroidPrefetchPlaybackResource)?.hasUnreadLocalBytes == true

        private fun nextRequestLength(maxRemaining: Long): Long = if (boundedOriginalRecovery) {
            if (maxRemaining >= 0) minOf(maxRemaining, RECOVERY_CHUNK) else RECOVERY_CHUNK
        } else maxRemaining

        private inner class SegmentReader(val resp: AndroidPlaybackResponse) {
            val chunks = ArrayDeque<Any>(4)
            val space = stateLock.newCondition()
            var stopped = false
            val task: Future<*> = IO_POOL.submit {
                val buf = ByteArray(16_384)
                try {
                    while (!stateLock.withLock { stopped }) {
                        stateLock.withLock {
                            while (held && !hasUnreadLocalBytes() && !stopped) space.await()
                            if (stopped) return@submit
                        }
                        val fromLocal = hasUnreadLocalBytes()
                        resp.authorizeRead()
                        val n = resp.input.read(buf, 0, buf.size)
                        if (n == 0) continue
                        val item: Any = if (n < 0) EOF else buf.copyOf(n)
                        val done = stateLock.withLock {
                            while ((chunks.size >= 4 || (held && !fromLocal)) && !stopped) space.await()
                            if (stopped) return@submit
                            chunks.addLast(item); wakeSignal.signalAll(); n < 0
                        }
                        if (done) return@submit
                    }
                } catch (e: Exception) {
                    stateLock.withLock { if (!stopped) { chunks.addLast(e); wakeSignal.signalAll() } }
                }
            }

            fun stop() {
                val closeIt = stateLock.withLock {
                    if (stopped) false else { stopped = true; chunks.clear(); space.signalAll(); true }
                }
                if (closeIt) { task.cancel(true); IO_POOL.submit { runCatching { resp.close() } } }
            }
        }

        private fun openAndValidate(position: Long, requestedLength: Long, isBeside: Boolean = false): OpenedSegment {
            val expectedTag = if (position > 0L) streamEtag else null
            val loaded = try {
                resource.open(position, requestedLength, expectedTag)
            } catch (_: NetworkChangedFailure) {
                try { resource.open(position, requestedLength, expectedTag) }
                catch (_: NetworkChangedFailure) { throw AndroidPlaybackIOException(DomainError.Transport.Unreachable) }
            }
            if (isBeside && !stateLock.withLock { if (closed || aborted) false else { besideResponse = loaded; true } }) {
                runCatching { loaded.close() }; throw AndroidPlaybackIOException(DomainError.Transport.Cancelled)
            }
            try {
                loaded.authorizeRead()
                val needsSignature = position == 0L
                if (!needsSignature && !signatureValidated) throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
                val validatedPrefix = readAndValidatePlaybackPrefix(arrivedContainer?.let(::listOf) ?: acceptedContainers, loaded, needsSignature)
                if (expectedTag != null && loaded.status == 200) {
                    if (!isBeside) restartAtMediaTimeFlag.set(true)
                    throw AndroidPlaybackIOException(DomainError.Transport.Unreachable, restartAtMediaTime = true)
                }
                if (needsSignature) arrivedContainer = validatedPrefix.container
                if (boundedOriginalRecovery && loaded.status != 206) throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
                val total = validateRange(loaded, position, requestedLength)
                if (expectedTag != null) {
                    val returnedTag = strongEtag(loaded.headers.etag)
                    if ((returnedTag != null && returnedTag != expectedTag) || (streamTotalLength != null && total != streamTotalLength)) {
                        if (!isBeside) restartAtMediaTimeFlag.set(true)
                        throw AndroidPlaybackIOException(DomainError.Transport.Unreachable, restartAtMediaTime = true)
                    }
                }
                if (position == 0L) {
                    signatureValidated = true
                    if (allowByteResume && !loaded.headers.acceptRanges.equals("none", ignoreCase = true) && total != null) {
                        streamEtag = strongEtag(loaded.headers.etag); streamTotalLength = total
                    }
                }
                val exact = (loaded.headers.contentLength as? PlaybackContentLength.Exact)?.byteCount
                if (exact != null && validatedPrefix.bytes.size > exact) throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
                loaded.authorizeRead()
                return OpenedSegment(loaded, validatedPrefix.bytes, exact, total)
            } catch (error: Exception) {
                runCatching { loaded.close() }
                if (!isBeside && !aborted && !closed && error is IOException &&
                    (error !is AndroidPlaybackIOException || (!error.cutByUs && !error.restartAtMediaTime && error.error.isRouteTransportFailure()))
                ) loaded.routeTransportFailure?.invoke()
                if (isBeside) stateLock.withLock { if (besideResponse === loaded) besideResponse = null }
                throw error
            }
        }

        private fun installSegmentLocked(segment: OpenedSegment): SegmentReader? {
            val old = reader
            response = segment.response
            prefix = segment.prefix; prefixOffset = 0; exactRemaining = segment.exactRemaining
            segmentGen++
            reader = if (canResumeInPlace()) SegmentReader(segment.response) else null
            return old
        }

        override fun open(dataSpec: DataSpec): Long = closed {
            check(response == null)
            if (dataSpec.uri.scheme != "dulcet" || dataSpec.uri.query != null)
                throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
            closed = false; aborted = false; paused = isPaused(); held = transfersHeld; activeSources += this
            transferInitializing(dataSpec)
            var topologyAborts = 0
            lateinit var opened: OpenedSegment
            while (true) {
                try {
                    opened = openAndValidate(dataSpec.position, nextRequestLength(dataSpec.length))
                    break
                } catch (error: AndroidPlaybackIOException) {
                    if (error.cutByUs && !aborted && !closed && topologyAborts++ < 2) continue
                    throw error
                }
            }
            stateLock.withLock { installSegmentLocked(opened) }
            spec = dataSpec
            remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong())
                minOf(dataSpec.length, opened.total?.minus(dataSpec.position) ?: dataSpec.length)
                else opened.total?.minus(dataSpec.position) ?: C.LENGTH_UNSET.toLong()
            deliveredThisOpen = 0; transferStarted(dataSpec); started = true
            remaining
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = closed {
            if (length == 0) return@closed 0
            while (true) {
                if (aborted || closed) throw AndroidPlaybackIOException(DomainError.Transport.Cancelled)
                if (remaining == 0L) return@closed C.RESULT_END_OF_INPUT
                val current = checkNotNull(response)
                current.authorizeRead()
                if (boundedOriginalRecovery && exactRemaining == 0L) {
                    val cursor = checkNotNull(spec).position + deliveredThisOpen
                    if (canResumeInPlace()) {
                        detachReader(); resumeAtCursor(cursor, immediate = true)
                    } else {
                        val continuation = checkNotNull(spec).buildUpon().setPosition(cursor).setLength(remaining).build()
                        close(); open(continuation)
                    }
                    continue
                }
                val maximum = if (remaining >= 0) minOf(length.toLong(), remaining).toInt() else length
                if (prefixOffset < prefix.size) {
                    val count = minOf(maximum, prefix.size - prefixOffset)
                    prefix.copyInto(buffer, offset, prefixOffset, prefixOffset + count)
                    prefixOffset += count; current.authorizeRead()
                    return@closed recordDelivered(count)
                }
                val activeReader = reader
                if (activeReader == null) {
                    if (held && !hasUnreadLocalBytes()) {
                        stateLock.withLock {
                            while (held && !hasUnreadLocalBytes() && !aborted && !closed) {
                                try { wakeSignal.await() }
                                catch (_: InterruptedException) { Thread.currentThread().interrupt(); throw AndroidPlaybackIOException(DomainError.Transport.Cancelled) }
                            }
                        }
                        continue
                    }
                    val count = current.input.read(buffer, offset, maximum)
                    current.authorizeRead()
                    if (count < 0) {
                        if (exactRemaining?.let { it > 0 } == true) throw AndroidPlaybackIOException(DomainError.Transport.Unreachable)
                        return@closed C.RESULT_END_OF_INPUT
                    }
                    return@closed recordDelivered(count)
                }
                val cursor = checkNotNull(spec).position + deliveredThisOpen
                val item = nextFromReader(activeReader, cursor)
                when (item) {
                    is ByteArray -> { prefix = item; prefixOffset = 0; outageStartedAtMillis = null }
                    is OpenedSegment -> {
                        val old = stateLock.withLock { installSegmentLocked(item) }
                        old?.stop(); outageStartedAtMillis = null
                    }
                    EOF -> {
                        if (exactRemaining?.let { it > 0 } != true) { current.authorizeRead(); return@closed C.RESULT_END_OF_INPUT }
                        if (!aborted && !closed) current.routeTransportFailure?.invoke()
                        detachReader(); resumeAtCursor(cursor, immediate = false)
                    }
                    TOPOLOGY_RESET -> { detachReader(); resumeAtCursor(cursor, immediate = true) }
                    is Exception -> {
                        val ioErr = (item as? AndroidPlaybackIOException) ?: AndroidPlaybackIOException(DomainError.Transport.Unreachable)
                        if (!AndroidPlaybackOutagePolicy.isConnectivityLoss(ioErr.error) || ioErr.restartAtMediaTime) throw ioErr
                        if (!aborted && !closed) current.routeTransportFailure?.invoke()
                        detachReader(); resumeAtCursor(cursor, immediate = false)
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE") C.RESULT_END_OF_INPUT
        }

        private fun nextFromReader(activeReader: SegmentReader, cursor: Long): Any {
            var waitedSince = System.currentTimeMillis()
            while (true) {
                var launchBeside: Long? = null; var staleBeside: StaleBeside? = null
                val result: Any? = stateLock.withLock {
                    if (aborted || closed) throw AndroidPlaybackIOException(DomainError.Transport.Cancelled)
                    hedgedWin?.let { win -> hedgedWin = null; return@withLock win }
                    hedgedError?.let { err -> hedgedError = null; if (err.restartAtMediaTime) restartAtMediaTimeFlag.set(true); throw err }
                    if (topologyWoken) { topologyWoken = false; staleBeside = clearBesideLocked(); return@withLock TOPOLOGY_RESET }
                    if (activeReader.chunks.isNotEmpty()) {
                        val next = activeReader.chunks.removeFirst()
                        activeReader.space.signalAll()
                        staleBeside = clearBesideLocked()
                        return@withLock next
                    }
                    val now = System.currentTimeMillis()
                    val elapsed = (now - waitedSince).coerceAtLeast(0L)
                    if (!paused && !held && (elapsed >= AndroidPlaybackOutagePolicy.SILENCE_TIMEOUT_MS || (wakePending && elapsed >= 1_000L))) {
                        wakePending = false; waitedSince = now
                        staleBeside = clearBesideLocked(); launchBeside = segmentGen
                    }
                    val waitMs = if (paused || held) AndroidPlaybackOutagePolicy.SILENCE_TIMEOUT_MS
                        else (AndroidPlaybackOutagePolicy.SILENCE_TIMEOUT_MS - (now - waitedSince)).coerceIn(50L, AndroidPlaybackOutagePolicy.SILENCE_TIMEOUT_MS)
                    if (launchBeside == null) {
                        try { wakeSignal.await(waitMs, TimeUnit.MILLISECONDS) }
                        catch (_: InterruptedException) { Thread.currentThread().interrupt(); throw AndroidPlaybackIOException(DomainError.Transport.Cancelled) }
                    }
                    null
                }
                staleBeside?.dispose()
                launchBeside?.let { gen -> submitBeside(gen, cursor, nextRequestLength(remaining)) }
                if (result != null) return result
            }
        }

        private fun detachReader() {
            val old = stateLock.withLock { val r = reader; reader = null; response = null; r }
            old?.stop()
        }

        private fun recordDelivered(count: Int): Int {
            if (remaining >= 0) remaining -= count
            exactRemaining = exactRemaining?.minus(count)
            deliveredThisOpen += count; bytesTransferred(count); observed(count.toLong())
            return count
        }

        private fun resumeAtCursor(cursor: Long, immediate: Boolean) {
            var losses = 0; var tryNow = immediate
            val started = outageStartedAtMillis ?: SystemClock.elapsedRealtime().also { outageStartedAtMillis = it }
            fun awaitWake(timeoutMs: Long?) {
                try { if (timeoutMs == null) wakeSignal.await() else wakeSignal.await(timeoutMs, TimeUnit.MILLISECONDS) }
                catch (_: InterruptedException) { Thread.currentThread().interrupt(); throw AndroidPlaybackIOException(DomainError.Transport.Cancelled) }
            }
            while (true) {
                val ready = stateLock.withLock {
                    if (aborted || closed) throw AndroidPlaybackIOException(DomainError.Transport.Cancelled)
                    if (tryNow) { tryNow = false; wakePending = false; topologyWoken = false; true }
                    else if (paused) {
                        while (paused && !aborted && !closed) awaitWake(null)
                        if (aborted || closed) throw AndroidPlaybackIOException(DomainError.Transport.Cancelled)
                        outageStartedAtMillis = SystemClock.elapsedRealtime(); losses = 0; wakePending = false; topologyWoken = false; true
                    } else if (wakePending) { wakePending = false; topologyWoken = false; true }
                    else {
                        val elapsed = (SystemClock.elapsedRealtime() - (outageStartedAtMillis ?: started)).coerceAtLeast(0L)
                        val delay = AndroidPlaybackOutagePolicy.nextDataSourceDelayMs(losses, elapsed)
                            ?: throw AndroidPlaybackIOException(DomainError.Transport.Unreachable)
                        if (delay > 0L) {
                            awaitWake(delay)
                            if (aborted || closed) throw AndroidPlaybackIOException(DomainError.Transport.Cancelled)
                            if (paused) return@withLock false
                            wakePending = false
                        }
                        topologyWoken = false
                        true
                    }
                }
                if (!ready) continue
                try {
                    val segment = openAndValidate(cursor, nextRequestLength(remaining))
                    stateLock.withLock {
                        if (aborted || closed) { runCatching { segment.response.close() }; throw AndroidPlaybackIOException(DomainError.Transport.Cancelled) }
                        installSegmentLocked(segment); outageStartedAtMillis = null
                    }
                    return
                } catch (error: AndroidPlaybackIOException) {
                    if (error.cutByUs && !aborted && !closed) continue
                    if (error.restartAtMediaTime) restartAtMediaTimeFlag.set(true)
                    if (!AndroidPlaybackOutagePolicy.isConnectivityLoss(error.error) || error.restartAtMediaTime) throw error
                    losses++
                } catch (_: Exception) { losses++ }
            }
        }

        private fun submitBeside(gen: Long, cursor: Long, reqLen: Long) {
            val future = IO_POOL.submit {
                try {
                    val segment = openAndValidate(cursor, reqLen, isBeside = true)
                    stateLock.withLock {
                        besideResponse = null; besideFuture = null
                        if (closed || aborted || segmentGen != gen || hedgedWin != null) IO_POOL.submit { runCatching { segment.response.close() } }
                        else { hedgedWin = segment; wakeSignal.signalAll() }
                    }
                } catch (error: AndroidPlaybackIOException) {
                    if (error.restartAtMediaTime) stateLock.withLock {
                        besideResponse = null; besideFuture = null
                        if (!closed && !aborted && segmentGen == gen && hedgedWin == null && hedgedError == null) {
                            hedgedError = error; wakeSignal.signalAll()
                        }
                    }
                } catch (_: Exception) { /* beside probe failure is neither the song's nor the address's */ }
            }
            if (!stateLock.withLock { if (closed || aborted || segmentGen != gen) false else { besideFuture = future; true } }) future.cancel(true)
        }

        private inner class StaleBeside(
            val future: Future<*>?,
            val response: AndroidPlaybackResponse?,
            val win: OpenedSegment?,
        ) {
            fun dispose() {
                future?.cancel(true)
                response?.let { IO_POOL.submit { runCatching { it.close() } } }
                win?.response?.let { IO_POOL.submit { runCatching { it.close() } } }
            }
        }

        private fun clearBesideLocked(): StaleBeside {
            segmentGen++
            return StaleBeside(besideFuture, besideResponse, hedgedWin).also {
                besideFuture = null; besideResponse = null; hedgedWin = null; hedgedError = null
            }
        }

        fun wakeRetries(topologyChanged: Boolean, abortOpening: Boolean = topologyChanged) {
            var shouldAbortOpen = false
            stateLock.withLock {
                if (closed || aborted) return
                wakePending = true
                if (topologyChanged) topologyWoken = true
                shouldAbortOpen = abortOpening
                wakeSignal.signalAll()
            }
            if (shouldAbortOpen) resource.abortOpening()
        }

        fun setPlaybackPaused(value: Boolean) = stateLock.withLock {
            paused = value; if (!value) wakePending = true; wakeSignal.signalAll()
        }

        fun setTransfersHeld(value: Boolean) = stateLock.withLock {
            held = value
            if (!value) {
                reader?.space?.signalAll()
                wakeSignal.signalAll()
            }
        }

        private fun releaseHandles(closing: Boolean) {
            val oldReader: SegmentReader?; val primaryToClose: AndroidPlaybackResponse?; val staleBeside: StaleBeside
            stateLock.withLock {
                if (closing) closed = true else aborted = true
                staleBeside = clearBesideLocked()
                oldReader = reader; if (closing) reader = null
                primaryToClose = if (oldReader == null) response else null
                if (closing) response = null
                wakeSignal.signalAll()
            }
            staleBeside.dispose()
            resource.abortOpening()
            oldReader?.stop()
            primaryToClose?.let { runCatching { it.close() } }
        }

        fun abort() = releaseHandles(closing = false)

        override fun getUri(): Uri? = spec?.uri
        override fun getResponseHeaders(): Map<String, List<String>> =
            response?.headers?.contentType?.let { mapOf("Content-Type" to listOf(it)) }.orEmpty()

        override fun close() {
            activeSources -= this; releaseHandles(closing = true)
            spec = null; prefix = byteArrayOf()
            if (started) transferEnded(); started = false
        }

        private inline fun <T> closed(block: () -> T): T = try { block() }
        catch (error: AndroidPlaybackIOException) {
            if (!aborted && !closed && error.error.isRouteTransportFailure()) response?.routeTransportFailure?.invoke()
            close(); throw error
        }
        catch (_: Exception) {
            if (!aborted && !closed) response?.routeTransportFailure?.invoke()
            close(); throw AndroidPlaybackIOException(DomainError.Transport.Unreachable)
        }
    }

    internal companion object {
        private const val RECOVERY_CHUNK = 262144L
        private val EOF = Any()
        private val TOPOLOGY_RESET = Any()
        internal val IO_POOL = Executors.newCachedThreadPool(ThreadFactory { r -> Thread(r, "dulcet-stream-io").apply { isDaemon = true } })
    }
}

internal class ValidatedPlaybackPrefix(val bytes: ByteArray, val container: AudioContainer, val hitEof: Boolean)

private const val MAX_PREFIX = 16 * 1024 * 1024

/** Reads and validates the response's leading bytes before any audio escapes to Media3. */
internal fun readAndValidatePlaybackPrefix(
    candidates: List<AudioContainer>,
    loaded: AndroidPlaybackResponse,
    requiresSignature: Boolean,
): ValidatedPlaybackPrefix {
    val buffer = ByteArrayOutputStream()
    val scratch = ByteArray(8192)
    var prefix = byteArrayOf()
    var arrived: AudioContainer? = null
    var hitEof = false
    while (buffer.size() < MAX_PREFIX && arrived == null) {
        val target = minOf(maxOf(scratch.size, buffer.size() * 2), MAX_PREFIX)
        while (buffer.size() < target) {
            val count = loaded.input.read(scratch, 0, minOf(scratch.size, target - buffer.size()))
            if (count < 0) { hitEof = true; break }
            if (count == 0) throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
            buffer.write(scratch, 0, count)
        }
        prefix = buffer.toByteArray()
        val declaredExact = (loaded.headers.contentLength as? PlaybackContentLength.Exact)?.byteCount
        if (prefix.inspectSubsonicBinaryEnvelope() == SubsonicBinaryEnvelopeInspection.Unknown) {
            if (hitEof) {
                if (loaded.status in 200..299) {
                    val truncated = declaredExact != null && prefix.size < declaredExact
                    throw AndroidPlaybackIOException(if (truncated) DomainError.Transport.Unreachable else DomainError.Protocol.UnexpectedBinary)
                }
            } else continue
        }
        when (val validation = validateAndroidPlaybackPrefix(candidates, loaded, prefix, requiresSignature)) {
            is PlaybackStreamValidationResult.Audio -> arrived = validation.container
            is PlaybackStreamValidationResult.Failure -> {
                if (hitEof && loaded.status in 200..299 && validation.error == DomainError.Protocol.UnexpectedBinary &&
                    declaredExact != null && prefix.size < declaredExact) {
                    throw AndroidPlaybackIOException(DomainError.Transport.Unreachable)
                }
                if (validation.error != DomainError.Protocol.UnexpectedBinary || hitEof ||
                    !requiresSignature || AudioContainer.Flac !in candidates ||
                    !prefix.take(3).toByteArray().contentEquals("ID3".toByteArray()))
                    throw AndroidPlaybackIOException(validation.error)
            }
        }
        if (hitEof) break
    }
    return ValidatedPlaybackPrefix(prefix, arrived ?: throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary), hitEof)
}

internal fun validateAndroidPlaybackPrefix(
    plan: RemotePlaybackWirePlan,
    response: AndroidPlaybackResponse,
    bytes: ByteArray,
    requiresSignature: Boolean,
): PlaybackStreamValidationResult = validateAndroidPlaybackPrefix(plan.acceptedContainers(), response, bytes, requiresSignature)

internal fun validateAndroidPlaybackPrefix(
    expectedContainer: AudioContainer,
    response: AndroidPlaybackResponse,
    bytes: ByteArray,
    requiresSignature: Boolean,
): PlaybackStreamValidationResult = validateAndroidPlaybackPrefix(listOf(expectedContainer), response, bytes, requiresSignature)

internal fun validateAndroidPlaybackPrefix(
    acceptedContainers: List<AudioContainer>,
    response: AndroidPlaybackResponse,
    bytes: ByteArray,
    requiresSignature: Boolean,
): PlaybackStreamValidationResult = PlaybackStreamValidator.validate(
    AuthenticatedEndpointResponse(
        response.status, bytes, "<redacted-url>",
        // Full-body integrity is checked as reads finish, not against this prefix.
        response.headers.copy(contentLength = null),
        RequestTrace.observed(
            endpoint = "playback-resource", method = "GET", redactedUrl = "<redacted-url>",
            authenticationLocation = AuthenticationLocation.Query,
            queryAuthenticationParameters = setOf(AuthenticationParameter.Username,
                AuthenticationParameter.SaltedToken, AuthenticationParameter.Salt),
            formAuthenticationParameters = emptySet(), channels = emptySet(),
            requestedProtocolVersion = AccountConnectionContract.protocolVersion, saltFingerprint = null,
        ),
    ), acceptedContainers, requiresSignature,
)

private fun validateRange(response: AndroidPlaybackResponse, position: Long, length: Long): Long? {
    if (response.status == 206) {
        val match = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)")
            .matchEntire(response.headers.contentRange.orEmpty())
            ?: throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
        val (start, end, total) = match.destructured.toList().map { it.toLongOrNull()
            ?: throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary) }
        if (start != position || end < start || total <= end ||
            // This loader does not concatenate partial responses. Refuse an unserved suffix.
            end - start + 1 != (if (length >= 0) minOf(length, total - start) else total - start) ||
            (response.headers.contentLength as? PlaybackContentLength.Exact)?.byteCount != end - start + 1)
            throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
        return total
    }
    if (response.status != 200 || position != 0L)
        throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
    return (response.headers.contentLength as? PlaybackContentLength.Exact)?.byteCount
}

/** Signed requests stay wholly in this loader; ExoPlayer only sees dulcet://resource. */
internal class AndroidHttpPlaybackResource(
    private val account: PlaybackEndpointAccount,
    private val plan: RemotePlaybackWirePlan,
    private val authorizer: AuthenticatedEndpointClient,
    /** Internal fixture seam; absent from every production construction path. */
    private val fixtureRequestOrigin: String? = null,
    private val currentAuthorizer: (() -> AuthenticatedEndpointClient?)? = null,
) : AndroidPlaybackResource {
    private val openingConnections = ConcurrentHashMap<HttpURLConnection, AtomicBoolean>()

    override fun abortOpening() {
        val active = openingConnections.entries.mapNotNull { (conn, flag) ->
            if (flag.compareAndSet(false, true)) conn else null
        }
        if (active.isNotEmpty()) {
            AndroidPlaybackDataSourceFactory.IO_POOL.submit { active.forEach { runCatching { it.disconnect() } } }
        }
    }

    override fun open(position: Long, length: Long): AndroidPlaybackResponse = open(position, length, null)

    override fun open(position: Long, length: Long, ifRange: String?): AndroidPlaybackResponse = try {
        val authorization = AndroidServerIdentity.authorizationEpoch(account.providerInstanceId)
            ?: throw AndroidPlaybackIOException(DomainError.Transport.Cancelled)
        fun requireAuthorization() {
            if (authorization != AndroidServerIdentity.authorizationEpoch(account.providerInstanceId) ||
                (currentAuthorizer != null && currentAuthorizer.invoke() == null))
                throw AndroidPlaybackIOException(DomainError.Transport.Cancelled)
        }
        val range = if (position > 0 || length >= 0) "bytes=$position-" +
            if (length >= 0) Math.addExact(position, length - 1).toString() else "" else null
        // Select once per HTTP open. A seek can use refreshed same-account credentials without
        // replacing its installed resource or disturbing any response already being consumed.
        val selectedAuthorizer = if (currentAuthorizer == null) authorizer
            else currentAuthorizer.invoke() ?: throw AndroidPlaybackIOException(DomainError.Transport.Cancelled)
        val prepared = runBlocking { selectedAuthorizer.prepareGetRequest(plan.endpoint, plan.parameters,
            AuthenticatedEndpointRequestOptions(range = range)) }
        requireAuthorization()
        fun requireRouteAuthorization() {
            if (!ConnectionRequestAuthorization.isCurrent(account.normalizedBaseUrl, account.username,
                    prepared.routeBaseUrl, prepared.routeGeneration)) {
                throw AndroidPlaybackIOException(DomainError.Security.ResourceOutsideRoute)
            }
        }
        requireRouteAuthorization()
        fun reportRouteFailure() {
            if (prepared.routeGeneration != null && prepared.routeAttemptGeneration != null) runBlocking {
                ConnectionRouteRegistry.reportCapturedFailure(account.normalizedBaseUrl, account.username,
                    prepared.routeBaseUrl, prepared.routeGeneration, prepared.routeAttemptGeneration)
            }
        }
        var url = prepared.url
        var hostHeader = prepared.hostHeader
        // This device's own key, where it has one.
        var keyHeader = prepared.authorization
        // Origins are compared on the address the account names, never on the pinned IP the
        // connection uses: judged by IP, a redirect to another name on the same address would keep
        // credentials, and one back to the account's own name would lose them.
        var logical = playbackLogicalUrl(url, hostHeader)
        var askedOn = prepared.askedOn
        var redirects = 0
        while (true) {
            requireAuthorization()
            requireRouteAuthorization()
            val connection = URL(url).openConnection() as HttpURLConnection
            val abortedByUs = AtomicBoolean(false)
            openingConnections[connection] = abortedByUs
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 15_000
                connection.readTimeout = 15_000
                connection.useCaches = false
                hostHeader?.let { connection.setRequestProperty("Host", it) }
                keyHeader?.let { connection.setRequestProperty("Authorization", it) }
                range?.let { connection.setRequestProperty("Range", it) }
                if (range != null && ifRange != null) connection.setRequestProperty("If-Range", ifRange)
                connection.setRequestProperty("Accept-Encoding", "identity")
                fixtureRequestOrigin?.let { connection.setRequestProperty("X-Dulcet-Playback-Origin", it) }
                if (askedOn != null) {
                    // Android sends a request again by itself when a connection it used before has died, by then perhaps over another
                    // network. So each one is new, and nothing is sent on it before it stands on the network the server was asked on.
                    // (Not bound to that network: a server behind the phone's own hotspot can't be reached that way.)
                    connection.setRequestProperty("Connection", "close")
                    connection.connect()
                    if (!ConnectionNetworkEvents.stillOn(askedOn)) throw NetworkChangedFailure()
                }
                val status = connection.responseCode
                requireAuthorization()
                if (AndroidPlaybackOutagePolicy.isGatewayWithoutServer(status, connection.contentType)) {
                    throw AndroidPlaybackIOException(DomainError.Transport.Unreachable)
                }
                ConnectionNetworkEvents.heard()
                if (status in listOf(301, 302, 303, 307, 308)) {
                    val location = connection.getHeaderField("Location")
                        ?: throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
                    requireRouteAuthorization()
                    var proposed = URL(URL(logical), location).toString()
                    if (ConnectionRouteRegistry.isEnrolled(account.normalizedBaseUrl, account.username) &&
                        (ConnectionResourcePolicy.resolve(prepared.routeBaseUrl, logical) == null ||
                            ConnectionResourcePolicy.resolve(prepared.routeBaseUrl, proposed) == null)) {
                        throw AndroidPlaybackIOException(DomainError.Security.ResourceOutsideRoute)
                    }
                    when (val decision = AccountConnectionContract.redirectDecision(logical, proposed, redirects)) {
                        RedirectPolicyDecision.PreserveCredentials ->
                            if (prepared.routeGeneration == null) askedOn = runBlocking { selectedAuthorizer.askSavedAddress() }
                        is RedirectPolicyDecision.Reject -> {
                            if (decision.reason != RedirectRejectionReason.CrossOrigin)
                                throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
                            val parsed = Uri.parse(proposed)
                            val rebuilt = parsed.buildUpon().clearQuery()
                            parsed.queryParameterNames.filterNot { it.lowercase() in ANDROID_PLAYBACK_CREDENTIAL_QUERY_NAMES }
                                .forEach { name -> parsed.getQueryParameters(name).forEach { rebuilt.appendQueryParameter(name, it) } }
                            proposed = rebuilt.build().toString()
                            keyHeader = null
                        }
                    }
                    val target = runBlocking { LocalHttpConnectionPolicy(systemHostResolver())
                        .targetFor(proposed, account.allowLocalHttp) }
                    url = Uri.parse(target.url).buildUpon()
                        .encodedQuery(Uri.parse(proposed).encodedQuery).build().toString()
                    hostHeader = target.hostHeader
                    logical = proposed
                    redirects++
                    openingConnections.remove(connection)
                    connection.disconnect()
                    continue
                }
                val declaredLength = connection.getHeaderField("Content-Length")?.toLongOrNull()?.takeIf { it >= 0 }
                val headers = AuthenticatedEndpointResponseHeaders(
                    connection.contentType,
                    // Exact, always: no plan asks for an estimate (spec §12.5), so a body that ends
                    // short of its declared length fails rather than ending the track early.
                    declaredLength?.let(PlaybackContentLength::Exact),
                    connection.getHeaderField("Retry-After"), connection.getHeaderField("Accept-Ranges"),
                    connection.getHeaderField("Content-Range"),
                    etag = connection.getHeaderField("ETag"),
                )
                val input = if (status >= 400) connection.errorStream ?: java.io.ByteArrayInputStream(byteArrayOf())
                    else connection.inputStream
                requireAuthorization()
                openingConnections.remove(connection)
                val guardedInput = object : java.io.FilterInputStream(input) {
                    override fun read(): Int {
                        requireAuthorization()
                        return super.read().also { requireAuthorization(); if (it >= 0) ConnectionNetworkEvents.heard() }
                    }
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        requireAuthorization()
                        return input.read(buffer, offset, length).also { requireAuthorization(); if (it > 0) ConnectionNetworkEvents.heard() }
                    }
                }
                return AndroidPlaybackResponse(status, headers, guardedInput, {
                    requireAuthorization(); requireRouteAuthorization()
                }) {
                    // Disconnect first so an active blocking read() unblocks instead of deadlocking input.close().
                    try { connection.disconnect() } finally { runCatching { input.close() } }
                }.also { response ->
                    if (prepared.routeGeneration != null) response.routeTransportFailure = ::reportRouteFailure
                }
            } catch (error: Exception) {
                openingConnections.remove(connection)
                connection.disconnect()
                if (abortedByUs.get()) throw AndroidPlaybackIOException(DomainError.Transport.Unreachable, cutByUs = true)
                if (error.isNetworkChanged()) throw NetworkChangedFailure()
                if (error is AndroidPlaybackIOException) {
                    if (error.error.isRouteTransportFailure()) reportRouteFailure()
                } else if (error is IOException) reportRouteFailure()
                throw error
            }
        }
        @Suppress("UNREACHABLE_CODE") throw IllegalStateException()
    } catch (error: NetworkChangedFailure) { throw error }
    catch (error: AndroidPlaybackIOException) { throw error }
    catch (error: AuthenticatedEndpointFailure) { throw AndroidPlaybackIOException(error.error) }
    catch (error: Exception) {
        if (error.isNetworkChanged()) throw NetworkChangedFailure()
        throw AndroidPlaybackIOException(DomainError.Transport.Unreachable)
    }
}

/** The URL as the account names it: the pinned connection URL with its logical authority restored. */
internal fun playbackLogicalUrl(url: String, hostHeader: String?): String =
    if (hostHeader == null) url else Uri.parse(url).buildUpon().encodedAuthority(hostHeader).build().toString()

// Exhaustive over the client's credential vocabulary: adding an authentication kind forces a
// redirect-policy decision at compile time. Wire tests separately inventory every emitted key.
internal val ANDROID_PLAYBACK_CREDENTIAL_QUERY_NAMES = AuthenticationParameter.entries.map {
    when (it) {
        AuthenticationParameter.Username -> "u"
        AuthenticationParameter.SaltedToken -> "t"
        AuthenticationParameter.Salt -> "s"
        AuthenticationParameter.LegacyPassword -> "p"
    }
}.toSet()
