package com.legitimateapps.dulcet.downloads

import android.content.Context
import android.content.res.Resources
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.legitimateapps.dulcet.AndroidAccountCredentialStore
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A track that can be downloaded (spec §14.5 identity `(server, raw id, original)`): its original file,
 * or the FLAC the server makes of one in a format no player knows. A track whose format the server
 * doesn't name has no download.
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
    /** Pending tracks currently waiting for disk space. */
    val waitingForSpace: Int = 0,
) {
    /** Some of the album is downloaded or requested, so the control removes rather than adds. */
    val anyRequested: Boolean get() = downloaded + pending > 0
    val complete: Boolean get() = downloadable > 0 && downloaded == downloadable
    val isWaitingForWiFi: Boolean get() = !complete && waitingForWiFi > 0 && waitingForWiFi == pending
    val isWaitingForSpace: Boolean get() = !complete && waitingForSpace > 0

    public companion object {
        public fun of(tracks: List<AndroidLibraryItem.Track>, statuses: Map<String, AndroidDownloadStatus>): AlbumDownloads {
            val downloadable = tracks.filter { it.downloadItem() != null }
            val requested = downloadable.mapNotNull { statuses[it.rawId] }
            return AlbumDownloads(
                downloadable = downloadable.size,
                downloaded = requested.count(AndroidDownloadStatus::playsOffline),
                pending = requested.count { !it.playsOffline },
                waitingForWiFi = requested.count { it.state == AndroidDownloadState.WaitingForWiFi },
                waitingForSpace = requested.count { it.state == AndroidDownloadState.WaitingForSpace },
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
    status.state == AndroidDownloadState.WaitingForSpace -> getString(R.string.download_not_enough_space)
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
    album.isWaitingForSpace -> getString(R.string.download_not_enough_space)
    album.isWaitingForWiFi -> getString(R.string.download_waiting_for_wifi)
    else -> getString(R.string.download_album_progress, album.downloaded, album.downloadable)
}

/** The words for a playlist's download progress, or null when the playlist is not downloaded. */
public fun Resources.playlistDownloadLine(
    summary: PlaylistDownloadSummary?, lacksSpace: Boolean = false, canDownload: Boolean = true,
): String? = when {
    summary == null || !summary.wanted -> null
    summary.songsKnown && summary.songCount > 0 && summary.downloadedCount >= summary.songCount ->
        getString(R.string.download_album_complete)
    !canDownload -> null
    summary.waitingForWiFiCount > 0 && summary.waitingForWiFiCount == summary.pendingCount ->
        getString(R.string.download_waiting_for_wifi)
    lacksSpace && summary.pendingCount > 0 -> getString(R.string.download_not_enough_space)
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
    public val lacksSpace: StateFlow<Boolean> get() = FALSE_FLOW
    public fun download(tracks: List<AndroidLibraryItem.Track>)
    public fun downloadNow(tracks: List<AndroidLibraryItem.Track>) { download(tracks) }
    public fun remove(rawIds: Collection<String>)
    public fun setPlaylistDownload(playlistId: String, wanted: Boolean) {}
    public fun downloadPlaylistNow(playlistId: String) {}
    public suspend fun playlistDownloadSummary(playlistId: String): PlaylistDownloadSummary? = null

    public companion object {
        private val ZERO_REVISION = MutableStateFlow(0L)
        private val FALSE_FLOW = MutableStateFlow(false)
    }
}

/** Production requests, on the saved account's controller. */
public class AccountDownloadRequests private constructor(private val context: Context, private val accountId: String) : DownloadRequests {
    private val credentials = AndroidAccountCredentialStore(context)
    private fun currentAccount() = credentials.activeAccountId() == accountId
    private fun controller() = AndroidDownloads.controller(context, accountId)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    public var canDownload: Boolean by mutableStateOf(true)
        private set
    private val mutableStatuses = MutableStateFlow<Map<String, AndroidDownloadStatus>>(emptyMap())
    private val mutableRevision = MutableStateFlow(0L)
    private val mutableLacksSpace = MutableStateFlow(false)
    override val statuses: StateFlow<Map<String, AndroidDownloadStatus>> = mutableStatuses
    override val revision: StateFlow<Long> = mutableRevision
    override val lacksSpace: StateFlow<Boolean> = mutableLacksSpace
    private suspend fun attach() = kotlinx.coroutines.coroutineScope {
        val controller = withContext(Dispatchers.IO) { controller() } ?: return@coroutineScope
        launch { controller.canDownload.collect { canDownload = it } }
        launch { controller.statuses.collect { mutableStatuses.value = it } }
        launch { controller.revision.collect { mutableRevision.value = it } }
        launch { controller.lacksSpace.collect { mutableLacksSpace.value = it } }
        Unit
    }

    override fun download(tracks: List<AndroidLibraryItem.Track>) {
        val items = tracks.mapNotNull { it.downloadItem() }
        if (items.isEmpty()) return
        forCurrentAccount { current -> download(items, downloadNow = false, stillCurrent = current) }
    }

    override fun downloadNow(tracks: List<AndroidLibraryItem.Track>) {
        val ids = tracks.map { it.rawId }
        if (ids.isEmpty()) return
        forCurrentAccount { current -> allowDownloadNow(ids, current) }
    }

    private fun forCurrentAccount(action: suspend AndroidDownloadController.(() -> Boolean) -> Unit) {
        scope.launch { controller()?.action(::currentAccount) }
    }

    override fun remove(rawIds: Collection<String>) {
        if (rawIds.isEmpty()) return
        val ids = rawIds.toList()
        forCurrentAccount { current ->
            val outcome = remove(ids, current)
            if (outcome.removedRawIds.isEmpty() &&
                outcome.deferredProtectedRawIds.isEmpty() &&
                outcome.retainedByAutomaticRawIds.isNotEmpty() && current()
            ) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, R.string.download_kept_by_automatic, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun setPlaylistDownload(playlistId: String, wanted: Boolean) {
        if (playlistId.isBlank()) return
        forCurrentAccount { current -> setPlaylistDownload(playlistId, wanted, current) }
    }

    override fun downloadPlaylistNow(playlistId: String) {
        if (playlistId.isBlank()) return
        forCurrentAccount { current -> downloadPlaylistNow(playlistId, current) }
    }

    override suspend fun playlistDownloadSummary(playlistId: String): PlaylistDownloadSummary? =
        withContext(Dispatchers.IO) { controller()?.playlistDownloadSummary(playlistId) }

    public companion object {
        public val Local: ProvidableCompositionLocal<AccountDownloadRequests?> = compositionLocalOf { null }

        @Composable
        public fun rememberFor(accountId: String): AccountDownloadRequests {
            val context = LocalContext.current.applicationContext
            val requests = remember(context, accountId) { AccountDownloadRequests(context, accountId) }
            LaunchedEffect(requests) { requests.attach() }
            return requests
        }

        @Composable
        public fun current(): AccountDownloadRequests {
            Local.current?.let { return it }
            val context = LocalContext.current
            return rememberFor(remember(context) { AndroidAccountCredentialStore(context).activeAccountId().orEmpty() })
        }
    }
}

/**
 * The download statuses for the saved account, following its controller. The first composition
 * creates the controller if nothing has yet, which runs the relaunch reconciliation (spec §14.5).
 */
@Composable
public fun rememberDownloadStatuses(requests: DownloadRequests? = null): Map<String, AndroidDownloadStatus> {
    val source = requests ?: AccountDownloadRequests.current()
    val statuses by source.statuses.collectAsState()
    return if (LocalCanDownload.current) statuses else remember(statuses) { statuses.filterValues { it.playsOffline } }
}

public val LocalCanDownload: ProvidableCompositionLocal<Boolean> = compositionLocalOf { true }

/** One playlist's live download summary, updated whenever downloads or the playlist change. */
@Composable
public fun rememberPlaylistDownload(
    playlistId: String,
    key: Any? = null,
    requests: DownloadRequests? = null,
): PlaylistDownloadSummary? {
    val source = requests ?: AccountDownloadRequests.current()
    val revision by source.revision.collectAsState()
    var summary by remember(playlistId, source) { mutableStateOf<PlaylistDownloadSummary?>(null) }
    LaunchedEffect(playlistId, source, revision, key) {
        summary = source.playlistDownloadSummary(playlistId)
    }
    return summary
}

@Composable
public fun rememberLacksDownloadSpace(requests: DownloadRequests? = null): Boolean {
    val source = requests ?: AccountDownloadRequests.current()
    return LocalCanDownload.current && source.lacksSpace.collectAsState().value
}

/** Rechecks disk room every minute while waiting for space in the foreground; never wakes in the background. */
@Composable
public fun DownloadSpaceRecheck(accountId: String, requests: DownloadRequests) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var started by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
    var resumes by remember(lifecycle) { mutableStateOf(0) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) { if (!started) resumes += 1; started = true }
            else if (event == Lifecycle.Event.ON_STOP) started = false
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    if (!started || !rememberLacksDownloadSpace(requests)) return
    LaunchedEffect(accountId, resumes) {
        if (resumes > 0) withContext(Dispatchers.IO) { AndroidDownloads.existingController(accountId)?.scheduleNext() }
        while (true) {
            delay(60_000L)
            withContext(Dispatchers.IO) { AndroidDownloads.existingController(accountId)?.scheduleNext() }
        }
    }
}
