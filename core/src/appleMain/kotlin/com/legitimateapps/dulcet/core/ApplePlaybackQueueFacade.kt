package com.legitimateapps.dulcet.core

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okio.FileSystem
import platform.Foundation.NSUUID
import platform.posix.time
import kotlin.time.TimeSource
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

public class ApplePlaybackQueueItemDto(
    public val providerInstanceId: String,
    public val rawId: String,
    /** Negative means unknown. */
    public val durationMilliseconds: Long,
    /** The item's album, when known: two entries of one album never crossfade (§12.8). */
    public val albumRawId: String?,
) {
    public constructor(providerInstanceId: String, rawId: String, durationMilliseconds: Long) :
        this(providerInstanceId, rawId, durationMilliseconds, null)

    internal fun toQueueItem(): PlaybackQueueItem = PlaybackQueueItem(
        itemId = ProviderItemId(providerInstanceId, rawId),
        duration = durationMilliseconds.takeIf { it >= 0 }?.milliseconds,
        albumRawId = albumRawId,
    )
}

/** One credit of an [ApplePlaybackAutoplayTrackDto]; [role] is `Artist` or `AlbumArtist`. */
public class ApplePlaybackQueueCreditDto(
    public val role: String,
    public val name: String,
    public val artistRawId: String?,
)

/**
 * What AutoPlay's answer said about one track (§14.8), kept so a relaunch names its queue row
 * from this device. Negative numbers mean unknown; [sourceContainer] is a core container name.
 */
public class ApplePlaybackAutoplayTrackDto(
    public val rawId: String,
    public val title: String,
    public val credits: List<ApplePlaybackQueueCreditDto>,
    public val albumTitle: String?,
    public val albumRawId: String?,
    public val discNumber: Int,
    public val trackNumber: Int,
    public val durationMilliseconds: Long,
    public val sourceContainer: String?,
    public val artworkKey: String?,
    public val atmos: Boolean = false,
    public val trackGainDb: Double? = null,
    public val trackPeak: Double? = null,
) {
    // Keep the initializer exported to Swift before Atmos was added.
    public constructor(
        rawId: String,
        title: String,
        credits: List<ApplePlaybackQueueCreditDto>,
        albumTitle: String?,
        albumRawId: String?,
        discNumber: Int,
        trackNumber: Int,
        durationMilliseconds: Long,
        sourceContainer: String?,
        artworkKey: String?,
    ) : this(
        rawId, title, credits, albumTitle, albumRawId, discNumber, trackNumber,
        durationMilliseconds, sourceContainer, artworkKey, atmos = false,
    )

    internal fun toCacheRecord(): CacheTrackRecord = CacheTrackRecord(
        rawId = rawId,
        albumRawId = albumRawId,
        title = title,
        albumTitle = albumTitle,
        credits = credits.map { credit ->
            CacheCredit(if (credit.role == "AlbumArtist") CreditRole.AlbumArtist else CreditRole.Artist,
                credit.name, credit.artistRawId)
        },
        discNumber = discNumber.takeIf { it >= 0 },
        trackNumber = trackNumber.takeIf { it >= 0 },
        durationMilliseconds = durationMilliseconds.takeIf { it >= 0 },
        atmos = atmos,
        trackGainDb = trackGainDb, trackPeak = trackPeak,
        sourceContainer = sourceContainer?.let { name -> AudioContainer.entries.firstOrNull { it.name == name } },
        artworkKey = artworkKey,
    )
}

/** An AutoPlay request (§14.8): fetch up to [count] tracks like the seed, none of [excludedRawIds]. */
public class ApplePlaybackAutoplayRequestDto internal constructor(
    public val key: String,
    public val seedRawId: String,
    public val excludedRawIds: List<String>,
    public val count: Int,
    /** Set when the queue is a station: read its next [count] songs and answer `appendStationPage`. */
    public val station: AppleQueueStationDto? = null,
)

/**
 * The station a queue plays (§29.4). [source] is `server` (its own opaque [id]), `genre` (a name),
 * `decade` (its first year) or `artist` (an id); [session] and [nextOffset] are its place.
 */
public class AppleQueueStationDto(
    public val source: String,
    public val id: String,
    public val title: String,
    public val session: String,
    public val nextOffset: Int,
) {
    internal fun toStation() = QueueStation(
        source = requireNotNull(StationSource.entries.firstOrNull { it.storageValue == source }) { "unknown station source" },
        id = id, title = title, session = session, nextOffset = nextOffset,
    )
}

internal fun QueueStation.toAppleDto() = AppleQueueStationDto(source.storageValue, id, title, session, nextOffset)

public class ApplePlaybackQueueRequestDto(
    public val items: List<ApplePlaybackQueueItemDto>,
    /** `album`, `playlist`, `search`, or `artist`. */
    public val sourceKind: String,
    public val sourceRawId: String?,
    public val sourceDisplayName: String,
    /** Negative means the head after optional shuffling. */
    public val startIndex: Int,
    public val shuffle: Boolean,
    /** Set when [items] are a station's first songs; its `nextOffset` is where the next page starts. */
    public val station: AppleQueueStationDto?,
) {
    public constructor(
        items: List<ApplePlaybackQueueItemDto>, sourceKind: String, sourceRawId: String?,
        sourceDisplayName: String, startIndex: Int, shuffle: Boolean,
    ) : this(items, sourceKind, sourceRawId, sourceDisplayName, startIndex, shuffle, null)
}

/** "Play Next" / "Play Later" (§14.1). `mode` is `playNext` or `playLater`. */
public class ApplePlaybackQueueInsertionDto(
    public val items: List<ApplePlaybackQueueItemDto>,
    /** `album`, `playlist`, `search`, `artist`, or `library`. */
    public val sourceKind: String,
    public val sourceRawId: String?,
    public val sourceDisplayName: String,
    public val mode: String,
)

public class ApplePlaybackQueueEntryDto internal constructor(
    public val queueEntryId: String,
    public val providerInstanceId: String,
    public val rawId: String,
    public val sourceDisplayName: String,
    /** `library`, `album`, `playlist`, `search` or `artist`: where the entry was played from. */
    public val sourceKind: String,
    /** The source's own id (an album's, a playlist's, an artist's), null for `library` and `search`. */
    public val sourceRawId: String?,
    public val isAutoplay: Boolean = false,
)

public class ApplePlaybackCoreSessionDto internal constructor(
    public val queueEntryId: String,
    public val playbackSessionId: String,
    public val attemptId: String,
    public val providerInstanceId: String,
    public val rawId: String,
    public val phase: String,
    /** Negative means unknown. */
    public val positionMilliseconds: Long,
    /** Negative means unknown. */
    public val durationMilliseconds: Long,
    public val seekability: String,
    public val rate: Double,
    /**
     * How the current attempt failed: `beforeStart`, `afterPartial` -- it played, then stopped --
     * or null while it has not failed.
     */
    public val failure: String? = null,
)

public class ApplePlaybackQueueSnapshotDto internal constructor(
    public val entries: List<ApplePlaybackQueueEntryDto>,
    /** Negative means no current entry. */
    public val currentIndex: Int,
    /** `off`, `all`, or `one`. */
    public val repeatMode: String,
    public val shuffleEnabled: Boolean,
    public val currentSession: ApplePlaybackCoreSessionDto?,
    /**
     * Whether Skip past the current entry reaches a different entry (spec §12.12). The one Skip
     * predicate: the core's automatic skip asks the same question, so the shell never computes it.
     */
    public val canSkipPastCurrent: Boolean = false,
    public val autoplayEnabled: Boolean = false,
    /** AutoPlay is on and neither repeat nor shuffle is: Up Next shows its AutoPlay section. */
    public val autoplayActive: Boolean = false,
    public val awaitingAutoplay: Boolean = false,
    /** `endOfTrack`, `endOfQueue`, or null when no sleep timer waits for the music. */
    public val stopPoint: String? = null,
    /** The overlap at the current entry's end, in milliseconds; zero is a gapless boundary. */
    public val crossfadeIntoNextMilliseconds: Long = 0,
    /** The station this queue plays, or null. Shuffle, repeat and AutoPlay do not apply to one. */
    public val station: AppleQueueStationDto? = null,
    /**
     * Changes whenever [entries] may have. Every position report brings a snapshot, about twice a
     * second, and reading thousands of entries across the boundary each time is what this saves.
     */
    public val entriesRevision: Long = 0,
)

public class ApplePlaybackStartDirectiveDto internal constructor(
    public val queueEntryId: String,
    public val playbackSessionId: String,
    public val attemptId: String,
    public val providerInstanceId: String,
    public val rawId: String,
    /** Negative means unknown. */
    public val durationMilliseconds: Long,
    /** Negative means no saved position. */
    public val resumePositionMilliseconds: Long,
    public val shouldAutoPlay: Boolean,
)

public class ApplePlaybackQueueTransitionDto internal constructor(
    public val snapshot: ApplePlaybackQueueSnapshotDto?,
    public val startDirective: ApplePlaybackStartDirectiveDto?,
    /** `input`, `persistence`, or null. */
    public val errorKind: String?,
    /**
     * A registered gapless preload to resolve and hand to the engine's `preloadNext`. Never
     * something to start: the engine reports `AdvancedToPreloaded` when it takes over.
     */
    public val preloadDirective: ApplePlaybackStartDirectiveDto? = null,
    /** A preload the core discarded; the shell must remove it from the engine. */
    public val discardedPreloadAttemptId: String? = null,
    /**
     * The queue entry this transition skipped past because its failure was the track's own
     * (spec §12.12). The shell tells the person, naming the track; the start directive is the
     * entry after it.
     */
    public val skippedAfterFailureQueueEntryId: String? = null,
    /** The sleep timer's stop point was reached here; the owner ends its timer. */
    public val stopPointReached: Boolean = false,
    /** Next reached the preload the engine holds open: tell the engine to take this attempt over now. */
    public val takeOverAttemptId: String? = null,
)

public class ApplePlaybackDeliveryConfigurationOutcomeDto internal constructor(
    public val configured: Boolean,
    /** `input`, `persistence`, or null. */
    public val errorKind: String?,
)

/**
 * What this process has done with scrobble effects since the client was created. Counts are per
 * process, not per session: a pending row from an earlier launch is delivered and counted here too.
 *
 * `submittedPlaysDelivered` moves only when the server acknowledged a `submission=true` call with an
 * `ok` envelope. Handing a play to the durable outbox (`submittedPlaysPersisted`) is not delivery,
 * and a shell that reports "played" on the persisted count alone is reporting the wrong event.
 */
public class ApplePlaybackDeliveryReportDto internal constructor(
    public val submittedPlaysPersisted: Long,
    public val submittedPlaysDelivered: Long,
    public val submittedPlaysPending: Long,
    public val submittedPlayFailedAttempts: Long,
    public val nowPlayingSent: Long,
    public val nowPlayingDropped: Long,
    /**
     * Plays the server refused as its own (error 70, the track is gone) three times while it went on
     * accepting others, which the outbox therefore dropped (spec §15.3). Each is also counted in
     * `submittedPlayFailedAttempts`. A diagnostic counter: only the debug delivery marker shows it.
     */
    public val submittedPlaysRefusedDropped: Long = 0,
)

/**
 * Objective-C-compatible queue facade. Its owner serializes calls; every public operation closes
 * failures into [ApplePlaybackQueueTransitionDto] instead of allowing a Kotlin exception to cross.
 */
public class ApplePlaybackQueueClient private constructor(
    compositionResult: ApplePlaybackQueueCompositionResult,
    deliveryDispatcher: CoroutineDispatcher,
    private val identityDatabaseName: String? = null,
    private val reopenDatabaseName: String? = null,
    private val reopenDownloadRootPath: String? = null,
) {
    private var sharedDatabase: DulcetDatabaseStore? = null
    private var databaseStore: DulcetDatabaseStore?
    private var database: com.legitimateapps.dulcet.database.DulcetDatabase?
    private var controller: PlaybackQueueController?
    private var resumePositions: ResumePositionStore?
    private var availability = compositionResult.composition?.availability
    private var initializationErrorKind: String?
    private var closed = false
    private var lastWaitsForServer = false
    private val pendingEffects = ArrayDeque<PlaybackCoreEffect>()
    private val deliveryScope = CoroutineScope(SupervisorJob() + deliveryDispatcher)
    // Only wire work stops on path loss. The event consumer and account retirement stay alive.
    private val sends = CoroutineScope(deliveryScope.coroutineContext + SupervisorJob(deliveryScope.coroutineContext[Job]))
    private var recoveryDrain: Job? = null
    private val deliveryEvents = Channel<ApplePlaybackDeliveryEvent>(Channel.UNLIMITED)
    private val nowPlayingSend = Mutex()
    private var delivery: ApplePlaybackDeliveryComposition? = null
    private var deliveryCounts = ApplePlaybackDeliveryCounts()
    private var lastKnownPending = 0L
    private var deliveryReportObserver: ((ApplePlaybackDeliveryReportDto) -> Unit)? = null

    init {
        databaseStore = compositionResult.composition?.databaseStore
        database = compositionResult.composition?.database
        controller = compositionResult.composition?.controller
        resumePositions = compositionResult.composition?.resumePositions
        initializationErrorKind = compositionResult.errorKind
        deliveryScope.launch {
            for (event in deliveryEvents) {
                if (lastNetworkAvailable && event.delivery === delivery) sends.launch { deliverNetworkEvent(event) }.join()
            }
        }
    }

    public constructor(databaseName: String) : this(
        openApplePlaybackQueue(databaseName, downloadRootPath = null),
        Dispatchers.Main,
        databaseName,
        reopenDatabaseName = databaseName,
        reopenDownloadRootPath = null,
    )

    public constructor(databaseName: String, downloadRootPath: String?) : this(
        openApplePlaybackQueue(databaseName, downloadRootPath),
        Dispatchers.Main,
        databaseName,
        reopenDatabaseName = databaseName,
        reopenDownloadRootPath = downloadRootPath,
    )

    internal constructor(controller: PlaybackQueueController) : this(
        ApplePlaybackQueueCompositionResult(
            composition = ApplePlaybackQueueComposition(null, null, controller, null),
            errorKind = null,
        ),
        Dispatchers.Main,
    )

    internal constructor(
        database: com.legitimateapps.dulcet.database.DulcetDatabase,
        controller: PlaybackQueueController,
        resumePositions: ResumePositionStore,
        deliveryDispatcher: CoroutineDispatcher = Dispatchers.Main,
    ) : this(
        ApplePlaybackQueueCompositionResult(
            composition = ApplePlaybackQueueComposition(
                databaseStore = null,
                database = database,
                controller = controller,
                resumePositions = resumePositions,
            ),
            errorKind = null,
        ),
        deliveryDispatcher,
    )

    public fun beginSharing(hosts: Boolean): ApplePlaybackQueueTransitionDto = runClosed {
        check(sharedDatabase == null)
        val temporary = DulcetDriverFactory(inMemory = true).openDulcetDatabase()
        try {
            controllerOrThrow().beginSharing(PersistentQueueStore(temporary.database), hosts)
                .also { sharedDatabase = temporary }
        } finally {
            if (sharedDatabase == null) temporary.close()
        }
    }

    public fun showSharedQueue(
        request: ApplePlaybackQueueRequestDto,
        ids: List<String>,
        original: List<String>?,
        autoplay: List<String>,
        supplies: Boolean,
        start: Boolean,
    ): ApplePlaybackQueueTransitionDto = runClosed {
        val source = QueueSourceContext(QueueSourceKind.Library, null, request.sourceDisplayName)
        val automatic = autoplay.toSet()
        val entries = request.items.mapIndexed { index, dto ->
            val item = dto.toQueueItem()
            val added = if (ids[index] in automatic) QueueAddedBy.Autoplay else QueueAddedBy.PlayNow
            QueueEntry(QueueEntryId(ids[index]), item.itemId, source, added, item.duration, item.albumRawId)
        }
        val state = QueueState(
            ServerId(entries.first().providerItemId.providerInstanceId), entries, request.startIndex,
            QueueRepeatMode.Off, if (original == null) QueueShuffleState.Disabled else QueueShuffleState.Enabled,
            request.station?.toStation(),
        )
        val byId = entries.associateBy { it.queueEntryId.value }
        controllerOrThrow().showSharedQueue(state, original?.mapNotNull(byId::get) ?: entries, start, supplies)
    }

    public fun finishSharedQueue(attemptId: String): ApplePlaybackQueueTransitionDto = runClosed {
        controllerOrThrow().finishSharedQueue(AttemptId(attemptId))
    }

    public fun endSharing(): ApplePlaybackQueueTransitionDto = runClosed {
        try {
            controllerOrThrow().endSharing()
        } finally {
            sharedDatabase?.close()
            sharedDatabase = null
        }
    }

    /** Called after retiring platform playback, before installing another account's delivery. */
    public fun selectAccount(providerInstanceId: String): ApplePlaybackQueueTransitionDto = runClosed {
        requireNotNull(controller).selectAccount(providerInstanceId)
    }

    /** Exact queued metadata from this account's local seen-cache. No download index or
     * network read is needed to name the last selected track at launch. */
    public fun cachedQueueTracks(account: PlaybackEndpointAccount): List<AppleLibraryReaderItem> = try {
        ensureOpen()
        val snapshot = controller?.snapshot()
        val cache = snapshot?.let { accountCache(account) }
        if (snapshot == null || cache == null) emptyList() else {
            val ids = snapshot.entries.mapNotNull { entry ->
                entry.itemId.rawId.takeIf { entry.itemId.providerInstanceId == account.providerInstanceId }
            }.distinct()
            cache.queueTracks(ids).map {
                it.toItem(null, LibraryPlayability.Streamable).toApple(account.providerInstanceId)
            }
        }
    } catch (_: Throwable) { emptyList() }

    /** This account's seen-cache, only while its identity holds and the stored binding is this
     * account's own: a queue facade never purges or rebinds a namespace. */
    private fun accountCache(account: PlaybackEndpointAccount): BoundSeenCache? {
        val store = databaseStore ?: return null
        val authorized = identityDatabaseName?.let {
            AppleLibraryReaderIdentityAuthorization.capture(it, account.providerInstanceId).currentToken() != null
        } ?: false
        if (!authorized) return null
        val binding = database?.seenCacheQueries?.selectBinding(account.providerInstanceId)?.executeAsOneOrNull()
        val sameBinding = binding == null || (binding.normalized_base_url == account.normalizedBaseUrl
            && binding.username == account.username)
        if (!sameBinding) return null
        return SeenCacheStore(store, SeenCacheWallClock { ApplePlaybackWallClock.nowEpochMilliseconds() }).bind(CacheBinding(
            account.providerInstanceId, account.normalizedBaseUrl, account.username))
    }

    private var lastNetworkAvailable: Boolean = true

    /** Network reachability changes queue eligibility without changing or deleting queue entries. */
    public fun setNetworkAvailable(available: Boolean) {
        ensureOpen()
        val wasOffline = !lastNetworkAvailable || availability?.online == false
        lastNetworkAvailable = available
        if (!available && !wasOffline) {
            pendingEffects.removeAll { it is PlaybackCoreEffect.RecordPlaybackEvent && it.event is RecordedPlaybackEvent.NowPlaying }
            // Invalidate events already queued, even if the path returns before they are consumed.
            delivery = delivery?.copy()
            sends.coroutineContext.cancelChildren()
        }
        // A reachable/foreground report revalidates the connection even without a prior outage.
        if (available) delivery?.sender?.invalidateCapabilities()
        // Each report re-reads what is on this phone at the next question, so a queue that goes
        // offline judges its entries by the files here now.
        if (availability?.online != available) localMediaChanged()
        availability?.online = available
        if (available && wasOffline) drainPendingPlays(clearTransportBackoff = true)
    }

    /**
     * Stop queued events and retries before joining sends that already read their rows. A send on a dead line is
     * left behind after a few seconds: its play is still there to be counted.
     */
    public fun retirePlayDelivery(providerInstanceId: String, completion: () -> Unit) {
        val id = ServerId(providerInstanceId)
        val retiring = delivery?.takeIf { it.serverId == id }
        if (retiring != null) {
            delivery = null
            retiring.retry?.cancel()
        }
        deliveryScope.launch {
            withTimeoutOrNull(8.seconds) {
                awaitScrobbleDrain(id)
                nowPlayingSend.withLock { }
            }
            retiring?.sender?.close()
            completion()
        }
    }

    /** Sends waiting plays once through this client's serialized delivery loop. */
    public fun drainPendingPlays(clearTransportBackoff: Boolean = false) {
        if (!lastNetworkAvailable || recoveryDrain?.isActive == true) return
        val active = delivery ?: return
        val retry = active.retry ?: return
        active.sender?.invalidateCapabilities()
        recoveryDrain = sends.launch {
            if (clearTransportBackoff) active.worker?.clearTransportBackoff()
            retry.drainNow()
        }
    }

    /**
     * Whether this account has a server to wait for. A queue with nothing left on this device then
     * moves on to its next song, which the shell holds until the server answers, instead of ending.
     */
    public fun setWaitsForServer(waits: Boolean) {
        lastWaitsForServer = waits
        ensureOpen()
        controller?.waitsForServer = waits
    }

    /** A download finished, was removed or was evicted: the offline queue asks the files again. */
    public fun localMediaChanged() {
        ensureOpen()
        availability?.onDevice?.invalidate()
        controller?.deviceSongsChanged()
    }

    public fun configureDelivery(
        account: PlaybackEndpointAccount,
    ): ApplePlaybackDeliveryConfigurationOutcomeDto {
        ensureOpen()
        val database = database
            ?: return ApplePlaybackDeliveryConfigurationOutcomeDto(false, "persistence")
        return try {
            setNetworkAvailable(true)
            val authorization = identityDatabaseName?.let {
                AppleLibraryReaderIdentityAuthorization.capture(it, account.providerInstanceId)
            } ?: AppleLibraryReaderIdentityAuthorization()
            val identityClockOrigin = TimeSource.Monotonic.markNow()
            val identityCache = PlayIdentityCache(
                check = {
                    val error = ServerIdentityGate(database, account.providerInstanceId,
                        AccountConnectionRequest(account.normalizedBaseUrl, account.username, account.password, account.allowLocalHttp)).validate()
                    if (error == DomainError.Protocol.ServerIdentityChanged) authorization.reject()
                    error
                },
                clock = OutboxMonotonicClock { identityClockOrigin.elapsedNow() },
            )
            installDelivery(
                serverId = ServerId(account.providerInstanceId),
                sender = ScrobbleEndpointSender(account, authorization::currentToken),
                outbox = PersistentScrobbleOutbox(database, ApplePlaybackWallClock),
                validateServerIdentity = {
                    if (authorization.currentToken() == null) DomainError.Protocol.ServerIdentityChanged
                    else {
                        val error = identityCache.validate()
                        if (authorization.currentToken() == null) DomainError.Protocol.ServerIdentityChanged else error
                    }
                },
            )
            ApplePlaybackDeliveryConfigurationOutcomeDto(true, null)
        } catch (_: IllegalArgumentException) {
            ApplePlaybackDeliveryConfigurationOutcomeDto(false, "input")
        } catch (_: Throwable) {
            ApplePlaybackDeliveryConfigurationOutcomeDto(false, "persistence")
        }
    }

    /**
     * Opens local submitted-play persistence without a network sender or retry worker. A saved
     * session can play downloaded tracks before Reconnect; those plays remain in the durable
     * outbox until [configureDelivery] installs network delivery. Ephemeral now-playing is dropped.
     */
    public fun configureOfflineDelivery(): ApplePlaybackDeliveryConfigurationOutcomeDto {
        ensureOpen()
        val database = database
            ?: return ApplePlaybackDeliveryConfigurationOutcomeDto(false, "persistence")
        return try {
            setNetworkAvailable(false)
            configurePersistenceOnlyDelivery(PersistentScrobbleOutbox(database, ApplePlaybackWallClock))
            ApplePlaybackDeliveryConfigurationOutcomeDto(true, null)
        } catch (_: Throwable) {
            ApplePlaybackDeliveryConfigurationOutcomeDto(false, "persistence")
        }
    }

    /**
     * Receives every change to the delivery report, on the delivery dispatcher (the main thread in
     * production). The observer is the only way a shell can learn that a submitted play reached the
     * server: the ingestion calls return once the play is persisted, which is earlier.
     *
     * The observer fires RE-ENTRANTLY from inside the ingestion call that persisted the play
     * (`captureEffects`), before that call has returned its transition. It must record and return;
     * calling back into this client from it would nest a queue operation inside another.
     */
    public fun setDeliveryReportObserver(
        observer: ((ApplePlaybackDeliveryReportDto) -> Unit)?,
    ) {
        deliveryReportObserver = observer
        observer?.invoke(deliveryReport())
    }

    /**
     * Never throws across the boundary: the pending count is a SQLite read, and after [close] or
     * on a storage failure it falls back to the last count this client managed to read.
     */
    public fun deliveryReport(): ApplePlaybackDeliveryReportDto {
        val pending = try {
            delivery?.outbox?.count() ?: lastKnownPending
        } catch (_: Throwable) {
            lastKnownPending
        }
        lastKnownPending = pending
        return deliveryCounts.toDto(pending = pending)
    }

    internal fun installDelivery(
        serverId: ServerId,
        sender: ScrobbleEndpointSender,
        outbox: PersistentScrobbleOutbox,
        wallClock: OutboxWallClock = ApplePlaybackWallClock,
        monotonicClock: OutboxMonotonicClock? = null,
        validateServerIdentity: suspend () -> DomainError? = { null },
    ) {
        delivery?.sender?.close()
        delivery?.retry?.cancel()
        val monotonicOrigin = TimeSource.Monotonic.markNow()
        val worker = ScrobbleOutboxDeliveryWorker(
            serverId = serverId,
            outbox = outbox,
            sender = sender,
            wallClock = wallClock,
            monotonicClock = monotonicClock ?: OutboxMonotonicClock { monotonicOrigin.elapsedNow() },
            validateServerIdentity = validateServerIdentity,
            diagnosticSink = ScrobbleOutboxDiagnosticSink { event ->
                when (event) {
                    is ScrobbleOutboxDiagnosticEvent.DeliveryFailed -> updateDeliveryReport {
                        copy(submittedPlayFailedAttempts = submittedPlayFailedAttempts + 1)
                    }
                    is ScrobbleOutboxDiagnosticEvent.RefusedDropped -> updateDeliveryReport {
                        copy(
                            submittedPlayFailedAttempts = submittedPlayFailedAttempts + 1,
                            submittedPlaysRefusedDropped = submittedPlaysRefusedDropped + 1,
                        )
                    }
                    else -> Unit
                }
            },
        )
        // A play the server did not take is retried here, on the worker's backoff, while the
        // client lives (spec §15.3). Every drain reports through the callbacks below, whether an
        // ingestion or the loop's own timer started it; both run on the delivery dispatcher.
        val retry = ScrobbleOutboxRetryLoop(
            scope = sends,
            drain = { worker.onForeground() },
            onDrained = { result ->
                // Counts server acknowledgements and nothing else: a drain that found no pending
                // row, or whose send failed, reports the same delivered count it started with.
                updateDeliveryReport {
                    copy(submittedPlaysDelivered = submittedPlaysDelivered + result.deliveredCount)
                }
            },
            onFailed = {
                // A storage failure, or a drain racing close(): this runs on a coroutine the shell
                // never sees, and an exception here would terminate the process. Report it as a
                // failed attempt; the play stays in the outbox and the loop tries again.
                updateDeliveryReport {
                    copy(submittedPlayFailedAttempts = submittedPlayFailedAttempts + 1)
                }
            },
        )
        delivery = ApplePlaybackDeliveryComposition(sender, outbox, worker, retry, validateServerIdentity, serverId)
        val waiting = pendingEffects.toList()
        pendingEffects.clear()
        captureEffects(waiting)
        if (lastNetworkAvailable) sends.launch { retry.drainNow() }
    }

    public fun replaceAndStart(
        request: ApplePlaybackQueueRequestDto,
        allowUnavailable: Boolean = false,
    ): ApplePlaybackQueueTransitionDto = runClosed {
        val first = request.items.firstOrNull()
            ?: throw IllegalArgumentException("A playback queue cannot be empty")
        val sourceKind = request.sourceKind.toQueueSourceKind()
        val providerInstanceId = first.providerInstanceId
        val sourceId = request.sourceRawId?.let {
            ProviderItemId(providerInstanceId, it)
        }
        require(request.items.all { it.providerInstanceId == providerInstanceId })
        controllerOrThrow().replaceAndStart(
            PlaybackQueueRequest(
                items = request.items.map(ApplePlaybackQueueItemDto::toQueueItem),
                sourceContext = QueueSourceContext(
                    kind = sourceKind,
                    sourceId = sourceId,
                    displayName = request.sourceDisplayName,
                ),
                startIndex = request.startIndex.takeIf { it >= 0 },
                shuffle = request.shuffle,
                station = request.station?.toStation(),
            ),
            allowUnavailable = allowUnavailable,
        )
    }

    /** [replaceAndStart], keeping [tracks]' metadata so a relaunch names every row the queue took. */
    public fun replaceAndStart(
        request: ApplePlaybackQueueRequestDto,
        account: PlaybackEndpointAccount?,
        tracks: List<ApplePlaybackAutoplayTrackDto>,
        allowUnavailable: Boolean = false,
    ): ApplePlaybackQueueTransitionDto {
        val transition = replaceAndStart(request, allowUnavailable)
        if (account != null && tracks.isNotEmpty()) rememberQueuedAutoplayTracks(account, tracks)
        return transition
    }

    public fun enqueue(
        insertion: ApplePlaybackQueueInsertionDto,
        allowUnavailable: Boolean = false,
    ): ApplePlaybackQueueTransitionDto =
        runClosed {
            val first = insertion.items.firstOrNull()
                ?: throw IllegalArgumentException("Nothing to add")
            val providerInstanceId = first.providerInstanceId
            require(insertion.items.all { it.providerInstanceId == providerInstanceId })
            controllerOrThrow().enqueue(
                PlaybackQueueInsertion(
                    items = insertion.items.map(ApplePlaybackQueueItemDto::toQueueItem),
                    sourceContext = QueueSourceContext(
                        kind = insertion.sourceKind.toQueueSourceKind(),
                        sourceId = insertion.sourceRawId?.let {
                            ProviderItemId(providerInstanceId, it)
                        },
                        displayName = insertion.sourceDisplayName,
                    ),
                    mode = when (insertion.mode) {
                        "playNext" -> QueueInsertionMode.PlayNext
                        "playLater" -> QueueInsertionMode.Append
                        else -> throw IllegalArgumentException("Unknown insertion mode")
                    },
                ),
                allowUnavailable,
            )
        }

    /** Goes on with the list this queue was started from; of the songs already heard the last [keptHeard] stay. */
    public fun goOn(insertion: ApplePlaybackQueueInsertionDto, keptHeard: Int): ApplePlaybackQueueTransitionDto = runClosed {
        val providerInstanceId = insertion.items.firstOrNull()?.providerInstanceId
        val sourceId = providerInstanceId?.let { server -> insertion.sourceRawId?.let { ProviderItemId(server, it) } }
        controllerOrThrow().goOn(
            insertion.items.map(ApplePlaybackQueueItemDto::toQueueItem),
            QueueSourceContext(insertion.sourceKind.toQueueSourceKind(), sourceId, insertion.sourceDisplayName),
            keptHeard,
        )
    }

    public fun setAutoplay(enabled: Boolean): ApplePlaybackQueueTransitionDto = runClosed {
        controllerOrThrow().setAutoplay(enabled)
    }

    /** The AutoPlay request to answer now, handed out once; null when the queue wants none. */
    public fun takeAutoplayRequest(): ApplePlaybackAutoplayRequestDto? = try {
        ensureOpen()
        controllerOrThrow().takeAutoplayRequest()?.let { request ->
            ApplePlaybackAutoplayRequestDto(
                key = request.key,
                seedRawId = request.seed.rawId,
                excludedRawIds = request.excludedRawIds.toList(),
                count = request.count,
                station = request.station?.toAppleDto(),
            )
        }
    } catch (_: Throwable) {
        null
    }

    /**
     * Answers the AutoPlay request with songs on this device while the queue plays only those, or once
     * the server left the request unanswered (§14.8). Null when nothing was added and the request waits.
     */
    public fun answerAutoplayFromDevice(serverDidNotAnswer: Boolean): ApplePlaybackQueueTransitionDto? {
        ensureOpen()
        val availability = availability ?: return null
        if (availability.online && !serverDidNotAnswer) return null
        val answer = try {
            controllerOrThrow().answerAutoplayFromDevice {
                availability.onDevice?.isPlayableHere(it.providerInstanceId, it.rawId) == true
            }
        } catch (_: Throwable) {
            null
        }
        return answer?.let { runClosed { it.transition } }
    }

    /** Retires an unanswered operation; a retry is issued under a fresh key. */
    public fun releaseAutoplayRequest(key: String) {
        try {
            controllerOrThrow().releaseAutoplayRequest(key)
        } catch (_: Throwable) {
            // A closed facade has no request to retry. No exception crosses Objective-C.
        }
    }

    /** Answers AutoPlay request [key]; an empty list says nothing was found. */
    public fun appendAutoplay(
        key: String,
        items: List<ApplePlaybackQueueItemDto>,
    ): ApplePlaybackQueueTransitionDto = runClosed {
        controllerOrThrow().appendAutoplay(key, items.map(ApplePlaybackQueueItemDto::toQueueItem))
    }

    /**
     * Answers AutoPlay request [key] and keeps [tracks]' metadata for the rows the queue took, so
     * a relaunch restores every AutoPlay row from this device, online or offline (§14.8). Only
     * rows [account]'s seen-cache lacks are written ([BoundSeenCache.rememberUnseenTracks]).
     */
    public fun appendAutoplay(
        key: String,
        items: List<ApplePlaybackQueueItemDto>,
        account: PlaybackEndpointAccount?,
        tracks: List<ApplePlaybackAutoplayTrackDto>,
    ): ApplePlaybackQueueTransitionDto {
        val transition = appendAutoplay(key, items)
        if (account != null && tracks.isNotEmpty()) rememberQueuedAutoplayTracks(account, tracks)
        return transition
    }

    /**
     * Answers a station's request [key] with the songs read from its place; [returned] counts every
     * song the server sent and [session] is the order it pinned, if any. Keeps [tracks]' metadata as
     * [appendAutoplay] does.
     */
    public fun appendStationPage(
        key: String,
        items: List<ApplePlaybackQueueItemDto>,
        returned: Int,
        session: String?,
        account: PlaybackEndpointAccount?,
        tracks: List<ApplePlaybackAutoplayTrackDto>,
    ): ApplePlaybackQueueTransitionDto {
        val transition = runClosed {
            controllerOrThrow().appendStationPage(key, items.map(ApplePlaybackQueueItemDto::toQueueItem), returned, session)
        }
        if (account != null && tracks.isNotEmpty()) rememberQueuedAutoplayTracks(account, tracks)
        return transition
    }

    private fun rememberQueuedAutoplayTracks(account: PlaybackEndpointAccount, tracks: List<ApplePlaybackAutoplayTrackDto>) {
        try {
            val queued = controller?.snapshot()?.entries.orEmpty()
                .filter { it.itemId.providerInstanceId == account.providerInstanceId }
                .mapTo(mutableSetOf()) { it.itemId.rawId }
            val taken = tracks.filter { it.rawId in queued }
            if (taken.isEmpty()) return
            accountCache(account)?.rememberUnseenTracks(taken.map(ApplePlaybackAutoplayTrackDto::toCacheRecord))
        } catch (_: Throwable) {
            // Remembering is an optimisation; the relaunch fill still reads missing rows. No
            // exception crosses Objective-C.
        }
    }

    /** `endOfTrack`, `endOfQueue`, or null to clear. */
    public fun setStopPoint(stopPoint: String?): ApplePlaybackQueueTransitionDto = runClosed {
        controllerOrThrow().setStopPoint(
            when (stopPoint) {
                null -> null
                "endOfTrack" -> PlaybackStopPoint.EndOfCurrentEntry
                "endOfQueue" -> PlaybackStopPoint.EndOfQueue
                else -> throw IllegalArgumentException("Unknown stop point")
            },
        )
    }

    /** Whole seconds, 0 (off) to [PlaybackCrossfade.MAXIMUM_SECONDS]. */
    public fun setCrossfadeSeconds(seconds: Int): ApplePlaybackQueueTransitionDto = runClosed {
        controllerOrThrow().setCrossfade(PlaybackCrossfade.decodeSeconds(seconds).seconds)
    }

    public fun moveEntry(queueEntryId: String, toIndex: Int): ApplePlaybackQueueTransitionDto =
        runClosed { controllerOrThrow().move(QueueEntryId(queueEntryId), toIndex) }

    public fun moveEntries(queueEntryIds: List<String>, beforeEntryId: String?): ApplePlaybackQueueTransitionDto = runClosed {
        controllerOrThrow().moveAll(queueEntryIds.mapTo(mutableSetOf(), ::QueueEntryId), beforeEntryId?.let(::QueueEntryId))
    }

    public fun removeEntry(queueEntryId: String): ApplePlaybackQueueTransitionDto = runClosed {
        controllerOrThrow().remove(QueueEntryId(queueEntryId))
    }

    public fun removeEntries(queueEntryIds: List<String>): ApplePlaybackQueueTransitionDto = runClosed {
        controllerOrThrow().removeAll(queueEntryIds.mapTo(mutableSetOf(), ::QueueEntryId))
    }

    public fun clearUpcoming(): ApplePlaybackQueueTransitionDto = runClosed {
        controllerOrThrow().clearUpcoming()
    }

    public fun jumpTo(queueEntryId: String, allowUnavailable: Boolean = false): ApplePlaybackQueueTransitionDto = runClosed {
        val entry = QueueEntryId(queueEntryId)
        val transition = controllerOrThrow().jumpTo(entry, allowUnavailable)
        // The controller treats a vanished entry as a no-op; this facade's contract reports it as a
        // closed input refusal, like removeEntry and moveEntry, so Swift can tell the two apart.
        require(transition.snapshot.entries.any { it.queueEntryId == entry }) { "Unknown queue entry" }
        transition
    }

    /**
     * Play with no session (§15.5): after an engine teardown it resumes the listen the teardown
     * cut off; after a finished queue, whose last entry keeps no saved position, it replays that
     * entry from the start. See [PlaybackQueueController.startCurrent].
     */
    public fun startCurrent(): ApplePlaybackQueueTransitionDto = runClosed {
        controllerOrThrow().startCurrent()
    }

    public fun selectedResumePositionMilliseconds(): Long = try {
        ensureOpen()
        val snapshot = controllerOrThrow().snapshot()
        val selected = snapshot.currentIndex?.let { snapshot.entries.getOrNull(it) }
        if (sharedDatabase != null) 0L else selected?.let { resumePositions?.restore(it.itemId)?.inWholeMilliseconds } ?: 0L
    } catch (_: Throwable) {
        0L
    }

    /**
     * Previous with no session: the selected entry again from the top, as a new session, clearing
     * its saved position (§15.5) -- a restart, not the resumption Play makes ([startCurrent]).
     * With no active queue it changes nothing.
     */
    public fun replayCurrent(): ApplePlaybackQueueTransitionDto = runClosed {
        controllerOrThrow().replayCurrent()
    }

    /** Previous may replay the live entry while preserving its paused transport. */
    public fun replayCurrent(shouldAutoPlay: Boolean): ApplePlaybackQueueTransitionDto = runClosed {
        controllerOrThrow().replayCurrent(shouldAutoPlay = shouldAutoPlay)
    }

    /**
     * Try Again on the selected entry. The core decides what that is (§12.1): the same session
     * with a new attempt after a failure before start, and after a partial failure a further
     * attempt inside the same session, resuming from where it stopped with the accumulator
     * carried across; the selected entry's start when no session exists; and nothing otherwise.
     */
    public fun retryCurrent(): ApplePlaybackQueueTransitionDto = runClosed {
        controllerOrThrow().retryCurrent()
    }

    /** Route-recovery intent is captured by the native owner; paused work cannot autoplay. */
    public fun retryCurrentForRouteRecovery(shouldAutoPlay: Boolean): ApplePlaybackQueueTransitionDto = runClosed {
        controllerOrThrow().retryCurrentForRouteRecovery(shouldAutoPlay)
    }

    /** §29.4: the stereo replacement of a song whose mix is gone. A negative position is the top. */
    public fun retryCurrentWithoutMix(
        failedAttemptId: String,
        resumePositionMilliseconds: Long,
        shouldAutoPlay: Boolean,
    ): ApplePlaybackQueueTransitionDto = runClosed {
        controllerOrThrow().retryCurrentWithoutMix(
            AttemptId(failedAttemptId),
            resumePositionMilliseconds.takeIf { it > 0 }?.milliseconds,
            shouldAutoPlay,
        )
    }

    /** Only the selected current item may be probed; passive queue eligibility is unchanged. */
    public fun retryCurrentAllowingUnavailableCurrent(): ApplePlaybackQueueTransitionDto = runClosed {
        controllerOrThrow().retryCurrent(allowUnavailableCurrent = true)
    }

    /**
     * Play after a stop (§12.1): the current attempt was stopped (`Skipped`), the engine's stop
     * removed its item, and a play addressed to it would reach nothing. The selected entry starts
     * again as a new session, as Android's Play after Stop does, through the same core restart
     * ([PlaybackQueueController.restartAfterStop]); it resumes from the position the stop saved,
     * the same listen picked up again (§15.5). A session that ended naturally -- including one
     * whose end is held while a preload takes over -- or is live, failed (that is [retryCurrent])
     * or absent changes nothing.
     */
    public fun restartStoppedCurrent(): ApplePlaybackQueueTransitionDto = runClosed {
        controllerOrThrow().restartAfterStop()
    }

    public fun preloadNextForSession(
        playbackSessionId: String,
        sharedNextEntryId: String? = null,
    ): ApplePlaybackQueueTransitionDto = runClosed {
        controllerOrThrow().preloadNext(PlaybackSessionId(playbackSessionId), sharedNextEntryId?.let(::QueueEntryId))
    }

    public fun discardPreload(attemptId: String): ApplePlaybackQueueTransitionDto = runClosed {
        controllerOrThrow().discardPreload(AttemptId(attemptId))
    }

    /**
     * Skips keep the play state the person sees (§14.1): pass `shouldAutoPlay` false while paused
     * and the reached entry starts paused. Every skip -- in-app, lock screen, Control Center --
     * passes it, so none of them can start sound the person did not ask for.
     */
    public fun next(shouldAutoPlay: Boolean): ApplePlaybackQueueTransitionDto = runClosed {
        controllerOrThrow().next(shouldAutoPlay)
    }

    public fun previous(shouldAutoPlay: Boolean): ApplePlaybackQueueTransitionDto = runClosed {
        controllerOrThrow().previous(shouldAutoPlay)
    }

    /**
     * Pass `takesOverPreloaded` when the engine holds its preloaded item open and can go on to it; the
     * transition then names `takeOverAttemptId` if Next uses it, and starts the entry afresh if not.
     */
    public fun nextForSession(
        playbackSessionId: String,
        shouldAutoPlay: Boolean,
        takesOverPreloaded: Boolean,
    ): ApplePlaybackQueueTransitionDto = runClosed {
        controllerOrThrow().nextForSession(PlaybackSessionId(playbackSessionId), shouldAutoPlay, takesOverPreloaded)
    }

    public fun previousForSession(playbackSessionId: String, shouldAutoPlay: Boolean): ApplePlaybackQueueTransitionDto =
        runClosed {
            controllerOrThrow().previousForSession(PlaybackSessionId(playbackSessionId), shouldAutoPlay)
        }

    /** Available IDs indicate present resolvability, not authoritative library membership. */
    public fun restoreCurrentPausedWithCatalog(
        providerInstanceId: String,
        availableRawIds: List<String>,
    ): ApplePlaybackQueueTransitionDto = runClosed {
        controllerOrThrow().restoreCurrentPausedWithCatalog(
            ServerId(providerInstanceId), availableRawIds.toSet(),
        )
    }

    public fun restoreCurrentPaused(): ApplePlaybackQueueTransitionDto = runClosed {
        controllerOrThrow().restoreCurrentPaused()
    }

    /**
     * The person pressed Play on the current session, reported as they press it and before the
     * command reaches the engine (§12.12 rule 4): a Play pressed before the engine is ready
     * produces no engine event at all, and a failure can come before Ready.
     */
    public fun recordPlayRequested(playbackSessionId: String): ApplePlaybackQueueTransitionDto =
        runClosed { controllerOrThrow().recordPlayRequested(PlaybackSessionId(playbackSessionId)) }

    public fun recordStartPauseRequested(playbackSessionId: String, attemptId: String): ApplePlaybackQueueTransitionDto =
        runClosed { controllerOrThrow().recordStartPauseRequested(PlaybackSessionId(playbackSessionId), AttemptId(attemptId)) }

    /** `none`, `seek`, `move` or `replay`; media facts alone do not establish a live attempt. */
    public fun previousAction(
        playbackSessionId: String,
        pendingPositionMilliseconds: Long,
        sharedHasPrevious: Boolean,
    ): String = try {
        ensureOpen()
        if (initializationErrorKind != null) "none" else when (
            controllerOrThrow().previousAction(
                PlaybackSessionId(playbackSessionId),
                pendingPositionMilliseconds.takeIf { it >= 0 }?.milliseconds,
                sharedHasPrevious,
            )
        ) {
            PlaybackPreviousAction.None -> "none"
            PlaybackPreviousAction.Seek -> "seek"
            PlaybackPreviousAction.Move -> "move"
            PlaybackPreviousAction.Replay -> "replay"
        }
    } catch (_: Throwable) {
        "none"
    }

    public fun acceptsCommand(
        playbackSessionId: String,
        requiresSeekable: Boolean,
    ): Boolean = try {
        ensureOpen()
        initializationErrorKind == null &&
            controllerOrThrow().acceptsCommand(
                PlaybackSessionId(playbackSessionId),
                requiresSeekable,
            )
    } catch (_: Throwable) {
        false
    }

    public fun setShuffle(enabled: Boolean): ApplePlaybackQueueTransitionDto = runClosed {
        controllerOrThrow().setShuffle(enabled)
    }

    public fun cycleRepeatMode(): ApplePlaybackQueueTransitionDto = runClosed {
        controllerOrThrow().cycleRepeatMode()
    }

    public fun snapshot(): ApplePlaybackQueueTransitionDto = runClosed {
        PlaybackQueueTransition(controllerOrThrow().snapshot(), null, emptyList())
    }

    public fun recordPreparing(attemptId: String): ApplePlaybackQueueTransitionDto =
        record { PlaybackEngineEvent.Preparing(AttemptId(attemptId)) }

    public fun recordReady(
        attemptId: String,
        durationMilliseconds: Long,
        seekability: String,
    ): ApplePlaybackQueueTransitionDto = record {
        PlaybackEngineEvent.Ready(
            AttemptId(attemptId),
            durationMilliseconds.takeIf { it >= 0 }?.milliseconds,
            seekability.toPlaybackSeekability(),
        )
    }

    public fun recordPlaybackProgressBegan(
        attemptId: String,
        wallClockEpochMilliseconds: Long,
        mediaPositionMilliseconds: Long,
    ): ApplePlaybackQueueTransitionDto = record {
        PlaybackEngineEvent.PlaybackProgressBegan(
            AttemptId(attemptId),
            PlaybackWallClockTime(wallClockEpochMilliseconds),
            mediaPositionMilliseconds.nonNegativeMilliseconds(),
        )
    }

    public fun recordBuffering(
        attemptId: String,
        positionMilliseconds: Long,
    ): ApplePlaybackQueueTransitionDto = record {
        PlaybackEngineEvent.Buffering(
            AttemptId(attemptId),
            positionMilliseconds.nonNegativeMilliseconds(),
        )
    }

    public fun recordBufferingEnded(
        attemptId: String,
        positionMilliseconds: Long,
    ): ApplePlaybackQueueTransitionDto = record {
        PlaybackEngineEvent.BufferingEnded(
            AttemptId(attemptId),
            positionMilliseconds.nonNegativeMilliseconds(),
        )
    }

    public fun recordPaused(
        attemptId: String,
        positionMilliseconds: Long,
    ): ApplePlaybackQueueTransitionDto = record {
        PlaybackEngineEvent.Paused(
            AttemptId(attemptId),
            positionMilliseconds.nonNegativeMilliseconds(),
        )
    }

    public fun recordResumed(
        attemptId: String,
        positionMilliseconds: Long,
    ): ApplePlaybackQueueTransitionDto = record {
        PlaybackEngineEvent.Resumed(
            AttemptId(attemptId),
            positionMilliseconds.nonNegativeMilliseconds(),
        )
    }

    public fun recordPositionChanged(
        attemptId: String,
        mediaPositionMilliseconds: Long,
        monotonicUptimeNanoseconds: Long,
    ): ApplePlaybackQueueTransitionDto = record {
        PlaybackEngineEvent.PositionChanged(
            AttemptId(attemptId),
            mediaPositionMilliseconds.nonNegativeMilliseconds(),
            PlaybackMonotonicTime(monotonicUptimeNanoseconds.nonNegativeNanoseconds()),
        )
    }

    public fun recordDurationChanged(
        attemptId: String,
        durationMilliseconds: Long,
    ): ApplePlaybackQueueTransitionDto = record {
        PlaybackEngineEvent.DurationChanged(
            AttemptId(attemptId),
            durationMilliseconds.nonNegativeMilliseconds(),
        )
    }

    public fun recordSeekCompleted(
        attemptId: String,
        fromMilliseconds: Long,
        toMilliseconds: Long,
    ): ApplePlaybackQueueTransitionDto = record {
        PlaybackEngineEvent.SeekCompleted(
            AttemptId(attemptId),
            fromMilliseconds.nonNegativeMilliseconds(),
            toMilliseconds.nonNegativeMilliseconds(),
        )
    }

    public fun recordSeekFailed(
        attemptId: String,
        fromMilliseconds: Long,
        toMilliseconds: Long,
    ): ApplePlaybackQueueTransitionDto = record {
        PlaybackEngineEvent.SeekFailed(
            AttemptId(attemptId),
            fromMilliseconds.nonNegativeMilliseconds(),
            toMilliseconds.nonNegativeMilliseconds(),
        )
    }

    public fun recordEndedNaturally(
        attemptId: String,
        finalPositionMilliseconds: Long,
    ): ApplePlaybackQueueTransitionDto = record {
        PlaybackEngineEvent.EndedNaturally(
            AttemptId(attemptId),
            finalPositionMilliseconds.nonNegativeMilliseconds(),
        )
    }

    public fun recordSkipped(
        attemptId: String,
        positionMilliseconds: Long,
        reason: String,
    ): ApplePlaybackQueueTransitionDto = record {
        PlaybackEngineEvent.Skipped(
            AttemptId(attemptId),
            positionMilliseconds.nonNegativeMilliseconds(),
            reason.toPlaybackSkipReason(),
        )
    }

    public fun recordRouteFailedBeforeStart(attemptId: String, errorKind: String): ApplePlaybackQueueTransitionDto = runClosed {
        controllerOrThrow().recordPlaybackEvent(PlaybackEngineEvent.FailedBeforeStart(
            AttemptId(attemptId), errorKind.toClosedPlaybackDomainError()), awaitingRouteRecovery = true)
    }

    public fun recordRouteFailedAfterPartial(attemptId: String, positionMilliseconds: Long,
        errorKind: String,
    ): ApplePlaybackQueueTransitionDto = runClosed {
        controllerOrThrow().recordPlaybackEvent(PlaybackEngineEvent.FailedAfterPartial(
            AttemptId(attemptId), positionMilliseconds.nonNegativeMilliseconds(),
            errorKind.toClosedPlaybackDomainError()), awaitingRouteRecovery = true)
    }

    public fun recordFailedBeforeStart(
        attemptId: String,
        errorKind: String,
    ): ApplePlaybackQueueTransitionDto = record {
        PlaybackEngineEvent.FailedBeforeStart(
            AttemptId(attemptId),
            errorKind.toClosedPlaybackDomainError(),
        )
    }

    public fun recordFailedAfterPartial(
        attemptId: String,
        positionMilliseconds: Long,
        errorKind: String,
    ): ApplePlaybackQueueTransitionDto = record {
        PlaybackEngineEvent.FailedAfterPartial(
            AttemptId(attemptId),
            positionMilliseconds.nonNegativeMilliseconds(),
            errorKind.toClosedPlaybackDomainError(),
        )
    }

    public fun recordRouteChanged(
        attemptId: String,
        oldRoute: String,
        newRoute: String,
        didPause: Boolean,
    ): ApplePlaybackQueueTransitionDto = record {
        PlaybackEngineEvent.RouteChanged(
            AttemptId(attemptId),
            oldRoute.toPlaybackRouteKind(),
            newRoute.toPlaybackRouteKind(),
            didPause,
        )
    }

    public fun recordInterruptionBegan(
        attemptId: String,
        shouldResume: Boolean,
    ): ApplePlaybackQueueTransitionDto = record {
        PlaybackEngineEvent.InterruptionBegan(AttemptId(attemptId), shouldResume)
    }

    public fun recordInterruptionEnded(
        attemptId: String,
        shouldResume: Boolean,
    ): ApplePlaybackQueueTransitionDto = record {
        PlaybackEngineEvent.InterruptionEnded(AttemptId(attemptId), shouldResume)
    }

    public fun recordAttemptReplaced(
        oldAttemptId: String,
        newAttemptId: String,
    ): ApplePlaybackQueueTransitionDto = record {
        PlaybackEngineEvent.AttemptReplaced(AttemptId(oldAttemptId), AttemptId(newAttemptId))
    }

    public fun recordAdvancedToPreloaded(
        oldAttemptId: String,
        newAttemptId: String,
    ): ApplePlaybackQueueTransitionDto = record {
        PlaybackEngineEvent.AdvancedToPreloaded(
            AttemptId(oldAttemptId),
            AttemptId(newAttemptId),
        )
    }

    public fun recordRateChanged(
        attemptId: String,
        rate: Double,
    ): ApplePlaybackQueueTransitionDto = record {
        PlaybackEngineEvent.RateChanged(AttemptId(attemptId), rate)
    }

    public fun recordEngineTornDown(
        attemptId: String,
        reason: String,
    ): ApplePlaybackQueueTransitionDto = record {
        PlaybackEngineEvent.EngineTornDown(
            AttemptId(attemptId),
            reason.toPlaybackEngineTeardownReason(),
        )
    }

    public fun recordSourceRefreshRequired(
        attemptId: String,
        reason: String,
    ): ApplePlaybackQueueTransitionDto = record {
        PlaybackEngineEvent.SourceRefreshRequired(
            AttemptId(attemptId),
            reason.toPlaybackSourceRefreshReason(),
        )
    }

    public fun recordObservationResynced(
        attemptId: String,
        status: String,
        mediaPositionMilliseconds: Long,
        durationMilliseconds: Long,
        seekability: String,
        rate: Double,
        progressStartWallClockEpochMilliseconds: Long,
    ): ApplePlaybackQueueTransitionDto = record {
        PlaybackEngineEvent.ObservationResynced(
            AttemptId(attemptId),
            PlaybackObservationSnapshot(
                status = status.toPlaybackObservationStatus(),
                mediaPosition = mediaPositionMilliseconds.takeIf { it >= 0 }?.milliseconds,
                duration = durationMilliseconds.takeIf { it >= 0 }?.milliseconds,
                seekability = seekability.toPlaybackSeekability(),
                rate = rate,
                sessionStartWallClock = progressStartWallClockEpochMilliseconds
                    .takeIf { it >= 0 }
                    ?.let(::PlaybackWallClockTime),
            ),
        )
    }

    public fun close() {
        closed = true
        try {
            deliveryReportObserver = null
            deliveryEvents.close()
            deliveryScope.cancel()
            delivery?.sender?.close()
            delivery?.retry?.cancel()
            delivery = null
            sharedDatabase?.close()
            databaseStore?.close()
        } catch (_: Throwable) {
            // Closing is best effort and exports no failure-bearing resource.
        }
    }

    /** Reopens the database once files become readable after a locked pre-unlock launch. */
    private fun ensureOpen() {
        if (closed || initializationErrorKind != "persistence") return
        val name = reopenDatabaseName ?: return
        val opened = openApplePlaybackQueue(name, reopenDownloadRootPath)
        val composition = opened.composition ?: return
        if (opened.errorKind != null) return
        databaseStore = composition.databaseStore
        database = composition.database
        controller = composition.controller
        resumePositions = composition.resumePositions
        availability = composition.availability
        availability?.online = lastNetworkAvailable
        controller?.waitsForServer = lastWaitsForServer
        initializationErrorKind = null
    }

    private fun runClosed(
        operation: () -> PlaybackQueueTransition,
    ): ApplePlaybackQueueTransitionDto {
        ensureOpen()
        val initializationFailure = initializationErrorKind
        if (initializationFailure != null) {
            return ApplePlaybackQueueTransitionDto(null, null, initializationFailure)
        }
        return try {
            operation().also { captureEffects(it.effects) }.let { it.toAppleDto(entryDtos(it.snapshot.entries)) }
        } catch (_: IllegalArgumentException) {
            ApplePlaybackQueueTransitionDto(null, null, "input")
        } catch (_: Throwable) {
            ApplePlaybackQueueTransitionDto(null, null, "persistence")
        }
    }

    private var entryDtos = EntryDtos(emptyList(), emptyList(), 0)

    /** The core hands out the same list while the queue is the same, so nothing is mapped again. */
    private fun entryDtos(entries: List<PlaybackQueueEntrySnapshot>): EntryDtos {
        if (entryDtos.of !== entries) {
            entryDtos = EntryDtos(entries, entries.map { it.toAppleDto() }, entryDtos.revision + 1)
        }
        return entryDtos
    }

    private fun controllerOrThrow(): PlaybackQueueController = checkNotNull(controller)

    /**
     * The event is built inside [runClosed]: reading the shell's names, reasons and positions can
     * throw on a malformed value, and no Kotlin exception may cross into Swift (docs/TRAPS.md trap 17).
     */
    private fun record(event: () -> PlaybackEngineEvent): ApplePlaybackQueueTransitionDto = runClosed {
        controllerOrThrow().recordPlaybackEvent(event())
    }

    internal fun drainPendingEffects(): List<PlaybackCoreEffect> = buildList {
        while (pendingEffects.isNotEmpty()) add(pendingEffects.removeFirst())
    }

    internal fun pendingSubmittedPlayCount(): Long = delivery?.outbox?.count() ?: 0

    internal fun configurePersistenceOnlyDelivery(outbox: PersistentScrobbleOutbox) {
        delivery?.retry?.cancel()
        delivery?.sender?.close()
        delivery = ApplePlaybackDeliveryComposition(null, outbox, null, null)
        val waiting = pendingEffects.toList()
        pendingEffects.clear()
        captureEffects(waiting)
    }

    private fun captureEffects(effects: List<PlaybackCoreEffect>) {
        effects.forEach { effect ->
            when (effect) {
                is PlaybackCoreEffect.RecordPlaybackEvent -> {
                    val activeDelivery = delivery
                    if (activeDelivery == null) {
                        if (lastNetworkAvailable || effect.event is RecordedPlaybackEvent.SubmittedPlay) pendingEffects += effect
                    } else {
                        if (effect.event is RecordedPlaybackEvent.SubmittedPlay) {
                            activeDelivery.outbox.persistSynchronously(effect.event)
                            updateDeliveryReport {
                                copy(submittedPlaysPersisted = submittedPlaysPersisted + 1)
                            }
                        }
                        // Offline now-playing must never be deferred until Reconnect. Submitted
                        // plays are already durable; installing network delivery drains them.
                        if (lastNetworkAvailable && activeDelivery.sender != null) {
                            check(deliveryEvents.trySend(ApplePlaybackDeliveryEvent(activeDelivery, effect.event)).isSuccess)
                        }
                    }
                }
                is PlaybackCoreEffect.PersistResumePosition -> {
                    if (sharedDatabase != null) return@forEach
                    val store = resumePositions
                    if (store == null) pendingEffects += effect
                    else store.save(effect.itemId, effect.position)
                }
                is PlaybackCoreEffect.ClearResumePosition -> {
                    if (sharedDatabase != null) return@forEach
                    val store = resumePositions
                    if (store == null) pendingEffects += effect
                    else store.clear(effect.itemId)
                }
                is PlaybackCoreEffect.AccumulatorDiagnostic -> Unit
            }
        }
    }

    private suspend fun deliverNetworkEvent(queued: ApplePlaybackDeliveryEvent) {
        // A queued connected event belongs to the composition that captured it. Reconfiguration
        // must not send an old now-playing through a later account or reconnect; submitted plays
        // remain durable and the new worker drains them independently.
        val activeDelivery = delivery ?: return
        if (!lastNetworkAvailable || activeDelivery !== queued.delivery) return
        when (val event = queued.event) {
            is RecordedPlaybackEvent.NowPlaying -> nowPlayingSend.withLock {
                if (activeDelivery.validateServerIdentity() != null || delivery !== activeDelivery) return
                when (activeDelivery.sender?.send(ScrobbleEndpointRequest(event))) {
                    is ScrobbleSendResult.Sent -> updateDeliveryReport {
                        copy(nowPlayingSent = nowPlayingSent + 1)
                    }
                    is ScrobbleSendResult.Failed -> updateDeliveryReport {
                        copy(nowPlayingDropped = nowPlayingDropped + 1)
                    }
                    null -> Unit
                }
            }
            is RecordedPlaybackEvent.SubmittedPlay -> {
                activeDelivery.retry?.drainNow()
            }
        }
    }

    private fun updateDeliveryReport(
        change: ApplePlaybackDeliveryCounts.() -> ApplePlaybackDeliveryCounts,
    ) {
        deliveryCounts = deliveryCounts.change()
        try {
            deliveryReportObserver?.invoke(deliveryReport())
        } catch (_: Throwable) {
            // An observer failure must not unwind the ingestion or drain that reported to it.
        }
    }
}

private data class ApplePlaybackDeliveryCounts(
    val submittedPlaysPersisted: Long = 0,
    val submittedPlaysDelivered: Long = 0,
    val submittedPlayFailedAttempts: Long = 0,
    val nowPlayingSent: Long = 0,
    val nowPlayingDropped: Long = 0,
    val submittedPlaysRefusedDropped: Long = 0,
) {
    fun toDto(pending: Long): ApplePlaybackDeliveryReportDto = ApplePlaybackDeliveryReportDto(
        submittedPlaysPersisted = submittedPlaysPersisted,
        submittedPlaysDelivered = submittedPlaysDelivered,
        submittedPlaysPending = pending,
        submittedPlayFailedAttempts = submittedPlayFailedAttempts,
        nowPlayingSent = nowPlayingSent,
        nowPlayingDropped = nowPlayingDropped,
        submittedPlaysRefusedDropped = submittedPlaysRefusedDropped,
    )
}

private data class ApplePlaybackQueueComposition(
    val databaseStore: DulcetDatabaseStore?,
    val database: com.legitimateapps.dulcet.database.DulcetDatabase?,
    val controller: PlaybackQueueController,
    val resumePositions: ResumePositionStore?,
    val availability: ApplePlaybackAvailability? = null,
)

private data class ApplePlaybackDeliveryEvent(
    val delivery: ApplePlaybackDeliveryComposition,
    val event: RecordedPlaybackEvent,
)

private data class ApplePlaybackDeliveryComposition(
    val sender: ScrobbleEndpointSender?,
    val outbox: PersistentScrobbleOutbox,
    val worker: ScrobbleOutboxDeliveryWorker?,
    val retry: ScrobbleOutboxRetryLoop?,
    val validateServerIdentity: suspend () -> DomainError? = { null },
    val serverId: ServerId? = null,
)

private data class ApplePlaybackQueueCompositionResult(
    val composition: ApplePlaybackQueueComposition?,
    val errorKind: String?,
)

private fun openApplePlaybackQueue(
    databaseName: String,
    downloadRootPath: String? = null,
): ApplePlaybackQueueCompositionResult = try {
    require(databaseName.isNotBlank())
    val databaseStore = DulcetDriverFactory(databaseName = databaseName).openDulcetDatabase()
    val database = databaseStore.database
    val resumePositions = PersistentResumePositionStore(database)
    val availability = ApplePlaybackAvailability()
    // Offline, the queue plays only what OnDeviceMedia says is playable here, from memory.
    val onDevice = OnDeviceMediaIndex(database, downloadRootPath, FileSystem.SYSTEM)
    availability.onDevice = onDevice
    ApplePlaybackQueueCompositionResult(
        composition = ApplePlaybackQueueComposition(
            databaseStore = databaseStore,
            database = database,
            controller = PlaybackQueueController(
                queues = PersistentQueueStore(database),
                canPlayItem = { item ->
                    availability.online || onDevice.isPlayableHere(item.providerInstanceId, item.rawId)
                },
                resumePositions = resumePositions,
                identities = PlaybackIdentitySource { prefix ->
                    "$prefix:${NSUUID().UUIDString}"
                },
                deviceSongs = CachedDeviceAutoplaySource(database),
            ),
            resumePositions = resumePositions,
            availability = availability,
        ),
        errorKind = null,
    )
} catch (_: IllegalArgumentException) {
    ApplePlaybackQueueCompositionResult(null, "input")
} catch (_: Throwable) {
    ApplePlaybackQueueCompositionResult(null, "persistence")
}

private object ApplePlaybackWallClock : OutboxWallClock {
    @OptIn(ExperimentalForeignApi::class)
    override fun nowEpochMilliseconds(): Long =
        time(null) * 1_000L
}

private fun String.toQueueSourceKind(): QueueSourceKind = when (this) {
    "library" -> QueueSourceKind.Library
    "album" -> QueueSourceKind.Album
    "playlist" -> QueueSourceKind.Playlist
    "search" -> QueueSourceKind.Search
    "artist" -> QueueSourceKind.Artist
    else -> throw IllegalArgumentException("Unknown queue source kind")
}

private fun Long.nonNegativeMilliseconds() = also { require(it >= 0) }.milliseconds

private fun Long.nonNegativeNanoseconds() = also { require(it >= 0) }.nanoseconds

private fun String.toPlaybackSeekability(): PlaybackSeekability = when (this) {
    "seekable" -> PlaybackSeekability.Seekable
    "notSeekable" -> PlaybackSeekability.NotSeekable
    "unknown" -> PlaybackSeekability.Unknown
    else -> throw IllegalArgumentException("Unknown playback seekability")
}

private fun String.toPlaybackSkipReason(): PlaybackSkipReason = when (this) {
    "user" -> PlaybackSkipReason.User
    "autoAdvance" -> PlaybackSkipReason.AutoAdvance
    "queueReplacement" -> PlaybackSkipReason.QueueReplacement
    else -> throw IllegalArgumentException("Unknown playback skip reason")
}

private fun String.toPlaybackRouteKind(): PlaybackRouteKind = when (this) {
    "builtIn" -> PlaybackRouteKind.BuiltIn
    "wired" -> PlaybackRouteKind.Wired
    "bluetooth" -> PlaybackRouteKind.Bluetooth
    "hdmi" -> PlaybackRouteKind.Hdmi
    "remote" -> PlaybackRouteKind.Remote
    "unknown" -> PlaybackRouteKind.Unknown
    else -> throw IllegalArgumentException("Unknown playback route")
}

private fun String.toPlaybackEngineTeardownReason(): PlaybackEngineTeardownReason = when (this) {
    "backgroundLimit" -> PlaybackEngineTeardownReason.BackgroundLimit
    "lifecycle" -> PlaybackEngineTeardownReason.Lifecycle
    "systemReclaimed" -> PlaybackEngineTeardownReason.SystemReclaimed
    "released" -> PlaybackEngineTeardownReason.Released
    "unknown" -> PlaybackEngineTeardownReason.Unknown
    else -> throw IllegalArgumentException("Unknown engine teardown reason")
}

private fun String.toPlaybackSourceRefreshReason(): PlaybackSourceRefreshReason = when (this) {
    "unauthorized" -> PlaybackSourceRefreshReason.Unauthorized
    "expired" -> PlaybackSourceRefreshReason.Expired
    "validationFailed" -> PlaybackSourceRefreshReason.ValidationFailed
    else -> throw IllegalArgumentException("Unknown source refresh reason")
}

private fun String.toPlaybackObservationStatus(): PlaybackObservationStatus = when (this) {
    "preparing" -> PlaybackObservationStatus.Preparing
    "ready" -> PlaybackObservationStatus.Ready
    "progressing" -> PlaybackObservationStatus.Progressing
    "buffering" -> PlaybackObservationStatus.Buffering
    "paused" -> PlaybackObservationStatus.Paused
    "stopped" -> PlaybackObservationStatus.Stopped
    "failed" -> PlaybackObservationStatus.Failed
    else -> throw IllegalArgumentException("Unknown observation status")
}

/**
 * The shell's failure name back to a DomainError. Everything §12.12 classifies on survives:
 * `undecodable` is the engine failing to decode THIS item's media (AVFoundation's decode and
 * format errors), so it is the item's own -- [DomainError.Playback.NoPlayableSource]. `engine` is
 * the engine itself failing (the audio session would not activate), which is not the item's.
 */
internal fun String.toClosedPlaybackDomainError(): DomainError {
    when (this) {
        "authentication" -> return DomainError.Auth.InvalidCredentials
        "forbidden" -> return DomainError.Auth.Forbidden
        "serverBusy" -> return DomainError.Server.Busy(null)
        "protocolViolation" -> return DomainError.Protocol.MalformedEnvelope
        "sourceUnavailable", "unsupportedPlan", "undecodable" ->
            return DomainError.Playback.NoPlayableSource
        UNEXPECTED_BINARY_KIND -> return DomainError.Protocol.UnexpectedBinary
        "transport", "tlsUntrusted", "engine" -> return DomainError.Transport.Unreachable
    }
    val parts = split(':')
    return when (parts.first()) {
        SERVER_KNOWN_KIND -> DomainError.Server.Known(parts.singleCode())
        SERVER_UNKNOWN_KIND -> DomainError.Server.Unknown(parts.singleCode())
        UNEXPECTED_CONTENT_TYPE_KIND -> {
            require(parts.size == 3) { "Unknown playback failure" }
            DomainError.Protocol.UnexpectedContentType(
                ObservedPlaybackContentType.entries.named(parts[1]),
                AudioContainer.entries.named(parts[2]),
            )
        }
        CAPABILITY_UNSUPPORTED_KIND -> {
            require(parts.size == 2) { "Unknown playback failure" }
            DomainError.CapabilityUnsupported(CapabilityFeature.entries.named(parts[1]))
        }
        else -> throw IllegalArgumentException("Unknown playback failure")
    }
}

/**
 * The entry with this name. An unknown one is a malformed report from the shell -- an input error
 * like every other, never the `NoSuchElementException` that `single` throws, which the closed
 * boundary would report as a persistence failure.
 */
private fun <T : Enum<T>> List<T>.named(name: String): T =
    requireNotNull(singleOrNull { it.name == name }) { "Unknown playback failure" }

private fun List<String>.singleCode(): Int {
    require(size == 2) { "Unknown playback failure" }
    return requireNotNull(this[1].toIntOrNull()) { "Unknown playback failure" }
}

private class EntryDtos(
    val of: List<PlaybackQueueEntrySnapshot>,
    val dtos: List<ApplePlaybackQueueEntryDto>,
    val revision: Long,
)

private fun PlaybackQueueEntrySnapshot.toAppleDto() = ApplePlaybackQueueEntryDto(
    queueEntryId = queueEntryId.value,
    providerInstanceId = itemId.providerInstanceId,
    rawId = itemId.rawId,
    sourceDisplayName = sourceDisplayName,
    sourceKind = sourceKind.storageValue,
    sourceRawId = sourceRawId,
    isAutoplay = isAutoplay,
)

private fun PlaybackQueueTransition.toAppleDto(entries: EntryDtos) = ApplePlaybackQueueTransitionDto(
    snapshot = snapshot.toAppleDto(entries),
    startDirective = startDirective?.toAppleDto(),
    errorKind = null,
    preloadDirective = preloadDirective?.toAppleDto(),
    discardedPreloadAttemptId = discardedPreloadAttemptId?.value,
    takeOverAttemptId = takeOverAttemptId?.value,
    skippedAfterFailureQueueEntryId = skippedAfterFailure?.value,
    stopPointReached = stopPointReached,
)

private fun PlaybackQueueStartDirective.toAppleDto() = ApplePlaybackStartDirectiveDto(
    queueEntryId = queueEntryId.value,
    playbackSessionId = playbackSessionId.value,
    attemptId = attemptId.value,
    providerInstanceId = itemId.providerInstanceId,
    rawId = itemId.rawId,
    durationMilliseconds = duration?.inWholeMilliseconds ?: -1,
    resumePositionMilliseconds = resumePosition?.inWholeMilliseconds ?: -1,
    shouldAutoPlay = shouldAutoPlay,
)

private fun PlaybackQueueSnapshot.toAppleDto(entries: EntryDtos) = ApplePlaybackQueueSnapshotDto(
    entries = entries.dtos,
    currentIndex = currentIndex ?: -1,
    repeatMode = repeatMode.storageValue,
    shuffleEnabled = shuffleState == QueueShuffleState.Enabled,
    currentSession = currentSession?.let { session ->
        ApplePlaybackCoreSessionDto(
            queueEntryId = session.queueEntryId.value,
            playbackSessionId = session.playbackSessionId.value,
            attemptId = session.currentAttempt.attemptId.value,
            providerInstanceId = session.itemId.providerInstanceId,
            rawId = session.itemId.rawId,
            phase = session.currentAttempt.phase.name,
            positionMilliseconds = session.currentAttempt.position?.inWholeMilliseconds ?: -1,
            durationMilliseconds = session.currentAttempt.duration?.inWholeMilliseconds ?: -1,
            seekability = session.currentAttempt.seekability.name,
            rate = session.currentAttempt.rate,
            failure = when (session.failureOf(session.currentAttempt.attemptId)) {
                is PlaybackTerminalOutcome.FailedBeforeStart -> "beforeStart"
                is PlaybackTerminalOutcome.FailedAfterPartial -> "afterPartial"
                else -> null
            },
        )
    },
    canSkipPastCurrent = canSkipPastCurrent,
    autoplayEnabled = autoplayEnabled,
    autoplayActive = autoplayActive,
    awaitingAutoplay = awaitingAutoplay,
    stopPoint = when (stopPoint) {
        null -> null
        PlaybackStopPoint.EndOfCurrentEntry -> "endOfTrack"
        PlaybackStopPoint.EndOfQueue -> "endOfQueue"
    },
    crossfadeIntoNextMilliseconds = crossfadeIntoNext.inWholeMilliseconds,
    station = station?.toAppleDto(),
    entriesRevision = entries.revision,
)

private class ApplePlaybackAvailability(var online: Boolean = true) {
    var onDevice: OnDeviceMediaIndex? = null
}
