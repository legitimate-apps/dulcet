package com.legitimateapps.dulcet.core

import android.content.Context
import android.os.StatFs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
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
import okio.Path.Companion.toPath
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.CoroutineContext

/** What a person sees of one download. `Stale` still plays; the server's copy changed since. */
public enum class AndroidDownloadState { Queued, WaitingForWiFi, WaitingForSpace, Downloading, Interrupted, Downloaded, Stale }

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
) {
    val playsOffline: Boolean get() = state == AndroidDownloadState.Downloaded || state == AndroidDownloadState.Stale
}

/**
 * A track to download: its opaque id and the container the server said it is stored in, [AudioContainer.Other]
 * for a song the server converts first.
 */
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

    /** Starts the task for [downloadId] with network constraint matching [allowMetered]. */
    public fun start(downloadId: String, allowMetered: Boolean): Unit = start(downloadId)

    public fun cancel(downloadId: String)

    /** Asks for a scheduling pass ([AndroidDownloadController.scheduleNext]) no earlier than [wallClockMilliseconds]. */
    public fun wakeAt(wallClockMilliseconds: Long)

    /** Asks for a scheduling pass at [wallClockMilliseconds] with network constraint matching [allowMetered]. */
    public fun wakeAt(wallClockMilliseconds: Long, allowMetered: Boolean): Unit = wakeAt(wallClockMilliseconds)

    /** Asks for a scheduling pass as soon as an unmetered network is available. */
    public fun wakeOnUnmetered() {}
}

/** How one executor task ended. The row, not this value, is the durable record. */
public enum class AndroidDownloadRunOutcome {
    /** Validated and atomically promoted, or found already promoted. */
    Downloaded,

    /** Refused or failed; the policy recorded its retry boundary. */
    WillRetry,

    /** Not a download this task may run: removed, finished, or never started. */
    NotRunnable,

    /** Paused because the network became metered without mobile-data permission; partial kept. */
    PausedForWiFi,

    /** Stopped because the device ran out of disk space mid-transfer; waits for room without counting retries. */
    WaitingForSpace,
}

/** What [AndroidDownloadController.remove] did to the requested tracks. */
public data class AndroidDownloadRemovalOutcome(
    val removedRawIds: Set<String> = emptySet(),
    val deferredProtectedRawIds: Set<String> = emptySet(),
    val retainedByAutomaticRawIds: Set<String> = emptySet(),
)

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
 * - **Downloads follow the chosen quality**: `Original` (or a directly playable source at or below
 *   the cap) sends legacy `stream` with `format=raw`; lower caps request legacy MP3 at the chosen
 *   bitrate and keep one row per song.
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
    /** Fallback fixed budget when the filesystem can't report free space (spec §14.6). */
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
    initialAllowMobileData: Boolean = false,
    initialNetworkMetered: Boolean = false,
    initialDownloadQuality: DownloadQuality = DownloadQuality.Original,
    /** Free bytes on the download volume, or null when the filesystem can't say. */
    private val readAvailableBytes: () -> Long? = { null },
    playbackPrepared: Boolean = false,
) : AutoCloseable {
    init { require(MediaBindingIdentity.isValidAccount(account)) { "Invalid media binding" } }

    public constructor(
        context: Context,
        account: PlaybackEndpointAccount,
        tasks: AndroidDownloadTasks,
        initialAllowMobileData: Boolean = false,
        initialNetworkMetered: Boolean = false,
        initialDownloadQuality: DownloadQuality = DownloadQuality.Original,
        playbackPrepared: Boolean = false,
    ) : this(
        account = account,
        openStore = { DulcetDriverFactory(context.applicationContext).openDulcetDatabase() },
        downloadRoot = AndroidAccountData.downloadRootFor(context.applicationContext),
        tasks = tasks,
        wall = System::currentTimeMillis,
        diskBudgetBytes = { DISK_BUDGET_CEILING_BYTES },
        openTransfer = null,
        onDownloadedChanged = { rawIds -> AndroidLibraryReader.notifyDownloadsChanged(rawIds) },
        artworkRoot = AndroidAccountData.artworkRootFor(context.applicationContext, account.providerInstanceId),
        validateIdentityBeforeTransfer = true,
        keepCover = { account, key -> AndroidArtworkRepository(context.applicationContext, account).load(key, PINNED_COVER_PIXELS) },
        playbackPrepared = playbackPrepared,
        initialAllowMobileData = initialAllowMobileData,
        initialNetworkMetered = initialNetworkMetered,
        initialDownloadQuality = initialDownloadQuality,
        readAvailableBytes = { readAvailableSpaceBytes(AndroidAccountData.downloadRootFor(context.applicationContext)) },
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

    /** Only a successful sign-in releases these holds, never an ordinary controller lookup. */
    public fun resumeAfterSignIn() {
        scope.launch {
            if (!awaitReconciled()) return@launch
            whileBound {
                val now = wall()
                store.database.transaction {
                    // A missing file has zero attempts. Exhausted retries also wait indefinitely.
                    engine.records(account.providerInstanceId).filter {
                        it.state == DownloadState.Interrupted && it.retryNotBeforeWallClock == Long.MAX_VALUE &&
                            it.retryAttempt in 1L until MAX_AUTOMATIC_RETRY_ATTEMPTS
                    }.forEach { engine.prepareManualRetryIfNeeded(it.identity, now) }
                }
            }
            publish()
            scheduleNext()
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
        if (!playbackPrepared) AndroidPlaybackController.prepareForMediaBinding(account)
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
    private val mutableRevision = MutableStateFlow(0L)
    private val mutableLacksSpace = MutableStateFlow(false)
    private val mutableReachedAccountLimit = MutableStateFlow(false)
    public val offlineSettings: StateFlow<OfflineLibrarySettings> = mutableOfflineSettings
    public val offlineStats: StateFlow<OfflineLibraryStats> = mutableOfflineStats
    public val revision: StateFlow<Long> = mutableRevision
    public val lacksSpace: StateFlow<Boolean> = mutableLacksSpace
    public val reachedAccountLimit: StateFlow<Boolean> = mutableReachedAccountLimit
    private enum class SpaceHold { DeviceFull, AccountLimit }
    @Volatile private var spaceHold: SpaceHold? = null
    /** Database-thread confined; prevents spinning immediately after a mid-transfer ENOSPC. */
    private var enospcHoldUntil: Long? = null
    @Volatile private var allowMobileData: Boolean = initialAllowMobileData
    @Volatile private var networkMetered: Boolean = initialNetworkMetered
    @Volatile private var downloadQuality: DownloadQuality = initialDownloadQuality
    @Volatile private var openSubsonicExtensions: Map<String, Set<Int>>? = null
    private class ActiveTransfer(
        val downloadId: String,
        val job: Job,
        @Volatile var allowMetered: Boolean,
        @Volatile var closeStream: (() -> Unit)? = null,
    )
    private val activeTransfers = java.util.concurrent.ConcurrentHashMap<String, ActiveTransfer>()
    private val pausedForWiFi = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private var lastStoredFilesVerifiedAtWall: Long? = null
    private val verificationRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    /** Database-thread confined; server-away hold and consecutive failures not charged to a song. */
    private var serverAwayUntil: Long? = null
    private var checkedDownloads = false
    private var unreachableAttempts: Int = 0
    private val unreachableDeferredIds = mutableSetOf<String>()
    public val allowDownloadsOnCurrentNetwork: Boolean get() = allowMobileData || !networkMetered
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

    private val mutableCanDownload = MutableStateFlow(true)
    public val canDownload: StateFlow<Boolean> = mutableCanDownload

    @Volatile private var playableRawIds: Set<String> = emptySet()

    /** Availability only: queue scans never open files or refresh streaming-cache LRU. */
    public fun isLocallyPlayable(rawId: String): Boolean = !closed && rawId in playableRawIds

    init {
        // Project only the new binding's My Library. Waiting until the first metadata lookup
        // would let startup automation consume the previous endpoint/user's seen membership.
        // A removal queued behind the bind above leaves this controller stillborn, not a thrown constructor:
        // its reconciliation fails quietly and it runs and schedules nothing.
        instances += this
        runBlocking(database) {
            if (engine.isMediaBindingCurrent()) {
                cache()
                mutableCanDownload.value = AndroidServerIdentity.downloadChecks(providerInstanceId).allowed.value
                    ?: DownloadAccess(store.database.libraryDepthQueries, providerInstanceId).allowed()
            }
        }
        mediaBinding.purgedDownloadIds.forEach { tasks.cancel(it.value) }
        scope.launch {
            var missingOnReconcile = emptySet<String>()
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
                missingOnReconcile = result.missingFileRawIds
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
                if (missingOnReconcile.isNotEmpty()) onDownloadedChanged(missingOnReconcile)
                scheduleNext()
            }
        }.invokeOnCompletion { reconciled.complete(false) }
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
        download(items, downloadNow = false)
    }

    /** Downloads [items]; when [downloadNow] is true, permits transfer on metered networks for these rows. */
    public suspend fun download(items: List<AndroidDownloadItem>, downloadNow: Boolean, stillCurrent: () -> Boolean = { true }) {
        if (items.isEmpty() || !awaitReconciled() || !canDownload.value) return
        val tappedIds = items.mapTo(mutableSetOf()) { it.rawId }
        val pausedIds = whileBound {
            if (!stillCurrent() || !canDownload.value) return@whileBound null
            clearUnreachableBackoffLocked()
            enospcHoldUntil = null
            for (item in items) {
                val identity = identity(item.rawId)
                store.database.transaction {
                    startOverLocked(identity)
                    val enqueued = engine.enqueueRetained(DownloadRequest(
                        identity = identity,
                        expectedContainer = item.sourceContainer,
                        declaredContentLength = null,
                        serverSnapshot = DownloadServerSnapshot(item.durationMilliseconds?.takeIf { it >= 0 }, null),
                        credentialGeneration = CREDENTIAL_GENERATION,
                        wallClockMilliseconds = wall(),
                    ), explicit = true, preserveResume = true)
                    // A pin never points at nothing: an identity-only track row comes with it.
                    cache().pin(CacheItemKind.Track, item.rawId, CachePinReason.Download)
                    if (downloadNow) {
                        authorizeMeteredDownloadLocked(enqueued)
                        activeTransfers[enqueued.downloadId.value]?.allowMetered = true
                    }
                }
            }
            if (downloadNow && !allowDownloadsOnCurrentNetwork) {
                pauseIdleUnmeteredSlotsLocked(includeAuthorized = true, onlyIds = tappedIds)
            } else emptyList()
        } ?: return
        pausedIds.forEach { tasks.cancel(it) }
        publish()
        scheduleNext()
    }

    /** Starts or immediately permits pending downloads for [items] on a metered network. */
    public suspend fun downloadNow(items: List<AndroidDownloadItem>) = download(items, downloadNow = true)

    /** Permits already-pending downloads for [rawIds] to run on a metered network right away. */
    public suspend fun allowDownloadNow(rawIds: Collection<String>, stillCurrent: () -> Boolean = { true }) {
        if (rawIds.isEmpty() || !awaitReconciled()) return
        val pausedIds = whileBound {
            if (!canDownload.value || !stillCurrent()) return@whileBound null
            clearUnreachableBackoffLocked()
            enospcHoldUntil = null
            val idSet = rawIds.toSet()
            store.database.transaction {
                engine.records(account.providerInstanceId)
                    .filter { it.identity.rawId in idSet && !engine.isCacheOnly(it.identity) }
                    .forEach { row ->
                        authorizeMeteredDownloadLocked(row)
                        activeTransfers[row.downloadId.value]?.allowMetered = true
                    }
            }
            if (!allowDownloadsOnCurrentNetwork) pauseIdleUnmeteredSlotsLocked(includeAuthorized = true, onlyIds = idSet) else emptyList()
        } ?: return
        pausedIds.forEach { tasks.cancel(it) }
        publish()
        scheduleNext()
    }

    /** Updates whether downloads may run on mobile data / metered networks. */
    public fun setAllowMobileData(enabled: Boolean) {
        if (closed || allowMobileData == enabled) return
        allowMobileData = enabled
        if (!allowDownloadsOnCurrentNetwork) pauseActiveTransfers(emptySet())
        scope.launch { applyNetworkPolicyChange(requeueIdleSlots = true, clearUnreachableBackoff = false) }
    }

    /** Reports whether the active network is metered (cellular, metered Wi-Fi, hotspot). */
    public fun setNetworkMetered(metered: Boolean) {
        if (closed || networkMetered == metered) return
        networkMetered = metered
        if (!allowDownloadsOnCurrentNetwork) pauseActiveTransfers(emptySet())
        scope.launch { applyNetworkPolicyChange(requeueIdleSlots = false, clearUnreachableBackoff = true) }
    }

    /** Reports a network change so downloads deferred for an unreachable server retry at once. */
    public fun notifyNetworkChanged() {
        if (closed) return
        scope.launch { applyNetworkPolicyChange(requeueIdleSlots = false, clearUnreachableBackoff = true) }
    }

    private suspend fun applyNetworkPolicyChange(requeueIdleSlots: Boolean, clearUnreachableBackoff: Boolean) {
        if (closed || !awaitReconciled()) return
        val overrides = whileBound { meteredDownloadIdentifiersLocked() } ?: return
        if (!allowDownloadsOnCurrentNetwork) {
            pauseActiveTransfers(overrides)
        }
        val pausedIds = whileBound {
            if (clearUnreachableBackoff) clearUnreachableBackoffLocked()
            if (requeueIdleSlots) pauseIdleUnmeteredSlotsLocked() else emptyList()
        }.orEmpty()
        pausedIds.forEach { tasks.cancel(it) }
        publish()
        scheduleNext()
    }

    /**
     * Returns idle (not actively transferring) Downloading rows to Queued so the next schedule
     * pass can re-enqueue them with updated WorkManager network constraints or yield the slot to a
     * Download-now override.
     */
    private fun pauseIdleUnmeteredSlotsLocked(
        includeAuthorized: Boolean = false,
        onlyIds: Set<String>? = null,
    ): List<String> {
        val overrides = meteredDownloadIdentifiersLocked()
        return engine.records(account.providerInstanceId)
            .filter { row ->
                row.state == DownloadState.Downloading &&
                    !engine.isCacheOnly(row.identity) &&
                    !activeTransfers.containsKey(row.downloadId.value) &&
                    (row.downloadId.value !in overrides || (includeAuthorized && (onlyIds == null || row.identity.rawId in onlyIds)))
            }
            .map { row ->
                engine.pauseForUnmeteredNetwork(row.downloadId, null, wall())
                row.downloadId.value
            }
    }

    private fun pauseActiveTransfers(overrides: Set<String>) {
        activeTransfers.values.forEach { active ->
            if (!canDownload.value || (!active.allowMetered && active.downloadId !in overrides)) {
                pausedForWiFi.add(active.downloadId)
                active.closeStream?.let { close -> scope.launch { try { close() } catch (_: Exception) { } } }
                active.job.cancel()
            }
        }
    }

    /** Changes [DownloadQuality] for transfers that start afterwards; finished downloads stay as they are. */
    public fun setDownloadQuality(quality: DownloadQuality) {
        downloadQuality = quality
    }

    /** One playlist's download summary for the UI, reflecting the current Wi-Fi/mobile-data state. */
    public suspend fun playlistDownloadSummary(playlistId: String): PlaylistDownloadSummary? {
        if (closed || playlistId.isBlank() || !awaitReconciled()) return null
        return whileBound {
            val summary = offline.playlistDownloadSummary(account.providerInstanceId, playlistId, waitingForWiFiPredicateLocked())
            val complete = summary.songsKnown && summary.songCount > 0 && summary.downloadedCount >= summary.songCount
            if (spaceHold == SpaceHold.AccountLimit && summary.automatic && !complete) summary.copy(wanted = false)
            else summary
        }
    }

    /** Downloads a whole playlist or removes its download; follows playlist changes automatically. */
    public suspend fun setPlaylistDownload(playlistId: String, wanted: Boolean, stillCurrent: () -> Boolean = { true }) {
        if (closed || playlistId.isBlank() || !awaitReconciled()) return
        val result = whileBound {
            if (!stillCurrent() || wanted && !canDownload.value) return@whileBound null
            enospcHoldUntil = null
            offline.setPlaylistDownload(account.providerInstanceId, playlistId, wanted, wall())
            if (wanted) offline.failedPlaylistDownloads(account.providerInstanceId, playlistId).forEach(::startOverLocked)
            val allowNew = wanted || (canDownload.value && AndroidLibraryReader.currentFor(account.providerInstanceId)?.automaticDownloadsMayStart == true)
            offline.reconcileFromSeenCache(account.providerInstanceId, CREDENTIAL_GENERATION, wall(), allowNewDownloads = allowNew).also { changes ->
                changes.queued.forEach { cache().pin(CacheItemKind.Track, it.identity.rawId, CachePinReason.Download) }
                changes.removed.forEach { clearMeteredOverrideLocked(it.downloadId) }
            }
        } ?: return
        result.removed.forEach { row ->
            tasks.cancel(row.downloadId.value)
            progress.remove(row.identity.rawId)
        }
        publish()
        if (result.removed.isNotEmpty()) onDownloadedChanged(result.removed.mapTo(mutableSetOf()) { it.identity.rawId })
        scheduleNext()
        if (wanted && whileBound { offline.hydratesDownloadDetails(account.providerInstanceId) } == true &&
            expansionRunning.compareAndSet(false, true)
        ) {
            scope.launch {
                try { expandAutomaticDetails() } finally { expansionRunning.set(false) }
            }
        }
    }

    /** Permits every pending song in [playlistId] to download immediately over a metered network. */
    public suspend fun downloadPlaylistNow(playlistId: String, stillCurrent: () -> Boolean = { true }) {
        if (closed || playlistId.isBlank() || !awaitReconciled()) return
        val rawIds = whileBound { offline.knownPlaylistTrackIds(account.providerInstanceId, playlistId) } ?: return
        allowDownloadNow(rawIds, stillCurrent)
    }

    /**
     * Checks every complete/stale file on disk by existence and recorded size only (contents are
     * verified when a song is played). Missing or mis-sized cache entries are removed; retained
     * downloads are unmarked as downloaded and queued to be brought again. Throttled unless [force]
     * is true; never throws.
     */
    public suspend fun verifyStoredFiles(force: Boolean = false): Set<String> {
        if (closed || !awaitReconciled()) return emptySet()
        if (!verificationRunning.compareAndSet(false, true)) return emptySet()
        return try {
            val now = wall()
            val last = lastStoredFilesVerifiedAtWall
            if (!force && last != null && now - last < STORED_FILES_VERIFICATION_INTERVAL_MS) return emptySet()
            val checks = whileBound { engine.storedFileChecks(account.providerInstanceId) } ?: return emptySet()
            lastStoredFilesVerifiedAtWall = now
            if (checks.isEmpty()) return emptySet()
            val failing = withContext(Dispatchers.IO) {
                checks.mapNotNullTo(mutableSetOf()) { check ->
                    val size = engine.files.lengthOrNull(check.path.toPath())
                    val ok = size != null && size > 0L && (check.exactByteLength == null || size == check.exactByteLength)
                    if (ok) null else check.downloadId
                }
            }
            if (failing.isEmpty()) return emptySet()
            val (repairedRawIds, affectedRawIds) = whileBound {
                val rawByDownloadId = engine.records(account.providerInstanceId).associate { it.downloadId to it.identity.rawId }
                val result = engine.verifyStoredFiles(account.providerInstanceId, wall(), onlyDownloadIds = failing)
                result.missingDownloadIds.forEach { downloadId ->
                    engine.record(downloadId)?.let { row -> engine.prepareManualRetryIfNeeded(row.identity, wall()) }
                }
                val affected = result.missingFileRawIds + result.removedCacheIds.mapNotNull(rawByDownloadId::get)
                result.missingFileRawIds to affected
            } ?: return emptySet()
            if (affectedRawIds.isNotEmpty()) {
                publish()
                onDownloadedChanged(affectedRawIds)
            }
            if (repairedRawIds.isNotEmpty()) scheduleNext()
            repairedRawIds
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            emptySet()
        } finally {
            verificationRunning.set(false)
        }
    }

    /**
     * Removes the downloads of [rawIds] at the person's request: the platform task is cancelled, the
     * files deleted, then the rows (spec §14.6), and the tracks' download pins released.
     */
    public suspend fun remove(rawIds: Collection<String>, stillCurrent: () -> Boolean = { true }): AndroidDownloadRemovalOutcome {
        if (rawIds.isEmpty() || !awaitReconciled()) return AndroidDownloadRemovalOutcome()
        val release = whileBound {
            if (!stillCurrent()) return@whileBound null
            enospcHoldUntil = null
            val result = offline.releaseExplicitDownloads(account.providerInstanceId, rawIds)
            result.removed.forEach { clearMeteredOverrideLocked(it.downloadId) }
            result
        } ?: return AndroidDownloadRemovalOutcome()
        release.removed.forEach { row ->
            tasks.cancel(row.downloadId.value)
            progress.remove(row.identity.rawId)
        }
        publish()
        val removedRawIds = release.removed.mapTo(mutableSetOf()) { it.identity.rawId }
        val changed = removedRawIds + release.deferredProtectedRawIds
        if (changed.isNotEmpty()) onDownloadedChanged(changed)
        scheduleNext()
        return AndroidDownloadRemovalOutcome(
            removedRawIds = removedRawIds,
            deferredProtectedRawIds = release.deferredProtectedRawIds,
            retainedByAutomaticRawIds = release.retainedByAutomaticRawIds,
        )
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
        if (closed || !canDownload.value || AndroidServerIdentity.isRejected(account.providerInstanceId)) return
        var evictedCacheRawIds = emptySet<String>()
        var holdChanged = false
        val decision = whileBound {
            val rows = engine.records(account.providerInstanceId)
            if (rows.any { it.state == DownloadState.Downloading && !engine.isCacheOnly(it.identity) }) return@whileBound null
            val used = rows.filter { it.state == DownloadState.Complete || it.state == DownloadState.Stale }
                .sumOf(DownloadRecord::fileSizeBytes)
            val now = wall()
            val allowAll = allowDownloadsOnCurrentNetwork
            val overrides = meteredDownloadIdentifiersLocked()
            val awayUntil = serverAwayUntil
            fun updateHold(next: SpaceHold?) { if (spaceHold != next) { spaceHold = next; holdChanged = true } }
            if (awayUntil != null && now < awayUntil) {
                updateHold(null)
                val hasPending = rows.any { !engine.isCacheOnly(it.identity) && it.state in setOf(DownloadState.Queued, DownloadState.Interrupted) && !engine.isRetryExhausted(it) }
                if (!hasPending) return@whileBound null
                val waitingOnWiFi = !allowAll && rows.any(waitingForWiFiPredicateLocked(overrides))
                return@whileBound when {
                    allowAll || overrides.isNotEmpty() -> Schedule.Wake(awayUntil, allowMetered = allowMobileData || overrides.isNotEmpty(), wakeUnmetered = waitingOnWiFi)
                    waitingOnWiFi -> Schedule.WakeUnmetered(null)
                    else -> null
                }
            }
            val eligibleOnCurrentNetwork: (DownloadRecord) -> Boolean = { row -> allowAll || row.downloadId.value in overrides }
            val noSpaceUntil = enospcHoldUntil
            if (noSpaceUntil != null && now < noSpaceUntil && rows.any {
                    !engine.isCacheOnly(it.identity) && eligibleForSchedule(it, now) && eligibleOnCurrentNetwork(it)
                }) {
                updateHold(SpaceHold.DeviceFull)
                return@whileBound if (!allowAll && rows.any(waitingForWiFiPredicateLocked(overrides))) Schedule.WakeUnmetered(null) else null
            }
            enospcHoldUntil = null
            fun runSchedule(available: Long?) = engine.schedule(
                DownloadSchedulingContext(
                    serverId = account.providerInstanceId, wallClockMilliseconds = now,
                    diskBudgetBytes = if (available != null) Long.MAX_VALUE else diskBudgetBytes(used).coerceAtLeast(0L),
                    unknownLengthReservationBytes = UNKNOWN_LENGTH_RESERVATION_BYTES,
                    activeTranscodes = ActiveTranscodeCounts(), allowAutomaticDownloads = true,
                    freeSpace = if (available != null) DownloadFreeSpace(
                        freeAfterFloor(available, manual = false),
                        freeAfterFloor(available, manual = true),
                    ) else DownloadFreeSpace(Long.MAX_VALUE, Long.MAX_VALUE),
                ),
                eligibleOnCurrentNetwork = eligibleOnCurrentNetwork,
                prioritize = { !allowAll && it.downloadId.value in overrides },
                reservation = { reservation(it, now) },
            )
            val available = readAvailableBytes()
            var scheduled = runSchedule(available)
            if (scheduled == DownloadScheduleResult.NotEnoughSpace && available != null) {
                val evicted = reclaimCacheForSpaceLocked(rows, available, now, eligibleOnCurrentNetwork)
                if (evicted.isNotEmpty()) { evictedCacheRawIds = evicted; scheduled = runSchedule(readAvailableBytes()) }
            }
            val waitingOnWiFi = !allowAll && rows.any(waitingForWiFiPredicateLocked(overrides))
            when (scheduled) {
                is DownloadScheduleResult.Start -> {
                    updateHold(null)
                    Schedule.Start(scheduled.platformTaskIdentifier, allowMobileData || scheduled.record.downloadId.value in overrides)
                }
                DownloadScheduleResult.WaitingForUnmeteredNetwork -> {
                    updateHold(null)
                    Schedule.WakeUnmetered(engine.nextRetryNotBefore(account.providerInstanceId, includeAutomatic = true) { it.downloadId.value in overrides })
                }
                DownloadScheduleResult.NotEnoughSpace -> { updateHold(SpaceHold.DeviceFull); if (waitingOnWiFi) Schedule.WakeUnmetered(null) else null }
                DownloadScheduleResult.DiskBudgetExceeded -> { updateHold(SpaceHold.AccountLimit); if (waitingOnWiFi) Schedule.WakeUnmetered(null) else null }
                else -> {
                    updateHold(null)
                    val retry = engine.nextRetryNotBefore(account.providerInstanceId, includeAutomatic = true, eligibleOnCurrentNetwork)
                    when {
                        retry != null -> Schedule.Wake(retry, allowMetered = allowMobileData || overrides.isNotEmpty(), wakeUnmetered = waitingOnWiFi)
                        waitingOnWiFi -> Schedule.WakeUnmetered(null)
                        else -> null
                    }
                }
            }
        }
        if (evictedCacheRawIds.isNotEmpty()) onDownloadedChanged(evictedCacheRawIds)
        when (decision) {
            is Schedule.Start -> { tasks.start(decision.downloadId, decision.allowMetered); publish() }
            is Schedule.Wake -> {
                if (holdChanged || evictedCacheRawIds.isNotEmpty()) publish()
                tasks.wakeAt(decision.wallClockMilliseconds, decision.allowMetered)
                if (decision.wakeUnmetered) tasks.wakeOnUnmetered()
            }
            is Schedule.WakeUnmetered -> {
                if (holdChanged || evictedCacheRawIds.isNotEmpty()) publish()
                tasks.wakeOnUnmetered()
                decision.meteredRetryAt?.let { tasks.wakeAt(it, allowMetered = true) }
            }
            null -> if (holdChanged || evictedCacheRawIds.isNotEmpty()) publish()
        }
    }

    private fun eligibleForSchedule(row: DownloadRecord, now: Long): Boolean =
        row.state in setOf(DownloadState.Queued, DownloadState.Interrupted) &&
            !engine.isRetryExhausted(row) &&
            (row.retryNotBeforeWallClock == null || row.retryNotBeforeWallClock <= now)

    private fun bytesNeeded(total: Long?, partial: Long): Long =
        total?.let { if (partial in 1 until it) it - partial else it } ?: UNKNOWN_LENGTH_RESERVATION_BYTES

    private fun reservation(row: DownloadRecord, now: Long): Long {
        if (row.transferQuality != null && row.transferQuality != downloadQuality.wireName &&
            row.transferQuality != DownloadQuality.Original.wireName) return UNKNOWN_LENGTH_RESERVATION_BYTES
        val range = row.platformResumeData?.let(::decodeRangeResume)
        val total = row.exactByteLength ?: range ?: row.serverSnapshot.sizeBytes
        val reusable = range != null && range == total && engine.freshResumeData(row, now) != null &&
            !ConnectionRouteRegistry.isEnrolled(account.normalizedBaseUrl, account.username)
        val partial = if (reusable) engine.files.lengthOrNull(engine.files.temporaryPath(row)) else null
        return bytesNeeded(total, partial ?: 0L)
    }

    private fun freeAfterFloor(available: Long, manual: Boolean): Long =
        available - if (manual) DISK_FREE_FLOOR_BYTES else AUTOMATIC_FREE_FLOOR_BYTES

    /** Evicts unprotected streaming cache when doing so frees enough room for a waiting download. */
    private fun reclaimCacheForSpaceLocked(
        rows: List<DownloadRecord>,
        availableBytes: Long,
        now: Long,
        eligibleOnCurrentNetwork: (DownloadRecord) -> Boolean,
    ): Set<String> {
        val explicitPlaylists = engine.explicitPlaylistTrackIds(account.providerInstanceId)
        fun isManual(row: DownloadRecord) = engine.retention(row.identity).let { it == null || it.explicit_download == 1L } || row.identity.rawId in explicitPlaylists
        val eligible = rows.filter { !engine.isCacheOnly(it.identity) && eligibleForSchedule(it, now) && eligibleOnCurrentNetwork(it) }
        val target = eligible.filter(::isManual).ifEmpty { eligible }
        val shortfall = target.minOfOrNull { row ->
            (reservation(row, now) - freeAfterFloor(availableBytes, isManual(row))).coerceAtLeast(0L)
        }?.takeIf { it > 0L } ?: return emptySet()
        val protected = offline.protectedIdentities()
        val evictable = rows.filter { engine.isCacheOnly(it.identity) && it.identity !in protected && it.state in setOf(DownloadState.Complete, DownloadState.Stale) }
        if (evictable.sumOf(DownloadRecord::fileSizeBytes) < shortfall) return emptySet()
        val before = evictable.mapTo(mutableSetOf()) { it.identity }
        engine.cachePressureHandler?.invoke(account.providerInstanceId, shortfall)
        val after = engine.records(account.providerInstanceId).mapTo(mutableSetOf()) { it.identity }
        return before.filter { it !in after }.mapTo(mutableSetOf()) { it.rawId }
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
            return AndroidDownloadWriters.forId(downloadId).withLock {
                val server = account.providerInstanceId
                val epoch = AndroidServerIdentity.authorizationEpoch(server)
                val outcome = try {
                    if (epoch == null) AndroidDownloadRunOutcome.NotRunnable else runTaskCounted(downloadId)
                } catch (cancelled: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    if (AndroidServerIdentity.authorizationEpoch(server) == epoch) throw cancelled
                    AndroidDownloadRunOutcome.NotRunnable
                }
                // A fresh sign-in can retire the writer during metadata, transfer or promotion.
                // Release only its unfinished slot. The next worker reloads and validates the account.
                if (outcome != AndroidDownloadRunOutcome.NotRunnable) return@withLock outcome
                val id = DownloadId(downloadId)
                val queued = whileBound {
                    val current = AndroidServerIdentity.authorizationEpoch(server)
                    val row = engine.record(id)
                    if ((epoch != null && current == epoch) || row?.state != DownloadState.Downloading ||
                        row.identity.serverId != server) false
                    else engine.pauseForUnmeteredNetwork(id, null, wall())?.state == DownloadState.Queued
                }
                if (queued == true) {
                    publish()
                    if (AndroidServerIdentity.isRejected(server)) outcome else AndroidDownloadRunOutcome.WillRetry
                } else outcome
            }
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

    private fun rememberDownloadAccess(server: String, allowed: Boolean) {
        DownloadAccess(store.database.libraryDepthQueries, server).remember(allowed)
        downloadAccessChanged(server, allowed)
    }

    private fun isDulcetServer(): Boolean =
        ServerIdentityPolicy.isDulcetServer(ServerIdentityStore(store.database).read(account.providerInstanceId))

    private suspend fun runTaskCounted(downloadId: String): AndroidDownloadRunOutcome {
        if (closed || AndroidServerIdentity.isRejected(account.providerInstanceId) || !awaitReconciled()) return AndroidDownloadRunOutcome.NotRunnable
        val id = DownloadId(downloadId)
        val row = whileBound { engine.record(id) }
            ?.takeIf { it.state == DownloadState.Downloading && it.identity.serverId == account.providerInstanceId }
            ?: return AndroidDownloadRunOutcome.NotRunnable
        val (temporary, allowMetered) = whileBound {
            File(engine.temporaryFilePath(id)) to hasMeteredOverrideLocked(downloadId)
        } ?: return AndroidDownloadRunOutcome.NotRunnable
        // Before the first byte: a task queued under an older version or before the mobile-data
        // setting was switched off must still stop on a metered network when not permitted.
        if (!canDownload.value || (!allowDownloadsOnCurrentNetwork && !allowMetered)) {
            return pauseForWiFi(id, publishNow = true)
        }
        val startedWith = account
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
                // Only an Auth error counts against the song; any other failed identity check holds
                // the queue without spending attempts (429 Retry-After as the minimum).
                val retryRecorded = whileBound {
                    if (AndroidServerIdentity.isRejected(account.providerInstanceId)) false
                    else if (identityError is DomainError.Auth) recordFailureLocked(id, identityError, wall(), true, startedWith)
                    else recordServerAwayLocked(id, identityError, wall())
                }
                if (retryRecorded != true) return AndroidDownloadRunOutcome.NotRunnable
                publish()
                return AndroidDownloadRunOutcome.WillRetry
            }
            val server = startedWith.providerInstanceId
            val epoch = AndroidServerIdentity.authorizationEpoch(server)
            withContext(database) {
                ensureServerNotRejected(epoch)
                if (closed || !engine.isMediaBindingCurrent()) return@withContext
                AndroidServerIdentity.downloadChecks(server).check(force = !checkedDownloads || serverAwayUntil != null,
                    remember = { rememberDownloadAccess(server, it) }) {
                    val role = requests?.askDownloadRole(startedWith.username)
                    role.takeIf { !closed && account == startedWith && engine.isMediaBindingCurrent() &&
                        epoch == AndroidServerIdentity.authorizationEpoch(server) }
                }
                ensureServerNotRejected(epoch)
                checkedDownloads = true
                // The waits start short again only with a whole song.
                serverAwayUntil = null
            }
            if (!canDownload.value) return pauseForWiFi(id, publishNow = true)
        }
        val authorization = AndroidServerIdentity.authorizationEpoch(account.providerInstanceId)
        ensureServerNotRejected(authorization)
        // Best effort and outside the transfer's failure handling: no lookup outcome fails the run or
        // reaches the catch below, which deletes a partial file the failure does not keep.
        ensureTrackMetadata(row.identity.rawId, authorization)
        val transferJob = Job(currentCoroutineContext()[Job])
        val active = ActiveTransfer(downloadId, transferJob, allowMetered)
        activeTransfers[downloadId] = active
        val bytesBefore = temporary.length()
        val outcome = try {
            if (!canDownload.value || (!allowDownloadsOnCurrentNetwork && !active.allowMetered)) throw PauseForWiFiException()
            val transferred = withContext(transferJob) {
                transfer(row, temporary, authorization, active)
            }
            withContext(database) {
                if (closed || authorization == null || authorization != AndroidServerIdentity.authorizationEpoch(account.providerInstanceId) || !engine.isMediaBindingCurrent())
                    return@withContext AndroidDownloadRunOutcome.NotRunnable
                transferred.authorizePromotion()
                when (val promoted = engine.promote(id, transferred.metadata)) {
                    is DownloadPromotionResult.Promoted, is DownloadPromotionResult.AlreadyPromoted -> {
                        clearMeteredOverrideLocked(id)
                        serverAwayUntil = null
                        unreachableAttempts = 0
                        unreachableDeferredIds.remove(id.value)
                        AndroidDownloadRunOutcome.Downloaded
                    }
                    is DownloadPromotionResult.Rejected -> {
                        // A rejected body is never kept: it is not the file, and a retry starts over.
                        temporary.delete()
                        if (promoted.error == DomainError.Auth.Forbidden && isDulcetServer()) {
                            val server = account.providerInstanceId
                            rememberDownloadAccess(server, false)
                            AndroidServerIdentity.downloadChecks(server).answered(false)
                            engine.clearResumeData(id)
                            engine.yieldDownload(id, wall())
                            AndroidDownloadRunOutcome.PausedForWiFi
                        } else {
                            engine.recordFailure(id, promoted.error, wall())
                            AndroidDownloadRunOutcome.WillRetry
                        }
                    }
                    DownloadPromotionResult.MissingTemporaryFile -> {
                        engine.recordFailure(id, DomainError.Transport.Unreachable, wall())
                        AndroidDownloadRunOutcome.WillRetry
                    }
                    // Removed while it transferred: the bytes belong to no row.
                    DownloadPromotionResult.UnknownDownload -> { temporary.delete(); AndroidDownloadRunOutcome.NotRunnable }
                }
            }
        } catch (failure: Throwable) {
            if (failure is CancellationException) {
                val pause = !closed && (pausedForWiFi.remove(downloadId) || (!allowDownloadsOnCurrentNetwork &&
                    withContext(database + NonCancellable) { engine.isMediaBindingCurrent() && !hasMeteredOverrideLocked(downloadId) }))
                if (pause) pauseForWiFi(id) else throw failure
            } else if (closed) {
                // A response/read fence can observe close before the transfer's next explicit check.
                throw CancellationException("download controller closed")
            } else if (failure is PauseForWiFiException || pausedForWiFi.remove(downloadId)) {
                pauseForWiFi(id)
            } else if (failure is NotEnoughSpace || failure.isNoSpaceError()) {
                withContext(database + NonCancellable) {
                    if (closed || authorization == null || authorization != AndroidServerIdentity.authorizationEpoch(account.providerInstanceId) || !engine.isMediaBindingCurrent())
                        return@withContext AndroidDownloadRunOutcome.NotRunnable
                    val now = wall()
                    if (failure !is NotEnoughSpace) {
                        temporary.delete()
                        engine.clearResumeData(id)
                        val available = readAvailableBytes()
                        val total = engine.record(id)?.exactByteLength
                        // Back off if there is no measurement or the filesystem still says it fits.
                        if (available == null || total == null || total <= freeAfterFloor(available, engine.isManualDownload(id))) {
                            enospcHoldUntil = now + SPACE_RECHECK_INTERVAL_MS
                        }
                    }
                    engine.pauseForUnmeteredNetwork(id, null, now)
                    spaceHold = SpaceHold.DeviceFull
                    AndroidDownloadRunOutcome.WaitingForSpace
                }
            } else {
                val error = (failure as? AndroidDownloadTransferFailure)?.error
                    ?: (failure as? AndroidPlaybackIOException)?.error
                    ?: DomainError.Transport.Unreachable
                val serverAnswered = progress.containsKey(row.identity.rawId)
                // The recording must happen even when the task's own job is being torn down around it.
                withContext(database + NonCancellable) {
                    if (closed || authorization == null || authorization != AndroidServerIdentity.authorizationEpoch(account.providerInstanceId) || !engine.isMediaBindingCurrent())
                        return@withContext AndroidDownloadRunOutcome.NotRunnable
                    if (!failure.keepsPartialFile()) temporary.delete()
                    val gotFurther = temporary.length() > bytesBefore
                    if (recordFailureLocked(id, error, wall(), serverAnswered, startedWith, gotFurther)) AndroidDownloadRunOutcome.WillRetry
                    else AndroidDownloadRunOutcome.NotRunnable
                }
            }
        } finally {
            transferJob.complete()
            activeTransfers.remove(downloadId, active)
            pausedForWiFi.remove(downloadId)
            progress.remove(row.identity.rawId)
        }
        if (outcome == AndroidDownloadRunOutcome.PausedForWiFi) {
            withContext(NonCancellable) { publish() }
            scope.launch { scheduleNext() }
        } else {
            publish()
        }
        if (outcome == AndroidDownloadRunOutcome.Downloaded) {
            onDownloadedChanged(setOf(row.identity.rawId))
            keepCoverOf(row.identity.rawId)
        }
        return outcome
    }

    private suspend fun pauseForWiFi(id: DownloadId, publishNow: Boolean = false): AndroidDownloadRunOutcome {
        withContext(database + NonCancellable) {
            if (!closed && engine.isMediaBindingCurrent()) engine.pauseForUnmeteredNetwork(id, null, wall())
        }
        if (publishNow) withContext(NonCancellable) { publish() }
        return AndroidDownloadRunOutcome.PausedForWiFi
    }

    private fun recordFailureLocked(
        id: DownloadId, error: DomainError, now: Long, serverAnswered: Boolean, startedWith: PlaybackEndpointAccount,
        gotFurther: Boolean = false,
    ): Boolean {
        val row = engine.record(id) ?: return false
        if (row.state == DownloadState.Complete || row.state == DownloadState.Stale) return false
        if (error is DomainError.Auth && account != startedWith) {
            return engine.pauseForUnmeteredNetwork(id, null, now) != null
        }
        if (!serverAnswered && error is DomainError.Transport) {
            return recordServerAwayLocked(id, error, now)
        }
        serverAwayUntil = null
        unreachableAttempts = 0
        unreachableDeferredIds.remove(id.value)
        return engine.recordFailure(id, error, now, gotFurther) != null
    }

    /**
     * Holds the whole queue without spending a song's retry attempts while the server is away,
     * with finite exponential backoff capped at 15 minutes (429 Retry-After as the minimum).
     */
    private fun recordServerAwayLocked(id: DownloadId, error: DomainError, now: Long): Boolean {
        val row = engine.record(id) ?: return false
        if (row.state == DownloadState.Complete || row.state == DownloadState.Stale) return false
        unreachableAttempts += 1
        val retryAt = serverRetryAt(now, unreachableAttempts, error)
        serverAwayUntil = retryAt
        store.database.transaction {
            store.database.downloadsQueries.updateDownloadRetry(
                retry_attempt = row.retryAttempt,
                retry_not_before_wall_clock = retryAt,
                updated_at_wall_clock = now,
                server_id = row.identity.serverId,
                raw_id = row.identity.rawId,
                transcode_profile = row.identity.transcodeProfile,
            )
            store.database.downloadsQueries.markDownloadInterrupted(id.value)
        }
        unreachableDeferredIds += id.value
        return true
    }

    private fun clearUnreachableBackoffLocked() {
        serverAwayUntil = null
        unreachableAttempts = 0
        val now = wall()
        val deferred = engine.records(account.providerInstanceId).filter { row ->
            row.state == DownloadState.Interrupted &&
                row.retryNotBeforeWallClock != null &&
                row.retryNotBeforeWallClock != Long.MAX_VALUE &&
                (row.downloadId.value in unreachableDeferredIds || row.retryAttempt == 0L)
        }
        if (deferred.isEmpty()) {
            unreachableDeferredIds.clear()
            return
        }
        store.database.transaction {
            deferred.forEach { row ->
                store.database.downloadsQueries.updateDownloadRetry(
                    retry_attempt = row.retryAttempt,
                    retry_not_before_wall_clock = null,
                    updated_at_wall_clock = now,
                    server_id = row.identity.serverId,
                    raw_id = row.identity.rawId,
                    transcode_profile = row.identity.transcodeProfile,
                )
            }
        }
        unreachableDeferredIds.clear()
    }

    /**
     * The local plan for [rawId]'s complete download or qualifying stream cache, or null when it
     * has none or its file is gone/damaged.
     */
    public suspend fun localPlan(
        rawId: String,
        requestedQuality: StreamingQuality = StreamingQuality.Original,
        allowLowerQualityFallback: Boolean = true,
    ): LocalPlaybackPlan? = resolveLocalPlan(rawId, requestedQuality, allowLowerQualityFallback, acquireLease = false)?.first

    /** Lookup and eviction protection are one serialized operation; ordinary probes do not pin. */
    public suspend fun acquireLocalPlan(
        rawId: String,
        requestedQuality: StreamingQuality = StreamingQuality.Original,
        allowLowerQualityFallback: Boolean = true,
    ): AndroidLocalPlaybackLease? = resolveLocalPlan(rawId, requestedQuality, allowLowerQualityFallback, acquireLease = true)?.second

    private suspend fun resolveLocalPlan(
        rawId: String,
        requestedQuality: StreamingQuality,
        allowLowerQualityFallback: Boolean,
        acquireLease: Boolean,
    ): Pair<LocalPlaybackPlan, AndroidLocalPlaybackLease?>? {
        if (closed || !awaitReconciled()) return null
        var acquired: AndroidLocalPlaybackLease? = null
        var repairedMissing = false
        try {
            val resolved = withContext(database) {
                if (closed || !engine.isMediaBindingCurrent()) return@withContext null
                val retainedBefore = engine.record(identity(rawId))
                    ?.takeIf { it.state == DownloadState.Complete || it.state == DownloadState.Stale }
                val result = offline.offlinePlaybackPlan(
                    account.providerInstanceId,
                    rawId,
                    wall(),
                    requestedQuality = requestedQuality,
                    allowLowerQualityFallback = allowLowerQualityFallback,
                    legacyCacheQualityUnknown = true,
                )
                if (retainedBefore != null && engine.record(retainedBefore.downloadId)?.state == DownloadState.Interrupted) {
                    engine.prepareManualRetryIfNeeded(retainedBefore.identity, wall())
                    repairedMissing = true
                }
                val plan = (result as? OfflinePlaybackPlanResult.Available)?.plan ?: return@withContext null
                val lease = if (acquireLease) {
                    val token = UUID.randomUUID().toString()
                    localLeases[token] = plan.identity
                    refreshProtection()
                    object : AndroidLocalPlaybackLease {
                        override val plan = plan
                        private val released = java.util.concurrent.atomic.AtomicBoolean(false)
                        override fun close() {
                            if (!released.compareAndSet(false, true) || closed) return
                            scope.launch(database) {
                                if (closed || !engine.isMediaBindingCurrent()) return@launch
                                localLeases.remove(token)
                                refreshProtection()
                                scope.launch { reconcileMyLibrary(allowExpansion = false) }
                            }
                        }
                    }.also { acquired = it }
                } else null
                plan to lease
            }
            if (repairedMissing) {
                scope.launch {
                    publish()
                    onDownloadedChanged(setOf(rawId))
                    scheduleNext()
                }
            }
            return resolved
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
    public suspend fun localTrack(rawId: String): AndroidTrack? = localTracks(setOf(rawId)).singleOrNull()

    public suspend fun localTracks(rawIds: Set<String>): List<AndroidTrack> {
        if (!awaitReconciled()) return emptyList()
        return withContext(database) {
            if (closed || !engine.isMediaBindingCurrent()) return@withContext emptyList()
            val present = engine.records(account.providerInstanceId).mapTo(mutableSetOf()) { it.identity.rawId }
            if (present.isEmpty()) return@withContext emptyList()
            val cache = cache()
            rawIds.mapNotNull { rawId ->
                if (rawId !in present) return@mapNotNull null
                val record = cache.track(rawId)?.record ?: return@mapNotNull null
                AndroidTrack(account.providerInstanceId, rawId, record.title, record.credits.firstOrNull()?.name,
                    record.albumTitle, record.durationMilliseconds, record.artworkKey, albumRawId = record.albumRawId,
                    artistRawId = record.credits.firstNotNullOfOrNull { it.artistRawId },
                    trackGainDb = record.trackGainDb, trackPeak = record.trackPeak)
            }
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
            mutableLacksSpace.value = false
            mutableReachedAccountLimit.value = false
        }
        instances -= this
        reconciled.complete(false)
        scope.cancel()
        closeNetworkAccess()
        CoroutineScope(database).launch {
            scope.coroutineContext[Job]?.join()
            runningTasks.first { it == 0 }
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

    private suspend fun transfer(
        row: DownloadRecord,
        temporary: File,
        authorization: Long?,
        activeTransfer: ActiveTransfer,
    ): Transferred {
        ensureServerNotRejected(authorization)
        if (row.downloadId.value in pausedForWiFi) throw PauseForWiFiException()
        val wireClient = wire ?: throw AndroidDownloadTransferFailure(DomainError.Transport.Cancelled)
        val activeQuality = downloadQuality
        val sourceContainer = withContext(database) {
            if (closed || !engine.isMediaBindingCurrent()) row.expectedContainer
            else cache().track(row.identity.rawId)?.record?.sourceContainer ?: row.expectedContainer
        }
        val resolvedPlan = when (val resolved = wireClient.resolve(PlaybackResolveRequest(
            PlaybackSessionId("download-session:${UUID.randomUUID()}"),
            AttemptId("download-attempt:${UUID.randomUUID()}"),
            ProviderItemId(account.providerInstanceId, row.identity.rawId),
            sourceContainer,
            supportsTranscodingExtension = false,
            deviceProfile = DOWNLOAD_PROFILE,
            legacyPreference = LegacyPlaybackPreference(format = null, maxBitRateKbps = null),
        ).withDownloadQuality(activeQuality))) {
            is PlaybackResolutionResult.Failed -> throw AndroidDownloadTransferFailure(resolved.error)
            is PlaybackResolutionResult.Resolved -> resolved.plan
        }
        val isTranscoded = resolvedPlan.isTranscoded()
        val plan = resolvedPlan.asDownload(withContext(database) { isDulcetServer() })
        val effectiveQuality = if (isTranscoded) activeQuality else DownloadQuality.Original
        val supportsByteRanges = if (!isTranscoded) true else discoverMp3RangesSupported(wireClient)
        withContext(database) {
            ensureServerNotRejected(authorization)
            if (closed || !engine.isMediaBindingCurrent()) throw CancellationException("download controller closed")
            // A song in a format no player knows arrives as another file.
            engine.recordTransferQuality(row.downloadId, effectiveQuality,
                if (sourceContainer == AudioContainer.Other) plan.expectedContainer else sourceContainer)
            if (!supportsByteRanges) engine.clearResumeData(row.downloadId)
        }
        if (row.downloadId.value in pausedForWiFi) throw PauseForWiFiException()
        val resourceAccount = account
        val resource = openTransfer?.invoke(plan)
            ?: AndroidHttpPlaybackResource(resourceAccount, plan,
                requests ?: throw AndroidDownloadTransferFailure(DomainError.Transport.Cancelled)) {
                if (!closed && !AndroidServerIdentity.isRejected(account.providerInstanceId) &&
                    AndroidMediaBindingIdentity.sameAccount(store, resourceAccount, account)) requests else null
            }
        // Enrolled accounts deliberately restart partials at zero in phase 2. A prior declared
        // length is not a cross-address validator, and the next preparation can select a new route.
        val resumable = if (!supportsByteRanges || ConnectionRouteRegistry.isEnrolled(account.normalizedBaseUrl, account.username)) null
        else withContext(database) {
            (engine.resumeDecision(row.downloadId, wall()) as? DownloadResumeDecision.Resume)?.data
        }?.let(::decodeRangeResume)
        return withContext(Dispatchers.IO) {
            val partial = if (temporary.exists()) temporary.length() else 0L
            val resumeAt = resumable?.takeIf { partial in 1 until it }?.let { partial }
            ensureServerNotRejected(authorization)
            if (row.downloadId.value in pausedForWiFi) throw PauseForWiFiException()
            suspend fun checkSpace(response: AndroidPlaybackResponse, total: Long?, offset: Long) = withContext(database) {
                ensureServerNotRejected(authorization)
                response.authorizeRead()
                if (closed || !engine.isMediaBindingCurrent()) throw CancellationException("download controller closed")
                store.database.transaction {
                    if (offset == 0L && row.platformResumeData != null) engine.clearResumeData(row.downloadId)
                    store.database.downloadsQueries.updateDownloadLength(total, row.downloadId.value)
                }
                val available = readAvailableBytes()
                val needed = bytesNeeded(total ?: row.serverSnapshot.sizeBytes, offset)
                if (available != null && needed > freeAfterFloor(available, engine.isManualDownload(row.identity))) {
                    throw NotEnoughSpace()
                }
            }
            // A range makes the server convert the song to its end first, so that the FLAC names its length.
            val convertedLength = if (resumeAt == null && plan.isKeptWhole()) {
                val probe = resource.open(0L, 1L)
                try {
                    val total = when (probe.status) {
                        206 -> probe.headers.contentRange?.trim()?.substringAfter("bytes 0-0/", "")?.toLongOrNull()
                        200 -> (probe.headers.contentLength as? PlaybackContentLength.Exact)?.byteCount
                        else -> null
                    }
                    total?.takeIf { it > 0 }?.also { checkSpace(probe, it, 0L) }
                } finally { probe.close() }
            } else null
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
                    if (row.downloadId.value in pausedForWiFi) throw PauseForWiFiException()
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
            activeTransfer.closeStream = ::closeResponse
            try {
                if (row.downloadId.value in pausedForWiFi) throw PauseForWiFiException()
                if (response.status !in 200..299 || (!continuing && response.status != 200)) {
                    throw AndroidDownloadTransferFailure(when (response.status) {
                        401 -> DomainError.Auth.InvalidCredentials
                        403 -> DomainError.Auth.Forbidden
                        429, 503 -> DomainError.Server.Busy(parseRetryAfterSeconds(response.headers.retryAfter))
                        in 200..299 -> DomainError.Protocol.UnexpectedBinary
                        else -> DomainError.Server.Unknown(response.status)
                    })
                }
                val exact = if (continuing) resumable else (response.headers.contentLength as? PlaybackContentLength.Exact)?.byteCount
                var written = if (continuing) partial else 0L
                checkSpace(response, exact ?: convertedLength, written)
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
                    // Only after truncation can a new length describe this file's prefix.
                    if (!continuing && supportsByteRanges && exact != null && exact > 0) withContext(database) {
                        ensureServerNotRejected(authorization)
                        if (closed || !engine.isMediaBindingCurrent()) throw CancellationException("download controller closed")
                        engine.recordResumeData(row.downloadId, encodeRangeResume(exact), wall())
                    }
                    try {
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            kotlinx.coroutines.currentCoroutineContext().ensureActive()
                            // A closed controller's account is being signed out: stop as a stopped task does.
                            ensureServerNotRejected(authorization)
                            if (closed) throw CancellationException("download controller closed")
                            if (row.downloadId.value in pausedForWiFi) throw PauseForWiFiException()
                            response.authorizeRead()
                            val count = response.input.read(buffer)
                            response.authorizeRead()
                            if (count < 0) break
                            ensureServerNotRejected(authorization)
                            if (closed) throw CancellationException("download controller closed")
                            if (row.downloadId.value in pausedForWiFi) throw PauseForWiFiException()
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
                    ?: if (failure is IOException && !failure.isNoSpaceError()) DomainError.Transport.Unreachable else null
                if (error?.isRouteTransportFailure() == true) response.routeTransportFailure?.invoke()
                throw failure
            } finally {
                activeTransfer.closeStream = null
                closeResponse()
            }
        }
    }

    private suspend fun discoverMp3RangesSupported(wireClient: PlaybackWireClient): Boolean {
        val extensions = openSubsonicExtensions ?: wireClient.readOpenSubsonicExtensionsOrNull()?.also {
            openSubsonicExtensions = it
        }
        return 1 in extensions?.get("dulcetMp3Ranges").orEmpty()
    }

    private suspend fun publish() {
        if (closed) return
        try {
            withContext(database) {
                if (closed || !engine.isMediaBindingCurrent()) return@withContext
                val removed = store.database.deferredRemovals()
                val rows = engine.records(account.providerInstanceId)
                val now = wall()
                val waiting = waitingForWiFiPredicateLocked()
                val hold = spaceHold
                val awayUntil = serverAwayUntil
                fun heldBySpace(row: DownloadRecord): Boolean =
                    hold != null && !waiting(row) && (row.state == DownloadState.Queued ||
                        ((awayUntil == null || now >= awayUntil) && eligibleForSchedule(row, now)))
                synchronized(publicationLock) {
                    if (closed || !engine.isMediaBindingCurrent()) return@synchronized
                    mutableOfflineSettings.value = offline.settings(account.providerInstanceId)
                    mutableOfflineStats.value = offline.stats(account.providerInstanceId, waiting)
                    playableRawIds = rows.filter {
                        it.identity !in removed && (it.state == DownloadState.Complete || it.state == DownloadState.Stale)
                    }.mapTo(mutableSetOf()) { it.identity.rawId }
                    val nonCache = rows.filterNot { engine.isCacheOnly(it.identity) }
                    mutableLacksSpace.value = hold == SpaceHold.DeviceFull && nonCache.any(::heldBySpace)
                    mutableReachedAccountLimit.value = hold == SpaceHold.AccountLimit && nonCache.any(::heldBySpace)
                    mutableStatuses.value = nonCache
                        .sortedBy { it.identity.transcodeProfile == DownloadIdentity.ORIGINAL_PROFILE }
                        .mapNotNull { row ->
                            val isWaiting = waiting(row)
                            val spaceBlocked = heldBySpace(row)
                            if (spaceBlocked && hold == SpaceHold.AccountLimit) return@mapNotNull null
                            val transfer = progress[row.identity.rawId]
                            row.identity.rawId to AndroidDownloadStatus(
                                rawId = row.identity.rawId,
                                state = when {
                                    row.state == DownloadState.Complete -> AndroidDownloadState.Downloaded
                                    row.state == DownloadState.Stale -> AndroidDownloadState.Stale
                                    spaceBlocked -> AndroidDownloadState.WaitingForSpace
                                    row.state == DownloadState.Interrupted -> AndroidDownloadState.Interrupted
                                    isWaiting -> AndroidDownloadState.WaitingForWiFi
                                    row.state == DownloadState.Queued -> AndroidDownloadState.Queued
                                    else -> AndroidDownloadState.Downloading
                                },
                                bytesWritten = if (row.state == DownloadState.Downloading) transfer?.first ?: 0 else row.fileSizeBytes,
                                totalBytes = if (row.state == DownloadState.Downloading) transfer?.second else row.exactByteLength,
                                retryNotBeforeWallClock = row.retryNotBeforeWallClock,
                                needsAttention = row.retryNotBeforeWallClock == Long.MAX_VALUE,
                            )
                        }
                        .toMap()
                    mutableRevision.value += 1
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
        if (closed || !awaitReconciled() || !canDownload.value) return
        val result = whileBound {
            offline.reconcileFromSeenCache(account.providerInstanceId, CREDENTIAL_GENERATION, wall(),
                allowNewDownloads = AndroidLibraryReader.currentFor(account.providerInstanceId)?.automaticDownloadsMayStart == true).also { changes ->
                changes.queued.forEach { cache().pin(CacheItemKind.Track, it.identity.rawId, CachePinReason.Download) }
                changes.removed.forEach { clearMeteredOverrideLocked(it.downloadId) }
                if (changes.removed.isNotEmpty()) enospcHoldUntil = null
            }
        } ?: return
        result.removed.forEach { tasks.cancel(it.downloadId.value) }
        publish()
        if (result.removed.isNotEmpty()) onDownloadedChanged(result.removed.mapTo(mutableSetOf()) { it.identity.rawId })
        scheduleNext()
        if (allowExpansion && whileBound { offline.hydratesDownloadDetails(account.providerInstanceId) } == true &&
            expansionRunning.compareAndSet(false, true)
        ) {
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
                val needsPlaylistIndex = whileBound {
                    offline.needsAutomaticPlaylistIndex(account.providerInstanceId) ||
                        (offline.playlistDownloadIntents(account.providerInstanceId).containsValue(true) &&
                            store.database.seenCacheQueries.selectList(
                                account.providerInstanceId, canonicalListKey("getPlaylists", emptyMap()),
                            ).executeAsOneOrNull() == null)
                } == true
                if (needsPlaylistIndex) session.reader.rereadList(LibraryQuery.Playlists)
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
        if (!awaitReconciled() || closed || !canDownload.value) return
        val result = whileBound {
            if (!enabled) enospcHoldUntil = null
            offline.setAutomaticDownloadsEnabled(account.providerInstanceId, enabled).also { changes ->
                changes.removed.forEach { clearMeteredOverrideLocked(it.downloadId) }
            }
        } ?: return
        result.removed.forEach { tasks.cancel(it.downloadId.value) }
        if (enabled) reconcileMyLibrary() else {
            publish()
            onDownloadedChanged(result.removed.mapTo(mutableSetOf()) { it.identity.rawId })
            if (result.removed.isNotEmpty() || spaceHold != null) scheduleNext()
        }
    }

    public suspend fun setCacheBudgetBytes(bytes: Long) {
        if (!awaitReconciled() || closed) return
        val removed = whileBound {
            enospcHoldUntil = null
            trimArtworkBeforeWrite(budgetBytesOverride = bytes)
            offline.setCacheBudgetBytes(account.providerInstanceId, bytes)
        } ?: return
        publish()
        onDownloadedChanged(removed.mapTo(mutableSetOf()) { it.identity.rawId })
        if (spaceHold != null) scheduleNext()
    }

    /** True only after a reconciled, live controller has completed and published the clear. */
    public suspend fun clearStreamCache(): Boolean {
        if (closed || !awaitReconciled() || closed) return false
        val removed = whileBound {
            enospcHoldUntil = null
            trimArtworkBeforeWrite(clear = true)
            offline.clearCache(account.providerInstanceId)
        } ?: return false
        publish()
        if (closed) return false
        onDownloadedChanged(removed.mapTo(mutableSetOf()) { it.identity.rawId })
        if (spaceHold != null) scheduleNext()
        return true
    }

    /** Protect current and next prepared files from cache eviction or Clear Cache. */
    public fun setProtectedRawIds(rawIds: Set<String>) {
        if (closed) return
        val next = rawIds.toSet()
        scope.launch(database) {
            if (closed || next == protectedRawIds) return@launch
            val released = protectedRawIds - next
            protectedRawIds = next
            refreshProtection()
            scope.launch {
                publish()
                if (released.isNotEmpty()) reconcileMyLibrary(allowExpansion = false)
            }
        }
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

    /** Download was tapped for a song that was asked for before, alone or with its playlist. */
    private fun startOverLocked(identity: DownloadIdentity) {
        val priorState = engine.record(identity)?.state
        val row = engine.prepareManualRetryIfNeeded(identity, wall()) ?: return
        if (row.state == DownloadState.Queued &&
            priorState in setOf(DownloadState.Interrupted, DownloadState.Complete, DownloadState.Stale)
        ) clearMeteredOverrideLocked(row.downloadId)
    }

    private fun authorizeMeteredDownloadLocked(row: DownloadRecord) {
        if (row.state !in setOf(DownloadState.Queued, DownloadState.Interrupted, DownloadState.Downloading) ||
            engine.isCacheOnly(row.identity)
        ) return
        store.database.libraryDepthQueries.putEntry(
            account.providerInstanceId, METERED_DOWNLOAD_CATEGORY, row.downloadId.value, "1", wall(),
        )
    }

    private fun hasMeteredOverrideLocked(downloadId: String): Boolean =
        store.database.libraryDepthQueries.selectEntry(
            account.providerInstanceId, METERED_DOWNLOAD_CATEGORY, downloadId,
        ).executeAsOneOrNull() == "1"

    private fun meteredDownloadIdentifiersLocked(): Set<String> =
        store.database.libraryDepthQueries.selectEntryIDs(
            account.providerInstanceId, METERED_DOWNLOAD_CATEGORY, "1",
        ).executeAsList().toHashSet()

    private fun clearMeteredOverrideLocked(downloadId: DownloadId) {
        store.database.libraryDepthQueries.deleteEntry(
            account.providerInstanceId, METERED_DOWNLOAD_CATEGORY, downloadId.value,
        )
    }

    private fun waitingForWiFiPredicateLocked(
        overrides: Set<String>? = null,
    ): (DownloadRecord) -> Boolean {
        if (allowDownloadsOnCurrentNetwork) return { false }
        val activeOverrides = overrides ?: meteredDownloadIdentifiersLocked()
        return { row ->
            row.downloadId.value !in activeOverrides &&
                !activeTransfers.containsKey(row.downloadId.value) &&
                row.state in setOf(DownloadState.Queued, DownloadState.Interrupted, DownloadState.Downloading) &&
                !engine.isRetryExhausted(row) &&
                !engine.isCacheOnly(row.identity)
        }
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
                DownloadIdentity(
                    account.providerInstanceId,
                    plan.itemId.rawId,
                    streamCacheProfile(plan.expectedContainer, plan.streamCacheQuality()),
                ),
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
        data class Start(val downloadId: String, val allowMetered: Boolean) : Schedule
        data class Wake(val wallClockMilliseconds: Long, val allowMetered: Boolean, val wakeUnmetered: Boolean = false) : Schedule
        data class WakeUnmetered(val meteredRetryAt: Long?) : Schedule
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
        internal fun downloadAccessChanged(serverId: String, allowed: Boolean) {
            instances.filter { it.providerInstanceId == serverId && !it.closed }.forEach { controller ->
                if (!controller.mutableCanDownload.compareAndSet(!allowed, allowed)) return@forEach
                if (allowed) controller.scope.launch { controller.reconcileMyLibrary() }
                else controller.pauseActiveTransfers(emptySet())
            }
        }
        internal fun resumeAfterRejection(serverId: String) {
            instances.filter { it.providerInstanceId == serverId && !it.closed }.forEach { controller ->
                controller.scope.launch { controller.scheduleNext() }
            }
        }
        internal fun notifyMyLibraryChanged(serverId: String) {
            instances.filter { it.providerInstanceId == serverId && !it.closed }.forEach { controller ->
                controller.scope.launch { controller.reconcileMyLibrary() }
            }
        }
        const val CREDENTIAL_GENERATION = 1L
        const val UNKNOWN_LENGTH_RESERVATION_BYTES = 512L * 1024 * 1024
        const val DISK_BUDGET_CEILING_BYTES = 10L * 1024 * 1024 * 1024
        /** Free space left to the device for downloads somebody asked for (spec §14.6). */
        const val DISK_FREE_FLOOR_BYTES = 256L * 1024 * 1024
        /** Free space left to the device for songs that load by themselves (spec §14.6). */
        const val AUTOMATIC_FREE_FLOOR_BYTES = 2L * 1024 * 1024 * 1024
        const val SPACE_RECHECK_INTERVAL_MS = 60_000L
        /** The size the offline policy pins for a downloaded song (spec §28, revision 104). */
        const val PINNED_COVER_PIXELS = 256
        const val COVER_WAIT_MILLISECONDS = 30_000L
        const val PROGRESS_STEP_BYTES = 256L * 1024
        const val STORED_FILES_VERIFICATION_INTERVAL_MS = 10L * 60_000L
        private const val METERED_DOWNLOAD_CATEGORY = "download.meteredOverride"

        /** Free bytes on [root]'s volume, or null when the filesystem can't say. */
        internal fun readAvailableSpaceBytes(root: File): Long? {
            root.mkdirs()
            return try { StatFs(root.path).availableBytes } catch (_: RuntimeException) { null }
        }

        private val DOWNLOAD_PROFILE = PlaybackDeviceProfile("Dulcet download", "Android", 1_411_200, 320_000,
            listOf(DirectPlayAudioProfile(PLAYABLE_CONTAINERS, listOf("mp3", "aac", "flac", "opus", "vorbis", "pcm"), maxAudioChannels = 8)),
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

private class NotEnoughSpace : Exception()

private class PauseForWiFiException : IOException("paused for unmetered network")

internal fun Throwable.isNoSpaceError(): Boolean = generateSequence(this) { it.cause }.any {
    it is android.database.sqlite.SQLiteFullException ||
    (it is android.system.ErrnoException && it.errno == android.system.OsConstants.ENOSPC) ||
        it.message?.let { m -> m.contains("ENOSPC", ignoreCase = true) || m.contains("No space left on device", ignoreCase = true) } == true
}

private fun RemotePlaybackWirePlan.streamCacheQuality(): StreamingQuality = when (val decision = transcode) {
    PlaybackWireTranscodeDecision.DirectPlay -> StreamingQuality.Original
    is PlaybackWireTranscodeDecision.LegacyHint ->
        decision.maxBitRateKbps?.let { cap -> StreamingQuality.entries.firstOrNull { it.maxBitRateKbps == cap } }
            ?: StreamingQuality.Original
    is PlaybackWireTranscodeDecision.Transcoded ->
        resolutionRequest.legacyPreference.maxBitRateKbps?.let { cap ->
            StreamingQuality.entries.firstOrNull { it.maxBitRateKbps == cap }
        } ?: StreamingQuality.Original
}

/** A transfer that failed for a reason the core has a word for. Carries no URL. */
internal class AndroidDownloadTransferFailure(val error: DomainError) : IOException("download transfer failed")


/** Fixed stripes avoid retaining one lock per historical download. Keys remain opaque IDs. */
private object AndroidDownloadWriters {
    private val stripes = Array(32) { Mutex() }
    fun forId(id: String): Mutex = stripes[(id.hashCode() and Int.MAX_VALUE) % stripes.size]
}
