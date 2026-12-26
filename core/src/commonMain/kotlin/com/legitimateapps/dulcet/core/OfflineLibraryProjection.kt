package com.legitimateapps.dulcet.core

import com.legitimateapps.dulcet.database.DulcetDatabase
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * What My Library and the downloaded playlists ask this device to keep, read from the seen cache
 * and this device's pending changes. Reads only; it writes nothing and holds no state, so the
 * policy on its confined thread and [OfflineLibraryReconcilePlanner] on its own connection can
 * both read it. Binding checks and the settings row belong to the caller.
 */
internal class OfflineLibraryProjection(private val database: DulcetDatabase) {
    data class PlaylistTracks(val tracks: Map<String, Long>, val complete: Boolean, val missingDetails: List<String>)

    /** The wanted songs, each with its rank, and whether the projection knows every one of them. */
    fun members(serverId: String, automatic: Boolean, credentialGeneration: Long, wallClockMilliseconds: Long):
        Pair<List<AutomaticDownloadMember>, Boolean> {
        val library = database.myLibraryQueries
        // With Automatic Downloads off, only downloaded playlists are projected.
        val members = if (automatic) memberRanks(serverId) else emptyMap()
        val state = library.selectState(serverId).executeAsOneOrNull()
        // A download is released only while the songs held here are those of the last complete read: a list,
        // an album page or a saved change may have moved them since (§29.9).
        var complete = !automatic || state?.complete == 1L && libraryClockNamesSongs(state.library_clock) {
            library.selectMemberIds(serverId, CacheItemKind.Track.wireName).executeAsList().toSet() +
                database.seenCacheQueries.selectLibraryAlbumSongs(serverId).executeAsList().map { it.raw_id }
        }
        val albumSongs = libraryClockCoversAlbumSongs(state?.library_clock)
        val tracks = mutableMapOf<String, Long>()
        members.forEach { (key, rank) ->
            when (key.first) {
                "track" -> tracks[key.second] = maxOf(tracks[key.second] ?: Long.MIN_VALUE, rank)
                // The library's own read named an added album's songs (version 3), so they are among the
                // tracks above; only an album whose add still waits may have songs not known here.
                "album" -> if (!albumSongs || rank == Long.MAX_VALUE) {
                    val album = database.seenCacheQueries.selectAlbum(serverId, key.second).executeAsOneOrNull()
                    if (album?.detail_complete != 1L) complete = false
                    database.seenCacheQueries.selectAlbumTracks(serverId, key.second).executeAsList().forEach {
                        tracks[it.raw_id] = maxOf(tracks[it.raw_id] ?: Long.MIN_VALUE, rank)
                    }
                }
            }
        }
        val playlistProjection = if (automatic) playlistTracks(serverId, automaticPlaylists(serverId))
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
        return requests to complete
    }

    /** With Automatic Downloads on: the member albums whose songs this device has not read. */
    fun missingAlbumIds(serverId: String): List<String> = memberRanks(serverId).entries
        .filter { it.key.first == "album" && database.seenCacheQueries.selectAlbum(serverId, it.key.second).executeAsOneOrNull()?.detail_complete != 1L }
        .sortedByDescending { it.value }.map { it.key.second }

    fun missingTrackIds(serverId: String, automatic: Boolean): List<String> {
        val ids = if (!automatic) downloadedPlaylistTracks(serverId).tracks.keys.toList()
        else memberRanks(serverId).filterKeys { it.first == "track" }.keys.map { it.second } +
            playlistTracks(serverId, automaticPlaylists(serverId)).tracks.keys
        return ids.distinct().filter { database.seenCacheQueries.selectTrack(serverId, it).executeAsOneOrNull()?.source_container == null }
    }

    fun missingPlaylistIds(serverId: String, automatic: Boolean): List<String> =
        if (!automatic) downloadedPlaylistTracks(serverId).missingDetails
        else playlistTracks(serverId, automaticPlaylists(serverId)).missingDetails

    /**
     * The playlists Automatic Downloads keeps here: what the person chose for one, else every one in
     * My Library. What somebody else put in the Server Library waits until it is added (spec §29.9);
     * one the server has said nothing about yet stays, so an update removes no download.
     */
    fun automaticPlaylists(serverId: String): (String) -> Boolean {
        val intents = playlistDownloadIntents(serverId)
        val library = database.myLibraryQueries.selectState(serverId).executeAsOneOrNull()
        if (library?.advertised != 1L || library.playlist_libraries != 1L) return { intents[it] != false }
        val kept = pendingKept(serverId)
        return { id ->
            intents[id] ?: kept[id]
                ?: (database.seenCacheQueries.selectPlaylist(serverId, id).executeAsOneOrNull()?.in_library != 0L)
        }
    }

    /** Per-playlist download intent: true downloaded, false kept off this device. Absent follows the setting. */
    fun playlistDownloadIntents(serverId: String): Map<String, Boolean> =
        database.libraryDepthQueries.selectEntries(serverId).executeAsList()
            .filter { it.category == PLAYLIST_DOWNLOAD_CATEGORY }
            .associate { it.raw_id to (it.value_ == "1") }

    /** The songs of the playlists the person downloaded themselves, whatever the setting. */
    fun downloadedPlaylistTracks(serverId: String): PlaylistTracks {
        val wanted = playlistDownloadIntents(serverId).filterValues { it }.keys
        if (wanted.isEmpty()) return PlaylistTracks(emptyMap(), true, emptyList())
        return playlistTracks(serverId) { it in wanted }
    }

    /**
     * My Library's items by kind and id, with this device's pending changes in; from `dulcetLibrary`
     * version 3 on with the songs of its albums, as [MyLibrarySnapshot] has them.
     */
    fun memberRanks(serverId: String): Map<Pair<String, String>, Long> {
        val seen = database.seenCacheQueries
        val albumSongs = libraryClockCoversAlbumSongs(database.myLibraryQueries.selectState(serverId).executeAsOneOrNull()?.library_clock)
        val stored = if (!albumSongs) emptyMap()
            else seen.selectLibraryAlbumSongs(serverId).executeAsList().groupBy({ it.album_raw_id!! }, { it.raw_id })
        val library = LibraryMembers(
            albumSongs,
            albumOf = { seen.selectTrackAlbum(serverId, it).executeAsOneOrNull()?.album_raw_id },
            songsOf = { stored[it] ?: seen.selectTrackIdsForAlbum(serverId, it).executeAsList() },
        )
        val artists = mutableMapOf<String, LibraryAdded>()
        database.myLibraryQueries.selectMembers(serverId).executeAsList().forEach {
            when (it.item_kind) {
                "album" -> library.albums[it.raw_id] = LibraryAdded(it.added_rank, it.added_at)
                "track" -> library.songs[it.raw_id] = LibraryAdded(it.added_rank, it.added_at)
                else -> artists[it.raw_id] = LibraryAdded(it.added_rank, it.added_at)
            }
        }
        database.protectedReservedDataQueries.selectPendingMutations(serverId).executeAsList().forEach { row ->
            if (row.field_.endsWith(".inLibrary")) {
                val kind = LibraryEntityKind.fromWireName(row.field_.substringBefore('.')) ?: return@forEach
                val value = runCatching { Json.parseToJsonElement(row.value_).jsonObject["value"]?.jsonPrimitive?.intOrNull }.getOrNull()
                if (value != 0 && value != 1) return@forEach
                library.apply(kind, row.target_id, value == 1, row.wall_clock)
                if (kind == LibraryEntityKind.Artist) if (value == 1) artists[row.target_id] = library.pending(row.wall_clock) else artists.remove(row.target_id)
            }
        }
        return buildMap {
            artists.forEach { (id, added) -> put("artist" to id, added.rank) }
            library.albums.forEach { (id, added) -> put("album" to id, added.rank) }
            library.allSongs().forEach { (id, added) -> put("track" to id, added.rank) }
        }
    }

    /** Playlists kept with + here, or let go, that the server has not confirmed. */
    private fun pendingKept(serverId: String): Map<String, Boolean> =
        database.protectedReservedDataQueries.selectPendingMutations(serverId).executeAsList()
            .filter { it.field_ == "${LibraryEntityKind.Playlist.outboxName}.${MutationField.InLibrary.wireName}" }
            .mapNotNull { row ->
                val value = runCatching { Json.parseToJsonElement(row.value_).jsonObject["value"]?.jsonPrimitive?.intOrNull }.getOrNull()
                value?.takeIf { it in 0..1 }?.let { row.target_id to (it == 1) }
            }.toMap()

    /** The account's playlists: its cached index with this device's pending creates and deletes. */
    fun playlistIds(serverId: String): Set<String> {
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
    fun playlistTracks(serverId: String, included: (String) -> Boolean): PlaylistTracks {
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
}

/** Whether a retention row already says what a reconcile would write for [member]. */
internal fun retentionMatches(
    old: com.legitimateapps.dulcet.database.Offline_media_retention,
    member: AutomaticDownloadMember,
): Boolean = old.automatic_download == 1L && old.added_rank == member.addedAtWallClock

/** What the reader's detail warm-up should read so Automatic Downloads can queue (§14.5). */
internal data class OfflineLibraryHydration(
    val enabled: Boolean,
    val albumIds: List<String>,
    val trackIds: List<String>,
    val playlistIds: List<String>,
)

/**
 * [needsReconcile]: whether [OfflineLibraryPolicy.reconcileFromSeenCache] would queue, write or
 * release anything now. False only when the reconcile is certain to be a no-op.
 */
internal data class OfflineLibraryPlan(
    val needsReconcile: Boolean,
    val hydration: OfflineLibraryHydration?,
    val hasDownloadWork: Boolean = false,
)

/** What a server's download states are told from, read together. */
internal class DownloadsRead(
    val rowsByItem: Map<String, List<DownloadRecord>>,
    val cacheOnly: Set<DownloadIdentity>,
    val meteredOverrides: Set<String>,
)

/**
 * Decides, with reads only, whether the My Library reconcile would change anything, and what the
 * detail warm-up still needs. It runs off the main thread on a connection of its own, so a library
 * page arriving costs the main thread nothing when the answer is "no change" — the usual answer,
 * since most pages carry nothing My Library follows. Whatever it reads may change right after;
 * the caller runs it again on every change it is told about, and the reconcile itself stays the
 * authority: this only decides whether to call it.
 */
internal class OfflineLibraryReconcilePlanner(private val database: DulcetDatabase) {
    private val projection = OfflineLibraryProjection(database)

    /**
     * [mediaBindingEpoch]: the binding the policy holds for [serverId]; any other stored binding
     * answers "reconcile", so the policy reaches its own verdict. [protected]: the identities
     * playback protects, as the policy last held them.
     */
    fun plan(
        serverId: String,
        mediaBindingEpoch: String?,
        protected: Set<DownloadIdentity>,
        allowNewDownloads: Boolean,
    ): OfflineLibraryPlan {
        val stored = database.libraryDepthQueries.selectEntry(serverId, MEDIA_BINDING_CATEGORY, MEDIA_BINDING_KEY)
            .executeAsOneOrNull()
        if (!sameMediaBindingEpoch(mediaBindingEpoch, stored)) return OfflineLibraryPlan(true, null)
        // The policy creates the settings row; until it has, let it.
        val settings = database.offlineLibraryQueries.selectSettings(serverId).executeAsOneOrNull()
            ?: return OfflineLibraryPlan(true, null)
        val automatic = settings.automatic_downloads == 1L
        val hydration = OfflineLibraryHydration(
            automatic || projection.playlistDownloadIntents(serverId).containsValue(true),
            if (automatic) projection.missingAlbumIds(serverId) else emptyList(),
            projection.missingTrackIds(serverId, automatic),
            projection.missingPlaylistIds(serverId, automatic),
        )
        val (members, complete) = projection.members(serverId, automatic, 0, 0)
        return OfflineLibraryPlan(
            reconcileWouldChange(serverId, members, complete, protected, allowNewDownloads), hydration,
            database.downloadsQueries.nextDownloadWork(serverId).executeAsOneOrNull() != null,
        )
    }

    /**
     * What an artwork trim's plans read from the database ([OfflineLibraryPolicy.planArtworkCache]),
     * so a cover arriving costs the main thread no SQLite. Null when the stored binding is not
     * [mediaBindingEpoch]: the caller then lets the policy plan by itself.
     */
    fun artworkCacheInputs(
        serverId: String,
        mediaBindingEpoch: String?,
        protected: Set<DownloadIdentity>,
    ): ArtworkCacheInputs? {
        val stored = database.libraryDepthQueries.selectEntry(serverId, MEDIA_BINDING_CATEGORY, MEDIA_BINDING_KEY)
            .executeAsOneOrNull()
        if (!sameMediaBindingEpoch(mediaBindingEpoch, stored)) return null
        return ArtworkCacheInputs(
            database.offlineLibraryQueries.selectSettings(serverId).executeAsOneOrNull()?.cache_budget_bytes,
            database.offlineLibraryQueries.selectCompletedCacheBytes(serverId).executeAsOne(),
            readProtectedArtworkKeys(database, serverId, protected),
            readStreamArtworkKeys(database, serverId),
        )
    }

    fun <T> readBound(serverId: String, mediaBindingEpoch: String?, read: (DulcetDatabase) -> T): T? = database.transactionWithResult {
        val stored = database.libraryDepthQueries.selectEntry(serverId, MEDIA_BINDING_CATEGORY, MEDIA_BINDING_KEY)
            .executeAsOneOrNull()
        if (sameMediaBindingEpoch(mediaBindingEpoch, stored)) read(database) else null
    }

    /** The rows behind the download states of a server's songs; null when the stored binding is not [mediaBindingEpoch]. */
    fun downloads(serverId: String, mediaBindingEpoch: String?): DownloadsRead? = readBound(serverId, mediaBindingEpoch) {
        DownloadsRead(
            it.deferredRemovals().let { removed ->
                readDownloadRecords(it, serverId).filterNot { row -> row.identity in removed }.groupBy { row -> row.identity.rawId }
            },
            database.offlineLibraryQueries.selectServerRetentions(serverId).executeAsList()
                .filter { it.explicit_download == 0L && it.automatic_download == 0L }
                .mapTo(mutableSetOf()) { DownloadIdentity(it.server_id, it.raw_id, it.transcode_profile) },
            database.libraryDepthQueries.selectEntryIDs(serverId, METERED_DOWNLOAD_CATEGORY, "1").executeAsList().toSet(),
        )
    }

    /** Mirrors the policy's collection reconcile (honorSetting false), answering whether it would write. */
    private fun reconcileWouldChange(
        serverId: String,
        members: List<AutomaticDownloadMember>,
        complete: Boolean,
        protected: Set<DownloadIdentity>,
        allowNewDownloads: Boolean,
    ): Boolean {
        val wanted = members.associateBy { it.request.identity }
        for (member in wanted.values) {
            val identity = member.request.identity
            val exists = database.downloadsQueries.selectDownloadByIdentity(
                identity.serverId, identity.rawId, identity.transcodeProfile,
            ).executeAsOneOrNull() != null
            if (!exists) {
                if (allowNewDownloads) return true
                continue
            }
            val old = database.offlineLibraryQueries.selectRetention(
                identity.serverId, identity.rawId, identity.transcodeProfile,
            ).executeAsOneOrNull() ?: return true
            if (!retentionMatches(old, member)) return true
        }
        if (!complete) return false
        return database.offlineLibraryQueries.selectServerRetentions(serverId).executeAsList().any { old ->
            val id = DownloadIdentity(serverId, old.raw_id, old.transcode_profile)
            old.automatic_download == 1L && id !in wanted && !(old.explicit_download == 0L && id in protected)
        }
    }
}
