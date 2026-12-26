package com.legitimateapps.dulcet.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Reliability tests for Android downloads against the real [AndroidDownloadController],
 * SQLDelight database, filesystem and a loopback HTTP server.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidDownloadReliabilityTest {
    private val context = RuntimeEnvironment.getApplication()
    private val directory: File = Files.createTempDirectory("dulcet-android-download-reliability").toFile()
    private val root = File(directory, "downloads")
    private val databaseName = "download-reliability-${UUID.randomUUID()}.db"
    private val opened = mutableListOf<AutoCloseable>()

    @After fun tearDown() {
        opened.asReversed().forEach { runCatching { it.close() } }
        context.deleteDatabase(databaseName)
        directory.deleteRecursively()
    }

    @Test fun waitingSongStartsOnDownloadNowAndMidTransferWifiDropResumesWithoutRestarting() = runBlocking<Unit> {
        val pausedMidTransfer = CountDownLatch(1)
        val allowServerToContinue = CountDownLatch(1)
        val firstChunk = java.util.concurrent.atomic.AtomicBoolean(true)
        WireServer { request ->
            val range = request.headers["range"]
            if (request.query["id"]?.single() == "song:wifi-pause" && range == null && firstChunk.getAndSet(false)) {
                WireReply(200, WAV_AUDIO, pauseAfter = STOP_AT, pause = {
                    pausedMidTransfer.countDown()
                    allowServerToContinue.await(10, TimeUnit.SECONDS)
                })
            } else if (range != null) {
                val start = range.removePrefix("bytes=").removeSuffix("-").toInt()
                WireReply(206, WAV_AUDIO.copyOfRange(start, WAV_AUDIO.size),
                    headers = mapOf("Content-Range" to "bytes $start-${WAV_AUDIO.size - 1}/${WAV_AUDIO.size}"))
            } else {
                WireReply(200, WAV_AUDIO)
            }
        }.use { server ->
            val tasks = RecordingTasks()
            val controller = controller(server, tasks, initialAllowMobileData = false, initialNetworkMetered = false)
            assertTrue(controller.awaitReconciled())

            // Start on Wi-Fi so the song holds the single Downloading slot with a Wi-Fi-only task,
            // then switch to mobile data before its worker runs.
            val waitingItem = AndroidDownloadItem("song:waiting", AudioContainer.Wav, 1_000)
            controller.download(listOf(waitingItem))
            val wifiOnlyTask = tasks.started.single()
            assertFalse(wifiOnlyTask.second, "normal download must require unmetered network")
            controller.setNetworkMetered(true)
            controller.awaitBackgroundWorkForTest()
            assertEquals(AndroidDownloadState.WaitingForWiFi, controller.statuses.value["song:waiting"]?.state)

            // Tapping Download now on the waiting song itself must replace its Wi-Fi-only task
            // with a metered-permitted task and complete immediately.
            controller.downloadNow(listOf(waitingItem))
            assertTrue(wifiOnlyTask.first in tasks.cancelled, "Download now must replace the waiting song's Wi-Fi-only task")
            val meteredTask = tasks.started.last()
            assertTrue(meteredTask.second, "Download now must permit metered network")
            assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(meteredTask.first))
            assertEquals(AndroidDownloadState.Downloaded, controller.statuses.value["song:waiting"]?.state)

            // Return to Wi-Fi, begin a transfer, then switch to mobile data mid-body.
            controller.setNetworkMetered(false)
            controller.awaitBackgroundWorkForTest()
            // A half-loaded streamed song kept in cache must not block downloads from starting.
            val streamReq = PlaybackResolveRequest(
                PlaybackSessionId("s"), AttemptId("a"), ProviderItemId(SERVER_ID, "song:streaming"),
                AudioContainer.Wav, false,
                PlaybackDeviceProfile("Dulcet", "Android", 1_411_200, 320_000,
                    listOf(DirectPlayAudioProfile(listOf(AudioContainer.Wav), listOf("pcm"), maxAudioChannels = 2)),
                    listOf(TranscodingAudioProfile(AudioContainer.Mp3, "mp3", maxAudioChannels = 2))),
                LegacyPlaybackPreference(null, null),
            )
            val streamPlan = RemotePlaybackWirePlan(
                streamReq.playbackSessionId, streamReq.attemptId, streamReq.itemId,
                PlaybackDeliveryPath.Legacy, PlaybackDeliveryProtocol.HttpProgressive, AudioContainer.Wav,
                PlaybackWireTranscodeDecision.DirectPlay, endpoint = "stream",
                parameters = mapOf("id" to "song:streaming"), resolutionRequest = streamReq,
            )
            val streamWrite = assertNotNull(controller.beginStreamCacheWrite(streamPlan, 200, "audio/wav", WAV_AUDIO.size.toLong(), 0))
            streamWrite.append(WAV_AUDIO, 0, STOP_AT)
            controller.download(listOf(AndroidDownloadItem("song:wifi-pause", AudioContainer.Wav, 1_000)))
            val wifiTask = tasks.started.last()
            assertFalse(wifiTask.second)
            assertTrue(wifiTask.first != meteredTask.first, "paused half-loaded stream must not block download from starting")
            streamWrite.abort()
            val partial = File(controller.temporaryPathForTest(wifiTask.first))
            val running = async(Dispatchers.IO) { controller.runTask(wifiTask.first) }
            assertTrue(pausedMidTransfer.await(10, TimeUnit.SECONDS))
            withTimeout(10_000) { while (partial.length() < STOP_AT) delay(5) }

            controller.setNetworkMetered(true)
            allowServerToContinue.countDown()
            assertEquals(AndroidDownloadRunOutcome.PausedForWiFi, running.await())
            controller.awaitBackgroundWorkForTest()
            assertEquals(AndroidDownloadState.WaitingForWiFi, controller.statuses.value["song:wifi-pause"]?.state)
            assertTrue(tasks.unmeteredWakes.get() > 0, "waiting transfer must schedule WakeUnmetered")
            val kept = partial.length()
            assertTrue(kept in STOP_AT until WAV_AUDIO.size.toLong(), "partial bytes must be kept: $kept")

            // Returning to Wi-Fi resumes from the kept offset with Range and never restarts from zero.
            controller.setNetworkMetered(false)
            controller.awaitBackgroundWorkForTest()
            val resumedTask = tasks.started.last()
            assertEquals(wifiTask.first, resumedTask.first)
            assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(resumedTask.first))
            val pauseRequests = server.requests.filter { it.query["id"]?.single() == "song:wifi-pause" }
            assertEquals(listOf(null, "bytes=$kept-"), pauseRequests.map { it.headers["range"] })
            assertContentEquals(WAV_AUDIO, File(assertNotNull(controller.localPlan("song:wifi-pause")).absolutePath).readBytes())
        }
    }

    @Test fun downloadNowKeepsTheWifiPrefixAndAutomaticRetention() = resumeAutomaticDownload(makeExplicit = false)

    @Test fun makingAnAutomaticDownloadExplicitKeepsItsWifiPrefixOnMobileData() = resumeAutomaticDownload(makeExplicit = true)

    @Test fun aSongNobodyAskedForStandsBackForThePlayingOneAndGoesOnFromItsBytes() = runBlocking<Unit> {
        val player = Any()
        // Longer than one read, so there is something left to go on with.
        val audio = WAV_AUDIO + ByteArray(400_000) { (it % 253).toByte() }
        val halfWay = CountDownLatch(1)
        val kept = java.util.concurrent.atomic.AtomicReference<File?>(null)
        WireServer { request ->
            val partial = kept.get()
            if (request.headers["range"] != null) {
                val from = request.headers.getValue("range").removePrefix("bytes=").removeSuffix("-").toInt()
                WireReply(206, audio.copyOfRange(from, audio.size),
                    headers = mapOf("Content-Range" to "bytes $from-${audio.size - 1}/${audio.size}"))
            } else WireReply(200, audio, pauseAfter = STOP_AT, pause = {
                // The song begins once the first bytes are kept, not merely sent.
                val giveUp = System.nanoTime() + 20_000_000_000
                while ((partial?.length() ?: 0L) < STOP_AT && System.nanoTime() < giveUp) Thread.sleep(5)
                AndroidSongLine.set(player, true); halfWay.await(20, TimeUnit.SECONDS)
            })
        }.use { server ->
            try {
                val tasks = RecordingTasks()
                val controller = controller(server, tasks)
                val item = AndroidDownloadItem("by-itself", AudioContainer.Wav, 1_000)
                controller.download(listOf(item))
                val store = openStore()
                try {
                    store.database.offlineLibraryQueries.upsertRetention(
                        SERVER_ID, item.rawId, DownloadIdentity.ORIGINAL_PROFILE, 0, 1, 0, NOW)
                } finally { store.close() }
                val id = tasks.started.single().first
                kept.set(File(controller.temporaryPathForTest(id)))
                val first = async(Dispatchers.IO) { controller.runTask(id) }
                withTimeout(20_000) { AndroidSongLine.isNeeded.first { it } }
                halfWay.countDown()
                assertEquals(AndroidDownloadRunOutcome.PausedForWiFi, withTimeout(20_000) { first.await() })
                assertTrue(assertNotNull(kept.get()).length() >= STOP_AT)
                controller.scheduleNext()
                assertEquals(1, tasks.started.size)

                AndroidSongLine.set(player, false)
                withTimeout(20_000) { while (tasks.started.size < 2) delay(10) }
                assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(id))
                assertNotNull(server.requests.last().headers["range"])
                assertContentEquals(audio, File(assertNotNull(controller.localPlan(item.rawId)).absolutePath).readBytes())
            } finally { halfWay.countDown(); AndroidSongLine.set(player, false) }
        }
    }

    private fun resumeAutomaticDownload(makeExplicit: Boolean) = runBlocking<Unit> {
        WireServer { request ->
            if (request.headers["range"] == "bytes=$STOP_AT-") {
                WireReply(206, WAV_AUDIO.copyOfRange(STOP_AT, WAV_AUDIO.size),
                    headers = mapOf("Content-Range" to "bytes $STOP_AT-${WAV_AUDIO.size - 1}/${WAV_AUDIO.size}"))
            } else WireReply(200, WAV_AUDIO)
        }.use { server ->
            val tasks = RecordingTasks()
            val controller = controller(server, tasks, initialNetworkMetered = true)
            val item = AndroidDownloadItem("partial", AudioContainer.Wav, 1_000)
            controller.download(listOf(item))
            val store = openStore()
            val id = try {
                val db = store.database
                val row = db.downloadsQueries.selectDownloadsForServer(SERVER_ID).executeAsOne()
                db.offlineLibraryQueries.upsertRetention(SERVER_ID, item.rawId, DownloadIdentity.ORIGINAL_PROFILE, 0, 1, 0, NOW)
                db.downloadsQueries.updateDownloadResumeData("android-range:1:${WAV_AUDIO.size}".encodeToByteArray(), NOW, row.download_id)
                row.download_id
            } finally { store.close() }
            val partial = File(controller.temporaryPathForTest(id))
            partial.parentFile?.mkdirs()
            partial.writeBytes(WAV_AUDIO.copyOf(STOP_AT))
            if (makeExplicit) controller.downloadNow(listOf(item)) else {
                controller.allowDownloadNow(listOf(item.rawId)) { false }
                assertTrue(tasks.started.isEmpty())
                controller.allowDownloadNow(listOf(item.rawId))
            }
            val check = openStore()
            try {
                val retention = check.database.offlineLibraryQueries.selectRetention(
                    SERVER_ID, item.rawId, DownloadIdentity.ORIGINAL_PROFILE).executeAsOne()
                assertEquals(if (makeExplicit) 1L else 0L, retention.explicit_download)
            } finally { check.close() }
            assertEquals(id to true, tasks.started.single())
            assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(id))
            assertEquals("bytes=$STOP_AT-", server.requests.single().headers["range"])
            assertContentEquals(WAV_AUDIO, File(assertNotNull(controller.localPlan(item.rawId)).absolutePath).readBytes())
        }
    }

    @Test fun missingOrDamagedFilesAreUnmarkedAndBroughtAgainWhileHealthyFileStays() = runBlocking<Unit> {
        WireServer { WireReply(200, WAV_AUDIO) }.use { server ->
            val tasks = RecordingTasks()
            val changed = CopyOnWriteArrayList<Set<String>>()
            val controller = controller(server, tasks, onChanged = { changed += it })
            assertTrue(controller.awaitReconciled())

            controller.download(listOf(
                AndroidDownloadItem("song:healthy", AudioContainer.Wav, 1_000),
                AndroidDownloadItem("song:gone", AudioContainer.Wav, 1_000),
                AndroidDownloadItem("song:truncated", AudioContainer.Wav, 1_000),
                AndroidDownloadItem("song:corrupt", AudioContainer.Wav, 1_000),
            ))
            repeat(4) {
                assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(tasks.started.last().first))
                controller.scheduleNext()
            }
            assertEquals(setOf("song:healthy", "song:gone", "song:truncated", "song:corrupt"), controller.downloadedRawIds())
            val healthyPath = assertNotNull(controller.localPlan("song:healthy")).absolutePath
            val healthyMtime = File(healthyPath).lastModified()

            val goneFile = File(assertNotNull(controller.localPlan("song:gone")).absolutePath)
            val truncatedFile = File(assertNotNull(controller.localPlan("song:truncated")).absolutePath)
            val corruptFile = File(assertNotNull(controller.localPlan("song:corrupt")).absolutePath)
            assertTrue(goneFile.delete())
            truncatedFile.writeBytes(WAV_AUDIO.copyOf(WAV_AUDIO.size / 2))
            corruptFile.writeBytes(ByteArray(WAV_AUDIO.size) { 0x55 })

            // Foreground check inspects existence and size only: catches gone and truncated, leaves healthy and same-size corrupt alone.
            val repaired = controller.verifyStoredFiles(force = true)
            assertEquals(setOf("song:gone", "song:truncated"), repaired)
            assertTrue(controller.isLocallyPlayable("song:healthy"))
            assertFalse(controller.isLocallyPlayable("song:gone"))
            assertFalse(controller.isLocallyPlayable("song:truncated"))
            assertTrue(changed.any { "song:gone" in it && "song:truncated" in it && "song:healthy" !in it })

            // Contents are checked when played: playing the same-size corrupt file unmarks and queues it again.
            assertNull(controller.localPlan("song:corrupt"))
            controller.awaitBackgroundWorkForTest()
            assertFalse(controller.isLocallyPlayable("song:corrupt"))

            // All three broken songs download again; the healthy file is never re-fetched or modified.
            repeat(3) {
                assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(tasks.started.last().first))
                controller.scheduleNext()
            }
            assertEquals(setOf("song:healthy", "song:gone", "song:truncated", "song:corrupt"), controller.downloadedRawIds())
            assertEquals(1, server.requests.count { it.query["id"]?.single() == "song:healthy" })
            assertEquals(healthyMtime, File(healthyPath).lastModified())
            assertContentEquals(WAV_AUDIO, File(assertNotNull(controller.localPlan("song:gone")).absolutePath).readBytes())
            assertContentEquals(WAV_AUDIO, File(assertNotNull(controller.localPlan("song:truncated")).absolutePath).readBytes())
            assertContentEquals(WAV_AUDIO, File(assertNotNull(controller.localPlan("song:corrupt")).absolutePath).readBytes())
        }
    }

    @Test fun taskStartedOnMeteredNetworkWithMobileDataOffSendsNoRequest() = runBlocking<Unit> {
        WireServer { WireReply(200, WAV_AUDIO) }.use { server ->
            val tasks = RecordingTasks()
            val controller = controller(server, tasks, initialAllowMobileData = false, initialNetworkMetered = false)
            assertTrue(controller.awaitReconciled())

            // Queued while unmetered (or by an older app version with CONNECTED constraint).
            controller.download(listOf(AndroidDownloadItem("song:legacy-task", AudioContainer.Wav, 1_000)))
            val taskId = tasks.started.single().first

            // Network turns metered before the task executes; WorkManager still delivers the old task.
            controller.setNetworkMetered(true)
            controller.awaitBackgroundWorkForTest()
            assertEquals(AndroidDownloadRunOutcome.PausedForWiFi, controller.runTask(taskId))
            assertEquals(AndroidDownloadState.WaitingForWiFi, controller.statuses.value["song:legacy-task"]?.state)
            assertTrue(server.requests.isEmpty(), "server must receive no stream request on metered network")
            assertTrue(server.lookups.isEmpty(), "server must receive no metadata request on metered network")
        }
    }

    @Test fun signingBackInResumesBothDownloadsAfterRejectionBeforeTheWorkerStarts() = runBlocking<Unit> {
        WireServer { WireReply(200, WAV_AUDIO) }.use { server ->
            val id = "server:rejected-${UUID.randomUUID()}"
            val tasks = RecordingTasks()
            val controller = controller(server, tasks, serverId = id)
            controller.download(listOf(
                AndroidDownloadItem("song:one", AudioContainer.Wav, 1_000),
                AndroidDownloadItem("song:two", AudioContainer.Wav, 1_000),
            ))
            AndroidServerIdentity.validate(id) { DomainError.Protocol.ServerIdentityChanged }
            assertEquals(AndroidDownloadRunOutcome.NotRunnable, controller.runTask(tasks.started.single().first))
            controller.scheduleNext()
            assertEquals(1, tasks.started.size)
            assertEquals(listOf(AndroidDownloadState.Queued, AndroidDownloadState.Queued),
                controller.statuses.value.values.map { it.state })

            AndroidServerIdentity.accept(context, id, ServerIdentityPolicy.identity("navidrome", "original"))
            withTimeout(5_000) { while (tasks.started.size < 2) delay(10) }
            assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(tasks.started.last().first))
            controller.scheduleNext()
            assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(tasks.started.last().first))
            assertEquals(setOf("song:one", "song:two"), controller.downloadedRawIds())
        }
    }

    @Test fun identityCheck503SixTimesHoldsQueueWithFiniteBackoffAndDownloadsBothOnceServerAnswers() = runBlocking<Unit> {
        val unavailable = java.util.concurrent.atomic.AtomicBoolean(true)
        WireServer(identityStatus = { if (unavailable.get()) 503 else 200 }) { WireReply(200, WAV_AUDIO) }.use { server ->
            val accountId = "server:away-${UUID.randomUUID()}"
            var now = NOW
            val tasks = RecordingTasks()
            val controller = controller(
                server, tasks,
                serverId = accountId,
                wall = { now },
                validateIdentityBeforeTransfer = true,
            )
            assertTrue(controller.awaitReconciled())

            controller.download(listOf(
                AndroidDownloadItem("song:one", AudioContainer.Wav, 1_000),
                AndroidDownloadItem("song:two", AudioContainer.Wav, 1_000),
            ))
            assertEquals(1, tasks.started.size)

            repeat(6) { attempt ->
                val startedBefore = tasks.started.size
                assertEquals(AndroidDownloadRunOutcome.WillRetry, controller.runTask(tasks.started.last().first))
                controller.scheduleNext()
                assertEquals(startedBefore, tasks.started.size, "attempt ${attempt + 1} must not start the second song on the same wake")
                val wake = assertNotNull(tasks.wakes.lastOrNull(), "attempt ${attempt + 1} must schedule a wake")
                assertTrue(wake > now && wake < Long.MAX_VALUE, "attempt ${attempt + 1} retry time must stay finite: $wake")
                now = wake
                controller.scheduleNext()
                assertEquals(startedBefore + 1, tasks.started.size, "wake ${attempt + 1} must start one try")
            }

            unavailable.set(false)
            assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(tasks.started.last().first))
            controller.scheduleNext()
            assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(tasks.started.last().first))
            assertEquals(setOf("song:one", "song:two"), controller.downloadedRawIds())
            assertContentEquals(WAV_AUDIO, File(assertNotNull(controller.localPlan("song:one")).absolutePath).readBytes())
            assertContentEquals(WAV_AUDIO, File(assertNotNull(controller.localPlan("song:two")).absolutePath).readBytes())
        }
    }

    private fun controller(
        server: WireServer,
        tasks: RecordingTasks,
        serverId: String = SERVER_ID,
        wall: () -> Long = { NOW },
        validateIdentityBeforeTransfer: Boolean = false,
        onChanged: (Set<String>) -> Unit = {},
        initialAllowMobileData: Boolean = false,
        initialNetworkMetered: Boolean = false,
        initialDownloadQuality: DownloadQuality = DownloadQuality.Original,
    ): AndroidDownloadController = AndroidDownloadController(
        account = PlaybackEndpointAccount(serverId, server.url, USER, PASSWORD, allowLocalHttp = true),
        openStore = { openStore() },
        downloadRoot = root,
        tasks = tasks,
        wall = wall,
        diskBudgetBytes = { 10L * 1024 * 1024 * 1024 },
        openTransfer = null,
        onDownloadedChanged = onChanged,
        validateIdentityBeforeTransfer = validateIdentityBeforeTransfer,
        initialAllowMobileData = initialAllowMobileData,
        initialNetworkMetered = initialNetworkMetered,
        initialDownloadQuality = initialDownloadQuality,
    ).also { opened += it }

    private fun openStore(): DulcetDatabaseStore =
        DulcetDatabaseStore.open(DulcetDriverFactory(context, databaseName).createDriver())

    private class RecordingTasks : AndroidDownloadTasks {
        val started = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val cancelled = CopyOnWriteArrayList<String>()
        val wakes = CopyOnWriteArrayList<Long>()
        val unmeteredWakes = java.util.concurrent.atomic.AtomicInteger(0)
        override suspend fun outstanding(): List<String> = emptyList()
        override fun start(downloadId: String) { started += downloadId to false }
        override fun start(downloadId: String, allowMetered: Boolean) { started += downloadId to allowMetered }
        override fun cancel(downloadId: String) { cancelled += downloadId }
        override fun wakeAt(wallClockMilliseconds: Long) { wakes += wallClockMilliseconds }
        override fun wakeAt(wallClockMilliseconds: Long, allowMetered: Boolean) { wakes += wallClockMilliseconds }
        override fun wakeOnUnmetered() { unmeteredWakes.incrementAndGet() }
    }

    private data class WireRequest(val target: String, val headers: Map<String, String>) {
        private val uri get() = URI(target)
        val path: String get() = uri.path
        val query: Map<String, List<String>> get() = uri.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }.map {
            val parts = it.split('=', limit = 2)
            java.net.URLDecoder.decode(parts[0], "UTF-8") to java.net.URLDecoder.decode(parts.getOrElse(1) { "" }, "UTF-8")
        }.groupBy({ it.first }, { it.second })
    }

    private class WireReply(
        val code: Int,
        val bytes: ByteArray,
        val contentType: String = "audio/wav",
        val headers: Map<String, String> = emptyMap(),
        val pauseAfter: Int? = null,
        val pause: () -> Unit = {},
    )

    private class WireServer(
        private val identityStatus: () -> Int = { 200 },
        private val stream: (WireRequest) -> WireReply,
    ) : AutoCloseable {
        private val socket = ServerSocket().apply { bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0)) }
        val url = "http://127.0.0.1:${socket.localPort}"
        val requests = CopyOnWriteArrayList<WireRequest>()
        val lookups = CopyOnWriteArrayList<WireRequest>()
        private val executor = Executors.newCachedThreadPool()

        init {
            executor.submit {
                while (!socket.isClosed) {
                    val client = try { socket.accept() } catch (_: Exception) { break }
                    executor.submit { serve(client) }
                }
            }
        }

        private fun serve(client: Socket) {
            client.use { socket ->
                val reader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                val line = reader.readLine() ?: return
                val headers = mutableMapOf<String, String>()
                while (true) {
                    val header = reader.readLine()?.takeIf { it.isNotEmpty() } ?: break
                    val colon = header.indexOf(':')
                    if (colon > 0) headers[header.substring(0, colon).trim().lowercase()] = header.substring(colon + 1).trim()
                }
                val request = WireRequest(line.split(' ').getOrNull(1).orEmpty(), headers)
                val reply = when {
                    request.path.startsWith("/rest/ping") -> {
                        val code = identityStatus()
                        if (code == 200) {
                            WireReply(200, """{"subsonic-response":{"status":"ok","version":"1.16.1","type":"navidrome","serverVersion":"1"}}""".toByteArray(), "application/json")
                        } else {
                            WireReply(code, byteArrayOf(), "text/plain")
                        }
                    }
                    request.path.startsWith("/rest/getSong") -> {
                        lookups += request
                        val id = request.query["id"]?.single().orEmpty()
                        WireReply(200, ("""{"subsonic-response":{"status":"ok","version":"1.16.1","song":{"id":"$id","title":"Title of $id","duration":1,"suffix":"wav","contentType":"audio/wav"}}}""").toByteArray(), "application/json")
                    }
                    else -> {
                        requests += request
                        stream(request)
                    }
                }
                val out = socket.getOutputStream()
                val headerText = buildString {
                    append("HTTP/1.1 ").append(reply.code).append(" OK\r\n")
                    append("Content-Type: ").append(reply.contentType).append("\r\n")
                    append("Content-Length: ").append(reply.bytes.size).append("\r\n")
                    reply.headers.forEach { (k, v) -> append(k).append(": ").append(v).append("\r\n") }
                    append("Connection: close\r\n\r\n")
                }
                out.write(headerText.toByteArray(Charsets.US_ASCII))
                val pauseAt = reply.pauseAfter
                if (pauseAt != null && pauseAt < reply.bytes.size) {
                    out.write(reply.bytes, 0, pauseAt)
                    out.flush()
                    reply.pause()
                    try {
                        out.write(reply.bytes, pauseAt, reply.bytes.size - pauseAt)
                        out.flush()
                    } catch (_: Exception) { }
                } else {
                    out.write(reply.bytes)
                    out.flush()
                }
            }
        }

        override fun close() {
            runCatching { socket.close() }
            executor.shutdownNow()
        }
    }

    private companion object {
        const val SERVER_ID = "server:reliability"
        const val USER = "user"
        const val PASSWORD = "password"
        const val NOW = 1_700_000_000_000L
        const val STOP_AT = 4_096
        val WAV_AUDIO: ByteArray = "RIFF".toByteArray() + byteArrayOf(0x24, 0x70, 0, 0) + "WAVEfmt ".toByteArray() +
            ByteArray(24_000) { (it % 251).toByte() }
    }
}
