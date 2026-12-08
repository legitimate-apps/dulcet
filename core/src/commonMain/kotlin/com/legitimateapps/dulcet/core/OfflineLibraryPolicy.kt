package com.legitimateapps.dulcet.core

import com.legitimateapps.dulcet.database.DulcetDatabase
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull
import okio.FileHandle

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
public data class ArtworkCacheBudgetPlan(val targetEvictableBytes: Long, val protectedArtworkKeys: List<String>)
public data class ExplicitDownloadRemovalResult(
    val removed: List<DownloadRecord>,
    val retainedByAutomaticRawIds: Set<String>,
    val deferredProtectedRawIds: Set<String>,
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
    private var protected = emptySet<DownloadIdentity>()
    private val pendingExplicitRemovals = mutableSetOf<DownloadIdentity>()
    private val artworkUsage = mutableMapOf<String, ArtworkUsage>()

    init {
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
                if (identity in protected) continue
                val row = engine.record(identity) ?: continue
                if (row.downloadId.value in writes) continue
                if (engine.remove(row.identity) != null) remaining -= row.fileSizeBytes
            }
        }
    }

    fun settings(serverId: String): OfflineLibrarySettings {
        require(serverId.isNotBlank())
        engine.requireMediaBinding(serverId)
        queries.ensureSettings(serverId)
        val row = queries.selectSettings(serverId).executeAsOne()
        return OfflineLibrarySettings(row.automatic_downloads == 1L, row.cache_budget_bytes)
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
        val songs = projection.tracks.keys
        var downloaded = 0
        var pending = 0
        var waitingForWiFi = 0
        songs.forEach { rawId ->
            val rows = engine.recordsForItem(serverId, rawId).filterNot { isCache(it.identity) }
            when {
                rows.any {
                    (it.state == DownloadState.Complete || it.state == DownloadState.Stale) &&
                        engine.destinationMatchesMetadata(it.downloadId)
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
            wanted = intent ?: (automatic && listed),
            automatic = intent == null && automatic && listed,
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
            queries.upsertRetention(
                serverId, identity.rawId, identity.transcodeProfile,
                old?.explicit_download ?: if (previous != null) 1L else 0L,
                1, member.addedAtWallClock, old?.last_access_wall ?: member.request.wallClockMilliseconds,
            )
            if (previous == null) queued += row
        }
        val removed = if (membershipComplete || !enabled) releaseAutomatic(serverId) { it in wanted } else emptyList()
        return OfflineLibraryReconciliation(queued, removed)
    }

    /** Release automatic ownership of every retained identity [keep] does not claim. */
    private fun releaseAutomatic(serverId: String, keep: (DownloadIdentity) -> Boolean): List<DownloadRecord> {
        val removed = mutableListOf<DownloadRecord>()
        queries.selectServerRetentions(serverId).executeAsList().filter { it.automatic_download == 1L }.forEach { old ->
            val id = DownloadIdentity(serverId, old.raw_id, old.transcode_profile)
            if (keep(id)) return@forEach
            if (old.explicit_download == 0L && id in protected) return@forEach
            queries.upsertRetention(serverId, id.rawId, id.transcodeProfile, old.explicit_download, 0,
                old.added_rank, old.last_access_wall)
            if (old.explicit_download == 0L) {
                // Protected files remain named until a later reconcile can remove them.
                if (id !in protected) engine.remove(id, forceDeleteUnpinnedLyrics = true)?.let(removed::add)
            }
        }
        return removed
    }

    /**
     * Shared My Library projection, including pending local membership. Unknown album detail never
     * authorizes deletion. Shells request missing album detail through their existing reader.
     */
    fun reconcileFromSeenCache(serverId: String, credentialGeneration: Long, wallClockMilliseconds: Long,
        allowNewDownloads: Boolean = true): OfflineLibraryReconciliation {
        val library = database.myLibraryQueries
        val automatic = settings(serverId).automaticDownloadsEnabled
        // With Automatic Downloads off, only downloaded playlists are projected.
        val members = if (automatic) memberRanks(serverId) else emptyMap()
        var complete = !automatic || library.selectState(serverId).executeAsOneOrNull()?.complete == 1L
        val tracks = mutableMapOf<String, Long>()
        members.forEach { (key, rank) ->
            when (key.first) {
                "track" -> tracks[key.second] = maxOf(tracks[key.second] ?: Long.MIN_VALUE, rank)
                "album" -> {
                    val album = database.seenCacheQueries.selectAlbum(serverId, key.second).executeAsOneOrNull()
                    if (album?.detail_complete != 1L) complete = false
                    database.seenCacheQueries.selectAlbumTracks(serverId, key.second).executeAsList().forEach {
                        tracks[it.raw_id] = maxOf(tracks[it.raw_id] ?: Long.MIN_VALUE, rank)
                    }
                }
            }
        }
        val intents = playlistDownloadIntents(serverId)
        val playlistProjection = if (automatic) playlistTracks(serverId) { intents[it] != false }
            else downloadedPlaylistTracks(serverId)
        complete = complete && playlistProjection.complete
        playlistProjection.tracks.forEach { (id, rank) -> tracks[id] = maxOf(tracks[id] ?: Long.MIN_VALUE, rank) }
        val requests = tracks.mapNotNull { (id, rank) ->
            val track = database.seenCacheQueries.selectTrack(serverId, id).executeAsOneOrNull()
            val container = track?.source_container?.let { runCatching { audioContainerFromCacheWireName(it) }.getOrNull() }
            if (container == null) { complete = false; return@mapNotNull null }
            AutomaticDownloadMember(DownloadRequest(DownloadIdentity(serverId, id, DownloadIdentity.ORIGINAL_PROFILE),
                container, null, DownloadServerSnapshot(track.duration_milliseconds, null), credentialGeneration, wallClockMilliseconds), rank)
        }
        return reconcileCollectionDownloads(serverId, requests, complete, allowNewDownloads, honorSetting = false)
    }

    fun needsAutomaticPlaylistIndex(serverId: String): Boolean =
        settings(serverId).automaticDownloadsEnabled && database.seenCacheQueries.selectList(
            serverId, canonicalListKey("getPlaylists", emptyMap()),
        ).executeAsOneOrNull() == null

    fun missingAutomaticDownloadAlbumIds(serverId: String): List<String> =
        if (!settings(serverId).automaticDownloadsEnabled) emptyList() else memberRanks(serverId).entries
            .filter { it.key.first == "album" && database.seenCacheQueries.selectAlbum(serverId, it.key.second).executeAsOneOrNull()?.detail_complete != 1L }
            .sortedByDescending { it.value }.map { it.key.second }

    fun missingAutomaticDownloadTrackIds(serverId: String): List<String> {
        val ids = if (!settings(serverId).automaticDownloadsEnabled) downloadedPlaylistTracks(serverId).tracks.keys.toList()
        else playlistDownloadIntents(serverId).let { intents ->
            memberRanks(serverId).filterKeys { it.first == "track" }.keys.map { it.second } +
                playlistTracks(serverId) { intents[it] != false }.tracks.keys
        }
        return ids.distinct().filter { database.seenCacheQueries.selectTrack(serverId, it).executeAsOneOrNull()?.source_container == null }
    }

    fun missingAutomaticDownloadPlaylistIds(serverId: String): List<String> =
        if (!settings(serverId).automaticDownloadsEnabled) downloadedPlaylistTracks(serverId).missingDetails
        else playlistDownloadIntents(serverId).let { intents -> playlistTracks(serverId) { intents[it] != false }.missingDetails }

    /** Whether any detail read can serve a download: Automatic Downloads, or a downloaded playlist. */
    fun hydratesDownloadDetails(serverId: String): Boolean =
        settings(serverId).automaticDownloadsEnabled || playlistDownloadIntents(serverId).containsValue(true)

    /** Per-playlist download intent: true downloaded, false kept off this device. Absent follows the setting. */
    fun playlistDownloadIntents(serverId: String): Map<String, Boolean> =
        database.libraryDepthQueries.selectEntries(serverId).executeAsList()
            .filter { it.category == PLAYLIST_DOWNLOAD_CATEGORY }
            .associate { it.raw_id to (it.value_ == "1") }

    /** The songs of the playlists the person downloaded themselves, whatever the setting. */
    private fun downloadedPlaylistTracks(serverId: String): PlaylistTracks {
        val wanted = playlistDownloadIntents(serverId).filterValues { it }.keys
        if (wanted.isEmpty()) return PlaylistTracks(emptyMap(), true, emptyList())
        return playlistTracks(serverId) { it in wanted }
    }

    private fun memberRanks(serverId: String): Map<Pair<String, String>, Long> {
        engine.requireMediaBinding(serverId)
        val members = database.myLibraryQueries.selectMembers(serverId).executeAsList()
            .associate { (it.item_kind to it.raw_id) to it.added_rank }.toMutableMap()
        database.protectedReservedDataQueries.selectPendingMutations(serverId).executeAsList().forEach { row ->
            if (row.field_.endsWith(".inLibrary")) {
                val kind = row.field_.substringBefore('.')
                val value = runCatching { Json.parseToJsonElement(row.value_).jsonObject["value"]?.jsonPrimitive?.intOrNull }.getOrNull()
                if (value == 1) members[kind to row.target_id] = Long.MAX_VALUE
                if (value == 0) members.remove(kind to row.target_id)
            }
        }
        return members
    }

    private data class PlaylistTracks(val tracks: Map<String, Long>, val complete: Boolean, val missingDetails: List<String>)

    /** The account's playlists: its cached index with this device's pending creates and deletes. */
    private fun playlistIds(serverId: String): Set<String> {
        val indexKey = canonicalListKey("getPlaylists", emptyMap())
        val ids = database.seenCacheQueries.selectListMembers(serverId, indexKey).executeAsList()
            .filter { it.item_kind == "playlist" }.map { it.raw_id }.toMutableSet()
        val pending = database.protectedReservedDataQueries.selectPendingMutations(serverId).executeAsList()
            .mapNotNull { decodePendingPlaylistRow(it.target_id, it.field_, it.value_, it.local_sequence, it.wall_clock) }
        pending.filterIsInstance<PendingPlaylistRow.Create>().filter { !it.cancelled }.forEach { ids += it.playlistId }
        pending.filterIsInstance<PendingPlaylistRow.Delete>().forEach { ids -= it.playlistId }
        pending.filterIsInstance<PendingPlaylistRow.Create>().filter { it.cancelled }.forEach { ids -= it.playlistId }
        return ids
    }

    /**
     * Account playlist index plus the same pending-edit decoder used by PlaylistEditor, limited
     * to the playlists [included] names. A downloaded playlist ranks by when it was downloaded.
     */
    private fun playlistTracks(serverId: String, included: (String) -> Boolean): PlaylistTracks {
        val indexKey = canonicalListKey("getPlaylists", emptyMap())
        val index = database.seenCacheQueries.selectList(serverId, indexKey).executeAsOneOrNull()
        var complete = index != null && index.coverage != "open" && index.first_loaded_offset == 0L
        val pending = database.protectedReservedDataQueries.selectPendingMutations(serverId).executeAsList()
            .mapNotNull { decodePendingPlaylistRow(it.target_id, it.field_, it.value_, it.local_sequence, it.wall_clock) }
        val ids = playlistIds(serverId).toMutableSet()
        ids.retainAll(included)
        val downloadedAt = database.libraryDepthQueries.selectEntries(serverId).executeAsList()
            .filter { it.category == PLAYLIST_DOWNLOAD_CATEGORY && it.value_ == "1" }.associate { it.raw_id to it.issue_seq }
        val tracks = mutableMapOf<String, Long>()
        val missing = mutableListOf<String>()
        ids.forEach { id ->
            val create = pending.filterIsInstance<PendingPlaylistRow.Create>().firstOrNull { it.playlistId == id }
            val edit = pending.filterIsInstance<PendingPlaylistRow.Entries>().firstOrNull { it.playlistId == id }
            val header = database.seenCacheQueries.selectPlaylist(serverId, id).executeAsOneOrNull()
            val detail = database.seenCacheQueries.selectList(serverId, playlistDetailListKey(id)).executeAsOneOrNull()
            val known = create != null || edit?.target != null || (header?.detail_complete == 1L && detail != null)
            if (!known) { complete = false; missing += id }
            val cached = database.seenCacheQueries.selectListMembers(serverId, playlistDetailListKey(id)).executeAsList()
                .filter { it.item_kind == "track" }.map { it.raw_id }
            val songs = create?.songs ?: edit?.target ?: (cached + edit?.suffix.orEmpty().drop(edit?.appended ?: 0))
            val rank = maxOf(create?.wallClock ?: edit?.wallClock ?: header?.fetched_at_wall ?: 0, downloadedAt[id] ?: 0)
            songs.forEach { tracks[it] = maxOf(tracks[it] ?: Long.MIN_VALUE, rank) }
        }
        return PlaylistTracks(tracks, complete, missing)
    }

    fun stats(serverId: String, allowAutomaticDownloads: Boolean = true): OfflineLibraryStats =
        stats(serverId) { engine.isWaitingForUnmeteredNetwork(it, allowAutomaticDownloads) }

    internal fun stats(serverId: String, isWaiting: (DownloadRecord) -> Boolean): OfflineLibraryStats {
        val rows = engine.records(serverId)
        val cache = rows.filter { isCache(it.identity) }
        val automatic = rows.filter { engine.retention(it.identity)?.automatic_download == 1L }
        val waitingForWiFi = automatic.count(isWaiting)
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
        )
    }

    /** Retained complete/stale downloads whose full-size cover and lyrics should be kept offline. */
    fun protectedDownloadedAssets(serverId: String): List<DownloadedTrackAssetTarget> {
        require(serverId.isNotBlank())
        engine.requireMediaBinding(serverId)
        val seen = mutableSetOf<String>()
        val targets = mutableListOf<DownloadedTrackAssetTarget>()
        engine.records(serverId)
            .asSequence()
            .filter { (it.state == DownloadState.Complete || it.state == DownloadState.Stale) && !isCache(it.identity) }
            .forEach { row ->
                if (!seen.add(row.identity.rawId)) return@forEach
                val track = database.seenCacheQueries.selectTrack(serverId, row.identity.rawId).executeAsOneOrNull()
                val albumArtwork = track?.album_raw_id?.let {
                    database.seenCacheQueries.selectAlbum(serverId, it).executeAsOneOrNull()?.artwork_key
                }
                val artist = database.seenCacheQueries.selectCredits(serverId, "track", row.identity.rawId)
                    .executeAsList()
                    .firstOrNull { it.role == "track_artist" }?.name
                    ?: track?.album_raw_id?.let { albumId ->
                        database.seenCacheQueries.selectCredits(serverId, "album", albumId)
                            .executeAsList()
                            .firstOrNull { it.role == "album_artist" }?.name
                    }
                targets += DownloadedTrackAssetTarget(
                    rawId = row.identity.rawId,
                    artist = artist,
                    title = track?.title,
                    artworkKey = albumArtwork ?: track?.artwork_key,
                    trackArtworkKey = track?.artwork_key?.takeIf { it != albumArtwork },
                )
            }
        return targets
    }

    /** Report actual artwork use before and after the shell trims. Only 256 px pinned keys are
     * protected by the executor; all target arithmetic and retained-item selection lives here. */
    fun planArtworkCache(serverId: String, evictableBytes: Long, pinnedBytes: Long,
        reservationBytes: Long = 0, budgetBytesOverride: Long? = null): ArtworkCacheBudgetPlan {
        require(serverId.isNotBlank())
        engine.requireMediaBinding(serverId)
        require(evictableBytes >= 0 && pinnedBytes >= 0 && reservationBytes >= 0)
        require(budgetBytesOverride == null || budgetBytesOverride >= 0)
        artworkUsage[serverId] = ArtworkUsage(evictableBytes, pinnedBytes)
        val budget = budgetBytesOverride ?: settings(serverId).cacheBudgetBytes
        val remaining = (budget - usedCacheBytes(serverId)).coerceAtLeast(0)
        val afterPinned = (remaining - pinnedBytes).coerceAtLeast(0)
        val target = (afterPinned - reservationBytes).coerceAtLeast(0)
        return ArtworkCacheBudgetPlan(target, protectedArtworkKeys(serverId))
    }

    /** Clear all evictable artwork without changing the configured budget. Shells trim and
     * acknowledge actual usage before [clearCache] removes unprotected streamed media. */
    fun planClearCache(serverId: String, evictableBytes: Long, pinnedBytes: Long): ArtworkCacheBudgetPlan =
        planArtworkCache(serverId, evictableBytes, pinnedBytes, budgetBytesOverride = 0)

    private fun protectedArtworkKeys(serverId: String): List<String> {
        val keys = queries.selectProtectedArtworkKeys(serverId).executeAsList().mapNotNull { it.artwork_key }.toMutableSet()
        engine.records(serverId)
            .asSequence()
            .filter { (it.state == DownloadState.Complete || it.state == DownloadState.Stale) && !isCache(it.identity) }
            .map { it.identity.rawId }
            .distinct()
            .forEach { rawId ->
                val track = database.seenCacheQueries.selectTrack(serverId, rawId).executeAsOneOrNull() ?: return@forEach
                track.artwork_key?.let(keys::add)
                track.album_raw_id?.let { database.seenCacheQueries.selectAlbum(serverId, it).executeAsOneOrNull()?.artwork_key }?.let(keys::add)
            }
        protected.asSequence().filter { it.serverId == serverId }.map { it.rawId }.distinct().forEach { rawId ->
            val track = database.seenCacheQueries.selectTrack(serverId, rawId).executeAsOneOrNull() ?: return@forEach
            track.artwork_key?.let(keys::add)
            track.album_raw_id?.let { database.seenCacheQueries.selectAlbum(serverId, it).executeAsOneOrNull()?.artwork_key }?.let(keys::add)
        }
        return keys.toList()
    }

    /**
     * Removes explicit downloads for [rawIds] through the core ownership model (spec §14.5.1–§14.5.2):
     * - If an item is also owned by Automatic Downloads or a downloaded playlist, explicit ownership
     *   is released and the file remains retained under automatic ownership.
     * - If an item is currently protected by active playback or preload, explicit ownership is cleared
     *   immediately and file deletion is deferred until [setProtectedIdentities] releases it.
     * - Otherwise the file and database row are deleted immediately.
     */
    fun releaseExplicitDownloads(serverId: String, rawIds: Collection<String>): ExplicitDownloadRemovalResult {
        require(serverId.isNotBlank())
        engine.requireMediaBinding(serverId)
        val removed = mutableListOf<DownloadRecord>()
        val retainedByAutomatic = mutableSetOf<String>()
        val deferredProtected = mutableSetOf<String>()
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
                    identity in protected -> {
                        queries.upsertRetention(
                            identity.serverId,
                            identity.rawId,
                            identity.transcodeProfile,
                            0,
                            0,
                            old?.added_rank ?: 0,
                            old?.last_access_wall ?: row.updatedAtWallClock,
                        )
                        pendingExplicitRemovals += identity
                        deferredProtected += rawId
                    }
                    else -> {
                        pendingExplicitRemovals -= identity
                        engine.releaseExplicitDownload(identity)?.let(removed::add)
                    }
                }
            }
        }
        return ExplicitDownloadRemovalResult(removed, retainedByAutomatic, deferredProtected)
    }

    fun setProtectedIdentities(identities: Set<DownloadIdentity>) {
        check(engine.isMediaBindingCurrent()) { "media binding was revoked" }
        identities.forEach { engine.requireMediaBinding(it.serverId) }
        val released = protected - identities
        val releasedServers = released.map { it.serverId }.toSet()
        protected = identities.toSet()
        released.forEach { id ->
            if (pendingExplicitRemovals.remove(id) && isCache(id)) {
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
    ): OfflinePlaybackPlanResult {
        val allRows = engine.recordsForItem(serverId, rawId)
        val retainedRows = allRows.filterNot { isCache(it.identity) }.sortedBy { it.identity.isTranscoded }
        val cacheRows = allRows.filter { isCache(it.identity) }
        val matchingCacheRows = cacheRows
            .filter { parseStreamCacheQuality(it.identity.transcodeProfile).satisfies(requestedQuality) }
            .sortedBy { qualityPreferenceRank(parseStreamCacheQuality(it.identity.transcodeProfile), requestedQuality) }
        val fallbackCacheRows = if (allowLowerQualityFallback) {
            cacheRows
                .filterNot { parseStreamCacheQuality(it.identity.transcodeProfile).satisfies(requestedQuality) }
                .sortedByDescending { parseStreamCacheQuality(it.identity.transcodeProfile)?.maxBitRateKbps ?: Int.MAX_VALUE }
        } else {
            emptyList()
        }
        var sawMissingRetainedFile = false
        for (row in retainedRows + matchingCacheRows + fallbackCacheRows) {
            if (row.state != DownloadState.Complete && row.state != DownloadState.Stale) continue
            val result = engine.offlinePlaybackPlan(row.identity)
            if (result is OfflinePlaybackPlanResult.Available && engine.verifyOffline(result.plan) == OfflinePlaybackVerification.Valid) {
                markCacheAccess(row.identity, wallClockMilliseconds)
                return result
            }
            val retained = !isCache(row.identity)
            engine.repairMissingOrInvalidRow(row, wallClockMilliseconds)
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

    fun clearCache(serverId: String): List<DownloadRecord> {
        writes.values.filter { it.row.identity.serverId == serverId }.map { it.row.downloadId.value }.forEach(::abortCacheWrite)
        return engine.records(serverId).filter { isCache(it.identity) && it.identity !in protected }
            .mapNotNull { engine.remove(it.identity) }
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
            if (!isCache(existing.identity) || existing.downloadId.value in writes || existing.identity in protected) return null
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
        val write = writes[writeId] ?: return false
        if (!engine.isMediaBindingCurrent()) { abortCacheWrite(writeId); return false }
        if (bytes.isEmpty()) return offset >= 0 && (write.expected == null || offset <= write.expected)
        val end = offset + bytes.size
        if (offset < 0 || end < offset || (write.expected != null && end > write.expected) ||
            (write.expected == null && offset != write.bytes)) {
            abortCacheWrite(writeId); return false
        }
        val coverage = mergeCoverage(write.coverage, ByteRange(offset, end))
        if (coverage.size > MAX_CACHE_INTERVALS) { abortCacheWrite(writeId); return false }
        val nextExtent = maxOf(write.bytes, end)
        val growth = if (write.expected != null) 0 else nextExtent - write.bytes
        evict(write.row.identity.serverId, growth)
        if (usedCacheBytes(write.row.identity.serverId) + artworkBytes(write.row.identity.serverId) + growth >
            settings(write.row.identity.serverId).cacheBudgetBytes) {
            abortCacheWrite(writeId); return false
        }
        return try {
            write.file.write(offset, bytes, 0, bytes.size)
            write.bytes = nextExtent
            write.coverage = coverage
            true
        } catch (_: Exception) { abortCacheWrite(writeId); false }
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
        queries.selectCompletedCacheBytes(serverId).executeAsOne() +
            writes.values.asSequence().filter { it.row.identity.serverId == serverId && isCache(it.row.identity) }
                .sumOf { it.expected ?: it.bytes }

    private fun cacheIdentitiesByAccess(serverId: String): List<DownloadIdentity> =
        queries.selectCacheIdentitiesByAccess(serverId).executeAsList().map {
            DownloadIdentity(it.server_id, it.raw_id, it.transcode_profile)
        }

    private fun evict(serverId: String, additional: Long): List<DownloadRecord> {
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
            if (identity in protected) continue
            val row = engine.record(identity) ?: continue
            if (row.downloadId.value in writes) continue
            engine.remove(row.identity)?.let { removed += it; used -= it.fileSizeBytes }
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
    private data class ArtworkUsage(val evictable: Long, val pinned: Long)
    private data class CacheWrite(val row: DownloadRecord, val file: FileHandle, val expected: Long?,
        val acceptedContainers: List<AudioContainer>, var bytes: Long = 0, var coverage: List<ByteRange> = emptyList())
    private companion object { const val MAX_CACHE_INTERVALS = 1024 }
}

/** `library_depth_entry` category of a playlist's download intent; raw id is the playlist's. */
internal const val PLAYLIST_DOWNLOAD_CATEGORY = "download.playlist"

internal fun streamCacheProfile(
    container: AudioContainer,
    quality: StreamingQuality = StreamingQuality.Original,
): String = "stream:${container.name}:${quality.wireName}"

internal fun parseStreamCacheQuality(transcodeProfile: String): StreamingQuality? {
    if (!transcodeProfile.startsWith("stream:")) return null
    val parts = transcodeProfile.split(':')
    return when (parts.size) {
        2 -> StreamingQuality.Original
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
