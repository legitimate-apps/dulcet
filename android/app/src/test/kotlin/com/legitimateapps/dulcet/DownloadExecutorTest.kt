package com.legitimateapps.dulcet

import android.app.Application
import androidx.work.Configuration
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.legitimateapps.dulcet.core.AndroidDownloadController
import com.legitimateapps.dulcet.core.AndroidDownloadItem
import com.legitimateapps.dulcet.core.AndroidDownloadState
import com.legitimateapps.dulcet.core.AudioContainer
import com.legitimateapps.dulcet.downloads.AndroidDownloads
import com.legitimateapps.dulcet.search.conformance.HostCredentialCipher
import com.legitimateapps.dulcet.search.conformance.settleOnMain
import com.legitimateapps.dulcet.search.conformance.waitOnMain
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs
import org.robolectric.Shadows.shadowOf
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The production download executor (spec §14.5) over a test WorkManager: the saved account's
 * controller from the process registry, WorkManager tasks tagged with the account and the row's
 * download id, the worker that runs one, the relaunch mapping of WorkManager's outstanding tasks
 * back to rows, and the sign-out gateway cancelling the tasks and deleting the files (spec §14.7).
 * Only the server is a loopback socket and only the Keystore is a host stand-in.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [HostCredentialCipher::class],
    instrumentedPackages = ["com.legitimateapps.dulcet"])
class DownloadExecutorTest {
    private val context = RuntimeEnvironment.getApplication()
    private val server = AudioServer()
    private val root = File(context.noBackupFilesDir, "downloads")
    private lateinit var account: StoredAccount

    @Before fun setUp() {
        val connectivity = context.getSystemService(android.net.ConnectivityManager::class.java)
        val shadow = shadowOf(connectivity)
        @Suppress("DEPRECATION")
        shadow.setActiveNetworkInfo(org.robolectric.shadows.ShadowNetworkInfo.newInstance(
            android.net.NetworkInfo.DetailedState.CONNECTED, android.net.ConnectivityManager.TYPE_WIFI, 0, true, android.net.NetworkInfo.State.CONNECTED))
        val wifi = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
        shadowOf(wifi).addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(wifi).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        shadow.setNetworkCapabilities(connectivity.activeNetwork, wifi)
        WorkManagerTestInitHelper.initializeTestWorkManager(context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        account = AndroidAccountCredentialStore(context).save("Server", server.url, "user", "password", true)
        // The host has no file system statistics; the device reports ample free space.
        ShadowStatFs.registerStats(root, 1_000_000, 1_000_000, 1_000_000)
    }

    @After fun tearDown() {
        runBlocking { AndroidDownloads.releaseForSignOut(context, account.id) }
        AndroidAccountCredentialStore(context).delete()
        server.close()
        root.deleteRecursively()
        shadowOf(Looper.getMainLooper()).idle()
        context.deleteDatabase("dulcet.db")
    }

    @Test fun closingDuringReconciliationReleasesAWaitingWorker(): Unit = runBlocking {
        val tasks = object : com.legitimateapps.dulcet.core.AndroidDownloadTasks {
            override suspend fun outstanding(): List<String> = kotlinx.coroutines.awaitCancellation()
            override fun start(downloadId: String) {}
            override fun cancel(downloadId: String) {}
            override fun wakeAt(wallClockMilliseconds: Long) {}
        }
        val controller = AndroidDownloadController(context, com.legitimateapps.dulcet.core.PlaybackEndpointAccount(
            account.id, server.url, "user", "password", true), tasks)
        val worker = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { controller.runTask("waiting") }
        controller.close()
        assertTrue(controller.awaitTasksStopped(2_000))
        assertEquals(com.legitimateapps.dulcet.core.AndroidDownloadRunOutcome.NotRunnable, worker.await())
    }

    @Test fun delayedRemovalCannotReachTheSameSongOnAnotherAccount(): Unit = runBlocking {
        val first = account.id
        val song = AndroidDownloadItem(RAW_ID, AudioContainer.Wav, 1_000)
        assertNotNull(AndroidDownloads.controller(context, first)).download(listOf(song))
        account = AndroidAccountCredentialStore(context).saveAdditional(account.copy(username = "second"))
        val second = assertNotNull(AndroidDownloads.controller(context, account.id))
        second.download(listOf(song))
        AndroidDownloads.controller(context, first)?.remove(listOf(RAW_ID))
        assertTrue(RAW_ID in second.statuses.value)
        AndroidAccountCredentialStore(context).remove(first)
    }

    @Test fun aRequestedDownloadRunsAsAWorkManagerTaskAndIsPromoted(): Unit = runBlocking {
        val controller = assertNotNull(AndroidDownloads.controller(context))
        assertTrue(controller.awaitReconciled())
        controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, 1_000)))

        val task = awaitOneTask()
        assertEquals(WorkInfo.State.ENQUEUED, task.state, "the task waits for a network, as WorkManager holds it")
        assertEquals(0, server.requests.size, "nothing is transferred before WorkManager runs the task")
        WorkManagerTestInitHelper.getTestDriver(context)!!.setAllConstraintsMet(task.id)
        awaitDownloaded(controller)

        // The row is promoted inside the worker, which then schedules the next download before it
        // returns, so the task may still be RUNNING here (OBSERVED on a CI host). Wait for it to
        // finish, then require that it SUCCEEDED: a failed or cancelled task still fails this.
        assertEquals(WorkInfo.State.SUCCEEDED, awaitFinished(task.id))
        assertEquals(1, server.requests.size)
        assertEquals(1, server.identityRequests.size, "The worker authenticated the server before sending the stored track ID")
        val files = root.walkTopDown().filter { it.isFile }.toList()
        assertEquals(1, files.size, "exactly one promoted file: $files")
        assertContentEquals(AUDIO, files.single().readBytes())
        assertNotNull(controller.localPlan(RAW_ID))
    }

    @Test fun authenticatedSavedUsernameSpellingKeepsLegacyExplicitBytesAndLocalPlaybackPlan(): Unit = runBlocking {
        val controller = assertNotNull(AndroidDownloads.controller(context))
        assertTrue(controller.awaitReconciled())
        controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, 1_000)))
        val task = awaitOneTask()
        WorkManagerTestInitHelper.getTestDriver(context)!!.setAllConstraintsMet(task.id)
        awaitDownloaded(controller)
        assertEquals(WorkInfo.State.SUCCEEDED, awaitFinished(task.id))
        val payload = root.walkTopDown().single { it.isFile }
        assertContentEquals(AUDIO, payload.readBytes())
        val old = account
        val credentials = AndroidAccountCredentialStore(context)
        val request = com.legitimateapps.dulcet.core.AccountConnectionRequest(old.serverUrl, old.username, old.password, old.allowLocalHttp)
        val outcome = connectAndSaveAccount(request, { authenticated ->
            assertEquals(old.username, authenticated.username, "The authenticated request must use the exact saved spelling")
            assertEquals(old.password, authenticated.password)
            com.legitimateapps.dulcet.core.AccountConnectionResult.Connected(com.legitimateapps.dulcet.core.ConnectedAccount(
                old.serverUrl, old.allowLocalHttp, "1.16.1", false, "fixture", "1",
                com.legitimateapps.dulcet.core.CapabilitySet(emptyMap(), com.legitimateapps.dulcet.core.UserPermissions(true, true, false, false, false), true),
                emptyList(), old.username.uppercase()))
        }, credentials)
        assertTrue(outcome is AccountConnectOutcome.Connected)
        val saved = assertNotNull(credentials.load())
        account = saved // Teardown follows the actual saved identity, including on a failed assertion.
        val reopened = assertNotNull(AndroidDownloads.controller(context))
        assertTrue(reopened.awaitReconciled())
        assertNotNull(reopened.localPlan(RAW_ID), "The authenticated canonical spelling must still resolve the legacy explicit payload")
        assertEquals(old.id, saved.id, "Authenticated spelling adoption keeps the provider instance")
        assertEquals(old.username.uppercase(), saved.username)
        assertTrue(payload.exists())
        assertContentEquals(AUDIO, payload.readBytes())
        assertEquals(1, server.requests.size, "Local replay must not require a second audio fetch")
    }

    @Test fun aRelaunchKeepsATaskWorkManagerStillHoldsAndRestartsOneItLost(): Unit = runBlocking {
        val first = assertNotNull(AndroidDownloads.controller(context))
        assertTrue(first.awaitReconciled())
        first.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))
        val held = awaitOneTask()
        // The process dies: its controller goes with it, and the next one is a new reconciliation.
        first.close()

        // WorkManager still holds the task, so the row is left to it and nothing starts a second.
        val relaunched = relaunch(first)
        assertEquals(AndroidDownloadState.Downloading, relaunched.statuses.value.getValue(RAW_ID).state)
        assertEquals(listOf(held.id), downloadTasks().filter { !it.state.isFinished }.map { it.id })
        relaunched.close()

        // WorkManager lost the task: the row is interrupted and given a new task, which completes it.
        WorkManager.getInstance(context).cancelWorkById(held.id).result.get()
        val again = relaunch(relaunched)
        val restarted = downloadTasks().filter { !it.state.isFinished }
        assertEquals(1, restarted.size, "the interrupted row is given a new task: ${downloadTasks().map { it.state }}")
        assertTrue(restarted.single().id != held.id)
        assertEquals(NetworkType.UNMETERED, restarted.single().constraints.requiredNetworkType,
            "Recovery preserves the production unmetered-network permission")
        // A replacement has fresh WorkManager constraints. Prior eligibility is not a grant
        // for a lost task, nor may repeated recovery scheduling run the HTTP executor itself.
        repeat(3) { again.scheduleNext() }
        assertEquals(WorkInfo.State.ENQUEUED, WorkManager.getInstance(context)
            .getWorkInfoById(restarted.single().id).get()!!.state)
        assertEquals(0, server.requests.size, "Recovery cannot send media while the OS constraint denies it")
        assertEquals(0, server.identityRequests.size, "Recovery cannot even authenticate a worker before its constraint opens")
        WorkManagerTestInitHelper.getTestDriver(context)!!.setAllConstraintsMet(restarted.single().id)
        awaitDownloaded(again)
    }

    @Test fun signingOutCancelsTheAccountsTasksAndDeletesItsDownloads(): Unit = runBlocking {
        val controller = assertNotNull(AndroidDownloads.controller(context))
        assertTrue(controller.awaitReconciled())
        controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))
        val first = awaitOneTask()
        WorkManagerTestInitHelper.getTestDriver(context)!!.setAllConstraintsMet(first.id)
        awaitDownloaded(controller)
        controller.download(listOf(AndroidDownloadItem("song:second", AudioContainer.Wav, null)))
        val pending = awaitOneTask { !it.state.isFinished }
        assertEquals(1, root.walkTopDown().count { it.isFile })

        // The removal waits for the process's library reader, whose completions use the main looper.
        val removal = CoroutineScope(Dispatchers.IO).async { CoreAccountDataGateway(context).removeAccountData(account.id) }
        waitOnMain("account removal to finish", timeoutMillis = 60_000) { removal.isCompleted }
        removal.await()

        assertEquals(WorkInfo.State.CANCELLED, WorkManager.getInstance(context).getWorkInfoById(pending.id).get()!!.state)
        assertEquals(0, root.walkTopDown().count { it.isFile }, "the account's downloaded files are deleted")
    }

    private fun relaunch(previous: AndroidDownloadController): AndroidDownloadController {
        val controller = assertNotNull(AndroidDownloads.controller(context))
        assertTrue(controller !== previous, "a relaunch must reconcile afresh")
        assertTrue(runBlocking { controller.awaitReconciled() })
        // Reconciliation publishes and schedules after it completes; wait for its publication.
        waitOnMain("relaunched controller to publish", timeoutMillis = 10_000, pollMillis = 20) {
            RAW_ID in controller.statuses.value
        }
        settleOnMain(200, pollMillis = 20)
        return controller
    }

    /**
     * The one download task matching [which], once it exists: the scheduling pass that starts a
     * task may be the controller's own launch pass, which runs beside the call that queued the row.
     */
    private fun awaitOneTask(which: (WorkInfo) -> Boolean = { true }): WorkInfo {
        var matching: List<WorkInfo> = emptyList()
        waitOnMain("download task to start", timeoutMillis = 10_000, pollMillis = 20) {
            matching = downloadTasks().filter(which)
            matching.isNotEmpty()
        }
        return matching.singleOrNull() ?: error("More than one download task: $matching")
    }

    private fun awaitFinished(id: java.util.UUID): WorkInfo.State {
        var state: WorkInfo.State? = null
        waitOnMain("download task $id to finish", timeoutMillis = 15_000, pollMillis = 20,
            detail = { "state=$state" }) {
            state = WorkManager.getInstance(context).getWorkInfoById(id).get()!!.state
            state!!.isFinished
        }
        return checkNotNull(state)
    }

    private fun downloadTasks(): List<WorkInfo> =
        WorkManager.getInstance(context).getWorkInfosByTag("dulcet.download.account:${account.id}").get()
            .filter { info -> info.tags.any { it.startsWith("dulcet.download.id:") } }

    private fun awaitDownloaded(controller: AndroidDownloadController) {
        waitOnMain("track to finish downloading", timeoutMillis = 15_000, pollMillis = 50,
            detail = { "statuses=${controller.statuses.value}" }) {
            controller.statuses.value[RAW_ID]?.state == AndroidDownloadState.Downloaded
        }
    }

    private class AudioServer : AutoCloseable {
        private val socket = ServerSocket().apply { bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0)) }
        val url = "http://127.0.0.1:${socket.localPort}"
        val requests = CopyOnWriteArrayList<String>()
        val identityRequests = CopyOnWriteArrayList<String>()
        /** The tracks' own reads (a download keeps its metadata, spec §16.13) and the download permission, counted apart from transfers. */
        val lookups = CopyOnWriteArrayList<String>()
        private val executor = Executors.newSingleThreadExecutor()
        init {
            executor.submit {
                while (!socket.isClosed) {
                    try {
                        socket.accept().use { client ->
                            val reader = client.getInputStream().bufferedReader(Charsets.US_ASCII)
                            val line = reader.readLine() ?: return@use
                            generateSequence { reader.readLine()?.takeIf { it.isNotEmpty() } }.toList()
                            val target = line.split(' ').getOrNull(1).orEmpty()
                            val lookup = target.startsWith("/rest/getSong")
                            val identity = target.startsWith("/rest/ping.view")
                            val permission = target.startsWith("/rest/getUser.view")
                            when { identity -> identityRequests += line; lookup || permission -> lookups += line; else -> requests += line }
                            val (type, body) = when {
                                identity -> {
                                    val query = android.net.Uri.parse(url + target)
                                    check(query.getQueryParameter("u") in setOf("user", "USER"))
                                    val salt = checkNotNull(query.getQueryParameter("s"))
                                    check(query.getQueryParameter("t") == com.legitimateapps.dulcet.core.AccountConnectionContract.saltedToken("password", salt))
                                    "application/json" to """{"subsonic-response":{"status":"ok","version":"1.16.1","type":"fixture","serverVersion":"1"}}""".toByteArray()
                                }
                                lookup -> "application/json" to song(line)
                                permission -> "application/json" to USER.toByteArray()
                                else -> "audio/wav" to AUDIO
                            }
                            val header = "HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            client.getOutputStream().apply { write(header.toByteArray()); write(body); flush() }
                        }
                    } catch (_: Exception) { }
                }
            }
        }
        override fun close() { socket.close(); executor.shutdown(); executor.awaitTermination(10, TimeUnit.SECONDS) }

        private fun song(line: String): ByteArray {
            val id = java.net.URLDecoder.decode(Regex("[?&]id=([^& ]+)").find(line)!!.groupValues[1], "UTF-8")
            return ("""{"subsonic-response":{"status":"ok","version":"1.16.1","song":{"id":"$id","title":"Title of $id",""" +
                """"duration":1,"suffix":"wav","contentType":"audio/wav"}}}""").toByteArray()
        }
    }

    private companion object {
        const val USER = """{"subsonic-response":{"status":"ok","version":"1.16.1","user":{"username":"user","downloadRole":true}}}"""
        const val RAW_ID = "song:opaque-download"
        val AUDIO: ByteArray = "RIFF".toByteArray() + byteArrayOf(0x24, 0x70, 0, 0) + "WAVEfmt ".toByteArray() +
            ByteArray(20_000) { (it % 251).toByte() }
    }
}
