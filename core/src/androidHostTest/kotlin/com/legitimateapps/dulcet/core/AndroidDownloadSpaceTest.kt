package com.legitimateapps.dulcet.core

import android.os.StatFs
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowStatFs
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Free-space budgeting on the real [AndroidDownloadController] (spec §14.6) using Robolectric's
 * [ShadowStatFs] and a loopback HTTP server.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidDownloadSpaceTest {
    private val context = RuntimeEnvironment.getApplication()
    private val root = AndroidAccountData.downloadRootFor(context)
    private val server = AudioServer()
    private val serverId = "provider:space-${UUID.randomUUID()}"
    private val account = PlaybackEndpointAccount(serverId, server.url, USER, PASSWORD, allowLocalHttp = true)
    private val controllers = mutableListOf<AndroidDownloadController>()

    @Before fun setUp() {
        ShadowStatFs.reset()
        root.deleteRecursively()
        context.deleteDatabase("dulcet.db")
    }

    @After fun tearDown() {
        controllers.asReversed().forEach { runCatching { it.close() } }
        ShadowStatFs.reset()
        server.close()
        root.deleteRecursively()
        context.deleteDatabase("dulcet.db")
    }

    @Test fun littleSpaceHoldsAutomaticSongLetsAskedForLoadAndResumesWhenRoomAppears() = runBlocking {
        // ~1.2 GiB free (4 KiB blocks): below the 2 GiB automatic floor, above 256 MiB + 512 MiB for asked-for songs.
        ShadowStatFs.registerStats(root, 1_000_000, 300_000, 300_000)
        seedAutomatic(listOf(AutomaticSpec("song:auto", AUDIO.size.toLong(), rank = 100L)))

        val tasks = RecordingTasks()
        val controller = openController(tasks)
        assertTrue(controller.awaitReconciled())
        controller.awaitBackgroundWorkForTest()

        assertTrue(tasks.started.isEmpty(), "automatic song must wait when free space is below 2 GiB")
        assertEquals(AndroidDownloadState.WaitingForSpace, controller.statuses.value["song:auto"]?.state)
        assertTrue(controller.lacksSpace.value)

        // An asked-for song uses the 256 MiB floor and loads right away.
        controller.download(listOf(AndroidDownloadItem("song:asked", AudioContainer.Wav, 1_000)))
        val askedTask = tasks.started.single()
        assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(askedTask))
        controller.scheduleNext()
        assertEquals(AndroidDownloadState.Downloaded, controller.statuses.value["song:asked"]?.state)
        assertEquals(AndroidDownloadState.WaitingForSpace, controller.statuses.value["song:auto"]?.state)
        assertTrue(controller.lacksSpace.value)
        assertEquals(1, tasks.started.size, "automatic song still waits while space is low")

        // Room appears (~4 GiB free): the next scheduling pass starts and completes the automatic song.
        ShadowStatFs.registerStats(root, 2_000_000, 1_000_000, 1_000_000)
        controller.scheduleNext()
        assertEquals(2, tasks.started.size)
        assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(tasks.started.last()))
        controller.scheduleNext()
        assertEquals(AndroidDownloadState.Downloaded, controller.statuses.value["song:auto"]?.state)
        assertFalse(controller.lacksSpace.value)
        assertContentEquals(AUDIO, File(assertNotNull(controller.localPlan("song:asked")).absolutePath).readBytes())
        assertContentEquals(AUDIO, File(assertNotNull(controller.localPlan("song:auto")).absolutePath).readBytes())
    }

    @Test
    @Config(shadows = [ThrowingStatFs::class])
    fun throwingStatFsFallsBackToFixedLimitForAutomaticDownloads() = runBlocking {
        seedAutomatic(listOf(
            AutomaticSpec("song:auto-fits", AUDIO.size.toLong(), rank = 200L),
            AutomaticSpec("song:auto-over-cap", AndroidDownloadController.DISK_BUDGET_CEILING_BYTES, rank = 100L),
        ))

        val tasks = RecordingTasks()
        val controller = openController(tasks)
        assertTrue(controller.awaitReconciled())
        controller.awaitBackgroundWorkForTest()

        // Throwing StatFs does not read as zero free space: the song under 10 GiB downloads.
        val firstTask = tasks.started.single()
        assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(firstTask))
        controller.scheduleNext()
        assertEquals(AndroidDownloadState.Downloaded, controller.statuses.value["song:auto-fits"]?.state)

        // Past the 10 GiB fallback, the remaining automatic song does not start and shows as not downloaded.
        assertEquals(1, tasks.started.size, "automatic song past 10 GiB must not start")
        assertNull(controller.statuses.value["song:auto-over-cap"], "past 10 GiB an automatic song shows as not downloaded")
        assertFalse(controller.lacksSpace.value)
        assertTrue(controller.reachedAccountLimit.value)

        // Asking for it explicitly bypasses the fixed 10 GiB automatic limit.
        controller.download(listOf(AndroidDownloadItem("song:auto-over-cap", AudioContainer.Wav, 1_000)))
        assertEquals(2, tasks.started.size)
        assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(tasks.started.last()))
        assertEquals(AndroidDownloadState.Downloaded, controller.statuses.value["song:auto-over-cap"]?.state)
    }

    private fun openController(tasks: RecordingTasks): AndroidDownloadController =
        AndroidDownloadController(context, account, tasks).also { controllers += it }

    private data class AutomaticSpec(val rawId: String, val sizeBytes: Long, val rank: Long)

    private fun seedAutomatic(specs: List<AutomaticSpec>) {
        val store = DulcetDriverFactory(context).openDulcetDatabase()
        try {
            val engine = DownloadPolicyEngine(store.database, DownloadFileStore(root.path, okio.FileSystem.SYSTEM))
            engine.bindMedia(DownloadMediaBinding(account.providerInstanceId, account.normalizedBaseUrl, account.username))
            engine.reconcile(emptyList(), mapOf(account.providerInstanceId to 1L))
            val policy = OfflineLibraryPolicy(store.database, engine)
            policy.setAutomaticDownloadsEnabled(account.providerInstanceId, true)
            policy.reconcileAutomaticDownloads(
                account.providerInstanceId,
                specs.map { spec ->
                    AutomaticDownloadMember(
                        DownloadRequest(
                            identity = DownloadIdentity(account.providerInstanceId, spec.rawId, DownloadIdentity.ORIGINAL_PROFILE),
                            expectedContainer = AudioContainer.Wav,
                            declaredContentLength = null,
                            serverSnapshot = DownloadServerSnapshot(1_000, spec.sizeBytes),
                            credentialGeneration = AndroidDownloadController.CREDENTIAL_GENERATION,
                            wallClockMilliseconds = spec.rank,
                        ),
                        addedAtWallClock = spec.rank,
                    )
                },
            )
        } finally {
            store.close()
        }
    }

    private class RecordingTasks : AndroidDownloadTasks {
        val started = CopyOnWriteArrayList<String>()
        override suspend fun outstanding(): List<String> = emptyList()
        override fun start(downloadId: String) { started += downloadId }
        override fun cancel(downloadId: String) {}
        override fun wakeAt(wallClockMilliseconds: Long) {}
    }

    @Implements(StatFs::class)
    class ThrowingStatFs {
        @Implementation
        fun __constructor__(path: String) {
            throw IllegalArgumentException("StatFs unavailable for $path")
        }
    }

    private class AudioServer : AutoCloseable {
        private val socket = ServerSocket().apply { bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0)) }
        val url = "http://127.0.0.1:${socket.localPort}"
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
                            val (type, body) = when {
                                target.startsWith("/rest/ping.view") ->
                                    "application/json" to """{"subsonic-response":{"status":"ok","version":"1.16.1","type":"fixture","serverVersion":"1"}}""".toByteArray()
                                target.startsWith("/rest/getSong") -> {
                                    val id = java.net.URLDecoder.decode(Regex("[?&]id=([^& ]+)").find(line)!!.groupValues[1], "UTF-8")
                                    "application/json" to """{"subsonic-response":{"status":"ok","version":"1.16.1","song":{"id":"$id","title":"Title $id","duration":1,"suffix":"wav","contentType":"audio/wav"}}}""".toByteArray()
                                }
                                else -> "audio/wav" to AUDIO
                            }
                            val header = "HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                            client.getOutputStream().apply { write(header.toByteArray()); write(body); flush() }
                        }
                    } catch (_: Exception) { }
                }
            }
        }

        override fun close() {
            socket.close()
            executor.shutdown()
            executor.awaitTermination(10, TimeUnit.SECONDS)
        }
    }

    private companion object {
        const val USER = "user"
        const val PASSWORD = "password"
        val AUDIO: ByteArray = "RIFF".toByteArray() + byteArrayOf(0x24, 0x70, 0, 0) + "WAVEfmt ".toByteArray() +
            ByteArray(20_000) { (it % 251).toByte() }
    }
}
