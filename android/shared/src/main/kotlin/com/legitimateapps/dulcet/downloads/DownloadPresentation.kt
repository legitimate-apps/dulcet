package com.legitimateapps.dulcet.downloads

import android.content.Context
import android.content.res.Resources
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.legitimateapps.dulcet.core.AndroidDownloadController
import com.legitimateapps.dulcet.core.AndroidDownloadItem
import com.legitimateapps.dulcet.core.AndroidDownloadState
import com.legitimateapps.dulcet.core.AndroidDownloadStatus
import com.legitimateapps.dulcet.core.AndroidLibraryItem
import com.legitimateapps.dulcet.core.PlaylistDownloadSummary
import com.legitimateapps.dulcet.shared.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A track that can be downloaded: the original file of one whose container this device plays
 * directly (spec §14.5 identity `(server, raw id, original)`). A track stored in a format that must
 * be transcoded to play has no download, since its original file would not play offline.
 */
public fun AndroidLibraryItem.Track.downloadItem(): AndroidDownloadItem? =
    if (metadataMissing) null else sourceContainer?.let { AndroidDownloadItem(rawId, it, durationMilliseconds) }

/** An album's downloads as one control: how many of its downloadable tracks are downloaded. */
public data class AlbumDownloads(
    val downloadable: Int,
    val downloaded: Int,
    /** Tracks with a download requested and not yet playable offline. */
    val pending: Int,
    /** Pending tracks currently waiting for Wi-Fi. */
    val waitingForWiFi: Int = 0,
) {
    /** Some of the album is downloaded or requested, so the control removes rather than adds. */
    val anyRequested: Boolean get() = downloaded + pending > 0
    val complete: Boolean get() = downloadable > 0 && downloaded == downloadable
    val isWaitingForWiFi: Boolean get() = !complete && waitingForWiFi > 0 && waitingForWiFi == pending

    public companion object {
        public fun of(tracks: List<AndroidLibraryItem.Track>, statuses: Map<String, AndroidDownloadStatus>): AlbumDownloads {
            val downloadable = tracks.filter { it.downloadItem() != null }
            val requested = downloadable.mapNotNull { statuses[it.rawId] }
            return AlbumDownloads(
                downloadable = downloadable.size,
                downloaded = requested.count(AndroidDownloadStatus::playsOffline),
                pending = requested.count { !it.playsOffline },
                waitingForWiFi = requested.count { it.state == AndroidDownloadState.WaitingForWiFi },
            )
        }
    }
}

/** The words for one track's download, or null when it has none. */
public fun Resources.downloadLine(status: AndroidDownloadStatus?): String? = when {
    status == null -> null
    status.playsOffline -> getString(R.string.download_downloaded)
    status.needsAttention -> getString(R.string.download_needs_attention)
    status.state == AndroidDownloadState.WaitingForWiFi -> getString(R.string.download_waiting_for_wifi)
    status.state == AndroidDownloadState.Downloading -> status.totalBytes?.takeIf { it > 0 }
        ?.let { getString(R.string.download_in_progress_percent, (status.bytesWritten * 100 / it).toInt().coerceIn(0, 100)) }
        ?: getString(R.string.download_in_progress)
    status.state == AndroidDownloadState.Interrupted -> getString(R.string.download_will_retry)
    else -> getString(R.string.download_queued)
}

/** The words for an album's download progress, or null when nothing of it is requested. */
public fun Resources.albumDownloadLine(album: AlbumDownloads): String? = when {
    !album.anyRequested -> null
    album.complete -> getString(R.string.download_album_complete)
    album.isWaitingForWiFi -> getString(R.string.download_waiting_for_wifi)
    else -> getString(R.string.download_album_progress, album.downloaded, album.downloadable)
}

/** The words for a playlist's download progress, or null when the playlist is not downloaded. */
public fun Resources.playlistDownloadLine(summary: PlaylistDownloadSummary?): String? = when {
    summary == null || !summary.wanted -> null
    summary.songsKnown && summary.songCount > 0 && summary.downloadedCount >= summary.songCount ->
        getString(R.string.download_album_complete)
    summary.waitingForWiFiCount > 0 && summary.waitingForWiFiCount == summary.pendingCount ->
        getString(R.string.download_waiting_for_wifi)
    summary.songCount > 0 -> getString(R.string.download_album_progress, summary.downloadedCount, summary.songCount)
    else -> getString(R.string.download_queued)
}

/**
 * What the screens do with downloads. Each request runs off the main thread on the process's
 * controller, which outlives the screen that asked, so leaving the screen does not drop it.
 */
public interface DownloadRequests {
    public val statuses: StateFlow<Map<String, AndroidDownloadStatus>>
    public val revision: StateFlow<Long> get() = ZERO_REVISION
    public fun download(tracks: List<AndroidLibraryItem.Track>)
    public fun downloadNow(tracks: List<AndroidLibraryItem.Track>) { download(tracks) }
    public fun remove(rawIds: Collection<String>)
    public fun setPlaylistDownload(playlistId: String, wanted: Boolean) {}
    public fun downloadPlaylistNow(playlistId: String) {}
    public suspend fun playlistDownloadSummary(playlistId: String): PlaylistDownloadSummary? = null

    public companion object {
        private val ZERO_REVISION = MutableStateFlow(0L)
    }
}

/** Production requests, on the saved account's controller. */
public class AccountDownloadRequests private constructor(private val context: Context) : DownloadRequests {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableStatuses = MutableStateFlow<Map<String, AndroidDownloadStatus>>(emptyMap())
    private val mutableRevision = MutableStateFlow(0L)
    override val statuses: StateFlow<Map<String, AndroidDownloadStatus>> = mutableStatuses
    override val revision: StateFlow<Long> = mutableRevision
    @Volatile private var following: AndroidDownloadController? = null

    /** Follows the saved account's controller; called when a screen shows downloads. */
    internal suspend fun attach() {
        val controller = withContext(Dispatchers.IO) { AndroidDownloads.controller(context) }
        if (controller == null) { mutableStatuses.value = emptyMap(); return }
        if (following === controller) return
        following = controller
        scope.launch { controller.statuses.collect { if (following === controller) mutableStatuses.value = it } }
        scope.launch { controller.revision.collect { if (following === controller) mutableRevision.value = it } }
    }

    override fun download(tracks: List<AndroidLibraryItem.Track>) {
        val items = tracks.mapNotNull { it.downloadItem() }
        if (items.isEmpty()) return
        scope.launch { AndroidDownloads.controller(context)?.download(items) }
    }

    override fun downloadNow(tracks: List<AndroidLibraryItem.Track>) {
        val items = tracks.mapNotNull { it.downloadItem() }
        if (items.isEmpty()) return
        scope.launch { AndroidDownloads.controller(context)?.downloadNow(items) }
    }

    override fun remove(rawIds: Collection<String>) {
        if (rawIds.isEmpty()) return
        val ids = rawIds.toList()
        scope.launch {
            val outcome = AndroidDownloads.controller(context)?.remove(ids) ?: return@launch
            if (outcome.removedRawIds.isEmpty() &&
                outcome.deferredProtectedRawIds.isEmpty() &&
                outcome.retainedByAutomaticRawIds.isNotEmpty()
            ) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, R.string.download_kept_by_automatic, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun setPlaylistDownload(playlistId: String, wanted: Boolean) {
        if (playlistId.isBlank()) return
        scope.launch { AndroidDownloads.controller(context)?.setPlaylistDownload(playlistId, wanted) }
    }

    override fun downloadPlaylistNow(playlistId: String) {
        if (playlistId.isBlank()) return
        scope.launch { AndroidDownloads.controller(context)?.downloadPlaylistNow(playlistId) }
    }

    override suspend fun playlistDownloadSummary(playlistId: String): PlaylistDownloadSummary? =
        withContext(Dispatchers.IO) { AndroidDownloads.controller(context)?.playlistDownloadSummary(playlistId) }

    public companion object {
        @Volatile private var instance: AccountDownloadRequests? = null
        public fun of(context: Context): AccountDownloadRequests = instance ?: synchronized(this) {
            instance ?: AccountDownloadRequests(context.applicationContext).also { instance = it }
        }
    }
}

/**
 * The download statuses for the saved account, following its controller. The first composition
 * creates the controller if nothing has yet, which runs the relaunch reconciliation (spec §14.5).
 */
@Composable
public fun rememberDownloadStatuses(requests: DownloadRequests? = null): Map<String, AndroidDownloadStatus> {
    val context = LocalContext.current
    val source = requests ?: remember(context) { AccountDownloadRequests.of(context) }
    if (source is AccountDownloadRequests) LaunchedEffect(source) { source.attach() }
    val statuses by source.statuses.collectAsState()
    return statuses
}

/** One playlist's live download summary, updated whenever downloads or the playlist change. */
@Composable
public fun rememberPlaylistDownload(
    playlistId: String,
    key: Any? = null,
    requests: DownloadRequests? = null,
): PlaylistDownloadSummary? {
    val context = LocalContext.current
    val source = requests ?: remember(context) { AccountDownloadRequests.of(context) }
    if (source is AccountDownloadRequests) LaunchedEffect(source) { source.attach() }
    val revision by source.revision.collectAsState()
    var summary by remember(playlistId, source) { mutableStateOf<PlaylistDownloadSummary?>(null) }
    LaunchedEffect(playlistId, source, revision, key) {
        summary = source.playlistDownloadSummary(playlistId)
    }
    return summary
}
