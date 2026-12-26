package com.legitimateapps.dulcet.core

import android.net.Uri
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okio.FileSystem
import okio.ForwardingFileSystem
import okio.Path
import okio.Source
import org.junit.After
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.*

/**
 * The Android download executor over the core policy (spec §14.5), driven through its real HTTP
 * transfer against a loopback socket server, its real SQLDelight store in a file database and its
 * real file layout. Only the WorkManager registry is a recording stand-in: the tests run each task
 * exactly as a worker does, by calling [AndroidDownloadController.runTask] with its tag.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidDownloadControllerTest {
    private val directory: File = Files.createTempDirectory("dulcet-android-downloads").toFile()
    private val root = File(directory, "downloads")
    private val context = RuntimeEnvironment.getApplication()
    private val databaseName = "downloads-${java.util.UUID.randomUUID()}.db"
    private val opened = mutableListOf<AutoCloseable>()

    @After fun tearDown() {
        opened.asReversed().forEach { runCatching { it.close() } }
        context.deleteDatabase(databaseName)
        directory.deleteRecursively()
    }

    @Test fun cacheClearReportsSuccessOnlyAfterTheReconciledControllerFinishes() = runBlocking {
        WireServer { WireReply(200, AUDIO) }.use { server ->
            val controller = controller(server, RecordingTasks())
            assertTrue(controller.awaitReconciled())
            val completed: Any = controller.clearStreamCache()
            assertEquals(true, completed, "A completed cache clear has an explicit successful outcome")
            controller.close()
            val closedOutcome: Any = controller.clearStreamCache()
            assertEquals(false, closedOutcome, "A closed controller cannot claim a successful clear")
        }
    }

    @Test fun failedReconciliationCannotBeReportedAsSuccessfulCacheClear() = runBlocking {
        WireServer { WireReply(200, AUDIO) }.use { server ->
            val tasks = object : RecordingTasks() {
                override suspend fun outstanding(): List<String> = error("Storage registry unavailable")
            }
            val controller = controller(server, tasks)
            assertFalse(controller.awaitReconciled(), "Positive failure control: reconciliation failed")
            val skipped: Any = controller.clearStreamCache()
            assertEquals(false, skipped, "UI completion must not be emitted after a skipped clear")
        }
    }

    @Test fun aDispatchedSongWaitsWithoutLosingItsPlaceWhenDownloadsAreTurnedOff() = runBlocking {
        WireServer { WireReply(200, AUDIO) }.use { server ->
            val tasks = RecordingTasks()
            val controller = controller(server, tasks)
            controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))
            val id = tasks.started.single()
            AndroidDownloadController.downloadAccessChanged(controller.providerInstanceId, false)
            controller.runTask(id)
            controller.scheduleNext()
            assertEquals("queued", rows().single().state)
            assertEquals(listOf(id), tasks.started)
            AndroidDownloadController.downloadAccessChanged(controller.providerInstanceId, true)
            controller.awaitBackgroundWorkForTest()
            assertEquals(listOf(id, id), tasks.started)
            assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(id))
        }
    }

    @Test fun aRequestedDownloadIsTransferredValidatedAndAtomicallyPromotedUnderItsRowsName() = runBlocking {
        WireServer { WireReply(200, AUDIO) }.use { server ->
            val tasks = RecordingTasks()
            val changed = CopyOnWriteArrayList<Set<String>>()
            val controller = controller(server, tasks, onChanged = { changed += it })
            assertTrue(controller.awaitReconciled())

            controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, 1_000)))
            val task = tasks.started.single()
            // The row exists, and names the task, before any byte: the launch sweep keeps its files.
            val row = rows().single()
            assertEquals(task, row.download_id)
            assertEquals("downloading", row.state)
            assertTrue(files().isEmpty(), "no file may exist before the executor transfers it")
            assertEquals(listOf("track" to RAW_ID), pins())

            assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(task))

            val stored = files()
            assertEquals(listOf(File(root, row.file_relative_path)), stored, "exactly one promoted file, under the row's name")
            assertContentEquals(AUDIO, stored.single().readBytes())
            val status = controller.statuses.value.getValue(RAW_ID)
            assertEquals(AndroidDownloadState.Downloaded, status.state)
            assertEquals(AUDIO.size.toLong(), status.totalBytes)
            assertEquals(listOf(setOf(RAW_ID)), changed, "library screens are told the track now plays offline")
            assertNotNull(controller.localPlan(RAW_ID))
            val request = server.requests.single()
            assertEquals("/rest/stream.view", request.path)
            assertEquals(listOf(RAW_ID), request.query["id"])
            assertTrue(request.query.keys.containsAll(setOf("u", "t", "s")), "the transfer is the signed stream request")
            // With no format a server applies any transcoding configured for this player; `raw` is
            // the API's explicit "never transcode", so the stored file is the original.
            assertEquals(listOf("raw"), request.query["format"], "a download is the original file, never a transcode")
            assertFalse("maxBitRate" in request.query)
            assertNull(request.headers["range"], "a first transfer asks for the whole file")
            println("ANDROID DOWNLOAD HOST OBSERVED transfer=http promotion=atomic bytes=${AUDIO.size} temp-left=false")
        }
    }

    @Test fun enrolledPartialRestartsAtZeroInsteadOfAppendingAnEqualLengthDifferentRoute() = runBlocking {
        WireServer { request ->
            val range = request.headers["range"]
            if (range == null) WireReply(200, AUDIO)
            else WireReply(206, AUDIO.copyOfRange(STOP_AT, AUDIO.size),
                headers = mapOf("Content-Range" to "bytes $STOP_AT-${AUDIO.lastIndex}/${AUDIO.size}"))
        }.use { server ->
            val tasks = RecordingTasks(); val controller = controller(server, tasks)
            controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))
            val id = tasks.started.single()
            val partial = File(controller.temporaryPathForTest(id))
            partial.parentFile!!.mkdirs()
            partial.writeBytes(AUDIO.copyOfRange(0, STOP_AT).also { it[it.lastIndex] = (it.last() + 1).toByte() })
            withStore { it.database.downloadsQueries.updateDownloadResumeData(
                "android-range:1:${AUDIO.size}".encodeToByteArray(), NOW, id) }
            val anchor = OwnershipAnchor(SERVER_ID, server.url, USER, "fixture")
            // Fixed HTTP injection is a host-only seam; this test claims restart semantics, not TLS.
            ConnectionRouteRegistry.publish(anchor, RouteLease(server.url, "fixture", "fixture", 1, 1))
            try {
                assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(id))
                assertEquals(id, rows().single().download_id)
                assertNull(server.requests.single().headers["range"], "An enrolled retry never trusts the old route's length as a validator")
                assertContentEquals(AUDIO, File(root, rows().single().file_relative_path).readBytes())
            } finally { ConnectionRouteRegistry.forget(anchor.accountId) }
        }
    }

    @Test fun removedCapturedRouteCannotAppendOrPromoteAResponseReleasedAfterRemoval() = runBlocking {
        val reached = CountDownLatch(1); val release = CountDownLatch(1)
        WireServer { WireReply(200, AUDIO, pauseAfter = STOP_AT, pause = {
            reached.countDown(); check(release.await(10, TimeUnit.SECONDS))
        }) }.use { server ->
            val tasks = RecordingTasks(); val controller = controller(server, tasks)
            val anchor = OwnershipAnchor(SERVER_ID, server.url, USER, "fixture")
            ConnectionRouteRegistry.publish(anchor, RouteLease(server.url, "fixture", "fixture", 1, 1))
            try {
                controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))
                val id = tasks.started.single()
                val running = async(Dispatchers.IO) { controller.runTask(id) }
                assertTrue(withContext(Dispatchers.IO) { reached.await(10, TimeUnit.SECONDS) })
                ConnectionRouteRegistry.publish(anchor, null, 2)
                release.countDown()
                assertEquals(AndroidDownloadRunOutcome.WillRetry, running.await())
                assertNull(controller.localPlan(RAW_ID), "A revoked response cannot become an installed download")
                assertFalse(rows().single().state == "complete")
            } finally { release.countDown(); ConnectionRouteRegistry.forget(anchor.accountId) }
        }
    }

    @Test fun duplicateOsDeliveryOfOneDownloadCannotRunTwoWriters() = runBlocking {
        val ready = CountDownLatch(1); val release = CountDownLatch(1)
        WireServer(concurrentRequests = true) {
            WireReply(200, AUDIO, pauseAfter = STOP_AT, pause = {
                ready.countDown(); check(release.await(10, TimeUnit.SECONDS))
            })
        }.use { server ->
            val tasks = RecordingTasks(); val controller = controller(server, tasks)
            controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))
            val id = tasks.started.single()
            val first = async(Dispatchers.IO) { controller.runTask(id) }
            assertTrue(withContext(Dispatchers.IO) { ready.await(10, TimeUnit.SECONDS) })
            val second = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { controller.runTask(id) }
            try {
                assertEquals(1, server.requests.size)
            } finally { release.countDown() }
            assertEquals(AndroidDownloadRunOutcome.Downloaded, first.await())
            assertEquals(AndroidDownloadRunOutcome.NotRunnable, second.await())
            assertEquals(1, server.requests.size)
            assertContentEquals(AUDIO, File(root, rows().single().file_relative_path).readBytes())
        }
    }

    /** A WavPack file on the device would be silent, and nothing on screen says so before the song is played offline. */
    @Test fun aSongInAFormatNoPlayerKnowsIsKeptAsTheFlacTheServerMakesOfIt() = runBlocking {
        val flac = "fLaC".toByteArray() + ByteArray(8_188) { (it % 251).toByte() }
        WireServer(lookup = { request ->
            WireReply(200, """{"subsonic-response":{"status":"ok","version":"1.16.1","song":{"id":"${request.query["id"]?.single()}",
                "title":"$TITLE","duration":3,"suffix":"wv","contentType":"audio/x-wavpack"}}}""".toByteArray(), contentType = "application/json")
        }) { request ->
            if (request.path.startsWith("/rest/getOpenSubsonicExtensions")) WireReply(200,
                """{"subsonic-response":{"status":"ok","version":"1.16.1","openSubsonic":true,
                    "openSubsonicExtensions":[{"name":"dulcetMp3Ranges","versions":[1]}]}}""".toByteArray(), contentType = "application/json")
            else if (request.headers["range"] != null) WireReply(206, flac.copyOf(1), contentType = "audio/flac",
                headers = mapOf("Content-Range" to "bytes 0-0/${flac.size}"))
            else WireReply(200, flac, contentType = "audio/flac")
        }.use { server ->
            val tasks = RecordingTasks()
            val controller = controller(server, tasks)
            controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Other, 3_000)))
            assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(tasks.started.single()))

            val transfers = server.requests.filter { it.path == "/rest/stream.view" }
            assertEquals(listOf("bytes=0-0", null), transfers.map { it.headers["range"] }, "the server makes the whole song before it is fetched")
            assertTrue(transfers.all { it.query["format"] == listOf("flac") && "maxBitRate" !in it.query })
            assertContentEquals(flac, File(root, rows().single().file_relative_path).readBytes())
            assertTrue(rows().single().file_relative_path.endsWith(".flac"), rows().single().file_relative_path)
            assertEquals(AudioContainer.Flac, assertNotNull(controller.localPlan(RAW_ID)).container)
        }
    }

    /**
     * Spec §16.13: a downloaded track keeps its metadata. One asked for by its id alone — never read
     * by the library — is pinned as an identity when the row is written, has its metadata read with
     * `getSong` once, before its transfer, and names itself offline from the device alone.
     */
    @Test fun aTrackDownloadedByIdAloneHasItsMetadataReadOnceAndKeptForOffline() = runBlocking {
        WireServer { WireReply(200, AUDIO) }.use { server ->
            val tasks = RecordingTasks()
            val controller = controller(server, tasks)
            controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))
            val pinned = assertNotNull(track(RAW_ID), "the pin's track row is written with the row")
            assertEquals(1L, pinned.metadata_missing, "an identity alone until its metadata is read")
            assertEquals(listOf("track" to RAW_ID), pins())
            assertTrue(server.lookups.isEmpty(), "nothing is read before the task runs")

            assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(tasks.started.single()))

            assertEquals(listOf(listOf(RAW_ID)), server.lookups.map { it.query["id"] }, "getSong is asked once, for the track")
            assertTrue(server.lookups.single().query.keys.containsAll(setOf("u", "t", "s")), "the lookup is signed")
            assertEquals(1, server.requests.size, "and the file transferred once")
            val stored = assertNotNull(track(RAW_ID))
            assertEquals(0L, stored.metadata_missing)
            assertEquals(TITLE, stored.title)
            assertEquals(0L, stored.gone)
            assertEquals(listOf("track" to RAW_ID), pins(), "still pinned against eviction")

            // Offline: the network clients are closed and the server is gone.
            controller.closeNetworkAccess()
            server.close()
            assertEquals(AndroidTrack(SERVER_ID, RAW_ID, TITLE, "Canary Artist", "Canary Album", 3_000, "cover:opaque", "album:opaque", artistRawId = "artist:opaque"),
                controller.localTrack(RAW_ID))
            assertNull(controller.localTrack("song:never-downloaded"), "only a downloaded track is answered")
        }
    }

    /** A song downloaded before its cover was ever painted had none once the server went away. */
    @Test fun aFinishedDownloadKeepsItsCoverAndOnlyAFinishedOne() = runBlocking {
        WireServer { WireReply(200, AUDIO) }.use { server ->
            val tasks = RecordingTasks()
            val kept = mutableListOf<String>()
            val controller = controller(server, tasks, keepCover = { _, key -> kept += key })
            controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))
            assertTrue(kept.isEmpty(), "nothing is fetched before the task runs")
            assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(tasks.started.single()))
            assertEquals(listOf("cover:opaque"), kept, "the track's own key, once")
        }
        WireServer { WireReply(500, ByteArray(0)) }.use { server ->
            val tasks = RecordingTasks()
            val kept = mutableListOf<String>()
            val controller = controller(server, tasks, keepCover = { _, key -> kept += key })
            controller.download(listOf(AndroidDownloadItem("song:failing", AudioContainer.Wav, null)))
            assertTrue(controller.runTask(tasks.started.single()) != AndroidDownloadRunOutcome.Downloaded, "condition: this transfer must fail")
            assertTrue(kept.isEmpty(), "a failed transfer asks for no cover")
        }
    }

    @Test fun aCoverThatCannotBeFetchedIsNotTheDownload() = runBlocking {
        WireServer { WireReply(200, AUDIO) }.use { server ->
            val tasks = RecordingTasks()
            var asked = 0
            val controller = controller(server, tasks, keepCover = { _, _ -> asked++; throw IllegalStateException("no cover") })
            controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))
            assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(tasks.started.single()))
            assertEquals(1, asked, "condition: the failing fetch must have run")
            assertEquals(0L, assertNotNull(track(RAW_ID)).gone, "the download stands")
        }
    }

    /**
     * The control: a track the library already read costs no lookup, and a failed lookup is not the
     * download — the file still transfers and the track keeps its placeholder.
     */
    @Test fun aTrackTheLibraryReadIsNotLookedUpAndAFailedLookupStillDownloads() = runBlocking {
        val refuse = java.util.concurrent.atomic.AtomicBoolean(false)
        WireServer(lookup = { request -> if (refuse.get()) WireReply(500, byteArrayOf(), contentType = "text/plain")
            else songReply(request.query["id"].orEmpty().single()) }) { WireReply(200, AUDIO) }.use { server ->
            val read = "song:read-by-the-library"
            SeenCacheStore(inspect(), SeenCacheWallClock { NOW }).bind(CacheBinding(SERVER_ID, server.url, USER)).let { cache ->
                cache.writeEntities(CacheWriteStamp(cache.issue(), NOW, null), CacheEntitySource.ListPage,
                    CacheEntities(tracks = listOf(assertNotNull(parseLookupSong(String(songReply(read).bytes), read)))))
            }
            val tasks = RecordingTasks()
            val controller = controller(server, tasks)
            controller.download(listOf(AndroidDownloadItem(read, AudioContainer.Wav, null)))
            assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(tasks.started.single()))
            assertTrue(server.lookups.isEmpty(), "a track whose metadata is held is never read again")
            assertEquals(TITLE, controller.localTrack(read)?.title)

            refuse.set(true)
            controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))
            assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(tasks.started.last()))
            assertEquals(1, server.lookups.size, "the refused lookup was made")
            assertEquals(2, server.requests.size, "the transfer follows a failed lookup")
            assertEquals("complete", rows().single { it.raw_id == RAW_ID }.state)
            assertEquals(2, files().size, "both tracks' files exist")
            assertEquals(1L, assertNotNull(track(RAW_ID)).metadata_missing, "the failed lookup left the placeholder")
            assertNull(controller.localTrack(RAW_ID))
        }
    }

    @Test fun anErrorEnvelopeDeliveredWithHttp200IsRejectedAndNothingIsPromoted() = runBlocking {
        val envelope = """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":70,"message":"Song not found"}}}"""
        WireServer { WireReply(200, envelope.toByteArray(), contentType = "audio/wav") }.use { server ->
            val tasks = RecordingTasks()
            val controller = controller(server, tasks)
            controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))

            assertEquals(AndroidDownloadRunOutcome.WillRetry, controller.runTask(tasks.started.single()))

            assertEquals(1, server.requests.size, "the envelope must have been served, or nothing was tested")
            assertTrue(files().isEmpty(), "neither the envelope nor a destination may remain")
            assertEquals(AndroidDownloadState.Interrupted, controller.statuses.value.getValue(RAW_ID).state)
            assertNull(controller.localPlan(RAW_ID))
            assertTrue(rows().single().state == "interrupted")
        }
    }

    @Test fun aBodyShorterThanItsExactLengthIsNeverPromoted() = runBlocking {
        WireServer { WireReply(200, AUDIO, declaredLength = AUDIO.size + 512) }.use { server ->
            val tasks = RecordingTasks()
            val controller = controller(server, tasks)
            controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))

            assertEquals(AndroidDownloadRunOutcome.WillRetry, controller.runTask(tasks.started.single()))

            assertEquals(1, server.requests.size)
            assertTrue(files().isEmpty())
            assertNull(controller.localPlan(RAW_ID))
        }
    }

    @Test fun aTransferStoppedMidBodyResumesFromItsPartialFileWithARangeRequest() = runBlocking {
        val stopped = CountDownLatch(1)
        WireServer { request -> rangeAware(request, stopped) }.use { server ->
            val tasks = RecordingTasks()
            val controller = controller(server, tasks)
            controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))
            val task = tasks.started.single()
            val partial = stopMidBody(controller, task, stopped)

            // Stopped, as WorkManager stops work at its time limit: the row still names the running
            // task, which WorkManager runs again, and the bytes so far are kept.
            assertEquals("downloading", rows().single().state)
            val kept = partial.length()
            assertTrue(kept in STOP_AT until AUDIO.size.toLong(), "a strict prefix was kept: $kept of ${AUDIO.size}")

            assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(task))

            assertEquals(2, server.requests.size)
            val resumed = server.requests.last()
            assertEquals("bytes=$kept-", resumed.headers["range"], "the rerun asks only for the rest, never from zero")
            assertEquals(listOf("raw"), resumed.query["format"])
            val row = rows().single()
            assertEquals("complete", row.state)
            assertContentEquals(AUDIO, File(root, row.file_relative_path).readBytes(), "prefix and rest form the original")
            assertFalse(partial.exists())
        }
    }

    @Test fun aResumeAnsweredForADifferentFileRestartsFromZeroAndNeverStitches() = runBlocking {
        val stopped = CountDownLatch(1)
        val changed = AUDIO.copyOf().also { it[AUDIO.size - 1] = 7 } + ByteArray(333) { 5 }
        WireServer { request ->
            val range = request.headers["range"]
            when {
                range == null && stopped.count > 0 -> rangeAware(request, stopped)
                range == null -> WireReply(200, changed)
                // The server's file is no longer the one the prefix came from: its length moved.
                else -> {
                    val start = range.removePrefix("bytes=").removeSuffix("-").toInt()
                    WireReply(206, changed.copyOfRange(start, changed.size),
                        headers = mapOf("Content-Range" to "bytes $start-${changed.size - 1}/${changed.size}"))
                }
            }
        }.use { server ->
            val tasks = RecordingTasks()
            val controller = controller(server, tasks)
            controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))
            val task = tasks.started.single()
            val kept = stopMidBody(controller, task, stopped).length()

            assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(task))

            assertEquals(listOf(null, "bytes=$kept-", null), server.requests.map { it.headers["range"] },
                "the mismatched range is abandoned for a whole-file request")
            assertContentEquals(changed, File(root, rows().single().file_relative_path).readBytes(),
                "the stored file is wholly the new one, not the old prefix with the new tail")
        }
    }

    @Test fun anErrorThrownWhilePromotingIsRecordedAsAFailureWithARetryBoundary() = runBlocking {
        WireServer { WireReply(200, AUDIO) }.use { server ->
            val tasks = RecordingTasks()
            val faulting = object : ForwardingFileSystem(FileSystem.SYSTEM) {
                override fun source(file: Path): Source {
                    if (file.name.endsWith(".partial")) throw OutOfMemoryError("fixture: promotion ran out of memory")
                    return super.source(file)
                }
            }
            val controller = controller(server, tasks, fileSystem = faulting)
            controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))

            assertEquals(AndroidDownloadRunOutcome.WillRetry, controller.runTask(tasks.started.single()))

            assertEquals(1, server.requests.size, "the transfer ran, so the fault struck at promotion")
            val row = rows().single()
            assertEquals("interrupted", row.state, "an Error may not leave the row downloading with no task")
            val boundary = assertNotNull(controller.statuses.value.getValue(RAW_ID).retryNotBeforeWallClock)
            assertTrue(boundary > NOW && boundary != Long.MAX_VALUE, "the policy's backoff applies")
            assertTrue(files().isEmpty(), "a body that faulted in validation is not kept")
            controller.scheduleNext()
            assertEquals(listOf(boundary), tasks.wakes, "the queue moves on at the boundary")
        }
    }

    @Test fun aClosedControllersRunningTransferStopsAndIsAwaited() = runBlocking {
        val readEntered = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        WireServer { WireReply(200, AUDIO) }.use { server ->
            val tasks = RecordingTasks()
            val account = PlaybackEndpointAccount(SERVER_ID, server.url, USER, PASSWORD, true)
            val authorizer = AuthenticatedEndpointClient(
                AuthenticatedEndpointCredentials(server.url, USER, PASSWORD, true), "download-held-read-test")
            opened += AutoCloseable { authorizer.close() }
            val controller = controller(server, tasks, openTransfer = { plan ->
                val resource = AndroidHttpPlaybackResource(account, plan, authorizer)
                AndroidPlaybackResource { position, length ->
                    val response = resource.open(position, length)
                    val heldInput = object : FilterInputStream(response.input) {
                        private var delivered = 0
                        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                            if (delivered >= STOP_AT) {
                                readEntered.countDown()
                                check(releaseRead.await(10, TimeUnit.SECONDS)) { "the test never released the client read" }
                            }
                            val requested = if (delivered < STOP_AT) minOf(length, STOP_AT - delivered) else length
                            val count = super.read(bytes, offset, requested)
                            if (count > 0) delivered += count
                            return count
                        }
                    }
                    AndroidPlaybackResponse(response.status, response.headers, heldInput,
                        response.authorizeRead, response.close)
                }
            })
            controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))
            val task = tasks.started.single()
            val partial = File(controller.temporaryPathForTest(task))
            val run = CoroutineScope(Dispatchers.IO).async { controller.runTask(task) }
            try {
                // Bytes on disk do not prove the next client read has begun: close can win
                // between reads. Hold that actual read boundary before testing the waiter.
                assertTrue(withContext(Dispatchers.IO) { readEntered.await(10, TimeUnit.SECONDS) })
                assertEquals(STOP_AT.toLong(), partial.length())
                controller.close()
                val waiter = CoroutineScope(Dispatchers.IO).async { controller.awaitTasksStopped(10_000) }
                delay(200)
                assertFalse(waiter.isCompleted, "a transfer still inside its read is still running, and is waited for")
                releaseRead.countDown()

                assertTrue(waiter.await(), "the transfer stopped within the wait")
                assertFailsWith<CancellationException> { run.await() }
                val kept = partial.length()
                delay(400)
                assertEquals(kept, partial.length(), "nothing is written after the wait returns")
                assertTrue(kept < AUDIO.size, "the closed controller stopped before the whole body")
            } finally {
                releaseRead.countDown()
            }
        }
    }

    @Test fun aMeteredDownloadWaitsAcrossRelaunchForTheSizeInItsHeaders() = runBlocking {
        val total = 1024 * 1024 * 1024
        var free = 900L * 1024 * 1024
        WireServer { WireReply(200, AUDIO, declaredLength = total) }.use { server ->
            val tasks = RecordingTasks()
            fun open() = controller(server, tasks, metered = true, available = { free })
            val before = open()
            before.downloadNow(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))
            val id = tasks.started.single()
            assertEquals(AndroidDownloadRunOutcome.WaitingForSpace, before.runTask(id))
            assertFalse(File(before.temporaryPathForTest(id)).exists())
            before.close()

            val after = open()
            after.awaitBackgroundWorkForTest()
            assertEquals(AndroidDownloadState.WaitingForSpace, after.statuses.value.getValue(RAW_ID).state)
            assertEquals(listOf(id), tasks.started)
            free = AndroidDownloadController.DISK_FREE_FLOOR_BYTES + total
            after.scheduleNext()
            assertEquals(listOf(id, id), tasks.started)
        }
    }

    /**
     * Spec §14.5: a transport failure keeps the partial file for the retry, and a relaunch — the
     * worker reported its run finished, so WorkManager no longer holds a task for it — keeps it too,
     * and the retry asks for the rest with a Range request rather than the whole file again.
     */
    @Test fun aPartialFileKeptAfterATransportFailureSurvivesARelaunchAndResumesWithARangeRequest() = runBlocking {
        val partialPath = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val first = java.util.concurrent.atomic.AtomicBoolean(true)
        WireServer { request ->
            if (request.headers["range"] == null && first.getAndSet(false)) {
                // The first transfer: STOP_AT bytes, held until they are on disk, then the connection drops.
                WireReply(200, AUDIO, pauseAfter = STOP_AT, resetAfterPause = true, pause = {
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                    while ((partialPath.get()?.let(::File)?.length() ?: 0L) < STOP_AT) {
                        check(System.nanoTime() < deadline) { "the executor never wrote the first bytes" }
                        Thread.sleep(5)
                    }
                })
            } else rangeAware(request, CountDownLatch(0))
        }.use { server ->
            var now = NOW
            val tasks = RecordingTasks()
            val before = controller(server, tasks, wall = { now })
            before.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))
            val task = tasks.started.single()
            val partial = File(before.temporaryPathForTest(task)).also { partialPath.set(it.path) }

            assertEquals(AndroidDownloadRunOutcome.WillRetry, before.runTask(task))
            assertEquals(STOP_AT.toLong(), partial.length(), "the transport failure kept the bytes so far")
            assertEquals("interrupted", rows().single().state)
            val boundary = assertNotNull(before.statuses.value.getValue(RAW_ID).retryNotBeforeWallClock)
            before.close()

            // Relaunched after the boundary, with no task outstanding: WorkManager finished the run.
            now = boundary
            val none = RecordingTasks(outstanding = emptyList())
            val relaunched = controller(server, none, wall = { now })
            assertTrue(relaunched.awaitReconciled())
            assertEquals(STOP_AT.toLong(), partial.length(), "relaunch reconciliation keeps the resumable partial file")
            withTimeout(10_000) { while (none.started.isEmpty()) delay(20) }
            assertEquals(listOf(task), none.started, "the interrupted row is started again at launch")

            assertEquals(AndroidDownloadRunOutcome.Downloaded, relaunched.runTask(task))

            assertEquals(listOf(null, "bytes=$STOP_AT-"), server.requests.map { it.headers["range"] },
                "the retry after the relaunch asks only for the rest, never from zero")
            val row = rows().single()
            assertEquals("complete", row.state)
            assertContentEquals(AUDIO, File(root, row.file_relative_path).readBytes(), "prefix and rest form the original")
            assertFalse(partial.exists())
        }
    }

    /**
     * The lookup is best effort (spec §16.13): a download needs only `stream`. A song with a blank
     * title keeps its duration for untitled playback; empty `coverArt` and `albumId` stay absent.
     * Each file downloads, once, either way.
     */
    @Test fun aBlankTitleLookupKeepsMetadataForUntitledOfflinePlayback() = runBlocking {
        val blank = "song:untagged"
        val sparse = "song:sparse-fields"
        WireServer(lookup = { request ->
            val id = request.query["id"].orEmpty().single()
            val song = if (id == blank) """{"id":"$id","title":"","duration":3,"suffix":"wav"}"""
                else """{"id":"$id","title":"$TITLE","album":"","albumId":"","coverArt":"","artist":"Canary Artist","duration":3,"suffix":"wav"}"""
            WireReply(200, """{"subsonic-response":{"status":"ok","version":"1.16.1","song":$song}}""".toByteArray(),
                contentType = "application/json")
        }) { WireReply(200, AUDIO) }.use { server ->
            val tasks = RecordingTasks()
            val controller = controller(server, tasks)
            controller.download(listOf(AndroidDownloadItem(blank, AudioContainer.Wav, null)))
            assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(tasks.started.single()))
            controller.download(listOf(AndroidDownloadItem(sparse, AudioContainer.Wav, null)))
            assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(tasks.started.last()))

            assertEquals(2, server.lookups.size, "each track's metadata was asked for once")
            assertEquals(2, server.requests.size, "and each file transferred once")
            assertEquals(listOf("complete", "complete"), rows().map { it.state })
            assertEquals(0L, assertNotNull(track(blank)).metadata_missing, "a blank title is known metadata")
            assertEquals(AndroidTrack(SERVER_ID, blank, "", null, null, 3_000, null), controller.localTrack(blank))
            val kept = assertNotNull(controller.localTrack(sparse))
            assertEquals(AndroidTrack(SERVER_ID, sparse, TITLE, "Canary Artist", null, 3_000, null), kept,
                "empty optional fields are absent, and the rest is kept")
        }
    }

    /**
     * A refused lookup never touches a kept partial file. The first run's lookup omits its song identity, so
     * the track keeps its placeholder, as a partial started before downloads read metadata does; its
     * transfer is cut off and keeps resume data. The relaunched run's lookup is refused with a 503 or
     * a 429, and the partial is still there for the run's `Range` request, which completes it.
     */
    @Test fun aLookupRefusedWith503LeavesTheKeptPartialFileToResume() = refusedLookupResumes(WireReply(503, byteArrayOf(), contentType = "text/plain"))

    @Test fun aLookupRefusedWith429LeavesTheKeptPartialFileToResume() =
        refusedLookupResumes(WireReply(429, byteArrayOf(), contentType = "text/plain", retryAfter = "30"))

    private fun refusedLookupResumes(refusal: WireReply) = runBlocking {
        val partialPath = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val first = java.util.concurrent.atomic.AtomicBoolean(true)
        val lookups = java.util.concurrent.atomic.AtomicInteger(0)
        WireServer(lookup = {
            if (lookups.getAndIncrement() == 0) WireReply(200,
                """{"subsonic-response":{"status":"ok","version":"1.16.1","song":{"title":" "}}}""".toByteArray(),
                contentType = "application/json")
            else refusal
        }) { request ->
            if (request.headers["range"] == null && first.getAndSet(false)) {
                WireReply(200, AUDIO, pauseAfter = STOP_AT, resetAfterPause = true, pause = {
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                    while ((partialPath.get()?.let(::File)?.length() ?: 0L) < STOP_AT) {
                        check(System.nanoTime() < deadline) { "the executor never wrote the first bytes" }
                        Thread.sleep(5)
                    }
                })
            } else rangeAware(request, CountDownLatch(0))
        }.use { server ->
            var now = NOW
            val tasks = RecordingTasks()
            val before = controller(server, tasks, wall = { now })
            before.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))
            val task = tasks.started.single()
            val partial = File(before.temporaryPathForTest(task)).also { partialPath.set(it.path) }
            assertEquals(AndroidDownloadRunOutcome.WillRetry, before.runTask(task))
            assertEquals(STOP_AT.toLong(), partial.length(), "the connection failure kept the bytes so far")
            val boundary = assertNotNull(before.statuses.value.getValue(RAW_ID).retryNotBeforeWallClock)
            before.close()

            now = boundary
            val none = RecordingTasks(outstanding = emptyList())
            val relaunched = controller(server, none, wall = { now })
            assertTrue(relaunched.awaitReconciled())
            withTimeout(10_000) { while (none.started.isEmpty()) delay(20) }
            assertEquals(AndroidDownloadRunOutcome.Downloaded, relaunched.runTask(task))

            assertEquals(2, server.lookups.size, "both runs asked for the metadata; the second was refused")
            assertEquals(listOf(null, "bytes=$STOP_AT-"), server.requests.map { it.headers["range"] },
                "the refused lookup left the partial file for the Range request")
            assertContentEquals(AUDIO, File(root, rows().single().file_relative_path).readBytes())
            assertEquals(1L, assertNotNull(track(RAW_ID)).metadata_missing, "the placeholder stays")
        }
    }

    /**
     * The negative: a partial file whose first response declared no length has no resume data, so a
     * relaunch deletes it and the retry starts from zero — it cannot be checked against a total.
     */
    @Test fun aPartialFileWithoutResumeDataIsNotKeptAcrossARelaunch() = runBlocking {
        val partialPath = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val first = java.util.concurrent.atomic.AtomicBoolean(true)
        WireServer { request ->
            if (first.getAndSet(false)) {
                WireReply(200, AUDIO, omitLength = true, pauseAfter = STOP_AT, resetAfterPause = true, pause = {
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                    while ((partialPath.get()?.let(::File)?.length() ?: 0L) < STOP_AT) {
                        check(System.nanoTime() < deadline) { "the executor never wrote the first bytes" }
                        Thread.sleep(5)
                    }
                })
            } else WireReply(200, AUDIO)
        }.use { server ->
            var now = NOW
            val tasks = RecordingTasks()
            val before = controller(server, tasks, wall = { now })
            before.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))
            val task = tasks.started.single()
            val partial = File(before.temporaryPathForTest(task)).also { partialPath.set(it.path) }
            assertEquals(AndroidDownloadRunOutcome.WillRetry, before.runTask(task))
            assertEquals(STOP_AT.toLong(), partial.length(), "control: the connection failure kept the bytes so far")
            assertNull(rows().single().platform_resume_data, "control: an undeclared length records no resume data")
            val boundary = assertNotNull(before.statuses.value.getValue(RAW_ID).retryNotBeforeWallClock)
            before.close()

            now = boundary
            val none = RecordingTasks(outstanding = emptyList())
            val relaunched = controller(server, none, wall = { now })
            assertTrue(relaunched.awaitReconciled())
            assertFalse(partial.exists(), "a partial file without resume data is deleted at relaunch")
            withTimeout(10_000) { while (none.started.isEmpty()) delay(20) }
            assertEquals(AndroidDownloadRunOutcome.Downloaded, relaunched.runTask(task))
            assertEquals(listOf<String?>(null, null), server.requests.map { it.headers["range"] }, "the retry starts from zero")
        }
    }

    /** Selecting B leaves A's durable partial untouched; only A can resume it. */
    @Test fun anotherSavedAccountsResumablePartialFileSurvivesSwitchingBack() = runBlocking {
        val partialPath = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val first = java.util.concurrent.atomic.AtomicBoolean(true)
        WireServer { request ->
            if (request.headers["range"] == null && first.getAndSet(false)) {
                WireReply(200, AUDIO, pauseAfter = STOP_AT, resetAfterPause = true, pause = {
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                    while ((partialPath.get()?.let(::File)?.length() ?: 0L) < STOP_AT) {
                        check(System.nanoTime() < deadline) { "the executor never wrote the first bytes" }
                        Thread.sleep(5)
                    }
                })
            } else rangeAware(request, CountDownLatch(0))
        }.use { server ->
            var now = NOW
            val tasks = RecordingTasks()
            val before = controller(server, tasks, wall = { now })
            before.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))
            val task = tasks.started.single()
            val partial = File(before.temporaryPathForTest(task)).also { partialPath.set(it.path) }
            assertEquals(AndroidDownloadRunOutcome.WillRetry, before.runTask(task))
            assertEquals(STOP_AT.toLong(), partial.length(), "control: the connection failure kept the bytes so far")
            assertNotNull(rows().single().platform_resume_data, "control: the row holds resume data")
            now = assertNotNull(before.statuses.value.getValue(RAW_ID).retryNotBeforeWallClock)
            before.close()

            val otherTasks = RecordingTasks(outstanding = emptyList())
            val other = controller(server, otherTasks, serverId = "server:another-account")
            assertTrue(other.awaitReconciled())
            assertEquals(STOP_AT.toLong(), partial.length(), "B preserves A's resumable partial")
            assertTrue(otherTasks.started.isEmpty(), "B cannot schedule A's download")
            other.close()

            val restoredTasks = RecordingTasks(outstanding = emptyList())
            val restored = controller(server, restoredTasks, wall = { now })
            assertTrue(restored.awaitReconciled())
            withTimeout(10_000) { while (restoredTasks.started.isEmpty()) delay(20) }
            assertEquals(AndroidDownloadRunOutcome.Downloaded, restored.runTask(task))
            assertEquals(listOf<String?>(null, "bytes=$STOP_AT-"), server.requests.map { it.headers["range"] },
                "restored A resumes its own bytes rather than restarting")
        }
    }

    /** The whole file, pausing after [STOP_AT] bytes until [stopped]; the rest for a range request. */
    private fun rangeAware(request: WireRequest, stopped: CountDownLatch): WireReply {
        val range = request.headers["range"] ?: return WireReply(200, AUDIO, pauseAfter = STOP_AT, pause = {
            check(stopped.await(10, TimeUnit.SECONDS)) { "the test never stopped the transfer" }
        })
        val start = range.removePrefix("bytes=").removeSuffix("-").toInt()
        return WireReply(206, AUDIO.copyOfRange(start, AUDIO.size),
            headers = mapOf("Content-Range" to "bytes $start-${AUDIO.size - 1}/${AUDIO.size}"))
    }

    /**
     * Runs [task] until [STOP_AT] bytes are on disk, then cancels it as WorkManager stops work, and
     * returns the partial file. The server sends one more chunk after the cancellation so the
     * blocked read returns and the executor observes the stop between reads, as it does in use.
     */
    private suspend fun stopMidBody(controller: AndroidDownloadController, task: String, stopped: CountDownLatch): File {
        val partial = File(controller.temporaryPathForTest(task))
        val run = CoroutineScope(Dispatchers.IO).async { controller.runTask(task) }
        withTimeout(10_000) { while (partial.length() < STOP_AT) delay(5) }
        run.cancel()
        stopped.countDown()
        assertFailsWith<CancellationException> { run.await() }
        return partial
    }

    @Test fun aSchedulingPassReturnsOnlyAfterAConcurrentPassHasStartedItsTask() = runBlocking {
        WireServer { WireReply(200, AUDIO) }.use { server ->
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val tasks = object : RecordingTasks() {
                override fun start(downloadId: String) {
                    // The first start is held open, as a slow platform enqueue would be.
                    if (started.isEmpty()) { entered.countDown(); check(release.await(10, TimeUnit.SECONDS)) }
                    super.start(downloadId)
                }
            }
            val controller = controller(server, tasks)
            assertTrue(controller.awaitReconciled())
            val first = CoroutineScope(Dispatchers.IO).async {
                controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))
            }
            assertTrue(entered.await(10, TimeUnit.SECONDS), "a pass decided to start the row")

            // A second pass while the first is inside its start: the row is already marked started.
            val second = CoroutineScope(Dispatchers.IO).async { controller.scheduleNext() }
            delay(300)
            assertFalse(second.isCompleted, "a pass may not return while another's start is still in flight")
            release.countDown()
            second.await()
            assertEquals(1, tasks.started.size, "when any pass returns, the decided task has been started")
            first.await()
            assertEquals(1, tasks.started.size, "and it is started exactly once")
        }
    }

    @Test fun signingBackInRestartsAnAuthenticationHoldFromAnEarlierRun() = runBlocking {
        var refused = true
        WireServer { if (refused) WireReply(401, byteArrayOf()) else WireReply(200, AUDIO) }.use { server ->
            val first = RecordingTasks()
            val before = controller(server, first)
            before.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))
            val id = first.started.single()
            assertEquals(AndroidDownloadRunOutcome.WillRetry, before.runTask(id))
            assertTrue(before.statuses.value.getValue(RAW_ID).needsAttention)
            before.close()

            val tasks = RecordingTasks()
            val after = controller(server, tasks)
            after.awaitBackgroundWorkForTest()
            assertTrue(tasks.started.isEmpty())
            refused = false
            after.resumeAfterSignIn()
            after.awaitBackgroundWorkForTest()
            assertEquals(listOf(id), tasks.started)
            assertEquals(AndroidDownloadRunOutcome.Downloaded, after.runTask(id))
        }
    }

    @Test fun serverRefusalsAreRecordedWithTheirRetryBoundary() = runBlocking {
        WireServer { WireReply(429, byteArrayOf(), retryAfter = "30") }.use { server ->
            var now = NOW
            val tasks = RecordingTasks()
            val controller = controller(server, tasks, wall = { now })
            controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))

            assertEquals(AndroidDownloadRunOutcome.WillRetry, controller.runTask(tasks.started.single()))
            controller.scheduleNext()

            val status = controller.statuses.value.getValue(RAW_ID)
            assertEquals(NOW + 30_000, status.retryNotBeforeWallClock, "Retry-After is honoured over the backoff")
            assertEquals(listOf(NOW + 30_000), tasks.wakes, "the executor is woken at the boundary, not polled")
            assertEquals(1, tasks.started.size, "nothing restarts before the boundary")
            now = NOW + 30_000
            controller.scheduleNext()
            assertEquals(2, tasks.started.size)
        }
    }

    @Test fun removingADownloadCancelsItsTaskAndDeletesItsFileRowAndPin() = runBlocking {
        WireServer { WireReply(200, AUDIO) }.use { server ->
            val tasks = RecordingTasks()
            val changed = CopyOnWriteArrayList<Set<String>>()
            val controller = controller(server, tasks, onChanged = { changed += it })
            controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))
            val task = tasks.started.single()
            controller.runTask(task)
            assertEquals(1, files().size)

            controller.remove(listOf(RAW_ID))

            assertTrue(files().isEmpty())
            assertTrue(rows().isEmpty())
            assertTrue(pins().isEmpty())
            assertEquals(listOf(task), tasks.cancelled)
            assertFalse(RAW_ID in controller.statuses.value)
            assertNull(controller.localPlan(RAW_ID))
            assertEquals(setOf(RAW_ID), changed.last())
        }
    }

    @Test fun relaunchKeepsARunningTaskInterruptsAnOrphanedRowAndCancelsATaskWithNoRow() = runBlocking {
        WireServer { WireReply(200, AUDIO) }.use { server ->
            val first = RecordingTasks()
            val before = controller(server, first)
            before.download(listOf(
                AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null),
            ))
            val running = first.started.single()
            // The process dies mid-transfer: a partial file is on disk and the row says downloading.
            File(root, ".tmp/$running.partial").apply { parentFile!!.mkdirs(); writeBytes(AUDIO.copyOf(10)) }
            before.close()

            // The platform still holds the task, and one more nobody owns.
            val kept = RecordingTasks(outstanding = listOf(running, "download:ghost"))
            val relaunched = controller(server, kept)
            assertTrue(relaunched.awaitReconciled())
            assertEquals(listOf("download:ghost"), kept.cancelled)
            assertEquals("downloading", rows().single().state, "a row whose task survives keeps running")
            assertTrue(kept.started.isEmpty(), "its surviving task runs it; nothing starts a second")
            assertTrue(File(root, ".tmp/$running.partial").exists(), "an outstanding task's partial file is kept")
            assertEquals(AndroidDownloadRunOutcome.Downloaded, relaunched.runTask(running))
            relaunched.close()
        }
        // Relaunched with the task gone: the row would be stuck downloading forever; it is
        // interrupted and started again.
        WireServer { WireReply(200, AUDIO) }.use { server ->
            val tasks = RecordingTasks()
            val first = controller(server, tasks)
            first.download(listOf(AndroidDownloadItem("song:second", AudioContainer.Wav, null)))
            val orphaned = tasks.started.single()
            first.close()

            val none = RecordingTasks(outstanding = emptyList())
            val relaunched = controller(server, none)
            assertTrue(relaunched.awaitReconciled())
            withTimeout(10_000) { while (none.started.isEmpty()) kotlinx.coroutines.delay(20) }
            assertEquals(listOf(orphaned), none.started, "the interrupted row is scheduled again at launch")
            assertEquals(AndroidDownloadRunOutcome.Downloaded, relaunched.runTask(orphaned))
        }
    }

    @Test fun aDownloadedFilePlaysThroughTheValidatingDataSourceAfterNetworkClientsClose() = runBlocking {
        WireServer { WireReply(200, AUDIO) }.use { server ->
            val tasks = RecordingTasks()
            val controller = controller(server, tasks)
            controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))
            controller.runTask(tasks.started.single())
            val file = files().single()

            controller.closeNetworkAccess()
            server.close()
            val plan = assertNotNull(controller.localPlan(RAW_ID))
            assertEquals(AUDIO.size.toLong(), plan.exactByteLength)
            assertContentEquals(file.readBytes(), readThroughDataSource(plan))
            // A seek reads a range of the same file, as the player does.
            assertContentEquals(AUDIO.copyOfRange(100, AUDIO.size), readThroughDataSource(plan, position = 100))

            // The same file changed since its promotion: the data source refuses it rather than play it.
            file.writeBytes("""{"subsonic-response":{"status":"failed"}}""".toByteArray().copyOf(AUDIO.size))
            assertFailsWith<AndroidPlaybackIOException> { readThroughDataSource(plan) }
            file.writeBytes(AUDIO.copyOf(AUDIO.size - 1))
            assertFailsWith<AndroidPlaybackIOException> { readThroughDataSource(plan) }
            // Grown past its promoted length, with a valid signature still at its head.
            file.writeBytes(AUDIO + ByteArray(64))
            assertFailsWith<AndroidPlaybackIOException> { readThroughDataSource(plan) }
            Unit
        }
    }

    @Test fun aScheduledTaskSendsNoOldIdsAfterTheReaderRejectsTheServerIdentity() = runBlocking {
        WireServer { WireReply(200, AUDIO) }.use { server ->
            val accountId = "identity-scheduled:${java.util.UUID.randomUUID()}"
            val tasks = RecordingTasks()
            val controller = controller(server, tasks, serverId = accountId)
            controller.download(listOf(AndroidDownloadItem("local-before-swap", AudioContainer.Wav, null)))
            assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(tasks.started.single()))
            val local = assertNotNull(controller.localPlan("local-before-swap"))
            controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))
            val pending = tasks.started.last()
            val requestsBefore = server.requests.size to server.lookups.size
            val rowsBefore = inspect().database.downloadsQueries.selectDownloadsForServer(accountId).executeAsList()
            AndroidServerIdentity.validate(accountId) { DomainError.Protocol.ServerIdentityChanged }

            assertEquals(AndroidDownloadRunOutcome.NotRunnable, controller.runTask(pending))
            controller.scheduleNext()
            assertEquals(requestsBefore, server.requests.size to server.lookups.size,
                "No old song lookup or stream may contact the replacement server")
            assertEquals(rowsBefore.map { if (it.download_id == pending) it.copy(state = "queued") else it },
                inspect().database.downloadsQueries.selectDownloadsForServer(accountId).executeAsList())
            assertContentEquals(AUDIO, File(assertNotNull(controller.localPlan("local-before-swap")).absolutePath).readBytes())
            assertEquals(local.absolutePath, assertNotNull(controller.localPlan("local-before-swap")).absolutePath)
        }
    }

    @Test fun aTransientIdentityProbeFailureKeepsTheDownloadRetryableAndThenCompletesNormally() = runBlocking {
        val unavailable = java.util.concurrent.atomic.AtomicBoolean(true)
        WireServer(identityType = "navidrome", identityStatus = { if (unavailable.get()) 503 else 200 }) { WireReply(200, AUDIO) }.use { server ->
            val accountId = "identity-retry:${java.util.UUID.randomUUID()}"
            var now = NOW
            val tasks = RecordingTasks()
            val controller = controller(server, tasks, serverId = accountId, wall = { now }, validateIdentityBeforeTransfer = true)
            controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))
            assertEquals(AndroidDownloadRunOutcome.WillRetry, controller.runTask(tasks.started.single()))
            assertFalse(AndroidServerIdentity.isRejected(accountId), "A temporary unavailable server is not a replacement")
            assertTrue(server.lookups.isEmpty() && server.requests.isEmpty(), "The failed identity probe sends no song ID")
            val retry = assertNotNull(controller.statuses.value[RAW_ID]?.retryNotBeforeWallClock)
            assertTrue(retry > now && retry < Long.MAX_VALUE, "The normal retry boundary remains finite")
            now = retry
            unavailable.set(false)
            controller.scheduleNext()
            assertEquals(2, tasks.started.size)
            assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(tasks.started.last()))
            assertContentEquals(AUDIO, File(assertNotNull(controller.localPlan(RAW_ID)).absolutePath).readBytes())
        }
    }

    @Test fun aSameServerReaderProbeCannotStrandTheScheduledDownloadItSupersedes() = runBlocking {
        val firstPing = CountDownLatch(1)
        val releaseDownloadPing = CountDownLatch(1)
        val pingCount = java.util.concurrent.atomic.AtomicInteger()
        WireServer(identityType = "navidrome", concurrentRequests = true, identityStatus = {
            if (pingCount.incrementAndGet() == 1) {
                firstPing.countDown()
                check(releaseDownloadPing.await(10, TimeUnit.SECONDS))
            }
            200
        }) { WireReply(200, AUDIO) }.use { server ->
            val accountId = "identity-concurrent:${java.util.UUID.randomUUID()}"
            var now = NOW
            val tasks = RecordingTasks()
            val controller = controller(server, tasks, serverId = accountId, wall = { now }, validateIdentityBeforeTransfer = true)
            ServerIdentityStore(inspect().database).accept(accountId, ServerIdentityPolicy.identity("navidrome"))
            controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))
            val download = async(Dispatchers.IO) { controller.runTask(tasks.started.single()) }
            try {
                assertTrue(firstPing.await(10, TimeUnit.SECONDS), "The download identity request is in flight")
                assertNull(AndroidServerIdentity.validate(accountId) {
                    ServerIdentityGate(inspect().database, accountId,
                        AccountConnectionRequest(server.url, USER, PASSWORD, true)).validate()
                }, "The newer reader probe authenticates the same server")
            } finally { releaseDownloadPing.countDown() }
            assertEquals(AndroidDownloadRunOutcome.WillRetry, withTimeout(10_000) { download.await() },
                "Supersession must retire the running row into normal retry scheduling")
            assertFalse(AndroidServerIdentity.isRejected(accountId))
            assertTrue(server.requests.isEmpty() && server.lookups.isEmpty(), "No opaque track ID precedes validation")
            controller.scheduleNext() // The production worker always schedules after runTask.
            val retry = tasks.wakes.single()
            assertTrue(retry > now && retry < Long.MAX_VALUE)
            now = retry
            controller.scheduleNext()
            assertEquals(2, tasks.started.size, "The worker's completed task has a scheduled successor")
            assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(tasks.started.last()))
            assertContentEquals(AUDIO, File(assertNotNull(controller.localPlan(RAW_ID)).absolutePath).readBytes())
        }
    }

    @Test fun productionIdentityValidationRejectsBothProductSwapDirectionsBeforeAnyStoredSongId() = runBlocking {
        for ((oldType, newType) in listOf("navidrome" to "dulcet", "dulcet" to "navidrome")) {
            WireServer(identityType = newType) { WireReply(200, AUDIO) }.use { server ->
                val accountId = "identity-probe:${java.util.UUID.randomUUID()}"
                val tasks = RecordingTasks()
                ServerIdentityStore(inspect().database).accept(accountId, ServerIdentityPolicy.identity(oldType))
                val controller = controller(server, tasks, serverId = accountId, validateIdentityBeforeTransfer = true)
                controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))
                val rowsBefore = inspect().database.downloadsQueries.selectDownloadsForServer(accountId).executeAsList()
                assertEquals(AndroidDownloadRunOutcome.NotRunnable, controller.runTask(tasks.started.single()), "$oldType to $newType")
                assertEquals(1, server.identityRequests.size, "The task authenticates the server before using its saved ID")
                val query = server.identityRequests.single().query
                assertEquals(listOf(USER), query["u"])
                val salt = assertNotNull(query["s"]).single()
                assertEquals(listOf(AccountConnectionContract.saltedToken(PASSWORD, salt)), query["t"])
                assertTrue(server.lookups.isEmpty() && server.requests.isEmpty(), "No old track ID reaches the replacement")
                assertEquals(rowsBefore.single().copy(state = "queued"),
                    inspect().database.downloadsQueries.selectDownloadsForServer(accountId).executeAsOne())
                assertTrue(AndroidServerIdentity.isRejected(accountId))
                assertNull(controller.localPlan(RAW_ID))
            }
        }
    }

    @Test fun aKnownIdentityRejectionCannotBeginAStreamCacheWrite() = streamCacheIdentityRejection("begin")
    @Test fun anIdentityRejectionStopsAnExistingStreamCacheAppend() = streamCacheIdentityRejection("append")
    @Test fun anIdentityRejectionCannotPromoteAnAlreadyBufferedStreamCache() = streamCacheIdentityRejection("finish")

    private fun streamCacheIdentityRejection(phase: String) = runBlocking {
        WireServer { WireReply(200, AUDIO) }.use { server ->
            val accountId = "identity-stream-cache:${java.util.UUID.randomUUID()}"
            val tasks = RecordingTasks()
            val controller = controller(server, tasks, serverId = accountId)
            controller.download(listOf(AndroidDownloadItem("existing-download", AudioContainer.Wav, null)))
            assertEquals(AndroidDownloadRunOutcome.Downloaded, controller.runTask(tasks.started.single()))
            val explicit = assertNotNull(controller.localPlan("existing-download"))
            fun plan(rawId: String): RemotePlaybackWirePlan {
                val base = playbackPlan(session = "cache:$rawId", attempt = "cache:$rawId")
                val item = ProviderItemId(accountId, rawId)
                return RemotePlaybackWirePlan(base.playbackSessionId, base.attemptId, item, base.path,
                    base.deliveryProtocol, AudioContainer.Wav, base.transcode,
                    PlaybackContentLength.Exact(AUDIO.size.toLong()), "stream", mapOf("id" to rawId),
                    base.resolutionRequest.copy(itemId = item))
            }
            val oldWrite = assertNotNull(controller.beginStreamCacheWrite(plan("existing-cache"), 200, "audio/wav", AUDIO.size.toLong(), 0))
            oldWrite.append(AUDIO, 0, AUDIO.size); oldWrite.finish()
            val cached = assertNotNull(controller.localPlan("existing-cache"))
            val pending = if (phase == "begin") null else assertNotNull(controller.beginStreamCacheWrite(
                plan("replacement-cache"), 200, "audio/wav", AUDIO.size.toLong(), 0))
            if (phase == "finish") pending!!.append(AUDIO, 0, AUDIO.size)
            AndroidServerIdentity.validate(accountId) { DomainError.Protocol.ServerIdentityChanged }
            when (phase) {
                "begin" -> assertNull(controller.beginStreamCacheWrite(plan("replacement-cache"), 200, "audio/wav", AUDIO.size.toLong(), 0))
                "append" -> {
                    assertFailsWith<IllegalStateException> { pending!!.append(AUDIO, 0, AUDIO.size) }
                    assertFalse(pending!!.isComplete())
                    pending.finish() // A tee can still finish after a failed append; neither path may promote.
                }
                "finish" -> pending!!.finish()
            }
            pending?.abort() // Cleanup is safe even after a rejected finish.
            assertNull(controller.localPlan("replacement-cache"))
            assertContentEquals(AUDIO, File(assertNotNull(controller.localPlan("existing-download")).absolutePath).readBytes())
            assertContentEquals(AUDIO, File(assertNotNull(controller.localPlan("existing-cache")).absolutePath).readBytes())
            assertEquals(explicit.absolutePath, assertNotNull(controller.localPlan("existing-download")).absolutePath)
            assertEquals(cached.absolutePath, assertNotNull(controller.localPlan("existing-cache")).absolutePath)
        }
    }

    @Test fun queuedStreamCacheAppendCannotCrossRejectionAndAcceptance() = queuedStreamCacheAuthorization("append")
    @Test fun queuedStreamCacheFinishCannotCrossRejectionAndAcceptance() = queuedStreamCacheAuthorization("finish")

    private fun queuedStreamCacheAuthorization(phase: String) = runBlocking {
        for (rejectAndAccept in listOf(false, true)) WireServer { WireReply(200, AUDIO) }.use { server ->
            val accountId = "identity-queued-cache:${java.util.UUID.randomUUID()}"
            val controller = controller(server, RecordingTasks(), serverId = accountId)
            assertTrue(controller.awaitReconciled())
            fun plan(rawId: String): RemotePlaybackWirePlan {
                val base = playbackPlan(session = "cache:$rawId", attempt = "cache:$rawId")
                val item = ProviderItemId(accountId, rawId)
                return RemotePlaybackWirePlan(base.playbackSessionId, base.attemptId, item, base.path,
                    base.deliveryProtocol, AudioContainer.Wav, base.transcode,
                    PlaybackContentLength.Exact(AUDIO.size.toLong()), "stream", mapOf("id" to rawId),
                    base.resolutionRequest.copy(itemId = item))
            }
            val kept = assertNotNull(controller.beginStreamCacheWrite(plan("kept"), 200, "audio/wav", AUDIO.size.toLong(), 0))
            kept.append(AUDIO, 0, AUDIO.size); kept.finish()
            val oldPath = assertNotNull(controller.localPlan("kept")).absolutePath
            assertContentEquals(AUDIO, File(oldPath).readBytes(), "The positive cache really contains playable audio")
            val pending = assertNotNull(controller.beginStreamCacheWrite(plan("pending"), 200, "audio/wav", AUDIO.size.toLong(), 0))
            if (phase == "finish") pending.append(AUDIO, 0, AUDIO.size)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val blocker = CoroutineScope(Dispatchers.IO).launch(AndroidDownloadController.databaseDispatcher) {
                entered.countDown(); check(release.await(10, TimeUnit.SECONDS))
            }
            val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
            val operationThread = java.util.concurrent.atomic.AtomicReference<Thread>()
            var result: java.util.concurrent.Future<Throwable?>? = null
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS), "The real download database dispatcher is held")
                result = executor.submit<Throwable?> {
                    operationThread.set(Thread.currentThread())
                    try { if (phase == "append") pending.append(AUDIO, 0, AUDIO.size) else pending.finish(); null }
                    catch (failure: Throwable) { failure }
                }
                // Completion timing alone cannot prove that the callback reached its database
                // boundary. Its real runBlocking frame proves it entered the API and queued there.
                withTimeout(10_000) {
                    while (operationThread.get()?.stackTrace?.any {
                        it.className == "kotlinx.coroutines.BlockingCoroutine" && it.methodName == "joinBlocking"
                    } != true) delay(5)
                }
                assertFalse(result.isDone)
                if (rejectAndAccept) {
                    AndroidServerIdentity.validate(accountId) { DomainError.Protocol.ServerIdentityChanged }
                    AndroidServerIdentity.accept(context, accountId, ServerIdentityPolicy.identity("navidrome", "confirmed-instance"))
                } else AndroidServerIdentity.validate(accountId) { DomainError.Transport.Unreachable }
                release.countDown()
                val failure = result.get(10, TimeUnit.SECONDS)
                if (rejectAndAccept && phase == "append") assertIs<IllegalStateException>(failure,
                    "Already-read bytes queued for the database must not append after their authorization was retired")
                else assertNull(failure)
                if (phase == "append") pending.finish()
                if (rejectAndAccept) assertNull(controller.localPlan("pending"), "A retired cache write must not promote")
                else assertContentEquals(AUDIO, File(assertNotNull(controller.localPlan("pending")).absolutePath).readBytes(),
                    "A transient probe must not retire the queued cache write")
                assertEquals(oldPath, assertNotNull(controller.localPlan("kept")).absolutePath)
                assertContentEquals(AUDIO, File(oldPath).readBytes(), "Rejection and consent preserve the old offline cache")
            } finally {
                release.countDown(); blocker.join(); result?.get(10, TimeUnit.SECONDS)
                executor.shutdownNow(); assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS))
                pending.abort()
            }
        }
    }

    @Test fun anIdentityRejectionDuringTransferPreservesItsPartialAndPreventsPromotion() = runBlocking {
        for (resetConnection in listOf(false, true)) {
            val reached = CountDownLatch(1)
            val release = CountDownLatch(1)
            WireServer { WireReply(200, AUDIO, pauseAfter = STOP_AT, pause = {
                reached.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }, resetAfterPause = resetConnection) }.use { server ->
                val accountId = "identity-inflight:${java.util.UUID.randomUUID()}"
                val tasks = RecordingTasks()
                val controller = controller(server, tasks, serverId = accountId)
                controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))
                val task = tasks.started.single()
                val running = async(Dispatchers.IO) { runCatching { controller.runTask(task) } }
                try {
                    assertTrue(reached.await(10, TimeUnit.SECONDS), "The original stream reached its held body")
                    val partial = File(controller.temporaryPathForTest(task))
                    withTimeout(10_000) { while (partial.length() < STOP_AT) delay(10) }
                    val prefix = partial.readBytes()
                    AndroidServerIdentity.validate(accountId) { DomainError.Protocol.ServerIdentityChanged }
                    release.countDown()
                    val result = running.await()
                    assertTrue(result.exceptionOrNull() is CancellationException || result.getOrNull() == AndroidDownloadRunOutcome.NotRunnable,
                        "A rejected server cannot finish a previously opened transfer: $result")
                    assertContentEquals(prefix, partial.readBytes(), "Existing partial bytes are retained, without accepting more bytes")
                    assertNull(controller.localPlan(RAW_ID), "The rejected body must never become playable local media")
                    assertEquals("queued", inspect().database.downloadsQueries.selectDownloadsForServer(accountId).executeAsOne().state)
                } finally { release.countDown() }
            }
        }
    }

    @Test fun headersReleasedAfterIdentityRejectionCannotChangeDownloadResumeMetadata() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        WireServer {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            WireReply(200, AUDIO)
        }.use { server ->
            val accountId = "identity-headers:${java.util.UUID.randomUUID()}"
            val tasks = RecordingTasks()
            val controller = controller(server, tasks, serverId = accountId)
            controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, null)))
            val task = tasks.started.single()
            val before = inspect().database.downloadsQueries.selectDownloadsForServer(accountId).executeAsOne()
            assertNull(before.platform_resume_data, "Positive checkpoint: the transfer has no response metadata yet")
            val running = async(Dispatchers.IO) { runCatching { controller.runTask(task) } }
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS), "The real stream response is held before headers")
                assertEquals(1, server.requests.size)
                AndroidServerIdentity.validate(accountId) { DomainError.Protocol.ServerIdentityChanged }
                release.countDown()
                val result = running.await()
                val after = inspect().database.downloadsQueries.selectDownloadsForServer(accountId).executeAsOne()
                assertContentEquals(before.platform_resume_data, after.platform_resume_data,
                    "Headers arriving after rejection cannot persist the replacement server's resume length")
                assertEquals("queued", after.state)
                assertTrue(result.exceptionOrNull() is CancellationException || result.getOrNull() == AndroidDownloadRunOutcome.NotRunnable)
                assertTrue(files().isEmpty(), "A rejected response cannot create partial or promoted audio")
            } finally { release.countDown() }
        }
    }

    private fun readThroughDataSource(plan: LocalPlaybackPlan, position: Long = 0): ByteArray {
        val factory = AndroidPlaybackDataSourceFactory(plan.container,
            AndroidLocalFilePlaybackResource(File(plan.absolutePath), plan.exactByteLength))
        if (position > 0) {
            // The factory validates the signature at position 0 first, as the player's first open does.
            factory.createDataSource().apply { open(DataSpec(Uri.parse("dulcet://resource"))); close() }
        }
        val source = factory.createDataSource()
        source.open(DataSpec.Builder().setUri(Uri.parse("dulcet://resource")).setPosition(position).build())
        val output = ByteArrayOutputStream()
        val chunk = ByteArray(777)
        try {
            while (true) {
                val read = source.read(chunk, 0, chunk.size)
                if (read == C.RESULT_END_OF_INPUT) break
                output.write(chunk, 0, read)
            }
        } finally {
            source.close()
        }
        return output.toByteArray()
    }

    @Test fun closingAfterBindingRevocationReleasesItsStoreWithoutUncaughtMaintenanceFailure() = runBlocking {
        val failures = CopyOnWriteArrayList<Throwable>()
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        val armed = AtomicBoolean(false)
        val closed = AtomicBoolean(false)
        val checkpoint = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val enteredExecutor = CountDownLatch(1)
        val releaseExecutor = CountDownLatch(1)
        val driver = DulcetDriverFactory(context, databaseName).createDriver()
        val observedDriver = object : SqlDriver by driver {
            override fun <R> executeQuery(
                identifier: Int?, sql: String, mapper: (SqlCursor) -> QueryResult<R>, parameters: Int,
                binders: (SqlPreparedStatement.() -> Unit)?,
            ): QueryResult<R> {
                val result = driver.executeQuery(identifier, sql, mapper, parameters, binders)
                // Hold a genuine ownership read only after it captured the real old epoch. A
                // correctly retired controller skips this read and reaches the close checkpoint.
                if (sql.contains("FROM library_depth_entry") && armed.compareAndSet(true, false)) {
                    checkpoint.countDown()
                    check(releaseRead.await(10, TimeUnit.SECONDS)) { "test did not release the ownership read" }
                }
                return result
            }
            override fun close() {
                if (closed.compareAndSet(false, true)) driver.close()
                checkpoint.countDown()
            }
        }
        var controller: AndroidDownloadController? = null
        var blocker: kotlinx.coroutines.Job? = null
        Thread.setDefaultUncaughtExceptionHandler { _, failure -> failures += failure }
        try {
            controller = AndroidDownloadController(
                PlaybackEndpointAccount(SERVER_ID, "https://music.example.invalid", USER, PASSWORD, false),
                { DulcetDatabaseStore.open(observedDriver) }, root, RecordingTasks(), { NOW },
                { 10L * 1024 * 1024 * 1024 }, null, {},
            )
            assertTrue(controller.awaitReconciled())
            blocker = launch(AndroidDownloadController.databaseDispatcher) {
                enteredExecutor.countDown()
                check(releaseExecutor.await(10, TimeUnit.SECONDS)) { "test did not release the download executor" }
            }
            assertTrue(enteredExecutor.await(10, TimeUnit.SECONDS))
            controller.close()
            armed.set(true)
            releaseExecutor.countDown()
            assertTrue(checkpoint.await(10, TimeUnit.SECONDS), "queued retirement reached a real ownership read or resource close")
            withStore { store ->
                DownloadPolicyEngine(store.database, DownloadFileStore(root.path, FileSystem.SYSTEM)).removeAccountData(SERVER_ID)
            }
            releaseRead.countDown()
            withContext(AndroidDownloadController.databaseDispatcher) { Unit }
            assertTrue(failures.isEmpty(), "retired maintenance escaped its scope: ${failures.joinToString { it.stackTraceToString() }}")
            assertTrue(closed.get(), "retirement must close its actual database driver even when the binding was revoked")
            withStore { store ->
                assertNull(store.database.libraryDepthQueries.selectEntry(
                    SERVER_ID, MEDIA_BINDING_CATEGORY, MEDIA_BINDING_KEY).executeAsOneOrNull(),
                    "retirement must never reacquire the revoked binding")
            }
        } finally {
            releaseExecutor.countDown()
            releaseRead.countDown()
            controller?.close()
            blocker?.join()
            withContext(AndroidDownloadController.databaseDispatcher) { Unit }
            observedDriver.close()
            Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        }
    }

    @Test fun workQueuedBeforeARevocationAndWorkStartedAfterItEndQuietlyAndWriteNothing() = runBlocking {
        WireServer { WireReply(200, AUDIO) }.use { server ->
            val tasks = RecordingTasks()
            val controller = controller(server, tasks)
            assertTrue(controller.awaitReconciled())
            // Positive control: the same calls do real work while the binding is current.
            controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, 1_000)))
            assertEquals(1, tasks.started.size)
            assertEquals(true, controller.clearStreamCache())
            val published = controller.statuses.value
            assertEquals(setOf(RAW_ID), published.keys)
            assertTrue(serverRows() > 0, "the account owns rows before its removal")

            val paths = listOf<suspend () -> Unit>(
                { controller.reconcileMyLibrary() },
                { controller.reconcileMyLibrary(allowExpansion = false) },
                { controller.setAutomaticDownloadsEnabled(true) },
                { controller.setAutomaticDownloadsEnabled(false) },
                { controller.setCacheBudgetBytes(1) },
                { assertEquals(false, controller.clearStreamCache()) },
                { controller.download(listOf(AndroidDownloadItem("song:later", AudioContainer.Wav, 1_000))) },
                { controller.remove(listOf(RAW_ID)) },
                { controller.scheduleNext() },
                { assertEquals(AndroidDownloadRunOutcome.NotRunnable, controller.runTask("download:unknown")) },
                { assertNull(controller.localPlan(RAW_ID)) },
                { assertNull(controller.localTrack(RAW_ID)) },
            )

            // Unconfined runs each call through its entry checks to the database queue, where the
            // revocation holding the executor goes first: the exact race of the entry check.
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val revocation = launch(AndroidDownloadController.databaseDispatcher) {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "test did not release the revocation" }
                removeAccountDataBehindTheController()
            }
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            val queued = paths.map { path -> async(Dispatchers.Unconfined) { path() } }
            assertTrue(queued.none { it.isCompleted }, "every call must have reached the database queue")
            release.countDown()
            revocation.join()
            queued.forEach { it.await() }

            // The controller outlives its binding: nothing here closed it. New work finds the same.
            paths.forEach { it() }
            controller.setProtectedRawIds(setOf(RAW_ID))
            controller.setProtectedRawIds(emptySet())
            controller.awaitBackgroundWorkForTest()

            assertFalse(controller.isClosed)
            assertEquals(1, tasks.started.size, "a revoked controller starts nothing")
            assertEquals(published, controller.statuses.value, "a revoked controller republishes nothing")
            assertEquals(0L, serverRows(), "a revoked controller writes nothing to the former namespace")
        }
    }

    @Test fun aRevokedBindingsBackgroundReconcileDoesNotKillTheProcess() = runBlocking {
        recordingUncaughtFailures { failures ->
            WireServer { WireReply(200, AUDIO) }.use { server ->
                val bindingReads = java.util.concurrent.atomic.AtomicInteger()
                val controller = observedController(server, onQuery = { sql ->
                    if (sql.contains("FROM library_depth_entry")) bindingReads.incrementAndGet()
                })
                assertTrue(controller.awaitReconciled())
                controller.awaitBackgroundWorkForTest()
                withContext(AndroidDownloadController.databaseDispatcher) { removeAccountDataBehindTheController() }
                val readsBefore = bindingReads.get()

                AndroidDownloadController.notifyMyLibraryChanged(SERVER_ID)
                controller.awaitBackgroundWorkForTest()

                assertTrue(bindingReads.get() > readsBefore, "the launched reconcile must have met the revoked binding")
                assertFalse(controller.isClosed)
                assertTrue(failures.isEmpty(), "revocation escaped as a crash: ${failures.joinToString { it.stackTraceToString() }}")
                assertEquals(0L, serverRows())
            }
        }
    }

    @Test fun anIllegalStateOnACurrentBindingStillSurfaces() = runBlocking {
        recordingUncaughtFailures { failures ->
            WireServer { WireReply(200, AUDIO) }.use { server ->
                val faulting = AtomicBoolean(false)
                val controller = observedController(server, onQuery = { sql ->
                    if (faulting.get() && sql.contains("FROM my_library_item")) throw IllegalStateException(GENUINE_FAULT)
                })
                assertTrue(controller.awaitReconciled())
                controller.awaitBackgroundWorkForTest()
                assertTrue(failures.isEmpty(), "control: the healthy reconcile reports nothing")

                faulting.set(true)
                val direct = assertFailsWith<IllegalStateException> { controller.reconcileMyLibrary() }
                assertEquals(GENUINE_FAULT, direct.message)
                AndroidDownloadController.notifyMyLibraryChanged(SERVER_ID)
                controller.awaitBackgroundWorkForTest()
                faulting.set(false)

                assertEquals(listOf(GENUINE_FAULT), failures.map { it.message },
                    "a background failure on a current binding must reach the uncaught handler")
                withStore { store ->
                    assertNotNull(store.database.libraryDepthQueries.selectEntry(
                        SERVER_ID, MEDIA_BINDING_CATEGORY, MEDIA_BINDING_KEY).executeAsOneOrNull(),
                        "control: the binding was current throughout")
                }
            }
        }
    }

    @Test fun aRemovalQueuedBehindTheBindLeavesAStillbornControllerInsteadOfThrowing() = runBlocking {
        WireServer { WireReply(200, AUDIO) }.use { server ->
            val tasks = RecordingTasks()
            val queuedRemoval = AtomicBoolean(false)
            val removed = AtomicBoolean(false)
            // Queued from inside the bind's own turn, so it runs before the constructor's next turn.
            val controller = observedController(server, tasks, onExecute = { sql ->
                if (sql.contains("library_depth_entry") && queuedRemoval.compareAndSet(false, true)) {
                    AndroidDownloadController.databaseDispatcher.dispatch(kotlin.coroutines.EmptyCoroutineContext, Runnable {
                        removeAccountDataBehindTheController()
                        removed.set(true)
                    })
                }
            })
            assertTrue(removed.get(), "the removal must have run between the constructor's two turns")
            assertFalse(controller.awaitReconciled(), "a controller that lost its binding runs nothing")
            controller.awaitBackgroundWorkForTest()
            controller.download(listOf(AndroidDownloadItem(RAW_ID, AudioContainer.Wav, 1_000)))
            assertTrue(tasks.started.isEmpty())
            assertEquals(0L, serverRows())
        }
    }

    /** What a sweep or sign-out does: the row goes on the executor, through its own store and engine. */
    private fun removeAccountDataBehindTheController() = withStore { store ->
        DownloadPolicyEngine(store.database, DownloadFileStore(root.path, FileSystem.SYSTEM)).removeAccountData(SERVER_ID)
    }

    private fun serverRows(): Long = withStore { store ->
        store.database.serverDataQueries.countRowsForServer(SERVER_ID).executeAsOne().sum ?: 0L
    }

    private suspend fun recordingUncaughtFailures(block: suspend (CopyOnWriteArrayList<Throwable>) -> Unit) {
        val failures = CopyOnWriteArrayList<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, failure -> failures += failure }
        val kept = try {
            block(failures)
            takeWhatCoroutinesTestKept()
        } catch (failure: Throwable) {
            takeWhatCoroutinesTestKept()
            throw failure
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
        assertTrue(failures.containsAll(kept), "only what this test saw may be taken from the next test: $kept")
    }

    /**
     * Once any `runTest` has run in this sandbox, kotlinx-coroutines-test also keeps every uncaught coroutine
     * exception and throws it from the next `runTest` as its internal `UncaughtExceptionsBeforeTest`: the failure
     * this class provokes on purpose would fail whichever unrelated class runs next. An empty `runTest` is the
     * library's one public way to take them back.
     */
    private fun takeWhatCoroutinesTestKept(): List<Throwable> = try {
        runTest { }
        emptyList()
    } catch (kept: IllegalStateException) {
        if (kept::class.simpleName != "UncaughtExceptionsBeforeTest") throw kept
        kept.suppressedExceptions
    }

    private fun observedController(
        server: WireServer,
        tasks: RecordingTasks = RecordingTasks(),
        onQuery: (String) -> Unit = {},
        onExecute: (String) -> Unit = {},
    ): AndroidDownloadController = AndroidDownloadController(
        account = PlaybackEndpointAccount(SERVER_ID, server.url, USER, PASSWORD, allowLocalHttp = true),
        openStore = {
            val driver = DulcetDriverFactory(context, databaseName).createDriver()
            DulcetDatabaseStore.open(object : SqlDriver by driver {
                override fun <R> executeQuery(
                    identifier: Int?, sql: String, mapper: (SqlCursor) -> QueryResult<R>, parameters: Int,
                    binders: (SqlPreparedStatement.() -> Unit)?,
                ): QueryResult<R> {
                    onQuery(sql)
                    return driver.executeQuery(identifier, sql, mapper, parameters, binders)
                }
                override fun execute(
                    identifier: Int?, sql: String, parameters: Int, binders: (SqlPreparedStatement.() -> Unit)?,
                ): QueryResult<Long> = driver.execute(identifier, sql, parameters, binders).also { onExecute(sql) }
            })
        },
        downloadRoot = root,
        tasks = tasks,
        wall = { NOW },
        diskBudgetBytes = { 10L * 1024 * 1024 * 1024 },
        openTransfer = null,
        onDownloadedChanged = {},
    ).also { opened += it }

    private fun controller(
        server: WireServer,
        tasks: RecordingTasks,
        wall: () -> Long = { NOW },
        onChanged: (Set<String>) -> Unit = {},
        fileSystem: FileSystem = FileSystem.SYSTEM,
        serverId: String = SERVER_ID,
        validateIdentityBeforeTransfer: Boolean = false,
        openTransfer: ((RemotePlaybackWirePlan) -> AndroidPlaybackResource)? = null,
        keepCover: (suspend (PlaybackEndpointAccount, String) -> Unit)? = null,
        metered: Boolean = false,
        available: () -> Long? = { null },
    ): AndroidDownloadController = AndroidDownloadController(
        account = PlaybackEndpointAccount(serverId, server.url, USER, PASSWORD, allowLocalHttp = true),
        openStore = { openStore() },
        downloadRoot = root,
        tasks = tasks,
        wall = wall,
        diskBudgetBytes = { 10L * 1024 * 1024 * 1024 },
        openTransfer = openTransfer,
        onDownloadedChanged = onChanged,
        fileSystem = fileSystem,
        validateIdentityBeforeTransfer = validateIdentityBeforeTransfer,
        keepCover = keepCover,
        initialNetworkMetered = metered,
        readAvailableBytes = available,
    ).also { opened += it }

    // JDBC's process-wide DriverManager would retain a sandbox-loaded driver that ordinary host
    // tests cannot see, so this Robolectric test opens the production Android driver instead.
    private inline fun <T> withStore(block: (DulcetDatabaseStore) -> T): T {
        val store = openStore()
        return try { block(store) } finally { store.close() }
    }

    private fun openStore(): DulcetDatabaseStore =
        DulcetDatabaseStore.open(DulcetDriverFactory(context, databaseName).createDriver())

    private fun inspect(): DulcetDatabaseStore = openStore().also { opened += AutoCloseable { it.close() } }

    private fun rows() = inspect().database.downloadsQueries.selectDownloadsForServer(SERVER_ID).executeAsList()

    private fun pins() = inspect().database.seenCacheQueries.selectPins(SERVER_ID).executeAsList()
        .filter { it.reason == "download" }.map { it.item_kind to it.raw_id }

    private fun files(): List<File> = root.walkTopDown().filter { it.isFile }.toList()

    private fun track(rawId: String) = inspect().database.seenCacheQueries.selectTrack(SERVER_ID, rawId).executeAsOneOrNull()

    private open class RecordingTasks(private val outstanding: List<String> = emptyList()) : AndroidDownloadTasks {
        val started = CopyOnWriteArrayList<String>()
        val cancelled = CopyOnWriteArrayList<String>()
        val wakes = CopyOnWriteArrayList<Long>()
        override suspend fun outstanding(): List<String> = outstanding
        override fun start(downloadId: String) { started += downloadId }
        override fun cancel(downloadId: String) { cancelled += downloadId }
        override fun wakeAt(wallClockMilliseconds: Long) { wakes += wallClockMilliseconds }
    }

    private data class WireRequest(val target: String, val headers: Map<String, String> = emptyMap()) {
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
        val declaredLength: Int = bytes.size,
        val contentType: String = "audio/wav",
        val retryAfter: String? = null,
        val headers: Map<String, String> = emptyMap(),
        /** Bytes sent before [pause] runs; the next [STOP_CHUNK] follow at once, the rest later. */
        val pauseAfter: Int? = null,
        val pause: () -> Unit = {},
        /** After [pause], the connection is reset (RST) instead of sending the rest: a transport failure. */
        val resetAfterPause: Boolean = false,
        /** No `Content-Length` header: the body's length is not declared. */
        val omitLength: Boolean = false,
    )

    private class WireServer(
        private val lookup: (WireRequest) -> WireReply = { songReply(it.query["id"].orEmpty().single()) },
        private val identityType: String? = null,
        private val identityStatus: () -> Int = { 200 },
        private val concurrentRequests: Boolean = false,
        private val respond: (WireRequest) -> WireReply,
    ) : AutoCloseable {
        private val socket = ServerSocket().apply { bind(java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0)) }
        val url = "http://127.0.0.1:${socket.localPort}"
        val requests = CopyOnWriteArrayList<WireRequest>()
        val lookups = CopyOnWriteArrayList<WireRequest>()
        val identityRequests = CopyOnWriteArrayList<WireRequest>()
        private val executor = Executors.newSingleThreadExecutor()
        private val requestExecutor = Executors.newCachedThreadPool()
        private var closed = false
        init {
            executor.submit {
                while (!socket.isClosed) {
                    try {
                        val client = socket.accept()
                        if (concurrentRequests) requestExecutor.submit { client.use(::serve) }
                        else client.use(::serve)
                    } catch (_: Exception) { }
                }
            }
        }
        private fun serve(client: Socket) {
            client.soTimeout = 10_000
            val reader = client.getInputStream().bufferedReader(Charsets.US_ASCII)
            val line = checkNotNull(reader.readLine())
            val headers = generateSequence { reader.readLine()?.takeIf { it.isNotEmpty() } }.toList()
                .associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
            val request = WireRequest(line.split(' ')[1], headers)
            // The track's own read (spec §16.13: a download keeps its metadata) is answered here and
            // counted apart, so every transfer assertion still counts only the transfer's requests.
            val reply = if (identityType != null && request.path == "/rest/ping.view") {
                identityRequests += request
                val status = identityStatus()
                if (status == 200) WireReply(status, """{"subsonic-response":{"status":"ok","version":"1.16.1","type":"$identityType","serverVersion":"1.0.0"}}""".toByteArray(), contentType = "application/json")
                else WireReply(status, "temporarily unavailable".toByteArray(), contentType = "text/plain")
            } else if (identityType != null && request.path == "/.well-known/dulcet") {
                WireReply(200, """{"standard":"dulcet","server":{"instanceId":"fixture-instance"}}""".toByteArray(), contentType = "application/json")
            } else if (request.path.startsWith("/rest/getSong")) {
                lookups += request
                lookup(request)
            } else {
                requests += request
                respond(request)
            }
            val header = "HTTP/1.1 ${reply.code} Fixture\r\nContent-Type: ${reply.contentType}\r\n" +
                (if (reply.omitLength) "" else "Content-Length: ${reply.declaredLength}\r\n") + "Connection: close\r\n" +
                (reply.retryAfter?.let { "Retry-After: $it\r\n" } ?: "") +
                reply.headers.entries.joinToString("") { "${it.key}: ${it.value}\r\n" } + "\r\n"
            val output = client.getOutputStream()
            output.write(header.toByteArray(Charsets.US_ASCII))
            val pauseAt = reply.pauseAfter
            if (pauseAt == null) {
                output.write(reply.bytes); output.flush()
                return
            }
            output.write(reply.bytes, 0, pauseAt); output.flush()
            reply.pause()
            if (reply.resetAfterPause) {
                // A zero linger makes the close an RST: the client's next read fails, as on a dropped network.
                client.setSoLinger(true, 0)
                return
            }
            output.write(reply.bytes, pauseAt, STOP_CHUNK); output.flush()
            // The stopped executor closes its end; the rest may or may not find a reader.
            Thread.sleep(300)
            try { output.write(reply.bytes, pauseAt + STOP_CHUNK, reply.bytes.size - pauseAt - STOP_CHUNK); output.flush() }
            catch (_: java.io.IOException) { }
        }
        override fun close() {
            if (closed) return
            closed = true
            socket.close(); executor.shutdown(); requestExecutor.shutdown()
            check(executor.awaitTermination(15, TimeUnit.SECONDS)) { "Fixture server did not stop" }
            check(requestExecutor.awaitTermination(15, TimeUnit.SECONDS)) { "Fixture requests did not stop" }
        }
    }

    private companion object {
        const val GENUINE_FAULT = "a genuine failure on a current binding"
        const val TITLE = "Canary Title Read Online"

        /** `getSong`'s answer for [rawId]: the track's catalog metadata, as the server sends it. */
        fun songReply(rawId: String): WireReply = WireReply(200, ("""{"subsonic-response":{"status":"ok","version":"1.16.1",""" +
            """"song":{"id":"$rawId","title":"$TITLE","album":"Canary Album","albumId":"album:opaque","artist":"Canary Artist",""" +
            """"artistId":"artist:opaque","duration":3,"suffix":"wav","contentType":"audio/wav","coverArt":"cover:opaque"}}}""")
            .toByteArray(), contentType = "application/json")

        const val SERVER_ID = "provider:opaque"
        const val RAW_ID = "song:opaque-01HX"
        const val USER = "download-user"
        const val PASSWORD = "download-password"
        const val NOW = 1_800_000_000_000L
        const val STOP_AT = 16_384
        const val STOP_CHUNK = 1_024
        val AUDIO: ByteArray = "RIFF".toByteArray() + byteArrayOf(0x24, 0x70, 0, 0) + "WAVEfmt ".toByteArray() +
            ByteArray(40_000) { (it % 251).toByte() }
    }
}
