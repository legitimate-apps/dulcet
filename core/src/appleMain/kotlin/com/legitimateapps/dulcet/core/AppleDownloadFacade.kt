package com.legitimateapps.dulcet.core

import okio.Path
import okio.Path.Companion.toPath
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.cash.sqldelight.db.SqlDriver
import com.legitimateapps.dulcet.database.DulcetDatabase
import platform.Foundation.NSFileManager
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.NSData
import platform.Foundation.NSMutableData
import platform.posix.memcpy
import kotlin.time.Duration.Companion.milliseconds

/** Synchronous cancellation handle for one exported download preparation operation. */
public interface AppleDownloadOperation {
    public fun cancel()
}

/** Closed result of relaunch reconciliation. All identifiers remain opaque strings. */
public class AppleDownloadReconciliationOutcomeDto internal constructor(
    public val taskIdentifiersToCancel: List<String>,
    public val interruptedDownloadIdentifiers: List<String>,
    public val recoveredDownloadIdentifiers: List<String>,
    public val errorKind: String?,
    public val missingFileRawIds: List<String> = emptyList(),
)

/** Result of verifying complete/stale downloaded and cached files on disk. */
public class AppleStoredFilesVerificationOutcomeDto internal constructor(
    public val missingDownloadIdentifiers: List<String>,
    public val missingFileRawIds: List<String>,
    public val removedCacheDownloadIdentifiers: List<String>,
    public val errorKind: String?,
)

/** Result of removing explicit downloads through the core offline ownership path. */
public class AppleDownloadRemovalOutcomeDto internal constructor(
    public val taskIdentifiersToCancel: List<String>,
    public val removedRawIds: List<String>,
    public val retainedByAutomaticRawIds: List<String>,
    public val deferredProtectedRawIds: List<String>,
    public val errorKind: String?,
)

/** A complete, signed request ready for the platform-owned URLSession executor. */
public class ApplePreparedDownloadDto internal constructor(
    public val downloadIdentifier: String,
    public val rawId: String,
    public val url: String,
    public val hostHeader: String?,
    public val temporaryFilePath: String,
    public val routeBaseUrl: String = "",
    public val routeGeneration: Long = -1,
    public val routeAttemptGeneration: Long = -1,
    public val isExplicit: Boolean = true,
    public val isTranscoded: Boolean = false,
    public val allowsResume: Boolean = true,
    public val authorization: String? = null,
    public val rangeHeader: String? = null,
) {
    override fun toString(): String = "ApplePreparedDownloadDto(<redacted>)"
}

/** Exactly one of [prepared], [terminalState], and [errorKind] is populated. */
public class AppleDownloadPreparationOutcomeDto internal constructor(
    public val prepared: ApplePreparedDownloadDto?,
    /** `downloaded`, `queued`, `waitingForWiFi`, `failed`, or null. */
    public val terminalState: String?,
    public val errorKind: String?,
    public val retryNotBeforeWallClock: Long?,
    public val retryExhausted: Boolean = false,
    public val failedRawId: String? = null,
)

/** Closed result after the platform executor has closed and delivered its response body. */
public class AppleDownloadPromotionOutcomeDto internal constructor(
    public val state: String,
    public val exactByteLength: Long,
    public val errorKind: String?,
    public val retryExhausted: Boolean = false,
)

/** Resume data remains opaque to the core and the platform. */
public class AppleDownloadResumeOutcomeDto internal constructor(
    public val data: NSData?,
    public val restartFromZero: Boolean,
    public val errorKind: String?,
)

/** Opaque wrapper around a core-owned, revalidated local playback plan. */
public class AppleLocalPlaybackPlanDto internal constructor(
    internal val corePlan: LocalPlaybackPlan,
    /** The file is the stream cache's recording, not a download the person asked for. */
    public val isStreamCache: Boolean = false,
) {
    public val downloadIdentifier: String get() = corePlan.downloadId.value
    public val cachedQuality: String? get() = parseStreamCacheQuality(corePlan.identity.transcodeProfile)?.wireName
    public val rawId: String get() = corePlan.identity.rawId
    public val expectedContainer: String get() = corePlan.container.name
    public val exactByteLength: Long get() = corePlan.exactByteLength
    public val filePath: String get() = corePlan.absolutePath
    public val deliveredCodec: String? get() = corePlan.deliveredCodec
    /** Delivered transcode cap in kbps, or -1 for an original (untranscoded) file. */
    public val deliveredBitRateKbps: Int get() = corePlan.deliveredBitRateKbps ?: -1

    override fun toString(): String = "AppleLocalPlaybackPlanDto(<local-file>)"
}

/** Stored container, codec and bitrate of a completed download without opening its file. */
public class AppleDownloadFormatDto internal constructor(
    public val container: String,
    public val codec: String?,
    /** Delivered transcode cap in kbps, or -1 for an original file. */
    public val bitRateKbps: Int,
)

public class AppleLocalPlaybackPlanOutcomeDto internal constructor(
    public val plan: AppleLocalPlaybackPlanDto?,
    /** `notDownloaded`, `missingFile`, `invalidFile`, or null. */
    public val unavailableKind: String?,
    public val errorKind: String?,
)

public class AppleDownloadStatusOutcomeDto internal constructor(
    /** `notDownloaded`, `queued`, `waitingForWiFi`, `downloading`, `interrupted`, `failed`, `missingFile`, `downloaded`, or `stale`. */
    public val state: String,
    public val errorKind: String?,
    public val retryNotBeforeWallClock: Long?,
    public val retryExhausted: Boolean = false,
)

public class AppleDownloadAccountRemovalOutcomeDto internal constructor(
    public val errorKind: String?,
)

public class AppleDownloadFileTargetOutcomeDto internal constructor(
    public val temporaryFilePath: String?,
    public val rawId: String?,
    public val errorKind: String?,
)

public class AppleOfflineLibraryHydrationDto internal constructor(
    public val enabled: Boolean,
    public val albumIds: List<String>,
    public val trackIds: List<String>,
    public val playlistIds: List<String>,
)

/**
 * Whether My Library's reconcile would change anything now, decided off the main thread
 * ([AppleDownloadClient.planMyLibraryReconcile]). [needsReconcile] is true whenever the plan could
 * not tell, so the caller falls back to [AppleDownloadClient.reconcileMyLibrary]. [hydration] is
 * what [AppleDownloadClient.missingAutomaticDownloadDetails] would answer, or null when unknown.
 */
public class AppleMyLibraryReconcilePlanDto internal constructor(
    public val needsReconcile: Boolean,
    public val hydration: AppleOfflineLibraryHydrationDto?,
)

public class AppleOfflineLibraryStorageDto internal constructor(
    public val automaticDownloadsEnabled: Boolean,
    public val cacheBudgetBytes: Long,
    public val downloadBytes: Long,
    public val cacheBytes: Long,
    public val artworkBytes: Long,
    public val queuedAutomaticCount: Int,
    public val completedAutomaticCount: Int,
    public val errorKind: String?,
    public val waitingForWiFiAutomaticCount: Int = 0,
    public val automaticOnlyCount: Int = 0,
    public val automaticOnlyBytes: Long = 0,
)

/** One playlist's download for its page (spec §14.5.2). */
public class ApplePlaylistDownloadDto internal constructor(
    public val wanted: Boolean,
    public val automatic: Boolean,
    public val songCount: Int,
    public val downloadedCount: Int,
    public val pendingCount: Int,
    public val songsKnown: Boolean,
    public val errorKind: String?,
    public val waitingForWiFiCount: Int = 0,
    public val failedCount: Int = 0,
)

public class AppleDownloadedTrackAssetDto internal constructor(
    public val rawId: String,
    public val artist: String?,
    public val title: String?,
    public val artworkKey: String?,
    public val trackArtworkKey: String? = null,
)

public class AppleOfflineLibraryChangeDto internal constructor(
    public val taskIdentifiersToCancel: List<String>,
    public val hasChanges: Boolean,
    public val errorKind: String?,
)

/** Server address and username of an account, as its library was read; never a password. */
public class AppleSavedPrincipalDto internal constructor(public val serverUrl: String, public val username: String)

/** Binding-only access never constructs an authenticated client or performs a network request. */
public object AppleMediaBindingClient {
    /** Reads durable rows without acquiring or changing a media binding. Negative means unavailable. */
    public fun downloadCount(databaseName: String, providerInstanceId: String): Int = try {
        val opened = DulcetDriverFactory(databaseName = databaseName).openDulcetDatabase()
        try {
            val retentions = opened.database.offlineLibraryQueries.selectServerRetentions(providerInstanceId)
                .executeAsList().associateBy { it.raw_id to it.transcode_profile }
            opened.database.downloadsQueries.selectDownloadItemsForServer(providerInstanceId).executeAsList()
                .filter { row ->
                    val retention = retentions[row.raw_id to row.transcode_profile]
                    retention == null || retention.explicit_download == 1L || retention.automatic_download == 1L
                }.map { it.raw_id }.distinct().size
        } finally { opened.close() }
    } catch (_: Throwable) { -1 }

    /** Counts unsent favourites, ratings, playlist edits, wishes and plays directly from the database. Negative means unavailable. */
    public fun pendingChangeCount(databaseName: String, providerInstanceId: String): Long = try {
        val opened = DulcetDriverFactory(databaseName = databaseName).openDulcetDatabase()
        try {
            val mutations = opened.database.protectedReservedDataQueries
                .selectPendingMutations(providerInstanceId).executeAsList().size.toLong()
            val wishes = opened.database.wishlistQueries.countPending(providerInstanceId).executeAsOne()
            val now = (platform.Foundation.NSDate().timeIntervalSince1970 * 1000).toLong()
            val plays = PersistentScrobbleOutbox(opened.database, OutboxWallClock { now })
                .pending(ServerId(providerInstanceId)).size.toLong()
            mutations + wishes + plays
        } finally { opened.close() }
    } catch (_: Throwable) { -1L }

    public fun retiringDownloads(databaseName: String, providerInstanceId: String): List<String>? = try {
        val opened = DulcetDriverFactory(databaseName = databaseName).openDulcetDatabase()
        try { opened.database.downloadsQueries.retiringDownloads(providerInstanceId).executeAsList() }
        finally { opened.close() }
    } catch (_: Throwable) { null }

    public fun deleteRetiredFiles(downloadRootPath: String, names: List<String>): Boolean = try {
        DownloadFileStore(downloadRootPath, okio.FileSystem.SYSTEM).deleteRetiredFiles(names)
    } catch (_: Throwable) { false }

    /** The caller retires playback and every writer before invoking this account-scoped removal. */
    public fun removeAccountData(databaseName: String, downloadRootPath: String, providerInstanceId: String,
        timeoutMillis: Long, deferFiles: Boolean): Boolean = withPolicy(databaseName, downloadRootPath) { policy ->
        policy.removeAccountData(providerInstanceId, timeoutMillis.milliseconds, deferFiles)
        true
    }

    public fun acceptServerIdentity(databaseName: String, providerInstanceId: String, identity: String): Boolean = try {
        val opened = DulcetDriverFactory(databaseName = databaseName).openDulcetDatabase()
        try {
            val store = ServerIdentityStore(opened.database)
            val replacement = opened.database.transactionWithResult {
                val replacement = ServerIdentityPolicy.isReplacement(store.read(providerInstanceId), identity)
                // Retire old callbacks before publishing a different durable lineage. A failed
                // persistence attempt remains closed until a later explicit accepted negotiation.
                if (replacement) AppleLibraryReaderIdentityAuthorization.capture(databaseName, providerInstanceId).reject()
                store.accept(providerInstanceId, identity)
                replacement
            }
            AppleLibraryReaderIdentityAuthorization.accept(databaseName, providerInstanceId, replacement)
            true
        }
        finally { opened.close() }
    } catch (_: Throwable) { false }

    public fun accountRowCount(databaseName: String, providerInstanceId: String): Long = try {
        val opened = DulcetDriverFactory(databaseName = databaseName).openDulcetDatabase()
        try {
            val count = opened.database.serverDataQueries.countRowsForServer(providerInstanceId).executeAsOne().sum ?: -1L
            // Older staged replacements left this entry on cancellation.
            if (count > 0) opened.database.libraryDepthQueries.deleteEntry(providerInstanceId, SERVER_IDENTITY_CATEGORY, "replacement")
            count
        }
        finally { opened.close() }
    } catch (_: Throwable) { -1L }

    public fun acceptedServerIdentity(databaseName: String, providerInstanceId: String): String? = try {
        val opened = DulcetDriverFactory(databaseName = databaseName).openDulcetDatabase()
        try { ServerIdentityStore(opened.database).read(providerInstanceId) } finally { opened.close() }
    } catch (_: Throwable) { null }

    /** Whose library the database holds under [providerInstanceId], for an account whose Keychain entry is gone. */
    public fun savedPrincipal(databaseName: String, providerInstanceId: String): AppleSavedPrincipalDto? = try {
        val opened = DulcetDriverFactory(databaseName = databaseName).openDulcetDatabase()
        try {
            opened.database.seenCacheQueries.selectBinding(providerInstanceId).executeAsOneOrNull()
                ?.let { AppleSavedPrincipalDto(it.normalized_base_url, it.username) }
                ?: opened.database.libraryDepthQueries.selectEntry(providerInstanceId, MEDIA_BINDING_CATEGORY, MEDIA_BINDING_KEY)
                    .executeAsOneOrNull()?.let(::mediaBindingPrincipal)
                    ?.let { (serverUrl, username) -> AppleSavedPrincipalDto(serverUrl, username) }
        } finally { opened.close() }
    } catch (_: Throwable) { null }

    /** Saved metadata only fills an empty store; learned instance lineage is authoritative. */
    public fun seedServerIdentity(databaseName: String, providerInstanceId: String, identity: String): Boolean = try {
        val opened = DulcetDriverFactory(databaseName = databaseName).openDulcetDatabase()
        try {
            val store = ServerIdentityStore(opened.database)
            opened.database.transaction {
                if (store.read(providerInstanceId).isEmpty()) store.accept(providerInstanceId, identity)
            }
            true
        } finally { opened.close() }
    } catch (_: Throwable) { false }

    /** Opens a read/adoption context without acquiring a replacement binding or touching files. */
    public fun adoptAuthenticatedAccount(
        databaseName: String,
        downloadRootPath: String,
        previous: PlaybackEndpointAccount,
        confirmed: PlaybackEndpointAccount,
    ): Boolean = withPolicy(databaseName, downloadRootPath) { it.adoptAuthenticatedAccount(previous, confirmed) }

    public fun isSameMediaBinding(
        databaseName: String,
        downloadRootPath: String,
        first: PlaybackEndpointAccount,
        second: PlaybackEndpointAccount,
    ): Boolean = withPolicy(databaseName, downloadRootPath) { it.isSameMediaBinding(first, second) }

    /**
     * Establishes a fresh namespace for a typed account change without saved-credential proof.
     * Native playback and download executors must be retired before this scoped replacement.
     */
    public fun replaceUnconfirmedAccount(
        databaseName: String,
        downloadRootPath: String,
        confirmed: PlaybackEndpointAccount,
    ): Boolean {
        if (!MediaBindingIdentity.isValidAccount(confirmed)) return false
        return withPolicy(databaseName, downloadRootPath) { policy ->
            policy.bindMedia(DownloadMediaBinding(
                confirmed.providerInstanceId, confirmed.normalizedBaseUrl, confirmed.username,
            ), forceReplacement = true)
            true
        }
    }

    private fun withPolicy(databaseName: String, downloadRootPath: String, action: (DownloadPolicyEngine) -> Boolean): Boolean = try {
        require(databaseName.isNotBlank() && downloadRootPath.isNotBlank())
        val opened = DulcetDriverFactory(databaseName = databaseName).openDulcetDatabase()
        try {
            action(DownloadPolicyEngine(opened.database, DownloadFileStore(downloadRootPath, okio.FileSystem.SYSTEM),
                keepsResumeDataInFiles = true))
        } finally {
            // A close error cannot undo a committed account removal.
            runCatching { opened.close() }
        }
    } catch (_: Throwable) { false }
}

/**
 * Objective-C-compatible facade over the durable download policy.
 *
 * The platform owns URLSession and file delivery. Every public method catches all failures, returns
 * closed DTOs, and never permits a Kotlin exception or credential-bearing diagnostic to cross.
 */
public class AppleDownloadClient(
    private val account: PlaybackEndpointAccount,
    private val databaseName: String,
    private val downloadRootPath: String,
) {
    private val scope: CoroutineScope = MainScope()
    private var database: DulcetDatabaseStore? = null
    private var engine: DownloadPolicyEngine? = null
    private var offline: OfflineLibraryPolicy? = null
    private var wireClient: PlaybackWireClient? = null
    private var requestClient: AuthenticatedEndpointClient? = null
    private var reconciled = false
    private var closed = false
    private var initializationFailed = false
    private val downloadAccess get() = database?.let { DownloadAccess(it.database.libraryDepthQueries, account.providerInstanceId) }
    public val canDownload: Boolean get() = identityAuthorization.downloadChecks.allowed.value ?: downloadAccess?.allowed() ?: true

    public fun rememberDownloadAccess(allowed: Boolean) {
        downloadAccess?.remember(allowed)
        identityAuthorization.downloadChecks.answered(allowed)
    }

    public val isDulcetServer: Boolean get() = ServerIdentityPolicy.isDulcetServer(acceptedServerIdentity.orEmpty())

    private var bindingPurgedDownloadIds = emptySet<DownloadId>()
    // My Library's planner: reads only, on its own connection, on its own serial lane, so a
    // library page arriving never reads or writes SQLite on the main thread. Touched only on
    // [plannerLane].
    private val plannerLane = Dispatchers.Default.limitedParallelism(1)
    private var plannerDriver: SqlDriver? = null
    private var planner: OfflineLibraryReconcilePlanner? = null
    private var plannerClosed = false
    private var downloadQuality: DownloadQuality = DownloadQuality.Original
    private var openSubsonicExtensions: Map<String, Set<Int>>? = null
    private val identityAuthorization = AppleLibraryReaderIdentityAuthorization.capture(databaseName, account.providerInstanceId)
    private var identityRejected: Boolean
        get() = identityAuthorization.currentToken() == null
        set(value) { if (value) identityAuthorization.reject() }
    private data class VerifiedIdentityConnection(
        val connectionsVersion: Long,
        val topologyGeneration: Long,
        val routeBaseUrl: String?,
        val routeGeneration: Long?,
        val authorizationToken: Long?,
    )
    private var verifiedIdentityConnection: VerifiedIdentityConnection? = null
    internal var identityValidator: (suspend () -> DomainError?)? = null

    /** A known replacement stays closed until account negotiation constructs a new client. */
    public fun rejectServerIdentity() {
        verifiedIdentityConnection = null
        identityRejected = true
    }

    /** False once the server's identity was rejected, also after a later one was accepted: that needs a new client. */
    public val isServerIdentityAccepted: Boolean get() = !identityRejected

    /** Sets the download quality applied to transfers that start afterwards; finished downloads stay as they are. */
    public fun setDownloadQuality(qualityWireName: String) {
        downloadQuality = DownloadQuality.decode(qualityWireName)
    }

    /** Stored format of a completed download without opening its file on disk. */
    public fun downloadedFormat(rawId: String): AppleDownloadFormatDto? = try {
        requireReconciled()
        val policy = requireNotNull(engine)
        val record = policy.record(originalIdentity(rawId))
        if (record == null || policy.isCacheOnly(record.identity) ||
            (record.state != DownloadState.Complete && record.state != DownloadState.Stale)
        ) {
            null
        } else {
            AppleDownloadFormatDto(
                container = record.expectedContainer.name,
                codec = record.deliveredCodec,
                bitRateKbps = record.deliveredBitRateKbps ?: -1,
            )
        }
    } catch (_: Throwable) { null }

    /** Whether an interrupted transfer for [downloadIdentifier] may keep and reuse byte-range resume data. */
    public fun allowsResume(downloadIdentifier: String): Boolean = try {
        requireReconciled()
        val row = requireNotNull(engine).record(DownloadId(downloadIdentifier)) ?: return false
        val transcoded = row.transferQuality?.let(DownloadQuality::fromWireName)?.maxBitRateKbps != null
        !transcoded || mp3RangesSupported()
    } catch (_: Throwable) { false }

    private fun mp3RangesSupported(): Boolean =
        1 in openSubsonicExtensions?.get("dulcetMp3Ranges").orEmpty()

    private suspend fun discoverExtensions(): Map<String, Set<Int>>? {
        openSubsonicExtensions?.let { return it }
        return requireNotNull(wireClient).readOpenSubsonicExtensionsOrNull()?.also {
            openSubsonicExtensions = it
        }
    }

    public fun canStartDownload(downloadIdentifier: String): Boolean = try {
        val policy = requireNotNull(engine)
        val row = policy.record(DownloadId(downloadIdentifier))
        canDownload && row != null && row.identity.serverId == account.providerInstanceId &&
            row.state == DownloadState.Downloading && !policy.isCacheOnly(row.identity)
    } catch (_: Throwable) { false }

    public fun releasePreparedDownload(downloadIdentifier: String) {
        try {
            val policy = requireNotNull(engine)
            val row = policy.record(DownloadId(downloadIdentifier)) ?: return
            if (row.identity.serverId == account.providerInstanceId && row.state == DownloadState.Downloading) {
                policy.pauseForUnmeteredNetwork(row.downloadId, null, row.updatedAtWallClock)
            }
        } catch (_: Throwable) { }
    }

    public fun ownsDownloadTask(downloadIdentifier: String): Boolean = try {
        database?.database?.downloadsQueries?.selectDownloadById(downloadIdentifier)
            ?.executeAsOneOrNull()?.server_id == account.providerInstanceId
    } catch (_: Throwable) { false }

    /** Legacy opaque resume URLs must never dial the retired HTTP ownership anchor. */
    public fun allowsRestoredRequest(url: String): Boolean = try {
        if (!ConnectionRouteRegistry.isEnrolled(account.normalizedBaseUrl, account.username)) true
        else ConnectionRouteRegistry.savedRouteLease(account.normalizedBaseUrl, account.username, url) != null
    } catch (_: Throwable) { false }

    public fun isRestoredRequestOnCurrentRoute(url: String): Boolean = try {
        val selection = ConnectionRouteRegistry.selectionFor(account.normalizedBaseUrl, account.username)
        if (!selection.enrolled) true
        else selection.lease?.let { ConnectionResourcePolicy.resolve(it.baseUrl, url) != null } == true
    } catch (_: Throwable) { false }

    public fun matchesAccountAddress(url: String): Boolean = try {
        if (ConnectionRouteRegistry.isEnrolled(account.normalizedBaseUrl, account.username)) {
            ConnectionRouteRegistry.savedRouteLease(account.normalizedBaseUrl, account.username, url) != null
        } else {
            val anchor = canonicalConnectionBase(account.normalizedBaseUrl, allowHttp = true)
            ConnectionResourcePolicy.resolve(anchor, url) != null
        }
    } catch (_: Throwable) { false }

    public fun matchesInterruptedDownload(downloadIdentifier: String, credentialGeneration: Long, routeBaseUrl: String): Boolean = try {
        requireReconciled()
        val policy = requireNotNull(engine)
        val row = policy.record(DownloadId(downloadIdentifier)) ?: return false
        val base = if (connectionsEnrolled) {
            restoredRequestRouteBase(routeBaseUrl) ?: return false
        } else account.normalizedBaseUrl
        row.identity.serverId == account.providerInstanceId && row.credentialGeneration == credentialGeneration &&
            row.state == DownloadState.Interrupted && !policy.isCacheOnly(row.identity) &&
            MediaBindingIdentity.sameEndpoint(base, routeBaseUrl)
    } catch (_: Throwable) { false }

    public val acceptedServerIdentity: String?
        get() = try {
            database?.database?.let { ServerIdentityStore(it).read(account.providerInstanceId).takeIf(String::isNotBlank) }
        } catch (_: Throwable) { null }

    public fun restoredDownloadMatchesCredentials(downloadIdentifier: String, credentialGeneration: Long): Boolean = try {
        requireReconciled()
        val row = requireNotNull(engine).record(DownloadId(downloadIdentifier)) ?: return false
        row.credentialGeneration == credentialGeneration
    } catch (_: Throwable) { false }

    public fun restoredRequestRouteBase(url: String): String? = try {
        if (!ConnectionRouteRegistry.isEnrolled(account.normalizedBaseUrl, account.username)) null
        else ConnectionRouteRegistry.savedRouteLease(account.normalizedBaseUrl, account.username, url)?.baseUrl
    } catch (_: Throwable) { null }

    public fun restoredRequestRouteGeneration(url: String): Long = try {
        ConnectionRouteRegistry.savedRouteLease(account.normalizedBaseUrl, account.username, url)?.generation ?: -1
    } catch (_: Throwable) { -1 }

    public fun evaluateRestoredRedirect(
        sourceUrl: String,
        proposedUrl: String,
        redirectsAlreadyFollowed: Int,
    ): ApplePlaybackRedirectDecisionDto {
        if (ConnectionRouteRegistry.isEnrolled(account.normalizedBaseUrl, account.username)) {
            val lease = ConnectionRouteRegistry.savedRouteLease(account.normalizedBaseUrl, account.username, sourceUrl)
                ?: return ApplePlaybackRedirectDecisionDto("reject", emptyList())
            if (ConnectionResourcePolicy.resolve(lease.baseUrl, proposedUrl) == null) {
                return ApplePlaybackRedirectDecisionDto("reject", emptyList())
            }
        }
        return evaluateRedirect(sourceUrl, proposedUrl, redirectsAlreadyFollowed)
    }

    public fun nextDownloadWork(): Long = try {
        requireReconciled()
        requireNotNull(database).database.downloadsQueries.nextDownloadWork(account.providerInstanceId)
            .executeAsOneOrNull()?.let { maxOf(serverNotBefore, it.retry_not_before_wall_clock ?: 0L) } ?: Long.MAX_VALUE
    } catch (_: Throwable) { Long.MAX_VALUE }

    /** Whether a song that may use mobile data has its turn at [boundary]. */
    public fun canCheckOnCellular(allowAll: Boolean, boundary: Long): Boolean = try {
        requireReconciled()
        requireNotNull(database).database.downloadsQueries
            .runnableDownload(account.providerInstanceId, boundary.coerceIn(clock(), Long.MAX_VALUE - 1), if (allowAll) 1L else 0L, METERED_DOWNLOAD_CATEGORY)
            .executeAsOneOrNull() != null
    } catch (_: Throwable) { false }

    private var lastDelivery: Long? = null
    private var probeNotBefore = 0L
    public var requestedNotBefore: Long = 0
        private set
    public val serverNotBefore: Long get() = maxOf(probeNotBefore, requestedNotBefore)

    public var unavailableAttempts: Int = 0
        private set

    /** The server answers and its songs don't arrive. Then only a song that does ends the growing waits. */
    public var songsFail: Boolean = false
        private set

    internal var clock: () -> Long = { wallClockNow() }

    public fun restoreServerWait(attempts: Int, notBefore: Long, requested: Long, songsFail: Boolean) {
        if (attempts > unavailableAttempts) this.songsFail = songsFail
        unavailableAttempts = maxOf(unavailableAttempts, attempts.coerceIn(0, LONGEST_SERVER_WAIT))
        if (attempts > 0) probeNotBefore = maxOf(probeNotBefore, notBefore)
        requestedNotBefore = maxOf(requestedNotBefore, requested)
    }

    /** Asked without a sign-in: a server that answers again wakes the app, and the signed-in question follows. */
    public val serverCheckAddress: String
        get() = "${(selectedDownloadRoute ?: account.normalizedBaseUrl).trimEnd('/')}/.well-known/dulcet"

    public fun checkServerNow() {
        if (!songsFail) probeNotBefore = 0
    }

    /** Somebody asked for songs or the network is another one, so also those that failed get their turn now. */
    public fun tryNow() {
        probeNotBefore = 0
    }

    public fun serverCheckTimedOut() {
        waitForServer(DomainError.Transport.Timeout, songs = false)
    }

    private fun waitForServer(error: DomainError, songs: Boolean = true) {
        val now = clock()
        // Several transfers can report the same outage before the next probe.
        if (now >= serverNotBefore) {
            songsFail = songs
            unavailableAttempts = (unavailableAttempts + 1).coerceAtMost(LONGEST_SERVER_WAIT)
            probeNotBefore = serverRetryAt(now, unavailableAttempts, error)
        }
        val minimum = (error as? DomainError.Server.Busy)?.retryAfter?.inWholeMilliseconds
        if (minimum != null) requestedNotBefore = maxOf(requestedNotBefore, now + minimum)
        verifiedIdentityConnection = null
    }

    private fun serverAnswered() {
        if (unavailableAttempts > 0) retryStoppedDownloads(explicit = false)
        unavailableAttempts = 0
        songsFail = false
        checkServerNow()
    }

    /** Authenticated shared gate, used before resuming OS tasks or promoting their deliveries. */
    public fun startValidateServerIdentity(completion: (String?) -> Unit): AppleDownloadOperation =
        AppleDownloadOperationImpl(scope) {
            val error = try { validateServerIdentity()?.appleDownloadKind() }
            catch (_: CancellationException) { "cancelled" }
            catch (_: Throwable) { "persistence" }
            try { completion(error) } catch (_: Throwable) { }
        }

    internal suspend fun validateServerIdentity(): DomainError? {
        if (identityRejected) return DomainError.Protocol.ServerIdentityChanged
        check(!closed && !initializationFailed)
        val remaining = serverNotBefore - clock()
        if (remaining > 0) return DomainError.Server.Busy(remaining.milliseconds)
        val connection = currentIdentityConnection()
        val validator = identityValidator
        val error = if (validator != null) validator() else ServerIdentityGate(requireNotNull(database).database, account.providerInstanceId,
            AccountConnectionRequest(account.normalizedBaseUrl, account.username, account.password, account.allowLocalHttp)).validate()
        currentCoroutineContext().ensureActive()
        if (error == DomainError.Protocol.ServerIdentityChanged) identityRejected = true
        // A probe suspended before a newer rejection cannot reopen the old client.
        if (error == null && !identityRejected && validator == null && isMediaBindingCurrent()) {
            identityAuthorization.downloadChecks.check(force = verifiedIdentityConnection != connection,
                remember = { downloadAccess?.remember(it) }) {
                val role = requestClient?.askDownloadRole(account.username)
                role.takeIf { !identityRejected && isMediaBindingCurrent() }
            }
        }
        val resolved = when {
            identityRejected -> DomainError.Protocol.ServerIdentityChanged
            error != null -> error
            !isMediaBindingCurrent() -> DomainError.Transport.Cancelled
            !canDownload -> DomainError.Auth.Forbidden
            else -> null
        }
        if (resolved != null && resolved != DomainError.Protocol.ServerIdentityChanged && !resolved.isDownloadRefusal()) {
            lastDelivery = null
            waitForServer(resolved, songs = false)
        } else if (resolved == null && !songsFail) {
            serverAnswered()
        }
        verifiedIdentityConnection = if (resolved == null && currentIdentityConnection() == connection) connection else null
        return resolved
    }

    private suspend fun validateServerIdentityForPreparation(): DomainError? {
        if (identityRejected) return DomainError.Protocol.ServerIdentityChanged
        check(!closed && !initializationFailed)
        val current = currentIdentityConnection()
        val remaining = serverNotBefore - clock()
        if (remaining > 0) return DomainError.Server.Busy(remaining.milliseconds)
        if (!canDownload) return DomainError.Auth.Forbidden
        if (verifiedIdentityConnection == current && current.authorizationToken != null &&
            !identityAuthorization.downloadChecks.due) return null
        return validateServerIdentity()
    }

    private fun currentIdentityConnection(): VerifiedIdentityConnection {
        val selection = ConnectionRouteRegistry.selectionFor(account.normalizedBaseUrl, account.username)
        return VerifiedIdentityConnection(
            connectionsVersion = ConnectionNetworkEvents.connections(),
            topologyGeneration = ConnectionNetworkEvents.generation(),
            routeBaseUrl = selection.lease?.baseUrl,
            routeGeneration = selection.lease?.generation,
            authorizationToken = identityAuthorization.currentToken(),
        )
    }

    // Acquire during configuration, never on a delayed old-account callback. A construction
    // failure stays closed; retrying configuration creates a fresh client explicitly.
    init {
        try { openPolicy() } catch (_: Throwable) {
            close()
            initializationFailed = true
        }
    }

    public fun isMediaBindingCurrent(): Boolean = try {
        !closed && !initializationFailed && engine?.isMediaBindingCurrent() == true
    } catch (_: Throwable) { false }

    /** The caller has authenticated the exact saved credentials; this never binds or purges. */
    public fun adoptAuthenticatedAccount(previous: PlaybackEndpointAccount, confirmed: PlaybackEndpointAccount): Boolean = try {
        !closed && !initializationFailed && engine?.adoptAuthenticatedAccount(previous, confirmed) == true
    } catch (_: Throwable) { false }

    public fun isSameMediaBinding(first: PlaybackEndpointAccount, second: PlaybackEndpointAccount): Boolean = try {
        !closed && !initializationFailed && engine?.isSameMediaBinding(first, second) == true
    } catch (_: Throwable) { false }

    public fun reconcile(
        outstandingTaskIdentifiers: List<String>,
        credentialGeneration: Long,
    ): AppleDownloadReconciliationOutcomeDto = reconcile(outstandingTaskIdentifiers, credentialGeneration, emptyList())

    public fun reconcile(
        outstandingTaskIdentifiers: List<String>,
        credentialGeneration: Long,
        protectedRawIds: List<String>,
    ): AppleDownloadReconciliationOutcomeDto = try {
        check(!reconciled)
        require(credentialGeneration >= 0)
        val policy = openPolicy()
        val result = policy.reconcile(
            outstandingTasks = outstandingTaskIdentifiers
                .filter(String::isNotBlank)
                .distinct()
                .map { OutstandingDownloadTask(DownloadId(it)) },
            currentCredentialGenerations = mapOf(
                account.providerInstanceId to credentialGeneration,
            ),
            protectedPlayback = mapOf(account.providerInstanceId to protectedRawIds.toSet()),
            resumesTemporaryFile = { it.identity.serverId == account.providerInstanceId && policy.part(it) != null },
            wallClockMilliseconds = wallClockNow(),
        )
        reconciled = true
        AppleDownloadReconciliationOutcomeDto(
            taskIdentifiersToCancel = (result.taskIdsToCancel + bindingPurgedDownloadIds).map { it.value },
            interruptedDownloadIdentifiers = result.interruptedRows.map { it.value },
            recoveredDownloadIdentifiers = result.recoveredPromotions.map { it.value },
            errorKind = null,
            missingFileRawIds = result.missingFileRawIds.toList(),
        )
    } catch (_: Throwable) {
        AppleDownloadReconciliationOutcomeDto(emptyList(), emptyList(), emptyList(), "persistence")
    }

    /** Completion runs on the planner lane. Only [verifyStoredFiles] can repair a failed check. */
    public fun readStoredFileChecks(completion: (List<StoredFileCheck>?) -> Unit): AppleDownloadOperation =
        readOnPlanner(completion) { database, serverId ->
            val files = DownloadFileStore(downloadRootPath, okio.FileSystem.SYSTEM)
            files.storedFileChecks(readDownloadRecords(database, serverId))
        }

    /** Re-checks the listed files (those a platform's size check failed) and repairs any that still fail. */
    public fun verifyStoredFiles(
        wallClockMilliseconds: Long,
        downloadIdentifiers: List<String>,
    ): AppleStoredFilesVerificationOutcomeDto = try {
        requireReconciled()
        val result = requireNotNull(engine).verifyStoredFiles(
            account.providerInstanceId,
            wallClockMilliseconds,
            downloadIdentifiers.mapTo(mutableSetOf()) { DownloadId(it) },
        )
        AppleStoredFilesVerificationOutcomeDto(
            missingDownloadIdentifiers = result.missingDownloadIds.map { it.value },
            missingFileRawIds = result.missingFileRawIds.toList(),
            removedCacheDownloadIdentifiers = result.removedCacheIds.map { it.value },
            errorKind = null,
        )
    } catch (_: Throwable) {
        AppleStoredFilesVerificationOutcomeDto(emptyList(), emptyList(), emptyList(), "persistence")
    }

    public fun removeDownloads(rawIds: List<String>): AppleDownloadRemovalOutcomeDto = try {
        requireReconciled()
        val result = requireNotNull(offline).releaseExplicitDownloads(account.providerInstanceId, rawIds)
        result.removed.forEach { clearMeteredOverride(it.downloadId) }
        AppleDownloadRemovalOutcomeDto(
            taskIdentifiersToCancel = result.removed.map { it.downloadId.value },
            removedRawIds = result.removed.map { it.identity.rawId }.distinct(),
            retainedByAutomaticRawIds = result.retainedByAutomaticRawIds.toList(),
            deferredProtectedRawIds = result.deferredProtectedRawIds.toList(),
            errorKind = null,
        )
    } catch (_: Throwable) {
        AppleDownloadRemovalOutcomeDto(emptyList(), emptyList(), emptyList(), emptyList(), "persistence")
    }

    /** Persist a download intent even while the server is unavailable. Cellular permission is per download ID. */
    public fun enqueueOriginalDownload(
        rawId: String,
        sourceContainer: AudioContainer,
        durationMilliseconds: Long,
        credentialGeneration: Long,
        wallClockMilliseconds: Long,
        downloadNow: Boolean,
    ): Boolean = try {
        requireReconciled()
        check(!identityRejected)
        require(rawId.isNotBlank())
        val policy = requireNotNull(engine)
        val identity = originalIdentity(rawId)
        val request = DownloadRequest(identity, sourceContainer, null,
            DownloadServerSnapshot(durationMilliseconds.takeIf { it >= 0 }, null),
            credentialGeneration, wallClockMilliseconds)
        val db = requireNotNull(database).database
        db.transaction {
            startOver(identity, wallClockMilliseconds)
            val row = policy.enqueue(request)
            if (downloadNow) authorizeMeteredDownload(row, wallClockMilliseconds)
        }
        true
    } catch (_: Throwable) { false }

    public fun hasStoppedDownloads(): Boolean = try {
        requireReconciled()
        requireNotNull(database).database.downloadsQueries
            .stoppedDownload(account.providerInstanceId, 1L, Long.MAX_VALUE)
            .executeAsOneOrNull() != null
    } catch (_: Throwable) { false }

    public fun retryStoppedDownloads(explicit: Boolean): Boolean = try {
        if (identityRejected || !hasStoppedDownloads()) return false
        requireNotNull(database).database.transactionWithResult {
            val ids = requireNotNull(engine).retryStoppedDownloads(account.providerInstanceId, wallClockNow(), explicit)
            ids.forEach(::clearMeteredOverride)
            ids.isNotEmpty()
        }
    } catch (_: Throwable) { false }

    /** Download was tapped for a song that was asked for before, alone or with its playlist. */
    private fun startOver(identity: DownloadIdentity, wallClockMilliseconds: Long) {
        val policy = requireNotNull(engine)
        val priorState = policy.record(identity)?.state
        val row = policy.prepareManualRetryIfNeeded(identity, wallClockMilliseconds) ?: return
        if (row.state == DownloadState.Queued &&
            priorState in setOf(DownloadState.Interrupted, DownloadState.Complete, DownloadState.Stale)) {
            // An explicit restart is a new intent, even when storage reuses the row.
            clearMeteredOverride(row.downloadId)
        }
    }

    /** A playlist override covers its current pending songs. Later additions follow the current network setting. */
    public fun allowPlaylistDownloadsNow(playlistId: String, wallClockMilliseconds: Long): Boolean = try {
        requireReconciled()
        check(!identityRejected)
        val rawIds = requireNotNull(offline).knownPlaylistTrackIds(account.providerInstanceId, playlistId)
        val rows = requireNotNull(engine).records(account.providerInstanceId)
        requireNotNull(database).database.transaction {
            rows.filter { it.identity.rawId in rawIds }.forEach { authorizeMeteredDownload(it, wallClockMilliseconds) }
        }
        true
    } catch (_: Throwable) { false }

    private fun authorizeMeteredDownload(row: DownloadRecord, wallClockMilliseconds: Long) {
        if (row.state !in setOf(DownloadState.Queued, DownloadState.Interrupted, DownloadState.Downloading) ||
            requireNotNull(engine).isCacheOnly(row.identity)) return
        requireNotNull(database).database.libraryDepthQueries.putEntry(
            account.providerInstanceId, METERED_DOWNLOAD_CATEGORY, row.downloadId.value, "1", wallClockMilliseconds,
        )
    }

    public fun hasMeteredOverride(downloadIdentifier: String): Boolean = try {
        requireReconciled()
        requireNotNull(database).database.libraryDepthQueries.selectEntry(
            account.providerInstanceId, METERED_DOWNLOAD_CATEGORY, downloadIdentifier,
        ).executeAsOneOrNull() == "1"
    } catch (_: Throwable) { false }

    public fun meteredDownloadIdentifiers(): List<String> = try {
        requireReconciled()
        requireNotNull(database).database.libraryDepthQueries.selectEntryIDs(
            account.providerInstanceId, METERED_DOWNLOAD_CATEGORY, "1",
        ).executeAsList()
    } catch (_: Throwable) { emptyList() }

    private fun clearMeteredOverride(downloadId: DownloadId) {
        requireNotNull(database).database.libraryDepthQueries.deleteEntry(
            account.providerInstanceId, METERED_DOWNLOAD_CATEGORY, downloadId.value,
        )
    }

    private fun isPendingDownload(row: DownloadRecord, retained: Boolean): Boolean =
        row.state in setOf(DownloadState.Queued, DownloadState.Interrupted, DownloadState.Downloading) &&
            !row.isStopped && (retained || !requireNotNull(engine).isCacheOnly(row.identity))

    private fun waitingForWiFiPredicate(allowUnrestrictedDownloads: Boolean, retained: Boolean = false): (DownloadRecord) -> Boolean {
        if (allowUnrestrictedDownloads) return { false }
        val overrides = meteredDownloadIdentifiers().toHashSet()
        return { row -> row.downloadId.value !in overrides && isPendingDownload(row, retained) }
    }

    public fun startPrepareOriginalDownload(
        rawId: String,
        sourceContainer: AudioContainer,
        durationMilliseconds: Long,
        credentialGeneration: Long,
        wallClockMilliseconds: Long,
        diskBudgetBytes: Long,
        unknownLengthReservationBytes: Long,
        completion: (AppleDownloadPreparationOutcomeDto) -> Unit,
    ): AppleDownloadOperation = AppleDownloadOperationImpl(scope) {
        val outcome = try {
            requireReconciled()
            require(rawId.isNotBlank())
            val policy = requireNotNull(engine)
            val identity = DownloadIdentity(
                serverId = account.providerInstanceId,
                rawId = rawId,
                transcodeProfile = DownloadIdentity.ORIGINAL_PROFILE,
            )
            val existing = policy.prepareManualRetryIfNeeded(identity, wallClockMilliseconds)
            if (existing != null) policy.enqueue(DownloadRequest(identity, sourceContainer, null,
                DownloadServerSnapshot(durationMilliseconds.takeIf { it >= 0 }, null),
                credentialGeneration, wallClockMilliseconds))
            if (existing?.state == DownloadState.Complete || existing?.state == DownloadState.Stale) {
                AppleDownloadPreparationOutcomeDto(null, "downloaded", null, null)
            } else if (existing?.state == DownloadState.Downloading) {
                AppleDownloadPreparationOutcomeDto(null, "downloading", null, null)
            } else {
                policy.enqueue(
                    DownloadRequest(
                        identity = identity,
                        expectedContainer = sourceContainer,
                        declaredContentLength = null,
                        serverSnapshot = DownloadServerSnapshot(
                            durationMilliseconds = durationMilliseconds.takeIf { it >= 0 },
                            sizeBytes = null,
                        ),
                        credentialGeneration = credentialGeneration,
                        wallClockMilliseconds = wallClockMilliseconds,
                    ),
                )
                prepareScheduled(
                    policy,
                    schedulingContext(
                        wallClockMilliseconds,
                        diskBudgetBytes,
                        unknownLengthReservationBytes,
                        allowAutomaticDownloads = false,
                    ),
                )
            }
        } catch (_: CancellationException) {
            AppleDownloadPreparationOutcomeDto(null, null, "cancelled", null)
        } catch (_: Throwable) {
            AppleDownloadPreparationOutcomeDto(null, null, "persistence", null)
        }
        try {
            completion(outcome)
        } catch (_: Throwable) {
            // A presentation callback cannot escape into or abort the core operation.
        }
    }

    public fun startPrepareNextDownload(
        wallClockMilliseconds: Long,
        diskBudgetBytes: Long,
        unknownLengthReservationBytes: Long,
        completion: (AppleDownloadPreparationOutcomeDto) -> Unit,
    ): AppleDownloadOperation = startPrepareNextDownload(
        wallClockMilliseconds = wallClockMilliseconds,
        diskBudgetBytes = diskBudgetBytes,
        unknownLengthReservationBytes = unknownLengthReservationBytes,
        allowAutomaticDownloads = true,
        completion = completion,
    )

    public fun startPrepareNextDownload(
        wallClockMilliseconds: Long,
        diskBudgetBytes: Long,
        unknownLengthReservationBytes: Long,
        allowAutomaticDownloads: Boolean,
        completion: (AppleDownloadPreparationOutcomeDto) -> Unit,
    ): AppleDownloadOperation = prepareNextDownload(wallClockMilliseconds, diskBudgetBytes,
        unknownLengthReservationBytes, allowAutomaticDownloads, false, false, completion)

    public fun prepareNextDownload(
        wallClockMilliseconds: Long,
        diskBudgetBytes: Long,
        unknownLengthReservationBytes: Long,
        allowAutomaticDownloads: Boolean,
        requireMeteredOverride: Boolean,
        prioritizeMeteredOverride: Boolean,
        completion: (AppleDownloadPreparationOutcomeDto) -> Unit,
    ): AppleDownloadOperation = prepareNextDownload(wallClockMilliseconds, diskBudgetBytes,
        unknownLengthReservationBytes, allowAutomaticDownloads, requireMeteredOverride,
        prioritizeMeteredOverride, Long.MAX_VALUE, Long.MAX_VALUE, completion)

    /** [automaticFreeBytes], [requestedFreeBytes]: [DownloadFreeSpace], as the system just answered. */
    public fun prepareNextDownload(
        wallClockMilliseconds: Long,
        diskBudgetBytes: Long,
        unknownLengthReservationBytes: Long,
        allowAutomaticDownloads: Boolean,
        requireMeteredOverride: Boolean,
        prioritizeMeteredOverride: Boolean,
        automaticFreeBytes: Long,
        requestedFreeBytes: Long,
        completion: (AppleDownloadPreparationOutcomeDto) -> Unit,
    ): AppleDownloadOperation = AppleDownloadOperationImpl(scope) {
        val outcome = try {
            requireReconciled()
            val policy = requireNotNull(engine)
            val context = schedulingContext(
                wallClockMilliseconds,
                diskBudgetBytes,
                unknownLengthReservationBytes,
                allowAutomaticDownloads = allowAutomaticDownloads,
            ).copy(freeSpace = DownloadFreeSpace(automaticFreeBytes, requestedFreeBytes))
            val overrides = if (requireMeteredOverride || prioritizeMeteredOverride) {
                meteredDownloadIdentifiers().toHashSet()
            } else {
                emptySet()
            }
            prepareScheduled(
                policy, context,
                eligibleOnCurrentNetwork = { !requireMeteredOverride || it.downloadId.value in overrides },
                prioritize = { prioritizeMeteredOverride && it.downloadId.value in overrides },
            )
        } catch (_: CancellationException) {
            AppleDownloadPreparationOutcomeDto(null, null, "cancelled", null)
        } catch (_: Throwable) {
            AppleDownloadPreparationOutcomeDto(null, null, "persistence", null)
        }
        try {
            completion(outcome)
        } catch (_: Throwable) {
            // A presentation callback cannot escape into or abort the core operation.
        }
    }

    public fun finishDownload(
        downloadIdentifier: String,
        statusCode: Int,
        contentType: String?,
        contentLength: Long,
        retryAfterMilliseconds: Long,
        wallClockMilliseconds: Long,
    ): AppleDownloadPromotionOutcomeDto = try {
        requireReconciled()
        if (identityRejected) return AppleDownloadPromotionOutcomeDto("interrupted", -1, "serverIdentityChanged")
        val policy = requireNotNull(engine)
        val downloadId = DownloadId(downloadIdentifier)
        fun delivered(row: DownloadRecord): AppleDownloadPromotionOutcomeDto {
            lastDelivery = wallClockMilliseconds
            serverAnswered()
            clearMeteredOverride(downloadId)
            return AppleDownloadPromotionOutcomeDto("downloaded", row.exactByteLength ?: -1, null)
        }
        fun unavailable(error: DomainError): AppleDownloadPromotionOutcomeDto {
            waitForServer(error)
            policy.yieldDownload(downloadId, wallClockMilliseconds)
            return AppleDownloadPromotionOutcomeDto("queued", -1, error.appleDownloadKind())
        }
        // What a cut had left is used up by this delivery: asked for again it would be refused again, or its damage added to.
        fun notKept(error: DomainError, kind: String = error.appleDownloadKind()): AppleDownloadPromotionOutcomeDto {
            serverAnswered()
            policy.clearResumeData(downloadId)
            val exhausted = policy.recordFailure(downloadId, error, wallClockMilliseconds)?.exhausted == true
            return AppleDownloadPromotionOutcomeDto(
                if (exhausted) "failed" else "interrupted", -1, kind, retryExhausted = exhausted,
            )
        }
        if (statusCode == 0) return unavailable(DomainError.Transport.Unreachable)
        if (statusCode == 206 && contentLength < 0) return notKept(DomainError.Protocol.UnexpectedBinary)
        if (statusCode !in 200..299) {
            // What a cut left asks with the sign-in it began with. Its refusal says nothing about today's.
            if ((statusCode == 401 || statusCode == 403) && policy.record(downloadId)?.platformResumeData != null) {
                val exhausted = policy.rejectResumeData(downloadId, wallClockMilliseconds)?.exhausted == true
                return AppleDownloadPromotionOutcomeDto(
                    if (exhausted) "failed" else "queued", -1, "resumeDataRefused", retryExhausted = exhausted,
                )
            }
            val failure = when {
                statusCode == 401 -> DomainError.Auth.InvalidCredentials
                statusCode in 300..399 || statusCode == 403 -> DomainError.Server.HttpStatus(statusCode)
                statusCode == 429 || statusCode == 503 || statusCode in 500..599 && retryAfterMilliseconds >= 0 ->
                    DomainError.Server.Busy(retryAfterMilliseconds.takeIf { it >= 0 }?.milliseconds)
                else -> DomainError.Server.Unknown(statusCode)
            }
            if (holdsQueue(failure, downloadId)) return unavailable(failure)
            return notKept(failure)
        }
        when (
            val promoted = policy.promote(
                downloadId,
                DownloadResponseMetadata(
                    contentType = contentType,
                    contentLength = contentLength.takeIf { it >= 0 }
                        ?.let(PlaybackContentLength::Exact),
                ),
            )
        ) {
            is DownloadPromotionResult.Promoted -> delivered(promoted.record)
            is DownloadPromotionResult.AlreadyPromoted -> delivered(promoted.record)
            is DownloadPromotionResult.Rejected -> {
                val error = promoted.error
                val unusable = error == DomainError.Protocol.MalformedEnvelope ||
                    error is DomainError.Protocol.UnexpectedContentType && error.actual == ObservedPlaybackContentType.Other &&
                    !contentType.orEmpty().startsWith("audio/", ignoreCase = true)
                when {
                    error == DomainError.Auth.Forbidden && isDulcetServer -> {
                        rememberDownloadAccess(false)
                        policy.clearResumeData(downloadId)
                        policy.yieldDownload(downloadId, wallClockMilliseconds)
                        AppleDownloadPromotionOutcomeDto("queued", -1, "forbidden")
                    }
                    unusable && !anotherSongArrived(downloadId) -> unavailable(error)
                    else -> notKept(error)
                }
            }
            DownloadPromotionResult.MissingTemporaryFile ->
                notKept(DomainError.Transport.Unreachable, "missingTemporaryFile")
            DownloadPromotionResult.UnknownDownload ->
                AppleDownloadPromotionOutcomeDto("notDownloaded", -1, "unknownDownload")
        }
    } catch (_: Throwable) {
        AppleDownloadPromotionOutcomeDto("interrupted", -1, "persistence")
    }

    private fun holdsQueue(error: DomainError, id: DownloadId): Boolean {
        if (!error.isServerAway()) return false
        if (error !is DomainError.Server.Unknown && error !is DomainError.Server.HttpStatus) return true
        return !anotherSongArrived(id)
    }

    // A signed-in answer proves reachability. Only a delivered song proves the stream works. When none
    // arrives, the fault is taken for the song's once the waits can't grow any more.
    private val waitsAreOver get() = songsFail && unavailableAttempts >= LONGEST_SERVER_WAIT

    private fun anotherSongArrived(id: DownloadId): Boolean {
        if (waitsAreOver) return true
        val delivered = lastDelivery ?: return false
        val row = engine?.record(id) ?: return false
        return row.retryNotBeforeWallClock != null && row.updatedAtWallClock <= delivered
    }

    @OptIn(ExperimentalForeignApi::class)
    public fun recordServerAway(
        downloadIdentifier: String,
        resumeData: NSData?,
        routeBaseUrl: String?,
        receivedBytes: Long,
        wallClockMilliseconds: Long,
    ): AppleDownloadStatusOutcomeDto = try {
        requireReconciled()
        val policy = requireNotNull(engine)
        val id = DownloadId(downloadIdentifier)
        if (waitsAreOver || receivedBytes > 0 && anotherSongArrived(id)) {
            return recordResumeData(downloadIdentifier, resumeData, routeBaseUrl, receivedBytes, wallClockMilliseconds)
        }
        val bytes = if (connectionsEnrolled && routeBaseUrl == null) null else resumeData?.toDownloadByteArray()
        if (bytes != null && bytes.isNotEmpty()) {
            policy.recordResumeData(id, bytes, wallClockMilliseconds, receivedBytes, routeBaseUrl ?: account.normalizedBaseUrl)
        }
        policy.yieldDownload(id, wallClockMilliseconds)
        waitForServer(DomainError.Transport.Unreachable)
        AppleDownloadStatusOutcomeDto("queued", null, serverNotBefore)
    } catch (_: Throwable) {
        AppleDownloadStatusOutcomeDto("queued", "persistence", null)
    }

    @OptIn(ExperimentalForeignApi::class)
    public fun recordFailure(downloadIdentifier: String, wallClockMilliseconds: Long): AppleDownloadStatusOutcomeDto =
        recordResumeData(downloadIdentifier, null, null, 0, wallClockMilliseconds)

    /** [receivedBytes]: all of the song that has arrived, with what an earlier try brought. */
    @OptIn(ExperimentalForeignApi::class)
    public fun recordResumeData(
        downloadIdentifier: String,
        data: NSData?,
        routeBaseUrl: String?,
        receivedBytes: Long,
        wallClockMilliseconds: Long,
    ): AppleDownloadStatusOutcomeDto = try {
        requireReconciled()
        val policy = requireNotNull(engine)
        val downloadId = DownloadId(downloadIdentifier)
        val gotFurther = if (data == null || data.length == 0UL || !allowsResume(downloadIdentifier) ||
            (connectionsEnrolled && routeBaseUrl == null)
        ) {
            if (downloadPart(downloadIdentifier) == null) policy.clearResumeData(downloadId)
            false
        } else {
            policy.recordResumeData(downloadId, data.toDownloadByteArray(), wallClockMilliseconds, receivedBytes,
                routeBaseUrl ?: account.normalizedBaseUrl)
        }
        val retry = policy.recordFailure(downloadId, DomainError.Transport.Unreachable, wallClockMilliseconds, gotFurther)
        val exhausted = retry?.exhausted == true
        AppleDownloadStatusOutcomeDto(if (exhausted) "failed" else "interrupted", null,
            retry?.retryAtWallClock, retryExhausted = exhausted)
    } catch (_: Throwable) {
        AppleDownloadStatusOutcomeDto("interrupted", "persistence", null)
    }

    @OptIn(ExperimentalForeignApi::class)
    public fun pauseForUnmeteredNetwork(
        downloadIdentifier: String,
        resumeData: NSData?,
        routeBaseUrl: String?,
        receivedBytes: Long,
        wallClockMilliseconds: Long,
    ): AppleDownloadStatusOutcomeDto = try {
        requireReconciled()
        val policy = requireNotNull(engine)
        val downloadId = DownloadId(downloadIdentifier)
        val bytes = if ((connectionsEnrolled && routeBaseUrl == null) || resumeData == null) {
            if (downloadPart(downloadIdentifier) == null) policy.clearResumeData(downloadId)
            null
        } else {
            resumeData.toDownloadByteArray().takeIf { it.isNotEmpty() }
        }
        val row = policy.pauseForUnmeteredNetwork(downloadId, bytes, wallClockMilliseconds, receivedBytes,
                routeBaseUrl ?: account.normalizedBaseUrl)
        AppleDownloadStatusOutcomeDto(row?.state.appleState(), null, null)
    } catch (_: Throwable) {
        AppleDownloadStatusOutcomeDto("queued", "persistence", null)
    }

    public fun deferDownloadWithoutRetry(
        downloadIdentifier: String,
        waitMilliseconds: Long,
        wallClockMilliseconds: Long,
    ): AppleDownloadStatusOutcomeDto = try {
        requireReconciled()
        val row = requireNotNull(engine).deferQueued(
            DownloadId(downloadIdentifier),
            waitMilliseconds,
            wallClockMilliseconds,
        )
        AppleDownloadStatusOutcomeDto(row?.state.appleState(), null, null)
    } catch (_: Throwable) {
        AppleDownloadStatusOutcomeDto("queued", "persistence", null)
    }

    public fun retryAttemptCount(rawId: String): Long = try {
        requireReconciled()
        requireNotNull(engine).record(originalIdentity(rawId))?.retryAttempt ?: 0L
    } catch (_: Throwable) {
        0L
    }

    public val hasSeveralDownloadRoutes: Boolean
        get() = ConnectionRouteRegistry.hasSeveralRoutes(account.normalizedBaseUrl, account.username)

    // A part has no request or address. The empty route line keeps it out of URLSession resume data.
    private fun DownloadPolicyEngine.part(row: DownloadRecord): ByteArray? {
        freshResumeData(row, wallClockNow()) ?: return null
        val marker = try { files.readResumeData(row.downloadId) } catch (_: Throwable) { null } ?: return null
        if (marker.size < 3 || marker[0] != '\n'.code.toByte() || marker[1] != '{'.code.toByte()) return null
        return marker.copyOfRange(1, marker.size)
    }

    @OptIn(ExperimentalForeignApi::class)
    public fun downloadPart(downloadIdentifier: String): NSData? = try {
        requireReconciled()
        val policy = requireNotNull(engine)
        policy.record(DownloadId(downloadIdentifier))?.takeIf { it.identity.serverId == account.providerInstanceId }
            ?.let { policy.part(it) }?.toNSData()
    } catch (_: Throwable) { null }

    @OptIn(ExperimentalForeignApi::class)
    public fun keepDownloadPart(downloadIdentifier: String, part: NSData, receivedBytes: Long): Boolean = try {
        requireReconciled()
        val policy = requireNotNull(engine)
        val id = DownloadId(downloadIdentifier)
        canStartDownload(downloadIdentifier) && policy.recordResumeData(id, part.toDownloadByteArray(),
            wallClockNow(), receivedBytes)
    } catch (_: Throwable) { false }

    @OptIn(ExperimentalForeignApi::class)
    public fun resumeData(
        downloadIdentifier: String,
        routeBaseUrl: String,
        wallClockMilliseconds: Long,
    ): AppleDownloadResumeOutcomeDto = try {
        requireReconciled()
        val policy = requireNotNull(engine)
        val downloadId = DownloadId(downloadIdentifier)
        val transcodedWithoutRanges = policy.record(downloadId)?.transferQuality
            ?.let(DownloadQuality::fromWireName)?.maxBitRateKbps != null && !mp3RangesSupported()
        if (transcodedWithoutRanges) {
            // Preparation already marked this row Downloading. Clearing the opaque blob must
            // retain that state, otherwise the scheduler could deliver a concurrent writer.
            policy.clearResumeData(downloadId)
            AppleDownloadResumeOutcomeDto(null, restartFromZero = true, errorKind = null)
        } else when (
            val decision = policy.resumeDecision(
                downloadId,
                wallClockMilliseconds,
                routeBaseUrl,
            )
        ) {
            is DownloadResumeDecision.Resume -> AppleDownloadResumeOutcomeDto(
                decision.data.toNSData(),
                restartFromZero = false,
                errorKind = null,
            )
            DownloadResumeDecision.RestartFromZero ->
                AppleDownloadResumeOutcomeDto(null, restartFromZero = true, errorKind = null)
        }
    } catch (_: Throwable) {
        AppleDownloadResumeOutcomeDto(null, restartFromZero = true, errorKind = "persistence")
    }

    private fun wallClockNow(): Long = (platform.Foundation.NSDate().timeIntervalSince1970 * 1000).toLong()

    public fun rejectResumeData(downloadIdentifier: String): AppleDownloadStatusOutcomeDto = try {
        requireReconciled()
        val retry = requireNotNull(engine).rejectResumeData(DownloadId(downloadIdentifier), wallClockNow())
        val exhausted = retry?.exhausted == true
        AppleDownloadStatusOutcomeDto(
            if (exhausted) "failed" else "queued",
            null,
            if (exhausted) Long.MAX_VALUE else null,
            retryExhausted = exhausted,
        )
    } catch (_: Throwable) {
        AppleDownloadStatusOutcomeDto("interrupted", "persistence", null)
    }

    public fun albumsWaitingForWiFi(): List<String> = try {
        requireReconciled()
        val serverId = account.providerInstanceId
        val isWaiting = waitingForWiFiPredicate(allowUnrestrictedDownloads = false)
        val waitingTracks = requireNotNull(engine).records(serverId).asSequence()
            .filter(isWaiting).map { it.identity.rawId }.toHashSet()
        if (waitingTracks.isEmpty()) return emptyList()
        requireNotNull(database).database.seenCacheQueries.selectAlbumMembershipForPendingDownloads(serverId)
            .executeAsList().asSequence().filter { it.raw_id in waitingTracks }
            .mapNotNull { it.album_raw_id }.distinct().toList()
    } catch (_: Throwable) { emptyList() }

    public fun discardResumeData(downloadIdentifier: String) {
        try {
            requireReconciled()
            requireNotNull(engine).clearResumeData(DownloadId(downloadIdentifier))
        } catch (_: Throwable) { }
    }

    public fun status(rawId: String): AppleDownloadStatusOutcomeDto = status(rawId, allowAutomaticDownloads = true)

    public fun status(rawId: String, allowAutomaticDownloads: Boolean): AppleDownloadStatusOutcomeDto = try {
        requireReconciled()
        val policy = requireNotNull(engine)
        val rows = policy.recordsForItem(account.providerInstanceId, rawId).filterNot { policy.retention(it.identity)?.isDeferredRemoval == true }
        status(rows, allowAutomaticDownloads, policy::isCacheOnly,
            { policy.destinationMatchesMetadata(it.downloadId) }, ::hasMeteredOverride)
    } catch (_: Throwable) {
        AppleDownloadStatusOutcomeDto("notDownloaded", "persistence", null)
    }

    /**
     * [status] for many songs, in the order of [rawIds], read in one go on [plannerLane].
     * [completion] runs once, on the main thread, unless the operation is cancelled; null when the
     * downloads could not be read. As with [planMyLibraryReconcile], the answer can be stale by the
     * time it arrives: ask again after every change.
     */
    public fun readStatuses(
        rawIds: List<String>,
        allowAutomaticDownloads: Boolean,
        completion: (List<AppleDownloadStatusOutcomeDto>?) -> Unit,
    ): AppleDownloadOperation {
        val held = if (reconciled && !closed && !initializationFailed) engine?.heldMediaBinding(account.providerInstanceId) else null
        val serverId = account.providerInstanceId
        return AppleDownloadOperationImpl(scope) {
            val statuses = if (held == null) null else try {
                withContext(plannerLane) {
                    openPlanner()?.downloads(serverId, held.epoch)?.let { read ->
                        val files = DownloadFileStore(downloadRootPath, okio.FileSystem.SYSTEM)
                        rawIds.map { rawId ->
                            status(read.rowsByItem[rawId].orEmpty(), allowAutomaticDownloads, read.cacheOnly::contains,
                                files::destinationMatchesMetadata, read.meteredOverrides::contains)
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) { null }
            try { completion(statuses) } catch (_: Throwable) { }
        }
    }

    /** What a song shows, from its own [rows]. */
    private fun status(
        rows: List<DownloadRecord>,
        allowAutomaticDownloads: Boolean,
        isCacheOnly: (DownloadIdentity) -> Boolean,
        fileMatches: (DownloadRecord) -> Boolean,
        hasMeteredOverride: (String) -> Boolean,
    ): AppleDownloadStatusOutcomeDto {
        val record = rows.firstOrNull { it.identity.transcodeProfile == DownloadIdentity.ORIGINAL_PROFILE }
        val originalCacheOnly = record != null && isCacheOnly(record.identity)
        if (record != null && !originalCacheOnly && (record.state == DownloadState.Complete || record.state == DownloadState.Stale)) {
            if (!fileMatches(record)) return AppleDownloadStatusOutcomeDto("missingFile", null, null)
            return AppleDownloadStatusOutcomeDto(record.state.appleState(), null, record.retryNotBeforeWallClock)
        }
        val validCached = rows.firstOrNull { row ->
            (row.state == DownloadState.Complete || row.state == DownloadState.Stale) && fileMatches(row)
        }
        val exhausted = record != null && !originalCacheOnly && record.isStopped
        val waitingForWiFi = record != null && !allowAutomaticDownloads && !originalCacheOnly && !exhausted &&
            record.state in setOf(DownloadState.Queued, DownloadState.Interrupted, DownloadState.Downloading) &&
            !hasMeteredOverride(record.downloadId.value)
        val state = if (validCached != null && (record == null || originalCacheOnly)) {
            if (validCached.state == DownloadState.Stale) "stale" else "cached"
        } else if (originalCacheOnly) {
            "notDownloaded"
        } else if (exhausted) {
            "failed"
        } else if (waitingForWiFi) {
            "waitingForWiFi"
        } else {
            record?.state.appleState()
        }
        return AppleDownloadStatusOutcomeDto(state, null, record?.retryNotBeforeWallClock, retryExhausted = exhausted)
    }

    public fun fileTarget(downloadIdentifier: String): AppleDownloadFileTargetOutcomeDto = try {
        requireReconciled()
        val policy = requireNotNull(engine)
        val record = policy.record(DownloadId(downloadIdentifier))
            ?: return AppleDownloadFileTargetOutcomeDto(null, null, "unknownDownload")
        AppleDownloadFileTargetOutcomeDto(
            temporaryFilePath = policy.temporaryFilePath(record.downloadId),
            rawId = record.identity.rawId,
            errorKind = null,
        )
    } catch (_: Throwable) {
        AppleDownloadFileTargetOutcomeDto(null, null, "persistence")
    }

    /** Close the failed native writer before completing this operation and preparing its restart. */
    public fun startReportRouteFailure(
        routeBaseUrl: String, routeGeneration: Long, routeAttemptGeneration: Long,
        completion: () -> Unit,
    ): AppleDownloadOperation = AppleDownloadOperationImpl(scope) {
        try {
            ConnectionRouteRegistry.reportCapturedFailure(account.normalizedBaseUrl, account.username,
                routeBaseUrl, routeGeneration, routeAttemptGeneration)
        } finally {
            completion()
        }
    }

    public val selectedDownloadRoute: String?
        get() = ConnectionRouteRegistry.leaseFor(account.normalizedBaseUrl, account.username)?.baseUrl

    /** Every redirect stays under the lease captured by this task's preparation. */
    public val connectionsEnrolled: Boolean
        get() = ConnectionRouteRegistry.isEnrolled(account.normalizedBaseUrl, account.username)

    public fun canDispatchDownload(prepared: ApplePreparedDownloadDto): Boolean =
        canDownload && ConnectionRequestAuthorization.canStartDownload(account.normalizedBaseUrl, account.username,
            prepared.routeBaseUrl, prepared.routeGeneration.takeIf { it >= 0 }, prepared.routeAttemptGeneration)

    public fun isPreparedRequestCurrent(routeBaseUrl: String, routeGeneration: Long): Boolean =
        ConnectionRequestAuthorization.isCurrent(account.normalizedBaseUrl, account.username,
            routeBaseUrl, routeGeneration.takeIf { it >= 0 })

    public fun evaluateScopedRedirect(
        routeBaseUrl: String,
        routeGeneration: Long,
        sourceUrl: String,
        proposedUrl: String,
        redirectsAlreadyFollowed: Int,
    ): ApplePlaybackRedirectDecisionDto {
        if (!isPreparedRequestCurrent(routeBaseUrl, routeGeneration)) return ApplePlaybackRedirectDecisionDto("reject", emptyList())
        if (!ConnectionRouteRegistry.isEnrolled(account.normalizedBaseUrl, account.username)) {
            return evaluateRedirect(sourceUrl, proposedUrl, redirectsAlreadyFollowed)
        }
        if (!routeBaseUrl.startsWith("https://") ||
            ConnectionResourcePolicy.resolve(routeBaseUrl, sourceUrl) == null ||
            ConnectionResourcePolicy.resolve(routeBaseUrl, proposedUrl) == null
        ) return ApplePlaybackRedirectDecisionDto("reject", emptyList())
        return evaluateRedirect(sourceUrl, proposedUrl, redirectsAlreadyFollowed)
    }

    public fun evaluateRedirect(
        sourceUrl: String,
        proposedUrl: String,
        redirectsAlreadyFollowed: Int,
    ): ApplePlaybackRedirectDecisionDto = try {
        when (
            val decision = AccountConnectionContract.redirectDecision(
                sourceUrl,
                proposedUrl,
                redirectsAlreadyFollowed,
            )
        ) {
            RedirectPolicyDecision.PreserveCredentials ->
                ApplePlaybackRedirectDecisionDto("preserve", emptyList())
            is RedirectPolicyDecision.Reject -> if (
                decision.reason == RedirectRejectionReason.CrossOrigin
            ) {
                ApplePlaybackRedirectDecisionDto("strip", listOf("u", "t", "s"))
            } else {
                ApplePlaybackRedirectDecisionDto("reject", emptyList())
            }
        }
    } catch (_: Throwable) {
        ApplePlaybackRedirectDecisionDto("reject", emptyList())
    }

    /** A sidecar has no independent ownership, retry state or Downloaded badge. */
    public fun mixCandidates(): List<AppleMixCandidate> = try {
        requireReconciled()
        val policy = requireNotNull(engine)
        val server = account.providerInstanceId
        val marks = requireNotNull(database).database.downloadsQueries.downloadMixMarks(server)
            .executeAsList().associate { it.raw_id to it.marked }
        policy.records(server).mapNotNull { row ->
            val raw = row.identity.rawId
            if (row.identity.isTranscoded || raw !in marks || policy.isCacheOnly(row.identity)) null
            else AppleMixCandidate(raw, marks[raw] ?: -1L, policy.files.destinationPath(row).toString())
        }
    } catch (_: Throwable) { emptyList() }

    public fun prepareMix(rawId: String, completion: (ApplePreparedDownloadDto?) -> Unit): AppleDownloadOperation =
        AppleDownloadOperationImpl(scope) {
            val result = try {
                requireReconciled()
                val advertised = discoverExtensions()?.let {
                    AtmosAdvertisement.DULCET_ATMOS_VERSION in it[AtmosAdvertisement.DULCET_ATMOS_EXTENSION].orEmpty()
                }
                if (advertised != true || validateServerIdentity() != null) null else {
                    requireReconciled()
                    val request = requireNotNull(requestClient).prepareGetRequest(
                        "stream", buildMap {
                            put("id", rawId)
                            put("rendition", "atmos")
                            if (isDulcetServer) put("dulcetDownload", "true")
                        })
                    requireReconciled()
                    if (identityRejected) null else ApplePreparedDownloadDto(
                        "", rawId, request.url, request.hostHeader, "", request.routeBaseUrl,
                        request.routeGeneration ?: -1, request.routeAttemptGeneration ?: -1, false,
                        authorization = request.authorization)
                }
            } catch (_: Throwable) { null }
            completion(result)
        }

    public fun reserveMixSpace(budget: Long, bytes: Long): Boolean = try {
        requireReconciled()
        bytes >= 0 && budget >= 0 && requireNotNull(engine).reserveMediaSpace(account.providerInstanceId, budget, bytes)
    } catch (_: Throwable) { false }

    public fun validateMix(path: String, contentType: String?, length: Long): String = try {
        requireReconciled()
        val result = validateDownloadFile(requireNotNull(engine).files, path.toPath(), AudioContainer.Mp4,
            contentType, length.takeIf { it >= 0 }?.let { PlaybackContentLength.Exact(it) }).result
        when (result) {
            is PlaybackStreamValidationResult.Audio -> "audio"
            is PlaybackStreamValidationResult.Failure -> when {
                result.envelopeCode == 70 -> "missing"
                result.envelopeCode == 50 && isDulcetServer -> "forbidden"
                else -> "invalid"
            }
        }
    } catch (_: Throwable) { "invalid" }

    public fun localPlaybackPlan(rawId: String): AppleLocalPlaybackPlanOutcomeDto =
        localPlaybackPlanForQuality(rawId, StreamingQuality.Original.wireName, allowLowerQualityFallback = true)

    public fun localPlaybackPlanForQuality(
        rawId: String,
        preferredQualityWireName: String,
        allowLowerQualityFallback: Boolean,
    ): AppleLocalPlaybackPlanOutcomeDto = try {
        requireReconciled()
        val policy = requireNotNull(engine)
        val quality = StreamingQuality.fromWireName(preferredQualityWireName) ?: StreamingQuality.Original
        when (
            val result = requireNotNull(offline).offlinePlaybackPlan(
                serverId = account.providerInstanceId,
                rawId = rawId,
                wallClockMilliseconds = wallClockNow(),
                requestedQuality = quality,
                allowLowerQualityFallback = allowLowerQualityFallback,
            )
        ) {
            is OfflinePlaybackPlanResult.Available -> when (policy.verifyOffline(result.plan)) {
                OfflinePlaybackVerification.Valid -> AppleLocalPlaybackPlanOutcomeDto(
                    AppleLocalPlaybackPlanDto(result.plan, isStreamCache = policy.isCacheOnly(result.plan.identity)),
                    unavailableKind = null,
                    errorKind = null,
                )
                OfflinePlaybackVerification.InvalidFile ->
                    AppleLocalPlaybackPlanOutcomeDto(null, "invalidFile", null)
                OfflinePlaybackVerification.MissingFile ->
                    AppleLocalPlaybackPlanOutcomeDto(null, "missingFile", null)
            }
            OfflinePlaybackPlanResult.NotDownloaded ->
                AppleLocalPlaybackPlanOutcomeDto(null, "notDownloaded", null)
            OfflinePlaybackPlanResult.MissingFile ->
                AppleLocalPlaybackPlanOutcomeDto(null, "missingFile", null)
        }
    } catch (_: Throwable) {
        AppleLocalPlaybackPlanOutcomeDto(null, "notDownloaded", "persistence")
    }

    public fun missingAutomaticDownloadDetails(): AppleOfflineLibraryHydrationDto = try {
        requireReconciled()
        val policy = requireNotNull(offline)
        AppleOfflineLibraryHydrationDto(policy.hydratesDownloadDetails(account.providerInstanceId),
            policy.missingAutomaticDownloadAlbumIds(account.providerInstanceId),
            policy.missingAutomaticDownloadTrackIds(account.providerInstanceId),
            policy.missingAutomaticDownloadPlaylistIds(account.providerInstanceId))
    } catch (_: Throwable) { AppleOfflineLibraryHydrationDto(false, emptyList(), emptyList(), emptyList()) }

    public fun offlineLibrarySettings(): OfflineLibrarySettings? = try {
        requireReconciled()
        requireNotNull(offline).settings(account.providerInstanceId)
    } catch (_: Throwable) { null }

    public fun offlineLibraryStorage(): AppleOfflineLibraryStorageDto =
        offlineLibraryStorage(allowAutomaticDownloads = true)

    public fun offlineLibraryStorage(allowAutomaticDownloads: Boolean): AppleOfflineLibraryStorageDto = try {
        requireReconciled()
        val policy = requireNotNull(offline)
        val settings = policy.settings(account.providerInstanceId)
        val stats = policy.stats(account.providerInstanceId, waitingForWiFiPredicate(allowAutomaticDownloads))
        AppleOfflineLibraryStorageDto(settings.automaticDownloadsEnabled, settings.cacheBudgetBytes,
            stats.downloadBytes + requireNotNull(engine).let { policy ->
                policy.records(account.providerInstanceId).sumOf { policy.files.mixBytes(it) }
            }, stats.cacheBytes, stats.artworkBytes, stats.queuedAutomaticCount,
            stats.completedAutomaticCount, null, stats.waitingForWiFiAutomaticCount,
            stats.automaticOnlyCount, stats.automaticOnlyBytes)
    } catch (_: Throwable) { AppleOfflineLibraryStorageDto(false, 0, 0, 0, 0, 0, 0, "persistence") }

    /** Completion runs on the planner lane so the Swift values are built there too. */
    public fun readProtectedDownloadedAssets(completion: (List<DownloadedTrackAssetTarget>?) -> Unit): AppleDownloadOperation =
        readOnPlanner(completion, ::readProtectedDownloadAssets)

    public fun downloadedAsset(rawId: String): AppleDownloadedTrackAssetDto? = try {
        requireReconciled()
        requireNotNull(offline).downloadedAsset(account.providerInstanceId, rawId).let {
            AppleDownloadedTrackAssetDto(it.rawId, it.artist, it.title, it.artworkKey, it.trackArtworkKey)
        }
    } catch (_: Throwable) { null }

    public fun isManualDownload(downloadIdentifier: String): Boolean = try {
        requireReconciled()
        requireNotNull(engine).isManualDownload(DownloadId(downloadIdentifier))
    } catch (_: Throwable) { true }

    public fun clearResumeDataForAutomaticDownloads() {
        try {
            requireReconciled()
            requireNotNull(engine).clearResumeDataForAutomaticDownloads(account.providerInstanceId)
        } catch (_: Throwable) { }
    }

    public fun setAutomaticDownloadsEnabled(enabled: Boolean, allowNewDownloads: Boolean, credentialGeneration: Long, wallClockMilliseconds: Long): AppleOfflineLibraryChangeDto = try {
        requireReconciled()
        val policy = requireNotNull(offline)
        val changed = policy.setAutomaticDownloadsEnabled(account.providerInstanceId, enabled)
        val reconciled = if (enabled) policy.reconcileFromSeenCache(account.providerInstanceId, credentialGeneration, wallClockMilliseconds,
            allowNewDownloads = allowNewDownloads) else changed
        AppleOfflineLibraryChangeDto(reconciled.removed.map { it.downloadId.value }, true, null)
    } catch (_: Throwable) { AppleOfflineLibraryChangeDto(emptyList(), false, "persistence") }

    /**
     * Decides off the main thread whether [reconcileMyLibrary] would change anything, and reads
     * what [missingAutomaticDownloadDetails] would answer. Call on the main thread; nothing here
     * reads the database on it. [completion] runs once, on the main thread, unless the operation is
     * cancelled. Closing the client does not cancel it: a plan that finishes after close answers
     * `needsReconcile` true, and the caller drops answers from a closed client. The answer can be
     * stale by the time it arrives: run it
     * again after every change, and treat `needsReconcile` false as "nothing to do for the state
     * this plan read", never as a verdict on a later one.
     */
    public fun planMyLibraryReconcile(
        allowNewDownloads: Boolean,
        completion: (AppleMyLibraryReconcilePlanDto) -> Unit,
    ): AppleDownloadOperation {
        // Captured on the caller's thread from memory: the policy's binding and protected set.
        val held = if (reconciled && !closed && !initializationFailed) engine?.heldMediaBinding(account.providerInstanceId) else null
        val protected = offline?.protectedIdentities().orEmpty()
        val serverId = account.providerInstanceId
        return AppleDownloadOperationImpl(scope) {
            val plan = if (held == null) null else try {
                withContext(plannerLane) { openPlanner()?.plan(serverId, held.epoch, protected, allowNewDownloads) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) { null }
            val dto = AppleMyLibraryReconcilePlanDto(
                plan?.needsReconcile ?: true,
                plan?.hydration?.let { AppleOfflineLibraryHydrationDto(it.enabled, it.albumIds, it.trackIds, it.playlistIds) },
            )
            try { completion(dto) } catch (_: Throwable) { }
        }
    }

    private fun <T> readOnPlanner(completion: (T?) -> Unit, read: (DulcetDatabase, String) -> T): AppleDownloadOperation {
        val serverId = account.providerInstanceId
        val held = if (reconciled && !closed && !initializationFailed) engine?.heldMediaBinding(serverId) else null
        var answered = false
        // Whoever waits for the answer gets one, also when the account is closed first.
        return AppleDownloadOperationImpl(scope, onCancel = { if (!answered) completion(null) }) {
            withContext(plannerLane) {
                val result = if (held == null) null else try {
                    openPlanner()?.readBound(serverId, held.epoch) { read(it, serverId) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) { null }
                currentCoroutineContext().ensureActive()
                answered = true
                try { completion(result) } catch (_: Throwable) { }
            }
        }
    }

    /** Planner lane only. */
    private fun openPlanner(): OfflineLibraryReconcilePlanner? {
        if (plannerClosed) return null
        planner?.let { return it }
        // Its own pool: a plan never waits for, or holds, the connection the main thread reads on.
        val driver = DulcetDriverFactory(databaseName = databaseName).createIndependentDriver()
        plannerDriver = driver
        return OfflineLibraryReconcilePlanner(DulcetDatabase(driver)).also { planner = it }
    }

    public fun reconcileMyLibrary(allowNewDownloads: Boolean, credentialGeneration: Long, wallClockMilliseconds: Long): AppleOfflineLibraryChangeDto = try {
        requireReconciled()
        val changed = requireNotNull(offline).reconcileFromSeenCache(account.providerInstanceId, credentialGeneration, wallClockMilliseconds,
            allowNewDownloads = allowNewDownloads)
        AppleOfflineLibraryChangeDto(changed.removed.map { it.downloadId.value }, changed.queued.isNotEmpty() || changed.removed.isNotEmpty(), null)
    } catch (_: Throwable) { AppleOfflineLibraryChangeDto(emptyList(), false, "persistence") }

    public fun playlistDownload(playlistId: String): ApplePlaylistDownloadDto =
        playlistDownload(playlistId, allowAutomaticDownloads = true)

    public fun playlistDownload(playlistId: String, allowAutomaticDownloads: Boolean): ApplePlaylistDownloadDto = try {
        requireReconciled()
        val summary = requireNotNull(offline).playlistDownloadSummary(
            account.providerInstanceId,
            playlistId,
            waitingForWiFiPredicate(allowAutomaticDownloads, retained = true),
        )
        ApplePlaylistDownloadDto(summary.wanted, summary.automatic, summary.songCount, summary.downloadedCount,
            summary.pendingCount, summary.songsKnown, null, summary.waitingForWiFiCount, summary.failedCount)
    } catch (_: Throwable) { ApplePlaylistDownloadDto(false, false, 0, 0, 0, false, "persistence") }

    /** Download a playlist, or remove its download, then queue or release its songs at once. */
    public fun setPlaylistDownload(playlistId: String, wanted: Boolean, allowNewDownloads: Boolean,
        credentialGeneration: Long, wallClockMilliseconds: Long): AppleOfflineLibraryChangeDto = try {
        requireReconciled()
        val policy = requireNotNull(offline)
        policy.setPlaylistDownload(account.providerInstanceId, playlistId, wanted, wallClockMilliseconds)
        if (wanted) policy.failedPlaylistDownloads(account.providerInstanceId, playlistId).forEach { startOver(it, wallClockMilliseconds) }
        val changed = policy.reconcileFromSeenCache(account.providerInstanceId, credentialGeneration, wallClockMilliseconds,
            allowNewDownloads = allowNewDownloads)
        AppleOfflineLibraryChangeDto(changed.removed.map { it.downloadId.value }, true, null)
    } catch (_: Throwable) { AppleOfflineLibraryChangeDto(emptyList(), false, "persistence") }

    public fun setCacheBudgetBytes(bytes: Long): Boolean = try {
        requireReconciled()
        requireNotNull(offline).setCacheBudgetBytes(account.providerInstanceId, bytes)
        true
    } catch (_: Throwable) { false }

    public val artworkOwnershipRevision: Long
        get() = offline?.artworkOwnershipRevision(account.providerInstanceId) ?: -1

    public val needsArtworkRefresh: Boolean
        get() = offline?.needsArtworkRefresh(account.providerInstanceId) == true

    public fun acknowledgeArtworkOwners(revision: Long, retainsStreamArtwork: Boolean): Boolean =
        offline?.acknowledgeArtworkOwners(account.providerInstanceId, revision, retainsStreamArtwork) == true

    public fun trimStreamingCacheToBudget(): Boolean = try {
        requireReconciled()
        requireNotNull(offline).trimCacheToBudget(account.providerInstanceId)
    } catch (_: Throwable) { false }

    public fun clearStreamingCache(): Boolean = try {
        requireReconciled()
        requireNotNull(offline).clearCache(account.providerInstanceId)
        true
    } catch (_: Throwable) { false }

    public fun protectPlaybackItems(rawIds: List<String>) {
        try {
            requireReconciled()
            val ids = rawIds.toSet()
            val protectedStreamIdentities = rawIds.flatMap { rawId ->
                PLAYABLE_CONTAINERS.flatMap { container ->
                    listOf(DownloadIdentity(account.providerInstanceId, rawId, "stream:${container.name}")) +
                        StreamingQuality.entries.map { quality ->
                            DownloadIdentity(account.providerInstanceId, rawId, streamCacheProfile(container, quality))
                        }
                }
            }
            requireNotNull(offline).setProtectedIdentities(
                ids.flatMap { requireNotNull(engine).recordsForItem(account.providerInstanceId, it) }.map { it.identity }.toSet() +
                    protectedStreamIdentities,
            )
        } catch (_: Throwable) { }
    }

    public fun beginStreamingCache(rawId: String, container: AudioContainer, totalLength: Long,
        durationMilliseconds: Long, rangeStart: Long, credentialGeneration: Long, wallClockMilliseconds: Long): String? =
        beginStreamingCacheForQuality(
            rawId, container, StreamingQuality.Original.wireName,
            totalLength, durationMilliseconds, rangeStart, credentialGeneration, wallClockMilliseconds,
        )

    public fun beginStreamingCacheForQuality(
        rawId: String,
        container: AudioContainer,
        qualityWireName: String,
        totalLength: Long,
        durationMilliseconds: Long,
        rangeStart: Long,
        credentialGeneration: Long,
        wallClockMilliseconds: Long,
    ): String? = try {
        requireReconciled()
        check(!identityRejected)
        val quality = StreamingQuality.fromWireName(qualityWireName) ?: StreamingQuality.Original
        val source = database?.database?.offlineLibraryQueries?.selectSourceSnapshot(account.providerInstanceId, rawId)?.executeAsOneOrNull()
        requireNotNull(offline).beginCacheWrite(
            DownloadRequest(
                DownloadIdentity(account.providerInstanceId, rawId, streamCacheProfile(container, quality)),
                container,
                PlaybackContentLength.Exact(totalLength),
                DownloadServerSnapshot(source?.duration_milliseconds ?: durationMilliseconds.takeIf { it >= 0 }, source?.size_bytes),
                credentialGeneration,
                wallClockMilliseconds,
            ),
            responseStatus = 206,
            rangeStart = rangeStart,
        )?.writeId
    } catch (_: Throwable) { null }

    public fun appendStreamingCache(writeId: String, bytes: NSData, offset: Long): Boolean = try {
        check(!identityRejected)
        requireNotNull(offline).appendCacheWrite(writeId, bytes.toDownloadByteArray(), offset)
    } catch (_: Throwable) { false }

    public fun appendStreamingCacheRange(writeId: String, bytes: NSData, offset: Long): StreamCacheAppendResult = try {
        check(!identityRejected)
        requireNotNull(offline).appendCacheRange(writeId, bytes.toDownloadByteArray(), offset)
    } catch (_: Throwable) { StreamCacheAppendResult.Rejected }

    public fun isStreamingCacheWriteComplete(writeId: String): Boolean = try {
        offline?.isCacheWriteComplete(writeId) == true
    } catch (_: Throwable) { false }

    public fun planArtworkCache(evictableBytes: Long, pinnedBytes: Long, reservationBytes: Long): ArtworkCacheBudgetPlan? = try {
        requireReconciled()
        requireNotNull(offline).planArtworkCache(account.providerInstanceId, evictableBytes, pinnedBytes, reservationBytes)
    } catch (_: Throwable) { null }

    public fun planArtworkCacheForBudget(evictableBytes: Long, pinnedBytes: Long, reservationBytes: Long,
        budgetBytes: Long): ArtworkCacheBudgetPlan? = try {
        requireReconciled()
        requireNotNull(offline).planArtworkCache(account.providerInstanceId, evictableBytes, pinnedBytes,
            reservationBytes, budgetBytesOverride = budgetBytes)
    } catch (_: Throwable) { null }

    public fun planClearArtworkCache(evictableBytes: Long, pinnedBytes: Long): ArtworkCacheBudgetPlan? = try {
        requireReconciled()
        requireNotNull(offline).planClearCache(account.providerInstanceId, evictableBytes, pinnedBytes)
    } catch (_: Throwable) { null }

    /**
     * Reads what an artwork trim's plans need from the database off the main thread, on My
     * Library's planner lane and connection, so a cover arriving costs the main thread no SQLite.
     * Call on the main thread; [completion] runs once, on the main thread, unless the operation is
     * cancelled, with null when the client is not reconciled, is closed, or holds another binding
     * than the one stored: plan with [planArtworkCache] then. The answer can be stale by the time
     * it arrives; read it again for each trim.
     */
    public fun readArtworkCacheInputs(completion: (ArtworkCacheInputs?) -> Unit): AppleDownloadOperation {
        // Captured on the caller's thread from memory: the policy's binding and protected set.
        val held = if (reconciled && !closed && !initializationFailed) engine?.heldMediaBinding(account.providerInstanceId) else null
        val protected = offline?.protectedIdentities().orEmpty()
        val serverId = account.providerInstanceId
        return AppleDownloadOperationImpl(scope) {
            val inputs = if (held == null) null else try {
                withContext(plannerLane) { openPlanner()?.artworkCacheInputs(serverId, held.epoch, protected) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) { null }
            try { completion(inputs) } catch (_: Throwable) { }
        }
    }

    /**
     * [planArtworkCache], [planArtworkCacheForBudget] or [planClearArtworkCache] from [inputs]
     * ([readArtworkCacheInputs]), in memory: [budgetBytes] applies when [overridesBudget], and a
     * clear is a budget of zero.
     */
    public fun planArtworkCacheWithInputs(inputs: ArtworkCacheInputs, evictableBytes: Long, pinnedBytes: Long,
        reservationBytes: Long, budgetBytes: Long, overridesBudget: Boolean): ArtworkCacheBudgetPlan? = try {
        requireReconciled()
        requireNotNull(offline).planArtworkCache(account.providerInstanceId, evictableBytes, pinnedBytes,
            reservationBytes, if (overridesBudget) budgetBytes else null, inputs)
    } catch (_: Throwable) { null }

    public fun finishStreamingCache(writeId: String, totalLength: Long, wallClockMilliseconds: Long): Boolean = try {
        check(!identityRejected)
        val result = requireNotNull(offline).finishCacheWrite(writeId,
            // Live response headers already passed the wire validator. A local file has no
            // HTTP header, so use the same binary file type as verifyOffline, not a missing type.
            DownloadResponseMetadata("application/octet-stream", PlaybackContentLength.Exact(totalLength)), wallClockMilliseconds)
        result is DownloadPromotionResult.Promoted || result is DownloadPromotionResult.AlreadyPromoted
    } catch (_: Throwable) { false }

    public fun abortStreamingCache(writeId: String) {
        try { offline?.abortCacheWrite(writeId) } catch (_: Throwable) { }
    }

    public fun removeAccountData(): AppleDownloadAccountRemovalOutcomeDto = removeAccountDataWithin(Long.MAX_VALUE, false)

    public fun removeAccountDataWithin(timeoutMillis: Long, deferFiles: Boolean): AppleDownloadAccountRemovalOutcomeDto = try {
        openPolicy()
        offline?.close()
        requireNotNull(engine).removeAccountData(account.providerInstanceId, timeoutMillis.milliseconds, deferFiles)
        AppleDownloadAccountRemovalOutcomeDto(null)
    } catch (_: Throwable) {
        AppleDownloadAccountRemovalOutcomeDto("persistence")
    }

    public fun close() {
        closed = true
        // Behind any plan already running on the lane, which is serial.
        CoroutineScope(plannerLane).launch {
            plannerClosed = true
            planner = null
            try { plannerDriver?.close() } catch (_: Throwable) { }
            plannerDriver = null
        }
        try { offline?.close() } catch (_: Throwable) { }
        try {
            requestClient?.close()
        } catch (_: Throwable) {
        }
        try {
            wireClient?.close()
        } catch (_: Throwable) {
        }
        try {
            database?.close()
        } catch (_: Throwable) {
        }
        requestClient = null
        wireClient = null
        database = null
        engine = null
        offline = null
        reconciled = false
    }

    /** Closes every network client while retaining the durable policy and local-file access. */
    public fun closeNetworkAccess() {
        verifiedIdentityConnection = null
        try {
            requestClient?.close()
        } catch (_: Throwable) {
        }
        try {
            wireClient?.close()
        } catch (_: Throwable) {
        }
        requestClient = null
        wireClient = null
    }

    private fun openPolicy(): DownloadPolicyEngine {
        check(!closed && !initializationFailed)
        engine?.let { check(it.isMediaBindingCurrent()); return it }
        require(databaseName.isNotBlank())
        require(downloadRootPath.isNotBlank())
        val opened = DulcetDriverFactory(databaseName = databaseName).openDulcetDatabase()
        database = opened
        wireClient = PlaybackWireClient(account)
        requestClient = AuthenticatedEndpointClient(
            credentials = AuthenticatedEndpointCredentials(
                normalizedBaseUrl = account.normalizedBaseUrl,
                username = account.username,
                password = account.password,
                allowLocalHttp = account.allowLocalHttp,
            ),
            operationName = "download.apple-background",
        )
        return DownloadPolicyEngine(
            opened.database,
            DownloadFileStore(downloadRootPath, okio.FileSystem.SYSTEM, ::cloneDownloadFileOnApple),
            keepsResumeDataInFiles = true,
        ).also {
            bindingPurgedDownloadIds = it.bindMedia(DownloadMediaBinding(
                account.providerInstanceId, account.normalizedBaseUrl, account.username,
            )).purgedDownloadIds
            // Downloads can reconcile before the asynchronously opened reader. Establish its
            // metadata binding now, so automatic projection cannot consume the previous user's
            // My Library. The independently acquired media epoch survives this cache purge.
            SeenCacheStore(opened, SeenCacheWallClock { wallClockNow() }).bind(CacheBinding(account.providerInstanceId, account.normalizedBaseUrl, account.username))
            engine = it
            offline = OfflineLibraryPolicy(opened.database, it)
        }
    }

    private suspend fun prepare(
        scheduled: DownloadScheduleResult.Start,
        failureWallClockMilliseconds: Long,
    ): AppleDownloadPreparationOutcomeDto {
        val row = scheduled.record
        if (downloadQuality == DownloadQuality.Original) {
            val policy = requireNotNull(engine)
            for (candidate in policy.originalStreamCacheCandidates(row.downloadId)) {
                val copied = withContext(Dispatchers.Default) {
                    policy.copyCandidateToTemporary(candidate)
                }
                requireReconciled()
                if (identityRejected) {
                    return AppleDownloadPreparationOutcomeDto(null, "interrupted", "serverIdentityChanged", null)
                }
                if (!copied) continue
                val promoted = policy.completeOriginalStreamCachePromotion(row.downloadId, candidate)
                if (promoted is DownloadPromotionResult.Promoted || promoted is DownloadPromotionResult.AlreadyPromoted) {
                    clearMeteredOverride(row.downloadId)
                    return AppleDownloadPreparationOutcomeDto(
                        prepared = null,
                        terminalState = "downloaded",
                        errorKind = null,
                        retryNotBeforeWallClock = null,
                        failedRawId = row.identity.rawId,
                    )
                }
            }
        }
        val identityFailure = validateServerIdentityForPreparation()
        requireReconciled()
        if (identityFailure != null) return preparationFailed(row, identityFailure, failureWallClockMilliseconds)
        val sessionId = PlaybackSessionId("download-session:${secureRandomBytes(16).toLowerHex()}")
        val attemptId = AttemptId("download-attempt:${secureRandomBytes(16).toLowerHex()}")
        val activeQuality = downloadQuality
        val sourceContainer = database?.database?.seenCacheQueries
            ?.selectTrack(account.providerInstanceId, row.identity.rawId)
            ?.executeAsOneOrNull()
            ?.source_container
            ?.let { runCatching { audioContainerFromCacheWireName(it) }.getOrNull() }
            ?: row.expectedContainer
        val resolution = requireNotNull(wireClient).resolve(
            PlaybackResolveRequest(
                playbackSessionId = sessionId,
                attemptId = attemptId,
                itemId = ProviderItemId(account.providerInstanceId, row.identity.rawId),
                sourceContainer = sourceContainer,
                supportsTranscodingExtension = false,
                deviceProfile = downloadDeviceProfile(),
                legacyPreference = LegacyPlaybackPreference(format = null, maxBitRateKbps = null),
                legacyTimeOffset = null,
            ).withDownloadQuality(activeQuality),
        )
        requireReconciled() // The network suspension may have outlived this account binding.
        if (identityRejected) return AppleDownloadPreparationOutcomeDto(null, "interrupted", "serverIdentityChanged", null)
        if (resolution is PlaybackResolutionResult.Failed) {
            val error = resolution.error
            if (holdsQueue(error, row.downloadId)) waitForServer(error)
            return preparationFailed(row, error, failureWallClockMilliseconds)
        }
        val resolvedPlan = (resolution as PlaybackResolutionResult.Resolved).plan
        val isTranscoded = resolvedPlan.isTranscoded()
        val plan = resolvedPlan.asDownload(isDulcetServer)
        val effectiveQuality = if (isTranscoded) activeQuality else DownloadQuality.Original
        val supportsByteRanges = if (!isTranscoded) {
            true
        } else {
            val discovered = discoverExtensions()
            requireReconciled()
            if (identityRejected) return AppleDownloadPreparationOutcomeDto(null, "interrupted", "serverIdentityChanged", null)
            1 in discovered?.get("dulcetMp3Ranges").orEmpty()
        }
        val policy = requireNotNull(engine)
        policy.recordTransferQuality(row.downloadId, effectiveQuality, plan.expectedContainer)
        if (!supportsByteRanges) {
            policy.clearResumeData(row.downloadId)
        }
        val prepared = requireNotNull(requestClient).prepareGetRequest(
            endpoint = plan.endpoint,
            parameters = plan.parameters,
        )
        val isManual = policy.isManualDownload(row.identity)
        return AppleDownloadPreparationOutcomeDto(
            prepared = ApplePreparedDownloadDto(
                downloadIdentifier = scheduled.platformTaskIdentifier,
                rawId = row.identity.rawId,
                url = prepared.url,
                hostHeader = prepared.hostHeader,
                temporaryFilePath = scheduled.temporaryFilePath,
                routeBaseUrl = prepared.routeBaseUrl,
                routeGeneration = prepared.routeGeneration ?: -1,
                routeAttemptGeneration = prepared.routeAttemptGeneration ?: -1,
                isExplicit = isManual,
                isTranscoded = isTranscoded,
                allowsResume = supportsByteRanges,
                authorization = prepared.authorization,
                // A range makes the server convert the song to its end first, so that the FLAC names its length.
                rangeHeader = "bytes=0-".takeIf { plan.isKeptWhole() },
            ),
            terminalState = null,
            errorKind = null,
            retryNotBeforeWallClock = null,
        )
    }

    private fun preparationFailed(row: DownloadRecord, error: DomainError, now: Long): AppleDownloadPreparationOutcomeDto {
        val policy = requireNotNull(engine)
        if (error == DomainError.Protocol.ServerIdentityChanged || !canDownload || serverNotBefore > clock()) {
            policy.yieldDownload(row.downloadId, now)
            return AppleDownloadPreparationOutcomeDto(null, "queued", error.appleDownloadKind(),
                serverNotBefore.takeIf { it > 0 }, failedRawId = row.identity.rawId)
        }
        val retry = policy.recordFailure(row.downloadId, error, now)
        val exhausted = retry?.exhausted == true
        return AppleDownloadPreparationOutcomeDto(null, if (exhausted) "failed" else "interrupted",
            error.appleDownloadKind(), retry?.retryAtWallClock, retryExhausted = exhausted, failedRawId = row.identity.rawId)
    }

    private suspend fun prepareScheduled(
        policy: DownloadPolicyEngine,
        context: DownloadSchedulingContext,
        eligibleOnCurrentNetwork: (DownloadRecord) -> Boolean = { true },
        prioritize: (DownloadRecord) -> Boolean = { false },
    ): AppleDownloadPreparationOutcomeDto = if (serverNotBefore > clock()) {
        AppleDownloadPreparationOutcomeDto(null, "queued", "serverBusy", serverNotBefore)
    } else when (val scheduled = policy.schedule(context, eligibleOnCurrentNetwork, prioritize, retriesLast = true)) {
        is DownloadScheduleResult.Start -> prepare(scheduled, context.wallClockMilliseconds)
        DownloadScheduleResult.NothingQueued, DownloadScheduleResult.WaitingForUnmeteredNetwork -> AppleDownloadPreparationOutcomeDto(
            null, if (scheduled == DownloadScheduleResult.NothingQueued) "queued" else "waitingForWiFi", null,
            policy.nextRetryNotBefore(account.providerInstanceId, context.allowAutomaticDownloads, eligibleOnCurrentNetwork),
        )
        DownloadScheduleResult.DiskBudgetExceeded ->
            AppleDownloadPreparationOutcomeDto(null, null, "diskBudgetExceeded", null)
        DownloadScheduleResult.NotEnoughSpace ->
            AppleDownloadPreparationOutcomeDto(null, "waitingForSpace", null, null)
        DownloadScheduleResult.TranscodeBudgetReservedForPlayback ->
            AppleDownloadPreparationOutcomeDto(null, "queued", null, null)
    }

    private fun schedulingContext(
        wallClockMilliseconds: Long,
        diskBudgetBytes: Long,
        unknownLengthReservationBytes: Long,
        allowAutomaticDownloads: Boolean = true,
    ): DownloadSchedulingContext = DownloadSchedulingContext(
        serverId = account.providerInstanceId,
        wallClockMilliseconds = wallClockMilliseconds,
        diskBudgetBytes = diskBudgetBytes,
        unknownLengthReservationBytes = unknownLengthReservationBytes,
        activeTranscodes = ActiveTranscodeCounts(),
        playbackSessionActive = false,
        allowAutomaticDownloads = allowAutomaticDownloads,
    )

    private fun originalIdentity(rawId: String): DownloadIdentity = DownloadIdentity(
        account.providerInstanceId,
        rawId,
        DownloadIdentity.ORIGINAL_PROFILE,
    )

    private fun requireReconciled() {
        check(reconciled) { "download reconciliation must finish before subsystem use" }
        check(isMediaBindingCurrent()) { "media binding was revoked" }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun cloneDownloadFileOnApple(source: Path, destination: Path): Boolean =
    NSFileManager.defaultManager.copyItemAtPath(source.toString(), toPath = destination.toString(), error = null)

private class AppleDownloadOperationImpl(
    scope: CoroutineScope,
    onCancel: () -> Unit = {},
    block: suspend () -> Unit,
) : AppleDownloadOperation {
    private val job: Job = scope.launch(start = CoroutineStart.LAZY) { block() }

    init {
        job.invokeOnCompletion { if (it is CancellationException) onCancel() }
        scope.launch { job.start() }
    }

    override fun cancel() {
        job.cancel()
    }
}

private fun DownloadState?.appleState(): String = when (this) {
    null -> "notDownloaded"
    DownloadState.Queued -> "queued"
    DownloadState.Downloading -> "downloading"
    DownloadState.Interrupted -> "interrupted"
    DownloadState.Complete -> "downloaded"
    DownloadState.Stale -> "stale"
}

private fun DomainError.isDownloadRefusal(): Boolean =
    this is DomainError.Auth && this !is DomainError.Auth.CrossOriginRedirectRejected &&
        this != DomainError.Auth.UnsupportedAuthenticationChallenge

private fun DomainError.isServerAway(): Boolean = when (this) {
    is DomainError.Transport, is DomainError.Security, is DomainError.Server.Busy -> true
    is DomainError.Protocol -> this != DomainError.Protocol.ServerIdentityChanged
    is DomainError.Auth -> !isDownloadRefusal()
    is DomainError.Server.HttpStatus -> status in 300..399 || status in 500..599 || status == 408
    is DomainError.Server.Unknown -> code in 500..599 || code == 408
    else -> false
}

/** Five seconds have doubled to a quarter of an hour by then. */
private const val LONGEST_SERVER_WAIT = 9

private fun DomainError.appleDownloadKind(): String = when (this) {
    DomainError.Protocol.ServerIdentityChanged -> "serverIdentityChanged"
    DomainError.Transport.Cancelled -> "cancelled"
    DomainError.Transport.Timeout -> "timeout"
    DomainError.Transport.Unreachable -> "transport"
    is DomainError.Security.TlsUntrusted -> "tlsUntrusted"
    is DomainError.Security -> "security"
    DomainError.Auth.InvalidCredentials -> "authentication"
    DomainError.Auth.Forbidden, DomainError.Server.HttpStatus(403) -> "forbidden"
    is DomainError.Auth -> "authentication"
    is DomainError.Server.Busy -> "serverBusy"
    is DomainError.Server -> "server"
    is DomainError.Protocol -> "protocol"
    DomainError.Playback.NoPlayableSource -> "unsupportedPlan"
    is DomainError.Input.InvalidServerUrl -> "input"
    is DomainError.CapabilityUnsupported -> "unsupportedPlan"
}

private fun downloadDeviceProfile(): PlaybackDeviceProfile = PlaybackDeviceProfile(
    name = "Dulcet download",
    platform = "macOS",
    maxAudioBitrate = 1_000_000,
    maxTranscodingAudioBitrate = 320_000,
    directPlayProfiles = listOf(
        DirectPlayAudioProfile(
            containers = PLAYABLE_CONTAINERS,
            // E-AC-3 is a Dolby Atmos mix's codec (§29.4): listed so no decision turns one into MP3.
            audioCodecs = listOf("mp3", "aac", "flac", "vorbis", "pcm", "eac3"),
            maxAudioChannels = 8,
        ),
    ),
    transcodingProfiles = listOf(
        TranscodingAudioProfile(AudioContainer.Mp3, "mp3", maxAudioChannels = 2),
    ),
)

@OptIn(ExperimentalForeignApi::class)
private fun NSData.toDownloadByteArray(): ByteArray {
    if (length == 0UL) return ByteArray(0)
    val result = ByteArray(length.toInt())
    result.usePinned { pinned -> memcpy(pinned.addressOf(0), bytes, length) }
    return result
}

@OptIn(ExperimentalForeignApi::class)
private fun ByteArray.toNSData(): NSData = usePinned { pinned ->
    val data = NSMutableData()
    data.setLength(size.toULong())
    memcpy(data.mutableBytes, pinned.addressOf(0), size.toULong())
    data
}



public class AppleMixCandidate internal constructor(
    public val rawId: String,
    public val marked: Long,
    public val stereoPath: String,
)
