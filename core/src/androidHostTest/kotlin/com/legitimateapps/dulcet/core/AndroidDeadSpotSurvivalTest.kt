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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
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
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [AndroidDeadSpotSurvivalTest.PacedShadowAudioTrack::class])
@OptIn(ExperimentalCoroutinesApi::class)
class AndroidDeadSpotSurvivalTest {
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

    /**
     * (1) An original song cut twice in mid-body and once left silent continues at the exact byte
     * with If-Range, delivers bit-exact bytes, stays in one attempt/session, and submits one play.
     */
    @Test fun originalCutTwiceAndOnceSilentPlaysOnWithRightBytesAndOneReport() {
        val body = waveWithPattern(seconds = 36)
        val silentGate = CountDownLatch(1)
        try {
            // Bit-exact byte proof through the real DataSource + HttpPlaybackResource against the fault script.
            FaultServer(mapOf("s1" to body)).use { server ->
                server.script("s1", Fault.CutAfter(65_536), Fault.CutAfter(65_536), Fault.SilentAfter(32_768, silentGate), Fault.Complete)
                Fixture(server.url).use { f ->
                    val plan = f.remotePlan("s1")
                    val ds = AndroidPlaybackDataSourceFactory(plan, f.controller.httpPlaybackResource(plan)).createDataSource()
                    val got = ByteArrayOutputStream()
                    val reader = Thread {
                        try {
                            ds.open(DataSpec(Uri.parse("dulcet://resource")))
                            val buf = ByteArray(8_192)
                            while (true) {
                                val n = ds.read(buf, 0, buf.size)
                                if (n == C.RESULT_END_OF_INPUT) break
                                got.write(buf, 0, n)
                            }
                        } finally { ds.close() }
                    }.apply { start() }
                    awaitUntil(15_000L, { "got=${got.size()} reqs=${server.streamReqs("s1")}" }) { !reader.isAlive }
                    assertContentEquals(body, got.toByteArray(), "Resumed stream must match original bytes bit-for-bit")
                    val reqs = server.streamReqs("s1")
                    assertEquals(4, reqs.size, "Expected initial + 2 cut resumes + 1 silent hedge: $reqs")
                    val last = body.lastIndex
                    assertEquals(listOf(null, "bytes=65536-$last", "bytes=131072-$last", "bytes=163840-$last"), reqs.map { it.range })
                    assertEquals(listOf(null, "\"etag-s1\"", "\"etag-s1\"", "\"etag-s1\""), reqs.map { it.ifRange })
                }
            }
            // Real controller + real ExoPlayer playback to natural end with one scrobble report.
            val events = CopyOnWriteArrayList<RecordedPlaybackEvent>()
            val playerSilentGate = CountDownLatch(1)
            try {
                FaultServer(mapOf("s1" to body)).use { server ->
                    server.script("s1", Fault.CutAfter(65_536), Fault.CutAfter(65_536), Fault.SilentAfter(32_768, playerSilentGate), Fault.Complete)
                    Fixture(server.url, onDelivery = { events += it }).use { f ->
                        val c = f.controller; c.setAutoplay(false); c.setCrossfade(0)
                        c.playQueue(listOf(track("s1", 36_000)), 0, AndroidQueueSource.Album, "Album", "alb-1")
                        awaitUntil(15_000L, { "state=${c.state.value} reqs=${server.streamReqs("s1")}" }) {
                            c.state.value.playbackSessionId != null && c.state.value.attemptId != null
                        }
                        val firstSession = c.state.value.playbackSessionId
                        val firstAttempt = c.state.value.attemptId
                        awaitUntil(20_000L, { "phase=${c.state.value.phase} pos=${f.exo().currentPosition} consumed=${c.state.value.validatedBytesConsumed} err=${c.state.value.error} reqs=${server.streamReqs("s1")} sub=${events.filterIsInstance<RecordedPlaybackEvent.SubmittedPlay>()}" }) {
                            events.filterIsInstance<RecordedPlaybackEvent.SubmittedPlay>().isNotEmpty() &&
                                c.state.value.validatedBytesConsumed >= body.size.toLong()
                        }
                        assertEquals(firstSession, c.state.value.playbackSessionId)
                        assertEquals(firstAttempt, c.state.value.attemptId, "Mid-body cuts and silence must stay in one attempt")
                        assertNull(c.state.value.error)
                        assertEquals(body.size.toLong(), c.state.value.validatedBytesConsumed)
                        assertEquals(listOf("s1"), events.filterIsInstance<RecordedPlaybackEvent.SubmittedPlay>().map { it.itemId.rawId })
                        assertTrue(server.streamReqs("s1").size >= 4)
                        assertTrue(server.streamReqs("s1").drop(1).all { it.ifRange == "\"etag-s1\"" })
                    }
                }
            } finally { playerSilentGate.countDown() }
        } finally { silentGate.countDown() }
    }

    /**
     * (2) The server goes away longer than the buffer, then returns: same song, same place, shown
     * as waiting and not an error, and playback goes on promptly after notifyServerAvailable(true).
     */
    @Test fun serverAwayLongerThanBufferWaitsThenResumesPromptlyAfterNotifyServerAvailable() {
        val body = waveWithPattern(seconds = 36, sampleRate = 96_000, channels = 2)
        // Part A: original stream with ETag — buffer runs dry, waits in DataSource, wakes on notifyServerAvailable.
        FaultServer(mapOf("s1" to body)).use { server ->
            val cutGateA = CountDownLatch(1)
            server.script("s1", Fault.PauseThenCutAndRefuse(1_200_000, cutGateA), Fault.Complete) // ~3.1 s of 96kHz stereo PCM
            try {
                Fixture(server.url).use { f ->
                    val c = f.controller; c.setAutoplay(false); c.setCrossfade(0)
                    c.playQueue(listOf(track("s1", 36_000)), 0, AndroidQueueSource.Album, "Album", "alb-1")
                    awaitUntil(10_000L, { "reqs=${server.streamReqs("s1")} pos=${f.exo().currentPosition} phase=${c.state.value.phase}" }) {
                        c.state.value.phase == "Progressing" && f.exo().currentPosition >= 1_000L
                    }
                    val session = c.state.value.playbackSessionId
                    cutGateA.countDown()
                    // Let the ~3 s buffer play dry while the server refuses connection attempts.
                    awaitUntil(15_000L, { "phase=${c.state.value.phase} exoState=${f.exo().playbackState} pos=${f.exo().currentPosition} refused=${server.refused.get()} err=${c.state.value.error}" }) {
                        c.state.value.phase == "Buffering" && f.exo().currentPosition >= 2_000L && server.refused.get() >= 2
                    }
                    val stalledPos = f.exo().currentPosition
                    assertNull(c.state.value.error, "Waiting must not show an error")
                    assertTrue(c.state.value.playWhenReady)
                    assertEquals(0, c.state.value.currentIndex)
                    val beforeWake = System.currentTimeMillis()
                    server.refuseConnections = false
                    AndroidPlaybackController.notifyServerAvailable(OWNER, true)
                    awaitUntil(10_000L, { "phase=${c.state.value.phase} pos=${f.exo().currentPosition} stalled=$stalledPos err=${c.state.value.error}" }) {
                        f.exo().currentPosition >= stalledPos + 1_500L && c.state.value.error == null
                    }
                    val wakeLatencyMs = System.currentTimeMillis() - beforeWake
                    assertTrue(wakeLatencyMs < 3_000L, "Expected prompt resume after notifyServerAvailable, took ${wakeLatencyMs}ms")
                    assertEquals(session, c.state.value.playbackSessionId)
                    assertEquals(0, c.state.value.currentIndex)
                }
            } finally { cutGateA.countDown() }
        }
        // Part B: stream without ETag (live transcode / controller route recovery) — waits as Buffering, wakes on notifyServerAvailable.
        FaultServer(mapOf("s1" to body), sendEtag = false).use { server ->
            val cutGateB = CountDownLatch(1)
            server.script("s1", Fault.PauseThenCutAndRefuse(1_200_000, cutGateB), Fault.Complete)
            try {
                Fixture(server.url).use { f ->
                    val c = f.controller; c.setAutoplay(false); c.setCrossfade(0)
                    c.playQueue(listOf(track("s1", 36_000)), 0, AndroidQueueSource.Album, "Album", "alb-1")
                    awaitUntil(10_000L, { "pos=${f.exo().currentPosition} phase=${c.state.value.phase}" }) {
                        c.state.value.phase == "Progressing" && f.exo().currentPosition >= 1_000L
                    }
                    val session = c.state.value.playbackSessionId
                    cutGateB.countDown()
                    // Wait until the buffer dries up and controller route recovery is holding the song in backoff.
                    awaitUntil(15_000L, { "phase=${c.state.value.phase} exoState=${f.exo().playbackState} pos=${c.state.value.positionMilliseconds} err=${c.state.value.error} play=${c.state.value.playWhenReady}" }) {
                        c.state.value.phase == "Buffering" && f.exo().playbackState == Player.STATE_IDLE
                    }
                    val heldPos = c.state.value.positionMilliseconds
                    assertTrue(heldPos >= 1_000L, "Confirmed position must be kept while waiting: $heldPos")
                    assertNull(c.state.value.error, "Waiting in route recovery must not show an error")
                    assertTrue(c.state.value.playWhenReady)
                    assertEquals(0, c.state.value.currentIndex)
                    val beforeWake = System.currentTimeMillis()
                    server.refuseConnections = false
                    AndroidPlaybackController.notifyServerAvailable(OWNER, true)
                    awaitUntil(10_000L, { "phase=${c.state.value.phase} pos=${f.exo().currentPosition} held=$heldPos err=${c.state.value.error}" }) {
                        c.state.value.phase == "Progressing" && f.exo().currentPosition >= heldPos
                    }
                    val wakeLatencyMs = System.currentTimeMillis() - beforeWake
                    assertTrue(wakeLatencyMs < 3_000L, "Expected prompt route-recovery wake, took ${wakeLatencyMs}ms")
                    assertEquals(session, c.state.value.playbackSessionId)
                    assertEquals(0, c.state.value.currentIndex)
                }
            } finally { cutGateB.countDown() }
        }
    }

    /**
     * (3) Pressing Next twice without a line moves to the right song and waits without ending the
     * queue; when the line returns, only that song is asked from the server.
     */
    @Test fun nextTwiceWithoutALineLandsOnRightSongAndAsksOnlyForIt() {
        val bodies = mapOf("s1" to waveWithPattern(seconds = 60, sampleRate = 96_000, channels = 2),
            "s2" to waveWithPattern(seconds = 20), "s3" to waveWithPattern(seconds = 20))
        val s1Hold = CountDownLatch(1)
        val suspendingLocal = object : AndroidLocalPlaybackSource {
            override fun isLocallyPlayable(rawId: String) = false
            override suspend fun localPlan(rawId: String): LocalPlaybackPlan? = withContext(Dispatchers.IO) { null }
        }
        try {
            FaultServer(bodies).use { server ->
                // Hold s1 after 64 KB so preload never starts for s2 before the line drops.
                server.script("s1", Fault.SilentAfter(65_536, s1Hold))
                Fixture(server.url, localPlans = suspendingLocal).use { f ->
                    val c = f.controller; c.setAutoplay(false); c.setCrossfade(0)
                    c.playQueue(listOf(track("s1", 60_000), track("s2", 20_000), track("s3", 20_000)),
                        0, AndroidQueueSource.Album, "Album", "alb-1")
                    awaitUntil(10_000L, { "phase=${c.state.value.phase} reqs=${server.streamReqs("s1")}" }) {
                        server.streamReqs("s1").isNotEmpty() && c.state.value.hasSession
                    }
                    assertEquals(0, server.allRequests("s2"), "Control: s2 must not have been preloaded yet")
                    server.refuseConnections = true
                    c.setNetworkAvailable(false)
                    c.next()
                    c.next()
                    awaitUntil(5_000L, { "state=${c.state.value}" }) {
                        c.state.value.currentIndex == 2 && c.state.value.phase == "Buffering"
                    }
                    val waiting = c.state.value
                    assertTrue(waiting.hasSession, "Queue must not end when pressing Next offline")
                    assertEquals(2, waiting.currentIndex, "Two presses of Next must land on s3")
                    assertEquals("Buffering", waiting.phase)
                    assertNull(waiting.error)
                    assertTrue(waiting.playWhenReady)
                    assertEquals(0, server.allRequests("s2"), "Offline Next must not request skipped s2")
                    assertEquals(0, server.allRequests("s3"), "Offline Next must not hit the wire for s3 while offline")

                    server.refuseConnections = false
                    c.setNetworkAvailable(true)
                    awaitUntil(10_000L, { "idx=${c.state.value.currentIndex} phase=${c.state.value.phase} err=${c.state.value.error} s2=${server.allRequests("s2")} s3=${server.allRequests("s3")}" }) {
                        c.state.value.currentIndex == 2 && c.state.value.phase == "Progressing"
                    }
                    assertEquals(0, server.allRequests("s2"), "Intermediate s2 must never be asked from the server")
                    assertTrue(server.streamReqs("s3").isNotEmpty(), "Target s3 must be streamed and played")
                    assertNull(c.state.value.error)
                }
            }
        } finally { s1Hold.countDown() }
    }

    /**
     * (4) A beside request that finished reading its prefix before the primary delivered the next
     * chunk must never install itself at the stale byte offset and duplicate bytes to the decoder.
     */
    @Test fun staleBesidePastPrefixReadNeverDuplicatesBytesAfterPrimaryAdvances() {
        val body = waveWithPattern(seconds = 8)
        val primaryParked = CountDownLatch(1)
        val primaryResume = CountDownLatch(1)
        val primaryFinish = CountDownLatch(1)
        val besidePastRead = CountDownLatch(1)
        val besideRelease = CountDownLatch(1)
        val besideClosedTwice = CountDownLatch(2)
        val opens = AtomicInteger()
        val resource = object : AndroidPlaybackResource {
            override fun open(position: Long, length: Long): AndroidPlaybackResponse = open(position, length, null)
            override fun open(position: Long, length: Long, ifRange: String?): AndroidPlaybackResponse {
                val n = opens.incrementAndGet()
                val headers = if (position == 0L)
                    AuthenticatedEndpointResponseHeaders("audio/wav", PlaybackContentLength.Exact(body.size.toLong()),
                        null, "bytes", null, etag = "\"etag-hedge\"")
                else
                    AuthenticatedEndpointResponseHeaders("audio/wav", PlaybackContentLength.Exact(body.size - position),
                        null, "bytes", "bytes $position-${body.lastIndex}/${body.size}", etag = "\"etag-hedge\"")
                if (n == 1) {
                    var pos = 0
                    val stream = object : java.io.InputStream() {
                        override fun read(): Int = if (pos >= body.size) -1 else body[pos++].toInt() and 255
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (pos >= body.size) return -1
                            if (pos == 8_192) { primaryParked.countDown(); primaryResume.await(15, TimeUnit.SECONDS) }
                            if (pos == 24_576) primaryFinish.await(15, TimeUnit.SECONDS)
                            val cap = when { pos < 8_192 -> 8_192 - pos; pos < 24_576 -> 24_576 - pos; else -> body.size - pos }
                            val take = minOf(len, cap)
                            body.copyInto(b, off, pos, pos + take); pos += take
                            return take
                        }
                    }
                    return AndroidPlaybackResponse(200, headers, stream) {}
                }
                val authCalls = AtomicInteger()
                val slice = body.copyOfRange(position.toInt(), body.size)
                return AndroidPlaybackResponse(206, headers, java.io.ByteArrayInputStream(slice), {
                    if (authCalls.incrementAndGet() == 2) {
                        besidePastRead.countDown()
                        besideRelease.await(15, TimeUnit.SECONDS)
                    }
                }) { besideClosedTwice.countDown() }
            }
        }
        val base = playbackPlan(session = "s:hedge", attempt = "a:hedge", container = AudioContainer.Wav)
        val factory = AndroidPlaybackDataSourceFactory(base, resource)
        val ds = factory.createDataSource()
        val got = ByteArrayOutputStream()
        val delivered = AtomicInteger()
        val reader = Thread {
            try {
                ds.open(DataSpec(Uri.parse("dulcet://resource")))
                val buf = ByteArray(8_192)
                while (true) {
                    val n = ds.read(buf, 0, buf.size)
                    if (n == C.RESULT_END_OF_INPUT) break
                    got.write(buf, 0, n); delivered.addAndGet(n)
                }
            } finally { ds.close() }
        }
        try {
            reader.start()
            assertTrue(primaryParked.await(5, TimeUnit.SECONDS), "Primary must park after prefix")
            Thread.sleep(1_100)
            factory.wakeRetries(topologyChanged = false)
            assertTrue(besidePastRead.await(5, TimeUnit.SECONDS), "Beside must reach post-prefix gate")
            primaryResume.countDown()
            val deadline = System.currentTimeMillis() + 5_000L
            while (delivered.get() < 24_576 && System.currentTimeMillis() < deadline) Thread.sleep(10)
            assertTrue(delivered.get() >= 24_576, "Primary must advance past the beside byte offset")
            besideRelease.countDown()
            assertTrue(besideClosedTwice.await(5, TimeUnit.SECONDS), "Stale beside must be discarded instead of winning")
            primaryFinish.countDown()
            reader.join(5_000)
            assertFalse(reader.isAlive)
            assertContentEquals(body, got.toByteArray(), "Stale beside must never duplicate bytes")
        } finally {
            primaryResume.countDown(); primaryFinish.countDown(); besideRelease.countDown()
        }
    }

    /**
     * (5) Passing a scrobble point in a dead spot triggers real ServerIdentityGate validation
     * against the unreachable server; the already-verified account stays open (no false reconnect
     * prompt), and Next plays cleanly once the line returns.
     */
    @Test fun scrobblePointInDeadSpotKeepsContactOpenAndPlaysNextWhenLineReturns() {
        // 26 s WAV at 8 kHz mono (16 KB/s): 13 s scrobble threshold; 232 KB = 14.5 s buffered (< 15 s headroom, > 20 s left).
        val bodies = mapOf("s1" to waveWithPattern(seconds = 26), "s2" to waveWithPattern(seconds = 20))
        val cutGate = CountDownLatch(1)
        try {
            FaultServer(bodies).use { server ->
                server.script("s1", Fault.PauseThenCutAndRefuse(232_000, cutGate), Fault.Complete)
                Fixture(server.url, onDelivery = null).use { f ->
                    val c = f.controller; c.setAutoplay(false); c.setCrossfade(0)
                    c.playQueue(listOf(track("s1", 26_000), track("s2", 20_000)),
                        0, AndroidQueueSource.Album, "Album", "alb-1")
                    awaitUntil(10_000L, { "pos=${f.exo().currentPosition} buf=${f.exo().bufferedPosition}" }) {
                        f.exo().bufferedPosition >= 14_000L && f.exo().currentPosition >= 1_000L
                    }
                    assertTrue(f.exo().currentPosition < 5_000L, "Control: offline before 13 s scrobble threshold and 20 s preload window")
                    assertEquals(0, server.allRequests("s2"), "Control: s2 must not have been preloaded")
                    server.refuseConnections = true
                    cutGate.countDown()
                    // Play past the 13 s scrobble point while offline so the real outbox worker runs validate().
                    awaitUntil(15_000L, { "pos=${f.exo().currentPosition} refused=${server.refused.get()} verified=${AndroidServerIdentity.isVerified(OWNER)} reconnect=${c.state.value.needsReconnect}" }) {
                        f.exo().currentPosition >= 13_500L && server.refused.get() >= 2
                    }
                    runBlocking { AndroidServerIdentity.awaitValidation(OWNER) }
                    assertTrue(AndroidServerIdentity.isVerified(OWNER), "Unreachable validation must not revoke verified contact")
                    assertTrue(f.serverContact.isOpen(), "Server contact must stay open across a dead spot")
                    assertFalse(c.state.value.needsReconnect)

                    c.next()
                    awaitUntil(5_000L, { "state=${c.state.value}" }) {
                        c.state.value.currentIndex == 1 && c.state.value.phase == "Buffering"
                    }
                    assertFalse(c.state.value.needsReconnect, "Next in a dead spot must wait without asking to reconnect")
                    assertNull(c.state.value.error)

                    server.refuseConnections = false
                    AndroidPlaybackController.notifyServerAvailable(OWNER, true)
                    awaitUntil(10_000L, { "idx=${c.state.value.currentIndex} phase=${c.state.value.phase} reconnect=${c.state.value.needsReconnect} err=${c.state.value.error}" }) {
                        c.state.value.currentIndex == 1 && c.state.value.phase == "Progressing"
                    }
                    assertFalse(c.state.value.needsReconnect)
                    assertNull(c.state.value.error)
                    assertTrue(server.streamReqs("s2").isNotEmpty())
                }
            }
        } finally { cutGate.countDown() }
    }

    private sealed interface Fault {
        data class CutAfter(val bytes: Int) : Fault
        data class SilentAfter(val bytes: Int, val release: CountDownLatch) : Fault
        data class PauseThenCutAndRefuse(val bytes: Int, val release: CountDownLatch) : Fault
        data object Complete : Fault
    }

    private data class StreamReq(val range: String?, val ifRange: String?)

    private class FaultServer(
        private val bodies: Map<String, ByteArray>,
        private val sendEtag: Boolean = true,
    ) : AutoCloseable {
        private val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        private val pool = Executors.newCachedThreadPool()
        @Volatile private var closed = false
        @Volatile var refuseConnections = false
        val refused = AtomicInteger()
        private val scripts = ConcurrentHashMap<String, ConcurrentLinkedQueue<Fault>>()
        private val streamRequests = ConcurrentHashMap<String, CopyOnWriteArrayList<StreamReq>>()
        private val songRequests = ConcurrentHashMap<String, AtomicInteger>()
        val url: String = "http://127.0.0.1:${server.localPort}"

        init {
            pool.submit {
                while (!closed) {
                    val s = try { server.accept() } catch (_: Exception) { break }
                    pool.submit { handle(s) }
                }
            }
        }

        fun script(id: String, vararg faults: Fault) {
            scripts[id] = ConcurrentLinkedQueue(faults.toList())
        }

        fun streamReqs(id: String): List<StreamReq> = streamRequests[id]?.toList().orEmpty()
        fun allRequests(id: String): Int = (songRequests[id]?.get() ?: 0) + streamReqs(id).size

        private fun handle(socket: Socket) {
            socket.use { s ->
                if (refuseConnections) { refused.incrementAndGet(); return }
                val reader = s.getInputStream().bufferedReader()
                val target = reader.readLine()?.split(" ")?.getOrNull(1) ?: return
                var range: String? = null; var ifRange: String? = null
                while (true) {
                    val line = reader.readLine() ?: break; if (line.isEmpty()) break
                    when {
                        line.startsWith("Range:", ignoreCase = true) -> range = line.substringAfter(":").trim()
                        line.startsWith("If-Range:", ignoreCase = true) -> ifRange = line.substringAfter(":").trim()
                    }
                }
                val uri = Uri.parse("http://localhost$target")
                val id = uri.getQueryParameter("id").orEmpty()
                val out = s.getOutputStream()
                if (uri.path?.endsWith("/getSong.view") == true) {
                    songRequests.computeIfAbsent(id) { AtomicInteger() }.incrementAndGet()
                    val dur = bodies[id]?.takeIf { it.size > 44 }?.let { b ->
                        val rate = ByteBuffer.wrap(b, 28, 4).order(ByteOrder.LITTLE_ENDIAN).int.coerceAtLeast(1)
                        ((b.size - 44) / rate).coerceAtLeast(1)
                    } ?: 36
                    val json = """{"subsonic-response":{"status":"ok","song":{"id":"$id","title":"Song $id","duration":$dur,"suffix":"wav"}}}""".toByteArray()
                    out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${json.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    out.write(json); out.flush(); return
                }
                if (uri.path?.endsWith("/ping.view") == true) {
                    val json = """{"subsonic-response":{"status":"ok","version":"1.16.1","type":"dulcet","serverVersion":"1.0","openSubsonic":true}}""".toByteArray()
                    out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${json.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    out.write(json); out.flush(); return
                }
                if (uri.path?.endsWith("/scrobble.view") == true) {
                    val json = """{"subsonic-response":{"status":"ok"}}""".toByteArray()
                    out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${json.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    out.write(json); out.flush(); return
                }
                if (uri.path?.endsWith("/getOpenSubsonicExtensions.view") == true) {
                    val json = """{"subsonic-response":{"status":"ok","openSubsonicExtensions":[]}}""".toByteArray()
                    out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${json.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    out.write(json); out.flush(); return
                }
                val body = bodies[id] ?: return
                streamRequests.computeIfAbsent(id) { CopyOnWriteArrayList() }.add(StreamReq(range, ifRange))
                val etag = "\"etag-$id\""
                val etagLine = if (sendEtag) "ETag: $etag\r\n" else ""
                val rangeOk = range != null && (ifRange == null || ifRange == etag)
                val match = if (rangeOk) Regex("bytes=([0-9]+)-([0-9]*)").matchEntire(range) else null
                val start = match?.groupValues?.get(1)?.toInt()?.coerceIn(0, body.lastIndex) ?: 0
                val end = match?.groupValues?.get(2)?.toIntOrNull()?.coerceAtMost(body.lastIndex) ?: body.lastIndex
                val header = if (match != null)
                    "HTTP/1.1 206 Partial Content\r\nContent-Type: audio/wav\r\nAccept-Ranges: bytes\r\n${etagLine}Content-Range: bytes $start-$end/${body.size}\r\nContent-Length: ${end - start + 1}\r\nConnection: close\r\n\r\n"
                else
                    "HTTP/1.1 200 OK\r\nContent-Type: audio/wav\r\nAccept-Ranges: bytes\r\n${etagLine}Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                out.write(header.toByteArray()); out.flush()
                val fault = scripts[id]?.poll() ?: Fault.Complete
                val limit = when (fault) {
                    is Fault.CutAfter -> fault.bytes
                    is Fault.SilentAfter -> fault.bytes
                    is Fault.PauseThenCutAndRefuse -> fault.bytes
                    Fault.Complete -> Int.MAX_VALUE
                }
                var cursor = start
                while (cursor <= end && !closed && (cursor - start) < limit) {
                    val step = minOf(16_384, end - cursor + 1, limit - (cursor - start))
                    out.write(body, cursor, step); out.flush(); cursor += step
                }
                when (fault) {
                    is Fault.SilentAfter -> fault.release.await(30, TimeUnit.SECONDS)
                    is Fault.PauseThenCutAndRefuse -> { fault.release.await(30, TimeUnit.SECONDS); refuseConnections = true }
                    else -> Unit
                }
            }
        }

        override fun close() {
            if (closed) return; closed = true
            runCatching { server.close() }; pool.shutdownNow()
        }
    }

    private class Fixture(
        baseUrl: String,
        onDelivery: ((RecordedPlaybackEvent) -> Unit)? = {},
        localPlans: AndroidLocalPlaybackSource? = null,
    ) : AutoCloseable {
        private val context = RuntimeEnvironment.getApplication()
        private val dbName = "dead-spot-${UUID.randomUUID()}.db"
        val store = DulcetDatabaseStore.open(DulcetDriverFactory(context, dbName).createDriver())
        val serverContact = object : AndroidServerContact {
            override fun isChosen() = true
            override fun isOpen() = AndroidServerIdentity.isVerified(OWNER)
            override suspend fun awaitValidation() { AndroidServerIdentity.awaitValidation(OWNER) }
            override suspend fun awaitOpen() { AndroidServerIdentity.verified.first { OWNER in it } }
        }
        init { runBlocking { AndroidServerIdentity.validate(OWNER) { null } } }
        val controller = AndroidPlaybackController(
            context, PlaybackEndpointAccount(OWNER, baseUrl, "fixture", "fixture", true),
            AndroidPlaybackControllerBoundaries(
                store = store, player = null, prepareSource = null,
                loadSong = { id ->
                    // Use the real HTTP client against FaultServer!
                    val client = AuthenticatedEndpointClient(AuthenticatedEndpointCredentials(baseUrl, "fixture", "fixture", true), "test.song")
                    try { client.request("getSong", mapOf("id" to id)) } finally { client.close() }
                },
                resolve = { r ->
                    PlaybackResolutionResult.Resolved(RemotePlaybackWirePlan(
                        r.playbackSessionId, r.attemptId, r.itemId, PlaybackDeliveryPath.Legacy,
                        PlaybackDeliveryProtocol.HttpProgressive, AudioContainer.Wav,
                        PlaybackWireTranscodeDecision.LegacyHint(null, null),
                        endpoint = "stream", parameters = mapOf("id" to r.itemId.rawId), resolutionRequest = r,
                    ))
                },
                enqueueDelivery = onDelivery,
                localPlans = localPlans,
            ),
            serverContact = serverContact,
        )

        fun exo(): ExoPlayer = (AndroidPlaybackController::class.java.getDeclaredField("engine")
            .apply { isAccessible = true }.get(controller) as AndroidMedia3Engine).player as ExoPlayer

        fun remotePlan(id: String): RemotePlaybackWirePlan {
            val base = playbackPlan(session = "s:$id", attempt = "a:$id", container = AudioContainer.Wav)
            val item = ProviderItemId(OWNER, id)
            return RemotePlaybackWirePlan(base.playbackSessionId, base.attemptId, item, base.path,
                base.deliveryProtocol, base.expectedContainer, base.transcode, null, "stream",
                mapOf("id" to id), base.resolutionRequest.copy(itemId = item))
        }

        override fun close() {
            controller.close(); store.close(); context.deleteDatabase(dbName)
            AndroidServerIdentity.requireValidation(OWNER)
        }
    }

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

    private fun awaitUntil(timeoutMs: Long = 10_000L, detail: () -> String = { "" }, stepMs: Long = 50L, sleepMs: Long = 5L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(stepMs))
            if (predicate()) return
            Thread.sleep(sleepMs)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(predicate(), "Timed out: ${detail()}")
    }

    private companion object {
        const val OWNER = "provider:dead-spot"
        fun track(id: String, durationMs: Long) =
            AndroidTrack(OWNER, id, "Song $id", "Artist", "Album", durationMilliseconds = durationMs, albumRawId = "alb-1")

        fun waveWithPattern(seconds: Int, sampleRate: Int = 8_000, channels: Int = 1): ByteArray {
            val blockAlign = channels * 2
            val byteRate = sampleRate * blockAlign
            val data = seconds * byteRate
            val buf = ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN)
            buf.put("RIFF".toByteArray()); buf.putInt(36 + data); buf.put("WAVE".toByteArray())
            buf.put("fmt ".toByteArray()); buf.putInt(16); buf.putShort(1); buf.putShort(channels.toShort())
            buf.putInt(sampleRate); buf.putInt(byteRate); buf.putShort(blockAlign.toShort()); buf.putShort(16)
            buf.put("data".toByteArray()); buf.putInt(data)
            val arr = buf.array()
            for (i in 44 until arr.size) arr[i] = ((i * 31) and 0xFF).toByte()
            return arr
        }
    }
}
