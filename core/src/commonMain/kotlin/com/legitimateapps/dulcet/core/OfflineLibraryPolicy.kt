package com.legitimateapps.dulcet.core

import com.legitimateapps.dulcet.database.DulcetDatabase
import okio.FileHandle

// An unowned file needs no download ordering. Reserve one rank until playback releases it or the app restarts.
internal const val REMOVE_AFTER_PLAYBACK = Long.MIN_VALUE

internal val com.legitimateapps.dulcet.database.Offline_media_retention.isDeferredRemoval: Boolean
    get() = explicit_download == 0L && automatic_download == 0L && added_rank == REMOVE_AFTER_PLAYBACK

internal fun DulcetDatabase.deferredRemovals(): Set<DownloadIdentity> =
    offlineLibraryQueries.selectDeferredRemovals(REMOVE_AFTER_PLAYBACK).executeAsList()
        .mapTo(mutableSetOf()) { DownloadIdentity(it.server_id, it.raw_id, it.transcode_profile) }

public data class OfflineLibrarySettings(val automaticDownloadsEnabled: Boolean, val cacheBudgetBytes: Long)
public data class AutomaticDownloadMember(val request: DownloadRequest, val addedAtWallClock: Long)
public data class OfflineLibraryReconciliation(val queued: List<DownloadRecord>, val removed: List<DownloadRecord>)
public data class OfflineLibraryStats(
    val downloadBytes: Long,
    val cacheBytes: Long,
    val queuedAutomaticCount: Int,
    val completedAutomaticCount: Int,
    val artworkBytes: Long = 0,
    /** What Clear can remove right now: never the media or covers of what is playing or up next, or a download's cover. */
    val clearableCacheBytes: Long = 0,
    /** Automatic-only downloads currently waiting for an unmetered (Wi-Fi) network. */
    val waitingForWiFiAutomaticCount: Int = 0,
    /** Songs here that turning Automatic Downloads off removes, and their size. */
    val automaticOnlyCount: Int = 0,
    val automaticOnlyBytes: Long = 0,
) {
    public val totalCacheBytes: Long get() = cacheBytes + artworkBytes
}
public data class DownloadedTrackAssetTarget(
    val rawId: String,
    val artist: String?,
    val title: String?,
    val artworkKey: String?,
    val trackArtworkKey: String? = null,
)
public data class StreamCacheWrite(val writeId: String)
public enum class StreamCacheAppendResult { Written, Deferred, Rejected }

/**
 * One playlist's download, as its page shows it. [wanted] is true when the playlist's songs are
 * kept on this device: by its own Download, or by Automatic Downloads ([automatic]) unless the
 * person removed its download. [songCount] counts the playlist's distinct songs this device knows,
 * [downloadedCount] those whose retained file is here (a streamed copy never counts) and
 * [pendingCount] those queued, running or interrupted.
 */
public data class PlaylistDownloadSummary(
    val wanted: Boolean,
    val automatic: Boolean,
    val songCount: Int,
    val downloadedCount: Int,
    val pendingCount: Int,
    /** False while the playlist's songs are not known on this device yet. */
    val songsKnown: Boolean,
    /** Pending songs currently held because automatic downloads are waiting for Wi-Fi. */
    val waitingForWiFiCount: Int = 0,
)
public data class ArtworkCacheBudgetPlan(
    val targetEvictableBytes: Long,
    val protectedArtworkKeys: List<String>,
    val streamedArtworkKeys: List<String> = emptyList(),
    val needsMediaTrim: Boolean = false,
)

/**
 * What an artwork trim plan reads from the database, read once off the main thread
 * ([OfflineLibraryReconcilePlanner.artworkCacheInputs]) so the plans a trim makes are memory only.
 * [budgetBytes] is null while the account has no settings row yet.
 */
public class ArtworkCacheInputs internal constructor(
    internal val budgetBytes: Long?,
    internal val completedCacheBytes: Long,
    internal val protectedArtworkKeys: List<String>,
    internal val streamedArtworkKeys: List<String>,
)
public data class ExplicitDownloadRemovalResult(
    val removed: List<DownloadRecord>,
    val retainedByAutomaticRawIds: Set<String>,
    val deferredProtectedRawIds: Set<String>,
    val cancelledRefreshes: List<DownloadId>,
)

/**
 * Account-scoped retention decisions. All methods run on the download executor's confined thread.
 * Cache bytes tee from the player's actual response; this policy never starts a network request.
 */
internal class OfflineLibraryPolicy(
    private val database: DulcetDatabase,
    private val engine: DownloadPolicyEngine,
) {
    private val queries get() = database.offlineLibraryQueries
    private val writes = mutableMapOf<String, CacheWrite>()
    private val retiredPlaybackFiles = mutableListOf<DownloadRecord>()
    private var protected = emptySet<DownloadIdentity>()
    // A rescan can move the same download to another song ID while a player still opens its old path.
    private val playingDownloads = mutableMapOf<DownloadIdentity, DownloadId>()

    private val artworkUsage = mutableMapOf<String, ArtworkUsage>()
    private val ownershipRevision = mutableMapOf<String, Long>()
    private val accountsRetainingStreamArtwork = mutableSetOf<String>()
    private val awaitingArtworkTrim = mutableSetOf<String>()
    private val projection = OfflineLibraryProjection(database)

    private fun protects(row: DownloadRecord): Boolean =
        row.identity in protected || row.downloadId in playingDownloads.values

    init {
        engine.retireReplacedFile = { row ->
            if (protects(row)) retiredPlaybackFiles += row else engine.files.deleteOldCopy(row)
        }
        engine.cacheReconciliationHandler = {
            database.downloadsQueries.selectAllDownloads().executeAsList().filter {
                engine.ownsMediaServer(it.server_id) && it.state !in setOf("complete", "stale") && it.download_id !in writes
            }.forEach { row ->
                val identity = DownloadIdentity(row.server_id, row.raw_id, row.transcode_profile)
                if (isCache(identity)) engine.remove(identity)
            }
        }
        engine.cachePressureHandler = { serverId, requiredBytes ->
            var remaining = requiredBytes
            for (identity in cacheIdentitiesByAccess(serverId)) {
                if (remaining <= 0) break
                val row = engine.record(identity) ?: continue
                if (row.downloadId.value in writes || protects(row)) continue
                if (engine.remove(row.identity) != null) remaining -= row.fileSizeBytes
            }
        }
    }

    fun settings(serverId: String): OfflineLibrarySettings {
        require(serverId.isNotBlank())
        engine.requireMediaBinding(serverId)
        queries.ensureSettings(serverId, if (startsWithAutomaticDownloads(serverId)) 1 else 0)
        val row = queries.selectSettings(serverId).executeAsOne()
        return OfflineLibrarySettings(row.automatic_downloads == 1L, row.cache_budget_bytes)
    }

    /**
     * Whether an account's settings start with Automatic Downloads on (spec §14.5.1). On a server
     * without a library to add music to, all it could keep is every playlist the server lists:
     * music nobody here chose, marked as downloaded from the first minute. The account's kind is
     * stored before its downloads open; one stored before kinds were keeps the older default.
     */
    private fun startsWithAutomaticDownloads(serverId: String): Boolean {
        val identity = ServerIdentityStore(database).read(serverId)
        return identity.isEmpty() || ServerIdentityPolicy.isDulcetServer(identity)
    }

    fun setAutomaticDownloadsEnabled(serverId: String, enabled: Boolean): OfflineLibraryReconciliation {
        settings(serverId)
        queries.setAutomaticDownloads(if (enabled) 1 else 0, serverId)
        if (enabled) return OfflineLibraryReconciliation(emptyList(), emptyList())
        // A playlist the person downloaded stays downloaded with the setting off. While its songs
        // are unknown here nothing is released; the next projection finishes the release.
        val kept = downloadedPlaylistTracks(serverId)
        if (!kept.complete) return OfflineLibraryReconciliation(emptyList(), emptyList())
        return OfflineLibraryReconciliation(emptyList(), releaseAutomatic(serverId) { it.rawId in kept.tracks })
    }

    /**
     * Download or remove the download of one playlist (spec §14.5.2). The intent survives
     * relaunch and a cache reset, follows the playlist's songs as this device last read them
     * (pending local edits included; a server-side addition only once the playlist is re-read),
     * and holds whether or not Automatic Downloads is on: false keeps an automatically downloaded
     * playlist off this device.
     * The caller runs [reconcileFromSeenCache] afterwards, which queues or releases the songs.
     */
    fun setPlaylistDownload(serverId: String, playlistId: String, wanted: Boolean, wallClockMilliseconds: Long) {
        require(playlistId.isNotBlank())
        settings(serverId)
        database.libraryDepthQueries.putEntry(serverId, PLAYLIST_DOWNLOAD_CATEGORY, playlistId,
            if (wanted) "1" else "0", wallClockMilliseconds)
    }

    fun playlistDownloadSummary(
        serverId: String,
        playlistId: String,
        allowAutomaticDownloads: Boolean = true,
    ): PlaylistDownloadSummary = playlistDownloadSummary(serverId, playlistId) {
        engine.isWaitingForUnmeteredNetwork(it, allowAutomaticDownloads)
    }

    internal fun playlistDownloadSummary(
        serverId: String,
        playlistId: String,
        isWaiting: (DownloadRecord) -> Boolean,
    ): PlaylistDownloadSummary {
        val automatic = settings(serverId).automaticDownloadsEnabled
        val intent = playlistDownloadIntents(serverId)[playlistId]
        val projection = playlistTracks(serverId) { it == playlistId }
        val listed = playlistId in playlistIds(serverId)
        val followed = automatic && listed && this.projection.automaticPlaylists(serverId)(playlistId)
        val songs = projection.tracks.keys
        var downloaded = 0
        var pending = 0
        var waitingForWiFi = 0
        val retained = engine.retainedRecordsForItems(serverId, songs).groupBy { it.identity.rawId }
        retained.values.forEach { rows ->
            when {
                rows.any {
                    (it.state == DownloadState.Complete || it.state == DownloadState.Stale) &&
                        engine.files.destinationMatchesMetadata(it)
                } -> downloaded++
                rows.any {
                    (it.state == DownloadState.Queued || it.state == DownloadState.Downloading || it.state == DownloadState.Interrupted) &&
                        !engine.isRetryExhausted(it)
                } -> {
                    pending++
                    if (rows.any(isWaiting)) {
                        waitingForWiFi++
                    }
                }
            }
        }
        return PlaylistDownloadSummary(
            wanted = intent ?: followed,
            automatic = intent == null && followed,
            songCount = songs.size,
            downloadedCount = downloaded,
            pendingCount = pending,
            songsKnown = listed && playlistId !in projection.missingDetails,
            waitingForWiFiCount = waitingForWiFi,
        )
    }

    internal fun knownPlaylistTrackIds(serverId: String, playlistId: String): Set<String> =
        playlistTracks(serverId) { it == playlistId }.tracks.keys

    /** Incomplete expansion may ADD resolved songs, but cannot remove unresolved album children. */
    fun reconcileAutomaticDownloads(
        serverId: String,
        members: List<AutomaticDownloadMember>,
        membershipComplete: Boolean = true,
        allowNewDownloads: Boolean = true,
    ): OfflineLibraryReconciliation = reconcileCollectionDownloads(serverId, members, membershipComplete, allowNewDownloads,
        honorSetting = true)

    /**
     * [honorSetting] false: [members] is already the whole projection, downloaded playlists
     * included, so it applies with Automatic Downloads off too.
     */
    private fun reconcileCollectionDownloads(
        serverId: String,
        members: List<AutomaticDownloadMember>,
        membershipComplete: Boolean,
        allowNewDownloads: Boolean,
        honorSetting: Boolean,
    ): OfflineLibraryReconciliation {
        require(members.all { it.request.identity.serverId == serverId })
        val enabled = settings(serverId).automaticDownloadsEnabled || !honorSetting
        val wanted = if (enabled) members.associateBy { it.request.identity } else emptyMap()
        val queued = mutableListOf<DownloadRecord>()
        wanted.values.sortedByDescending { it.addedAtWallClock }.forEach { member ->
            val identity = member.request.identity
            val previous = engine.record(identity)
            // A saved account may recover already queued transfers before fresh negotiation,
            // but cached library membership alone never authorizes a new server contact.
            if (previous == null && !allowNewDownloads) return@forEach
            val row = previous ?: engine.enqueueRetained(member.request, explicit = false)
            val old = engine.retention(identity)
            // An existing row without a retention row predates this feature and is explicit.
            // A row that already says exactly this is not rewritten: an unchanged library writes
            // nothing, so a reconcile adds no WAL frames and no checkpoint follows it.
            if (old == null || !retentionMatches(old, member)) queries.upsertRetention(
                serverId, identity.rawId, identity.transcodeProfile,
                old?.explicit_download ?: if (previous != null) 1L else 0L,
                1, member.addedAtWallClock, old?.last_access_wall ?: member.request.wallClockMilliseconds,
            )
            if (previous == null) queued += row
        }
        val removed = if (membershipComplete || !enabled) releaseAutomatic(serverId) { it in wanted } else emptyList()
        return OfflineLibraryReconciliation(queued, removed)
    }

    /** The protected identities as playback last set them, for a planner that runs elsewhere. */
    internal fun protectedIdentities(): Set<DownloadIdentity> = protected

    private fun playingIdentities(): Set<DownloadIdentity> =
        protected + playingDownloads.values.mapNotNull { engine.record(it)?.identity }

    /** Release automatic ownership of every retained identity [keep] does not claim. */
    private fun releaseAutomatic(serverId: String, keep: (DownloadIdentity) -> Boolean): List<DownloadRecord> {
        val removed = mutableListOf<DownloadRecord>()
        val playing = playingIdentities()
        queries.selectServerRetentions(serverId).executeAsList().filter { it.automatic_download == 1L }.forEach { old ->
            val id = DownloadIdentity(serverId, old.raw_id, old.transcode_profile)
            if (keep(id)) return@forEach
            if (old.explicit_download == 0L && id in playing) return@forEach
            queries.upsertRetention(serverId, id.rawId, id.transcodeProfile, old.explicit_download, 0,
                old.added_rank, old.last_access_wall)
            if (old.explicit_download == 0L) {
                engine.remove(id, forceDeleteUnpinnedLyrics = true)?.let(removed::add)
            }
        }
        return removed
    }

    /**
     * Shared My Library projection, including pending local membership. Unknown album detail never
     * authorizes deletion. Shells request missing album detail through their existing reader.
     * The projection itself is [OfflineLibraryProjection], which [OfflineLibraryReconcilePlanner]
     * also reads, off the main thread, to learn whether this would change anything.
     */
    fun reconcileFromSeenCache(serverId: String, credentialGeneration: Long, wallClockMilliseconds: Long,
        allowNewDownloads: Boolean = true): OfflineLibraryReconciliation {
        val automatic = settings(serverId).automaticDownloadsEnabled
        if (automatic) engine.requireMediaBinding(serverId)
        val (requests, complete) = projection.members(serverId, automatic, credentialGeneration, wallClockMilliseconds)
        return reconcileCollectionDownloads(serverId, requests, complete, allowNewDownloads, honorSetting = false)
    }

    fun needsAutomaticPlaylistIndex(serverId: String): Boolean =
        settings(serverId).automaticDownloadsEnabled && database.seenCacheQueries.selectList(
            serverId, canonicalListKey("getPlaylists", emptyMap()),
        ).executeAsOneOrNull() == null

    fun missingAutomaticDownloadAlbumIds(serverId: String): List<String> =
        if (!settings(serverId).automaticDownloadsEnabled) emptyList()
        else { engine.requireMediaBinding(serverId); projection.missingAlbumIds(serverId) }

    fun missingAutomaticDownloadTrackIds(serverId: String): List<String> {
        val automatic = settings(serverId).automaticDownloadsEnabled
        if (automatic) engine.requireMediaBinding(serverId)
        return projection.missingTrackIds(serverId, automatic)
    }

    fun missingAutomaticDownloadPlaylistIds(serverId: String): List<String> =
        projection.missingPlaylistIds(serverId, settings(serverId).automaticDownloadsEnabled)

    /** Whether any detail read can serve a download: Automatic Downloads, or a downloaded playlist. */
    fun hydratesDownloadDetails(serverId: String): Boolean =
        settings(serverId).automaticDownloadsEnabled || playlistDownloadIntents(serverId).containsValue(true)

    /** Per-playlist download intent: true downloaded, false kept off this device. Absent follows the setting. */
    fun playlistDownloadIntents(serverId: String): Map<String, Boolean> = projection.playlistDownloadIntents(serverId)

    private fun downloadedPlaylistTracks(serverId: String) = projection.downloadedPlaylistTracks(serverId)
    private fun playlistIds(serverId: String): Set<String> = projection.playlistIds(serverId)
    private fun playlistTracks(serverId: String, included: (String) -> Boolean) = projection.playlistTracks(serverId, included)

    fun stats(serverId: String, allowAutomaticDownloads: Boolean = true): OfflineLibraryStats =
        stats(serverId) { engine.isWaitingForUnmeteredNetwork(it, allowAutomaticDownloads) }

    internal fun stats(serverId: String, isWaiting: (DownloadRecord) -> Boolean): OfflineLibraryStats {
        val rows = engine.records(serverId)
        val cache = rows.filter { isCache(it.identity) }
        val automatic = rows.filter { engine.retention(it.identity)?.automatic_download == 1L }
        val waitingForWiFi = automatic.count(isWaiting)
        val keptByPlaylists = downloadedPlaylistTracks(serverId).tracks
        val automaticOnly = automatic.filter {
            it.state in setOf(DownloadState.Complete, DownloadState.Stale) &&
                engine.retention(it.identity)?.explicit_download == 0L && it.identity.rawId !in keptByPlaylists
        }
        return OfflineLibraryStats(
            rows.filterNot { isCache(it.identity) }.sumOf { it.fileSizeBytes },
            cache.sumOf { it.fileSizeBytes },
            automatic.count {
                it.state !in setOf(DownloadState.Complete, DownloadState.Stale) && !engine.isRetryExhausted(it)
            },
            automatic.count { it.state in setOf(DownloadState.Complete, DownloadState.Stale) },
            artworkBytes(serverId),
            cache.filterNot { it.identity in protected }.sumOf { it.fileSizeBytes } + (artworkUsage[serverId]?.evictable ?: 0),
            waitingForWiFi,
            automaticOnly.size,
            automaticOnly.sumOf { it.fileSizeBytes + engine.files.mixBytes(it) },
        )
    }

    /** What belongs to one song: its cover, and what its lyrics are asked for by. */
    fun downloadedAsset(serverId: String, rawId: String): DownloadedTrackAssetTarget {
        val track = database.seenCacheQueries.selectTrack(serverId, rawId).executeAsOneOrNull()
        val albumArtwork = track?.album_raw_id?.let {
            database.seenCacheQueries.selectAlbum(serverId, it).executeAsOneOrNull()?.artwork_key
        }
        val artist = database.seenCacheQueries.selectCredits(serverId, "track", rawId)
            .executeAsList()
            .firstOrNull { it.role == "track_artist" }?.name
            ?: track?.album_raw_id?.let { albumId ->
                database.seenCacheQueries.selectCredits(serverId, "album", albumId)
                    .executeAsList()
                    .firstOrNull { it.role == "album_artist" }?.name
            }
        return DownloadedTrackAssetTarget(
            rawId = rawId,
            artist = artist,
            title = track?.title,
            artworkKey = albumArtwork ?: track?.artwork_key,
            trackArtworkKey = track?.artwork_key?.takeIf { it != albumArtwork },
        )
    }

    /** Report actual artwork use before and after trimming, including the copy retained with
     * cached audio. Download-owned covers have an independent lifetime. */
    fun planArtworkCache(serverId: String, evictableBytes: Long, pinnedBytes: Long,
        reservationBytes: Long = 0, budgetBytesOverride: Long? = null): ArtworkCacheBudgetPlan {
        require(serverId.isNotBlank())
        engine.requireMediaBinding(serverId)
        require(evictableBytes >= 0 && pinnedBytes >= 0 && reservationBytes >= 0)
        require(budgetBytesOverride == null || budgetBytesOverride >= 0)
        val budget = budgetBytesOverride ?: settings(serverId).cacheBudgetBytes
        val audioBytes = usedCacheBytes(serverId)
        val remaining = (budget - audioBytes).coerceAtLeast(0)
        val afterPinned = (remaining - pinnedBytes).coerceAtLeast(0)
        val target = (afterPinned - reservationBytes).coerceAtLeast(0)
        artworkUsage[serverId] = ArtworkUsage(evictableBytes, pinnedBytes, target)
        return ArtworkCacheBudgetPlan(target, readProtectedArtworkKeys(database, serverId, protected),
            readStreamArtworkKeys(database, serverId), audioBytes > budget || pinnedBytes > remaining)
    }

    /**
     * [planArtworkCache] from [inputs] read off the main thread: the same arithmetic, with the
     * database's part taken from them and the in-flight cache writes from memory. Reads the
     * database only when no settings row existed as the inputs were read and no override is given.
     */
    fun planArtworkCache(serverId: String, evictableBytes: Long, pinnedBytes: Long,
        reservationBytes: Long, budgetBytesOverride: Long?, inputs: ArtworkCacheInputs): ArtworkCacheBudgetPlan {
        require(serverId.isNotBlank())
        engine.requireMediaBinding(serverId)
        require(evictableBytes >= 0 && pinnedBytes >= 0 && reservationBytes >= 0)
        require(budgetBytesOverride == null || budgetBytesOverride >= 0)
        val budget = budgetBytesOverride ?: inputs.budgetBytes ?: settings(serverId).cacheBudgetBytes
        val audioBytes = inputs.completedCacheBytes + inFlightCacheBytes(serverId)
        val remaining = (budget - audioBytes).coerceAtLeast(0)
        val afterPinned = (remaining - pinnedBytes).coerceAtLeast(0)
        val target = (afterPinned - reservationBytes).coerceAtLeast(0)
        artworkUsage[serverId] = ArtworkUsage(evictableBytes, pinnedBytes, target)
        return ArtworkCacheBudgetPlan(target, inputs.protectedArtworkKeys, inputs.streamedArtworkKeys,
            audioBytes > budget || pinnedBytes > remaining)
    }

    /** Clear all evictable artwork without changing the configured budget. Shells trim and
     * acknowledge actual usage before [clearCache] removes unprotected streamed media. */
    fun planClearCache(serverId: String, evictableBytes: Long, pinnedBytes: Long): ArtworkCacheBudgetPlan =
        planArtworkCache(serverId, evictableBytes, pinnedBytes, budgetBytesOverride = 0)

    /**
     * Removes explicit downloads for [rawIds] through the core ownership model (spec §14.5.1–§14.5.2):
     * - If an item is also owned by Automatic Downloads or a downloaded playlist, explicit ownership
     *   is released and the file remains retained under automatic ownership.
     * - If an installed file is protected by active playback or preload, explicit ownership is cleared
     *   immediately and file deletion is deferred until [setProtectedIdentities] releases it.
     * - Otherwise the file and database row are deleted immediately.
     */
    fun releaseExplicitDownloads(serverId: String, rawIds: Collection<String>): ExplicitDownloadRemovalResult {
        require(serverId.isNotBlank())
        engine.requireMediaBinding(serverId)
        val removed = mutableListOf<DownloadRecord>()
        val retainedByAutomatic = mutableSetOf<String>()
        val deferredProtected = mutableSetOf<String>()
        val cancelledRefreshes = mutableListOf<DownloadId>()
        rawIds.asSequence().filter(String::isNotBlank).distinct().forEach { rawId ->
            val retainedRows = engine.recordsForItem(serverId, rawId).filterNot { isCache(it.identity) }
            retainedRows.forEach { row ->
                val identity = row.identity
                val old = engine.retention(identity)
                when {
                    old?.automatic_download == 1L -> {
                        engine.releaseExplicitDownload(identity)
                        retainedByAutomatic += rawId
                    }
                    protects(row) && (row.state == DownloadState.Complete || row.state == DownloadState.Stale) -> {
                        queries.upsertRetention(
                            identity.serverId,
                            identity.rawId,
                            identity.transcodeProfile,
                            0,
                            0,
                            REMOVE_AFTER_PLAYBACK,
                            old?.last_access_wall ?: row.updatedAtWallClock,
                        )
                        if (row.isRefreshing) {
                            engine.pauseForUnmeteredNetwork(row.downloadId, null, row.updatedAtWallClock)
                            cancelledRefreshes += row.downloadId
                        }
                        deferredProtected += rawId
                    }
                    else -> {
                        engine.releaseExplicitDownload(identity)?.let(removed::add)
                    }
                }
            }
        }
        return ExplicitDownloadRemovalResult(removed, retainedByAutomatic, deferredProtected, cancelledRefreshes)
    }

    fun setProtectedIdentities(identities: Set<DownloadIdentity>) {
        check(engine.isMediaBindingCurrent()) { "media binding was revoked" }
        identities.forEach { engine.requireMediaBinding(it.serverId) }
        val previous = playingIdentities()
        playingDownloads.keys.retainAll(identities)
        for (identity in identities) {
            if (!identity.isTranscoded && identity !in playingDownloads) {
                engine.record(identity)?.let { playingDownloads[identity] = it.downloadId }
            }
        }
        protected = identities.toSet()
        val current = playingIdentities()
        val released = previous - current
        val releasedServers = released.map { it.serverId }.toSet()
        (releasedServers + (current - previous).map { it.serverId }).forEach(::artworkOwnersChanged)
        retiredPlaybackFiles.removeAll { row ->
            if (protects(row)) false else {
                engine.files.deleteOldCopy(row)
                true
            }
        }
        released.forEach { id ->
            if (engine.retention(id)?.isDeferredRemoval == true) {
                engine.remove(id, forceDeleteUnpinnedLyrics = true)
            }
        }
        releasedServers.forEach { evict(it, 0) }
    }

    fun markCacheAccess(identity: DownloadIdentity, wallClockMilliseconds: Long) {
        val old = engine.retention(identity) ?: return
        queries.upsertRetention(identity.serverId, identity.rawId, identity.transcodeProfile,
            old.explicit_download, old.automatic_download, old.added_rank, wallClockMilliseconds)
    }

    fun offlinePlaybackPlan(
        serverId: String,
        rawId: String,
        wallClockMilliseconds: Long,
        requestedQuality: StreamingQuality = StreamingQuality.Original,
        allowLowerQualityFallback: Boolean = true,
        legacyCacheQualityUnknown: Boolean = false,
    ): OfflinePlaybackPlanResult {
        val allRows = engine.recordsForItem(serverId, rawId)
        val retainedRows = allRows.filterNot { isCache(it.identity) }.sortedBy { it.identity.isTranscoded }
        val cacheRows = allRows.filter { isCache(it.identity) }
        val legacyAsOriginal = !legacyCacheQualityUnknown
        val matchingCacheRows = cacheRows
            .filter { parseStreamCacheQuality(it.identity.transcodeProfile, legacyAsOriginal).satisfies(requestedQuality) }
            .sortedBy { qualityPreferenceRank(parseStreamCacheQuality(it.identity.transcodeProfile, legacyAsOriginal), requestedQuality) }
        val fallbackCacheRows = if (allowLowerQualityFallback) {
            cacheRows
                .filterNot { parseStreamCacheQuality(it.identity.transcodeProfile, legacyAsOriginal).satisfies(requestedQuality) }
                .sortedByDescending { parseStreamCacheQuality(it.identity.transcodeProfile, legacyAsOriginal)?.maxBitRateKbps ?: Int.MAX_VALUE }
        } else {
            emptyList()
        }
        var sawMissingRetainedFile = false
        for (row in retainedRows + matchingCacheRows + fallbackCacheRows) {
            if (row.state != DownloadState.Complete && row.state != DownloadState.Stale) continue
            val result = engine.offlinePlaybackPlan(row.identity)
            if (result is OfflinePlaybackPlanResult.NotDownloaded) continue
            if (result is OfflinePlaybackPlanResult.Available && engine.verifyOffline(result.plan) == OfflinePlaybackVerification.Valid) {
                markCacheAccess(row.identity, wallClockMilliseconds)
                return result
            }
            val retained = !isCache(row.identity)
            engine.repairMissingOrInvalidRow(row, wallClockMilliseconds)
            artworkOwnersChanged(serverId)
            if (retained) sawMissingRetainedFile = true
        }
        return if (sawMissingRetainedFile) {
            OfflinePlaybackPlanResult.MissingFile
        } else {
            OfflinePlaybackPlanResult.NotDownloaded
        }
    }

    fun setCacheBudgetBytes(serverId: String, bytes: Long): List<DownloadRecord> {
        require(bytes >= 0)
        settings(serverId)
        queries.setCacheBudget(bytes, serverId)
        return evict(serverId, 0)
    }

    fun artworkOwnershipRevision(serverId: String): Long = ownershipRevision[serverId] ?: 0
    fun needsArtworkRefresh(serverId: String): Boolean = serverId in awaitingArtworkTrim

    /** The shell has reconciled actual cover files against owners read at [revision]. Only that
     * report can resume eviction after removing a cached recording. */
    fun acknowledgeArtworkOwners(serverId: String, revision: Long, retainsStreamArtwork: Boolean): Boolean {
        if (artworkOwnershipRevision(serverId) != revision) return false
        if (retainsStreamArtwork) accountsRetainingStreamArtwork.add(serverId)
        else accountsRetainingStreamArtwork.remove(serverId)
        artworkUsage[serverId]?.acknowledged = true
        awaitingArtworkTrim.remove(serverId)
        return true
    }

    private fun artworkOwnersChanged(serverId: String) {
        ownershipRevision[serverId] = artworkOwnershipRevision(serverId) + 1
    }

    /** Applies the current budget after the platform has finished trimming and acknowledged artwork. */
    fun trimCacheToBudget(serverId: String): Boolean = evict(serverId, 0).isNotEmpty()

    fun clearCache(serverId: String): List<DownloadRecord> {
        writes.values.filter { it.row.identity.serverId == serverId }.map { it.row.downloadId.value }.forEach(::abortCacheWrite)
        return engine.records(serverId).filter { isCache(it.identity) && !protects(it) }
            .mapNotNull { engine.remove(it.identity) }.also { if (it.isNotEmpty()) artworkOwnersChanged(serverId) }
    }

    /**
     * A 206 requires an exact FULL resource length. Validated ranges may arrive out of order;
     * promotion requires coverage of every byte. Unknown-length 200 bodies remain sequential.
     */
    fun beginCacheWrite(request: DownloadRequest, responseStatus: Int, rangeStart: Long = 0,
        acceptedContainers: List<AudioContainer> = listOf(request.expectedContainer)): StreamCacheWrite? {
        if (rangeStart < 0 || responseStatus !in setOf(200, 206)) return null
        if (responseStatus == 206 && request.declaredContentLength !is PlaybackContentLength.Exact) return null
        if (responseStatus == 200 && rangeStart != 0L) return null
        val budget = settings(request.identity.serverId).cacheBudgetBytes
        if (budget == 0L) return null
        engine.record(request.identity)?.let { existing ->
            if (!isCache(existing.identity) || existing.downloadId.value in writes || protects(existing)) return null
            val local = engine.offlinePlaybackPlan(existing.identity)
            if (local is OfflinePlaybackPlanResult.Available && engine.verifyOffline(local.plan) == OfflinePlaybackVerification.Valid) return null
            // A launch-interrupted cache transfer has no resumable platform task. Its tombstone
            // must not block this actual playback response from rebuilding the cache.
            engine.remove(existing.identity)
        }
        val expected = (request.declaredContentLength as? PlaybackContentLength.Exact)?.byteCount
        if (expected != null && (expected > budget || rangeStart > expected)) return null
        evict(request.identity.serverId, expected ?: 0)
        if (usedCacheBytes(request.identity.serverId) + artworkBytes(request.identity.serverId) + (expected ?: 0) > budget) return null
        val row = engine.enqueueRetained(request, explicit = false)
        queries.upsertRetention(row.identity.serverId, row.identity.rawId, row.identity.transcodeProfile, 0, 0, 0, request.wallClockMilliseconds)
        database.downloadsQueries.markDownloadStarted(row.downloadId.value)
        return try {
            writes[row.downloadId.value] = CacheWrite(row, engine.files.openTemporaryHandle(row), expected, acceptedContainers.toList())
            StreamCacheWrite(row.downloadId.value)
        } catch (_: Exception) {
            engine.remove(row.identity)
            null
        }
    }

    fun appendCacheWrite(writeId: String, bytes: ByteArray, offset: Long): Boolean {
        val result = appendCacheRange(writeId, bytes, offset)
        if (result == StreamCacheAppendResult.Deferred) abortCacheWrite(writeId)
        return result == StreamCacheAppendResult.Written
    }

    /** A deferred range has changed neither the file nor its coverage. The caller holds it
     * until it has asked the disk executor to reconcile, then retries it on the same writer. */
    fun appendCacheRange(writeId: String, bytes: ByteArray, offset: Long): StreamCacheAppendResult {
        val write = writes[writeId] ?: return StreamCacheAppendResult.Rejected
        fun reject(): StreamCacheAppendResult {
            abortCacheWrite(writeId)
            return StreamCacheAppendResult.Rejected
        }
        if (!engine.isMediaBindingCurrent()) return reject()
        if (bytes.isEmpty()) return if (offset >= 0 && (write.expected == null || offset <= write.expected))
            StreamCacheAppendResult.Written else StreamCacheAppendResult.Rejected
        val end = offset + bytes.size
        if (offset < 0 || end < offset || (write.expected != null && end > write.expected) ||
            (write.expected == null && offset != write.bytes)) return reject()
        val range = ByteRange(offset, end)
        val coverage = mergeCoverage(write.coverage, range)
        if (coverage.size > MAX_CACHE_INTERVALS) return reject()
        val nextExtent = maxOf(write.bytes, end)
        val growth = if (write.expected != null) 0 else nextExtent - write.bytes
        val serverId = write.row.identity.serverId
        val budget = settings(serverId).cacheBudgetBytes
        if ((write.expected ?: nextExtent) > budget) return reject()
        evict(serverId, growth)
        val used = usedCacheBytes(serverId)
        val artwork = artworkUsage[serverId]
        if (used + growth + artworkBytes(serverId) > budget) {
            val remaining = (budget - used - growth).coerceAtLeast(0)
            val target = (remaining - (artwork?.pinned ?: 0)).coerceAtLeast(0)
            val canTrimArtwork = artwork != null && artwork.evictable > target &&
                (!artwork.acknowledged || artwork.target > target)
            if (!needsArtworkRefresh(serverId) && !canTrimArtwork) return reject()
            if (write.deferredRange != range || write.expected == null) {
                write.deferredRange = range
                return StreamCacheAppendResult.Deferred
            }
            // The replay still sees provisional artwork accounting. An exact response reserved
            // its full length on admission, so accepting these bytes adds zero to used. A growing
            // writer above keeps waiting until the disk executor confirms the space is available.
        }
        write.deferredRange = null
        return try {
            // The final whole response can overlap any number of earlier playback windows.
            var cursor = offset
            fun writeUntil(limit: Long) {
                if (limit > cursor) write.file.write(cursor, bytes, (cursor - offset).toInt(), (limit - cursor).toInt())
            }
            for (held in write.coverage) {
                if (held.start >= end) break
                writeUntil(held.start)
                cursor = maxOf(cursor, held.end)
                if (cursor >= end) break
            }
            writeUntil(end)
            write.bytes = nextExtent
            write.coverage = coverage
            StreamCacheAppendResult.Written
        } catch (_: Exception) { reject() }
    }

    fun isCacheWriteComplete(writeId: String): Boolean {
        val write = writes[writeId] ?: return false
        if (!engine.isMediaBindingCurrent()) { abortCacheWrite(writeId); return false }
        val total = write.expected ?: return false
        return write.coverage == listOf(ByteRange(0, total))
    }

    fun finishCacheWrite(writeId: String, metadata: DownloadResponseMetadata, wallClockMilliseconds: Long): DownloadPromotionResult {
        val write = writes.remove(writeId) ?: return DownloadPromotionResult.UnknownDownload
        if (!engine.isMediaBindingCurrent()) {
            try { write.file.close() } catch (_: Exception) { }
            return DownloadPromotionResult.UnknownDownload
        }
        try { write.file.flush(); write.file.close() } catch (_: Exception) {
            discardUnfinishedWrite(write)
            return DownloadPromotionResult.Rejected(DomainError.Protocol.UnexpectedBinary)
        }
        if (write.expected != null && write.coverage != listOf(ByteRange(0, write.expected))) {
            discardUnfinishedWrite(write)
            return DownloadPromotionResult.Rejected(DomainError.Protocol.UnexpectedBinary)
        }
        val result = engine.promote(write.row.downloadId, DownloadResponseMetadata(metadata.contentType,
            write.expected?.let(PlaybackContentLength::Exact) ?: metadata.contentLength), write.acceptedContainers)
        if (result is DownloadPromotionResult.Promoted || result is DownloadPromotionResult.AlreadyPromoted) {
            artworkOwnersChanged(write.row.identity.serverId)
            markCacheAccess(write.row.identity, wallClockMilliseconds)
            evict(write.row.identity.serverId, 0)
        } else discardUnfinishedWrite(write)
        return result
    }

    fun abortCacheWrite(writeId: String) {
        val write = writes.remove(writeId) ?: return
        try { write.file.close() } finally { discardUnfinishedWrite(write) }
    }

    private fun discardUnfinishedWrite(write: CacheWrite) {
        if (!engine.isMediaBindingCurrent()) return
        // An explicit click can upgrade an in-flight cache row. Never delete that ownership.
        if (isCache(write.row.identity)) engine.remove(write.row.identity)
        else {
            engine.files.deleteTemporary(write.row)
            database.downloadsQueries.markDownloadInterrupted(write.row.downloadId.value)
        }
    }

    fun close() { writes.keys.toList().forEach(::abortCacheWrite) }

    private fun usedCacheBytes(serverId: String): Long =
        queries.selectCompletedCacheBytes(serverId).executeAsOne() + inFlightCacheBytes(serverId)

    private fun inFlightCacheBytes(serverId: String): Long =
        writes.values.asSequence().filter { it.row.identity.serverId == serverId && isCache(it.row.identity) }
            .sumOf { it.expected ?: it.bytes }

    private fun cacheIdentitiesByAccess(serverId: String): List<DownloadIdentity> =
        queries.selectCacheIdentitiesByAccess(serverId).executeAsList().map {
            DownloadIdentity(it.server_id, it.raw_id, it.transcode_profile)
        }

    private fun evict(serverId: String, additional: Long): List<DownloadRecord> {
        if (needsArtworkRefresh(serverId)) return emptyList()
        val removed = mutableListOf<DownloadRecord>()
        val budget = settings(serverId).cacheBudgetBytes
        var used = usedCacheBytes(serverId)
        val totalArtwork = artworkBytes(serverId)
        val targetBytes = (budget - additional).coerceAtLeast(0)
        if (used + totalArtwork <= targetBytes) return emptyList()
        val artwork = artworkUsage[serverId]
        if (artwork != null) {
            val available = (budget - used).coerceAtLeast(0)
            val target = ((available - artwork.pinned).coerceAtLeast(0) - additional).coerceAtLeast(0)
            // The shell trims artwork first, then reports the resulting actual usage. Until that
            // acknowledgement arrives, preserve media rather than reversing the priority order.
            if (artwork.evictable > target) return emptyList()
        }
        for (identity in cacheIdentitiesByAccess(serverId)) {
            if (used + totalArtwork <= targetBytes) break
            val row = engine.record(identity) ?: continue
            if (row.downloadId.value in writes || protects(row)) continue
            val victim = engine.remove(row.identity) ?: continue
            removed += victim
            used -= victim.fileSizeBytes
            artworkOwnersChanged(serverId)
            if (totalArtwork > 0 && serverId in accountsRetainingStreamArtwork) {
                // The victim may have held the last reference to its cover. Trim the newly
                // evictable artwork and measure what remains before choosing another recording.
                awaitingArtworkTrim.add(serverId)
                break
            }
        }
        return removed
    }

    private fun isCache(identity: DownloadIdentity): Boolean = engine.retention(identity)?.let {
        it.explicit_download == 0L && it.automatic_download == 0L
    } ?: false

    private fun artworkBytes(serverId: String): Long = artworkUsage[serverId]?.let { it.evictable + it.pinned } ?: 0

    private fun mergeCoverage(held: List<ByteRange>, incoming: ByteRange): List<ByteRange> {
        val merged = mutableListOf<ByteRange>()
        (held + incoming).sortedBy { it.start }.forEach { range ->
            val last = merged.lastOrNull()
            if (last != null && range.start <= last.end) merged[merged.lastIndex] = ByteRange(last.start, maxOf(last.end, range.end))
            else merged += range
        }
        return merged
    }

    private data class ByteRange(val start: Long, val end: Long)
    private data class ArtworkUsage(val evictable: Long, val pinned: Long, val target: Long, var acknowledged: Boolean = false)
    private data class CacheWrite(val row: DownloadRecord, val file: FileHandle, val expected: Long?,
        val acceptedContainers: List<AudioContainer>, var bytes: Long = 0, var coverage: List<ByteRange> = emptyList(),
        var deferredRange: ByteRange? = null)
    private companion object { const val MAX_CACHE_INTERVALS = 1024 }
}

/** `library_depth_entry` category of a playlist's download intent; raw id is the playlist's. */
internal const val PLAYLIST_DOWNLOAD_CATEGORY = "download.playlist"

internal fun streamCacheProfile(
    container: AudioContainer,
    quality: StreamingQuality = StreamingQuality.Original,
): String = "stream:${container.name}:${quality.wireName}"

internal fun parseStreamCacheQuality(
    transcodeProfile: String,
    legacyTwoPartAsOriginal: Boolean = true,
): StreamingQuality? {
    if (!transcodeProfile.startsWith("stream:")) return null
    val parts = transcodeProfile.split(':')
    return when (parts.size) {
        2 -> if (legacyTwoPartAsOriginal) StreamingQuality.Original else null
        3 -> StreamingQuality.fromWireName(parts[2])
        else -> null
    }
}

private fun StreamingQuality?.satisfies(requested: StreamingQuality): Boolean {
    val actual = this ?: return false
    val requestedCap = requested.maxBitRateKbps ?: return actual == StreamingQuality.Original
    val actualCap = actual.maxBitRateKbps ?: return true
    return actualCap >= requestedCap
}

private fun qualityPreferenceRank(cached: StreamingQuality?, requested: StreamingQuality): Int = when {
    cached == requested -> 0
    cached == StreamingQuality.Original -> 1
    else -> 2 + (cached?.maxBitRateKbps ?: 0)
}

/**
 * A playlist created here settled on the server as [serverPlaylistId]: its download intent, kept
 * under the local id while the create was pending, moves to the server's id (spec §14.5.2), so a
 * download chosen before the create synced is not lost with the local id. [kept] false — the
 * create was cancelled — drops the intent with the playlist. Runs in the caller's transaction.
 */
internal fun carryPlaylistDownloadIntent(database: DulcetDatabase, serverId: String, localId: String, serverPlaylistId: String, kept: Boolean) {
    val queries = database.libraryDepthQueries
    val intent = queries.selectEntries(serverId).executeAsList()
        .firstOrNull { it.category == PLAYLIST_DOWNLOAD_CATEGORY && it.raw_id == localId } ?: return
    queries.deleteEntry(serverId, PLAYLIST_DOWNLOAD_CATEGORY, localId)
    if (kept) queries.putEntry(serverId, PLAYLIST_DOWNLOAD_CATEGORY, serverPlaylistId, intent.value_, intent.issue_seq)
}

internal fun readProtectedDownloadAssets(database: DulcetDatabase, serverId: String): List<DownloadedTrackAssetTarget> {
    val rows = database.offlineLibraryQueries.selectProtectedDownloadAssets(serverId).executeAsList().distinctBy { it.raw_id }
    fun firstArtists(kind: String, role: String, ids: List<String>): Map<String, String> = buildMap {
        ids.chunked(500).forEach { batch ->
            database.seenCacheQueries.selectCreditsForSearch(serverId, kind, batch).executeAsList().forEach {
                if (it.role == role && it.owner_raw_id !in this) put(it.owner_raw_id, it.name)
            }
        }
    }
    val tracks = firstArtists("track", "track_artist", rows.map { it.raw_id })
    val albumIds = rows.filter { it.raw_id !in tracks }.mapNotNull { it.album_raw_id }.distinct()
    val albums = firstArtists("album", "album_artist", albumIds)
    return rows.map { row ->
        DownloadedTrackAssetTarget(
            rawId = row.raw_id,
            artist = tracks[row.raw_id] ?: row.album_raw_id?.let(albums::get),
            title = row.title,
            artworkKey = row.album_key ?: row.track_key,
            trackArtworkKey = row.track_key?.takeIf { it != row.album_key },
        )
    }
}

/**
 * Every artwork key a kept download shows, which an artwork trim must keep: the track's own and
 * its album's for each complete or stale download that is not streaming cache, read in one query,
 * and those of the tracks playback protects ([protected]). Reads only; runs on the policy's
 * connection or the planner's.
 */
internal fun readProtectedArtworkKeys(
    database: DulcetDatabase,
    serverId: String,
    protected: Set<DownloadIdentity>,
): List<String> {
    val keys = database.offlineLibraryQueries.selectProtectedArtworkKeys(serverId).executeAsList()
        .mapNotNull { it }.toMutableSet()
    protected.asSequence().filter { it.serverId == serverId }.map { it.rawId }.distinct().forEach { rawId ->
        val track = database.seenCacheQueries.selectTrack(serverId, rawId).executeAsOneOrNull() ?: return@forEach
        track.artwork_key?.let(keys::add)
        track.album_raw_id?.let { database.seenCacheQueries.selectAlbum(serverId, it).executeAsOneOrNull()?.artwork_key }?.let(keys::add)
    }
    return keys.toList()
}

/** Keys supplied by this account for audio that has actually finished caching. */
internal fun readStreamArtworkKeys(database: DulcetDatabase, serverId: String): List<String> = buildSet {
    database.offlineLibraryQueries.selectStreamArtwork(serverId).executeAsList().forEach { row ->
        row.track_key?.let(::add)
        row.album_key?.let(::add)
        row.artist_key?.let(::add)
    }
}.toList()
