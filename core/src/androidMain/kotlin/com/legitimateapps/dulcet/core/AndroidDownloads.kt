package com.legitimateapps.dulcet.core

import android.content.Context
import android.os.StatFs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.CoroutineContext

/** What a person sees of one download. `Stale` still plays; the server's copy changed since. */
public enum class AndroidDownloadState { Queued, Downloading, Interrupted, Downloaded, Stale }

/**
 * One track's download as the shells draw it. [bytesWritten] and [totalBytes] describe the transfer
 * under way ([totalBytes] null when the server named no exact length). [needsAttention] is a download
 * the policy will not retry by itself — the server refused the account — so the person is told
 * rather than shown a download that never moves.
 */
public data class AndroidDownloadStatus(
    val rawId: String,
    val state: AndroidDownloadState,
    val bytesWritten: Long = 0,
    val totalBytes: Long? = null,
    val retryNotBeforeWallClock: Long? = null,
    val needsAttention: Boolean = false,
    val cached: Boolean = false,
) {
    val playsOffline: Boolean get() = state == AndroidDownloadState.Downloaded || state == AndroidDownloadState.Stale
}

/** A track to download: its opaque id and the container the server said it is stored in. */
public data class AndroidDownloadItem(
    val rawId: String,
    val sourceContainer: AudioContainer,
    val durationMilliseconds: Long?,
)

/**
 * The platform executor's task registry (spec §14.5): WorkManager in the app, whose tag for each task
 * is the row's `downloadId`, so a relaunched process maps a task back to its row. The core decides
 * what runs and when; this only starts, cancels and enumerates tasks.
 */
public interface AndroidDownloadTasks {
    /** The downloadIds of every task the platform still holds unfinished, from any earlier process. */
    public suspend fun outstanding(): List<String>

    /** Starts the task for [downloadId]; the task calls [AndroidDownloadController.runTask]. */
    public fun start(downloadId: String)

    public fun cancel(downloadId: String)

    /** Asks for a scheduling pass ([AndroidDownloadController.scheduleNext]) no earlier than [wallClockMilliseconds]. */
    public fun wakeAt(wallClockMilliseconds: Long)
}

/** How one executor task ended. The row, not this value, is the durable record. */
public enum class AndroidDownloadRunOutcome {
    /** Validated and atomically promoted, or found already promoted. */
    Downloaded,

    /** Refused or failed; the policy recorded its retry boundary. */
    WillRetry,

    /** Not a download this task may run: removed, finished, or never started. */
    NotRunnable,
}

/**
 * The Android executor over the core's download policy (spec §14.5), for one account.
 *
 * The core owns every decision — identity, order, disk budget, retry and backoff, validation and
 * atomic promotion — through [DownloadPolicyEngine] and the `download` table. This class owns only
 * what is Android's: the HTTP transfer into the row's temporary file, the WorkManager tasks (through
 * [AndroidDownloadTasks]) and the process's view of progress. Its guarantees:
 *
 * - **Relaunch reconciliation runs first.** Nothing touches the subsystem until the platform's
 *   outstanding tasks have been matched to rows ([awaitReconciled]); tasks with no row are cancelled.
 * - **A file is written only after its row, and only under the name the row gives it**
 *   (`<downloadId>.partial` in the temporary directory, the row's `file_relative_path` once
 *   promoted), which is what the launch sweep of spec §14.7 requires.
 * - **Nothing is promoted unvalidated.** The temporary file passes the §12.4 validator — envelope
 *   detection first, then the container signature, from a bounded prefix — and its on-disk length
 *   must match an exact server length before the atomic rename. A server error envelope delivered
 *   with HTTP 200 is rejected there. No file is ever read whole.
 * - **Every download is the original file**: legacy `stream` with `format=raw`, which a transcoding
 *   the server has configured for this player cannot override.
 * - **A stopped transfer resumes.** The executor's work may be stopped at any point — WorkManager
 *   stops ordinary work after about ten minutes — and runs again; the next run asks for the rest of
 *   the file with a `Range` request from the temporary file's length, and appends only when the
 *   server answers with exactly that range of a file of the length it first declared. Any other
 *   answer restarts from byte zero, so a changed file is never stitched onto an old prefix.
 * - **One transfer at a time**, so a download never competes with playback for more than one
 *   connection.
 *
 * Every public call is safe from any thread; database work is confined to one thread.
 */
@OptIn(ExperimentalCoroutinesApi::class)
public class AndroidDownloadController internal constructor(
    @Volatile private var account: PlaybackEndpointAccount,
    openStore: () -> DulcetDatabaseStore,
    private val downloadRoot: File,
    private val tasks: AndroidDownloadTasks,
    private val wall: () -> Long,
    /** Bytes the downloads may occupy in all, completed ones included (spec §14.6). */
    private val diskBudgetBytes: (usedBytes: Long) -> Long,
    /** Opens the transfer for a resolved plan; production signs and sends it over HTTP. */
    private val openTransfer: ((RemotePlaybackWirePlan) -> AndroidPlaybackResource)?,
    /** Told the raw ids whose downloaded state changed, so library screens republish their badges. */
    private val onDownloadedChanged: (Set<String>) -> Unit,
    /** The file system the download directory lives on; a test substitutes one that faults. */
    fileSystem: okio.FileSystem = okio.FileSystem.SYSTEM,
    private var artworkRoot: File? = null,
    /** Production tasks authenticate the saved server lineage before sending any stored song ID. */
    private val validateIdentityBeforeTransfer: Boolean = false,
    /** Keeps a downloaded song's cover on this device while the server can still be asked for it. */
    private val keepCover: (suspend (PlaybackEndpointAccount, String) -> Unit)? = null,
) : AutoCloseable {
    init { require(MediaBindingIdentity.isValidAccount(account)) { "Invalid media binding" } }

    public constructor(context: Context, account: PlaybackEndpointAccount, tasks: AndroidDownloadTasks) : this(
        account = account,
        openStore = { DulcetDriverFactory(context.applicationContext).openDulcetDatabase() },
        downloadRoot = AndroidAccountData.downloadRootFor(context.applicationContext),
        tasks = tasks,
        wall = System::currentTimeMillis,
        diskBudgetBytes = { used -> productionDiskBudget(AndroidAccountData.downloadRootFor(context.applicationContext), used) },
        openTransfer = null,
        onDownloadedChanged = { rawIds -> AndroidLibraryReader.notifyDownloadsChanged(rawIds) },
        artworkRoot = AndroidAccountData.artworkRootFor(context.applicationContext, account.providerInstanceId),
        validateIdentityBeforeTransfer = true,
        keepCover = { account, key -> AndroidArtworkRepository(context.applicationContext, account).load(key, PINNED_COVER_PIXELS) },
    )

    public val providerInstanceId: String get() = account.providerInstanceId

    @Volatile private var acceptedMediaAccounts = listOf(account)

    /** Queue eligibility calls this for every candidate: no database or file work here. */
    public fun matchesAccount(expected: PlaybackEndpointAccount): Boolean =
        !closed && acceptedMediaAccounts.any { MediaBindingIdentity.sameAccount(it, expected) }

    /** Database executor only; learn an authenticated alias at an explicit ownership boundary. */
    private fun acceptMediaAccount(expected: PlaybackEndpointAccount): Boolean {
        if (closed || !engine.isMediaBindingCurrent() ||
            !engine.isSameMediaBinding(account, expected)) return false
        rememberMediaAccount(expected)
        return true
    }

    private fun rememberMediaAccount(expected: PlaybackEndpointAccount) {
        if (acceptedMediaAccounts.none { MediaBindingIdentity.sameAccount(it, expected) }) {
            acceptedMediaAccounts = acceptedMediaAccounts + expected
        }
    }

    /** Same media namespace: keep leases/tasks and use refreshed credentials for future requests. */
    public fun refreshAccount(expected: PlaybackEndpointAccount): Boolean {
        if (!MediaBindingIdentity.isValidAccount(expected) ||
            !runBlocking(database) { acceptMediaAccount(expected) }) return false
        AndroidPlaybackController.prepareForMediaBinding(expected)
        return runBlocking(database) {
            if (!acceptMediaAccount(expected)) return@runBlocking false
            if (account == expected) return@runBlocking true
            wire?.let { old -> retiredNetworkClients += old::close }
            requests?.let { old -> retiredNetworkClients += old::close }
            account = expected
            wire = PlaybackWireClient(expected)
            requests = AuthenticatedEndpointClient(AuthenticatedEndpointCredentials(
                expected.normalizedBaseUrl, expected.username, expected.password, expected.allowLocalHttp), "download.android")
            true
        }
    }

    /** True once [close] has run; a closed controller runs and schedules nothing. */
    public val isClosed: Boolean get() = closed

    // Controllers can overlap during an account rebind. Epoch acquisition, old callbacks and
    // eviction all use the same executor, not independent per-controller serial queues.
    private val database = databaseDispatcher
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val store: DulcetDatabaseStore = openStore()
    private val engine = DownloadPolicyEngine(
        store.database,
        DownloadFileStore(downloadRoot.path, fileSystem),
    )
    private val mediaBinding = run {
        // Release on Main before entering the database executor: lease release reenters it.
        AndroidPlaybackController.prepareForMediaBinding(account)
        runBlocking(database) {
            // Retire a different binding before acquiring its epoch, including direct constructors.
            instances.filter { it.providerInstanceId == account.providerInstanceId &&
                it.downloadRoot.absolutePath == downloadRoot.absolutePath }.forEach { previous ->
                if (previous.acceptMediaAccount(account)) rememberMediaAccount(previous.account)
                else previous.close()
            }
            engine.bindMedia(DownloadMediaBinding(account.providerInstanceId, account.normalizedBaseUrl, account.username))
        }
    }
    private val offline = OfflineLibraryPolicy(store.database, engine)
    private val mutableOfflineSettings = MutableStateFlow(OfflineLibrarySettings(false, 1024L * 1024 * 1024))
    private val mutableOfflineStats = MutableStateFlow(OfflineLibraryStats(0, 0, 0, 0))
    public val offlineSettings: StateFlow<OfflineLibrarySettings> = mutableOfflineSettings
    public val offlineStats: StateFlow<OfflineLibraryStats> = mutableOfflineStats
    @Volatile private var protectedRawIds = emptySet<String>()
    /** Database-thread confined; each resolving/current/preloaded attempt owns one entry. */
    private val localLeases = mutableMapOf<String, DownloadIdentity>()
    private var policyReady = false
    private val retiredNetworkClients = java.util.concurrent.ConcurrentLinkedQueue<() -> Unit>()
    private val expansionRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var wire: PlaybackWireClient? = PlaybackWireClient(account)
    @Volatile private var requests: AuthenticatedEndpointClient? = AuthenticatedEndpointClient(
        AuthenticatedEndpointCredentials(account.normalizedBaseUrl, account.username, account.password, account.allowLocalHttp),
        "download.android",
    )
    /** The account's seen-cache namespace (spec §16.13), bound on first use; database thread only. */
    private var boundCache: BoundSeenCache? = null
    private val reconciled = CompletableDeferred<Boolean>()
    private val progress = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Long?>>()
    private val mutableStatuses = MutableStateFlow<Map<String, AndroidDownloadStatus>>(emptyMap())
    @Volatile private var closed = false
    private val publicationLock = Any()
    private val runningTasks = MutableStateFlow(0)
    /**
     * Held from a scheduling decision until its task is started, so a scheduling pass never returns
     * while another's start is still in flight. Without it, the pass that relaunch reconciliation
     * launches could mark a new row started while [download]'s own pass found it already running and
     * returned: [download] would return with its task not yet started (OBSERVED on a CI host).
     */
    private val scheduling = Mutex()

    /** Every download of the account, by raw id, with the transfer under way's progress. */
    public val statuses: StateFlow<Map<String, AndroidDownloadStatus>> = mutableStatuses

    @Volatile private var playableRawIds: Set<String> = emptySet()

    /** Availability only: queue scans never open files or refresh streaming-cache LRU. */
    public fun isLocallyPlayable(rawId: String): Boolean = !closed && rawId in playableRawIds

    init {
        // Project only the new binding's My Library. Waiting until the first metadata lookup
        // would let startup automation consume the previous endpoint/user's seen membership.
        // A removal queued behind the bind above leaves this controller stillborn, not a thrown constructor:
        // its reconciliation fails quietly and it runs and schedules nothing.
        runBlocking(database) { if (engine.isMediaBindingCurrent()) cache() }
        instances += this
        mediaBinding.purgedDownloadIds.forEach { tasks.cancel(it.value) }
        scope.launch {
            val outcome = try {
                val outstanding = tasks.outstanding()
                val result = withContext(database) {
                    engine.reconcile(
                        outstanding.filter(String::isNotBlank).distinct().map { OutstandingDownloadTask(DownloadId(it)) },
                        // The binding epoch already isolates endpoint/username changes; password
                        // refreshes retain that namespace and its live controller/leases.
                        mapOf(account.providerInstanceId to CREDENTIAL_GENERATION),
                        // A row of this account holding Range resume data — the exact length its
                        // first response declared — has a partial file the next run continues with
                        // a Range request. The worker that recorded its end has finished, so no
                        // task owns the file at relaunch; the run's own rules decide whether the
                        // file is still usable (a mismatched answer restarts from zero).
                        resumesTemporaryFile = { row ->
                            row.identity.serverId == account.providerInstanceId &&
                                row.platformResumeData?.let(::decodeRangeResume) != null
                        },
                    ).also { policyReady = true; refreshProtection() }
                }
                result.taskIdsToCancel.forEach { tasks.cancel(it.value) }
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            reconciled.complete(outcome)
            if (outcome) {
                reconcileMyLibrary()
                publish()
                scheduleNext()
            }
        }
    }

    /** Returns once nothing launched on this controller's scope is left, so a failure has been reported. */
    internal suspend fun awaitBackgroundWorkForTest() {
        val job = checkNotNull(scope.coroutineContext[kotlinx.coroutines.Job])
        while (true) (job.children.firstOrNull() ?: return).join()
    }

    /** The temporary file a task writes, for tests that observe a transfer part-way. */
    internal suspend fun temporaryPathForTest(downloadId: String): String =
        withContext(database) { engine.temporaryFilePath(DownloadId(downloadId)) }

    /** True once relaunch reconciliation has run; false when the subsystem could not be opened. */
    public suspend fun awaitReconciled(): Boolean = reconciled.await()

    /**
     * Downloads [items], each the original file (spec §14.5 identity `(server, raw id, original)`).
     * A track already downloaded or under way is left as it is. Each row is written, and its track's
     * metadata pinned against seen-cache eviction (§16.13), before any file exists: the pin's track
     * row exists from then on, as an identity alone until its metadata is read. A track the library
     * never read — asked for by its id alone — has its metadata read with `getSong` when its task
     * runs, before the transfer, to keep metadata for offline display. It returns once
     * scheduling has settled: the next download's task is started, or a wake is requested, whichever
     * scheduling pass made that decision.
     */
    public suspend fun download(items: List<AndroidDownloadItem>) {
        if (items.isEmpty() || !awaitReconciled()) return
        whileBound {
            for (item in items) {
                val identity = identity(item.rawId)
                val existing = engine.record(identity)
                store.database.transaction {
                    engine.enqueue(DownloadRequest(
                        identity = identity,
                        expectedContainer = item.sourceContainer,
                        declaredContentLength = null,
                        serverSnapshot = DownloadServerSnapshot(item.durationMilliseconds?.takeIf { it >= 0 }, null),
                        credentialGeneration = CREDENTIAL_GENERATION,
                        wallClockMilliseconds = wall(),
                    ))
                    // A pin never points at nothing: an identity-only track row comes with it.
                    cache().pin(CacheItemKind.Track, item.rawId, CachePinReason.Download)
                }
                // An interrupted row asked for again is retried now, not at its backoff boundary.
                if (existing?.state == DownloadState.Interrupted) {
                    store.database.downloadsQueries.resetDownloadRetry(wall(), identity.serverId, identity.rawId, identity.transcodeProfile)
                    store.database.downloadsQueries.markDownloadQueued(existing.downloadId.value)
                }
            }
        } ?: return
        publish()
        scheduleNext()
    }

    /**
     * Removes the downloads of [rawIds] at the person's request: the platform task is cancelled, the
     * files deleted, then the rows (spec §14.6), and the tracks' download pins released.
     */
    public suspend fun remove(rawIds: Collection<String>) {
        if (rawIds.isEmpty() || !awaitReconciled()) return
        val removed = whileBound {
            rawIds.mapNotNull { rawId ->
                engine.releaseExplicitDownload(identity(rawId))
            }
        } ?: return
        removed.forEach { row ->
            tasks.cancel(row.downloadId.value)
            progress.remove(row.identity.rawId)
        }
        publish()
        if (removed.isNotEmpty()) onDownloadedChanged(removed.mapTo(mutableSetOf()) { it.identity.rawId })
        scheduleNext()
    }

    /**
     * Starts the next queued download if none is running and the disk budget and retry boundaries
     * allow (spec §14.5, §14.6); otherwise asks to be woken at the earliest retry boundary.
     */
    public suspend fun scheduleNext() {
        if (closed || !awaitReconciled()) return
        scheduling.withLock { scheduleNextLocked() }
    }

    private suspend fun scheduleNextLocked() {
        if (closed || AndroidServerIdentity.isRejected(account.providerInstanceId)) return
        val decision = whileBound {
            val rows = engine.records(account.providerInstanceId)
            if (rows.any { it.state == DownloadState.Downloading }) return@whileBound null
            val used = rows.filter { it.state == DownloadState.Complete || it.state == DownloadState.Stale }
                .sumOf(DownloadRecord::fileSizeBytes)
            val now = wall()
            when (val scheduled = engine.schedule(DownloadSchedulingContext(
                serverId = account.providerInstanceId,
                wallClockMilliseconds = now,
                diskBudgetBytes = diskBudgetBytes(used).coerceAtLeast(0),
                unknownLengthReservationBytes = UNKNOWN_LENGTH_RESERVATION_BYTES,
                activeTranscodes = ActiveTranscodeCounts(),
            ))) {
                is DownloadScheduleResult.Start -> Schedule.Start(scheduled.platformTaskIdentifier)
                else -> engine.nextRetryNotBefore(account.providerInstanceId)?.let(Schedule::Wake)
            }
        }
        when (decision) {
            is Schedule.Start -> { tasks.start(decision.downloadId); publish() }
            is Schedule.Wake -> tasks.wakeAt(decision.wallClockMilliseconds)
            null -> Unit
        }
    }

    /**
     * The executor's body for one task: transfers the row's file into its temporary path, then asks
     * the core to validate and promote it. A cancellation (the task was stopped or the download
     * removed) leaves the row and its partial file as they are — WorkManager runs a stopped task
     * again, which resumes from the file's length, and a removed one has no row. Every other failure,
     * an [Error] included, is recorded with the core, which sets the retry boundary: nothing thrown
     * may leave a row `Downloading` with no task behind it. A transport failure keeps the partial
     * file for the retry to resume; any other failure discards it.
     */
    public suspend fun runTask(downloadId: String): AndroidDownloadRunOutcome {
        runningTasks.update { it + 1 }
        try {
            // The same DownloadId can be re-delivered by the OS while an older controller is
            // closing. A bounded process-wide stripe keeps one writer across both controllers.
            return AndroidDownloadWriters.forId(downloadId).withLock { runTaskCounted(downloadId) }
        } finally {
            runningTasks.update { it - 1 }
        }
    }

    /**
     * Waits until no [runTask] is running, at most [timeoutMilliseconds]; true when none is. After
     * [close] a running transfer stops at its next read, so a sign-out that deletes the account's
     * files waits here first and no transfer writes into a directory being deleted.
     */
    public suspend fun awaitTasksStopped(timeoutMilliseconds: Long): Boolean =
        withTimeoutOrNull(timeoutMilliseconds) { runningTasks.first { it == 0 } } != null

    private suspend fun runTaskCounted(downloadId: String): AndroidDownloadRunOutcome {
        if (closed || AndroidServerIdentity.isRejected(account.providerInstanceId) || !awaitReconciled()) return AndroidDownloadRunOutcome.NotRunnable
        val id = DownloadId(downloadId)
        val row = whileBound { engine.record(id) }
            ?.takeIf { it.state == DownloadState.Downloading && it.identity.serverId == account.providerInstanceId }
            ?: return AndroidDownloadRunOutcome.NotRunnable
        if (validateIdentityBeforeTransfer) {
            val identityError = AndroidServerIdentity.validate(account.providerInstanceId) {
                ServerIdentityGate(store.database, account.providerInstanceId, AccountConnectionRequest(
                    account.normalizedBaseUrl, account.username, account.password, account.allowLocalHttp)).validate()
            }
            if (identityError != null) {
                if (identityError == DomainError.Protocol.ServerIdentityChanged) return AndroidDownloadRunOutcome.NotRunnable
                if (identityError == DomainError.Transport.Cancelled) {
                    // A reader or outbox probe may supersede this task's proof. Let that probe
                    // finish before choosing between a sticky replacement hold and normal retry.
                    AndroidServerIdentity.awaitValidation(account.providerInstanceId)
                }
                // A transient or superseded probe follows the existing retry policy, without
                // discarding partial bytes or leaving a completed worker's row Downloading.
                val retryRecorded = whileBound {
                    if (AndroidServerIdentity.isRejected(account.providerInstanceId)) false
                    else engine.recordFailure(id, identityError, wall()) != null
                }
                if (retryRecorded != true) return AndroidDownloadRunOutcome.NotRunnable
                publish()
                return AndroidDownloadRunOutcome.WillRetry
            }
        }
        val authorization = AndroidServerIdentity.authorizationEpoch(account.providerInstanceId)
        ensureServerNotRejected(authorization)
        val temporary = File(whileBound { engine.temporaryFilePath(id) } ?: return AndroidDownloadRunOutcome.NotRunnable)
        // Best effort and outside the transfer's failure handling: no lookup outcome fails the run or
        // reaches the catch below, which deletes a partial file the failure does not keep.
        ensureTrackMetadata(row.identity.rawId, authorization)
        val outcome = try {
            val transferred = transfer(row, temporary, authorization)
            withContext(database) {
                if (closed || authorization == null || authorization != AndroidServerIdentity.authorizationEpoch(account.providerInstanceId) || !engine.isMediaBindingCurrent())
                    return@withContext AndroidDownloadRunOutcome.NotRunnable
                transferred.authorizePromotion()
                when (val promoted = engine.promote(id, transferred.metadata)) {
                    is DownloadPromotionResult.Promoted, is DownloadPromotionResult.AlreadyPromoted -> AndroidDownloadRunOutcome.Downloaded
                    is DownloadPromotionResult.Rejected -> {
                        // A rejected body is never kept: it is not the file, and a retry starts over.
                        temporary.delete()
                        engine.recordFailure(id, promoted.error, wall())
                        AndroidDownloadRunOutcome.WillRetry
                    }
                    DownloadPromotionResult.MissingTemporaryFile -> {
                        engine.recordFailure(id, DomainError.Transport.Unreachable, wall())
                        AndroidDownloadRunOutcome.WillRetry
                    }
                    // Removed while it transferred: the bytes belong to no row.
                    DownloadPromotionResult.UnknownDownload -> { temporary.delete(); AndroidDownloadRunOutcome.NotRunnable }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            // A response/read fence can observe close before the transfer's next explicit check.
            // Closing still cancels the task rather than completing it as an ordinary hold.
            if (closed) throw CancellationException("download controller closed")
            val error = (failure as? AndroidDownloadTransferFailure)?.error
                ?: (failure as? AndroidPlaybackIOException)?.error
                ?: DomainError.Transport.Unreachable
            // The recording must happen even when the task's own job is being torn down around it.
            withContext(database + NonCancellable) {
                if (closed || authorization == null || authorization != AndroidServerIdentity.authorizationEpoch(account.providerInstanceId) || !engine.isMediaBindingCurrent())
                    return@withContext AndroidDownloadRunOutcome.NotRunnable
                if (!failure.keepsPartialFile()) temporary.delete()
                if (engine.record(id) != null) {
                    engine.recordFailure(id, error, wall())
                    AndroidDownloadRunOutcome.WillRetry
                } else {
                    AndroidDownloadRunOutcome.NotRunnable
                }
            }
        } finally {
            progress.remove(row.identity.rawId)
        }
        publish()
        if (outcome == AndroidDownloadRunOutcome.Downloaded) {
            onDownloadedChanged(setOf(row.identity.rawId))
            keepCoverOf(row.identity.rawId)
        }
        return outcome
    }

    /**
     * The local plan for [rawId]'s complete download, or null when it has none or its file is gone.
     * The file itself is validated as the player reads it ([AndroidLocalFilePlaybackResource]), so
     * this reads nothing but the row and the file's presence.
     */
    public suspend fun localPlan(rawId: String): LocalPlaybackPlan? {
        if (closed || !awaitReconciled()) return null
        return withContext(database) {
            if (closed || !engine.isMediaBindingCurrent()) return@withContext null
            (offline.offlinePlaybackPlan(account.providerInstanceId, rawId, wall()) as? OfflinePlaybackPlanResult.Available)?.plan
        }
    }

    /** Lookup and eviction protection are one serialized operation; ordinary probes do not pin. */
    public suspend fun acquireLocalPlan(rawId: String): AndroidLocalPlaybackLease? {
        if (closed || !awaitReconciled()) return null
        var acquired: AndroidLocalPlaybackLease? = null
        try {
            return withContext(database) {
                if (closed || !engine.isMediaBindingCurrent()) return@withContext null
                val plan = (offline.offlinePlaybackPlan(account.providerInstanceId, rawId, wall()) as? OfflinePlaybackPlanResult.Available)?.plan
                    ?: return@withContext null
                val token = UUID.randomUUID().toString()
                localLeases[token] = plan.identity
                refreshProtection()
                object : AndroidLocalPlaybackLease {
                    override val plan = plan
                    private val released = java.util.concurrent.atomic.AtomicBoolean(false)
                    override fun close() {
                        if (!released.compareAndSet(false, true) || closed) return
                        runBlocking(database) { if (!closed && engine.isMediaBindingCurrent()) { localLeases.remove(token); refreshProtection() } }
                        scope.launch { reconcileMyLibrary(allowExpansion = false) }
                    }
                }.also { acquired = it }
            }
        } catch (cancelled: CancellationException) {
            // withContext can discard a successfully acquired result at its cancellation boundary.
            acquired?.close()
            throw cancelled
        }
    }

    /**
     * The metadata kept with [rawId]'s download (spec §16.13), or null when it has no download or no
     * metadata yet. Read from the device alone, so the player names a downloaded song — restored
     * after a relaunch, or played offline — with no request.
     */
    public suspend fun localTrack(rawId: String): AndroidTrack? {
        if (!awaitReconciled()) return null
        return withContext(database) {
            if (closed || !engine.isMediaBindingCurrent() || engine.records(account.providerInstanceId).none { it.identity.rawId == rawId }) return@withContext null
            val record = cache().track(rawId)?.record ?: return@withContext null
            AndroidTrack(account.providerInstanceId, rawId, record.title, record.credits.firstOrNull()?.name,
                record.albumTitle, record.durationMilliseconds, record.artworkKey, albumRawId = record.albumRawId,
                artistRawId = record.credits.firstNotNullOfOrNull { it.artistRawId })
        }
    }

    /** The raw ids whose downloads are complete and present, for the library's playability (§16.14). */
    public fun downloadedRawIds(): Set<String> =
        playableRawIds

    /** Closes every network client, keeping the durable policy and local files usable. */
    public fun closeNetworkAccess() {
        requests?.close(); requests = null
        wire?.close(); wire = null
        while (true) (retiredNetworkClients.poll() ?: break).invoke()
    }

    override fun close() {
        synchronized(publicationLock) {
            if (closed) return
            closed = true
            playableRawIds = emptySet()
            mutableStatuses.value = emptyMap()
        }
        instances -= this
        scope.cancel()
        closeNetworkAccess()
        // The store is released on the database thread, after anything already queued there.
        CoroutineScope(database).launch {
            try {
                localLeases.clear()
                refreshProtection()
            } finally {
                try { offline.close() } finally { store.close() }
            }
        }
    }

    /**
     * One database turn for the account this controller still owns, or null once it is closed or its
     * binding is gone: revocation is how a controller's life ends, not a fault. The check is atomic
     * with [block], because every revocation (a replacing [DownloadPolicyEngine.bindMedia],
     * [DownloadPolicyEngine.removeAccountData]) runs on this same serial dispatcher and [block] cannot
     * suspend. So anything [block] throws is a real failure, and it propagates.
     */
    private suspend fun <T> whileBound(block: () -> T): T? = withContext(database) {
        if (closed || !engine.isMediaBindingCurrent()) null else block()
    }

    /** Database thread only; revoked callbacks must not bind or republish the former namespace. */
    private fun cache(): BoundSeenCache {
        check(!closed && engine.isMediaBindingCurrent()) { "media binding was revoked" }
        return boundCache ?: SeenCacheStore(store, SeenCacheWallClock { wall() })
            .bind(CacheBinding(account.providerInstanceId, account.normalizedBaseUrl, account.username))
            .also { boundCache = it }
    }

    /**
     * Reads [rawId]'s own metadata with `getSong` when the seen-cache holds none (spec §16.13), and
     * writes what it learns as a song lookup, which never clears `gone`. Nothing is read for a track
     * the library already read. Best effort: the download needs only `stream`, so a refused,
     * unreadable or failed lookup leaves the identity-only row and the transfer runs as before; only
     * a cancellation leaves here.
     */
    private fun ensureServerNotRejected(authorization: Long? = AndroidServerIdentity.authorizationEpoch(account.providerInstanceId)) {
        if (authorization == null || authorization != AndroidServerIdentity.authorizationEpoch(account.providerInstanceId))
            throw CancellationException("server identity changed; local media waits for account confirmation")
    }

    /**
     * A downloaded song keeps its cover: nothing else fetches one unless a screen happened to paint it,
     * and with the server gone it could never come. Best effort, as the lookup is: the download stands
     * without it, and a later paint asks again while the server is there.
     */
    private suspend fun keepCoverOf(rawId: String) {
        val keep = keepCover ?: return
        try {
            val key = withContext(database) { cache().track(rawId)?.record?.artworkKey }?.takeIf { it.isNotBlank() } ?: return
            withTimeoutOrNull(COVER_WAIT_MILLISECONDS) { keep(account, key) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The cover is never the download.
        }
    }

    private suspend fun ensureTrackMetadata(rawId: String,
        authorization: Long? = AndroidServerIdentity.authorizationEpoch(account.providerInstanceId)) {
        try {
            ensureServerNotRejected(authorization)
            val issueSeq = withContext(database) {
                val cached = cache().track(rawId)
                if (cached?.record != null && !cached.metadataMissing) null else cache().issue()
            } ?: return
            ensureServerNotRejected(authorization)
            val response = (requests ?: return).request("getSong", mapOf("id" to rawId))
            ensureServerNotRejected(authorization)
            if (response.statusCode !in 200..299) return
            val track = parseLookupSong(response.body.decodeToString(), rawId) ?: return
            withContext(database) {
                ensureServerNotRejected(authorization)
                cache().writeEntities(CacheWriteStamp(issueSeq, wall(), null), CacheEntitySource.SongLookup, CacheEntities(tracks = listOf(track)))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The lookup is never the download: its failure leaves the placeholder.
        }
    }

    private data class Transferred(val metadata: DownloadResponseMetadata, val authorizePromotion: () -> Unit)

    private suspend fun transfer(row: DownloadRecord, temporary: File, authorization: Long?): Transferred {
        ensureServerNotRejected(authorization)
        val wireClient = wire ?: throw AndroidDownloadTransferFailure(DomainError.Transport.Cancelled)
        val plan = when (val resolved = wireClient.resolve(PlaybackResolveRequest(
            PlaybackSessionId("download-session:${UUID.randomUUID()}"),
            AttemptId("download-attempt:${UUID.randomUUID()}"),
            ProviderItemId(account.providerInstanceId, row.identity.rawId),
            row.expectedContainer,
            supportsTranscodingExtension = false,
            deviceProfile = DOWNLOAD_PROFILE,
            legacyPreference = LegacyPlaybackPreference(format = null, maxBitRateKbps = null),
        ))) {
            is PlaybackResolutionResult.Failed -> throw AndroidDownloadTransferFailure(resolved.error)
            is PlaybackResolutionResult.Resolved -> resolved.plan.asOriginalFileDownload()
        }
        val resourceAccount = account
        val resource = openTransfer?.invoke(plan)
            ?: AndroidHttpPlaybackResource(resourceAccount, plan,
                requests ?: throw AndroidDownloadTransferFailure(DomainError.Transport.Cancelled)) {
                if (!closed && !AndroidServerIdentity.isRejected(account.providerInstanceId) &&
                    AndroidMediaBindingIdentity.sameAccount(store, resourceAccount, account)) requests else null
            }
        // Enrolled accounts deliberately restart partials at zero in phase 2. A prior declared
        // length is not a cross-address validator, and the next preparation can select a new route.
        val resumable = if (ConnectionRouteRegistry.isEnrolled(account.normalizedBaseUrl, account.username)) null
        else withContext(database) {
            (engine.resumeDecision(row.downloadId, wall()) as? DownloadResumeDecision.Resume)?.data
        }?.let(::decodeRangeResume)
        return withContext(Dispatchers.IO) {
            val partial = if (temporary.exists()) temporary.length() else 0L
            val resumeAt = resumable?.takeIf { partial in 1 until it }?.let { partial }
            ensureServerNotRejected(authorization)
            var response = resource.open(resumeAt ?: 0L, -1)
            var continuing = false
            if (resumeAt != null) {
                // Only exactly the rest of a file of the first-declared length continues the prefix.
                // A 200 is the whole file again; any other range means the file is not the one the
                // prefix came from, so the prefix goes and the transfer starts over from zero.
                continuing = response.status == 206 &&
                    response.headers.contentRange?.trim() == "bytes $resumeAt-${resumable - 1}/$resumable"
                if (!continuing && response.status != 200 && (response.status == 206 || response.status == 416)) {
                    try { response.close() } catch (_: Exception) { }
                    ensureServerNotRejected(authorization)
                    response = resource.open(0L, -1)
                }
            }
            var responseClosed = false
            fun closeResponse() {
                if (!responseClosed) {
                    responseClosed = true
                    try { response.close() } catch (_: Exception) { }
                }
            }
            try {
                if (response.status !in 200..299 || (!continuing && response.status != 200)) {
                    throw AndroidDownloadTransferFailure(when (response.status) {
                        401 -> DomainError.Auth.InvalidCredentials
                        403 -> DomainError.Auth.Forbidden
                        429 -> DomainError.Server.Busy(parseRetryAfterSeconds(response.headers.retryAfter))
                        in 200..299 -> DomainError.Protocol.UnexpectedBinary
                        else -> DomainError.Server.Unknown(response.status)
                    })
                }
                val exact = if (continuing) resumable else (response.headers.contentLength as? PlaybackContentLength.Exact)?.byteCount
                if (!continuing) {
                    // The declared length is what a later run's range must match; without one there
                    // is nothing to check a continuation against, so such a transfer never resumes.
                    withContext(database) {
                        ensureServerNotRejected(authorization)
                        response.authorizeRead()
                        if (closed || !engine.isMediaBindingCurrent()) throw CancellationException("download controller closed")
                        if (exact != null && exact > 0) {
                            engine.recordResumeData(row.downloadId, encodeRangeResume(exact), wall())
                        } else {
                            engine.clearResumeData(row.downloadId)
                        }
                    }
                }
                var written = if (continuing) partial else 0L
                var reported = written
                progress[row.identity.rawId] = written to exact
                publish()
                // Opening a path is serialized with binding replacement too: an old response
                // returning late must not recreate a purged partial after the new epoch starts.
                val output = withContext(NonCancellable) { withContext(database) {
                    ensureServerNotRejected(authorization)
                    if (closed || !engine.isMediaBindingCurrent()) throw CancellationException("download controller closed")
                    response.authorizeRead()
                    temporary.parentFile?.mkdirs()
                    FileOutputStream(temporary, continuing)
                } }
                output.use {
                    try {
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            kotlinx.coroutines.currentCoroutineContext().ensureActive()
                            // A closed controller's account is being signed out: stop as a stopped task does.
                            ensureServerNotRejected(authorization)
                            if (closed) throw CancellationException("download controller closed")
                            response.authorizeRead()
                            val count = response.input.read(buffer)
                            response.authorizeRead()
                            if (count < 0) break
                            ensureServerNotRejected(authorization)
                            if (closed) throw CancellationException("download controller closed")
                            output.write(buffer, 0, count)
                            written += count
                            if (written - reported >= PROGRESS_STEP_BYTES) {
                                reported = written
                                progress[row.identity.rawId] = written to exact
                                publish()
                            }
                        }
                    } finally {
                        // The bytes reach the disk before the core may rename them into place, and
                        // before a stopped run's successor resumes from the file's length.
                        output.flush()
                        output.fd.sync()
                    }
                }
                if (exact != null && written < exact && response.routeTransportFailure != null) {
                    throw AndroidDownloadTransferFailure(DomainError.Transport.Unreachable)
                }
                Transferred(DownloadResponseMetadata(
                    response.headers.contentType,
                    if (continuing) PlaybackContentLength.Exact(requireNotNull(resumable)) else response.headers.contentLength,
                ), response.authorizeRead)
            } catch (failure: Exception) {
                // Close both the writer (.use above) and response before another preparation can
                // start on the admitted alternate. Credential/protocol/429 refusals do not cycle.
                closeResponse()
                val error = (failure as? AndroidDownloadTransferFailure)?.error
                    ?: (failure as? AndroidPlaybackIOException)?.error
                    ?: if (failure is IOException) DomainError.Transport.Unreachable else null
                if (error?.isRouteTransportFailure() == true) response.routeTransportFailure?.invoke()
                throw failure
            } finally {
                closeResponse()
            }
        }
    }

    private suspend fun publish() {
        if (closed) return
        try {
            withContext(database) {
                if (closed || !engine.isMediaBindingCurrent()) return@withContext
                val rows = engine.records(account.providerInstanceId)
                synchronized(publicationLock) {
                    if (closed || !engine.isMediaBindingCurrent()) return@synchronized
                    mutableOfflineSettings.value = offline.settings(account.providerInstanceId)
                    mutableOfflineStats.value = offline.stats(account.providerInstanceId)
                    playableRawIds = rows.filter { it.state == DownloadState.Complete || it.state == DownloadState.Stale }
                        .mapTo(mutableSetOf()) { it.identity.rawId }
                    mutableStatuses.value = rows.sortedBy { it.identity.transcodeProfile == DownloadIdentity.ORIGINAL_PROFILE }.associate { row ->
                        val transfer = progress[row.identity.rawId]
                        row.identity.rawId to AndroidDownloadStatus(
                            rawId = row.identity.rawId,
                            state = when (row.state) {
                                DownloadState.Queued -> AndroidDownloadState.Queued
                                DownloadState.Downloading -> AndroidDownloadState.Downloading
                                DownloadState.Interrupted -> AndroidDownloadState.Interrupted
                                DownloadState.Complete -> AndroidDownloadState.Downloaded
                                DownloadState.Stale -> AndroidDownloadState.Stale
                            },
                            bytesWritten = if (row.state == DownloadState.Downloading) transfer?.first ?: 0 else row.fileSizeBytes,
                            totalBytes = if (row.state == DownloadState.Downloading) transfer?.second else row.exactByteLength,
                            retryNotBeforeWallClock = row.retryNotBeforeWallClock,
                            needsAttention = row.retryNotBeforeWallClock == Long.MAX_VALUE,
                            cached = row.identity.transcodeProfile.startsWith("stream:"),
                        )
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A revoked binding or closed store publishes no former account's rows.
        }
    }

    /** Reuses the durable download policy and worker queue; membership expansion is common policy. */
    public suspend fun reconcileMyLibrary(allowExpansion: Boolean = true) {
        if (closed || !awaitReconciled()) return
        val result = whileBound {
            offline.reconcileFromSeenCache(account.providerInstanceId, CREDENTIAL_GENERATION, wall(),
                allowNewDownloads = AndroidLibraryReader.currentFor(account.providerInstanceId)?.automaticDownloadsMayStart == true).also { changes ->
                changes.queued.forEach { cache().pin(CacheItemKind.Track, it.identity.rawId, CachePinReason.Download) }
            }
        } ?: return
        result.removed.forEach { tasks.cancel(it.downloadId.value) }
        publish()
        if (result.removed.isNotEmpty()) onDownloadedChanged(result.removed.mapTo(mutableSetOf()) { it.identity.rawId })
        scheduleNext()
        if (allowExpansion && mutableOfflineSettings.value.automaticDownloadsEnabled && expansionRunning.compareAndSet(false, true)) {
            scope.launch {
                try { expandAutomaticDetails() } finally { expansionRunning.set(false) }
            }
        }
    }

    private suspend fun expandAutomaticDetails() {
        val reader = AndroidLibraryReader.currentFor(account.providerInstanceId) ?: return
        val done = CompletableDeferred<Unit>()
        reader.operation(completion = { done.complete(Unit) }, failed = { Unit }) { session ->
            if (session.reader.online) {
                // The reader owns credentials, online checks, issue order and writes, as for a visible screen.
                if (whileBound { offline.needsAutomaticPlaylistIndex(account.providerInstanceId) } == true)
                    session.reader.rereadList(LibraryQuery.Playlists)
                val albums = whileBound { offline.missingAutomaticDownloadAlbumIds(account.providerInstanceId) }.orEmpty()
                for (album in albums) session.reader.readAlbumDetail(album)
                val playlists = whileBound { offline.missingAutomaticDownloadPlaylistIds(account.providerInstanceId) }.orEmpty()
                for (playlist in playlists) session.reader.readPlaylistDetail(playlist, session.reader.sessionEpoch)
                val tracks = whileBound { offline.missingAutomaticDownloadTrackIds(account.providerInstanceId) }.orEmpty()
                for (track in tracks) ensureTrackMetadata(track)
            }
        }
        done.await()
        reconcileMyLibrary(allowExpansion = false)
    }

    public suspend fun setAutomaticDownloadsEnabled(enabled: Boolean) {
        if (!awaitReconciled() || closed) return
        val result = whileBound {
            offline.setAutomaticDownloadsEnabled(account.providerInstanceId, enabled)
        } ?: return
        result.removed.forEach { tasks.cancel(it.downloadId.value) }
        if (enabled) reconcileMyLibrary() else {
            publish()
            onDownloadedChanged(result.removed.mapTo(mutableSetOf()) { it.identity.rawId })
        }
    }

    public suspend fun setCacheBudgetBytes(bytes: Long) {
        if (!awaitReconciled() || closed) return
        val removed = whileBound {
            trimArtworkBeforeWrite(budgetBytesOverride = bytes)
            offline.setCacheBudgetBytes(account.providerInstanceId, bytes)
        } ?: return
        publish()
        onDownloadedChanged(removed.mapTo(mutableSetOf()) { it.identity.rawId })
    }

    /** True only after a reconciled, live controller has completed and published the clear. */
    public suspend fun clearStreamCache(): Boolean {
        if (closed || !awaitReconciled() || closed) return false
        val removed = whileBound {
            trimArtworkBeforeWrite(clear = true)
            offline.clearCache(account.providerInstanceId)
        } ?: return false
        publish()
        if (closed) return false
        onDownloadedChanged(removed.mapTo(mutableSetOf()) { it.identity.rawId })
        return true
    }

    /** Protect current and next prepared files from cache eviction or Clear Cache. */
    public fun setProtectedRawIds(rawIds: Set<String>) {
        if (closed || rawIds == protectedRawIds) return
        val released = protectedRawIds - rawIds
        runBlocking(database) {
            protectedRawIds = rawIds.toSet()
            refreshProtection()
        }
        // What Clear can free moves with what is protected.
        scope.launch { publish(); if (released.isNotEmpty()) reconcileMyLibrary(allowExpansion = false) }
    }

    /** Database thread only, shared by lookup leases and current/preload raw-id protection. */
    private fun refreshProtection() {
        val peers = instances.filter { !it.closed && it.policyReady &&
            it.downloadRoot.absolutePath == downloadRoot.absolutePath && it.matchesAccount(account) &&
            it.engine.isMediaBindingCurrent() }
        val targets = peers.toMutableList()
        // Retirement removes this controller's contribution; only surviving peers need a refresh.
        if (!closed && policyReady && engine.isMediaBindingCurrent() && this !in targets) targets += this
        val source = targets.firstOrNull() ?: return
        val rawIds = peers.flatMapTo(mutableSetOf()) { it.protectedRawIds }
        val identities = peers.flatMapTo(mutableSetOf()) { it.localLeases.values }
        source.engine.records(account.providerInstanceId).filter { it.identity.rawId in rawIds }
            .mapTo(identities) { it.identity }
        // A second same-binding controller may be opened by a task while playback still owns
        // leases from the first. Neither policy may evict the other's resolving/prepared files.
        targets.forEach { it.offline.setProtectedIdentities(identities) }
    }

    public fun beginStreamCacheWrite(
        plan: RemotePlaybackWirePlan, status: Int, contentType: String?, exactLength: Long?, position: Long,
    ): AndroidStreamCacheWrite? {
        // Retire the whole write, including callbacks already queued on the database dispatcher.
        val authorization = AndroidServerIdentity.authorizationEpoch(account.providerInstanceId) ?: return null
        fun authorizationRetired(): Boolean = authorization != AndroidServerIdentity.authorizationEpoch(account.providerInstanceId)
        if (closed || authorizationRetired() ||
            plan.itemId.providerInstanceId != account.providerInstanceId ||
            plan.resolutionRequest.legacyTimeOffset?.isPositive() == true) return null
        return runBlocking(database) {
            if (!awaitReconciled() || closed || authorizationRetired() ||
                !engine.isMediaBindingCurrent()) return@runBlocking null
            trimArtworkBeforeWrite(exactLength ?: 0)
            val request = DownloadRequest(
                DownloadIdentity(account.providerInstanceId, plan.itemId.rawId, "stream:${plan.expectedContainer}"),
                plan.expectedContainer, exactLength?.let(PlaybackContentLength::Exact),
                DownloadServerSnapshot(cache().track(plan.itemId.rawId)?.record?.durationMilliseconds, null), CREDENTIAL_GENERATION, wall(),
            )
            val previouslyPlayable = engine.records(account.providerInstanceId).mapTo(mutableSetOf()) { it.identity.rawId }
            val write = offline.beginCacheWrite(request, status, position, plan.acceptedContainers()) ?: return@runBlocking null
            cache().pin(CacheItemKind.Track, plan.itemId.rawId, CachePinReason.Download)
            scope.launch { ensureTrackMetadata(plan.itemId.rawId, authorization) }
            if (plan.itemId.rawId in protectedRawIds) refreshProtection()
            object : AndroidStreamCacheWrite {
                private var writtenOffset = position
                override fun append(bytes: ByteArray, offset: Int, length: Int) = appendAt(bytes, offset, length, writtenOffset)
                override fun appendAt(bytes: ByteArray, offset: Int, length: Int, resourceOffset: Long) = runBlocking(database) {
                    if (closed || authorizationRetired() || !engine.isMediaBindingCurrent()) {
                        offline.abortCacheWrite(write.writeId)
                        error("The stream cache's server binding is no longer available")
                    }
                    if (exactLength == null) trimArtworkBeforeWrite(length.toLong())
                    check(offline.appendCacheWrite(write.writeId, bytes.copyOfRange(offset, offset + length), resourceOffset))
                    writtenOffset = resourceOffset + length
                }
                override fun isComplete() = runBlocking(database) {
                    !closed && !authorizationRetired() && engine.isMediaBindingCurrent() && offline.isCacheWriteComplete(write.writeId)
                }
                override fun finish() {
                    val accepted = runBlocking(database) {
                        if (closed || authorizationRetired() || !engine.isMediaBindingCurrent()) {
                            offline.abortCacheWrite(write.writeId)
                            return@runBlocking false
                        }
                        offline.finishCacheWrite(write.writeId, DownloadResponseMetadata(contentType,
                            exactLength?.let(PlaybackContentLength::Exact)), wall())
                        true
                    }
                    if (accepted) publishCacheChange()
                }
                override fun abort() {
                    runBlocking(database) { offline.abortCacheWrite(write.writeId) }
                    publishCacheChange()
                }
                private fun publishCacheChange() {
                    scope.launch {
                        if (whileBound { !authorizationRetired() } == true) {
                            publish(); onDownloadedChanged(previouslyPlayable + plan.itemId.rawId)
                        }
                    }
                }
            }
        }
    }

    private fun identity(rawId: String) =
        DownloadIdentity(account.providerInstanceId, rawId, DownloadIdentity.ORIGINAL_PROFILE)

    private fun trimArtworkBeforeWrite(reservationBytes: Long = 0, budgetBytesOverride: Long? = null, clear: Boolean = false) {
        artworkRoot?.let { root -> AndroidArtworkRepository.trimForPolicy(root, reservationBytes) { evictable, pinned, reservation ->
            if (clear) offline.planClearCache(account.providerInstanceId, evictable, pinned)
            else offline.planArtworkCache(account.providerInstanceId, evictable, pinned, reservation, budgetBytesOverride)
        } }
    }

    private sealed interface Schedule {
        data class Start(val downloadId: String) : Schedule
        data class Wake(val wallClockMilliseconds: Long) : Schedule
    }

    internal companion object {
        internal val databaseDispatcher = object : CoroutineDispatcher() {
            private val serial = Dispatchers.IO.limitedParallelism(1)
            // Unconfined/main-immediate continuations may return inline from database work.
            // Synchronous lease/tee callbacks reenter that same serial turn instead of waiting
            // for themselves; calls arriving from any other thread remain queued.
            private val executing = ThreadLocal<Boolean>()
            override fun isDispatchNeeded(context: CoroutineContext): Boolean = executing.get() != true
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                serial.dispatch(context) {
                    executing.set(true)
                    try { block.run() } finally { executing.remove() }
                }
            }
        }
        private val instances = java.util.concurrent.CopyOnWriteArraySet<AndroidDownloadController>()
        internal fun trimArtwork(serverId: String, root: File): Boolean {
            val controller = instances.firstOrNull { it.providerInstanceId == serverId && !it.closed } ?: return false
            runBlocking(controller.database) {
                if (controller.awaitReconciled() && !controller.closed && controller.engine.isMediaBindingCurrent()) {
                    controller.artworkRoot = root
                    controller.trimArtworkBeforeWrite()
                }
            }
            controller.scope.launch { controller.publish() }
            return true
        }
        internal fun notifyMyLibraryChanged(serverId: String) {
            instances.filter { it.providerInstanceId == serverId && !it.closed }.forEach { controller ->
                controller.scope.launch { controller.reconcileMyLibrary() }
            }
        }
        const val CREDENTIAL_GENERATION = 1L
        const val UNKNOWN_LENGTH_RESERVATION_BYTES = 512L * 1024 * 1024
        const val DISK_BUDGET_CEILING_BYTES = 10L * 1024 * 1024 * 1024
        /** Free space always left to the rest of the device when downloads are budgeted. */
        const val DISK_FREE_FLOOR_BYTES = 256L * 1024 * 1024
        /** The size the offline policy pins for a downloaded song (spec §28, revision 104). */
        const val PINNED_COVER_PIXELS = 256
        const val COVER_WAIT_MILLISECONDS = 30_000L
        const val PROGRESS_STEP_BYTES = 256L * 1024

        /** Ten GiB, or what the device can spare beyond a floor, whichever is smaller (spec §14.6). */
        fun productionDiskBudget(root: File, usedBytes: Long): Long {
            root.mkdirs()
            val available = try { StatFs(root.path).availableBytes } catch (_: IllegalArgumentException) { 0L }
            return minOf(DISK_BUDGET_CEILING_BYTES, usedBytes + available - DISK_FREE_FLOOR_BYTES)
        }

        private val DOWNLOAD_PROFILE = PlaybackDeviceProfile("Dulcet download", "Android", 1_411_200, 320_000,
            listOf(DirectPlayAudioProfile(AudioContainer.entries, listOf("mp3", "aac", "flac", "opus", "vorbis", "pcm"), maxAudioChannels = 8)),
            listOf(TranscodingAudioProfile(AudioContainer.Mp3, "mp3", maxAudioChannels = 2)))
    }
}

/**
 * True for a failure of the connection, whose partial file a retry resumes from. A refusal, a
 * rejected body or an [Error] discards it: none of them is a prefix worth continuing.
 */
private fun Throwable.keepsPartialFile(): Boolean = when (this) {
    is AndroidDownloadTransferFailure -> error is DomainError.Transport
    is AndroidPlaybackIOException -> error is DomainError.Transport
    is IOException -> true
    else -> false
}

/** The resume record Android keeps on a row: the exact length the first response declared. */
private fun encodeRangeResume(totalBytes: Long): ByteArray = "$RANGE_RESUME_PREFIX$totalBytes".encodeToByteArray()

private fun decodeRangeResume(data: ByteArray): Long? = data.decodeToString()
    .takeIf { it.startsWith(RANGE_RESUME_PREFIX) }
    ?.removePrefix(RANGE_RESUME_PREFIX)
    ?.toLongOrNull()
    ?.takeIf { it > 0 }

private const val RANGE_RESUME_PREFIX = "android-range:1:"

/** A transfer that failed for a reason the core has a word for. Carries no URL. */
internal class AndroidDownloadTransferFailure(val error: DomainError) : IOException("download transfer failed")


/** Fixed stripes avoid retaining one lock per historical download. Keys remain opaque IDs. */
private object AndroidDownloadWriters {
    private val stripes = Array(32) { Mutex() }
    fun forId(id: String): Mutex = stripes[(id.hashCode() and Int.MAX_VALUE) % stripes.size]
}
