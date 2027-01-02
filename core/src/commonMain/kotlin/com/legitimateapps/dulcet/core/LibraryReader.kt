package com.legitimateapps.dulcet.core

import com.legitimateapps.dulcet.database.DulcetDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CloseableCoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.*
import okio.FileSystem
import okio.Path.Companion.toPath
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The reader of spec §16.8–§16.20, one per account: live source, seen-cache, catalog epoch,
 * windows, detail look-ahead and eviction. Every screen is published FROM the cache, online and
 * offline alike; a live response is written through first and never rendered beside a cached one.
 *
 * **Threading — confined, and enforced (§16.18).** A reader lives on ONE dedicated serial thread
 * that is never the main thread: production code runs it on [newLibraryReaderDispatcher]. It is
 * created on that thread, and every entry point — here and on every handle — checks that it is
 * called there and throws otherwise. All database work, including eviction, therefore happens off
 * the main thread, and nothing here needs a lock. Listeners are called on the reader's thread; the
 * platform facade hops each publication to the main thread. Nothing raised inside the reader
 * escapes [scope]: a handle converts a failure into a publication that says so, and
 * [uncaughtFailures] records anything that still reaches the backstop handler.
 *
 * **Hooks for other phases**, each a small interface with an inert default:
 * [LibraryMutationOverlay] (R1d: pending stars and ratings overlaid at publish time, §16.20),
 * [DownloadedTrackSource] (R4: playability and the downloaded-album recheck),
 * [ReconnectOutboxes] (the outbox flush that comes first on reconnect, §16.14), and
 * [LibraryPlaylistOverlay] (pending playlist edits overlaid on the playlist screens, §18.6).
 */
internal class LibraryReader(
    internal val cache: BoundSeenCache,
    private val transport: LibraryEndpointTransport,
    scope: CoroutineScope,
    internal val config: LibraryReaderConfig = LibraryReaderConfig(),
    internal val overlay: LibraryMutationOverlay = LibraryMutationOverlay.None,
    downloads: DownloadedTrackSource = DownloadedTrackSource.None,
    private val outboxes: ReconnectOutboxes = ReconnectOutboxes.None,
    private val validateServerIdentity: suspend () -> DomainError? = { null },
    private val identityAuthorization: () -> Long? = { 0L },
    internal val playlistOverlay: LibraryPlaylistOverlay = LibraryPlaylistOverlay.None,
    /**
     * Observed endpoint health for this account (§10.4). The reader holds it because the reader
     * owns [online], and the breaker is reset on the one offline-to-online transition: a
     * reconnect's, once its epoch read succeeds — whether the platform's [setOnline] requested it
     * or [reconnect] was called.
     */
    internal val breaker: EndpointCircuitBreaker = EndpointCircuitBreaker(),
    internal val hasPersonalLibrary: () -> Boolean = { false },
) {
    private val owner = currentThreadIdentity()

    internal val downloads = ReaderDownloads(downloads)

    /** Failures that reached the backstop handler instead of a publication; empty when healthy. */
    internal val uncaughtFailures = mutableListOf<Throwable>()
    internal var libraryDepthWriteError: String? = null

    /**
     * This session's lyrics reads (§18.4): the verdicts on answers refused as too large, the
     * requests that timed out, and the reads in flight that an automatic read of the same track
     * joins. Held by the reader for the reason [breaker] is: state per lyrics object would start
     * empty every time a shell asked for one. A reconnect keeps the verdicts — the size belongs to
     * the file, not the network — and forgets the timeouts, which are stamped with the breaker's
     * reset generation. After a reconnect no read joins a request admitted before it: flights are
     * stamped with the same generation.
     */
    internal val lyricsReads: LyricsReads = LyricsReads()

    /**
     * The reader's own scope: the caller's dispatcher (the reader's thread), a supervisor so one
     * failing read never cancels its siblings, and a handler so nothing escapes to the process.
     */
    internal val scope: CoroutineScope = CoroutineScope(
        scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]) +
            CoroutineExceptionHandler { _, failure -> uncaughtFailures += failure },
    )

    private val permits = Semaphore(config.serverConcurrency)
    private val handles = mutableListOf<ReaderHandle>()
    init {
        cache.openLists = { buildSet { handles.forEach { it.keepLists(this) } } }
        cache.openAlbums = { handles.mapNotNullTo(mutableSetOf()) { (it as? AlbumDetailWindow)?.openAlbumId } }
    }
    internal val lookAhead = DetailLookAhead(this)
    internal val wholeAlbums = WholeAlbumList(this)

    /** What the server last said it has altogether; null from one that doesn't say. */
    internal var serverTotals: ServerLibraryTotals? = null

    /** One writer per list: two handles on the same list serialize their live operations. */
    private val listLocks = mutableMapOf<String, Mutex>()

    internal fun listLock(listKey: String): Mutex = listLocks.getOrPut(listKey) { Mutex() }

    /**
     * Whether the reader is CONNECTED (§16.14): every window, search and look-ahead reads the server
     * only while this is true, so offline none of them issues a request. Offline, the only requests
     * are a running reconnect's own (its flush and its epoch read) and the outbox's sends, and those
     * only while [canSend]. [send] enforces it for every request, whenever that request was started:
     * one that reaches the front of the queue after the reader went offline is refused unsent
     * ([ReaderSendRefused]) — the outbox's too, once [canSend] is false — and a page answered after
     * the report sends neither its *after* reading nor a re-anchor's read. A refused read is not a
     * failed one: the screen records no failure, and the read is owed to the next reconnect.
     * It becomes true in exactly one place
     * — [reconnect], after the outbox flush and a successful epoch read — and false at once when the
     * platform reports the server unreachable, or when a step after that reconnect's transition
     * throws. A new reader starts connected.
     */
    val online: Boolean get() = connected

    /** What the server last said of each artist's best songs, and when: a page opened again starts from it, not from what was played here. */
    val topSongsRead = HashMap<String, Pair<List<String>, Long>>()

    private var connected = true

    // Reachability says nothing about who is behind the saved origin. Rejection survives network
    // and foreground reports until this reader authenticates its accepted identity again.
    internal val identityIsRejected: Boolean get() = identityRejected || identityAuthorization() == null
    // The authority stays the reader's existing state. Atomic visibility also covers queued UI replies.
    private data class IdentityState(val rejected:Boolean=false,val generation:Long=0)
    @OptIn(ExperimentalAtomicApi::class)
    private val identityState=AtomicReference(IdentityState())
    @OptIn(ExperimentalAtomicApi::class)
    private var identityRejected:Boolean
        get()=identityState.load().rejected
        set(value){identityState.store(identityState.load().copy(rejected=value))}
    @OptIn(ExperimentalAtomicApi::class)
    private var identityGeneration:Long
        get()=identityState.load().generation
        set(value){identityState.store(identityState.load().copy(generation=value))}

    /** Capture the existing reader generation and shared account epoch, never a feature-owned fence. */
    internal fun captureRequestAuthorization():()->Boolean {
        val generation=identityGeneration
        val authorization=identityAuthorization()
        return {authorization!=null && !refusesIdentity(generation,authorization)}
    }

    /** Also deliver a sanitized terminal rejection, while dropping anything from an older epoch. */
    internal fun capturePublicationAuthorization(allowRejected:Boolean):()->Boolean {
        val generation=identityGeneration
        val authorization=identityAuthorization()
        val rejected=identityRejected
        return {
            identityGeneration==generation && identityAuthorization()==authorization && identityRejected==rejected &&
                (allowRejected || (!rejected && authorization!=null))
        }
    }

    internal var extensionRevision=0L;private set
    private var extensionAnswer:Map<String,Set<Int>>?=null
    private val extensionLock=Mutex()

    init {
        (transport as? KtorLibraryEndpointTransport)?.noteFormPost(rememberedFormPost(), remembered = true)
    }

    /** Shared detection for My Library and Discover; failed or retired replies are never answers. */
    internal suspend fun readOpenSubsonicExtensions():Map<String,Set<Int>> = extensionLock.withLock {
        extensionAnswer?.let {return@withLock it}
        val revision=extensionRevision
        val result=try {
            val sent=sendChecked("getOpenSubsonicExtensions")
            val payload=parseLibraryEnvelope(sent.response.body)?.payload
                ?: throw LibraryRequestFailure(DomainError.Protocol.MalformedEnvelope)
            payload["openSubsonicExtensions"].toExtensionMapOrNull()
                ?: throw LibraryRequestFailure(DomainError.Protocol.MalformedEnvelope)
        } catch(failure:LibraryRequestFailure) {
            val absent=when(val error=failure.error) {
                is DomainError.Server.Known -> error.code==70
                is DomainError.Server.HttpStatus -> error.status==404 || error.status==501
                else -> false
            }
            if(failure is ReaderSendRefused || !absent)throw failure
            emptyMap()
        }
        if(revision!=extensionRevision)throw ReaderSendRefused()
        extensionAnswer=result
        (transport as? KtorLibraryEndpointTransport)?.noteFormPost(1 in result["formPost"].orEmpty())
        runCatching { cache.putDepthValue(CAPABILITY_CATEGORY, FORM_POST_CAPABILITY, if (1 in result["formPost"].orEmpty()) "1" else "0") }
        result
    }

    internal var downloadUsername: String? = null
    internal var downloadChecks = DownloadChecks()
    private val downloadAccess by lazy { DownloadAccess(cache.depthQueries, cache.serverId) }
    internal val canDownload: Boolean get() = downloadChecks.allowed.value ?: downloadAccess.allowed()
    private var downloadObserver: Job? = null
    internal var downloadAccessChanged: ((Boolean) -> Unit)? = null
        set(value) {
            field = value
            downloadObserver?.cancel()
            if (downloadUsername == null || value == null) return
            downloadObserver = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                downloadChecks.allowed.collect { value(it ?: downloadAccess.allowed()) }
            }
        }
    private var downloadCheck: Job? = null

    private fun refreshDownloadAccess() {
        val username = downloadUsername ?: return
        if (downloadCheck?.isActive == true || !downloadChecks.due) return
        downloadCheck = scope.launch {
            downloadChecks.check(config.monotonic, remember = downloadAccess::remember) {
                val response = try {
                    send("getUser", mapOf("username" to username)).response
                } catch (_: LibraryRequestFailure) {
                    return@check null
                }
                currentCoroutineContext().ensureActive()
                if (!online || identityIsRejected) return@check null
                downloadRole(response.statusCode, response.body)
            }
        }
    }

    private fun invalidateExtensions(){extensionRevision++;extensionAnswer=null}

    /** Last known `formPost` capability for this server: live answer first, then remembered from the last session. */
    internal fun rememberedFormPost(): Boolean =
        extensionAnswer?.let { 1 in it["formPost"].orEmpty() }
            ?: (runCatching { cache.depthValue(CAPABILITY_CATEGORY, FORM_POST_CAPABILITY) }.getOrNull() == "1")

    /** Refreshes `formPost` once per connection when online, falling back to what was last remembered. */
    internal suspend fun resolveFormPost(): Boolean {
        if (extensionAnswer == null && online) {
            try {
                readOpenSubsonicExtensions()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
            }
        }
        return rememberedFormPost()
    }

    private suspend fun validateIdentity(): DomainError? {
        val generation = identityGeneration
        val authorization = identityAuthorization()
        val failure = validateServerIdentity()
        if (failure == DomainError.Protocol.ServerIdentityChanged) {
            rejectIdentity()
        } else if (failure == null) {
            val accepted = identityAuthorization()
            // Neither an older negotiation nor a reject/accept cycle may reopen an old request.
            if (generation != identityGeneration || accepted == null ||
                (authorization != null && accepted != authorization)) {
                return DomainError.Protocol.ServerIdentityChanged
            }
            identityRejected = false
            identityAccepted?.invoke()
        }
        return failure
    }

    /** Only a successful saved-account validation can renew a feature lifetime. */
    internal var identityAccepted: (() -> Unit)? = null

    private fun rejectIdentity() {
        cancelWishRetry()
        retryOutboxes = false
        identityRejected = true
        identityGeneration += 1
        // Rejection also changes an already-offline screen; goOffline alone is then a no-op.
        revalidateSurfaces()
    }

    /** Called on the reader's owner after another account client detects a replacement. */
    internal fun rejectServerIdentity() {
        checkConfined()
        rejectIdentity()
        goOffline()
        afterFailedRead(DomainError.Protocol.ServerIdentityChanged)
    }

    private fun refusesIdentity(generation: Long, authorization: Long): Boolean =
        identityRejected || generation != identityGeneration || identityAuthorization() != authorization

    /**
     * The only way [online] changes. Coming back online resets [breaker]: failures observed before
     * the network went away say nothing about an endpoint after it came back (§10.4). The one
     * offline-to-online transition is a reconnect's, whichever entry point requested it; a
     * reconnect that fails leaves the reader offline and the breaker as it was.
     */
    /**
     * True when the platform still reports a network path (`online == true`) — for example cellular
     * away from home — but live server contact has failed with a transport error: a reconnect's
     * epoch read, or the pings of [probeServer] sent after an ordinary request failed that way or
     * had no answer for a while. One failed request alone never sets it; a single slow read must not
     * make every undownloaded track unplayable. Cleared on any successful server response or
     * connectivity state change.
     */
    internal var serverUnreachable: Boolean = false
        private set(value) {
            if (field == value) return
            field = value
            serverAwayChanged?.invoke(value)
        }

    /** Told when [serverUnreachable] changes. */
    internal var serverAwayChanged: ((Boolean) -> Unit)? = null

    /** What every screen says while the server is away, whatever its own reads did: none of them can be current. */
    internal val serverAway: DomainError? get() = if (online && serverUnreachable) DomainError.Transport.Unreachable else null

    /** [answered] false: the server has said nothing, only what was known of it no longer holds. */
    private fun setServerUnreachable(value: Boolean, republish: Boolean, answered: Boolean = true) {
        val changed = serverUnreachable != value
        serverUnreachable = value
        if (!online) return
        if (changed && republish) {
            visibleHandles().forEach(ReaderHandle::republish)
            localCollectionsChanged?.invoke()
            localPlayabilityChanged?.invoke()
        }
        if (changed && !value) {
            serverProbe?.cancel()
            serverProbe = null
            if (answered) {
                serverAnswersAgain?.invoke()
                scheduleFailedReads()
            }
        }
        if (value) keepAsking()
    }

    private val probeNow = Channel<Unit>(Channel.CONFLATED)
    private var probeRequested = false
    private var askedOnOpen: ComparableTimeMark? = null

    /** A page served from cache has no request of its own to notice the server is back. Many shelves open at once ask once. */
    internal fun checkServerOnCachedOpen() {
        if (!online || !foreground || !serverUnreachable) return
        if (askedOnOpen?.let { it.elapsedNow() < 1.seconds } == true) return
        askedOnOpen = config.monotonic.markNow()
        probeRequested = true
        probeNow.trySend(Unit)
    }

    private fun keepAsking() {
        if (serverProbe == null && online && foreground && serverUnreachable) serverProbe = scope.launch { askUntilBack() }
    }

    /**
     * The app has just opened on its saved account and signing in is still under way: nothing may
     * be read yet, and nothing suggests the server is away. Songs that would stream are offered as
     * they will be a moment later, instead of every row going from unavailable to available on
     * each launch. The first answer or failure ends it.
     */
    private var expectsServer = false

    /** [expectsServer], from the owner of the sign-in: true as one starts, false when it fails. */
    fun expectServer(expected: Boolean) {
        checkConfined()
        val before = songsCanStream
        expectsServer = expected && !connected
        if (songsCanStream == before) return
        visibleHandles().forEach(ReaderHandle::republish)
        localPlayabilityChanged?.invoke()
    }

    /** Whether a song that is not on this device can be offered as one that plays. */
    internal val songsCanStream: Boolean get() = if (online) !serverUnreachable else expectsServer

    private fun changeOnline(value: Boolean) {
        expectsServer = false
        if (value && !connected) breaker.reset()
        connected = value
        serverUnreachable = false
        serverProbe?.cancel()
        serverProbe = null
    }

    /** The `ping` that decides whether a transport failure speaks for the server; null when none is pending. */
    private var serverProbe: Job? = null

    /**
     * An ordinary request failed with a transport error while the platform reports a network path, or
     * the line has been silent ([watchSilence]). The server itself decides it ([serverAnswers]):
     * if it answers, that request's trouble is its own and nothing changes; if not, the server is
     * [serverUnreachable]. Never more than one probe at a time, never
     * for a failure of the probe's own `ping`, and never in the background (§16.11: nothing is read
     * there), where the failure leaves the flag as it was. A reconnect's own reads never ask: the
     * reconnect decides the flag itself.
     */
    private fun suspectServerUnreachable() {
        if (!online || !foreground || serverUnreachable || serverProbe != null) return
        serverProbe = scope.launch { probeServer() }
    }

    /** Decides whether the server is away: one lost packet or a handover from Wi-Fi fails a ping, and songs must not go pale for that. */
    private suspend fun probeServer() {
        val sent = requestsSent
        val answers = serverAnswers(pings = 2)
        serverProbe = null
        when (answers) {
            true -> setServerUnreachable(false, republish = true)
            false -> if (online && !serverUnreachable) setServerUnreachable(true, republish = true)
            null -> keepAsking()
        }
        // The server is there, and what is still out is watched on: asked for again and again, it is given longer each time.
        if (requestsSent == sent) patienceMillis = minOf(patienceMillis * 2, SILENCE_MAX_MILLIS)
        if (requestsOut > 0) watchSilence()
    }

    /**
     * While the server stays unreachable, the app in the foreground and the platform reporting a path: a `ping` after
     * [LibraryReaderConfig.reconnectRetryInitialMillis], then every [LibraryReaderConfig.serverProbeMaxMillis] for
     * [LibraryReaderConfig.serverProbeSlowAfter], after which the wait doubles up to
     * [LibraryReaderConfig.serverProbeSlowMaxMillis]. A returning network asks at once and resets the wait; anything
     * else from the server also wakes it, and any answered request clears the flag ([issue]) and ends this, as does
     * leaving the foreground ([setForeground]).
     */
    private suspend fun askUntilBack(): Unit = coroutineScope {
        var wait = config.reconnectRetryInitialMillis
        var started = config.monotonic.markNow()
        while (foreground && online && serverUnreachable) {
            val heard = ConnectionNetworkEvents.heardCount()
            val gen = ConnectionNetworkEvents.generation()
            ConnectionNetworkEvents.signals.await(wait, probeNow) {
                probeRequested || ConnectionNetworkEvents.heardCount() != heard ||
                    ConnectionNetworkEvents.generation() != gen
            }
            probeRequested = false
            // The ping's own answer has cleared the flag by then. Other bytes, which can answer for it, clear nothing.
            launch { if (serverAnswersPing() == true) setServerUnreachable(false, republish = true) }
            wait = if (ConnectionNetworkEvents.generation() != gen) {
                started = config.monotonic.markNow()
                config.reconnectRetryInitialMillis
            } else if (started.elapsedNow() >= config.serverProbeSlowAfter) {
                minOf(maxOf(wait * 2, config.serverProbeMaxMillis), config.serverProbeSlowMaxMillis)
            } else {
                config.serverProbeMaxMillis
            }
        }
    }

    /**
     * Whether the server answers any of [pings], which go out [LibraryReaderConfig.serverProbeAgainMillis] apart: null
     * when what failed says nothing about it (a refusal at the queue, the reader's own failure).
     */
    private suspend fun serverAnswers(pings: Int): Boolean? = coroutineScope {
        val answers = Channel<Boolean?>(pings)
        val asked = List(pings) { nth ->
            launch {
                delay(nth * config.serverProbeAgainMillis)
                answers.send(serverAnswersPing())
            }
        }
        var last: Boolean? = null
        for (ping in asked) {
            last = answers.receive()
            if (last != false) break
        }
        asked.forEach { it.cancel() }
        last
    }

    /**
     * One `ping`, without a slot and on a connection of its own, since what is out now may hold every one. On a slow
     * line it can wait behind a song: bytes from the server on any connection meanwhile answer for it.
     */
    private suspend fun serverAnswersPing(): Boolean? = coroutineScope {
        val heard = ConnectionNetworkEvents.heardCount()
        var says: Boolean? = false
        var gateway = false
        val ping = launch {
            says = try {
                issue(whileOffline = false, watched = false) { transport.ping() }.requireOk("ping", emptyMap())
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: ReaderSendRefused) {
                null
            } catch (failure: LibraryRequestFailure) {
                gateway = failure.error.isGatewayFailure
                if (gateway || failure.error == DomainError.Transport.Unreachable || failure.error == DomainError.Transport.Timeout) false else null
            } catch (failure: Throwable) {
                null
            }
        }
        val finished = Channel<Unit>(Channel.CONFLATED)
        ping.invokeOnCompletion { finished.trySend(Unit) }
        ConnectionNetworkEvents.signals.await(config.serverProbeTimeoutMillis, finished) {
            !ping.isActive || ConnectionNetworkEvents.heardCount() != heard
        }
        ping.cancel()
        if (!gateway && ConnectionNetworkEvents.heardCount() != heard) true else says
    }

    /** Ordinary requests out now, and the watch over them; no watch runs without one. */
    private var requestsOut = 0
    private var requestsSent = 0
    private var silence: Job? = null
    private var patienceMillis = config.silentRequestMillis
    private var songWaiting = false

    /** A song waits for its sound: watched like a request, since the player's own don't pass here and may be the only ones out. */
    fun songWaits(waits: Boolean) {
        checkConfined()
        if (waits == songWaiting) return
        songWaiting = waits
        if (waits) startedWaiting() else stoppedWaiting()
    }

    private fun startedWaiting() {
        requestsOut += 1
        requestsSent += 1
        patienceMillis = config.silentRequestMillis
        watchSilence()
    }

    private fun stoppedWaiting() {
        requestsOut -= 1
        if (requestsOut > 0) return
        silence?.cancel()
        silence = null
    }

    /** Has the server asked once nothing has come from it for [patienceMillis], at first [LibraryReaderConfig.silentRequestMillis]. */
    private fun watchSilence() {
        if (silence != null || !online || !foreground || serverUnreachable || serverProbe != null) return
        silence = scope.launch {
            while (true) {
                val heard = ConnectionNetworkEvents.heardCount()
                if (!ConnectionNetworkEvents.signals.await(patienceMillis) { ConnectionNetworkEvents.heardCount() != heard }) break
            }
            silence = null
            suspectServerUnreachable()
        }
    }

    /**
     * The platform's latest reachability report, and only that: nothing else writes it — a
     * [reconnect] does not — so after a failed reconnect the reader acts on the platform's last
     * report. See [canSend].
     */
    var reachable: Boolean = true
        private set

    /** Changes only when the platform replaces the usable route (§16.14). */
    var networkPathRevision = 0L
        private set

    /**
     * Whether the outbox may send now: the platform last reported the server [reachable], or the
     * reader is [online] (a successful reconnect made it so), or a reconnect is running — its flush
     * is its first step (§16.14 step 1), so user-authored data leaves before the epoch read and
     * before anything else is read. False only while the platform's last report says unreachable,
     * the reader is offline and no reconnect runs — after a failed reconnect, for instance — so a
     * tap is then kept, not sent.
     */
    internal val canSend: Boolean get() = !identityRejected && identityAuthorization() != null && (reachable || online || inFlightReconnect != null)

    /** The reconnect running now; every reconnect requested meanwhile joins it. */
    private var inFlightReconnect: Deferred<ReaderConnectionOutcome>? = null
    private var inFlightReconnectOnlyCar: Boolean = false

    /**
     * A network change ran while the phone's own screens were not in front, so only what the car
     * shows was re-read; phone pages stay marked old until the app returns to the foreground.
     */
    private var phonePagesDeferred = false

    /**
     * The retry a TRANSIENT failure of a reconnect's epoch read scheduled while the app is in the
     * foreground and the platform reports the server reachable ([scheduleReconnectRetry]); null when
     * none is pending.
     */
    private var reconnectRetry: Job? = null

    /**
     * The wait before the next such retry: [LibraryReaderConfig.reconnectRetryInitialMillis],
     * doubled by each retry scheduled, capped at [LibraryReaderConfig.reconnectRetryMaxMillis], and
     * reset by a reconnect that reads the epoch and by a return to the foreground. A server's
     * `Retry-After` is a floor under it. A duration measured by the coroutine clock (the monotonic
     * one, as the epoch cadence's); it lives in memory only and is never persisted.
     */
    private var reconnectRetryDelayMillis: Long = config.reconnectRetryInitialMillis

    /**
     * Whether the platform last reported the app in the foreground ([setForeground]). A new reader
     * is not: nothing reads on a timer — the epoch cadence or a reconnect retry — until the platform
     * says the app is in the foreground (§16.11: nothing reads the epoch in the background).
     */
    var foreground: Boolean = false
        private set

    /** True after [setForeground] reported the background, until the app returns to the foreground. */
    internal var inBackground: Boolean = false
        private set

    /**
     * Why an offline reader that the platform reports reachable is not coming back by itself: its
     * last reconnect failed in a way no timer retries — the server refused it (authentication,
     * security, not a Subsonic server, an incompatible protocol) or the reader itself failed. Every
     * screen says so instead of `offline`, until the next reachability report, return to the
     * foreground or reconnect settles it. Null otherwise; always null while [online].
     */
    internal var standstill: ReaderStandstill? = null
        private set

    /**
     * True from a reconnect's offline-to-online transition until its sequence has run every step:
     * no screen says `live` meanwhile — one whose read is coming says `revalidating` (or `loading`),
     * and one with nothing coming publishes nothing — and at the end of the sequence every screen is
     * published once more: `live` if the sequence completed, what failed if it did not. A failed
     * sequence therefore never shows a screen `live` and then takes it back.
     */
    internal var completingReconnect: Boolean = false
        private set

    /**
     * The epoch key under which the §16.14 / §16.11 sequence last ran EVERY step — the visible
     * screen revalidated and the downloaded albums rechecked — or null before any sequence started.
     * [reconnect] and [refreshEpoch] decide "the epoch changed" against this, never against
     * [sessionEpoch]: a sequence that adopted a reading and then failed has not completed, so the
     * next one still sees the change and runs every step again, the recheck included.
     */
    private var completedSequence: CompletedSequence? = null

    /** [completedSequence]'s value: [epochKey] is null when no epoch was known when it was pinned. */
    private data class CompletedSequence(val epochKey: String?)

    /** Low Data Mode or a metered connection: no speculative reads (§16.13). */
    var networkConstrained: Boolean = false
        private set

    /**
     * The latest epoch reading of this session, or null before the first one. Every successful
     * `getScanStatus` — the two-request reading and each page's *after* — updates it, keeping the
     * folder set of the last full reading.
     */
    internal var sessionEpoch: CatalogEpoch? = null
        private set

    /**
     * Whether the latest successful reading had no stamp at all (absent, or the first-scan
     * sentinel). This is the account-level fact §16.12 states once per account; a FAILED reading
     * never sets it, so a transient failure cannot label a server stamp-less.
     */
    val serverReportsNoEpoch: Boolean get() = sessionEpoch?.let { it.stamp == null } ?: false

    /** Detail rows read live in this session, for the 60-second revalidation rule. */
    internal val liveDetailReads = mutableMapOf<String, Long>()

    /** Albums whose latest detail read ran while the server was scanning: unverified (§16.12). */
    internal val detailsReadWhileScanning = mutableSetOf<String>()

    /** Lists read live in this session, by list key: the wall-clock of the latest live read. */
    internal val liveListReads = mutableMapOf<String, Long>()

    internal val listsSongsByTitle: Boolean
        get() = hasPersonalLibrary() || songSortVersion > 0 ||
            ServerIdentityPolicy.isDulcetServer(cache.depthValue(SERVER_IDENTITY_CATEGORY, SERVER_IDENTITY_KEY).orEmpty())

    private var learnedSortRevision: Long? = null
    internal val sortsLearned: Boolean get() = learnedSortRevision == extensionRevision

    internal val songSortVersion: Int
        get() = if (songSortsRefused) 0 else cache.depthValue(SONG_SORT_CATEGORY, SONG_SORT_KEY)?.toIntOrNull() ?: 0

    internal val serverSortsAlbums: Boolean
        get() = !albumSortsRefused && cache.depthValue(ALBUM_SORT_CATEGORY, SONG_SORT_KEY) == "1"

    internal var songSortsRefused = false
    internal var albumSortsRefused = false

    internal suspend fun learnServerSorts() {
        if (sortsLearned) return
        val offered = try {
            readOpenSubsonicExtensions()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            return
        }
        fun remember(category: String, extension: String, latest: Int) {
            val version = offered[extension].orEmpty().filter { it in 1..latest }.maxOrNull() ?: 0
            if (cache.depthValue(category, SONG_SORT_KEY) != version.toString()) cache.depthPut(category, SONG_SORT_KEY, version.toString())
        }
        remember(SONG_SORT_CATEGORY, "dulcetSongSort", 2)
        remember(ALBUM_SORT_CATEGORY, "dulcetAlbumSort", 1)
        learnedSortRevision = extensionRevision
    }

    /** The epoch keys under which the Songs list was found longer than the device sorts. */
    internal val songsTooManyUnder = mutableSetOf<String?>()

    /** The prefix and the last batch of Songs belong to this reader even when its window closes. */
    internal var songsPartRead: SongsPartRead? = null
    private val songPages = linkedMapOf<SongPage, Deferred<PageRead>>()
    private var canReusePages: () -> Boolean = { false }

    internal fun forgetSongPages() = songPages.clear()

    internal suspend fun songPage(key: SongPage, request: ListRequestSpec): PageRead {
        if (!canReusePages()) songPages.clear()
        if (songPages.isEmpty()) {
            val started = config.monotonic.markNow()
            val authorized = captureRequestAuthorization()
            canReusePages = { authorized() && started.elapsedNow().inWholeMilliseconds < config.revalidateWithinMillis }
        }
        songPages[key]?.takeUnless { it.isCancelled }?.let { return it.await() }
        if (songPages.size >= maxOf(2, config.wholeSongsInFlight)) songPages.remove(songPages.keys.first())
        val read = scope.async { listPage(request, key.offset, key.size, key.fill) }
        songPages[key] = read
        return read.await()
    }

    internal fun forgetSongPage(key: SongPage) { songPages.remove(key) }

    /** The epoch keys under which the albums that date the songs were read. */
    internal val songAlbumsReadUnder = mutableSetOf<String?>()

    /** When each list last had its last-access refreshed; touches are throttled (review S7). */
    internal val lastTouches = mutableMapOf<String, Long>()

    /** Throws unless called on the reader's own thread (see the class comment). */
    internal fun checkConfined() {
        check(currentThreadIdentity() == owner) {
            "LibraryReader is confined to its own thread; dispatch onto its dispatcher before calling it"
        }
    }

    // ---- Lifecycle ----------------------------------------------------------------------------------

    /**
     * The connect-time epoch reading (two requests). Returns null when it could not be read. While
     * the reader is offline it issues no request and returns null: offline reads the device only,
     * and the epoch is read by the [reconnect] that brings the reader back.
     */
    suspend fun connect(): CatalogEpoch? {
        checkConfined()
        if (!online) return null
        val identityFailure = validateIdentity()
        currentCoroutineContext().ensureActive()
        if (identityFailure != null) {
            goOffline()
            afterFailedRead(identityFailure)
            return null
        }
        return (connectEpoch() as? ReaderConnectionOutcome.Read)?.epoch
    }

    private suspend fun connectEpoch(): ReaderConnectionOutcome = readEpochReporting().also { reading ->
        if (reading is ReaderConnectionOutcome.Read) refreshDownloadAccess()
        if (reading is ReaderConnectionOutcome.Failed && sessionEpoch == null) afterFailedRead(reading.error)
    }

    /**
     * [connect], saying how it ended: the epoch THIS call read, or why it read none. While the
     * reader is offline: no request, and [ReaderConnectionOutcome.Failed] with `Unreachable`.
     */
    internal suspend fun connectReporting(): ReaderConnectionOutcome {
        checkConfined()
        if (!online) return ReaderConnectionOutcome.Failed(DomainError.Transport.Unreachable)
        return try {
            val identityFailure = validateIdentity()
            currentCoroutineContext().ensureActive()
            if (identityFailure != null) {
                goOffline()
                afterFailedRead(identityFailure)
                return ReaderConnectionOutcome.Failed(identityFailure)
            }
            val baseline = completedSequence
                ?: CompletedSequence((sessionEpoch ?: cache.storedEpoch()?.let(CatalogEpoch::fromStored))?.key)
            completedSequence = baseline
            connectEpoch().also { reading ->
                if (reading is ReaderConnectionOutcome.Read) {
                    scope.launch {
                        flushOutboxes()
                        if (!online) return@launch
                        try {
                            if (baseline.epochKey == null || baseline.epochKey != reading.epoch.key) recheckDownloadedAlbums()
                            if (online) completedSequence = CompletedSequence(reading.epoch.key)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Throwable) {
                            uncaughtFailures += failure
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            uncaughtFailures += failure
            ReaderConnectionOutcome.InternalFailure
        }
    }

    /**
     * Reconnect or return to the foreground online (§16.14), and the ONLY way back [online]. In this
     * order and nothing else: flush the outboxes (user-authored data first); read the catalog epoch;
     * then — only if that reading succeeded — mark the reader online, tell [serverAnswered], and
     * revalidate the visible screen: every open handle side by side, then every other visible
     * surface ([addVisibleSurface]: open searches); and, only if the epoch changed, re-read the
     * albums that contain downloads, one at a time. No catch-up walk, no bulk refetch, nothing re-read because it is old.
     *
     * **The offline-to-online transition.** For a reader that was offline, nothing reads the
     * server until the epoch reading has succeeded: it stays offline — every window and search
     * keeps saying so, and a keystroke searches only the device — so no search, page or look-ahead
     * can go out ahead of the flush. A reader that is already online (a foreground reconnect) stays
     * online throughout, and its screens and searches keep reading as usual, so one of their reads
     * can go out before the flush's send: a change made while connected can be overtaken (§18.3).
     *
     * From the transition until the last step, no screen says `live` ([completingReconnect]): the
     * reader is back online only when the whole sequence has run.
     *
     * A reading that fails is returned as [ReaderConnectionOutcome.Failed], and nothing after it
     * runs: no screen is revalidated. If a step after the transition throws, the reconnect returns
     * [ReaderConnectionOutcome.InternalFailure] and takes the reader offline again — exactly as an
     * unreachable report does — so it is never left online with a screen that was not revalidated.
     * A reading is adopted only once it is stored, and "the epoch changed" is judged against the
     * epoch at which the sequence last COMPLETED ([completedSequence]), so the next sequence after
     * any failure runs every step again, the downloaded-album recheck included.
     *
     * **What runs it again, for a reader left offline while the platform reports the server
     * reachable.** A TRANSIENT failure of the epoch read — a timeout, `unreachable`, a busy server
     * (its `Retry-After` a floor under the wait) or an unknown server error — is retried by itself
     * after a bounded backoff, but only while the app is in the foreground ([scheduleReconnectRetry]).
     * Any other failure — authentication, security, not a Subsonic server, an incompatible protocol,
     * or the reader's own — is never retried on a timer: it waits for the next reachability report,
     * the next return to the foreground or a reconnect the person asks for, and every screen says
     * what it is ([standstill]). A reader that was already online stays online; its screens were
     * revalidated or keep saying what failed, and the next epoch-cadence reading or reconnect runs
     * the steps it still owes.
     *
     * For its own run a reconnect lets the outbox send ([canSend]), but it never overwrites the
     * platform's [reachable] report. One reconnect runs at a time: a call made while one is
     * running joins it and returns its outcome. Cancelling a caller stops only its wait; the
     * platform reporting the server unreachable cancels the reconnect itself, and its callers
     * return [ReaderConnectionOutcome.Failed] with `unreachable`.
     */
    suspend fun reconnect(onlyCar: Boolean = false): ReaderConnectionOutcome {
        checkConfined()
        val running = inFlightReconnect
        if (!onlyCar && running != null && inFlightReconnectOnlyCar) {
            try {
                running.await()
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                return ReaderConnectionOutcome.Failed(DomainError.Transport.Unreachable)
            }
        }
        if (inFlightReconnect == null) ConnectionNetworkEvents.recheckRequested()
        val run = startReconnect(onlyCar)
        return try {
            run.await()
        } catch (cancelled: CancellationException) {
            // Either this caller was cancelled — rethrown here — or the platform reported the server
            // unreachable, which cancelled the reconnect itself.
            currentCoroutineContext().ensureActive()
            ReaderConnectionOutcome.Failed(DomainError.Transport.Unreachable)
        }
    }

    /** Optional shell observation, including retries that have no explicit caller or open window. */
    internal var reconnectObserver: ((ReaderConnectionOutcome) -> Unit)? = null

    /**
     * Told on the reader's thread each time a reconnect's epoch reading succeeds, before the open
     * screens are read again. [reconnectObserver] and the reconnect's own outcome come after them.
     */
    internal var serverAnswered: (() -> Unit)? = null

    private fun startReconnect(onlyCar: Boolean = false): Deferred<ReaderConnectionOutcome> {
        inFlightReconnect?.let { return it }
        // A reconnect starting now makes a pending retry redundant.
        reconnectRetry?.cancel()
        reconnectRetry = null
        inFlightReconnectOnlyCar = onlyCar
        val run = scope.async(start = CoroutineStart.LAZY) {
            performReconnect(onlyCar).also { outcome ->
                try { reconnectObserver?.invoke(outcome) } catch (failure: Throwable) { uncaughtFailures += failure }
            }
        }
        inFlightReconnect = run
        run.invokeOnCompletion {
            if (inFlightReconnect === run) {
                inFlightReconnect = null
                inFlightReconnectOnlyCar = false
            }
        }
        run.start()
        return run
    }

    /** The accepted server identity this session's in-memory readings were made under. */
    private var readUnderIdentity: String? = null

    /**
     * The same library under a new server identity (restored, or its database replaced) is read again
     * in full: nothing read before says "current", even where the server names the same last scan.
     */
    private fun noteServerIdentity() {
        val accepted = cache.depthValue(SERVER_IDENTITY_CATEGORY, SERVER_IDENTITY_KEY).orEmpty()
        val previous = readUnderIdentity
        readUnderIdentity = accepted
        if (previous == null || !ServerIdentityPolicy.isReplacement(previous, accepted)) return
        sessionEpoch = null
        firstEpoch = null
        completedSequence = CompletedSequence(null)
        liveDetailReads.clear()
        liveListReads.clear()
        detailsReadWhileScanning.clear()
    }

    // Writes go first on reconnect. Acknowledgements share the catalog read that follows them.
    internal var awaitingReconnectEpoch = false
        private set

    internal var checkAcknowledgements: (suspend (CatalogEpoch?) -> Unit)? = null

    private suspend fun performReconnect(onlyCar: Boolean = false): ReaderConnectionOutcome {
        invalidateExtensions()
        var transitioned = false
        return try {
            noteServerIdentity()
            val identityFailure = validateIdentity()
            noteServerIdentity()
            // The real probe answers a cancellation with `Transport.Cancelled` rather than throwing. A run
            // an unreachable report cancelled found out nothing about the server, and a fresh run owns the answer.
            currentCoroutineContext().ensureActive()
            if (identityFailure != null) {
                // This check runs ahead of the writable outboxes. The old namespace remains usable
                // offline until account UI obtains consent to replace it.
                if (online) goOffline()
                afterFailedRead(identityFailure)
                return ReaderConnectionOutcome.Failed(identityFailure)
            }
            val baseline = completedSequence
                ?: CompletedSequence((sessionEpoch ?: cache.storedEpoch()?.let(CatalogEpoch::fromStored))?.key)
            completedSequence = baseline
            awaitingReconnectEpoch = true
            val reading = try {
                flushOutboxes()
                readEpochReporting(reconnectEpochReader)
            } finally {
                awaitingReconnectEpoch = false
            }
            when (reading) {
                is ReaderConnectionOutcome.Read -> {
                    val hadDeferredPhonePages = phonePagesDeferred
                    val open = visibleHandles()
                    // Shuffle has no page: it plays what this list brings, for the car as well.
                    open.forEach { it.deferredForCar = onlyCar && !it.forCar && it.query != LibraryQuery.ShuffleSongs }
                    val revalidated = open.filterNot { it.deferredForCar }
                    phonePagesDeferred = onlyCar
                    if (!online) {
                        changeOnline(true)
                        scheduleFailedReads()
                        transitioned = true
                        completingReconnect = true
                        // Every screen says at once that it is coming back, rather than "offline"
                        // until its turn below — `revalidating` or `loading` — and none says `live`
                        // until the sequence has run every step.
                        revalidated.forEach(ReaderHandle::prepareForReconnect)
                    }
                    refreshDownloadAccess()
                    if (onlyCar) localCollectionsChanged?.invoke()
                    if (!onlyCar || revalidated.isNotEmpty()) listenNow.invalidate()
                    // The server is there from this reading on. Whoever only needs to know that —
                    // playback, a song tapped while the app was still connecting — is told now, and
                    // not after every open shelf has been read again.
                    try { serverAnswered?.invoke() } catch (failure: Throwable) { uncaughtFailures += failure }
                    // Side by side, so one slow shelf no longer holds back the ones after it, and one
                    // request short of the bound, so the page a person opens now need not wait for them.
                    val lanes = Semaphore((config.serverConcurrency - 1).coerceAtLeast(1))
                    coroutineScope {
                        revalidated.forEach { handle ->
                            launch {
                                lanes.withPermit { handle.revalidate(RevalidateCause.Reconnect) }
                            }
                        }
                    }
                    if (!onlyCar) {
                        revalidateSurfaces()
                        for (query in owedListRereads.toList()) rereadList(query)
                    }
                    if (baseline.epochKey == null || baseline.epochKey != reading.epoch.key) recheckDownloadedAlbums()
                    completedSequence = CompletedSequence(reading.epoch.key)
                    reconnectRetryDelayMillis = config.reconnectRetryInitialMillis
                    standstill = null
                    if (transitioned) {
                        completingReconnect = false
                        visibleHandles().forEach(ReaderHandle::republish)
                    } else if (onlyCar || hadDeferredPhonePages) {
                        visibleHandles().filter { !it.forCar }.forEach(ReaderHandle::republish)
                    }
                    reading
                }
                is ReaderConnectionOutcome.Failed -> {
                    if (online && foreground && (reading.error == DomainError.Transport.Unreachable || reading.error == DomainError.Transport.Timeout)) {
                        setServerUnreachable(true, republish = true)
                    }
                    afterFailedRead(reading.error)
                    reading
                }
                else -> reading
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            // The reader's own failure (its database, a hook). Before the transition nothing was
            // marked online; after it, the reader goes offline again, so the next report or
            // reconnect runs the whole sequence rather than finding the reader online. It is never
            // retried on a timer: a reader that failed once will usually fail the same way again.
            uncaughtFailures += failure
            completingReconnect = false
            try {
                if (transitioned) {
                    if (reachable) standstill = ReaderStandstill.InternalFailure
                    goOffline() // marks the reader offline before anything in it can throw, and republishes
                } else if (!online && reachable) {
                    settle(ReaderStandstill.InternalFailure)
                }
                expectServer(false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (again: Throwable) {
                uncaughtFailures += again
            }
            ReaderConnectionOutcome.InternalFailure
        }
    }

    /**
     * A reconnect's epoch read failed, and the reader is offline while the platform reports the
     * server reachable. A transient failure is retried by itself, in the foreground; any other is
     * shown for what it is and waits for a report, the foreground or the person.
     */
    private fun afterFailedRead(error: DomainError) {
        expectServer(false)
        if (!reachable) return
        val floor = error.automaticRetryFloorMillis()
        // Before the first epoch the reader starts online, but there is no successful read to refresh.
        if (online && sessionEpoch == null && floor != null) goOffline()
        if (online) {
            // It answers, so the lists stay as they are; but whoever watches the connection has been told that it failed.
            if (error is DomainError.Server.Busy && floor != null && (foreground || carVisible)) scheduleReconnectRetry(floor, whileOnline = true)
            return
        }
        if (floor == null) {
            settle(ReaderStandstill.Failed(error))
            return
        }
        settle(null)
        if (foreground || carVisible) scheduleReconnectRetry(floor)
    }

    /** Sets [standstill], republishing every screen of an offline reader when it changes. */
    private fun settle(next: ReaderStandstill?) {
        if (standstill == next) return
        standstill = next
        if (!online) visibleHandles().forEach(ReaderHandle::republish)
    }

    /**
     * After a transient failure of a reconnect's epoch read left the reader offline, in the
     * foreground, while the platform reports the server reachable: one reconnect after
     * [reconnectRetryDelayMillis] — or [floorMillis], a busy server's `Retry-After`, if longer — the
     * wait then doubled up to its cap (§16.14). A car screen can still be in front behind a locked
     * phone. Only that screen is revalidated until the app returns to the foreground.
     */
    private fun scheduleReconnectRetry(floorMillis: Long, whileOnline: Boolean = false) {
        reconnectRetry?.cancel()
        val base = reconnectRetryDelayMillis
        reconnectRetryDelayMillis = minOf(base * 2, config.reconnectRetryMaxMillis)
        val wait = maxOf(base, floorMillis)
        reconnectRetry = scope.launch {
            delay(wait)
            reconnectRetry = null
            if ((foreground || carVisible) && reachable && (whileOnline || !online)) startReconnect(onlyCar = !foreground)
        }
    }

    private val carVisible: Boolean get() = handles.any { it.forCar }

    // A page can close and reopen on another handle before the server's wait ends.
    private data class BusyRead(val error: DomainError.Server.Busy, val until: ComparableTimeMark)
    private val busyReads = mutableMapOf<LibraryQuery, BusyRead>()

    internal inner class ReadRetry(private val list: LibraryQuery? = null) {
        private val hold: BusyRead?
            get() = list?.let { busyReads[it] }?.takeUnless { it.until.hasPassedNow() }

        val busy: DomainError.Server.Busy? get() = hold?.error

        /** An answer ends the wait, also one that a person asked for before it was over. */
        fun answered(listKey: String?) {
            val wait = busyReads.remove(list ?: return) ?: return
            if (listKey == null) return
            for (handle in visibleHandles()) {
                if (handle is ListWindow && handle.query.serverList == list) handle.listAnswered(listKey, wait.error)
            }
        }

        var due: ComparableTimeMark? = null
            private set
        private var base = config.reconnectRetryInitialMillis
        // Publishing the same failure again must not restart its wait.
        private var waitingFor: DomainError? = null

        fun update(floorMillis: Long?, error: DomainError? = null) {
            if (floorMillis == null) {
                due = null
                base = config.reconnectRetryInitialMillis
            } else if (due == null || waitingFor !== error) {
                val held = hold
                if (held != null && held.error === error) {
                    due = held.until
                } else {
                    val next = config.monotonic.markNow() + maxOf(base, floorMillis).milliseconds
                    val until = maxOf(due ?: next, held?.until ?: next, next)
                    due = until
                    if (list != null && error is DomainError.Server.Busy) {
                        busyReads.entries.removeAll { (query, wait) ->
                            wait.until.hasPassedNow() && query !in owedListRereads && handles.none { it.query.serverList == query }
                        }
                        busyReads[list] = BusyRead(error, until)
                    }
                }
            }
            waitingFor = error
            if (due != null) scheduleFailedReads()
        }

        fun takeDue(): Boolean {
            if (due?.hasPassedNow() != true) return false
            due = null
            base = minOf(base * 2, config.reconnectRetryMaxMillis)
            return true
        }
    }

    private var failedReadRetry: Job? = null
    private var wakeAt: ComparableTimeMark? = null
    private var retryOutboxes = false
    private val outboxRetry = ReadRetry()
    internal val myLibraryRetry = ReadRetry()
    internal var myLibraryFailedAgain: (suspend () -> Unit)? = null

    private fun scheduleFailedReads() {
        if (!online || serverUnreachable) return
        val next = buildList<ComparableTimeMark> {
            if (foreground) {
                if (retryOutboxes) outboxRetry.due?.let { add(it) }
                myLibraryRetry.due?.let { add(it) }
                for (query in owedListRereads) busyReads[query]?.let { add(it.until) }
            }
            for (handle in handles) {
                if (foreground || handle.forCar) handle.retry.due?.let { add(it) }
            }
        }.minOrNull() ?: return
        if (failedReadRetry != null && wakeAt == next) return
        failedReadRetry?.cancel()
        wakeAt = next
        val job = scope.launch(start = CoroutineStart.LAZY) {
            delay(-next.elapsedNow())
            failedReadRetry = null
            if (!online || serverUnreachable) return@launch
            if (foreground && retryOutboxes && outboxRetry.takeDue()) {
                retryOutboxes = false
                if (canSend && busyFor() == null) flushOutboxes()
                if (!retryOutboxes) outboxRetry.update(null)
            }
            if (foreground && online && !serverUnreachable) {
                for (query in owedListRereads.toList()) {
                    val wait = busyReads[query] ?: continue
                    if (!wait.until.hasPassedNow()) continue
                    rereadList(query)
                    // An unsent read still belongs to the next reconnect, without another wake for this deadline.
                    if (busyReads[query] === wait) busyReads.remove(query)
                }
            }
            for (handle in visibleHandles()) {
                if (!online || serverUnreachable) return@launch
                if ((foreground || handle.forCar) && handle.retry.due?.hasPassedNow() == true) handle.readFailedAgain()
            }
            if (foreground && myLibraryRetry.takeDue()) myLibraryFailedAgain?.invoke()
            scheduleFailedReads()
        }
        failedReadRetry = job
        job.start()
    }

    /**
     * The in-foreground epoch cadence (§16.11 policy 1): every [LibraryReaderConfig.epochIntervalMillis]
     * while the app is in the foreground and a library screen is open. Nothing reads the epoch in
     * the background. The platform reports foreground transitions; the cadence itself is core policy.
     * One reading that throws (the epoch cannot be stored, a hook fails) is recorded in
     * [uncaughtFailures] and never ends the cadence: the next reading comes at its usual time.
     *
     * The background also stops a pending reconnect retry; a return to the foreground while the
     * reader is offline and the platform reports the server reachable starts a fresh reconnect,
     * with the retry's backoff reset — whatever ended the last one.
     *
     * [serverUnreachable] ends with the foreground too. Nobody asks for the server in the background, so
     * it would hold there long after the line is back, while songs play on: the queue would go on
     * without what isn't on the device. The return asks at once.
     */
    fun setForeground(foreground: Boolean) {
        checkConfined()
        val returning = foreground && !this.foreground
        if (returning) ConnectionNetworkEvents.recheckRequested()
        this.foreground = foreground
        periodicEpoch?.cancel()
        periodicEpoch = null
        scanWatch?.cancel()
        scanWatch = null
        if (!foreground) {
            inBackground = true
            lookAhead.cancelAll()
            wholeAlbums.stop()
            if (!carVisible) {
                reconnectRetry?.cancel()
                reconnectRetry = null
                failedReadRetry?.cancel()
                failedReadRetry = null
            }
            serverProbe?.cancel()
            serverProbe = null
            silence?.cancel()
            silence = null
            wasUnreachable = wasUnreachable || serverUnreachable
            setServerUnreachable(false, republish = true, answered = false)
            return
        }
        inBackground = false
        if (online && !networkConstrained) wholeAlbums.goOn()
        val asksAtOnce = wasUnreachable
        wasUnreachable = false
        val needsPhoneRead = phonePagesDeferred
        if ((!online || asksAtOnce || needsPhoneRead) && reachable) {
            reconnectRetryDelayMillis = config.reconnectRetryInitialMillis
            if (inFlightReconnect != null && inFlightReconnectOnlyCar) {
                scope.launch {
                    inFlightReconnect?.join()
                    if (this@LibraryReader.foreground && phonePagesDeferred && reachable) startReconnect(onlyCar = false)
                }
            } else {
                startReconnect(onlyCar = false)
            }
            if (asksAtOnce) suspectServerUnreachable()
        } else {
            scheduleFailedReads()
            if (returning && online) {
                refreshDownloadAccess()
                retryFailedSearches?.invoke()
            }
        }
        if (requestsOut > 0) watchSilence()
        watchScan()
        periodicEpoch = scope.launch {
            while (true) {
                delay(config.epochIntervalMillis)
                if (online && handles.isNotEmpty()) {
                    try {
                        refreshEpoch()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        uncaughtFailures += failure
                    }
                }
            }
        }
    }

    private var periodicEpoch: Job? = null

    /** What the server last said about its scan, whichever read asked. */
    private var scanStatus: ScanStatusReading? = null
    private var scanWatch: Job? = null

    private fun readStatus(response: LibraryEndpointResponse): ScanStatusReading {
        val status = try {
            response.scanStatus()
        } catch (failure: LibraryRequestFailure) {
            if (failure.error is DomainError.Auth || failure.error is DomainError.Server.Busy ||
                scanStatus != null || cache.storedEpoch()?.lastScan != null ||
                cache.depthValue(CAPABILITY_CATEGORY, "getScanStatus") == "1"
            ) throw failure
            val identity = cache.depthValue(SERVER_IDENTITY_CATEGORY, SERVER_IDENTITY_KEY).orEmpty()
            if (!response.omitsScanStatus(ServerIdentityPolicy.type(identity))) throw failure
            return ScanStatusReading(null, false)
        }
        if (scanStatus == null) runCatching { cache.putDepthValue(CAPABILITY_CATEGORY, "getScanStatus", "1") }
        scanStatus = status
        watchScan()
        return status
    }

    /** The server is adding music, or has none yet: what is on the screen can grow while its stamp stands still. */
    private val growing: Boolean get() = scanStatus?.let { it.scanning || it.songs == 0L } == true

    /**
     * A server's first scan can take hours, and its songs arrive in parts, all under one stamp. While it runs and
     * the app is in front, one small request every [LibraryReaderConfig.scanWatchMillis] asks how many songs there
     * are; what is open is read again when that number has changed, at most every
     * [LibraryReaderConfig.revalidateWithinMillis], and once more when the scan is over.
     */
    private fun watchScan() {
        if (scanWatch?.isActive == true || !foreground || !growing) return
        var shown = scanStatus?.songs
        scanWatch = scope.launch {
            var sinceRead = config.revalidateWithinMillis
            while (true) {
                delay(config.scanWatchMillis)
                sinceRead += config.scanWatchMillis
                if (!online || serverUnreachable || handles.isEmpty()) continue
                try {
                    if (growing) epochReader.readScanStatus()
                    val songs = scanStatus?.songs
                    if (!growing) {
                        // Sees the end, whether this read or a page's own was the first to show it.
                        refreshEpoch()
                        return@launch
                    }
                    if (songs != shown && sinceRead >= config.revalidateWithinMillis) {
                        shown = songs
                        sinceRead = 0
                        visibleHandles().forEach { it.revalidate(RevalidateCause.Refresh) }
                        revalidateSurfaces()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: LibraryRequestFailure) {
                    // The next one asks again.
                } catch (failure: Throwable) {
                    uncaughtFailures += failure
                }
            }
        }
    }

    /** [serverUnreachable] as the foreground was left. */
    private var wasUnreachable = false

    /**
     * Reads the epoch and, if the catalog or the scanning state changed, revalidates the visible
     * screen (§16.11 policy 3) and re-reads the albums that contain downloads (policy 4). "Changed"
     * is judged against the epoch at which a sequence last completed ([completedSequence]), so a
     * reconnect or a reading that failed part-way is completed by this one.
     */
    suspend fun refreshEpoch() {
        checkConfined()
        noteServerIdentity()
        val previous = sessionEpoch
        val baseline = completedSequence ?: CompletedSequence(previous?.key)
        completedSequence = baseline
        val epoch = readEpoch() ?: return
        val changed = baseline.epochKey == null || baseline.epochKey != epoch.key
        if (changed || previous?.scanning != epoch.scanning) {
            visibleHandles().forEach { it.revalidate(RevalidateCause.EpochChanged) }
            // Open searches are part of the visible screen (§16.15); each applies its own rule, so
            // an answer read under the older epoch is re-read quietly.
            revalidateSurfaces()
        } else {
            // A window whose stamp kept moving is re-read at the next quiet reading, or its
            // `unverified(changing)` label would outlive the change that caused it; so is anything
            // read during a scan whose end a page's reading saw first, if that re-read was missed.
            visibleHandles().filter { it.awaitsQuietEpoch() }.forEach { it.revalidate(RevalidateCause.EpochChanged) }
        }
        if (changed && epoch.key != null) recheckDownloadedAlbums()
        completedSequence = CompletedSequence(epoch.key)
    }

    /**
     * Reachability, as the platform reports it; call it on every change.
     *
     * - **Unreachable:** the reader is offline at once. Every window republishes — no request —
     *   every other visible surface revalidates (an open search says `deviceOffline`), look-ahead
     *   stops, a reconnect in flight or a retry pending is cancelled, and a [standstill] is cleared:
     *   every screen says `offline`.
     * - **Reachable, while offline:** REQUESTS a [reconnect]; it does not mark the reader online
     *   itself. The reconnect's flush, epoch read and revalidation run in §16.14's order, and a
     *   reconnect already running is joined — so a shell may report reachability and call
     *   [reconnect] in either order, or do only one of them, and nothing is read before the flush.
     * - **Reachable, while online:** a repeat report has no effect. A replacement path retires
     *   work waiting on the old route so the shell's next reconnect can use the new one.
     */
    fun setOnline(reachable: Boolean, newPath: Boolean = false, onlyCar: Boolean = false) {
        checkConfined()
        this.reachable = reachable
        if (!reachable) expectServer(false)
        if (reachable) {
            if (newPath) {
                networkPathRevision += 1
                inFlightReconnect?.cancel()
                inFlightReconnect = null
                inFlightReconnectOnlyCar = false
                // A partially completed offline-to-online sequence belongs to the retired path.
                if (completingReconnect) goOffline()
                breaker.reset()
                // So do the pings that are out: they say nothing about the new one.
                serverProbe?.cancel()
                serverProbe = null
            }
            if (!online || (newPath && serverUnreachable)) startReconnect(onlyCar)
            if (newPath) {
                keepAsking()
                if (requestsOut > 0) watchSilence()
            }
            return
        }
        inFlightReconnect?.cancel()
        inFlightReconnect = null
        inFlightReconnectOnlyCar = false
        reconnectRetry?.cancel()
        reconnectRetry = null
        // Unreachable is now the whole truth: a screen that said why the reader was not coming back
        // says `offline` again.
        settle(null)
        goOffline()
    }

    /** Offline at once: look-ahead stops, every window republishes and every search re-runs on the device. */
    private fun goOffline() {
        downloadCheck?.cancel()
        completingReconnect = false
        if (!online) return
        changeOnline(false)
        lookAhead.cancelAll()
        wholeAlbums.stop()
        visibleHandles().forEach { it.republish() }
        revalidateSurfaces()
    }

    /**
     * Registers a visible surface that is not a window — the session's open searches (§16.15).
     * It is revalidated when the reader goes offline, and at a successful reconnect's revalidation
     * step, after the windows — the only way back online — so it is never left saying offline once
     * the reader is connected, and never re-run before the reconnect's flush and epoch read.
     */
    internal fun addVisibleSurface(surface: ReaderVisibleSurface) {
        checkConfined()
        surfaces += surface
    }

    private val surfaces = mutableListOf<ReaderVisibleSurface>()

    private fun revalidateSurfaces() {
        surfaces.toList().forEach { surface ->
            try {
                surface.revalidate()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                uncaughtFailures += failure
            }
        }
    }

    private val unmeteredHooks = mutableListOf<() -> Unit>()

    internal fun onNetworkUnconstrained(hook: () -> Unit) {
        checkConfined()
        unmeteredHooks += hook
    }

    fun setNetworkConstrained(constrained: Boolean) {
        checkConfined()
        networkConstrained = constrained
        if (constrained) {
            lookAhead.cancelAll()
            wholeAlbums.stop()
        } else {
            wholeAlbums.goOn()
            if (online && downloadedAlbumsRecheckOwed) {
                scope.launch {
                    try {
                        if (!networkConstrained && online && downloadedAlbumsRecheckOwed) recheckDownloadedAlbums()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        uncaughtFailures += failure
                    }
                }
            }
            visibleHandles().forEach { it.orderChanged() }
            unmeteredHooks.toList().forEach { it() }
        }
    }

    internal var localCollectionsChanged: (() -> Unit)? = null
    internal var retryFailedSearches: (() -> Unit)? = null
    internal var localPlayabilityChanged: (() -> Unit)? = null

    init {
        this.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            playsRecorded.collect { server ->
                if (server == cache.serverId) playsChanged()
            }
        }
    }

    internal fun playsChanged() {
        downloads.readingOnce {
            visibleHandles().forEach { it.republish() }
            localCollectionsChanged?.invoke()
        }
    }

    /** The server answered after [serverUnreachable], while the reader stayed online: no reconnect follows. */
    internal var serverAnswersAgain: (() -> Unit)? = null
    internal var tracksMarkedGone: ((Set<String>) -> Unit)? = null

    internal var downloadRevision = 0L
        private set

    /** Recomputes local download playability without reading the server. */
    fun downloadsChanged(rawIds: Set<String>? = null) {
        checkConfined()
        downloadRevision += 1
        downloads.readingOnce {
            if (rawIds == null) visibleHandles().forEach { it.showDownloads() } else republishPendingChanges(rawIds)
            localCollectionsChanged?.invoke()
            if (online) localPlayabilityChanged?.invoke() else revalidateSurfaces()
        }
    }

    /** A category's sort or filter changed: a screen that needs more of its list to show it reads it now. */
    internal fun libraryOrderChanged() {
        checkConfined()
        visibleHandles().forEach { it.orderChanged() }
    }

    /**
     * R1d's hook: a pending local change to these entities must be in the next publication. Called
     * on the reader's thread (enforced), it republishes synchronously, before any request.
     */
    fun republishPendingChanges(rawIds: Set<String>, favourites: Boolean = false) {
        checkConfined()
        visibleHandles().filter { it.mentionsAny(rawIds) || (favourites && it is ListWindow && it.showsFavourites) }
            .forEach { it.republish() }
    }

    /** Set by [MyLibrary]: null where the server has one list of playlists, or has not said. */
    var playlistLibraries: () -> PlaylistLibraries? = { null }

    /** What the pictures of these playlists are made of. A server without the two libraries keeps the picture it has for each. */
    internal fun playlistCovers(rawIds: Collection<String>): Map<String, List<PlaylistCover>> =
        if (rawIds.isEmpty() || playlistLibraries() == null) emptyMap() else cache.playlistCovers(rawIds)

    /**
     * Playlist editing's hook (§18.6): a pending playlist edit must be in the next publication of
     * the playlist list — which may not yet show the playlist at all (a create) — and of every screen
     * mentioning [rawIds]. Synchronous, before any request.
     */
    fun republishPlaylists(rawIds: Set<String>) {
        checkConfined()
        visibleHandles().filter { it.query.serverList == LibraryQuery.Playlists || it.mentionsAny(rawIds) }.forEach { it.republish() }
    }

    /** Re-reads the open screens on [query], after its content changed on the server without this device writing it. */
    internal suspend fun rereadOpen(query: LibraryQuery) {
        if (online) visibleHandles().filter { it.query == query }.forEach { it.revalidate(RevalidateCause.Refresh) }
    }

    /** A heart, a rating or an addition to the library made here can change what an open playlist with rules holds. */
    internal suspend fun rereadSmartPlaylists() {
        if (online) visibleHandles().filter { it is CollectionDetailWindow && it.isSmart }.forEach { it.revalidate(RevalidateCause.Refresh) }
    }

    /** A playlist's songs were read here, and with them the picture its rows and tiles show. */
    internal fun playlistCoversChanged(rawId: String) {
        visibleHandles().filter { it.query is LibraryQuery.PlaylistList && it.mentionsAny(setOf(rawId)) }.forEach { it.republish() }
    }

    /**
     * Re-reads a one-response list live after the device itself changed it on the server,
     * so the cached list and every open screen on it show the server's
     * new answer: through an open handle when there is one — which shares the list's lock — else
     * through a detached window that is never published.
     */
    internal suspend fun rereadList(query: LibraryQuery) {
        owedListRereads += query
        if (!online || busyReads[query]?.until?.hasPassedNow() == false) {
            scheduleFailedReads()
            return
        }
        val open = visibleHandles().filter { it.query.serverList == query }
        if (open.isNotEmpty()) {
            open.first().revalidate(RevalidateCause.Refresh)
            open.drop(1).forEach { it.republish() }
            return
        }
        ListWindow(this, query, ListRequestSpec.of(query)) { }.revalidate(RevalidateCause.Refresh)
    }

    internal fun favouritesChanged() {
        owedListRereads += LibraryQuery.Starred
        if (online) scope.launch {
            if (owesListReread(LibraryQuery.Starred)) rereadList(LibraryQuery.Starred)
        }
    }

    internal fun favouritesRead() {
        visibleHandles().filterIsInstance<ListWindow>().filter { it.query is LibraryQuery.Songs && it.showsFavourites }
            .forEach { it.republish() }
    }

    private val owedListRereads = mutableSetOf<LibraryQuery>()

    internal fun owesListReread(query: LibraryQuery): Boolean = query.serverList in owedListRereads

    /** A busy or closed window can defer a read. Keep it owed until the request goes out. */
    internal suspend fun sendWholeList(query: LibraryQuery, endpoint: String, parameters: Map<String, String>): SentResponse {
        val list = query.serverList
        var owed = false
        try {
            return send(endpoint, parameters) { owed = owedListRereads.remove(list) }.requireOk(endpoint, parameters)
        } catch (cancelled: CancellationException) {
            if (owed) owedListRereads += list
            throw cancelled
        } finally {
            if (owed && !online) owedListRereads += list
        }
    }

    // ---- Opening ------------------------------------------------------------------------------------

    /**
     * Opens one screen. The first publication — cached content if there is any — is delivered
     * synchronously, before this returns and therefore before any request is issued (CONF-76).
     */
    fun open(query: LibraryQuery, listener: (LibraryPublication) -> Unit): LibraryWindowHandle = open(query, forCar = false, listener)

    /** [forCar]: the car shows it, so it is read again behind a locked phone too. */
    fun open(query: LibraryQuery, forCar: Boolean, listener: (LibraryPublication) -> Unit): LibraryWindowHandle {
        checkConfined()
        val handle: ReaderHandle = when (query) {
            LibraryQuery.Downloaded, LibraryQuery.DownloadedAlbums, LibraryQuery.DownloadedAlbumsRecent, LibraryQuery.DownloadedArtists,
            LibraryQuery.DownloadedPlaylists, LibraryQuery.Pinned, LibraryQuery.RecentlySearched, is LibraryQuery.ArtistTopSongs ->
                LibraryDepthWindow(this, query, listener, forCar)
            is LibraryQuery.Album -> AlbumDetailWindow(this, query, listener, forCar)
            is LibraryQuery.Artist -> CollectionDetailWindow(this, query, listener, forCar)
            is LibraryQuery.Playlist -> CollectionDetailWindow(this, query, listener, forCar)
            else -> ListWindow(this, query, ListRequestSpec.of(query), forCar, listener)
        }
        handles += handle
        handle.start()
        return handle
    }

    /** [ListWindow.readOn], without opening a screen. */
    suspend fun readOn(
        query: LibraryQuery, after: List<String>, offset: Int, count: Int, choice: Pair<String, String>? = null,
    ): LibraryListRun? {
        checkConfined()
        return ListWindow(this, query, ListRequestSpec.of(query)) {}.readOn(after, offset, count, choice)
    }

    /**
     * A home screen: N independent single-page windows, one per row (§16.9). Each row paints from
     * its own cache at once and is replaced when its own read lands; a failing row keeps its cached
     * content with that failure, and the others are unaffected. The rows share the session's epoch
     * reading and never wait for one another.
     */
    fun openHome(
        rows: List<LibraryHomeRow>,
        listener: (rowIndex: Int, LibraryPublication) -> Unit,
    ): LibraryHomeHandle {
        checkConfined()
        require(rows.isNotEmpty())
        val windows = rows.mapIndexed { index, row ->
            ListWindow(this, row.query, ListRequestSpec.homeRow(row, config.homeRowSize)) { listener(index, it) }
        }
        handles += windows
        windows.forEach(ListWindow::start)
        return LibraryHomeHandle(windows)
    }

    internal fun show(handle: ReaderHandle) {
        handles += handle
        handle.start()
        if (!foreground && reachable && !online && reconnectRetry == null) startReconnect(onlyCar = true)
    }

    internal fun closed(handle: ReaderHandle) {
        handles -= handle
    }

    private fun visibleHandles(): List<ReaderHandle> = handles.toList()

    // ---- Requests -----------------------------------------------------------------------------------

    /**
     * Every request goes through the per-server concurrency bound of §16.5 rule 6. Its issue
     * sequence, and the epoch reading it is checked against (its *before*), are both taken once the
     * request holds a slot and is about to be SENT — never while it waits — so a request that waited
     * is ordered by when it went out, and its *before* is provably earlier than the request.
     * [maxBodyBytes], when given, limits the response body (see [LibraryEndpointTransport.request]).
     * [issued] learns the sequence as the request goes out, so a caller can order an answer the
     * transport refused, which returns no [SentResponse].
     *
     * **Offline, nothing is sent (§16.14).** Checked at the same moment, so it holds for a request
     * started before the reader went offline, too: while [online] is false the request is refused
     * unsent with [ReaderSendRefused], unless [whileOffline] says it is one of the two kinds an
     * offline reader sends — the outbox's and a running reconnect's epoch read — AND [canSend] still
     * holds. So an outbox send that waited for a slot across an unreachable report is refused too.
     */
    private val listenNow = ListenNowTransport(this)

    internal suspend fun send(
        endpoint: String,
        parameters: Map<String, String> = emptyMap(),
        maxBodyBytes: Int? = null,
        whileOffline: Boolean = false,
        issued: (Long) -> Unit = {},
    ): SentResponse =
        if (endpoint == "listenNow") listenNow.read(parameters) else permits.withPermit {
            issue(whileOffline, issued) {
                if (maxBodyBytes == null) {
                    transport.request(endpoint, parameters)
                } else {
                    transport.request(endpoint, parameters, maxBodyBytes)
                }
            }
        }

    /** Preserve bytes, but use the identical issue/admission path as JSON requests. */
    internal suspend fun sendBinary(
        endpoint: String,
        parameters: Map<String, String>,
        maxBodyBytes: Int,
    ): AuthenticatedEndpointResponse = permits.withPermit {
        var binary: AuthenticatedEndpointResponse? = null
        issue(whileOffline = false) {
            val response = transport.requestBinary(endpoint, parameters, maxBodyBytes)
            binary = response
            // issue owns admission and sequence, not parsing. Never decode image bytes as text.
            LibraryEndpointResponse(response.statusCode, "", response.redactedUrl, retryAfter = response.headers.retryAfter)
        }
        binary ?: throw ReaderSendRefused()
    }

    /** A sent request whose envelope must be `ok`; a failure envelope throws its [DomainError]. */
    internal suspend fun sendChecked(
        endpoint: String,
        parameters: Map<String, String> = emptyMap(),
    ): SentResponse = send(endpoint, parameters).requireOk(endpoint, parameters)

    /** [sendChecked] for parameters that repeat a name, in order (playlist edits, §18.6). */
    internal suspend fun sendRepeatedChecked(
        endpoint: String,
        parameters: List<Pair<String, String>>,
        formPost: Boolean,
    ): SentResponse = permits.withPermit {
        issue(whileOffline = false) { transport.requestRepeated(endpoint, parameters, formPost) }
    }.requireOk(endpoint, emptyMap())

    /**
     * Runs [block] holding ONE slot of the per-server bound for its whole length: every request it
     * sends through the [HeldSlot] goes out on that slot, one after another, and no other request of
     * this reader is sent in between. Playlist editing holds one from its re-read to its write, so
     * the moment in which another client's change can land unseen is one round trip (§18.6).
     * [block] must send nothing any other way — with a bound of one, that would wait for ever.
     */
    internal suspend fun <T> withOneSlot(block: suspend (HeldSlot) -> T): T = permits.withPermit { block(HeldSlot()) }

    /** Requests sent on a slot already held by [withOneSlot]. Valid only inside that block. */
    internal inner class HeldSlot internal constructor() {
        suspend fun send(endpoint: String, parameters: Map<String, String>): SentResponse =
            issue(whileOffline = false) { transport.request(endpoint, parameters) }

        suspend fun sendRepeatedChecked(endpoint: String, parameters: List<Pair<String, String>>, formPost: Boolean): SentResponse =
            issue(whileOffline = false) { transport.requestRepeated(endpoint, parameters, formPost) }.requireOk(endpoint, emptyMap())
    }

    /**
     * Takes the issue sequence and the *before* reading as the request goes out, on a held slot. A
     * failure of the request itself is thrown as a [LibraryRequestFailure]; anything else thrown here
     * — the device's own database failing — is not, so a caller never reports it as the server's.
     *
     * Every request passes here, so this is where the offline rule of [send] is enforced — for a
     * request on a held slot and a repeated-parameter request as much as a plain one. An outbox's
     * flush runs in [OutboxRequests], so every request it makes — its writes, the reads it makes to
     * decide them, and the `ping` after a refusal — is an outbox request, as [whileOffline] marks
     * one sent any other way.
     */
    private suspend fun issue(
        whileOffline: Boolean,
        issued: (Long) -> Unit = {},
        watched: Boolean = true,
        request: suspend () -> LibraryEndpointResponse,
    ): SentResponse {
        val outbox = whileOffline || currentCoroutineContext()[OutboxRequestsKey] != null
        val authorization = identityAuthorization() ?: run {
            rejectServerIdentity()
            throw ReaderSendRefused()
        }
        if (identityRejected || (!online && (!outbox || !canSend))) throw ReaderSendRefused()
        val generation = identityGeneration
        val seq = cache.issue()
        issued(seq)
        val before = sessionEpoch?.let { ScanStatusReading(it.lastScan, it.scanning) }
        if (watched) startedWaiting()
        val response = try {
            request().also { if (watched || !it.statusCode.isGatewayStatus) ConnectionNetworkEvents.heard() }
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (outbox) throw cancelled
            // The transport cancelled one read. Its window is still open and needs an answer.
            val error = if (cancelled is TimeoutCancellationException) DomainError.Transport.Timeout else DomainError.Transport.Cancelled
            throw LibraryRequestFailure(error)
        } catch (failure: LibraryRequestFailure) {
            if (refusesIdentity(generation, authorization)) throw ReaderSendRefused()
            if (!whileOffline && online && (failure.error == DomainError.Transport.Unreachable || failure.error == DomainError.Transport.Timeout)) {
                suspectServerUnreachable()
            }
            throw failure
        } catch (failure: Throwable) {
            if (refusesIdentity(generation, authorization)) throw ReaderSendRefused()
            // The local-HTTP policy refuses before any socket opens, and an address says who it is before a sign-in goes there, so
            // nothing they stop was sent.
            val neverSent = failure is LocalHttpPolicyFailure || failure is SavedAddressFailure || provesNeverConnected(failure)
            val error = failure.asReaderError().let { if (neverSent && it == DomainError.Transport.Timeout) DomainError.Transport.Unreachable else it }
            if (!whileOffline && online && (error == DomainError.Transport.Unreachable || error == DomainError.Transport.Timeout)) {
                suspectServerUnreachable()
            }
            throw LibraryRequestFailure(error, mayHaveArrived = error == DomainError.Transport.Unreachable && !neverSent)
        } finally {
            if (watched) stoppedWaiting()
        }
        // This is shared by ordinary reads, held-slot/repeated requests and every outbox send.
        // Nothing downstream may parse, cache, adopt or acknowledge a reply from a retired fence.
        if (refusesIdentity(generation, authorization)) throw ReaderSendRefused()
        // A proxy can send bytes while the server is still down. Only a server answer ends the outage.
        if (response.statusCode.isGatewayStatus && parseLibraryEnvelope(response.body) == null) {
            if (currentCoroutineContext()[OutboxRequestsKey] != null) {
                retryOutboxes = true
                outboxRetry.update(0)
            }
            val askedToWait = !outbox && readBusyStatus(response.statusCode, response.retryAfter) != null
            if (watched && !whileOffline && !askedToWait) suspectServerUnreachable()
        } else {
            setServerUnreachable(false, republish = true)
        }
        return SentResponse(seq, before, response)
    }

    /** When the current wait ends, on [LibraryReaderConfig.monotonic]; null when none holds. */
    private var busyUntil: ComparableTimeMark? = null
    private var busyRetry: Job? = null
    private var wishRetry: Job? = null
    /** The scheduled handle lets internal tests distinguish cancellation from a fenced send. */
    internal val wishRetryJob: Job? get() = wishRetry

    /** Like the busy retry, owned by the reader scope, but using Discover's shared deadline. */
    internal fun retryWishesAfter(wait: Duration) {
        cancelWishRetry()
        wishRetry = outboxRetryAfter(wait, captureRequestAuthorization())
    }

    internal fun cancelWishRetry() {
        wishRetry?.cancel()
        wishRetry = null
    }

    private fun outboxRetryAfter(wait: Duration, authorized: () -> Boolean = { true }): Job = scope.launch {
        delay(wait)
        if (authorized() && canSend) flushOutboxes()
    }

    /**
     * The server asked for quiet (an HTTP 429) with [retryAfter], if it said, answering a request of
     * the outbox whose run of 429s is [run]. Both outbox flushes then wait `max(Retry-After, floor)`,
     * never more than [LIBRARY_BUSY_CAP]: the floor starts at [LIBRARY_BUSY_FLOOR] and doubles with
     * each 429 of the run, so a server answering `Retry-After: 0` — or nothing — is not asked again
     * at once. A wait already running is never shortened: the later end of the two stands, so a 429
     * that another flush meets meanwhile cannot bring a server's longer `Retry-After` forward. Each
     * flush checks the wait before it begins each change, so neither begins a change until the wait
     * has passed, whatever triggers it — a change already under way when the wait begins is not
     * recalled, and may finish its requests; then one flush of every outbox runs, as a reconnect's
     * first step would, and a retry a later end replaced is cancelled. A 429 that does not [count] —
     * its change was withdrawn or undone while the request was out, or is a create deleted here, so
     * nothing of it is queued — still sets the wait, and its flush still counts it as met, so the run
     * goes on; but it neither begins nor lengthens the run. Returns whether this 429 began the run:
     * each outbox tells the person once per run, not once per retry.
     */
    internal fun noteBusy(run: BusyRun, retryAfter: Duration?, count: Boolean = true): Boolean {
        val streak = if (count) run.met() else run.streak
        val doublings = (streak - 1).coerceIn(0, BUSY_MAX_DOUBLINGS)
        val floor = (LIBRARY_BUSY_FLOOR * (1 shl doublings)).coerceAtMost(LIBRARY_BUSY_CAP)
        val wait = maxOf(retryAfter ?: Duration.ZERO, floor).coerceAtMost(LIBRARY_BUSY_CAP)
        val until = config.monotonic.markNow() + wait
        val current = busyUntil
        if (current == null || until > current) {
            busyUntil = until
            // The retry of the shorter wait is replaced; a longer wait keeps its own retry.
            busyRetry?.cancel()
            busyRetry = outboxRetryAfter(wait)
        }
        return count && streak == 1
    }

    /**
     * One authenticated `ping` after a request was refused ACCESS (§18.6 "Failures"): null when it is
     * answered — the refusal was that request's alone, a rule in front of one endpoint or one
     * request, and the change fails on its own — else the ping's own failure, which speaks for the
     * account and is what a flush stops with.
     */
    internal suspend fun pingAfterRefusal(): DomainError? = try {
        sendChecked("ping")
        null
    } catch (thrown: LibraryRequestFailure) {
        thrown.error
    }

    /**
     * [busyFor] as the error a flush stops with. Typed as the supertype on purpose: OBSERVED, a
     * Kotlin/Native build downcast a `DomainError?` variable initialised from a `Server.Busy?`
     * expression inside the suspending flush, and threw when the variable later held another error.
     */
    internal fun busyError(): DomainError? = busyFor()?.let { DomainError.Server.Busy(it) }

    /** How much longer the server asked outbox flushes to wait; null when they may send. */
    internal fun busyFor(): Duration? {
        val left = busyUntil?.let { -it.elapsedNow() } ?: return null
        if (left.isPositive()) return left
        busyUntil = null
        return null
    }

    internal suspend fun flushBeforeSignOut(): DomainError? {
        checkConfined()
        val failure = validateIdentity()
        currentCoroutineContext().ensureActive()
        if (failure == null) flushOutboxes()
        return failure
    }

    private suspend fun flushOutboxes() {
        retryOutboxes = false
        try {
            outboxes.flush()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            uncaughtFailures += failure
        }
    }

    private val bounded = LibraryEndpointTransport { endpoint, parameters -> send(endpoint, parameters).response }

    internal val epochReader = CatalogEpochReader(bounded, ::readStatus)

    /** The reconnect's own epoch reader: the one read an offline reader sends besides the outbox's. */
    private val reconnectEpochReader = CatalogEpochReader(
        LibraryEndpointTransport { endpoint, parameters -> send(endpoint, parameters, whileOffline = true).response },
        ::readStatus,
    )

    /** Reads the full epoch, stores it, and returns it; null when it could not be read. */
    internal suspend fun readEpoch(): CatalogEpoch? = (readEpochReporting() as? ReaderConnectionOutcome.Read)?.epoch

    /**
     * Reads the full epoch and stores it, saying why when it could not be read. Only the READ is
     * reported as [ReaderConnectionOutcome.Failed]; a failure to store it throws, as it always has,
     * and then the reading is not adopted ([adoptEpoch]).
     */
    internal suspend fun readEpochReporting(epochs: CatalogEpochReader = epochReader): ReaderConnectionOutcome {
        val result = try {
            ReaderConnectionOutcome.Read(epochs.readFull())
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Throwable) {
            ReaderConnectionOutcome.Failed(failure.asReaderError())
        }
        currentCoroutineContext().ensureActive()
        val epoch = (result as? ReaderConnectionOutcome.Read)?.epoch
        if (epoch != null) adoptEpoch(epoch)
        if (!awaitingReconnectEpoch || epochs === reconnectEpochReader) {
            try {
                checkAcknowledgements?.invoke(epoch)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                uncaughtFailures += failure
            }
        }
        return result
    }

    private var firstEpoch: Deferred<Result<ReaderConnectionOutcome>>? = null

    /**
     * The session reading, read now if this session has none (a window cannot open without one).
     * A page opens many windows at once: they share one reading. It belongs to the reader, so a
     * window closed while it runs does not take it away from the others.
     */
    internal suspend fun ensureEpoch(): CatalogEpoch? = (ensureEpochReporting() as? ReaderConnectionOutcome.Read)?.epoch

    internal suspend fun ensureEpochReporting(): ReaderConnectionOutcome {
        sessionEpoch?.let { return ReaderConnectionOutcome.Read(it) }
        val reading = firstEpoch?.takeIf { it.isActive }
            ?: scope.async { runCatching { connectEpoch() } }.also { firstEpoch = it }
        return reading.await().getOrThrow()
    }

    /**
     * A page's *after* reading. Every successful one becomes the session's reading — it is the
     * newest thing known about the server, and it is the next page's *before* — keeping the folder
     * set of the last full reading, which is checked only at window open (§16.12's recorded exposure).
     */
    internal fun adoptScanStatus(after: ScanStatusReading, readBy: ReaderHandle? = null): CatalogEpoch {
        val folders = sessionEpoch?.folderIds ?: emptySet()
        val wasScanning = sessionEpoch?.scanning == true
        return CatalogEpoch(after.lastScan, folders, after.scanning).also { epoch ->
            adoptEpoch(epoch)
            if (wasScanning && !epoch.scanning && sessionEpoch == epoch) reReadWhatTheScanLeftUnverified(readBy)
        }
    }

    /**
     * A page's reading was the first to show the scan over (§16.12: the first reading that shows
     * it must rebase every window read while it ran). The window that read it, [readBy], rebases
     * itself; every OTHER visible handle read during the scan is re-read here, once the current
     * read lets go — the next epoch reading would not, for it sees no scanning change left to act on.
     */
    private fun reReadWhatTheScanLeftUnverified(readBy: ReaderHandle?) {
        scope.launch {
            for (handle in visibleHandles()) {
                if (handle === readBy) continue
                if (!online) return@launch
                // revalidate re-judges freshness under the handle's lock: one rebased meanwhile reads nothing.
                if (handle.awaitsQuietEpoch()) handle.revalidate(RevalidateCause.EpochChanged)
            }
        }
    }

    /**
     * Stores a reading, THEN makes it the session's. If storing throws, the session keeps the reading
     * it had, so the next reading still sees the change and revalidates: a reading the reader could
     * not store never makes a screen that was not re-read look current.
     */
    private fun adoptEpoch(epoch: CatalogEpoch) {
        if (sessionEpoch == epoch) return
        cache.saveEpoch(StoredCatalogEpoch(epoch.lastScan, epoch.folderIds, epoch.scanning, cache.now()))
        sessionEpoch = epoch
    }

    private var downloadedAlbumsRecheckOwed = false

    /** §16.11 rule 4 and §16.14 step 4: the albums that contain downloads, at concurrency 1, on unmetered networks. */
    private suspend fun recheckDownloadedAlbums() {
        if (networkConstrained) {
            downloadedAlbumsRecheckOwed = true
            return
        }
        downloadedAlbumsRecheckOwed = false
        val albums = downloads.localTrackRawIds(cache.serverId)
            .mapNotNull { cache.track(it)?.record?.albumRawId }
            .distinct()
            .sorted()
        for (album in albums) {
            if (networkConstrained) {
                downloadedAlbumsRecheckOwed = true
                return
            }
            readAlbumDetail(album)
        }
        if (albums.isNotEmpty()) visibleHandles().forEach { it.republish() }
    }

    /**
     * One `getAlbum`, written through. Used by the album screen, look-ahead and the recheck. A
     * detail read while the server scans is stored with no detail epoch — never current — and
     * remembered, so the scan's end re-reads it like a window (§16.12, review finding S2).
     */
    internal suspend fun readAlbumDetail(albumRawId: String): DetailReadResult {
        var seq = 0L
        var replacement: String? = null
        return try {
            val parameters = mapOf("id" to albumRawId)
            val sent = send("getAlbum", parameters)
            // The sequence is known before the envelope is judged: a not-found is recorded with it.
            seq = sent.issueSeq
            replacement = sent.replacement()?.takeIf { it != albumRawId }
            sent.requireOk("getAlbum", parameters)
            val scanning = sent.before?.scanning ?: true
            val epochKey = sessionEpoch?.key
            val (album, tracks) = parseReaderAlbum(sent.response.body, albumRawId)
            val write = cache.writeAlbumDetail(
                CacheWriteStamp(seq, cache.now(), epochKey),
                album,
                tracks,
                detailEpoch = if (scanning) null else epochKey,
            )
            if (scanning) detailsReadWhileScanning += albumRawId else detailsReadWhileScanning -= albumRawId
            liveDetailReads[albumRawId] = cache.now()
            cache.evictIfNeeded()
            if (write.albumGone) DetailReadResult.Gone else DetailReadResult.Read
        } catch (failure: CancellationException) {
            throw failure
        } catch (refused: ReaderSendRefused) {
            DetailReadResult.Refused
        } catch (failure: Throwable) {
            val error = failure.asReaderError()
            if (error.isNotFound() && seq > 0) {
                // Read first: the songs that are in the new album are not gone with this one.
                val followed = replacement?.let { readAlbumDetail(it) }
                if (followed is DetailReadResult.Failed || followed == DetailReadResult.Refused) return followed
                cache.markAlbumNotFound(seq, albumRawId)
                // A gone album holds no scan-time read to re-read once the scan ends.
                detailsReadWhileScanning -= albumRawId
                liveDetailReads[albumRawId] = cache.now()
                when (followed) {
                    DetailReadResult.Read -> DetailReadResult.Replaced(checkNotNull(replacement))
                    is DetailReadResult.Replaced -> followed
                    else -> DetailReadResult.Gone
                }
            } else {
                DetailReadResult.Failed(error)
            }
        }
    }

    /**
     * Whether a detail was read live under the current epoch, with no scan running, within the
     * revalidation interval — judged by the epoch its MEMBERSHIP was read under (review finding S1).
     */
    internal fun detailIsFresh(rawId: String, detailFetchedEpoch: String?): Boolean {
        val readAt = liveDetailReads[rawId] ?: return false
        val current = sessionEpoch ?: return false
        return detailFetchedEpoch != null && detailFetchedEpoch == current.key &&
            cache.now() - readAt < config.revalidateWithinMillis
    }

    internal fun trackPlayability(rawId: String, downloaded: Set<String>): LibraryPlayability = when {
        rawId in downloaded -> LibraryPlayability.Downloaded
        songsCanStream -> LibraryPlayability.Streamable
        else -> LibraryPlayability.UnavailableOffline
    }
}

/** A response, the issue sequence it was sent with, and the reading that was current as it went. */
internal class SentResponse(
    val issueSeq: Long,
    val before: ScanStatusReading?,
    val response: LibraryEndpointResponse,
) {
    /** Returns this response when its envelope is `ok`; a failure envelope throws its [DomainError]. */
    /** The album that Dulcet Server says took the place of the one asked for: another release's files came in for it. */
    fun replacement(): String? = ((parseLibraryEnvelope(response.body)?.payload?.get("error") as? JsonObject)
        ?.get("dulcetReplacedBy") as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)

    suspend fun requireOk(endpoint: String, parameters: Map<String, String>): SentResponse {
        LibraryEndpointTransport { _, _ -> response }.checkedRequest(endpoint, parameters)
        return this
    }
}

/**
 * The dispatcher a production reader runs on: one dedicated thread, never the main one. The facade
 * creates the reader on it and hops publications to the main thread (§16.18).
 */
@OptIn(ExperimentalCoroutinesApi::class, kotlinx.coroutines.DelicateCoroutinesApi::class)
internal fun newLibraryReaderDispatcher(): CloseableCoroutineDispatcher = newSingleThreadContext("dulcet-library-reader")

/** An identity for the calling thread, for [LibraryReader.checkConfined]. */
internal expect fun currentThreadIdentity(): Long

internal sealed interface DetailReadResult {
    data object Read : DetailReadResult
    data object Gone : DetailReadResult

    /** Gone, and the album in its place, [rawId], was read. */
    data class Replaced(val rawId: String) : DetailReadResult
    data class Failed(val error: DomainError) : DetailReadResult

    /** Not sent: the reader went offline while the read waited ([ReaderSendRefused]). Owed, not failed. */
    data object Refused : DetailReadResult
}

/**
 * Marks a coroutine as an outbox's flush (§16.14 step 1, §16.20): every request made in it is one
 * of the kinds an offline reader sends, while [LibraryReader.canSend] holds when the request goes
 * out. Carried by the context rather than a flag on each call, so a read an outbox makes to decide
 * a change, or its `ping` after a refusal, is covered without every helper passing it on.
 */
internal object OutboxRequests : AbstractCoroutineContextElement(OutboxRequestsKey)

internal object OutboxRequestsKey : CoroutineContext.Key<OutboxRequests>

/**
 * [LibraryReader.send]'s refusal of a request that reached the front of the queue after the reader
 * went offline (§16.14). The request was never sent, so it proves nothing about the server: a read
 * refused this way is NOT a failed read — the screen records no failure and keeps saying what it
 * said (offline) — and the read is owed to the next reconnect. Its [error] is `unreachable`, for any
 * caller that does not tell the two apart (the outbox keeps the change, as for any unreachable).
 */
internal class ReaderSendRefused : LibraryRequestFailure(DomainError.Transport.Unreachable)

/**
 * Why an offline reader the platform reports reachable is not coming back by itself
 * ([LibraryReader.standstill]); every screen shows it in place of `offline`.
 */
internal sealed interface ReaderStandstill {
    /** The server refused the reconnect's epoch read in a way no timer retries. */
    data class Failed(val error: DomainError) : ReaderStandstill

    /** The reader itself failed during the reconnect (its database, a hook). */
    data object InternalFailure : ReaderStandstill
}

/**
 * The floor under an automatic reconnect retry's wait, in milliseconds, for a TRANSIENT failure of
 * the epoch read; null for a failure no timer retries (§16.14). The epoch read goes through the
 * library's checked request path ([checkedRequest]), which names what the server or a proxy in
 * front of it answered. Transient are exactly:
 * - a timeout, and `unreachable` (the caller retries only while the platform reports the server
 *   reachable);
 * - `Server.Busy`: an HTTP 429, named from its STATUS whatever the body says — the reference
 *   server's limiter answers with an envelope carrying only the generic code 0 (docs/TRAPS.md trap 24).
 *   Its `Retry-After` is the floor, read as at most [LIBRARY_BUSY_CAP], as an outbox reads it;
 * - `Server.HttpStatus` from a gateway that could not reach the server
 *   ([gatewayCannotReachServer]: 502, 503, 504, and a CDN's origin errors), typically a reverse
 *   proxy's page while the server restarts;
 * - `Server.Unknown`: an error code the protocol does not define.
 *
 * Everything else needs a person: authentication (a bare 401 included), security, a protocol
 * failure, every other status with no envelope (403 and 407 refuse access, 413 and 414 say the
 * request is too large, a bare 500), and an error envelope with a defined code — the generic code 0
 * at HTTP 200 included, which is the server's answer, not a capacity signal.
 */
internal fun DomainError.automaticRetryFloorMillis(): Long? = when (this) {
    DomainError.Transport.Timeout, DomainError.Transport.Unreachable -> 0L
    // A probe a newer route or negotiation overtook: it found out nothing about the server, so ask again.
    DomainError.Transport.Cancelled -> 0L
    is DomainError.Server.Busy -> (retryAfter ?: Duration.ZERO).coerceAtMost(LIBRARY_BUSY_CAP).inWholeMilliseconds
    is DomainError.Server.HttpStatus -> if (gatewayCannotReachServer) 0L else null
    is DomainError.Server.Unknown -> 0L
    else -> null
}

internal data class LibraryReaderConfig(
    /** Rows asked for per window page; the protocol caps a page at 500 (§16.2 rule 1). */
    val pageSize: Int = 100,
    /**
     * The longest Songs list read whole, so that it can be sorted on the device (§16.9). OBSERVED
     * 2026-12-22 on Navidrome 0.63.2: 500 songs are 53 KB compressed (566 KB of JSON), so this many
     * are 21 pages and about 1.1 MB.
     */
    val wholeSongsLimit: Int = 10_000,
    /** Rows per page of that read (the protocol's most), and how many pages are in flight at once. */
    val wholeSongsPageSize: Int = 500,
    val wholeSongsInFlight: Int = 2,
    /** Rows per home-screen row (ASSUMED size, §16.9). */
    val homeRowSize: Int = 20,
    /** A screen read live under the current epoch this recently is not re-read (ASSUMED, §16.11). */
    val revalidateWithinMillis: Long = 60_000,
    /** Per-server request concurrency (§16.5 rule 6). */
    val serverConcurrency: Int = 4,
    /** Detail look-ahead bounds (§16.13, ASSUMED values). */
    val lookAheadSettleMillis: Long = 300,
    val lookAheadMaxPerViewport: Int = 24,
    val lookAheadInFlight: Int = 2,
    /** Whether Albums is kept from its first row to its last ([WholeAlbumList]), and when its page counts as still. */
    val keepsWholeAlbumList: Boolean = false,
    val wholeAlbumListSettleMillis: Long = 2_000,
    val wholeAlbumListPageSize: Int = 500,
    /** How often a torn page is re-read before the window is labelled unverified instead. */
    val maxTearRetries: Int = 3,
    /** The in-foreground epoch cadence while a library screen is visible (ASSUMED, §16.11). */
    val epochIntervalMillis: Long = 5 * 60_000,
    /** The same while the server scans or has no music yet, by the number of its songs alone. */
    val scanWatchMillis: Long = 10_000,
    /**
     * A list longer than [longListRows] is made again for a finished or removed download at most this
     * often: each one reads and sorts every row, and an album or a playlist finishes one by one.
     */
    val longListRows: Int = 1_000,
    val longListDownloadsMillis: Long = 1_000,
    /** How often showing a list refreshes its rows' last access (LRU needs minutes, not frames). */
    val touchIntervalMillis: Long = 60_000,
    /** The monotonic clock a `Retry-After` is measured on; a test passes its scheduler's. */
    val monotonic: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    /**
     * The first wait before a reconnect that failed internally is retried while the server is
     * reported reachable, doubled by each retry up to [reconnectRetryMaxMillis] (ASSUMED, §16.14).
     */
    val reconnectRetryInitialMillis: Long = 2_000,
    val reconnectRetryMaxMillis: Long = 60_000,
    /**
     * With a request out and not a byte from the server for this long, the server is asked by itself. A phone in a dead
     * spot still has a network there: nothing fails, and the request alone takes 30 s to say so.
     */
    val silentRequestMillis: Long = 3_000,
    /** How long that `ping` may take, how long after it the second one goes out, and how long after each other the later ones. */
    val serverProbeTimeoutMillis: Long = 6_000,
    val serverProbeAgainMillis: Long = 3_000,
    val serverProbeMaxMillis: Long = 4_000,
    val serverProbeSlowAfter: Duration = 2.minutes,
    val serverProbeSlowMaxMillis: Long = 30_000,
) {
    init {
        require(pageSize in 1..500)
        require(homeRowSize in 1..500)
        require(wholeSongsLimit > 0 && wholeSongsPageSize in 1..500 && wholeSongsInFlight >= 1)
        require(serverConcurrency > 0 && lookAheadInFlight in 1..serverConcurrency)
        require(lookAheadMaxPerViewport >= 0 && lookAheadSettleMillis >= 0 && maxTearRetries > 0)
        require(wholeAlbumListSettleMillis >= 0 && wholeAlbumListPageSize in 1..500)
        require(epochIntervalMillis > 0 && scanWatchMillis > 0)
        require(reconnectRetryInitialMillis > 0 && reconnectRetryMaxMillis >= reconnectRetryInitialMillis)
        require(silentRequestMillis > 0 && serverProbeAgainMillis > 0)
        require(serverProbeTimeoutMillis > 0 && serverProbeMaxMillis > 0 && serverProbeSlowMaxMillis >= serverProbeMaxMillis)
    }
}

// ---- Queries ------------------------------------------------------------------------------------------

/** The query a re-read names: every list of playlists is a view of one server list. */
internal val LibraryQuery.serverList: LibraryQuery
    get() = when (this) {
        is LibraryQuery.PlaylistList -> LibraryQuery.Playlists
        else -> this
    }

/** The closed set of screens of spec §16.9. Search is not here: it is §16.15's. */
internal sealed interface LibraryQuery {
    data class ListenNow(val shelf: ListenNowShelf, val seedRawId: String? = null) : LibraryQuery {
        init {
            require(shelf.wireName.isNotEmpty())
            require(seedRawId == null || seedRawId.isNotBlank())
        }
    }
    data object AllAlbums : LibraryQuery
    data class AlbumList(
        val type: AlbumListType,
        val fromYear: Int? = null,
        val toYear: Int? = null,
        val genre: String? = null,
        val musicFolderId: String? = null,
    ) : LibraryQuery {
        init {
            require(type != AlbumListType.ByYear || (fromYear != null && toYear != null))
            require(type != AlbumListType.ByGenre || !genre.isNullOrBlank())
        }
    }

    data class Artists(val musicFolderId: String? = null) : LibraryQuery
    data class Artist(val rawId: String) : LibraryQuery
    /** [downloadedOnly]: Downloaded's view of the album, only the songs downloaded here (§14.5.2). */
    data class Album(val rawId: String, val downloadedOnly: Boolean = false) : LibraryQuery
    /** A list of playlists. [isPage]: the page itself, which alone hides what the text typed there doesn't match (§18.6). */
    sealed interface PlaylistList : LibraryQuery { val isPage: Boolean }
    /** Every playlist the server answers. */
    data object Playlists : PlaylistList { override val isPage = false }
    data object PlaylistsPage : PlaylistList { override val isPage = true }
    /** In My Library (§29.9): the person's own, those shared with them and those they kept. Where the server has one list, all of it. */
    data class MyPlaylists(override val isPage: Boolean = false) : PlaylistList
    /** In the Server Library: what somebody put there for everyone. */
    data class ServerPlaylists(override val isPage: Boolean = false) : PlaylistList
    data class Playlist(val rawId: String) : LibraryQuery
    data object ShuffleSongs : LibraryQuery
    data object Starred : LibraryQuery
    data class Songs(val sort: String = "title", val filter: String = "") : LibraryQuery
    /** The songs the server finds for what is typed on Songs, all of them, in its order (§18.6). */
    data class SongsFound(val text: String) : LibraryQuery
    /** The albums the server finds for what is typed on Albums. */
    data class AlbumsFound(val text: String) : LibraryQuery
    data object Downloaded : LibraryQuery
    /** Downloaded, browsed by album, artist or playlist: each derived from the downloaded songs. */
    data object DownloadedAlbums : LibraryQuery

    /** The same albums, the one with the latest download first. */
    data object DownloadedAlbumsRecent : LibraryQuery
    data object DownloadedArtists : LibraryQuery
    data object DownloadedPlaylists : LibraryQuery
    data object Pinned : LibraryQuery
    /** What was opened from Search on this device, the latest first. */
    data object RecentlySearched : LibraryQuery
    data class ArtistTopSongs(val rawId: String) : LibraryQuery
    /** Artists the server holds that sound like this one, the closest first. */
    data class SimilarArtists(val rawId: String) : LibraryQuery
    data object Genres : LibraryQuery
    data class SongsByGenre(val genre: String, val musicFolderId: String? = null) : LibraryQuery
}

/**
 * `getAlbumList2` types. Activity-ordered ones and `random` are single pages, never offset-paged:
 * their order moves with the person's own plays, which no scan stamp sees, and `random` reseeds.
 */
internal enum class AlbumListType(val wireName: String, val paged: Boolean) {
    AlphabeticalByName("alphabeticalByName", true),
    AlphabeticalByArtist("alphabeticalByArtist", true),
    Newest("newest", true),
    ByYear("byYear", true),
    ByGenre("byGenre", true),
    Recent("recent", false),
    Frequent("frequent", false),
    Highest("highest", false),
    Starred("starred", false),
    Random("random", false),
}

/** One row of a home screen: a single page of an album list, or the favourites. */
internal sealed interface LibraryHomeRow {
    val query: LibraryQuery

    data class Albums(val type: AlbumListType) : LibraryHomeRow {
        override val query: LibraryQuery get() = LibraryQuery.AlbumList(type)
    }

    data object Favourites : LibraryHomeRow {
        override val query: LibraryQuery get() = LibraryQuery.Starred
    }
}

// ---- Publications -------------------------------------------------------------------------------------

/**
 * What a screen shows, computed in the core and copied to each shell (§16.14, §16.18). A window may
 * publish many times — cached, live, after a rebase, after a local change — and nothing about a
 * publication means "the open finished".
 */
internal data class LibraryPublication(
    val query: LibraryQuery,
    /** 1-based, per handle: the order publications were delivered in. */
    val sequence: Int,
    val freshness: LibraryFreshness,
    /** Lists only; null for a detail screen. */
    val coverage: LibraryCoverage?,
    /** The server's total, or the end confirmed by an empty page. */
    val total: Int?,
    /** A detail screen's entity (album, artist, playlist); null for a list. */
    val header: LibraryItem?,
    val items: List<LibraryItem>,
    val itemsState: LibraryItemsState,
    /** Whether [items] are the server's order or a locally sorted offline view (§16.14). */
    val order: LibraryItemsOrder,
    /** After a rebase: where the viewport should be so the first visible item stays first. */
    val anchor: LibraryAnchor? = null,
    /**
     * The server position of `items[0]`. Above zero, rows precede the window that are not loaded:
     * the shell shows a gap there and calls [LibraryWindowHandle.loadBefore] as the person scrolls
     * up (§16.12: a rebased window is open on both sides of the viewport).
     */
    val leadingOffset: Int = 0,
    /**
     * Why a detail's child list cannot be shown while its header can (§16.14): offline and never
     * read, the read failed, or the reader's own failure. Null otherwise, and for a screen that is
     * unavailable as a whole, whose [freshness] says why. The header's freshness cannot say it: a
     * revalidation in flight is `cached(revalidating)` whatever the list's state.
     */
    val itemsUnavailableReason: LibraryUnavailableReason? = null,
    /** The Songs list only: the order its rows are truly in. Null for every other screen. */
    val songsOrder: LibrarySongsOrder? = null,
    /** Lists of the person's playlists only: their folders, null where the server keeps none. */
    val playlistFolders: PlaylistFolderTree? = null,
    val listOrder: String? = null,
    val orders: List<String> = emptyList(),
    val atEnd: Boolean = false,
)

private const val SONG_SORT_CATEGORY = "server.songSort"
private const val SONG_SORT_KEY = "offered"

private const val ALBUM_SORT_CATEGORY = "server.albumSort"

internal enum class ListSort(val wireName: String, val byPlays: Boolean = false, val songVersion: Int = 1) {
    Title("title"), TitleDescending("titleDescending"),
    Artist("artist"), ArtistDescending("artistDescending"),
    RecentlyAdded("recentlyAdded", songVersion = 2), RecentlyAddedAscending("recentlyAddedAscending", songVersion = 2),
    ReleaseDate("releaseDate", songVersion = 2), ReleaseDateAscending("releaseDateAscending", songVersion = 2),
    MostPlayed("mostPlayed", byPlays = true), LeastPlayed("leastPlayed", byPlays = true),
    LastPlayed("lastPlayed", byPlays = true), LastPlayedAscending("lastPlayedAscending", byPlays = true),
    Time("time"), TimeDescending("timeDescending"),
    Album("album"), AlbumDescending("albumDescending"),
    Genre("genre"), GenreDescending("genreDescending"),
    RecentlyUpdated("recentlyUpdated"), RecentlyUpdatedAscending("recentlyUpdatedAscending");

    companion object {
        val titles = listOf(Title, TitleDescending)
        val added = listOf(RecentlyAdded, RecentlyAddedAscending)
        val plays = listOf(MostPlayed, LeastPlayed)
        val played = listOf(LastPlayed, LastPlayedAscending)
        val updated = listOf(RecentlyUpdated, RecentlyUpdatedAscending)
        val artists = titles + added + plays + played
        val albums = artists + listOf(Artist, ArtistDescending, ReleaseDate, ReleaseDateAscending)
        val songs = entries - updated.toSet()
        val standardAlbums = listOf(Title, Artist, RecentlyAdded, ReleaseDate, ReleaseDateAscending, MostPlayed, LastPlayed)

        fun named(sort: String): ListSort? = when (sort.lowercase()) {
            "year", "byyear" -> ReleaseDate
            "alphabeticalbyartist" -> Artist
            "frequent" -> MostPlayed
            "recent" -> LastPlayed
            "newest" -> RecentlyAdded
            else -> entries.firstOrNull { it.wireName.equals(sort, ignoreCase = true) }
        }
    }
}

/**
 * The order a Songs list is in, stated so that a screen never names another (§16.9). OpenSubsonic
 * has no list of all songs by title: only a list held whole on this device, or one the server says
 * it sorts, is in title order.
 */
internal data class LibrarySongsOrder(
    /** The sort the rows are in (`title`, `artist`, ...), or [SERVER]: the server's own, by no name. */
    val shown: String,
    /** Whether another sort can be chosen, which needs the whole list on this device. */
    val choosable: Boolean,
    /** Whether every song was read, so there is nothing more to load. */
    val whole: Boolean,
    /** Whether the orders to choose from are the server's ([ListSort]) and no others. */
    val byServer: Boolean = false,
) {
    companion object {
        const val SERVER = "server"
    }
}

/** The freshness of §16.14, plus [Loading], which is only ever published with nothing cached. */
internal sealed interface LibraryFreshness {
    /** Read from the server in this session under the current epoch. */
    data object Live : LibraryFreshness

    /** Served from the seen-cache; [asOfWall] is absent when the age is unknown (seeded rows). */
    data class Cached(val asOfWall: Long?, val reason: LibraryCachedReason) : LibraryFreshness

    /** Nothing cached and a live read in flight: the only state a loading indicator may show. */
    data object Loading : LibraryFreshness

    /** Nothing cached and nothing can be read. A statement of fact, never a spinner. */
    data class Unavailable(val reason: LibraryUnavailableReason) : LibraryFreshness
}

internal sealed interface LibraryCachedReason {
    data object Revalidating : LibraryCachedReason
    data object Offline : LibraryCachedReason
    data class Failed(val error: DomainError) : LibraryCachedReason
    data object Stale : LibraryCachedReason

    /**
     * Read live, but a read this screen owes beyond its own pages — a "load more" or "load before"
     * not yet made, with no failure recorded for it — is still to be made; the next revalidation
     * makes it (§16.14). Never `live` while one is owed.
     */
    data object Owed : LibraryCachedReason

    /** The reader itself failed while building or refreshing this screen (a defect, not the server). */
    data object InternalFailure : LibraryCachedReason
}

internal sealed interface LibraryUnavailableReason {
    /** Never read on this device, and offline: "Connect to your server to see it." */
    data object NotCachedOffline : LibraryUnavailableReason

    /** The server says it no longer exists (§16.11). */
    data object Gone : LibraryUnavailableReason

    data class Failed(val error: DomainError) : LibraryUnavailableReason

    /** The reader itself failed while building this screen (a defect, not the server). */
    data object InternalFailure : LibraryUnavailableReason
}

/**
 * Coverage of §16.12. [UnverifiedChanging]: the stamp moved on every re-read within the retry
 * bound while no scan was reported — the list is shown, and says it may not be one state.
 */
internal enum class LibraryCoverage { Complete, Open, UnverifiedScanning, UnverifiedNoEpoch, UnverifiedChanging }

/** For a detail screen: whether its child list is shown, still loading, or cannot be shown. */
internal enum class LibraryItemsState { Present, Loading, Unavailable }

internal enum class LibraryItemsOrder { Server, LocalView }

internal enum class LibraryPlayability { Downloaded, Streamable, UnavailableOffline }

/**
 * An album's or an artist's playability as a row or tile (§16.14): `Downloaded` when one of its
 * songs is on this device, `Streamable` online, and otherwise `UnavailableOffline` — nothing of it
 * can play now, so its play actions are not offered.
 */
internal fun albumPlayability(hasDownloadedSong: Boolean, online: Boolean): LibraryPlayability = when {
    hasDownloadedSong -> LibraryPlayability.Downloaded
    online -> LibraryPlayability.Streamable
    else -> LibraryPlayability.UnavailableOffline
}

/** Where the viewport should be. [chosen]: the person picked this row (a letter), so it goes to the top. */
internal data class LibraryAnchor(val itemRawId: String?, val index: Int, val chosen: Boolean = false)

/** One row, as flat values. Per-user state is the cached value with pending changes overlaid. */
internal sealed interface LibraryItem {
    val rawId: String
    val added: String? get() = null
    val played: String? get() = null
    val playCount: Long? get() = null

    data class Album(
        override val rawId: String,
        val title: String,
        val artistName: String?,
        val artistRawId: String?,
        val year: Int?,
        val genre: String?,
        val durationMilliseconds: Long?,
        val songCount: Int?,
        val artworkKey: String?,
        val starred: Boolean?,
        val userRating: Int?,
        override val playCount: Long?,
        val detailComplete: Boolean,
        val releaseTypes: List<String> = emptyList(),
        val originalReleaseDate: String? = null,
        val discographyGroup: String = "albums",
        val releaseDate: String? = null,
        override val added: String? = null,
        override val played: String? = null,
    ) : LibraryItem

    data class Artist(
        override val rawId: String,
        val name: String,
        val albumCount: Int?,
        val artworkKey: String?,
        val starred: Boolean?,
        val userRating: Int?,
        override val added: String? = null,
        override val played: String? = null,
        override val playCount: Long? = null,
    ) : LibraryItem

    data class Track(
        override val rawId: String,
        val title: String?,
        val albumRawId: String?,
        val albumTitle: String?,
        val artistName: String?,
        val artistRawId: String?,
        val discNumber: Int?,
        val trackNumber: Int?,
        val durationMilliseconds: Long?,
        val sourceContainer: AudioContainer?,
        val artworkKey: String?,
        val starred: Boolean?,
        val userRating: Int?,
        override val playCount: Long?,
        val playability: LibraryPlayability,
        val metadataMissing: Boolean,
        val atmos: Boolean = false,
        val trackGainDb: Double? = null,
        val trackPeak: Double? = null,
        val genre: String? = null,
        /** When this account last played it, in ISO 8601, as the server last said. */
        override val played: String? = null,
        /** The streaming service that plays it, and its recording code, for a song the server does not have. */
        val service: String? = null,
        val isrc: String? = null,
        val mayPreload: Boolean = false,
        /** Only on the page of a playlist that several people share: who put it in. */
        val addedBy: PlaylistAdder? = null,
        val playlistEntryKey: String? = null,
        /** The artist this song is filed under in Downloaded, which can differ from the performer. */
        val downloadedArtistRawId: String? = null,
        override val added: String? = null,
    ) : LibraryItem

    data class Playlist(
        override val rawId: String,
        val name: String,
        val songCount: Int?,
        val durationMilliseconds: Long?,
        val owner: String?,
        val artworkKey: String?,
        val comment: String? = null,
        /** Null when the server did not say; Navidrome omits a `false`. */
        val isPublic: Boolean? = null,
        /**
         * Whether this account may edit it: the server said `readonly: false`, or — for a server that
         * does not say — the account owns it, its [owner] compared ignoring case. Never true for
         * another user's playlist (§18.6). REQUIREMENT on the shells, not yet met by any: show
         * [owner], and present a playlist that is not editable as read-only — no edit affordance at
         * all, never one that fails when used — so another user's playlist is recognisable as theirs.
         */
        val editable: Boolean = false,
        /** Edits made on this device that the server has not yet confirmed are shown (§18.6). */
        val pendingChanges: Boolean = false,
        /** Created on this device and not yet on the server: its id is a local one, never sent. */
        val local: Boolean = false,
        /** What its picture is made of; empty until its songs have been read here, and [artworkKey] stands in. */
        val covers: List<PlaylistCover> = emptyList(),
        /** The maker's name as people know them; [owner] is the account's. */
        val ownerName: String? = null,
        /** The person signed in made it. */
        val own: Boolean = false,
        /** This server keeps playlists in two libraries (§29.9): the person's, and the one everybody has. */
        val twoLibraries: Boolean = false,
        /** It is in the person's My Library: theirs, shared with them by name, or kept. Every playlist is, where there is one list. */
        val inMyLibrary: Boolean = true,
        /** Somebody else's, which the person can keep in My Library and let go again. */
        val keepable: Boolean = false,
        val mayRename: Boolean = false,
        /** May put it in the Server Library, or take it out if it is there. */
        val mayPublish: Boolean = false,
        val mayDelete: Boolean = false,
        /** How many people are in it, the maker included; null for a playlist nobody shares. */
        val people: Int? = null,
        /** The first five of them by name, the maker first; empty where the server doesn't say. */
        val peopleNames: List<PlaylistPerson> = emptyList(),
        /** Someone shared it with the person, who hasn't opened it yet. */
        val isNew: Boolean = false,
        /** The server keeps its songs to rules, so nobody else changes them. */
        val smart: Boolean = false,
        val mayEditRules: Boolean = false,
        override val added: String? = null,
        val changed: String? = null,
        override val played: String? = null,
        override val playCount: Long? = null,
    ) : LibraryItem {
        val inServerLibrary: Boolean get() = twoLibraries && isPublic == true
    }

    data class Genre(override val rawId: String) : LibraryItem
}

// ---- Handles ------------------------------------------------------------------------------------------

internal interface LibraryWindowHandle {
    fun setCovered(value: Boolean)
    val query: LibraryQuery

    /**
     * Reads the next page of a paged list, at most one page beyond the viewport. One not made —
     * offline, failed, or discarded by a rebase — is owed: the screen says `failed` or `owed`,
     * never `live`, and the next revalidation ([refresh], or a reconnect) makes it (§16.14).
     */
    fun loadMore()

    /**
     * Reads the page before a window that does not start at the top (after a rebase), at most one
     * page before the viewport — the other half of "open on both sides" (§16.12). Owed when not
     * made, as [loadMore] is.
     */
    fun loadBefore()

    /**
     * The visible range, as indexes into the latest publication's [LibraryPublication.items].
     * Drives rebasing around the viewport and detail look-ahead.
     */
    fun setViewport(firstIndex: Int, lastIndex: Int)

    /**
     * An explicit refresh: re-reads the visible pages whatever their age, then makes any
     * [loadMore] or [loadBefore] still owed. It does nothing while the reader is offline; a
     * "Try again" for an offline screen must call reconnect instead (§16.14).
     */
    fun refresh()

    /**
     * Moves a sorted alphabetical list to the first item at or after [letter] (`"A"`..`"Z"` or
     * `"#"`): anchors immediately when the loaded window already covers it, or locates its server
     * offset with bounded probes and rebases the window under the bracketed scan-status rules.
     */
    fun jumpToLetter(letter: String) = Unit

    /**
     * Moves a paged list whose length is known to the server positions a screen shows, where none
     * of them is loaded: the window is read anew there, with the page after it. A newer place ends
     * the read for an older one. Offline, or where every row is here, it does nothing.
     */
    fun jumpToPositions(first: Int, last: Int) = Unit

    /** Idempotent; cancels this handle's in-flight reads. Nothing is published after it. */
    fun close()
}

/** Every method is confined to the reader's thread, like the handles it delegates to. */
internal class LibraryHomeHandle(private val rows: List<LibraryWindowHandle>) {
    fun row(index: Int): LibraryWindowHandle = rows[index]

    fun refresh() = rows.forEach(LibraryWindowHandle::refresh)

    fun close() = rows.forEach(LibraryWindowHandle::close)
}

internal enum class RevalidateCause { Open, Reconnect, Refresh, EpochChanged }

/**
 * How a connect-time epoch reading or a [LibraryReader.reconnect] ended. After [Failed] or
 * [InternalFailure] a reconnect's flush may already have sent changes. After [Failed] nothing after
 * the reading ran: a reader that was offline is still offline. After [InternalFailure] a reader
 * that was offline is offline again — if the failure came after the transition, every screen was
 * republished and every search re-run on the device, as for an unreachable report — and, while
 * the platform reports the server reachable, retries after a bounded backoff. A reader that was
 * already online stays online, with whatever its screens' own revalidations published. Either way
 * a reading the reader could not store was not adopted, and the next sequence — the retry, a
 * report, a reconnect or an epoch-cadence reading — still sees the epoch change the failed one saw,
 * so it revalidates the visible screen and rechecks the downloaded albums again.
 */
internal sealed interface ReaderConnectionOutcome {
    /** THIS call read the epoch. After a reconnect, the reader is online and the screen revalidated. */
    data class Read(val epoch: CatalogEpoch) : ReaderConnectionOutcome

    /** The server could not be read, with [error]. */
    data class Failed(val error: DomainError) : ReaderConnectionOutcome

    /** The reader itself failed (its database, a hook); recorded in `uncaughtFailures`. */
    data object InternalFailure : ReaderConnectionOutcome
}

// ---- Hooks --------------------------------------------------------------------------------------------

/** What this server says of playlists in its two libraries (§29.9). [publishes]: this account may put them in the Server Library. */
internal data class PlaylistLibraries(val publishes: Boolean)

/** A pending local change to one entity's user state (§16.20). Null fields are not pending. */
internal data class PendingUserState(val starred: Boolean? = null, val userRating: Int? = null, val inLibrary: Boolean? = null)

/**
 * R1d implements this over `mutation_outbox`: the latest pending value per field, overlaid at
 * publish time. The cache row keeps what the server last said; the overlay is never written into it.
 */
internal fun interface LibraryMutationOverlay {
    fun addedFavourites(): Set<CacheListMember> = emptySet()

    /** Keyed by kind AND id: ids of different kinds may be equal (an artist and an album both `4`). */
    fun pending(serverId: String, targets: Set<CacheListMember>): Map<CacheListMember, PendingUserState>

    companion object {
        val None = LibraryMutationOverlay { _, _ -> emptyMap() }
    }
}

/**
 * Playlist editing (§18.6) implements this over `mutation_outbox`: pending creates, deletes, header
 * and entry changes, overlaid on the playlist screens at publish time. Like [LibraryMutationOverlay]
 * it is never written into the cache.
 */
internal interface LibraryPlaylistOverlay {
    /**
     * A cached playlist as this account sees it: whose library it is in and what may be done with it. [pending] is an unsent + or its
     * removal, [covers] what its picture is made of.
     */
    fun item(cached: CachedPlaylist, pending: PendingUserState?, covers: List<PlaylistCover>): LibraryItem.Playlist

    /** The id a playlist screen reads: a playlist created here resolves to its server id once known. */
    fun resolve(rawId: String): String = rawId

    /** Whether [rawId] names a playlist not yet created on the server — an id that is never sent. */
    fun isLocal(rawId: String): Boolean = false

    /** The playlist list with pending creates, deletes and header changes applied. */
    fun overlayList(items: List<LibraryItem>): List<LibraryItem> = items

    fun folders(): PlaylistFolderTree? = null

    /**
     * One playlist: its header and entries with pending changes applied. [entries] is null when the
     * server's entries are not cached; the result's entries are null when still unknown.
     */
    fun overlayDetail(rawId: String, header: LibraryItem.Playlist?, entries: List<LibraryItem>?): PlaylistOverlayView =
        PlaylistOverlayView(header, entries, deletedLocally = false)

    companion object {
        val None: LibraryPlaylistOverlay = object : LibraryPlaylistOverlay {
            override fun item(cached: CachedPlaylist, pending: PendingUserState?, covers: List<PlaylistCover>) = cached.toItem().copy(covers = covers)
        }
    }
}

internal data class PlaylistOverlayView(
    val header: LibraryItem.Playlist?,
    val entries: List<LibraryItem>?,
    /** Deleted on this device: the screen says the playlist is gone before the server confirms it. */
    val deletedLocally: Boolean,
)

/**
 * One pass over a server's downloads, split the two ways its callers need it: [local] is every
 * track whose file is on the device and playable, [downloaded] is the subset the person's download
 * policy keeps (a cache-only row is local but never downloaded).
 */
internal data class DownloadedTrackSets(
    val local: Set<String>,
    val downloaded: Set<String>,
    /** [downloaded], the latest one first ([OnDeviceMedia.newestFirst]). */
    val newestFirst: List<String> = downloaded.toList(),
) {
    companion object {
        val Empty = DownloadedTrackSets(emptySet(), emptySet())
    }
}

/**
 * The reader's own view of [source]. While [readingOnce] runs, every screen answers from one read of the
 * downloads: each read checks every downloaded file, and a home page has some twenty shelves open.
 */
internal class ReaderDownloads(private val source: DownloadedTrackSource) : DownloadedTrackSource by source {
    private var reading = false
    private val read = mutableMapOf<String, DownloadedTrackSets>()

    /** Confined to the reader's thread, as every caller is; [block] doesn't suspend. */
    fun readingOnce(block: () -> Unit) {
        if (reading) return block()
        reading = true
        try { block() } finally { reading = false; read.clear() }
    }

    override fun trackSets(serverId: String): DownloadedTrackSets =
        if (reading) read.getOrPut(serverId) { source.trackSets(serverId) } else source.trackSets(serverId)

    override fun localTrackRawIds(serverId: String): Set<String> =
        if (reading) trackSets(serverId).local else source.localTrackRawIds(serverId)

    override fun localTracks(serverId: String, among: Set<String>): Set<String> = when {
        among.isEmpty() -> emptySet()
        reading -> trackSets(serverId).local.intersect(among)
        else -> source.localTracks(serverId, among)
    }

    override fun downloadedTrackRawIds(serverId: String): Set<String> =
        if (reading) trackSets(serverId).downloaded else source.downloadedTrackRawIds(serverId)
}

/** The tracks whose files are on the device, so they play offline: read from the `download` table. */
internal fun interface DownloadedTrackSource {
    fun downloadedTrackRawIds(serverId: String): Set<String>

    fun localTrackRawIds(serverId: String): Set<String> = downloadedTrackRawIds(serverId)

    /** [localTrackRawIds] for the songs of one page, without checking every other downloaded file. */
    fun localTracks(serverId: String, among: Set<String>): Set<String> =
        if (among.isEmpty()) emptySet() else localTrackRawIds(serverId).intersect(among)

    /**
     * Both sets from ONE read of the download table and one file check per row. Callers that need
     * both (a My Library snapshot needs the local set for every song's playability and the
     * downloaded set for the device-only rows) read here once instead of scanning twice.
     */
    fun trackSets(serverId: String): DownloadedTrackSets =
        DownloadedTrackSets(localTrackRawIds(serverId), downloadedTrackRawIds(serverId))

    /** Playlists whose download is wanted and that have at least one downloaded song, newest first. */
    fun downloadedPlaylistRawIds(serverId: String): List<String> = emptyList()

    companion object {
        val None = DownloadedTrackSource { emptySet() }

        /**
         * The tracks of one server whose download is `complete`, or `stale` (an update is
         * available, and the file still plays). When [downloadRootPath] is provided, each row is
         * also checked against the file on disk (regular file, non-empty, matching expected byte
         * length when recorded) so a vanished or truncated file is never reported playable.
         */
        fun fromDownloads(
            database: DulcetDatabase,
            downloadRootPath: String? = null,
            fileSystem: FileSystem? = null,
        ) = object : DownloadedTrackSource {
            private val root = downloadRootPath?.takeIf(String::isNotBlank)?.toPath(normalize = true)
            init {
                require(root == null || fileSystem != null) {
                    "fileSystem is required when downloadRootPath is provided"
                }
            }

            // The rule lives in one place (OnDeviceMedia); this source is its reader-side view.
            override fun localTrackRawIds(serverId: String): Set<String> = trackSets(serverId).local

            override fun localTracks(serverId: String, among: Set<String>): Set<String> =
                OnDeviceMedia.localTracks(database, serverId, fileSystem, root, among)

            override fun downloadedTrackRawIds(serverId: String): Set<String> =
                trackSets(serverId).downloaded

            override fun trackSets(serverId: String): DownloadedTrackSets =
                OnDeviceMedia.trackSets(database, serverId, fileSystem, root)

            override fun downloadedPlaylistRawIds(serverId: String): List<String> {
                val automatic = (database.offlineLibraryQueries.selectSettings(serverId).executeAsOneOrNull()
                    ?.automatic_downloads ?: 1L) == 1L
                val projection = OfflineLibraryProjection(database)
                val intents = projection.playlistDownloadIntents(serverId)
                val followed = projection.automaticPlaylists(serverId)
                val listed = database.seenCacheQueries.selectListMembers(serverId, canonicalListKey("getPlaylists", emptyMap()))
                    .executeAsList().filter { it.item_kind == "playlist" }.map { it.raw_id }
                val downloaded = downloadedTrackRawIds(serverId)
                if (downloaded.isEmpty()) return emptyList()
                return (intents.filterValues { it }.keys + listed).distinct().filter { intents[it] ?: (automatic && followed(it)) }.filter { id ->
                    database.seenCacheQueries.selectListMembers(serverId, playlistDetailListKey(id)).executeAsList()
                        .any { it.raw_id in downloaded }
                }
            }
        }
    }
}

/**
 * A visible surface that is not a window: the session's open searches. [revalidate] runs on the
 * reader's thread, when the reader goes offline and at a successful reconnect's revalidation step
 * (§16.14 step 3), after the windows.
 */
internal fun interface ReaderVisibleSurface {
    fun revalidate()
}

/** The scrobble and mutation outboxes, flushed first on reconnect (§16.14 step 1). */
internal fun interface ReconnectOutboxes {
    suspend fun flush()

    companion object {
        val None = ReconnectOutboxes { }
    }
}

// ---- Errors -------------------------------------------------------------------------------------------

internal fun Throwable.asReaderError(): DomainError = when (this) {
    is TimeoutCancellationException -> DomainError.Transport.Timeout
    is LibraryRequestFailure -> error
    is AuthenticatedEndpointFailure -> error
    else -> mapAccountConnectionFailure(this)
}

/**
 * 401, 403 or 407 with no envelope: the server or a proxy in front of it refused ACCESS —
 * credentials, a proxy's own authentication, or a block. Whether every other change would meet it
 * too is not known from one request; [LibraryReader.pingAfterRefusal] asks.
 */
internal val DomainError.Server.HttpStatus.refusesAccess: Boolean get() = status == 401 || status == 403 || status == 407

/**
 * A refusal of ACCESS rather than of the change: credentials refused (envelope code 40 or 41, or a
 * bare 401, which reads as `Auth.InvalidCredentials` whoever sent it), or a bare 403 or 407. Code 50
 * (`Auth.Forbidden`) is not: it refuses this change for this user, and is a refusal.
 */
internal val DomainError.refusesAccess: Boolean
    get() = (this is DomainError.Auth && this != DomainError.Auth.Forbidden) || (this is DomainError.Server.HttpStatus && refusesAccess)

/**
 * One outbox's run of 429s (§18.6 "Failures"). It begins with the first 429 that outbox meets for a
 * change still queued — a 429 for one withdrawn or undone while its request was out begins nothing,
 * though its flush met it and so it keeps a run going — and ends when a flush of that outbox sends
 * something and meets no 429, when a flush finishes with nothing pending (defensive: every way a
 * queue empties here already ends the run), or when the queue empties here ([end]) — never on one
 * delivery, so a limiter that admits one request per window is one run: told once, its floor
 * doubling throughout ([LibraryReader.noteBusy]).
 */
internal class BusyRun {
    /** The 429s met in this run; 0 between runs. */
    var streak: Int = 0
        private set

    fun met(): Int {
        streak += 1
        return streak
    }

    fun end() {
        streak = 0
    }

    /** A flush of the outbox finished: [met429] this flush, having [sent] requests, with [pending] changes left. */
    fun flushed(met429: Boolean, sent: Int, pending: Int) {
        if (pending == 0 || (!met429 && sent > 0)) end()
    }
}

/** The first wait after a 429, doubled for each further 429 of the run (§18.6 "Failures"). ASSUMED. */
internal val LIBRARY_BUSY_FLOOR: Duration = 2.seconds

/**
 * The longest a flush waits after a 429, whatever `Retry-After` says (§18.6 "Failures"): a longer or
 * absurd value is read as this. ASSUMED: asking again after five minutes costs one request.
 */
internal val LIBRARY_BUSY_CAP: Duration = 5.minutes

/** The doublings after which the floor is past [LIBRARY_BUSY_CAP] anyway; bounds the shift. */
private const val BUSY_MAX_DOUBLINGS = 16

/** The longest a silent line is given, once the server has answered for it more than once. */
private const val SILENCE_MAX_MILLIS = 24_000L

/** The reader and the queue share a check. A refusal from a transfer supersedes a check still on the wire. */
internal class DownloadChecks {
    private val checking = Mutex()
    private val lastCheck = MutableStateFlow<ComparableTimeMark?>(null)
    val allowed = MutableStateFlow<Boolean?>(null)
    val due: Boolean get() = (lastCheck.value?.elapsedNow() ?: Duration.INFINITE) >= 1.hours

    fun answered(answer: Boolean) {
        lastCheck.value = TimeSource.Monotonic.markNow()
        allowed.value = answer
    }

    suspend fun check(
        clock: TimeSource.WithComparableMarks = TimeSource.Monotonic,
        force: Boolean = false,
        remember: (Boolean) -> Unit,
        ask: suspend () -> Boolean?,
    ) {
        val previous = lastCheck.value
        checking.withLock {
            if (previous !== lastCheck.value || !force && !due) return
            val started = clock.markNow()
            val answer = try {
                ask()
            } finally {
                lastCheck.compareAndSet(previous, started)
            }
            currentCoroutineContext().ensureActive()
            if (answer == null || lastCheck.value !== started) return
            remember(answer)
            allowed.value = answer
        }
    }
}

internal suspend fun AuthenticatedEndpointClient.askDownloadRole(username: String): Boolean? = try {
    val response = request("getUser", mapOf("username" to username))
    downloadRole(response.statusCode, response.body.decodeToString())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}

/** The reader and background transfers open separate connections, sometimes in either order. */
internal class DownloadAccess(
    private val queries: com.legitimateapps.dulcet.database.LibraryDepthQueries,
    private val serverId: String,
) {
    fun allowed(): Boolean = runCatching {
        queries.selectEntry(serverId, "account.download", "allowed").executeAsOneOrNull() != "0"
    }.getOrDefault(true)

    fun remember(allowed: Boolean) {
        runCatching {
            if (allowed) queries.deleteEntry(serverId, "account.download", "allowed")
            else queries.putEntry(serverId, "account.download", "allowed", "0", 0)
        }
    }
}

private const val CAPABILITY_CATEGORY = "server.capability"
private const val FORM_POST_CAPABILITY = "formPost"

/** 413 or 414: the request was too large for the server or a proxy. The same request never fits. */
internal val DomainError.Server.HttpStatus.tooLarge: Boolean get() = status == 413 || status == 414

/**
 * A gateway that could not reach the server — as unreachable as no answer at all: 502, 503 or 504,
 * and the origin errors a CDN in front of the server answers with, 520 to 524 and 530 (OBSERVED
 * 2026-09-24, each listed at
 * https://developers.cloudflare.com/support/troubleshooting/http-status-codes/cloudflare-5xx-errors/).
 * Like any 5xx it proves nothing about whether the server applied the request ([provesNotApplied]).
 */
internal val DomainError.Server.HttpStatus.gatewayCannotReachServer: Boolean
    get() = status.isGatewayStatus

internal val Int.isGatewayStatus: Boolean get() = this in 502..504 || this in 520..524 || this == 530

internal val DomainError.isGatewayFailure: Boolean
    get() = this is DomainError.Server.HttpStatus && gatewayCannotReachServer

/**
 * A 4xx refused the request before anything handled it; a 5xx may come from a gateway after the
 * server applied it, so it proves nothing.
 */
internal val DomainError.Server.HttpStatus.provesNotApplied: Boolean get() = status in 400..499

/** Subsonic code 70, "the requested data was not found". */
internal fun DomainError.isNotFound(): Boolean =
    (this is DomainError.Server.Known && code == 70) || (this is DomainError.Server.Unknown && code == 70)
