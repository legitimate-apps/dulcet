package com.legitimateapps.dulcet.downloads

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.legitimateapps.dulcet.AccountCredentialStore
import com.legitimateapps.dulcet.AccountRemovalJournal
import com.legitimateapps.dulcet.AndroidAccountCredentialStore
import com.legitimateapps.dulcet.CredentialStoreException
import com.legitimateapps.dulcet.core.AndroidDownloadController
import com.legitimateapps.dulcet.core.AndroidDownloadTasks
import com.legitimateapps.dulcet.core.AndroidPlaybackController
import com.legitimateapps.dulcet.core.DownloadQuality
import com.legitimateapps.dulcet.core.PlaybackEndpointAccount
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * The process's download controller for the account saved now (spec §14.5). There is one per
 * process, because the core's relaunch reconciliation runs when it is created and must run once,
 * before any task is started or any file is written. It is created by whichever needs it first —
 * the launch sweep ([com.legitimateapps.dulcet.CoreAccountDataGateway.sweep]), a screen showing
 * downloads, the playback service or a WorkManager task run after the process died — and replaced
 * when the saved account changes or it was closed. An account being removed gets none.
 */
public object AndroidDownloads {
    // Opening a store can call back to the main-thread player. Its availability checks
    // must never wait for the factory while the factory waits for that callback.
    private val factory = Any()
    @Volatile private var current: AndroidDownloadController? = null
    @Volatile private var networkRegisteredFor: Context? = null
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val connectivity = networkRegisteredFor?.getSystemService(ConnectivityManager::class.java)
            val controller = current ?: return
            controller.setNetworkMetered(isActiveNetworkMetered(connectivity))
            controller.notifyNetworkChanged()
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val metered = !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            current?.setNetworkMetered(metered)
        }
    }

    internal fun notifyAllowMobileDataChanged(enabled: Boolean) {
        current?.setAllowMobileData(enabled)
    }

    internal fun notifyDownloadQualityChanged(quality: DownloadQuality) {
        current?.setDownloadQuality(quality)
    }

    private fun ensureNetworkMonitor(context: Context): Boolean {
        val application = context.applicationContext
        val connectivity = application.getSystemService(ConnectivityManager::class.java)
        if (networkRegisteredFor !== application && connectivity != null) {
            val registered = runCatching { connectivity.registerDefaultNetworkCallback(networkCallback) }.isSuccess
            if (registered) networkRegisteredFor = application
        }
        return isActiveNetworkMetered(connectivity)
    }

    internal fun isActiveNetworkMetered(connectivity: ConnectivityManager?): Boolean {
        if (connectivity == null) return false
        if (connectivity.isActiveNetworkMetered) return true
        val capabilities = connectivity.activeNetwork?.let(connectivity::getNetworkCapabilities) ?: return false
        return !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    /** Already-open account availability, without credentials, database work or controller creation. */
    public fun existingController(serverId: String): AndroidDownloadController? =
        current?.takeIf { it.providerInstanceId == serverId && !it.isClosed }

    /** The controller for the saved account, or null when none is saved or its record cannot be read. */
    @JvmStatic
    public fun controller(context: Context, expectedId: String? = null): AndroidDownloadController? =
        controller(context.applicationContext, AndroidAccountCredentialStore(context.applicationContext), expectedId)

    internal fun controller(context: Context, credentials: AccountCredentialStore, expectedId: String? = null): AndroidDownloadController? = synchronized(factory) {
        val id = try { credentials.activeAccountId() } catch (_: CredentialStoreException) { null }
            ?: return@synchronized null
        if (expectedId != null && id != expectedId) return@synchronized null
        val record = AndroidAccountCredentialStore.recordVersion(context, id)
        val account = try { credentials.load() } catch (_: CredentialStoreException) { null }
            ?: return@synchronized null
        if (account.id != id || !com.legitimateapps.dulcet.core.MediaBindingIdentity.isValidBinding(
                id, account.serverUrl, account.username)) return@synchronized null
        fun currentRecord() = credentials.activeAccountId() == id &&
            AndroidAccountCredentialStore.recordVersion(context, id) == record &&
            !com.legitimateapps.dulcet.core.AndroidAccountData.removalInProgress(id)
        if (!currentRecord() || id in AccountRemovalJournal(context).pending()) return@synchronized null
        val endpoint = PlaybackEndpointAccount(id, account.serverUrl, account.username, account.password, account.allowLocalHttp)
        AndroidPlaybackController.prepareForMediaBinding(endpoint, ::currentRecord)
        if (!currentRecord()) return@synchronized null
        current?.let { existing ->
            if (existing.providerInstanceId == id && existing.refreshAccount(endpoint))
                return@synchronized existing.takeIf { currentRecord() }
            if (!currentRecord()) return@synchronized null
            existing.close()
            current = null
        }
        // WorkManager initialises itself at process start through its startup provider; without it
        // (a host test that never initialised it) no task could be started or found.
        if (!WorkManager.isInitialized()) return@synchronized null
        val settings = DownloadSettings.get(context)
        val metered = ensureNetworkMonitor(context)
        AndroidDownloadController(
            context,
            endpoint,
            WorkManagerDownloadTasks(context, endpoint.providerInstanceId),
            initialAllowMobileData = settings.allowMobileData.value,
            initialNetworkMetered = metered,
            initialDownloadQuality = settings.quality.value,
            playbackPrepared = true,
        ).also { current = it }
    }

    /**
     * Stops every download task of [serverId] and closes its controller (spec §14.7 step 4), before
     * its files and rows are deleted. Returns once WorkManager has recorded the cancellation and a
     * transfer running in this process has stopped writing (bounded by [TASK_STOP_WAIT_MILLISECONDS]:
     * a transfer blocked in a read stops when the read returns or times out).
     */
    public suspend fun releaseForSignOut(context: Context, serverId: String) {
        val released = withContext(Dispatchers.IO) {
            synchronized(factory) {
                val closed = current?.takeIf { it.providerInstanceId == serverId }?.also { it.close(); current = null }
                if (current == null && networkRegisteredFor != null) {
                    val app = networkRegisteredFor
                    networkRegisteredFor = null
                    runCatching { app?.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(networkCallback) }
                }
                closed
            }
        }
        // WorkManager initialises itself at process start through its startup provider; only a host
        // test that never initialised it has no instance, and such a test enqueued nothing.
        if (WorkManager.isInitialized()) {
            withContext(Dispatchers.IO) {
                WorkManager.getInstance(context.applicationContext).cancelAllWorkByTag(accountTag(serverId)).result.get()
            }
        }
        released?.awaitTasksStopped(TASK_STOP_WAIT_MILLISECONDS)
    }

    /** Longer than the transfer's 15 s read timeout, so a blocked read ends before the wait does. */
    internal const val TASK_STOP_WAIT_MILLISECONDS: Long = 20_000

    /** The WorkManager task registry for [accountId]'s downloads (spec §14.5). */
    public fun tasksFor(context: Context, accountId: String): AndroidDownloadTasks =
        WorkManagerDownloadTasks(context.applicationContext, accountId)

    internal fun accountTag(serverId: String): String = "dulcet.download.account:$serverId"
    internal fun downloadTag(downloadId: String): String = "$DOWNLOAD_TAG_PREFIX$downloadId"
    internal const val DOWNLOAD_TAG_PREFIX: String = "dulcet.download.id:"
    internal const val KEY_DOWNLOAD_ID: String = "downloadId"
    internal const val KEY_ACCOUNT_ID: String = "accountId"
}

/**
 * The core's download tasks as WorkManager work (spec §14.5): one unique work per download id,
 * tagged with the account, run when a network is connected, and kept by WorkManager across process
 * death — a task the process was killed in is run again by WorkManager, and one it lost is found
 * missing by the core's relaunch reconciliation and restarted.
 */
internal class WorkManagerDownloadTasks(context: Context, private val accountId: String) : AndroidDownloadTasks {
    private val application = context.applicationContext
    private val work: WorkManager get() = WorkManager.getInstance(application)
    private val unmetered = Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build()
    private val connected = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    override suspend fun outstanding(): List<String> = withContext(Dispatchers.IO) {
        work.getWorkInfosByTag(AndroidDownloads.accountTag(accountId)).get()
            .filter { !it.state.isFinished }
            .flatMap { info -> info.tags.filter { it.startsWith(AndroidDownloads.DOWNLOAD_TAG_PREFIX) } }
            .map { it.removePrefix(AndroidDownloads.DOWNLOAD_TAG_PREFIX) }
            .distinct()
    }

    override fun start(downloadId: String) = start(downloadId, allowMetered = false)

    override fun start(downloadId: String, allowMetered: Boolean) {
        val request = OneTimeWorkRequestBuilder<DownloadWorker>()
            .setConstraints(if (allowMetered) connected else unmetered)
            .setInputData(Data.Builder()
                .putString(AndroidDownloads.KEY_DOWNLOAD_ID, downloadId)
                .putString(AndroidDownloads.KEY_ACCOUNT_ID, accountId)
                .build())
            .addTag(AndroidDownloads.accountTag(accountId))
            .addTag(AndroidDownloads.downloadTag(downloadId))
            .build()
        // Appended, not kept: a download started again from its own task's end (a retry whose
        // boundary has passed) must run after that task rather than be dropped because it is
        // still running.
        work.enqueueUniqueWork(downloadId, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    override fun cancel(downloadId: String) {
        work.cancelUniqueWork(downloadId)
    }

    override fun wakeAt(wallClockMilliseconds: Long) = wakeAt(wallClockMilliseconds, allowMetered = false)

    override fun wakeAt(wallClockMilliseconds: Long, allowMetered: Boolean) {
        val delay = (wallClockMilliseconds - System.currentTimeMillis()).coerceAtLeast(0)
        val request = OneTimeWorkRequestBuilder<DownloadWakeWorker>()
            .setConstraints(if (allowMetered) connected else unmetered)
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .setInputData(Data.Builder().putString(AndroidDownloads.KEY_ACCOUNT_ID, accountId).build())
            .addTag(AndroidDownloads.accountTag(accountId))
            .build()
        work.enqueueUniqueWork("dulcet.download.wake:$accountId", ExistingWorkPolicy.REPLACE, request)
    }

    override fun wakeOnUnmetered() {
        val request = OneTimeWorkRequestBuilder<DownloadWakeWorker>()
            .setConstraints(unmetered)
            .setInputData(Data.Builder().putString(AndroidDownloads.KEY_ACCOUNT_ID, accountId).build())
            .addTag(AndroidDownloads.accountTag(accountId))
            .build()
        work.enqueueUniqueWork("dulcet.download.wake.unmetered:$accountId", ExistingWorkPolicy.REPLACE, request)
    }
}

/** Runs one download task through the process's controller, then starts the next one. */
public class DownloadWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val downloadId = inputData.getString(AndroidDownloads.KEY_DOWNLOAD_ID) ?: return Result.success()
        val controller = AndroidDownloads.controller(applicationContext, inputData.getString(AndroidDownloads.KEY_ACCOUNT_ID) ?: return Result.success())
            // Another account's task, or none saved: nothing of it may run with these credentials.
            ?: return Result.success()
        controller.runTask(downloadId)
        controller.scheduleNext()
        // A failed transfer is recorded with the core, which owns its retry boundary; WorkManager's
        // own retry would bypass it.
        return Result.success()
    }
}

/** Woken at a download's retry boundary, to start whatever the core now allows. */
public class DownloadWakeWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        AndroidDownloads.controller(applicationContext, inputData.getString(AndroidDownloads.KEY_ACCOUNT_ID) ?: return Result.success())
            ?.scheduleNext()
        return Result.success()
    }
}
