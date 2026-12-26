package com.legitimateapps.dulcet.core

import com.legitimateapps.dulcet.database.DulcetDatabase
import okio.Buffer
import okio.FileMetadata
import okio.FileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import kotlin.math.max
import kotlin.time.Duration
import kotlin.time.TimeSource
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Opaque server and provider identifiers remain strings throughout the download subsystem. */
public data class DownloadIdentity(
    val serverId: String,
    val rawId: String,
    val transcodeProfile: String,
) {
    init {
        require(serverId.isNotBlank())
        require(rawId.isNotBlank())
        require(transcodeProfile.isNotBlank())
    }

    public val isTranscoded: Boolean get() = transcodeProfile != ORIGINAL_PROFILE

    public companion object {
        public const val ORIGINAL_PROFILE: String = "original"
    }
}

public data class DownloadId(val value: String) {
    init {
        require(value.isNotBlank())
    }
}

public enum class DownloadState {
    Queued,
    Downloading,
    Interrupted,
    Complete,
    Stale,
}

public data class DownloadServerSnapshot(
    val durationMilliseconds: Long?,
    val sizeBytes: Long?,
) {
    init {
        require(durationMilliseconds == null || durationMilliseconds >= 0)
        require(sizeBytes == null || sizeBytes >= 0)
    }
}

public data class DownloadRequest(
    val identity: DownloadIdentity,
    val expectedContainer: AudioContainer,
    val declaredContentLength: PlaybackContentLength?,
    val serverSnapshot: DownloadServerSnapshot,
    val credentialGeneration: Long,
    val wallClockMilliseconds: Long,
) {
    init {
        require(credentialGeneration >= 0)
    }
}

public data class DownloadRecord(
    val identity: DownloadIdentity,
    val downloadId: DownloadId,
    val state: DownloadState,
    val fileRelativePath: String,
    /** Exact server length before promotion, then the exact observed closed-file length. */
    val exactByteLength: Long?,
    val fileSizeBytes: Long,
    val expectedContainer: AudioContainer,
    val serverSnapshot: DownloadServerSnapshot,
    val enqueueSequence: Long,
    val credentialGeneration: Long,
    val retryAttempt: Long,
    val retryNotBeforeWallClock: Long?,
    val updatedAtWallClock: Long,
    val platformResumeData: ByteArray?,
    val resumeDataCreatedAtWallClock: Long?,
    /** What the promoted file actually holds (spec §14.5): codec wire name and cap bitrate, if transcoded. */
    val deliveredCodec: String? = null,
    val deliveredBitRateKbps: Int? = null,
    /** Quality wire name active for an in-flight transfer; cleared on promotion or reset. */
    val transferQuality: String? = null,
) {
    init {
        require(fileSizeBytes >= 0)
        require(enqueueSequence >= 0)
        require(credentialGeneration >= 0)
        require(retryAttempt >= 0)
        require(deliveredBitRateKbps == null || deliveredBitRateKbps > 0)
    }

    override fun equals(other: Any?): Boolean = other is DownloadRecord &&
        identity == other.identity &&
        downloadId == other.downloadId &&
        state == other.state &&
        fileRelativePath == other.fileRelativePath &&
        exactByteLength == other.exactByteLength &&
        fileSizeBytes == other.fileSizeBytes &&
        expectedContainer == other.expectedContainer &&
        serverSnapshot == other.serverSnapshot &&
        enqueueSequence == other.enqueueSequence &&
        credentialGeneration == other.credentialGeneration &&
        retryAttempt == other.retryAttempt &&
        retryNotBeforeWallClock == other.retryNotBeforeWallClock &&
        updatedAtWallClock == other.updatedAtWallClock &&
        platformResumeData.contentEqualsNullable(other.platformResumeData) &&
        resumeDataCreatedAtWallClock == other.resumeDataCreatedAtWallClock &&
        deliveredCodec == other.deliveredCodec &&
        deliveredBitRateKbps == other.deliveredBitRateKbps &&
        transferQuality == other.transferQuality

    override fun hashCode(): Int = downloadId.hashCode()
}

public data class OutstandingDownloadTask(val downloadId: DownloadId)

public data class DownloadReconciliationResult(
    val taskIdsToCancel: Set<DownloadId>,
    val interruptedRows: Set<DownloadId>,
    val recoveredPromotions: Set<DownloadId>,
    val deletedTemporaryFiles: Set<DownloadId>,
    val missingFileRawIds: Set<String> = emptySet(),
)

/** One stored file to check by its metadata: where it should be and its recorded length, if any. */
public data class StoredFileCheck(
    val downloadId: DownloadId,
    val path: String,
    val exactByteLength: Long?,
)

public data class StoredFilesVerificationResult(
    val missingDownloadIds: Set<DownloadId>,
    val missingFileRawIds: Set<String>,
    val removedCacheIds: Set<DownloadId>,
)

public sealed interface DownloadScheduleResult {
    public data class Start(
        val record: DownloadRecord,
        /** Stable task identifier; executors must also persist this as their platform task tag. */
        val platformTaskIdentifier: String,
        val temporaryFilePath: String,
    ) : DownloadScheduleResult

    public data object NothingQueued : DownloadScheduleResult
    public data object DiskBudgetExceeded : DownloadScheduleResult
    /** The device itself has no room now. */
    public data object NotEnoughSpace : DownloadScheduleResult
    public data object TranscodeBudgetReservedForPlayback : DownloadScheduleResult
    /** Downloads are queued, but none can start on the current network. */
    public data object WaitingForUnmeteredNetwork : DownloadScheduleResult
}

/**
 * What the device can still take, as its system answers (spec §14.6): [automaticBytes] for songs that
 * load by themselves, [requestedBytes] for those somebody asked for. Both before the downloads on
 * their way, which the scheduler takes off.
 */
public data class DownloadFreeSpace(val automaticBytes: Long, val requestedBytes: Long)

public data class DownloadSchedulingContext(
    val serverId: String,
    val wallClockMilliseconds: Long,
    val diskBudgetBytes: Long,
    val unknownLengthReservationBytes: Long,
    val activeTranscodes: ActiveTranscodeCounts,
    /** True even for direct playback, so a future transcode slot remains available. */
    val playbackSessionActive: Boolean = false,
    /** False on expensive/constrained networks unless automatic downloads over cellular are enabled. */
    val allowAutomaticDownloads: Boolean = true,
    /** Null where the platform folds its free space into [diskBudgetBytes]. */
    val freeSpace: DownloadFreeSpace? = null,
) {
    init {
        require(serverId.isNotBlank())
        require(diskBudgetBytes >= 0)
        require(unknownLengthReservationBytes >= 0)
    }
}

public sealed interface DownloadPromotionResult {
    public data class Promoted(val record: DownloadRecord) : DownloadPromotionResult
    public data class AlreadyPromoted(val record: DownloadRecord) : DownloadPromotionResult
    public data class Rejected(val error: DomainError) : DownloadPromotionResult
    public data object MissingTemporaryFile : DownloadPromotionResult
    public data object UnknownDownload : DownloadPromotionResult
}

public data class DownloadResponseMetadata(
    val contentType: String?,
    val contentLength: PlaybackContentLength?,
)

public class LocalPlaybackPlan internal constructor(
    val downloadId: DownloadId,
    val identity: DownloadIdentity,
    val container: AudioContainer,
    val exactByteLength: Long,
    internal val absolutePath: String,
    val deliveredCodec: String? = null,
    val deliveredBitRateKbps: Int? = null,
) : PlaybackPlan

public sealed interface OfflinePlaybackPlanResult {
    public data class Available(val plan: LocalPlaybackPlan) : OfflinePlaybackPlanResult
    public data object NotDownloaded : OfflinePlaybackPlanResult
    public data object MissingFile : OfflinePlaybackPlanResult
}

public sealed interface OfflinePlaybackLoadResult {
    public data class Audio(val bytes: ByteArray, val plan: LocalPlaybackPlan) : OfflinePlaybackLoadResult
    public data object MissingFile : OfflinePlaybackLoadResult
    public data object InvalidFile : OfflinePlaybackLoadResult
}

public enum class OfflinePlaybackVerification {
    Valid,
    MissingFile,
    InvalidFile,
}

public sealed interface DownloadResumeDecision {
    public data class Resume(val data: ByteArray) : DownloadResumeDecision
    public data object RestartFromZero : DownloadResumeDecision
}

public data class DownloadRetryDecision(
    val attempt: Long,
    val retryAtWallClock: Long,
    /** True once the per-download automatic retry ceiling is reached and retries stop. */
    val exhausted: Boolean = false,
)

internal class HeldMediaBinding(val epoch: String?)

internal class DownloadPolicyEngine(
    private val database: DulcetDatabase,
    internal val files: DownloadFileStore,
    private val transcodeBudget: PlaybackTranscodeBudget = PlaybackTranscodeBudget(),
    /**
     * What Apple's system keeps of a cut transfer holds the whole request, sign-in included. It lies among the
     * download files then, which no backup takes, and the database only has a mark.
     */
    private val keepsResumeDataInFiles: Boolean = false,
) {
    private val store = SqlDownloadStore(database)
    private var reconciled = false
    private val mediaBindingEpochs = mutableMapOf<String, String?>()
    private var explicitlyBound = false

    /** Acquire once, synchronously at controller creation, before any media use/reconciliation. */
    fun bindMedia(binding: DownloadMediaBinding, forceReplacement: Boolean = false): DownloadMediaBindingResult {
        OwnershipBindingProbe.record("bindMedia")
        check(!reconciled && !explicitlyBound && mediaBindingEpochs.isEmpty()) { "media binding already acquired" }
        val previous = storedMediaBinding(binding.serverId)
        // An ordinary typed account change has no saved-credential continuity proof, even if
        // its username was authenticated as an alias earlier in this ownership epoch.
        val matches = !forceReplacement && matchesMediaBinding(previous, binding)
        // Validate the replacement before unlinking anything: unsupported adapter input must not
        // destroy the currently bound namespace and then fail to acquire its replacement.
        val epoch = if (matches) requireNotNull(previous) else encodeMediaBinding(binding)
        val removed = if (matches) emptyList() else store.forServer(binding.serverId)
        // Keep durable rows until all named bytes are gone, so a failed purge is retryable.
        removed.forEach { row -> files.deleteTemporary(row); files.deleteDestination(row) }
        database.transaction {
            if (!matches) {
                removed.forEach { row ->
                    store.delete(row.downloadId)
                    database.seenCacheQueries.deletePin(binding.serverId, "track", row.identity.rawId, "download")
                }
                database.offlineLibraryQueries.deleteSourceSnapshots(binding.serverId)
            }
            database.libraryDepthQueries.putEntry(binding.serverId, MEDIA_BINDING_CATEGORY, MEDIA_BINDING_KEY, epoch, 0)
        }
        mediaBindingEpochs[binding.serverId] = epoch
        explicitlyBound = true
        return DownloadMediaBindingResult(removed.mapTo(mutableSetOf()) { it.downloadId })
    }

    /** A cheap revocation check; a stale controller must never reacquire its former binding. */
    fun isMediaBindingCurrent(): Boolean = mediaBindingEpochs.all { (serverId, epoch) ->
        sameMediaBindingEpoch(epoch, storedMediaBinding(serverId))
    }

    /**
     * Only the caller that authenticated the exact saved credentials may request this adoption.
     * This operation precedes saving the confirmed username; neither step can strand the old
     * saved spelling after a crash. It never binds an unowned namespace or deletes media.
     */
    fun adoptAuthenticatedAccount(previous: PlaybackEndpointAccount, confirmed: PlaybackEndpointAccount): Boolean = try {
        if (!MediaBindingIdentity.isValidAccount(previous) || !MediaBindingIdentity.isValidAccount(confirmed) ||
            previous.providerInstanceId != confirmed.providerInstanceId ||
            !MediaBindingIdentity.sameEndpoint(previous.normalizedBaseUrl, confirmed.normalizedBaseUrl) ||
            !ownsMediaServer(previous.providerInstanceId) || !isMediaBindingCurrent()
        ) {
            false
        } else database.transactionWithResult {
            val encoded = storedMediaBinding(previous.providerInstanceId)
            if (!isMediaBindingCurrent()) false
            // A new installation has no bytes to migrate. Do not establish a namespace here:
            // normal configuration will bind after the saved credentials have been updated.
            else if (encoded == null && store.forServer(previous.providerInstanceId).isEmpty()) true
            else if (!matchesMediaBinding(encoded, DownloadMediaBinding(
                    previous.providerInstanceId, previous.normalizedBaseUrl, previous.username,
                ))
            ) false
            else {
                val adopted = adoptingMediaBindingUsername(requireNotNull(encoded), confirmed.username)
                if (adopted == null) false
                else {
                    if (adopted != encoded) database.libraryDepthQueries.putEntry(
                        previous.providerInstanceId, MEDIA_BINDING_CATEGORY, MEDIA_BINDING_KEY, adopted, 0,
                    )
                    true
                }
            }
        }
    } catch (_: Exception) { false }

    /** Exact usernames compare equal here only when the current durable epoch authenticates both. */
    fun isSameMediaBinding(first: PlaybackEndpointAccount, second: PlaybackEndpointAccount): Boolean = try {
        if (!MediaBindingIdentity.isValidAccount(first) || !MediaBindingIdentity.isValidAccount(second) ||
            first.providerInstanceId != second.providerInstanceId || !ownsMediaServer(first.providerInstanceId) ||
            !MediaBindingIdentity.sameEndpoint(first.normalizedBaseUrl, second.normalizedBaseUrl) ||
            !isMediaBindingCurrent()
        ) false
        else {
            val encoded = storedMediaBinding(first.providerInstanceId)
            matchesMediaBinding(encoded, DownloadMediaBinding(first.providerInstanceId, first.normalizedBaseUrl, first.username)) &&
                matchesMediaBinding(encoded, DownloadMediaBinding(second.providerInstanceId, second.normalizedBaseUrl, second.username))
        }
    } catch (_: Exception) { false }

    /**
     * The binding this engine holds for [serverId], without reading the database; null when it
     * holds none yet. For a planner that compares it with the stored binding elsewhere.
     */
    internal fun heldMediaBinding(serverId: String): HeldMediaBinding? =
        if (serverId in mediaBindingEpochs) HeldMediaBinding(mediaBindingEpochs[serverId]) else null

    internal fun ownsMediaServer(serverId: String): Boolean = !explicitlyBound || serverId in mediaBindingEpochs

    internal fun requireMediaBinding(serverId: String) {
        check(!explicitlyBound || serverId in mediaBindingEpochs) { "media belongs to another account" }
        if (!mediaBindingEpochs.containsKey(serverId)) mediaBindingEpochs[serverId] = storedMediaBinding(serverId)
        check(isMediaBindingCurrent()) { "media binding was revoked" }
    }

    private fun storedMediaBinding(serverId: String): String? = database.libraryDepthQueries
        .selectEntry(serverId, MEDIA_BINDING_CATEGORY, MEDIA_BINDING_KEY).executeAsOneOrNull()

    internal var retireReplacedFile: (DownloadRecord) -> Unit = files::deleteOldCopy
    internal var cachePressureHandler: ((serverId: String, requiredBytes: Long) -> Unit)? = null
    internal var cacheReconciliationHandler: (() -> Unit)? = null
        set(value) {
            field = value
            if (reconciled) value?.invoke()
        }

    /**
     * Relaunch reconciliation (spec §14.5): matches the platform's outstanding tasks to rows, and
     * deletes every temporary file no outstanding task owns — except one that [resumesTemporaryFile]
     * accepts. Only a row whose transfer ENDED and was recorded is asked: `Queued` or `Interrupted`
     * before reconciliation, with no destination file and no credential change. A row still
     * `Downloading` with no task died mid-write, so its file is never offered for resumption. The
     * default keeps none, which is Apple's behaviour: its resumable state is the OS's resume data,
     * not a file of ours. What of that is too old at [wallClockMilliseconds] goes, since it holds a sign-in.
     */
    fun reconcile(
        outstandingTasks: List<OutstandingDownloadTask>,
        currentCredentialGenerations: Map<String, Long>,
        wallClockMilliseconds: Long? = null,
        protectedPlayback: Map<String, Set<String>> = emptyMap(),
        resumesTemporaryFile: (DownloadRecord) -> Boolean = { false },
    ): DownloadReconciliationResult {
        check(!reconciled) { "download reconciliation may run only once per subsystem launch" }
        require(currentCredentialGenerations.values.all { it >= 0 })
        files.ensureDirectories()

        currentCredentialGenerations.keys.forEach(::requireMediaBinding)
        check(isMediaBindingCurrent()) { "media binding was revoked" }
        database.offlineLibraryQueries.selectDeferredRemovals(REMOVE_AFTER_PLAYBACK).executeAsList().forEach {
            if (ownsMediaServer(it.server_id) && it.raw_id !in protectedPlayback[it.server_id].orEmpty()) {
                removeOwned(DownloadIdentity(it.server_id, it.raw_id, it.transcode_profile), forceDeleteUnpinnedLyrics = true)
            }
        }
        val allRows = store.all()
        val rows = allRows.filter { !explicitlyBound || it.identity.serverId in mediaBindingEpochs }
        val inactiveIds = allRows.filter { explicitlyBound && it.identity.serverId !in mediaBindingEpochs }
            .mapTo(mutableSetOf(), DownloadRecord::downloadId)
        rows.forEach { requireMediaBinding(it.identity.serverId) }
        val rowsById = rows.associateBy(DownloadRecord::downloadId)
        if (keepsResumeDataInFiles) {
            val kept = files.resumeDataIds()
            val marked = allRows.filter { it.platformResumeData != null }
            // A mark without its file or past its age, or the data itself, which versions before this one kept in the database.
            marked.filter {
                it.downloadId !in kept || it.receivedBytesKept == null ||
                    (wallClockMilliseconds != null && it.resumeDataIsTooOld(wallClockMilliseconds))
            }.forEach { forgetResumeData(it.downloadId) }
            (kept - marked.mapTo(mutableSetOf(), DownloadRecord::downloadId)).forEach(files::deleteResumeData)
        }
        val activeTaskIds = outstandingTasks.map(OutstandingDownloadTask::downloadId).toSet()
        val cancel = activeTaskIds.filterTo(mutableSetOf()) { it !in rowsById && it !in inactiveIds }
        val interrupted = mutableSetOf<DownloadId>()
        val recovered = mutableSetOf<DownloadId>()
        val resumable = mutableSetOf<DownloadId>()
        val missingFileRawIds = mutableSetOf<String>()

        rows.forEach { row ->
            val destination = files.destinationMetadata(row)
            if (destination == null) files.deleteMix(row)
            val currentCredentialGeneration = currentCredentialGenerations[row.identity.serverId]
            // A file recorded complete was validated before it got its name. At its recorded length
            // it stands, as in [verifyStoredFiles]: this runs before a library of thousands of files
            // can be used, on Apple on the main thread, and playback validates what it opens.
            val stands = (row.state == DownloadState.Complete || row.state == DownloadState.Stale) &&
                row.exactByteLength != null && destination != null && files.destinationMatchesMetadata(row, destination)
            val changedSignIn = currentCredentialGeneration != null && currentCredentialGeneration != row.credentialGeneration
            if (stands) {
                // The file belongs to the account. Only a request for its replacement uses the password.
                if (changedSignIn) {
                    store.adoptCredentialGeneration(row, requireNotNull(currentCredentialGeneration))
                    if (row.needsRefresh) {
                        if (row.downloadId in activeTaskIds) cancel += row.downloadId
                        forgetResumeData(row.downloadId)
                        store.resetRetry(row, row.updatedAtWallClock)
                    }
                }
                if (row.isRefreshing) {
                    if (!changedSignIn && row.downloadId in activeTaskIds) return@forEach
                    store.setRefresh(row, false)
                    interrupted += row.downloadId
                } else {
                    recovered += row.downloadId
                    if (!changedSignIn && row.needsRefresh && row.downloadId !in activeTaskIds &&
                        resumesTemporaryFile(row)
                    ) resumable += row.downloadId
                }
                // Older versions also marked a rounded duration stale.
                if (row.state == DownloadState.Stale && row.isOriginalFile && destination?.size == row.serverSnapshot.sizeBytes) {
                    store.markComplete(row.downloadId, requireNotNull(row.exactByteLength))
                }
                return@forEach
            }
            if (changedSignIn) {
                if (row.downloadId in activeTaskIds) cancel += row.downloadId
                forgetResumeData(row.downloadId) // It would ask with the old sign-in.
                store.requeueForCredentialChange(row, requireNotNull(currentCredentialGeneration))
                interrupted += row.downloadId
                return@forEach
            }

            if (destination != null) {
                if (recoverDestination(row)) {
                    recovered += row.downloadId
                } else {
                    forgetResumeData(row.downloadId)
                    store.resetRetry(row, row.updatedAtWallClock)
                    interrupted += row.downloadId
                    if ((row.state == DownloadState.Complete || row.state == DownloadState.Stale) && !isCacheOnly(row.identity)) {
                        missingFileRawIds += row.identity.rawId
                    }
                }
                return@forEach
            }

            if (row.state == DownloadState.Complete || row.state == DownloadState.Stale) {
                forgetResumeData(row.downloadId)
                store.resetRetry(row, row.updatedAtWallClock)
                store.markInterrupted(row.downloadId)
                interrupted += row.downloadId
                if (!isCacheOnly(row.identity)) missingFileRawIds += row.identity.rawId
            } else if (row.state == DownloadState.Downloading && row.downloadId !in activeTaskIds) {
                store.markInterrupted(row.downloadId)
                interrupted += row.downloadId
            } else if (
                (row.state == DownloadState.Queued || row.state == DownloadState.Interrupted) &&
                resumesTemporaryFile(row)
            ) {
                resumable += row.downloadId
            }
        }

        val deletedTemps = files.deleteUnownedTemporaryFiles(activeTaskIds + resumable + inactiveIds)
        reconciled = true
        cacheReconciliationHandler?.invoke()
        return DownloadReconciliationResult(cancel, interrupted, recovered, deletedTemps, missingFileRawIds)
    }

    fun enqueue(request: DownloadRequest): DownloadRecord = enqueueRetained(request, explicit = true)

    internal fun enqueueRetained(request: DownloadRequest, explicit: Boolean, preserveResume: Boolean = false): DownloadRecord {
        requireReconciled()
        requireMediaBinding(request.identity.serverId)
        store.byIdentity(request.identity)?.let {
            pinMetadata(it.identity, request.wallClockMilliseconds)
            if (it.state !in setOf(DownloadState.Complete, DownloadState.Stale) &&
                it.transferQuality == null &&
                it.expectedContainer.databaseValue() != request.expectedContainer.databaseValue()
            ) {
                database.downloadsQueries.updateDownloadExpectedContainer(
                    request.expectedContainer.databaseValue(),
                    it.identity.serverId, it.identity.rawId, it.identity.transcodeProfile,
                )
            }
            if (explicit) {
                val wasAutomaticOnly = retention(it.identity)?.let { r ->
                    r.explicit_download == 0L && r.automatic_download == 1L
                } == true
                markExplicitRetention(it)
                if (wasAutomaticOnly && !preserveResume) {
                    forgetResumeData(it.downloadId)
                }
                if (isRetryExhausted(it)) {
                    store.resetRetry(it, request.wallClockMilliseconds)
                }
                return ownedRecord(it.downloadId) ?: it
            }
            return it
        }
        val source = database.offlineLibraryQueries.selectSourceSnapshot(request.identity.serverId,
            request.identity.rawId).executeAsOneOrNull()
        val knownRequest = request.copy(serverSnapshot = DownloadServerSnapshot(
            request.serverSnapshot.durationMilliseconds ?: source?.duration_milliseconds,
            request.serverSnapshot.sizeBytes ?: source?.size_bytes,
        ))
        val downloadId = DownloadId("download:${secureRandomBytes(16).toLowerHex()}")
        val destination = "${downloadId.value}.${request.expectedContainer.fileExtension()}"
        return database.transactionWithResult {
            val row = store.insert(knownRequest, downloadId, destination)
            pinMetadata(row.identity, request.wallClockMilliseconds)
            if (explicit) markExplicitRetention(row) else database.offlineLibraryQueries.upsertRetention(
                row.identity.serverId, row.identity.rawId, row.identity.transcodeProfile,
                0, 0, 0, request.wallClockMilliseconds,
            )
            row
        }
    }

    /**
     * Supplements and originals can reclaim the same unprotected cache before waiting for space. What is already over
     * the budget has to go as well, and where the cache can't make up for all of it, it stays.
     */
    internal fun reserveMediaSpace(
        serverId: String,
        budget: Long,
        reservation: Long,
        rows: List<DownloadRecord> = records(serverId),
        onTheirWay: Long = 0,
    ): Boolean {
        fun held(items: List<DownloadRecord>): Long =
            items.filter { it.state == DownloadState.Complete || it.state == DownloadState.Stale }.sumOf { it.fileSizeBytes + files.mixBytes(it) }
        fun missing(items: List<DownloadRecord>): Long = reservation - (budget - held(items) - onTheirWay)
        val missing = missing(rows)
        if (missing <= 0) return true
        if (held(rows.filter { isCacheOnly(it.identity) }) < missing) return false
        cachePressureHandler?.invoke(serverId, missing)
        return missing(records(serverId)) <= 0
    }

    fun schedule(context: DownloadSchedulingContext): DownloadScheduleResult = schedule(context, { true }, { false })

    internal fun schedule(
        context: DownloadSchedulingContext,
        eligibleOnCurrentNetwork: (DownloadRecord) -> Boolean,
        prioritize: (DownloadRecord) -> Boolean,
        quality: DownloadQuality = DownloadQuality.Original,
    ): DownloadScheduleResult {
        requireReconciled()
        requireMediaBinding(context.serverId)
        val rows = store.forServer(context.serverId)
        val retentionByIdentity = database.offlineLibraryQueries.selectServerRetentions(context.serverId)
            .executeAsList().associateBy { DownloadIdentity(it.server_id, it.raw_id, it.transcode_profile) }
        val explicitPlaylistTracks = if (context.allowAutomaticDownloads && context.freeSpace == null) {
            emptySet()
        } else {
            explicitPlaylistTrackIds(context.serverId)
        }
        fun isManual(row: DownloadRecord): Boolean {
            if (row.state == DownloadState.Stale) return false
            val ownership = retentionByIdentity[row.identity]
            return ownership == null || ownership.explicit_download == 1L || row.identity.rawId in explicitPlaylistTracks
        }
        fun isRetryEligible(row: DownloadRecord): Boolean =
            row.awaitingTransfer &&
                (row.retryNotBeforeWallClock == null ||
                    row.retryNotBeforeWallClock <= context.wallClockMilliseconds)

        val candidates = rows.sortedWith(compareBy<DownloadRecord> {
            if (isManual(it)) 0 else 1
        }.thenByDescending { retentionByIdentity[it.identity]?.added_rank ?: Long.MIN_VALUE }
            .thenBy { it.enqueueSequence }).filter { row ->
            val ownership = retentionByIdentity[row.identity]
            (ownership == null || ownership.explicit_download == 1L || ownership.automatic_download == 1L) &&
                isRetryEligible(row) && (row.state != DownloadState.Stale ||
                    (quality == DownloadQuality.Original && sourceContainer(row) != AudioContainer.Other))
        }
        val allowed = candidates.filter { row ->
            (context.allowAutomaticDownloads || isManual(row)) && eligibleOnCurrentNetwork(row)
        }
        val first = (allowed.firstOrNull(prioritize) ?: allowed.firstOrNull()) ?: return if (candidates.isNotEmpty()) {
            DownloadScheduleResult.WaitingForUnmeteredNetwork
        } else {
            DownloadScheduleResult.NothingQueued
        }

        fun reservation(row: DownloadRecord): Long =
            row.reservationBytes(context.unknownLengthReservationBytes)
        // An executor may have handed many songs to its system at once; their bytes are spoken for.
        val onTheirWay = rows.filter { it.isTransferring }.sumOf(::reservation)
        fun fitsDevice(row: DownloadRecord): Boolean {
            val free = context.freeSpace ?: return true
            return reservation(row) <= (if (isManual(row)) free.requestedBytes else free.automaticBytes) - onTheirWay
        }
        // While something somebody asked for waits for room, nothing starts by itself, but a smaller
        // download they also asked for may still fit.
        val eligible = when {
            fitsDevice(first) -> first
            isManual(first) -> allowed.firstOrNull { isManual(it) && fitsDevice(it) }
            else -> null
        } ?: return DownloadScheduleResult.NotEnoughSpace
        // The account's own limit is for what loads by itself: what somebody asks for stops only
        // where the device is full.
        if ((context.freeSpace == null || !isManual(eligible)) &&
            !reserveMediaSpace(context.serverId, context.diskBudgetBytes, reservation(eligible), rows, onTheirWay)
        ) {
            return DownloadScheduleResult.DiskBudgetExceeded
        }
        if (
            eligible.identity.isTranscoded &&
            context.playbackSessionActive &&
            context.activeTranscodes.currentPlayback +
            context.activeTranscodes.preload +
            context.activeTranscodes.downloads >=
            (transcodeBudget.maximumConcurrentTranscodes - 1).coerceAtLeast(0)
        ) {
            return DownloadScheduleResult.TranscodeBudgetReservedForPlayback
        }
        if (
            !transcodeBudget.maySchedule(
                PlaybackWireRequestPurpose.Download,
                eligible.identity.isTranscoded,
                context.activeTranscodes,
            )
        ) {
            return DownloadScheduleResult.TranscodeBudgetReservedForPlayback
        }
        database.transaction {
            if (eligible.state == DownloadState.Stale || eligible.platformResumeData == null) {
                store.rememberTransferSource(eligible)
            }
            if (eligible.state == DownloadState.Stale) store.setRefresh(eligible, true)
            else store.markStarted(eligible.downloadId)
        }
        val started = requireNotNull(ownedRecord(eligible.downloadId))
        return DownloadScheduleResult.Start(
            record = started,
            platformTaskIdentifier = started.downloadId.value,
            temporaryFilePath = files.temporaryPath(started).toString(),
        )
    }

    fun nextRetryNotBefore(serverId: String, includeAutomatic: Boolean = true): Long? =
        nextRetryNotBefore(serverId, includeAutomatic) { true }

    internal fun nextRetryNotBefore(
        serverId: String,
        includeAutomatic: Boolean,
        eligibleOnCurrentNetwork: (DownloadRecord) -> Boolean,
    ): Long? {
        requireReconciled()
        requireMediaBinding(serverId)
        require(serverId.isNotBlank())
        val retentionByIdentity = if (includeAutomatic) {
            emptyMap()
        } else {
            database.offlineLibraryQueries.selectServerRetentions(serverId)
                .executeAsList().associateBy { DownloadIdentity(it.server_id, it.raw_id, it.transcode_profile) }
        }
        val explicitPlaylistTracks = if (includeAutomatic) emptySet() else explicitPlaylistTrackIds(serverId)
        return store.forServer(serverId)
            .asSequence()
            .filter { it.awaitingTransfer && it.retryNotBeforeWallClock != null }
            .filter { it.state != DownloadState.Stale || (includeAutomatic && !isCacheOnly(it.identity) &&
                sourceContainer(it) != AudioContainer.Other) }
            .filter { row ->
                if (includeAutomatic) true
                else {
                    val ownership = retentionByIdentity[row.identity]
                    ownership == null || ownership.explicit_download == 1L || row.identity.rawId in explicitPlaylistTracks
                }
            }
            .filter(eligibleOnCurrentNetwork)
            .mapNotNull(DownloadRecord::retryNotBeforeWallClock)
            .filter { it != Long.MAX_VALUE }
            .minOrNull()
    }

    internal fun isManualDownload(identity: DownloadIdentity): Boolean {
        val ownership = retention(identity)
        if (ownership == null || ownership.explicit_download == 1L) return true
        if (ownership.automatic_download == 0L) return false
        return identity.rawId in explicitPlaylistTrackIds(identity.serverId)
    }

    internal fun isRetryExhausted(row: DownloadRecord): Boolean = row.isRetryExhausted

    internal fun isWaitingForUnmeteredNetwork(row: DownloadRecord, allowAutomaticDownloads: Boolean): Boolean {
        if (allowAutomaticDownloads) return false
        if (row.state != DownloadState.Queued && row.state != DownloadState.Interrupted) return false
        if (row.retryNotBeforeWallClock == Long.MAX_VALUE) return false
        if (isCacheOnly(row.identity)) return false
        return !isManualDownload(row.identity)
    }

    internal fun isManualDownload(downloadId: DownloadId): Boolean {
        val row = ownedRecord(downloadId) ?: return true
        return isManualDownload(row.identity)
    }

    internal fun clearResumeDataForAutomaticDownloads(serverId: String) {
        requireReconciled()
        requireMediaBinding(serverId)
        store.forServer(serverId).forEach { row ->
            if (!isCacheOnly(row.identity) && !isManualDownload(row.identity)) {
                forgetResumeData(row.downloadId)
            }
        }
    }

    internal fun explicitPlaylistTrackIds(serverId: String): Set<String> {
        val explicitPlaylists = database.libraryDepthQueries.selectEntries(serverId).executeAsList()
            .filter { it.category == "download.playlist" && it.value_ == "1" }
            .mapTo(mutableSetOf()) { it.raw_id }
        if (explicitPlaylists.isEmpty()) return emptySet()
        val pending = database.protectedReservedDataQueries.selectPendingMutations(serverId).executeAsList()
            .mapNotNull { decodePendingPlaylistRow(it.target_id, it.field_, it.value_, it.local_sequence, it.wall_clock) }
        val deletedPlaylists = pending.filterIsInstance<PendingPlaylistRow.Delete>().mapTo(mutableSetOf()) { it.playlistId } +
            pending.filterIsInstance<PendingPlaylistRow.Create>().filter { it.cancelled }.mapTo(mutableSetOf()) { it.playlistId }
        val tracks = mutableSetOf<String>()
        explicitPlaylists.forEach { playlistId ->
            if (playlistId in deletedPlaylists) return@forEach
            val create = pending.filterIsInstance<PendingPlaylistRow.Create>().firstOrNull { it.playlistId == playlistId }
            val edit = pending.filterIsInstance<PendingPlaylistRow.Entries>().firstOrNull { it.playlistId == playlistId }
            val cached = database.seenCacheQueries.selectListMembers(serverId, playlistDetailListKey(playlistId)).executeAsList()
                .filter { it.item_kind == "track" }.map { it.raw_id }
            val songs = create?.songs ?: edit?.target ?: (cached + edit?.suffix.orEmpty().drop(edit?.appended ?: 0))
            tracks.addAll(songs)
        }
        return tracks
    }

    fun temporaryFilePath(downloadId: DownloadId): String {
        requireReconciled()
        return ownedRecord(downloadId)?.let(files::temporaryPath)?.toString()
            ?: error("unknown download")
    }

    fun destinationExists(downloadId: DownloadId): Boolean {
        requireReconciled()
        return ownedRecord(downloadId)?.let(files::destinationExists) ?: false
    }

    /**
     * Lightweight metadata check on disk (regular file, non-empty, matching [DownloadRecord.exactByteLength]
     * when recorded). Does not read file contents or mutate the database, making it safe on UI status paths.
     */
    fun destinationMatchesMetadata(downloadId: DownloadId): Boolean {
        requireReconciled()
        return ownedRecord(downloadId)?.let(files::destinationMatchesMetadata) ?: false
    }

    fun temporaryExists(downloadId: DownloadId): Boolean {
        requireReconciled()
        return ownedRecord(downloadId)?.let(files::temporaryExists) ?: false
    }

    fun writeCompletedTemporaryFile(downloadId: DownloadId, bytes: ByteArray) {
        requireReconciled()
        val row = ownedRecord(downloadId) ?: error("unknown download")
        files.writeTemporary(row, bytes)
    }

    /**
     * Records the [DownloadQuality] in force for [downloadId]'s starting transfer (spec §14.5).
     * When the quality differs from a prior interrupted attempt, any saved resume data is cleared
     * so the transfer restarts from byte zero at the new quality.
     *
     * [arrivesAs] is what an answer without a cap will hold. A row that once finished as an MP3 and
     * lost its file still names MP3, and would refuse the FLAC it now asks for.
     */
    fun recordTransferQuality(
        downloadId: DownloadId,
        quality: DownloadQuality,
        arrivesAs: AudioContainer? = null,
    ): DownloadRecord? {
        requireReconciled()
        val row = ownedRecord(downloadId) ?: return null
        if (row.state == DownloadState.Complete || row.state == DownloadState.Stale) return row
        if (row.transferQuality != null && row.transferQuality != quality.wireName) {
            forgetResumeData(downloadId)
        }
        if (arrivesAs != null && quality.maxBitRateKbps == null && arrivesAs != row.expectedContainer) {
            database.downloadsQueries.updateDownloadExpectedContainer(
                arrivesAs.databaseValue(),
                row.identity.serverId, row.identity.rawId, row.identity.transcodeProfile,
            )
        }
        database.downloadsQueries.updateDownloadTransferQuality(
            quality.wireName,
            row.identity.serverId,
            row.identity.rawId,
            row.identity.transcodeProfile,
        )
        return ownedRecord(downloadId)
    }

    private fun sourceContainer(row: DownloadRecord): AudioContainer? =
        database.seenCacheQueries.selectTrack(row.identity.serverId, row.identity.rawId)
            .executeAsOneOrNull()?.source_container?.let(::audioContainerFromCacheWireName)

    fun promote(
        downloadId: DownloadId,
        metadata: DownloadResponseMetadata,
        acceptedContainers: List<AudioContainer>? = null,
    ): DownloadPromotionResult {
        requireReconciled()
        val row = ownedRecord(downloadId) ?: return DownloadPromotionResult.UnknownDownload
        val refresh = row.needsRefresh
        if (refresh && isCacheOnly(row.identity)) {
            files.deleteTemporary(row)
            store.setRefresh(row, false)
            return DownloadPromotionResult.UnknownDownload
        }
        if (!refresh && files.destinationExists(row)) {
            val recovered = recoverDestination(row)
            val completed = ownedRecord(downloadId)
            return if (recovered && completed != null) {
                DownloadPromotionResult.AlreadyPromoted(completed)
            } else {
                DownloadPromotionResult.Rejected(DomainError.Protocol.UnexpectedBinary)
            }
        }
        if (!files.temporaryExists(row)) return DownloadPromotionResult.MissingTemporaryFile

        val transferCap = row.transferQuality?.let(DownloadQuality::fromWireName)?.maxBitRateKbps
        val expectedForTransfer = acceptedContainers ?: if (transferCap != null) {
            listOf(AudioContainer.Mp3)
        } else if (refresh) {
            listOf(sourceContainer(row) ?: row.expectedContainer)
        } else {
            listOf(row.expectedContainer)
        }

        // The executor has closed the response body before delivery reaches this method, so the temp
        // file's on-disk length is the terminal-body boundary for a response that declared no exact
        // length. Only a bounded prefix is read: a file is never loaded whole, whatever its size
        // (spec §14.5).
        val validations = expectedForTransfer.distinct().map { container ->
            container to validateDownloadFile(files, files.temporaryPath(row), container,
                metadata.contentType, metadata.contentLength)
        }
        val (container, validation) = validations.firstOrNull { it.second.result is PlaybackStreamValidationResult.Audio }
            ?: validations.firstOrNull() ?: return DownloadPromotionResult.Rejected(DomainError.Protocol.UnexpectedBinary)
        if (validation.result is PlaybackStreamValidationResult.Failure) {
            files.deleteTemporary(row)
            return DownloadPromotionResult.Rejected(validation.result.error)
        }

        fun recordFormat(current: DownloadRecord) {
            database.downloadsQueries.updateDownloadDeliveredFormat(
                expected_container = container.databaseValue(),
                delivered_codec = container.codecWireName(),
                delivered_bitrate_kbps = transferCap?.takeIf { container == AudioContainer.Mp3 }?.toLong(),
                installed_source_size_bytes = store.transferSource(current) ?: current.serverSnapshot.sizeBytes,
                server_id = current.identity.serverId,
                raw_id = current.identity.rawId,
                transcode_profile = current.identity.transcodeProfile,
            )
        }
        if (refresh) {
            // A player can reopen either file by name for a later range. Publish a new pair of paths.
            val path = "${downloadId.value}.${secureRandomBytes(8).toLowerHex()}.${container.fileExtension()}"
            val installed = database.transactionWithResult {
                val current = ownedRecord(downloadId) ?: return@transactionWithResult false
                if (!current.needsRefresh || isCacheOnly(current.identity) ||
                    store.transferSource(current) != current.serverSnapshot.sizeBytes
                ) return@transactionWithResult false
                if (current.serverSnapshot.sizeBytes != validation.fileLength) {
                    // A valid response of another length disproves this report. Keep the installed copy.
                    store.setRefresh(current, false)
                    store.markComplete(downloadId, current.fileSizeBytes)
                    store.resetRetry(current, current.updatedAtWallClock)
                    return@transactionWithResult false
                }
                database.downloadsQueries.updateDownloadPath(path, downloadId.value)
                recordFormat(current)
                store.markComplete(downloadId, validation.fileLength)
                store.resetRetry(current, current.updatedAtWallClock)
                files.atomicPromote(row.copy(fileRelativePath = path))
                true
            }
            if (!installed) {
                files.deleteTemporary(row)
                val kept = ownedRecord(downloadId)
                if (kept?.state == DownloadState.Complete) {
                    forgetResumeData(downloadId)
                    return DownloadPromotionResult.AlreadyPromoted(kept)
                }
                return DownloadPromotionResult.Rejected(DomainError.Protocol.UnexpectedBinary)
            }
            retireReplacedFile(row)
        } else {
            // Recovery needs the format before a new file can appear at its destination.
            recordFormat(row)
            files.atomicPromote(row)
            store.markComplete(downloadId, validation.fileLength)
        }
        if (keepsResumeDataInFiles) files.deleteResumeData(downloadId)
        return DownloadPromotionResult.Promoted(requireNotNull(ownedRecord(downloadId)))
    }

    internal data class OriginalStreamCacheCandidate(
        val sourcePath: Path,
        val temporaryPath: Path,
        val expectedContainer: AudioContainer,
        val expectedLength: Long,
    )

    internal fun originalStreamCacheCandidates(downloadId: DownloadId): List<OriginalStreamCacheCandidate> {
        requireReconciled()
        val row = ownedRecord(downloadId) ?: return emptyList()
        if (row.identity.transcodeProfile != DownloadIdentity.ORIGINAL_PROFILE ||
            row.state == DownloadState.Complete || row.state == DownloadState.Stale
        ) return emptyList()
        // Never take over a cached copy unless the source's own byte size is known and matches.
        val recordedSourceSize = (row.serverSnapshot.sizeBytes
            ?: database.offlineLibraryQueries.selectSourceSnapshot(row.identity.serverId, row.identity.rawId)
                .executeAsOneOrNull()?.size_bytes)?.takeIf { it > 0L } ?: return emptyList()
        return recordsForItem(row.identity.serverId, row.identity.rawId).mapNotNull { candidate ->
            val expectedLength = candidate.exactByteLength?.takeIf { it == recordedSourceSize } ?: return@mapNotNull null
            if (candidate.downloadId == row.downloadId ||
                candidate.state != DownloadState.Complete ||
                parseStreamCacheQuality(
                    candidate.identity.transcodeProfile,
                    legacyTwoPartAsOriginal = false,
                ) != StreamingQuality.Original ||
                !files.destinationExists(candidate)
            ) return@mapNotNull null
            OriginalStreamCacheCandidate(
                sourcePath = files.destinationPath(candidate),
                temporaryPath = files.temporaryPath(row),
                expectedContainer = candidate.expectedContainer,
                expectedLength = expectedLength,
            )
        }
    }

    internal fun copyCandidateToTemporary(candidate: OriginalStreamCacheCandidate): Boolean =
        files.copyFileToTemporary(candidate.sourcePath, candidate.temporaryPath)

    internal fun completeOriginalStreamCachePromotion(
        downloadId: DownloadId,
        candidate: OriginalStreamCacheCandidate,
    ): DownloadPromotionResult {
        requireReconciled()
        recordTransferQuality(downloadId, DownloadQuality.Original)
        return promote(
            downloadId = downloadId,
            metadata = DownloadResponseMetadata(
                contentType = "application/octet-stream",
                contentLength = PlaybackContentLength.Exact(candidate.expectedLength),
            ),
            acceptedContainers = listOf(candidate.expectedContainer),
        )
    }

    /**
     * Takes over a complete original file already in the streaming cache for [downloadId], running
     * the same validation and atomic promotion as a freshly downloaded file. Returns null if no
     * valid cached original exists so the caller downloads from the server as usual.
     */
    fun promoteFromOriginalStreamCache(downloadId: DownloadId): DownloadPromotionResult? {
        for (candidate in originalStreamCacheCandidates(downloadId)) {
            if (!copyCandidateToTemporary(candidate)) continue
            val result = completeOriginalStreamCachePromotion(downloadId, candidate)
            if (result is DownloadPromotionResult.Promoted || result is DownloadPromotionResult.AlreadyPromoted) {
                return result
            }
        }
        return null
    }

    fun offlinePlaybackPlan(identity: DownloadIdentity): OfflinePlaybackPlanResult {
        requireReconciled()
        requireMediaBinding(identity.serverId)
        val row = store.byIdentity(identity) ?: return OfflinePlaybackPlanResult.NotDownloaded
        if (retention(identity)?.isDeferredRemoval == true || (row.state != DownloadState.Complete && row.state != DownloadState.Stale)) {
            return OfflinePlaybackPlanResult.NotDownloaded
        }
        return storedFilePlan(row)
    }

    private fun storedFilePlan(row: DownloadRecord): OfflinePlaybackPlanResult {
        if (!files.destinationExists(row)) return OfflinePlaybackPlanResult.MissingFile
        val exactLength = row.exactByteLength ?: return OfflinePlaybackPlanResult.MissingFile
        return OfflinePlaybackPlanResult.Available(
            LocalPlaybackPlan(
                downloadId = row.downloadId,
                identity = row.identity,
                container = row.expectedContainer,
                exactByteLength = exactLength,
                absolutePath = files.destinationPath(row).toString(),
                deliveredCodec = row.deliveredCodec,
                deliveredBitRateKbps = row.deliveredBitRateKbps,
            ),
        )
    }

    /**
     * Checks [plan]'s file from a bounded prefix and its on-disk length, never reading it whole. A
     * platform hands the path to its player afterwards; this is the check that must stay cheap.
     */
    fun verifyOffline(plan: LocalPlaybackPlan): OfflinePlaybackVerification {
        requireReconciled()
        requireMediaBinding(plan.identity.serverId)
        val path = plan.absolutePath.toPath()
        if (!files.exists(path)) return OfflinePlaybackVerification.MissingFile
        val validation = validateDownloadFile(
            files = files,
            path = path,
            container = plan.container,
            contentType = "application/octet-stream",
            contentLength = PlaybackContentLength.Exact(plan.exactByteLength),
        )
        return if (validation.result is PlaybackStreamValidationResult.Audio) {
            OfflinePlaybackVerification.Valid
        } else {
            OfflinePlaybackVerification.InvalidFile
        }
    }

    /**
     * [verifyOffline], then the file's bytes. This reads the whole file into memory, so it is for the
     * conformance contract and tests only; product code plays from [LocalPlaybackPlan.absolutePath].
     */
    fun loadOffline(plan: LocalPlaybackPlan): OfflinePlaybackLoadResult =
        when (verifyOffline(plan)) {
            OfflinePlaybackVerification.MissingFile -> OfflinePlaybackLoadResult.MissingFile
            OfflinePlaybackVerification.InvalidFile -> OfflinePlaybackLoadResult.InvalidFile
            OfflinePlaybackVerification.Valid -> files.readOrNull(plan.absolutePath.toPath())
                ?.let { OfflinePlaybackLoadResult.Audio(it, plan) }
                ?: OfflinePlaybackLoadResult.MissingFile
        }

    /** [gotFurther]: the try left more of the song on the device than there was before, so it doesn't count as a failed one. */
    fun recordFailure(
        downloadId: DownloadId,
        error: DomainError,
        wallClockMilliseconds: Long,
        gotFurther: Boolean = false,
    ): DownloadRetryDecision? {
        requireReconciled()
        val row = ownedRecord(downloadId) ?: return null
        if (row.state == DownloadState.Complete) return null
        val isBusy = error is DomainError.Server.Busy ||
            (error is DomainError.Server.Unknown && error.code == 503) ||
            (error is DomainError.Server.HttpStatus && error.status == 503)
        val superseded = row.isRefreshing && store.transferSource(row) != row.serverSnapshot.sizeBytes
        val nextAttempt = if (gotFurther || isBusy || superseded) row.retryAttempt else row.retryAttempt + 1
        val exhausted = !isBusy && nextAttempt >= MAX_AUTOMATIC_RETRY_ATTEMPTS
        val retryDelay = when {
            exhausted -> Long.MAX_VALUE
            superseded -> retryBackoffMilliseconds(1)
            error == DomainError.Auth.InvalidCredentials || error == DomainError.Auth.DeviceRemoved ||
                error == DomainError.Auth.Forbidden -> Long.MAX_VALUE
            isBusy -> {
                val retryAfter = (error as? DomainError.Server.Busy)?.retryAfter?.inWholeMilliseconds ?: 0L
                max(retryBackoffMilliseconds((row.retryAttempt + 1).coerceAtLeast(1)), retryAfter)
                    .coerceAtMost(MAX_BUSY_RETRY_WAIT_MILLISECONDS)
            }
            else -> retryBackoffMilliseconds(nextAttempt.coerceAtLeast(1))
        }
        val retryAt = if (retryDelay == Long.MAX_VALUE) {
            Long.MAX_VALUE
        } else {
            wallClockMilliseconds.saturatingAdd(retryDelay)
        }
        store.recordRetry(row, nextAttempt, retryAt, wallClockMilliseconds)
        store.endTransfer(row, interrupted = true)
        return DownloadRetryDecision(nextAttempt, retryAt, exhausted = exhausted)
    }

    /**
     * Keeps what a cut transfer left, [receivedBytes] of the song so far, for [resumeDecision]. True when that is more
     * than what was kept before.
     */
    fun recordResumeData(
        downloadId: DownloadId,
        data: ByteArray,
        wallClockMilliseconds: Long,
        receivedBytes: Long = 0,
        routeBaseUrl: String? = null,
    ): Boolean {
        requireReconciled()
        require(data.isNotEmpty())
        val before = (ownedRecord(downloadId) ?: return false).receivedBytesKept ?: 0
        return keepResumeData(downloadId, data, wallClockMilliseconds, receivedBytes, routeBaseUrl) && receivedBytes > before
    }

    /** A failed replacement leaves the last complete resume file and its mark together. */
    private fun keepResumeData(
        downloadId: DownloadId, data: ByteArray, wallClockMilliseconds: Long, receivedBytes: Long, routeBaseUrl: String?,
    ): Boolean {
        if (!keepsResumeDataInFiles) {
            store.updateResumeData(downloadId, data, wallClockMilliseconds)
            return true
        }
        try {
            // Keep the route and the opaque request together even if the app stops before the row is written.
            val route = routeBaseUrl?.let { requireNotNull(MediaBindingIdentity.canonicalServerUrl(it)) }.orEmpty()
            files.writeResumeData(downloadId, "$route\n".encodeToByteArray() + data)
        } catch (_: IOException) {
            return false
        }
        store.updateResumeData(downloadId, "$RESUME_DATA_IN_FILE$receivedBytes".encodeToByteArray(), wallClockMilliseconds)
        return true
    }

    /** How much of the song had arrived when its resume data went into a file, or null where the row names no such file. */
    private val DownloadRecord.receivedBytesKept: Long?
        get() = platformResumeData?.decodeToString()?.takeIf { it.startsWith(RESUME_DATA_IN_FILE) }
            ?.removePrefix(RESUME_DATA_IN_FILE)?.toLongOrNull()

    private fun DownloadRecord.resumeDataIsTooOld(now: Long): Boolean =
        resumeDataCreatedAtWallClock?.let { now - it > RESUME_DATA_MAX_AGE.inWholeMilliseconds } ?: true

    private fun forgetResumeData(downloadId: DownloadId) {
        store.clearResumeData(downloadId)
        if (keepsResumeDataInFiles) files.deleteResumeData(downloadId)
    }

    /**
     * Pauses an in-flight automatic download when the device leaves an unmetered network.
     * Preserves any platform resume data and returns the row to [DownloadState.Queued] without
     * incrementing [DownloadRecord.retryAttempt] or scheduling a failure backoff.
     */
    fun pauseForUnmeteredNetwork(
        downloadId: DownloadId,
        resumeData: ByteArray?,
        wallClockMilliseconds: Long,
        receivedBytes: Long = 0,
        routeBaseUrl: String? = null,
    ): DownloadRecord? {
        requireReconciled()
        val row = ownedRecord(downloadId) ?: return null
        if (row.state == DownloadState.Complete) return row
        if (resumeData != null && resumeData.isNotEmpty()) {
            keepResumeData(downloadId, resumeData, wallClockMilliseconds, receivedBytes, routeBaseUrl)
        }
        store.endTransfer(row, interrupted = false)
        return ownedRecord(downloadId)
    }

    /** Returns [downloadId] to queued with an optional wait boundary without spending a retry attempt. */
    fun deferQueued(
        downloadId: DownloadId,
        waitMilliseconds: Long,
        wallClockMilliseconds: Long,
    ): DownloadRecord? {
        requireReconciled()
        val row = ownedRecord(downloadId) ?: return null
        if (row.state == DownloadState.Complete) return row
        if (waitMilliseconds == 0L) {
            if (row.state != DownloadState.Queued && !(row.needsRefresh && row.awaitingTransfer)) return row
            database.downloadsQueries.updateDownloadRetry(
                retry_attempt = row.retryAttempt,
                retry_not_before_wall_clock = null,
                updated_at_wall_clock = wallClockMilliseconds,
                server_id = row.identity.serverId,
                raw_id = row.identity.rawId,
                transcode_profile = row.identity.transcodeProfile,
            )
            return ownedRecord(downloadId)
        }
        forgetResumeData(downloadId)
        val retryAt = wallClockMilliseconds + waitMilliseconds
        database.transaction {
            store.endTransfer(row, interrupted = false)
            database.downloadsQueries.updateDownloadRetry(
                retry_attempt = row.retryAttempt,
                retry_not_before_wall_clock = retryAt,
                updated_at_wall_clock = wallClockMilliseconds,
                server_id = row.identity.serverId,
                raw_id = row.identity.rawId,
                transcode_profile = row.identity.transcodeProfile,
            )
        }
        return ownedRecord(downloadId)
    }

    fun resumeDecision(
        downloadId: DownloadId, wallClockMilliseconds: Long, routeBaseUrl: String? = null,
    ): DownloadResumeDecision {
        requireReconciled()
        val row = ownedRecord(downloadId) ?: return DownloadResumeDecision.RestartFromZero
        val data = if (!keepsResumeDataInFiles) row.platformResumeData else row.platformResumeData?.let {
            val route = if (routeBaseUrl == null) "" else MediaBindingIdentity.canonicalServerUrl(routeBaseUrl)
            files.readResumeData(downloadId)?.let { bytes ->
                val end = bytes.indexOf('\n'.code.toByte())
                if (end < 0 || end == bytes.lastIndex || bytes.decodeToString(0, end) != route) null
                else bytes.copyOfRange(end + 1, bytes.size)
            }
        }
        if (data == null || row.resumeDataIsTooOld(wallClockMilliseconds)) {
            forgetResumeData(downloadId)
            return DownloadResumeDecision.RestartFromZero
        }
        return DownloadResumeDecision.Resume(data.copyOf())
    }

    /** Forgets [downloadId]'s resume data without changing its state. */
    fun clearResumeData(downloadId: DownloadId) {
        requireReconciled()
        ownedRecord(downloadId) ?: return
        forgetResumeData(downloadId)
    }

    fun rejectResumeData(
        downloadId: DownloadId,
        wallClockMilliseconds: Long? = null,
    ): DownloadRetryDecision? {
        requireReconciled()
        val row = ownedRecord(downloadId) ?: return null
        if (row.state == DownloadState.Complete) return null
        val nextAttempt = row.retryAttempt + 1
        val updatedAt = wallClockMilliseconds ?: row.updatedAtWallClock
        forgetResumeData(downloadId)
        return if (nextAttempt >= MAX_AUTOMATIC_RETRY_ATTEMPTS) {
            store.recordRetry(row, nextAttempt, Long.MAX_VALUE, updatedAt)
            store.endTransfer(row, interrupted = true)
            DownloadRetryDecision(nextAttempt, Long.MAX_VALUE, exhausted = true)
        } else {
            store.recordRetry(row, nextAttempt, updatedAt, updatedAt)
            store.endTransfer(row, interrupted = false)
            DownloadRetryDecision(nextAttempt, updatedAt, exhausted = false)
        }
    }

    fun reconcileServerItem(
        identity: DownloadIdentity,
        snapshot: DownloadServerSnapshot,
    ): DownloadRecord? {
        requireReconciled()
        requireMediaBinding(identity.serverId)
        database.transaction { database.reconcileServerItem(identity.serverId, identity.rawId, snapshot) }
        return store.byIdentity(identity)
    }

    /**
     * Deletes every durable artifact owned by one account.
     *
     * Commit the rows together before unlinking anything. A rollback leaves every song
     * playable, and the launch sweep can finish any unlinks interrupted after commit.
     */
    fun removeAccountData(serverId: String, timeout: Duration = Duration.INFINITE) {
        val started = TimeSource.Monotonic.markNow()
        OwnershipBindingProbe.record("removeAccountData")
        require(serverId.isNotBlank())
        requireMediaBinding(serverId)
        val rows = store.forServer(serverId)
        check(started.elapsedNow() < timeout)
        val queries = database.serverDataQueries
        database.transaction {
            database.connectionsQueries.deleteRoutes(serverId)
            database.connectionsQueries.deleteEnrollment(serverId)
            database.libraryDepthQueries.deleteEntriesForServer(serverId)
            database.offlineLibraryQueries.deleteSettings(serverId)
            database.offlineLibraryQueries.deleteSourceSnapshots(serverId)
            database.wishlistQueries.deleteProtectedForServer(serverId)
            queries.deleteMutationOutboxForServer(serverId)
            queries.deleteDownloadsForServer(serverId)
            queries.deleteResumePositionsForServer(serverId)
            queries.deleteScrobblesForServer(serverId)
            queries.deleteQueueEntriesForServer(serverId)
            queries.deleteActiveQueueForServer(serverId)
            queries.deleteQueueStateForServer(serverId)
            queries.deletePlaylistEntriesForServer(serverId)
            queries.deletePlaylistsForServer(serverId)
            queries.deleteStarredForServer(serverId)
            queries.deleteCreditsForServer(serverId)
            queries.deleteTracksForServer(serverId)
            queries.deleteAlbumsForServer(serverId)
            queries.deleteArtistsForServer(serverId)
            queries.deleteMusicFoldersForServer(serverId)
            queries.deleteGenresForServer(serverId)
            queries.deleteSyncSeenForServer(serverId)
            queries.deleteSyncCheckpointsForServer(serverId)
            queries.deleteDeletionReconciliationsForServer(serverId)
            queries.deleteSyncGenerationsForServer(serverId)
            queries.deleteSeenCacheForServer(serverId)
            check(queries.countRowsForServer(serverId).executeAsOne().sum == 0L)
        }
        ConnectionRouteRegistry.forget(serverId)
        rows.forEach(files::deleteRetired)
    }

    fun sweepRetiredFiles() {
        val listed = files.listFiles().filter { it.name.startsWith("download:") && !it.name.endsWith(".tmp") }
        if (listed.isEmpty()) return
        val named = database.downloadsQueries.selectDownloadFileNames().executeAsList()
            .map { DownloadId(it.download_id) to it.file_relative_path }
        files.deleteUnnamed(listed, named, bestEffort = true)
    }

    /**
     * Removes one download at the person's request (§14.6: a complete explicit download is evicted
     * only by explicit user action or account removal). Files go first, then the row:
     * a crash between the two leaves a row that names nothing,
     * which the next relaunch reconciliation marks interrupted, never a file with no owner. Returns
     * the removed row, or null when there was none. An executor still writing the row's temporary
     * file afterwards writes under a name no row gives, which the launch sweep deletes (§14.5).
     */
    fun remove(identity: DownloadIdentity, forceDeleteUnpinnedLyrics: Boolean = false): DownloadRecord? {
        requireReconciled()
        return removeOwned(identity, forceDeleteUnpinnedLyrics)
    }

    private fun removeOwned(identity: DownloadIdentity, forceDeleteUnpinnedLyrics: Boolean): DownloadRecord? {
        requireMediaBinding(identity.serverId)
        val row = store.byIdentity(identity) ?: return null
        val wasRetained = forceDeleteUnpinnedLyrics || !isCacheOnly(identity)
        files.deleteTemporary(row)
        files.deleteDestination(row)
        store.delete(row.downloadId)
        if (store.forItem(identity.serverId, identity.rawId).isEmpty()) {
            database.seenCacheQueries.deletePin(identity.serverId, "track", identity.rawId, "download")
            if (wasRetained) {
                val stillPinned = database.seenCacheQueries.selectPins(identity.serverId).executeAsList()
                    .any { it.item_kind == "track" && it.raw_id == identity.rawId }
                if (!stillPinned) {
                    database.lyricsCacheQueries.deleteLyrics(identity.serverId, identity.rawId)
                }
            }
        }
        return row
    }

    /** A user releases explicit retention; My Library's automatic owner keeps its file/task. */
    fun releaseExplicitDownload(identity: DownloadIdentity): DownloadRecord? {
        requireReconciled()
        val old = retention(identity)
        if (old?.automatic_download == 1L) {
            database.offlineLibraryQueries.upsertRetention(identity.serverId, identity.rawId,
                identity.transcodeProfile, 0, 1, old.added_rank, old.last_access_wall)
            return null
        }
        return remove(identity)
    }

    /** Every row of one server, in enqueue order. */
    fun records(serverId: String): List<DownloadRecord> {
        requireReconciled()
        requireMediaBinding(serverId)
        require(serverId.isNotBlank())
        return store.forServer(serverId)
    }

    internal fun retainedRecordsForItems(serverId: String, rawIds: Set<String>): List<DownloadRecord> {
        requireReconciled()
        return database.transactionWithResult {
            requireMediaBinding(serverId)
            rawIds.chunked(500).flatMap { ids ->
                database.downloadsQueries.selectRetainedDownloadsForItems(serverId, ids, mapper = ::downloadRecord)
                    .executeAsList()
            }
        }
    }

    fun recordsForItem(serverId: String, rawId: String): List<DownloadRecord> {
        requireReconciled()
        requireMediaBinding(serverId)
        return store.forItem(serverId, rawId)
    }

    fun record(downloadId: DownloadId): DownloadRecord? {
        requireReconciled()
        return ownedRecord(downloadId)
    }

    fun record(identity: DownloadIdentity): DownloadRecord? {
        requireReconciled()
        requireMediaBinding(identity.serverId)
        return store.byIdentity(identity)
    }

    private fun ownedRecord(id: DownloadId): DownloadRecord? = store.byId(id)?.also {
        requireMediaBinding(it.identity.serverId)
    }

    private fun pinMetadata(identity: DownloadIdentity, wallClockMilliseconds: Long) {
        database.transaction {
            database.seenCacheQueries.insertIdentityOnlyTrack(identity.serverId, identity.rawId, wallClockMilliseconds)
            database.seenCacheQueries.insertPin(identity.serverId, "track", identity.rawId, "download")
        }
    }

    /**
     * Every complete/stale file of [serverId], with the absolute path it should be at and its
     * recorded length (null when none was recorded): a database read only, so a platform can run
     * the size checks off its main thread and hand back the ones that failed.
     */
    fun storedFileChecks(serverId: String): List<StoredFileCheck> {
        requireReconciled()
        requireMediaBinding(serverId)
        return files.storedFileChecks(store.forServer(serverId))
    }

    /**
     * Checks complete/stale files of [serverId] on disk — all of them, or only [onlyDownloadIds] —
     * by their metadata alone: a regular, non-empty file at the recorded length. Contents are never
     * read; playback validates a file when it opens it. Missing or mis-sized cache entries are
     * removed; missing or mis-sized retained downloads are repaired to `Interrupted`, so they are
     * never reported playable and are downloaded again when the person asks.
     */
    fun verifyStoredFiles(
        serverId: String,
        wallClockMilliseconds: Long,
        onlyDownloadIds: Set<DownloadId>? = null,
    ): StoredFilesVerificationResult {
        requireReconciled()
        requireMediaBinding(serverId)
        val missingDownloadIds = mutableSetOf<DownloadId>()
        val missingFileRawIds = mutableSetOf<String>()
        val removedCacheIds = mutableSetOf<DownloadId>()
        store.forServer(serverId)
            .filter { it.state == DownloadState.Complete || it.state == DownloadState.Stale }
            .filter { onlyDownloadIds == null || it.downloadId in onlyDownloadIds }
            .forEach { row ->
                if (files.destinationMatchesMetadata(row)) return@forEach
                if (isCacheOnly(row.identity)) {
                    remove(row.identity)?.let { removedCacheIds += it.downloadId }
                } else {
                    files.deleteDestination(row)
                    forgetResumeData(row.downloadId)
                    store.recordRetry(row, 0, Long.MAX_VALUE, wallClockMilliseconds)
                    store.markInterrupted(row.downloadId)
                    missingDownloadIds += row.downloadId
                    missingFileRawIds += row.identity.rawId
                }
            }
        return StoredFilesVerificationResult(missingDownloadIds, missingFileRawIds, removedCacheIds)
    }

    /**
     * Clears retry backoff and re-queues an interrupted row when the person explicitly asks to
     * download or retry it, or repairs a complete/stale row whose backing file disappeared.
     */
    fun prepareManualRetryIfNeeded(identity: DownloadIdentity, wallClockMilliseconds: Long): DownloadRecord? {
        requireReconciled()
        requireMediaBinding(identity.serverId)
        val row = store.byIdentity(identity) ?: return null
        return when (row.state) {
            DownloadState.Complete, DownloadState.Stale -> {
                val plan = storedFilePlan(row)
                if (plan is OfflinePlaybackPlanResult.Available && verifyOffline(plan.plan) == OfflinePlaybackVerification.Valid) {
                    row
                } else {
                    files.deleteDestination(row)
                    forgetResumeData(row.downloadId)
                    database.downloadsQueries.clearDownloadDeliveredFormat(
                        row.identity.serverId, row.identity.rawId, row.identity.transcodeProfile,
                    )
                    store.resetRetry(row, wallClockMilliseconds)
                    store.markQueued(row.downloadId)
                    ownedRecord(row.downloadId)
                }
            }
            DownloadState.Interrupted -> {
                store.resetRetry(row, wallClockMilliseconds)
                store.markQueued(row.downloadId)
                ownedRecord(row.downloadId)
            }
            else -> row
        }
    }

    internal fun repairMissingOrInvalidRow(row: DownloadRecord, wallClockMilliseconds: Long) {
        if (isCacheOnly(row.identity)) {
            remove(row.identity)
        } else {
            files.deleteDestination(row)
            forgetResumeData(row.downloadId)
            database.downloadsQueries.clearDownloadDeliveredFormat(
                row.identity.serverId, row.identity.rawId, row.identity.transcodeProfile,
            )
            store.recordRetry(row, 0, Long.MAX_VALUE, wallClockMilliseconds)
            store.markInterrupted(row.downloadId)
        }
    }

    internal fun isCacheOnly(identity: DownloadIdentity): Boolean = retention(identity)?.let {
        it.explicit_download == 0L && it.automatic_download == 0L
    } ?: false

    internal fun retention(identity: DownloadIdentity): com.legitimateapps.dulcet.database.Offline_media_retention? {
        requireMediaBinding(identity.serverId)
        return database.offlineLibraryQueries.selectRetention(
            identity.serverId, identity.rawId, identity.transcodeProfile,
        ).executeAsOneOrNull()
    }

    private fun markExplicitRetention(row: DownloadRecord) {
        val old = retention(row.identity)
        database.offlineLibraryQueries.upsertRetention(
            row.identity.serverId, row.identity.rawId, row.identity.transcodeProfile,
            1, old?.automatic_download ?: 0, old?.added_rank?.takeUnless { it == REMOVE_AFTER_PLAYBACK } ?: 0,
            old?.last_access_wall ?: row.updatedAtWallClock,
        )
    }

    private fun recoverDestination(row: DownloadRecord): Boolean {
        val validation = validateDownloadFile(
            files = files,
            path = files.destinationPath(row),
            container = row.expectedContainer,
            contentType = "application/octet-stream",
            contentLength = row.exactByteLength?.let(PlaybackContentLength::Exact),
        )
        return if (validation.result is PlaybackStreamValidationResult.Audio) {
            store.markComplete(row.downloadId, validation.fileLength)
            forgetResumeData(row.downloadId)
            if (row.state == DownloadState.Stale && (!row.isOriginalFile || validation.fileLength != row.serverSnapshot.sizeBytes)) {
                store.markStale(row.downloadId)
            }
            true
        } else {
            files.deleteDestination(row)
            store.markInterrupted(row.downloadId)
            false
        }
    }

    private fun requireReconciled() {
        check(reconciled) { "download reconciliation must run before subsystem use" }
        check(isMediaBindingCurrent()) { "media binding was revoked" }
    }

    private companion object {
        val RESUME_DATA_MAX_AGE = 7.days
        const val RESUME_DATA_IN_FILE = "file:"
    }
}

internal class DownloadFileStore(
    rootPath: String,
    private val fileSystem: FileSystem,
    private val cloneFile: (Path, Path) -> Boolean = { _, _ -> false },
) {
    private val root = rootPath.toPath(normalize = true)
    private val temporaryRoot = root / ".tmp"

    fun ensureDirectories() {
        fileSystem.createDirectories(root)
        fileSystem.createDirectories(temporaryRoot)
    }

    fun temporaryPath(row: DownloadRecord): Path = temporaryRoot / "${row.downloadId.value}.partial"
    fun destinationPath(row: DownloadRecord): Path = root / row.fileRelativePath
    fun temporaryExists(row: DownloadRecord): Boolean = fileSystem.exists(temporaryPath(row))
    fun mixPath(row: DownloadRecord): Path = root / "${row.fileRelativePath}.atmos.m4a"

    fun mixBytes(row: DownloadRecord): Long =
        if (row.identity.isTranscoded) 0L else lengthOrNull(mixPath(row)) ?: 0L

    fun destinationExists(row: DownloadRecord): Boolean = fileSystem.exists(destinationPath(row))

    fun storedFileChecks(rows: List<DownloadRecord>): List<StoredFileCheck> = rows.mapNotNull {
        if (it.state == DownloadState.Complete || it.state == DownloadState.Stale) {
            StoredFileCheck(it.downloadId, destinationPath(it).toString(), it.exactByteLength)
        } else null
    }

    fun destinationMetadata(row: DownloadRecord): FileMetadata? = fileSystem.metadataOrNull(destinationPath(row))

    fun destinationMatchesMetadata(row: DownloadRecord): Boolean =
        destinationMetadata(row)?.let { destinationMatchesMetadata(row, it) } ?: false

    fun destinationMatchesMetadata(row: DownloadRecord, metadata: FileMetadata): Boolean {
        if (!metadata.isRegularFile) return false
        val size = metadata.size ?: return false
        if (size <= 0L) return false
        return row.exactByteLength == null || size == row.exactByteLength
    }

    fun writeTemporary(row: DownloadRecord, bytes: ByteArray) {
        fileSystem.write(temporaryPath(row)) { write(bytes) }
    }

    fun copyFileToTemporary(source: Path, temporaryDestination: Path): Boolean = try {
        ensureDirectories()
        fileSystem.delete(temporaryDestination, mustExist = false)
        // Prefer an OS copy-on-write clone on the same volume; never move the cached source,
        // because playback may still be reading it.
        if (!cloneFile(source, temporaryDestination)) {
            fileSystem.copy(source, temporaryDestination)
        }
        true
    } catch (_: Throwable) {
        fileSystem.delete(temporaryDestination, mustExist = false)
        false
    }

    fun openTemporaryHandle(row: DownloadRecord): okio.FileHandle = fileSystem.openReadWrite(temporaryPath(row))

    fun exists(path: Path): Boolean = fileSystem.exists(path)

    /** The file's length on disk, or null when it is gone. */
    fun lengthOrNull(path: Path): Long? = fileSystem.metadataOrNull(path)?.size

    /** At most [maxBytes] leading bytes of [path], streamed; never the whole of a larger file. */
    fun readPrefix(path: Path, maxBytes: Long): ByteArray = fileSystem.read(path) {
        val prefix = Buffer()
        while (prefix.size < maxBytes) {
            if (read(prefix, maxBytes - prefix.size) == -1L) break
        }
        prefix.readByteArray()
    }

    fun readOrNull(path: Path): ByteArray? = if (fileSystem.exists(path)) {
        fileSystem.read(path) { readByteArray() }
    } else {
        null
    }

    fun atomicPromote(row: DownloadRecord) {
        // A repaired original may reuse the same download ID and path.
        deleteMix(row)
        fileSystem.atomicMove(temporaryPath(row), destinationPath(row))
    }

    fun deleteTemporary(row: DownloadRecord) {
        fileSystem.delete(temporaryPath(row), mustExist = false)
        deleteResumeData(row.downloadId)
    }

    private fun resumeDataPath(id: DownloadId): Path = temporaryRoot / "${id.value}$RESUME_DATA_SUFFIX"

    fun writeResumeData(id: DownloadId, data: ByteArray) {
        val sibling = temporaryRoot / "${id.value}$RESUME_DATA_SUFFIX.tmp"
        try {
            fileSystem.write(sibling) { write(data) }
            fileSystem.atomicMove(sibling, resumeDataPath(id))
        } catch (failure: IOException) {
            fileSystem.delete(sibling, mustExist = false)
            throw failure
        }
    }

    fun readResumeData(id: DownloadId): ByteArray? = readOrNull(resumeDataPath(id))

    fun deleteResumeData(id: DownloadId) = fileSystem.delete(resumeDataPath(id), mustExist = false)

    fun resumeDataIds(): Set<DownloadId> = fileSystem.listOrNull(temporaryRoot).orEmpty()
        .filter { it.name.endsWith(RESUME_DATA_SUFFIX) }
        .mapTo(mutableSetOf()) { DownloadId(it.name.removeSuffix(RESUME_DATA_SUFFIX)) }

    fun deleteMix(row: DownloadRecord) {
        if (!row.identity.isTranscoded) fileSystem.delete(mixPath(row), mustExist = false)
    }

    private fun tryDelete(path: Path): Boolean = try {
        fileSystem.delete(path, mustExist = false)
        true
    } catch (_: IOException) { false }

    fun deleteRetired(row: DownloadRecord) {
        tryDelete(temporaryPath(row))
        tryDelete(resumeDataPath(row.downloadId))
        deleteOldCopy(row)
    }

    fun deleteOldCopy(row: DownloadRecord) {
        if (!row.identity.isTranscoded) tryDelete(mixPath(row))
        tryDelete(destinationPath(row))
    }

    fun deleteDestination(row: DownloadRecord) {
        deleteMix(row)
        fileSystem.delete(destinationPath(row), mustExist = false)
    }

    /** Every file in the download directory and in its temporary directory, for [deleteUnnamed]. */
    fun listFiles(): List<Path> =
        (fileSystem.listOrNull(root).orEmpty() + fileSystem.listOrNull(temporaryRoot).orEmpty())
            .filter { fileSystem.metadataOrNull(it)?.isRegularFile == true }

    /**
     * Deletes each of [listed] that no row in [named] names, as its destination or as its temporary
     * file, and returns how many it deleted. [listed] must be taken BEFORE [named] is read: a row is
     * written before any of its files, so a file listed first whose row appears meanwhile is named.
     */
    fun deleteUnnamed(listed: List<Path>, named: List<Pair<DownloadId, String>>, bestEffort: Boolean = false): Int {
        val kept = named.flatMapTo(mutableSetOf()) { (id, relativePath) ->
            listOf(root / relativePath, root / "$relativePath.atmos.m4a", temporaryRoot / "${id.value}.partial", resumeDataPath(id))
        }
        val unnamed = listed.filter { it !in kept }
        if (bestEffort) return unnamed.count(::tryDelete)
        unnamed.forEach { fileSystem.delete(it, mustExist = false) }
        return unnamed.size
    }

    /** Deletes every `<id>.partial` whose id is not in [keptIds]: those an outstanding task owns or a row resumes. */
    fun deleteUnownedTemporaryFiles(keptIds: Set<DownloadId>): Set<DownloadId> {
        val deleted = mutableSetOf<DownloadId>()
        fileSystem.listOrNull(temporaryRoot).orEmpty().forEach { path ->
            val name = path.name
            if (name.endsWith("$RESUME_DATA_SUFFIX.tmp")) fileSystem.delete(path, mustExist = false)
            if (!name.endsWith(".partial")) return@forEach
            val id = DownloadId(name.removeSuffix(".partial"))
            if (id !in keptIds) {
                fileSystem.delete(path, mustExist = false)
                deleted += id
            }
        }
        return deleted
    }

    private companion object { const val RESUME_DATA_SUFFIX = ".resume" }
}

internal val DownloadRecord.isOriginalFile: Boolean
    get() = !identity.isTranscoded && deliveredBitRateKbps == null

/** Part of the transaction that accepted the live track. */
internal fun DulcetDatabase.reconcileServerItem(serverId: String, rawId: String, snapshot: DownloadServerSnapshot) {
    val size = snapshot.sizeBytes?.takeIf { it > 0 }
    if (size != null) {
        offlineLibraryQueries.reconcileSourceSize(size, serverId, rawId)
        offlineLibraryQueries.resetChangedRefreshRetry(serverId, rawId, size)
    }
    offlineLibraryQueries.adoptLiveSourceSnapshot(snapshot.durationMilliseconds, size, serverId, rawId)
}

internal val DownloadRecord.needsRefresh: Boolean
    get() = state == DownloadState.Stale && isOriginalFile &&
        serverSnapshot.sizeBytes?.let { it > 0 && it != fileSizeBytes } == true

// The installed file stays stale and playable. Only the active request owns transfer_quality.
internal val DownloadRecord.isRefreshing: Boolean
    get() = state == DownloadState.Stale && transferQuality != null

internal val DownloadRecord.isTransferring: Boolean
    get() = state == DownloadState.Downloading || isRefreshing

internal val DownloadRecord.awaitingTransfer: Boolean
    get() = state == DownloadState.Queued || state == DownloadState.Interrupted || (needsRefresh && !isRefreshing)

internal fun DownloadRecord.reservationBytes(unknown: Long): Long =
    if (state == DownloadState.Stale) serverSnapshot.sizeBytes ?: unknown
    else exactByteLength ?: serverSnapshot.sizeBytes ?: unknown

internal val DownloadRecord.isRetryExhausted: Boolean
    get() = (state == DownloadState.Interrupted || needsRefresh) && retryNotBeforeWallClock == Long.MAX_VALUE &&
        retryAttempt >= MAX_AUTOMATIC_RETRY_ATTEMPTS

/** Every download row of [serverId], for a reader on a connection of its own. */
internal fun readDownloadRecords(database: DulcetDatabase, serverId: String): List<DownloadRecord> =
    SqlDownloadStore(database).forServer(serverId)

private class SqlDownloadStore(private val database: DulcetDatabase) {
    private val queries = database.downloadsQueries

    fun insert(request: DownloadRequest, id: DownloadId, relativePath: String): DownloadRecord {
        val sequence = (queries.selectMaximumEnqueueSequence(request.identity.serverId)
            .executeAsOne().max ?: -1L) + 1L
        database.transaction {
            queries.insertDownload(
                server_id = request.identity.serverId,
                raw_id = request.identity.rawId,
                transcode_profile = request.identity.transcodeProfile,
                download_id = id.value,
                file_relative_path = relativePath,
                expected_byte_length = (request.declaredContentLength as? PlaybackContentLength.Exact)
                    ?.byteCount,
            )
            queries.insertDownloadPolicyState(
                server_id = request.identity.serverId,
                raw_id = request.identity.rawId,
                transcode_profile = request.identity.transcodeProfile,
                expected_container = request.expectedContainer.databaseValue(),
                source_duration_milliseconds = request.serverSnapshot.durationMilliseconds,
                source_size_bytes = request.serverSnapshot.sizeBytes,
                enqueue_sequence = sequence,
                auth_generation = request.credentialGeneration,
                updated_at_wall_clock = request.wallClockMilliseconds,
            )
        }
        return requireNotNull(byId(id))
    }

    fun byIdentity(identity: DownloadIdentity): DownloadRecord? = queries.selectDownloadByIdentity(
        identity.serverId,
        identity.rawId,
        identity.transcodeProfile,
        mapper = ::downloadRecord,
    ).executeAsOneOrNull()

    fun byId(id: DownloadId): DownloadRecord? = queries.selectDownloadById(
        id.value,
        mapper = ::downloadRecord,
    ).executeAsOneOrNull()

    fun forServer(serverId: String): List<DownloadRecord> =
        queries.selectDownloadsForServer(serverId, mapper = ::downloadRecord).executeAsList()

    fun forItem(serverId: String, rawId: String): List<DownloadRecord> =
        queries.selectDownloadsForItem(serverId, rawId, mapper = ::downloadRecord).executeAsList()

    fun all(): List<DownloadRecord> = queries.selectAllDownloads(mapper = ::downloadRecord)
        .executeAsList()

    fun rememberTransferSource(row: DownloadRecord) {
        queries.rememberTransferSource(row.identity.serverId, row.identity.rawId, row.identity.transcodeProfile)
    }

    fun transferSource(row: DownloadRecord): Long? = queries.selectDownloadSourceSizes(
        row.identity.serverId, row.identity.rawId, row.identity.transcodeProfile,
    ).executeAsOne().transfer_source_size_bytes

    fun setRefresh(row: DownloadRecord, active: Boolean) {
        queries.updateDownloadTransferQuality(
            if (active) DownloadQuality.Original.wireName else null,
            row.identity.serverId, row.identity.rawId, row.identity.transcodeProfile,
        )
    }

    fun endTransfer(row: DownloadRecord, interrupted: Boolean) {
        when {
            row.state == DownloadState.Stale -> setRefresh(row, false)
            interrupted -> markInterrupted(row.downloadId)
            else -> markQueued(row.downloadId)
        }
    }

    fun markStarted(id: DownloadId) { queries.markDownloadStarted(id.value) }
    fun markInterrupted(id: DownloadId) { queries.markDownloadInterrupted(id.value) }
    fun markQueued(id: DownloadId) { queries.markDownloadQueued(id.value) }
    fun markStale(id: DownloadId) { queries.markDownloadStale(id.value) }
    fun markComplete(id: DownloadId, observedLength: Long) {
        queries.markDownloadComplete(observedLength, observedLength, id.value)
    }

    fun updateResumeData(id: DownloadId, data: ByteArray, createdAt: Long) {
        queries.updateDownloadResumeData(data, createdAt, id.value)
    }

    fun clearResumeData(id: DownloadId) { queries.clearDownloadResumeData(id.value) }

    fun recordRetry(row: DownloadRecord, attempt: Long, retryAt: Long, updatedAt: Long) {
        queries.updateDownloadRetry(
            retry_attempt = attempt,
            retry_not_before_wall_clock = retryAt,
            updated_at_wall_clock = updatedAt,
            server_id = row.identity.serverId,
            raw_id = row.identity.rawId,
            transcode_profile = row.identity.transcodeProfile,
        )
    }

    fun resetRetry(row: DownloadRecord, updatedAt: Long) {
        queries.resetDownloadRetry(
            updated_at_wall_clock = updatedAt,
            server_id = row.identity.serverId,
            raw_id = row.identity.rawId,
            transcode_profile = row.identity.transcodeProfile,
        )
    }

    fun adoptCredentialGeneration(row: DownloadRecord, generation: Long) {
        queries.updateDownloadCredentialGeneration(
            auth_generation = generation,
            updated_at_wall_clock = row.updatedAtWallClock,
            server_id = row.identity.serverId,
            raw_id = row.identity.rawId,
            transcode_profile = row.identity.transcodeProfile,
        )
    }

    fun requeueForCredentialChange(row: DownloadRecord, generation: Long) {
        database.transaction {
            adoptCredentialGeneration(row, generation)
            queries.resetDownloadRetry(
                updated_at_wall_clock = row.updatedAtWallClock,
                server_id = row.identity.serverId,
                raw_id = row.identity.rawId,
                transcode_profile = row.identity.transcodeProfile,
            )
            queries.markDownloadQueued(row.downloadId.value)
        }
    }

    fun delete(id: DownloadId) { queries.deleteDownload(id.value) }
}

private fun downloadRecord(
    serverId: String,
    rawId: String,
    transcodeProfile: String,
    downloadId: String,
    state: String,
    fileRelativePath: String,
    expectedByteLength: Long?,
    fileSizeBytes: Long,
    platformResumeData: ByteArray?,
    resumeDataCreatedAtWallClock: Long?,
    expectedContainer: String,
    sourceDurationMilliseconds: Long?,
    sourceSizeBytes: Long?,
    enqueueSequence: Long,
    credentialGeneration: Long,
    retryAttempt: Long,
    retryNotBeforeWallClock: Long?,
    updatedAtWallClock: Long,
    deliveredCodec: String?,
    deliveredBitRateKbps: Long?,
    transferQuality: String?,
): DownloadRecord = DownloadRecord(
    identity = DownloadIdentity(serverId, rawId, transcodeProfile),
    downloadId = DownloadId(downloadId),
    state = state.toDownloadState(),
    fileRelativePath = fileRelativePath,
    exactByteLength = expectedByteLength,
    fileSizeBytes = fileSizeBytes,
    expectedContainer = expectedContainer.toAudioContainer(),
    serverSnapshot = DownloadServerSnapshot(sourceDurationMilliseconds, sourceSizeBytes),
    enqueueSequence = enqueueSequence,
    credentialGeneration = credentialGeneration,
    retryAttempt = retryAttempt,
    retryNotBeforeWallClock = retryNotBeforeWallClock,
    updatedAtWallClock = updatedAtWallClock,
    platformResumeData = platformResumeData,
    resumeDataCreatedAtWallClock = resumeDataCreatedAtWallClock,
    deliveredCodec = deliveredCodec,
    deliveredBitRateKbps = deliveredBitRateKbps?.toInt(),
    transferQuality = transferQuality,
)

/** A validation of a file on disk, with the length it was measured at. */
internal class DownloadFileValidation(val result: PlaybackStreamValidationResult, val fileLength: Long)

/**
 * Validates the file at [path] from a bounded prefix plus its on-disk length: the envelope and
 * signature checks see at most [DOWNLOAD_VALIDATION_WINDOW_BYTES] leading bytes (widened only as far
 * as an ID3v2 tag needs, up to [DOWNLOAD_VALIDATION_CEILING_BYTES]), and the declared exact length is
 * compared with the length on disk. Memory stays bounded however large the file is.
 */
internal fun validateDownloadFile(
    files: DownloadFileStore,
    path: Path,
    container: AudioContainer,
    contentType: String?,
    contentLength: PlaybackContentLength?,
): DownloadFileValidation {
    val fileLength = files.lengthOrNull(path) ?: 0L
    var prefix = files.readPrefix(path, DOWNLOAD_VALIDATION_WINDOW_BYTES)
    val needed = prefix.audioSignatureWindowBytes().coerceAtMost(DOWNLOAD_VALIDATION_CEILING_BYTES)
    if (needed > prefix.size && prefix.size.toLong() < fileLength) {
        prefix = files.readPrefix(path, needed)
    }
    return DownloadFileValidation(
        result = validateDownloadBytes(prefix, fileLength, container, contentType, contentLength),
        fileLength = fileLength,
    )
}

/** Enough for every envelope and every audio signature that does not follow an ID3v2 tag. */
internal const val DOWNLOAD_VALIDATION_WINDOW_BYTES = 64L * 1024

/** The most a large ID3v2 tag of embedded artwork may widen the validation window to. */
internal const val DOWNLOAD_VALIDATION_CEILING_BYTES = 16L * 1024 * 1024

private fun validateDownloadBytes(
    bytes: ByteArray,
    totalLength: Long,
    container: AudioContainer,
    contentType: String?,
    contentLength: PlaybackContentLength?,
): PlaybackStreamValidationResult = PlaybackStreamValidator.validate(
    response = AuthenticatedEndpointResponse(
        statusCode = 200,
        body = bytes,
        redactedUrl = "<download>",
        headers = AuthenticatedEndpointResponseHeaders(
            contentType = contentType,
            contentLength = contentLength,
            retryAfter = null,
            acceptRanges = null,
            contentRange = null,
        ),
        requestTrace = RequestTrace.observed(
            endpoint = "download",
            method = "LOCAL",
            redactedUrl = "<download>",
            authenticationLocation = AuthenticationLocation.None,
            queryAuthenticationParameters = emptySet(),
            formAuthenticationParameters = emptySet(),
            channels = emptySet(),
            requestedProtocolVersion = null,
            saltFingerprint = null,
        ),
    ),
    expectedContainer = container,
    totalBodyLength = totalLength,
)

/** What a download will hold. A song in a format no player knows arrives as a FLAC (see [isKeptWhole]). */
private fun AudioContainer.databaseValue(): String = when (this) {
    AudioContainer.Mp3 -> "mp3"
    AudioContainer.Mp4 -> "mp4"
    AudioContainer.Wav -> "wav"
    AudioContainer.Flac, AudioContainer.Other -> "flac"
    AudioContainer.Ogg -> "ogg"
    AudioContainer.AdtsAac -> "adts_aac"
}

private fun AudioContainer.codecWireName(): String = when (this) {
    AudioContainer.Mp3 -> "mp3"
    AudioContainer.Mp4 -> "mp4"
    AudioContainer.Wav -> "wav"
    AudioContainer.Flac, AudioContainer.Other -> "flac"
    AudioContainer.Ogg -> "ogg"
    AudioContainer.AdtsAac -> "aac"
}

private fun String.toAudioContainer(): AudioContainer = when (this) {
    "mp3" -> AudioContainer.Mp3
    "mp4" -> AudioContainer.Mp4
    "wav" -> AudioContainer.Wav
    "flac" -> AudioContainer.Flac
    "ogg" -> AudioContainer.Ogg
    "adts_aac" -> AudioContainer.AdtsAac
    else -> error("unknown persisted audio container")
}

private fun AudioContainer.fileExtension(): String = when (this) {
    AudioContainer.Mp3 -> "mp3"
    AudioContainer.Mp4 -> "m4a"
    AudioContainer.Wav -> "wav"
    AudioContainer.Flac, AudioContainer.Other -> "flac"
    AudioContainer.Ogg -> "ogg"
    AudioContainer.AdtsAac -> "aac"
}

private fun String.toDownloadState(): DownloadState = when (this) {
    "queued" -> DownloadState.Queued
    "downloading" -> DownloadState.Downloading
    "interrupted" -> DownloadState.Interrupted
    "complete" -> DownloadState.Complete
    "stale" -> DownloadState.Stale
    else -> error("unknown persisted download state")
}

/** Maximum consecutive automatic retries per download before stopping and requiring manual retry. */
internal const val MAX_AUTOMATIC_RETRY_ATTEMPTS = 5L

private val MAX_BUSY_RETRY_WAIT_MILLISECONDS = 5.minutes.inWholeMilliseconds

private fun retryBackoffMilliseconds(attempt: Long): Long {
    require(attempt > 0)
    val exponent = (attempt - 1).coerceAtMost(8).toInt()
    return (5.seconds * (1 shl exponent)).coerceAtMost(15.minutes).inWholeMilliseconds
}

private fun Long.saturatingAdd(other: Long): Long =
    if (other > 0 && this > Long.MAX_VALUE - other) Long.MAX_VALUE else this + other

private fun ByteArray?.contentEqualsNullable(other: ByteArray?): Boolean = when {
    this == null -> other == null
    other == null -> false
    else -> contentEquals(other)
}
