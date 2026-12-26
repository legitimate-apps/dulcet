package com.legitimateapps.dulcet.core

import com.legitimateapps.dulcet.database.DulcetDatabase
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath

/**
 * The one rule for what is on this phone (spec §14.5.1, §28 2026-12-09). Every surface asks it:
 * Downloaded's lists and counts, a row's offline greying, and the queue's offline skip.
 *
 * - **Playable here**: a `download` row that is `complete` or `stale` whose file is a regular,
 *   non-empty file of the recorded length. A streamed copy the cache kept counts: it plays without
 *   the server for as long as it is here, so it is never greyed out or skipped.
 * - **Downloaded** (kept): playable here AND owned by an explicit or automatic download, or by no
 *   retention row at all (a download from before ownership existed). A streamed copy is evictable
 *   and owned by neither, so it is never listed or counted in Downloaded.
 */
internal object OnDeviceMedia {
    /** Whether a download row's state can still play from its file (`stale` = an update exists). */
    fun stateIsPlayable(state: String): Boolean = state == "complete" || state == "stale"

    /** Whether the person's download policy keeps this file; null means no retention row. */
    fun isKept(explicitDownload: Long?, automaticDownload: Long?, hasRetentionRow: Boolean): Boolean =
        !hasRetentionRow || explicitDownload == 1L || automaticDownload == 1L

    /**
     * The file check: a regular, non-empty file matching the expected length when one is recorded.
     * Without a [root] the caller has no file system to look at and trusts the row.
     */
    fun fileIsPlayable(fileSystem: FileSystem?, root: Path?, relativePath: String, expectedByteLength: Long?): Boolean {
        val base = root ?: return true
        val fs = fileSystem ?: return false
        val metadata = fs.metadataOrNull(base / relativePath) ?: return false
        if (!metadata.isRegularFile) return false
        val size = metadata.size ?: return false
        if (size <= 0L) return false
        return expectedByteLength == null || size == expectedByteLength
    }

    /** One read of a server's download and retention rows, one file check per row. */
    fun trackSets(
        database: DulcetDatabase,
        serverId: String,
        fileSystem: FileSystem?,
        root: Path?,
    ): DownloadedTrackSets {
        val rows = database.downloadsQueries.selectDownloadsForServer(serverId).executeAsList()
        val retentions = database.offlineLibraryQueries.selectServerRetentions(serverId).executeAsList()
            .associateBy { it.raw_id to it.transcode_profile }
        val local = mutableSetOf<String>()
        val downloaded = mutableSetOf<String>()
        val kept = mutableListOf<KeptDownload>()
        for (row in rows) {
            if (!stateIsPlayable(row.state)) continue
            val ownership = retentions[row.raw_id to row.transcode_profile]
            if (ownership?.isDeferredRemoval == true) continue
            if (!fileIsPlayable(fileSystem, root, row.file_relative_path, row.expected_byte_length)) continue
            local += row.raw_id
            if (isKept(ownership?.explicit_download, ownership?.automatic_download, ownership != null)) {
                downloaded += row.raw_id
                val automatic = ownership != null && ownership.explicit_download == 0L
                kept += KeptDownload(row.raw_id, ownership?.added_rank?.takeIf { automatic })
            }
        }
        return DownloadedTrackSets(local, downloaded, newestFirst(kept))
    }

    /** Which of [among] can play from this device: only their files are checked, however much is downloaded. */
    fun localTracks(
        database: DulcetDatabase,
        serverId: String,
        fileSystem: FileSystem?,
        root: Path?,
        among: Set<String>,
    ): Set<String> {
        if (among.isEmpty()) return emptySet()
        val removed = database.deferredRemovals()
        return database.downloadsQueries.selectDownloadsForServer(serverId).executeAsList().filter {
            it.raw_id in among && stateIsPlayable(it.state) &&
                (removed.isEmpty() || DownloadIdentity(serverId, it.raw_id, it.transcode_profile) !in removed) &&
                fileIsPlayable(fileSystem, root, it.file_relative_path, it.expected_byte_length)
        }.mapTo(mutableSetOf()) { it.raw_id }
    }

    /** A kept download; [automaticAddedAt] is when its song joined the library, for an automatic one. */
    internal data class KeptDownload(val rawId: String, val automaticAddedAt: Long?)

    /**
     * Latest first, from [asked], which is in the order the downloads were asked for. Automatic ones are
     * asked for the newest addition first, so neighbours among them go by when they were added.
     */
    internal fun newestFirst(asked: List<KeptDownload>): List<String> {
        val ordered = mutableListOf<KeptDownload>()
        var neighbours = mutableListOf<KeptDownload>()
        fun settle() {
            ordered += neighbours.sortedByDescending { it.automaticAddedAt }
            neighbours = mutableListOf()
        }
        for (download in asked.asReversed()) {
            if (download.automaticAddedAt == null) {
                settle()
                ordered += download
            } else {
                neighbours += download
            }
        }
        settle()
        return ordered.map { it.rawId }.distinct()
    }
}

/**
 * [OnDeviceMedia]'s "playable here" set held in memory for the queue, which asks it for every entry
 * a skip walks past, on every publication while offline. It reads the database and checks files
 * once per server until [invalidate] (a download changed, or the connection changed), not once per
 * question.
 */
internal class OnDeviceMediaIndex(
    private val database: DulcetDatabase,
    downloadRootPath: String?,
    private val fileSystem: FileSystem?,
) {
    private val root = downloadRootPath?.takeIf(String::isNotBlank)?.toPath(normalize = true)
    private var sets = mutableMapOf<String, Set<String>>()

    fun isPlayableHere(serverId: String, rawId: String): Boolean =
        rawId in sets.getOrPut(serverId) { OnDeviceMedia.trackSets(database, serverId, fileSystem, root).local }

    fun invalidate() {
        sets = mutableMapOf()
    }
}
