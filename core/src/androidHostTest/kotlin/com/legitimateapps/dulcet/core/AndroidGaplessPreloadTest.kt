package com.legitimateapps.dulcet.core

import android.content.Context
import android.media.AudioTrack
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAudioTrack
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [AndroidGaplessPreloadTest.PacedShadowAudioTrack::class])
@OptIn(ExperimentalCoroutinesApi::class)
class AndroidGaplessPreloadTest {
    @Before fun setUp() {
        val handler = Handler(Looper.getMainLooper())
        Dispatchers.setMain(object : MainCoroutineDispatcher() {
            override val immediate: MainCoroutineDispatcher get() = this
            override fun isDispatchNeeded(context: CoroutineContext) = Looper.myLooper() != handler.looper
            override fun dispatch(context: CoroutineContext, block: Runnable) { handler.post(block) }
        })
        RuntimeEnvironment.getApplication().getSharedPreferences("listening-session", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After fun tearDown() { Dispatchers.resetMain() }

    @Test fun realControllerPrefetchDoesNotTouchExoPlayerOffMainThread() {
        val workerErrors = CopyOnWriteArrayList<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> workerErrors += error }
        try {
            TestServer(mapOf("s1" to lowRateWave(200), "s2" to lowRateWave(24))).use { server ->
                Fixture(server.url).use { f ->
                    f.controller.setAutoplay(false); f.controller.setCrossfade(0)
                    f.controller.playQueue(listOf(track("s1", "alb-1", 200_000), track("s2", "alb-1", 24_000)),
                        0, AndroidQueueSource.Album, "Album", "alb-1")
                    awaitUntil(10_000L, { "s2Reqs=${server.requests("s2")} st=${f.exo().playbackState} pos=${f.exo().currentPosition} buf=${f.exo().bufferedPosition}" }) {
                        server.requests("s2") >= 1 && f.exo().mediaItemCount == 2
                    }
                    assertTrue(f.exo().bufferedPosition < f.exo().duration, "s1 must still be incomplete")
                    awaitUntil(10_000L, { "errors=$workerErrors" }) { f.prefetchComplete() || workerErrors.isNotEmpty() }
                    assertTrue(workerErrors.isEmpty(), "Worker crashed: $workerErrors")
                    assertTrue(f.prefetchComplete(), "s2 must finish reading ahead")
                }
            }
        } finally { Thread.setDefaultUncaughtExceptionHandler(previous) }
    }

    @Test fun prefetchFileLimitsBackoffPruningAndPostHandoverRecovery() {
        val small = lowRateWave(8); val big = lowRateWave(20); val busy = lowRateWave(8)
        val dir = Files.createTempDirectory("dulcet-prefetch-test").toFile()
        val stale = File(dir, "stale.tmp").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        try {
            TestServer(
                bodies = mapOf("small" to small, "big" to big, "busy" to busy),
                truncateFirst = mapOf("big" to 64 * 1024, "busy" to 32 * 1024),
                busyOnce = ConcurrentHashMap(mapOf("busy" to 2)),
            ).use { server ->
                Fixture(server.url).use { f ->
                    // Pruning + whole-song read + dead-spot survival
                    val rSmall = AndroidPrefetchPlaybackResource(f.http("small"), listOf(AudioContainer.Wav), false, dir, maxWholeBytes = 256 * 1024, beginningBytes = 64 * 1024)
                    assertNull(rSmall.prefetchOpening())
                    pruneStalePrefetchFiles(dir); assertFalse(stale.exists())
                    rSmall.setReadLimit(256 * 1024); rSmall.pump(); assertTrue(rSmall.isComplete)
                    server.rejectNew = true
                    val dsSmall = AndroidPlaybackDataSourceFactory(AudioContainer.Wav, rSmall).createDataSource()
                    dsSmall.open(DataSpec(Uri.parse("dulcet://resource")))
                    assertContentEquals(small, drain(dsSmall)); dsSmall.close(); rSmall.close(); server.rejectNew = false

                    // Backoff + 429 Retry-After without polling twice a second
                    val rateLimited = CopyOnWriteArrayList<DomainError.Server.Busy>()
                    val rBusy = AndroidPrefetchPlaybackResource(f.http("busy"), listOf(AudioContainer.Wav), false, dir,
                        onRateLimited = { rateLimited += it }, maxWholeBytes = 256 * 1024, beginningBytes = 64 * 1024)
                    assertNull(rBusy.prefetchOpening()); rBusy.setReadLimit(256 * 1024)
                    val busyPump = Thread { rBusy.pump() }.apply { start() }
                    awaitUntil(5_000L) { rateLimited.isNotEmpty() }
                    assertEquals(2.seconds, rateLimited.single().retryAfter)
                    Thread.sleep(600); assertEquals(2, server.requests("busy"))
                    busyPump.join(5_000); assertTrue(rBusy.isComplete); rBusy.close()

                    // Oversized cap + post-handover break + network back -> passthrough finishes song
                    val rBig = AndroidPrefetchPlaybackResource(f.http("big"), listOf(AudioContainer.Wav), false, dir, maxWholeBytes = 256 * 1024, beginningBytes = 64 * 1024)
                    assertNull(rBig.prefetchOpening()); rBig.setReadLimit(256 * 1024); rBig.pump(); assertFalse(rBig.isComplete)
                    server.rejectNew = true; rBig.markPromoted(128 * 1024); rBig.pump()
                    val factory = AndroidPlaybackDataSourceFactory(AudioContainer.Wav, rBig)
                    val first = factory.createDataSource(); first.open(DataSpec(Uri.parse("dulcet://resource")))
                    val got = ByteArrayOutputStream(); val buf = ByteArray(8192)
                    assertFailsWith<AndroidPlaybackIOException> {
                        while (true) { val n = first.read(buf, 0, buf.size); if (n == C.RESULT_END_OF_INPUT) break; got.write(buf, 0, n) }
                    }
                    first.close(); assertEquals(64 * 1024, got.size())
                    server.rejectNew = false
                    val retry = factory.createDataSource()
                    retry.open(DataSpec.Builder().setUri(Uri.parse("dulcet://resource")).setPosition(got.size().toLong()).build())
                    got.write(drain(retry)); retry.close(); rBig.close()
                    assertContentEquals(big, got.toByteArray())
                }
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun offlineBeforeGaplessTransitionAdvancesAndRecoversWhenServerReturns() {
        val events = CopyOnWriteArrayList<RecordedPlaybackEvent>()
        val s2TailGate = CountDownLatch(1)
        TestServer(mapOf("s1" to lowRateWave(36, 96_000, 2), "s2" to lowRateWave(32, 96_000, 2)),
            pauseAfterBytes = mapOf("s2" to (1024 * 1024 to s2TailGate))).use { server ->
            Fixture(server.url, onDelivery = { events += it }).use { f ->
                val c = f.controller; c.setAutoplay(false); c.setCrossfade(0)
                c.playQueue(listOf(track("s1", "alb-1", 36_000), track("s2", "alb-1", 32_000)), 0, AndroidQueueSource.Album, "Album", "alb-1")
                awaitUntil(10_000L, detail = { "items=${f.exo().mediaItemCount} idx=${c.state.value.currentIndex} pos=${f.exo().currentPosition} buf=${f.exo().bufferedPosition} sent=${server.bytesSent("s2")} np=${events.filterIsInstance<RecordedPlaybackEvent.NowPlaying>().map { it.itemId.rawId }} sub=${events.filterIsInstance<RecordedPlaybackEvent.SubmittedPlay>().map { it.itemId.rawId }}" }) {
                    f.exo().mediaItemCount == 2 && server.bytesSent("s2") >= 256 * 1024 &&
                        events.filterIsInstance<RecordedPlaybackEvent.SubmittedPlay>().size == 1
                }
                assertFalse(f.prefetchComplete())
                server.rejectNew = true; c.setNetworkAvailable(false); c.seek(35_600L)
                awaitUntil(10_000L, detail = { "idx=${c.state.value.currentIndex} phase=${c.state.value.phase} play=${c.state.value.playWhenReady} err=${c.state.value.error}" }) {
                    c.state.value.currentIndex == 1 && c.state.value.playWhenReady
                }
                assertNull(c.state.value.error)
                server.rejectNew = false; s2TailGate.countDown(); c.setNetworkAvailable(true)
                awaitUntil(10_000L, detail = { "idx=${c.state.value.currentIndex} pos=${f.exo().currentPosition} buf=${f.exo().bufferedPosition} state=${f.exo().playbackState} err=${c.state.value.error} sub=${events.filterIsInstance<RecordedPlaybackEvent.SubmittedPlay>().map { it.itemId.rawId }}" }) {
                    events.filterIsInstance<RecordedPlaybackEvent.SubmittedPlay>().size == 2 && c.state.value.playWhenReady
                }
                assertEquals(1, c.state.value.currentIndex)
                assertEquals(listOf("s1", "s2"), events.filterIsInstance<RecordedPlaybackEvent.NowPlaying>().map { it.itemId.rawId })
                assertEquals(listOf("s1", "s2"), events.filterIsInstance<RecordedPlaybackEvent.SubmittedPlay>().map { it.itemId.rawId })
            }
        }
    }

    @Test fun crossfadeNextOntoSameAlbumSongKeepsPlaying() {
        val a2Tail = CountDownLatch(1)
        TestServer(mapOf("a1" to lowRateWave(120), "a2" to lowRateWave(32), "b1" to lowRateWave(32)),
            pauseAfterBytes = mapOf("a2" to (32 * 1024 to a2Tail))).use { server ->
            Fixture(server.url).use { f ->
                val c = f.controller; c.setAutoplay(false); c.setCrossfade(4)
                c.playQueue(listOf(track("a1", "alb-1", 120_000), track("a2", "alb-1", 32_000), track("b1", "alb-2", 32_000)),
                    0, AndroidQueueSource.Playlist, "Mix", "pl-1")
                awaitUntil(10_000L, { "items=${f.exo().mediaItemCount} pos=${f.exo().currentPosition} idx=${c.state.value.currentIndex}" }) {
                    f.exo().mediaItemCount == 2 && f.exo().currentPosition >= 500L
                }
                c.next(); a2Tail.countDown()
                awaitUntil(10_000L, { "idx=${c.state.value.currentIndex} pos=${f.exo().currentPosition} state=${f.exo().playbackState} err=${c.state.value.error}" }) {
                    c.state.value.currentIndex == 1 && f.exo().playbackState == Player.STATE_READY && f.exo().currentPosition >= 3_000L
                }
                assertEquals(1, c.state.value.currentIndex); assertTrue(c.state.value.playWhenReady); assertNull(c.state.value.error)
            }
        }
    }

    @Test fun offlineFailureWithPreparedNextSkipsToDownloadedSong() {
        val dir = Files.createTempDirectory("dulcet-offline-skip").toFile()
        val s3File = File(dir, "s3.wav").apply { writeBytes(lowRateWave(20)) }
        val localSource = AndroidLocalPlaybackSource { rawId ->
            if (rawId == "s3") LocalPlaybackPlan(DownloadId("dl-s3"), DownloadIdentity("provider", "s3", "orig"), AudioContainer.Wav, s3File.length(), s3File.absolutePath) else null
        }
        try {
            // Held back: a next song that is here whole plays, and rightly.
            val s2Tail = CountDownLatch(1)
            TestServer(mapOf("s1" to lowRateWave(200), "s2" to lowRateWave(20)), pauseAfterBytes = mapOf("s2" to (32 * 1024 to s2Tail))).use { server ->
                Fixture(server.url, localPlans = localSource).use { f ->
                    val c = f.controller; c.setAutoplay(false); c.setCrossfade(0)
                    c.playQueue(listOf(track("s1", "alb-1", 200_000), track("s2", "alb-1", 20_000), track("s3", "alb-1", 20_000)),
                        0, AndroidQueueSource.Album, "Album", "alb-1")
                    awaitUntil(10_000L, { "items=${f.exo().mediaItemCount} st=${f.exo().playbackState} pos=${f.exo().currentPosition} buf=${f.exo().bufferedPosition} s2=${server.requests("s2")}" }) {
                        f.exo().mediaItemCount == 2 && server.requests("s2") >= 1
                    }
                    assertTrue(f.exo().bufferedPosition < f.exo().duration, "s1 must be only partly loaded")
                    server.rejectNew = true; s2Tail.countDown(); c.setNetworkAvailable(false); c.seek(180_000L)
                    awaitUntil(15_000L, { "idx=${c.state.value.currentIndex} dl=${c.state.value.playingDownload} play=${c.state.value.playWhenReady} phase=${c.state.value.phase} exo=${f.exo().playbackState} err=${c.state.value.error}" }) {
                        c.state.value.currentIndex == 0 && c.state.value.phase == "Buffering" &&
                            c.state.value.playWhenReady && f.exo().playbackState == Player.STATE_IDLE
                    }
                    assertEquals(0, c.state.value.currentIndex); assertNull(c.state.value.error)
                    c.next()
                    awaitUntil(15_000L, { "idx=${c.state.value.currentIndex} dl=${c.state.value.playingDownload} play=${c.state.value.playWhenReady} phase=${c.state.value.phase} err=${c.state.value.error}" }) {
                        c.state.value.currentIndex == 2 && c.state.value.playingDownload && c.state.value.playWhenReady
                    }
                    assertEquals(2, c.state.value.currentIndex); assertTrue(c.state.value.playingDownload); assertTrue(c.state.value.playWhenReady)
                }
            }
        } finally { dir.deleteRecursively() }
    }

    private class Fixture(
        baseUrl: String,
        onDelivery: (RecordedPlaybackEvent) -> Unit = {},
        localPlans: AndroidLocalPlaybackSource? = null,
    ) : AutoCloseable {
        private val context = RuntimeEnvironment.getApplication()
        private val dbName = "gapless-${UUID.randomUUID()}.db"
        val store = DulcetDatabaseStore.open(DulcetDriverFactory(context, dbName).createDriver())
        val controller = AndroidPlaybackController(
            context, PlaybackEndpointAccount("provider", baseUrl, "fixture", "fixture", true),
            AndroidPlaybackControllerBoundaries(
                store = store, player = null, prepareSource = null, loadSong = ::songJson, localPlans = localPlans,
                resolve = { r ->
                    PlaybackResolutionResult.Resolved(RemotePlaybackWirePlan(
                        r.playbackSessionId, r.attemptId, r.itemId, PlaybackDeliveryPath.Legacy,
                        PlaybackDeliveryProtocol.HttpProgressive, r.legacyPreference.format ?: AudioContainer.Wav,
                        PlaybackWireTranscodeDecision.LegacyHint(r.legacyPreference.format, r.legacyPreference.maxBitRateKbps),
                        endpoint = "stream", parameters = mapOf("id" to r.itemId.rawId), resolutionRequest = r,
                    ))
                },
                enqueueDelivery = onDelivery,
            ),
        )

        fun exo(): ExoPlayer = (AndroidPlaybackController::class.java.getDeclaredField("engine")
            .apply { isAccessible = true }.get(controller) as AndroidMedia3Engine).player as ExoPlayer

        fun http(id: String): AndroidPlaybackResource {
            val base = playbackPlan(session = "s:$id", attempt = "a:$id", container = AudioContainer.Wav)
            val item = ProviderItemId("provider", id)
            return controller.httpPlaybackResource(RemotePlaybackWirePlan(
                base.playbackSessionId, base.attemptId, item, base.path, base.deliveryProtocol, base.expectedContainer,
                base.transcode, null, "stream", mapOf("id" to id), base.resolutionRequest.copy(itemId = item),
            ))
        }

        fun prefetchComplete(): Boolean {
            val id = AndroidPlaybackController::class.java.getDeclaredField("preloadAttempt")
                .apply { isAccessible = true }.get(controller) as? AttemptId ?: return false
            @Suppress("UNCHECKED_CAST")
            val map = AndroidPlaybackController::class.java.getDeclaredField("prefetchResources")
                .apply { isAccessible = true }.get(controller) as Map<AttemptId, AndroidPrefetchPlaybackResource>
            return map[id]?.isComplete == true
        }

        override fun close() { controller.close(); store.close(); context.deleteDatabase(dbName) }
    }

    private class TestServer(
        private val bodies: Map<String, ByteArray>,
        private val pauseAfterBytes: Map<String, Pair<Int, CountDownLatch>> = emptyMap(),
        private val truncateFirst: Map<String, Int> = emptyMap(),
        private val busyOnce: ConcurrentHashMap<String, Int> = ConcurrentHashMap(),
    ) : AutoCloseable {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val pool = Executors.newCachedThreadPool()
        @Volatile private var closed = false; @Volatile var rejectNew = false
        private val reqCounts = ConcurrentHashMap<String, AtomicInteger>()
        private val sentCounts = ConcurrentHashMap<String, AtomicInteger>()
        val url: String = "http://127.0.0.1:${server.localPort}"

        init { pool.submit { while (!closed) { val s = try { server.accept() } catch (_: Exception) { break }; pool.submit { handle(s) } } } }

        fun requests(id: String): Int = reqCounts[id]?.get() ?: 0
        fun bytesSent(id: String): Int = sentCounts[id]?.get() ?: 0

        private fun handle(socket: java.net.Socket) {
            socket.use { s ->
                if (rejectNew) return
                val reader = s.getInputStream().bufferedReader()
                val target = reader.readLine()?.split(" ")?.getOrNull(1) ?: return
                var range: String? = null
                while (true) {
                    val line = reader.readLine() ?: break; if (line.isEmpty()) break
                    if (line.startsWith("Range:", ignoreCase = true)) range = line.substringAfter(":").trim()
                }
                val id = Uri.parse("http://localhost$target").getQueryParameter("id").orEmpty()
                val body = bodies[id] ?: return
                val reqNo = reqCounts.computeIfAbsent(id) { AtomicInteger() }.incrementAndGet()
                val out = s.getOutputStream()
                if (reqNo > 1) busyOnce.remove(id)?.let { retryAfter ->
                    out.write("HTTP/1.1 429 Too Many Requests\r\nRetry-After: $retryAfter\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush(); return
                }
                val match = range?.let { Regex("bytes=([0-9]+)-([0-9]*)").matchEntire(it) }
                val start = match?.groupValues?.get(1)?.toInt()?.coerceIn(0, body.lastIndex) ?: 0
                val end = match?.groupValues?.get(2)?.toIntOrNull()?.coerceAtMost(body.lastIndex) ?: body.lastIndex
                val header = if (match != null) "HTTP/1.1 206 Partial Content\r\nContent-Type: audio/wav\r\nAccept-Ranges: bytes\r\nContent-Range: bytes $start-$end/${body.size}\r\nContent-Length: ${end - start + 1}\r\nConnection: close\r\n\r\n"
                else "HTTP/1.1 200 OK\r\nContent-Type: audio/wav\r\nAccept-Ranges: bytes\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                out.write(header.toByteArray()); out.flush()
                val cut = if (reqNo == 1) truncateFirst[id] else null; val pause = pauseAfterBytes[id]
                var cursor = start; val sent = sentCounts.computeIfAbsent(id) { AtomicInteger() }
                while (cursor <= end && !closed) {
                    if (cut != null && cursor - start >= cut) break
                    if (pause != null && cursor - start >= pause.first) { pause.second.await(10, TimeUnit.SECONDS); if (rejectNew) break }
                    val step = minOf(16_384, end - cursor + 1, cut?.let { (start + it - cursor).coerceAtLeast(1) } ?: Int.MAX_VALUE)
                    out.write(body, cursor, step); out.flush(); cursor += step; sent.addAndGet(step)
                }
            }
        }

        override fun close() {
            if (closed) return; closed = true
            pauseAfterBytes.values.forEach { it.second.countDown() }
            runCatching { server.close() }; pool.shutdownNow()
        }
    }

    /**
     * Simulates hardware AudioTrack non-blocking backpressure (~8x real time): ShadowAudioTrack
     * otherwise accepts infinite PCM in a single ExoPlayer doSomeWork() drain, starving SampleQueue
     * into STATE_BUFFERING and jumping past the scrobble accumulator's per-sample delta cap.
     */
    @Implements(AudioTrack::class)
    class PacedShadowAudioTrack : ShadowAudioTrack() {
        @RealObject private lateinit var realTrack: AudioTrack
        private var nextDueNs = 0L

        @Implementation
        fun write(audioData: ByteBuffer, sizeInBytes: Int, writeMode: Int): Int {
            if (writeMode == AudioTrack.WRITE_NON_BLOCKING && sizeInBytes > 0) {
                val now = System.nanoTime()
                if (now < nextDueNs) return 0
                val byteRate = realTrack.sampleRate.coerceAtLeast(8_000).toLong() *
                    realTrack.channelCount.coerceAtLeast(1) * 2L
                val writeNs = sizeInBytes.toLong() * 1_000_000_000L / byteRate / 8L
                nextDueNs = maxOf(now - 20_000_000L, nextDueNs) + writeNs
            }
            return Shadow.directlyOn(
                realTrack, AudioTrack::class.java, "write",
                ClassParameter.from(ByteBuffer::class.java, audioData),
                ClassParameter.from(Int::class.javaPrimitiveType!!, sizeInBytes),
                ClassParameter.from(Int::class.javaPrimitiveType!!, writeMode),
            )
        }
    }

    private fun awaitUntil(timeoutMs: Long = 5_000L, detail: () -> String = { "" }, stepMs: Long = 50L, sleepMs: Long = 5L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(stepMs))
            if (predicate()) return
            Thread.sleep(sleepMs)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(predicate(), "Timed out: ${detail()}")
    }

    private fun drain(ds: androidx.media3.datasource.DataSource): ByteArray {
        val out = ByteArrayOutputStream(); val buf = ByteArray(8192)
        while (true) { val n = ds.read(buf, 0, buf.size); if (n == C.RESULT_END_OF_INPUT) break; out.write(buf, 0, n) }
        return out.toByteArray()
    }

    private companion object {
        fun track(id: String, album: String, durationMs: Long) =
            AndroidTrack("provider", id, "Song $id", albumRawId = album, durationMilliseconds = durationMs)

        fun songJson(id: String) = AuthenticatedEndpointResponse(
            200, """{"subsonic-response":{"status":"ok","song":{"id":"$id","title":"Song $id","duration":32,"suffix":"wav"}}}""".toByteArray(),
            "<redacted-url>", AuthenticatedEndpointResponseHeaders("application/json", null, null, null, null),
            RequestTrace.observed("getSong", "GET", "<redacted-url>", AuthenticationLocation.None,
                emptySet(), emptySet(), emptySet(), AccountConnectionContract.protocolVersion, null),
        )

        fun lowRateWave(seconds: Int, sampleRate: Int = 8_000, channels: Int = 1): ByteArray {
            val blockAlign = channels * 2
            val byteRate = sampleRate * blockAlign
            val data = seconds * byteRate
            val buf = ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN)
            buf.put("RIFF".toByteArray()); buf.putInt(36 + data); buf.put("WAVE".toByteArray())
            buf.put("fmt ".toByteArray()); buf.putInt(16); buf.putShort(1); buf.putShort(channels.toShort())
            buf.putInt(sampleRate); buf.putInt(byteRate); buf.putShort(blockAlign.toShort()); buf.putShort(16)
            buf.put("data".toByteArray()); buf.putInt(data)
            return buf.array()
        }
    }
}
