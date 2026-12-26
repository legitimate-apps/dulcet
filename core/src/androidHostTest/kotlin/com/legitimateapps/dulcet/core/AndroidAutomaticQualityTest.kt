package com.legitimateapps.dulcet.core

import android.content.Context
import android.media.AudioTrack
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import android.os.SystemClock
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
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowAudioTrack
import org.robolectric.shadows.ShadowMediaCodec
import org.robolectric.shadows.ShadowMediaCodecList
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [AndroidAutomaticQualityTest.ControllableShadowAudioTrack::class])
@OptIn(ExperimentalCoroutinesApi::class, InternalCoroutinesApi::class)
class AndroidAutomaticQualityTest {
    @Before fun setUp() {
        val handler = Handler(Looper.getMainLooper())
        Dispatchers.setMain(object : MainCoroutineDispatcher(), Delay {
            override val immediate: MainCoroutineDispatcher get() = this
            override fun isDispatchNeeded(context: CoroutineContext) = Looper.myLooper() != handler.looper
            override fun dispatch(context: CoroutineContext, block: Runnable) { handler.post(block) }
            override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
                val runnable = Runnable { with(continuation) { resumeUndispatched(Unit) } }
                handler.postDelayed(runnable, timeMillis)
                continuation.invokeOnCancellation { handler.removeCallbacks(runnable) }
            }
        })
        RuntimeEnvironment.getApplication().getSharedPreferences("listening-session", Context.MODE_PRIVATE).edit().clear().commit()
        RuntimeEnvironment.getApplication().getSharedPreferences(SoundCheck.PREFERENCES_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        ConnectionNetworkEvents.networkChanged()
        ControllableShadowAudioTrack.speedFactor.set(1)
        registerTestMp3Decoder()
        registerTestFlacDecoder()
    }

    @After fun tearDown() {
        ShadowMediaCodec.clearCodecs()
        ShadowMediaCodecList.reset()
        Dispatchers.resetMain()
    }

    /**
     * Real AndroidPlaybackController + real ExoPlayer against a loopback server throttled to
     * 780 kbit/s and then to 240 kbit/s: opens Original, steps down to 256 kbps before sound,
     * then reads 128 kbps ahead while 256 plays and swaps in the same session, counts one play,
     * keeps Sound Check loudness, and position never goes back.
     */
    @Test fun throttled780Then240StepsDownInOneListenWithoutPositionGoingBack() {
        val durationSec = 180
        val mp3ByRate = mapOf(
            256 to syntheticMp3(durationSeconds = durationSec, bitrateKbps = 256),
            192 to syntheticMp3(durationSeconds = durationSec, bitrateKbps = 192),
            128 to syntheticMp3(durationSeconds = durationSec, bitrateKbps = 128),
            96 to syntheticMp3(durationSeconds = durationSec, bitrateKbps = 96),
        )
        val events = CopyOnWriteArrayList<RecordedPlaybackEvent>()
        val positions = mutableListOf<Long>()
        var maxSeenPosition = 0L

        ThrottledServer(
            mp3ByRate = mp3ByRate,
            durationSeconds = durationSec,
            sourceBitRateKbps = 1411,
            advertisesMp3Ranges = true,
            initialKbps = 780,
        ).use { server ->
            Fixture(server.url, onDelivery = { events += it }).use { f ->
                val c = f.controller
                c.setAutoplay(false)
                c.setCrossfade(0)
                c.setSoundCheck(true)
                c.setStreamingQuality(StreamingQualityPreference(StreamingQuality.Automatic, StreamingQuality.Automatic))
                c.setNetworkCostClass(NetworkCostClass.Unmetered)
                // Let background dulcetMp3Ranges discovery complete before the mid-song drop.
                awaitUntil(5_000L, { "extensions not fetched yet" }) { server.extensionsFetched.get() > 0 }

                val song = AndroidTrack(
                    OWNER, "s1", "Automatic Song", "Artist", "Album",
                    durationMilliseconds = durationSec * 1_000L,
                    albumRawId = "alb-1",
                    trackGainDb = -8.0,
                    trackPeak = 1.0,
                )
                c.playQueue(listOf(song), 0, AndroidQueueSource.Album, "Album", "alb-1")

                fun recordPosition() {
                    val s = c.state.value
                    if (s.playbackSessionId != null && s.phase in setOf("Progressing", "Buffering", "Ready")) {
                        val pos = s.positionMilliseconds
                        if (pos > 0L) {
                            positions += pos
                            assertTrue(pos >= maxSeenPosition, "Position went back: $pos < $maxSeenPosition (history=$positions)")
                            maxSeenPosition = pos
                        }
                    }
                }

                // 1) At 780 kbps: opens Original, first window detects ~780 kbps and switches to 256 kbps MP3.
                awaitUntil(15_000L, {
                    recordPosition()
                    "phase=${c.state.value.phase} pos=${c.state.value.positionMilliseconds} reqs=${server.streamRequests()}"
                }) {
                    recordPosition()
                    c.state.value.phase == "Progressing" &&
                        c.state.value.positionMilliseconds >= 1_500L &&
                        server.streamRequests().any { it.maxBitRate == "256" }
                }
                val sessionId = assertNotNull(c.state.value.playbackSessionId)
                val attempt256 = assertNotNull(c.state.value.attemptId)
                assertTrue(server.streamRequests().any { it.maxBitRate == null }, "Should try Original first when speed is unknown")
                assertTrue(server.streamRequests().any { it.maxBitRate == "256" }, "Should step down to 256 kbps at 780 kbps")
                val gainBeforeSwap = f.attemptGain(attempt256)
                assertTrue(gainBeforeSwap < 0.9f, "Sound Check should attenuate -8 dB track, got $gainBeforeSwap")

                // 2) Drop link speed to 240 kbit/s while 256 kbps MP3 plays.
                server.throttleKbps.set(240)

                // Wait for readLighterAhead to fetch 128 kbps MP3 and swap in the same session.
                awaitUntil(35_000L, {
                    recordPosition()
                    "phase=${c.state.value.phase} pos=${c.state.value.positionMilliseconds} buf=${f.exo().bufferedPosition} attempt=${c.state.value.attemptId} reqs=${server.streamRequests()}"
                }) {
                    recordPosition()
                    c.state.value.attemptId != null &&
                        c.state.value.attemptId != attempt256 &&
                        c.state.value.phase == "Progressing" &&
                        server.streamRequests().any { it.maxBitRate == "128" }
                }
                val attempt128 = assertNotNull(c.state.value.attemptId)
                assertEquals(sessionId, c.state.value.playbackSessionId, "Mid-song step-down must stay in the same session")
                assertEquals(0, c.state.value.currentIndex, "Queue must not move")
                assertEquals(gainBeforeSwap, f.attemptGain(attempt128), "Lighter version must keep the song's Sound Check level")
                assertTrue(
                    server.streamRequests().any { it.maxBitRate == "128" && it.range != null },
                    "128 kbps read-ahead should use byte ranges: ${server.streamRequests()}",
                )

                // 3) Let the listen finish quickly (lift throttle and speed up AudioTrack) and verify ONE play counted.
                server.throttleKbps.set(0)
                ControllableShadowAudioTrack.speedFactor.set(32)
                awaitUntil(20_000L, {
                    recordPosition()
                    "phase=${c.state.value.phase} pos=${c.state.value.positionMilliseconds} subs=${events.filterIsInstance<RecordedPlaybackEvent.SubmittedPlay>()}"
                }) {
                    recordPosition()
                    events.filterIsInstance<RecordedPlaybackEvent.SubmittedPlay>().isNotEmpty()
                }
                val submitted = events.filterIsInstance<RecordedPlaybackEvent.SubmittedPlay>()
                assertEquals(listOf("s1"), submitted.map { it.itemId.rawId }, "Exactly one play must be counted")
                assertEquals(sessionId, c.state.value.playbackSessionId ?: sessionId)
                assertNull(c.state.value.error)
                assertFalse(server.streamRequests().any { it.maxBitRate == "192" }, "240 kbps should jump straight to 128 kbps, not 192")
            }
        }
    }

    /**
     * Requirement 6: a server without dulcetMp3Ranges chooses quality on open (and opening
     * correction before sound), and never changes over in the middle of a playing song.
     */
    @Test fun serverWithoutMp3RangesChoosesOnOpenAndNeverChangesMidSong() {
        val mp3ByRate = mapOf(
            256 to syntheticMp3(durationSeconds = 180, bitrateKbps = 256),
            128 to syntheticMp3(durationSeconds = 180, bitrateKbps = 128),
        )
        ThrottledServer(
            mp3ByRate = mp3ByRate,
            durationSeconds = 180,
            sourceBitRateKbps = 1411,
            advertisesMp3Ranges = false,
            initialKbps = 780,
        ).use { server ->
            Fixture(server.url).use { f ->
                val c = f.controller
                c.setAutoplay(false); c.setCrossfade(0)
                c.setStreamingQuality(StreamingQualityPreference(StreamingQuality.Automatic, StreamingQuality.Automatic))
                c.setNetworkCostClass(NetworkCostClass.Unmetered)
                awaitUntil(5_000L) { server.extensionsFetched.get() > 0 }

                val song = AndroidTrack(OWNER, "s1", "Song", "Artist", "Album", durationMilliseconds = 180_000L, albumRawId = "alb-1")
                c.playQueue(listOf(song), 0, AndroidQueueSource.Album, "Album", "alb-1")

                awaitUntil(15_000L, { "phase=${c.state.value.phase} reqs=${server.streamRequests()}" }) {
                    c.state.value.phase == "Progressing" && server.streamRequests().any { it.maxBitRate == "256" }
                }
                val attempt256 = assertNotNull(c.state.value.attemptId)
                server.throttleKbps.set(240)
                // Let several 240 kbps windows arrive while playing.
                val deadline = System.currentTimeMillis() + 5_000L
                while (System.currentTimeMillis() < deadline) {
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
                    Thread.sleep(10)
                }
                assertEquals(attempt256, c.state.value.attemptId, "Must never switch mid-song without dulcetMp3Ranges")
                assertFalse(server.streamRequests().any { it.maxBitRate == "128" }, "No 128 kbps request mid-song without dulcetMp3Ranges")
            }
        }
    }

    /**
     * A next song that looks kept on the device, but whose copy is gone or too light, waits for a
     * free line like any other: it takes nothing from a song that has little in hand.
     */
    @Test fun aNextSongWhoseKeptCopyDoesNotServeLeavesTheLineToThePlayingSong() {
        val refused = AtomicInteger(0)
        val kept = object : AndroidLocalPlaybackSource {
            override suspend fun localPlan(rawId: String): LocalPlaybackPlan? { if (rawId == "s2") refused.incrementAndGet(); return null }
            override fun isLocallyPlayable(rawId: String) = rawId == "s2"
        }
        ThrottledServer(
            mp3ByRate = mapOf(
                256 to syntheticMp3(durationSeconds = 60, bitrateKbps = 256),
                128 to syntheticMp3(durationSeconds = 60, bitrateKbps = 128),
            ),
            durationSeconds = 60,
            sourceBitRateKbps = 1411,
            advertisesMp3Ranges = false,
            initialKbps = 780,
        ).use { server ->
            Fixture(server.url, localPlans = kept).use { f ->
                val c = f.controller
                c.setAutoplay(false); c.setCrossfade(0)
                c.setStreamingQuality(StreamingQualityPreference(StreamingQuality.Automatic, StreamingQuality.Automatic))
                c.setNetworkCostClass(NetworkCostClass.Unmetered)
                awaitUntil(5_000L) { server.extensionsFetched.get() > 0 }
                c.playQueue(listOf("s1", "s2").map {
                    AndroidTrack(OWNER, it, it, "Artist", "Album", durationMilliseconds = 60_000L, albumRawId = "alb-1")
                }, 0, AndroidQueueSource.Album, "Album", "alb-1")
                awaitUntil(15_000L, { "reqs=${server.streamRequests()}" }) { server.streamRequests().any { it.id == "s1" } }
                server.throttleKbps.set(240)
                awaitUntil(15_000L, { "refused=${refused.get()} phase=${c.state.value.phase} reqs=${server.streamRequests()}" }) { refused.get() > 0 }
                val until = System.currentTimeMillis() + 2_000L
                while (System.currentTimeMillis() < until) {
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
                    Thread.sleep(10)
                }
                assertFalse(server.streamRequests().any { it.id == "s2" }, "The next song took the line: ${server.streamRequests()}")
                server.throttleKbps.set(0)
                awaitUntil(15_000L, { "phase=${c.state.value.phase} reqs=${server.streamRequests()}" }) { server.streamRequests().any { it.id == "s2" } }
            }
        }
    }

    /**
     * Proof for mid-song swap integrity: every MP3 frame carries its sequential index. Promotes
     * BEFORE the tail opens (as the app does), reads ahead.open(...) directly in small 4 KiB
     * reads, and releases a racing background chunk after the upstream tail has opened. Every
     * byte from the swap offset to EOF must arrive once, in order, bit-for-bit identical.
     */
    @Test fun midSongLighterSwapDeliversIndexedFramesOnceInOrderToTheEnd() {
        val bitrateKbps = 128
        val frameSize = (144 * bitrateKbps * 1000) / 44_100 // 417 bytes
        val frameCount = 600 // 250,200 bytes (~15.6 s of 128 kbps MP3)
        val mp3File = indexedMp3(frameCount = frameCount, bitrateKbps = bitrateKbps)
        val targetOffset = (120 * frameSize).toLong() // 50,040 bytes (> 32 KiB header)
        val total = mp3File.size.toLong()
        val firstPieceDelivered = CountDownLatch(1)
        val releaseRacingChunk = CountDownLatch(1)
        val tailOpened = CountDownLatch(1)
        val prefetchDir = File(RuntimeEnvironment.getApplication().cacheDir, "lighter-proof-${UUID.randomUUID()}")
        try {
            val upstream = AndroidPlaybackResource { position, length ->
                val end = if (length >= 0L) minOf(total - 1L, position + length - 1L) else total - 1L
                val sliceLen = (end - position + 1L).toInt()
                val headers = AuthenticatedEndpointResponseHeaders(
                    contentType = "audio/mpeg",
                    contentLength = PlaybackContentLength.Exact(sliceLen.toLong()),
                    retryAfter = null,
                    acceptRanges = "bytes",
                    contentRange = "bytes $position-$end/$total",
                    etag = "\"etag-indexed\"",
                )
                val isBackgroundAheadChunk = position == targetOffset && length == AndroidLighterAheadResource.AHEAD_CHUNK_BYTES
                val isTailOpen = position == targetOffset + 16_384L && length > AndroidLighterAheadResource.AHEAD_CHUNK_BYTES
                if (isTailOpen) tailOpened.countDown()
                val input = object : InputStream() {
                    var offset = 0
                    var pausedOnce = false
                    override fun read(): Int {
                        val one = ByteArray(1)
                        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
                    }
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (offset >= sliceLen) return -1
                        if (isBackgroundAheadChunk && offset >= 16_384 && !pausedOnce) {
                            pausedOnce = true
                            firstPieceDelivered.countDown()
                            // Hold the racing chunk mid-transfer until the player's stream has
                            // opened its upstream tail, then let the blocked read return.
                            releaseRacingChunk.await(5, TimeUnit.SECONDS)
                        }
                        val n = minOf(len, sliceLen - offset)
                        mp3File.copyInto(b, off, position.toInt() + offset, position.toInt() + offset + n)
                        offset += n
                        return n
                    }
                }
                AndroidPlaybackResponse(206, headers, input) {}
            }

            AndroidLighterAheadResource(upstream, listOf(AudioContainer.Mp3), targetOffset, prefetchDir).use { ahead ->
                val ready = CountDownLatch(1)
                val bgThread = Thread {
                    ahead.readAhead(onReadyForSwap = { ready.countDown() }, onFailed = {})
                }.apply { isDaemon = true; start() }
                assertTrue(ready.await(5, TimeUnit.SECONDS), "Lighter read-ahead did not become ready")
                assertTrue(firstPieceDelivered.await(5, TimeUnit.SECONDS), "First 16 KiB piece not delivered")

                // Promote BEFORE opening the player stream, matching AndroidPlaybackController.start().
                ahead.markPromoted()

                val received = ByteArrayOutputStream()
                val resp = ahead.open(targetOffset, -1L)
                try {
                    assertEquals(206, resp.status)
                    val buf = ByteArray(4_096)
                    // Drain the 16 KiB cached locally in small 4 KiB reads.
                    while (received.size() < 16_384) {
                        val n = resp.input.read(buf, 0, minOf(buf.size, 16_384 - received.size()))
                        assertTrue(n > 0)
                        received.write(buf, 0, n)
                    }
                    // Next small read crosses aheadEnd and opens the upstream tail.
                    val firstTail = resp.input.read(buf, 0, buf.size)
                    assertTrue(firstTail > 0)
                    received.write(buf, 0, firstTail)
                    assertTrue(tailOpened.await(5, TimeUnit.SECONDS), "Upstream tail should have opened at aheadEnd")

                    // Release the in-flight background chunk so it races the open tail.
                    releaseRacingChunk.countDown()
                    bgThread.join(2_000)

                    // Drain the rest of the stream in small 4 KiB reads to EOF.
                    while (true) {
                        val n = resp.input.read(buf, 0, buf.size)
                        if (n < 0) break
                        assertTrue(n > 0)
                        received.write(buf, 0, n)
                    }
                } finally { resp.close() }

                val actual = received.toByteArray()
                val expected = mp3File.copyOfRange(targetOffset.toInt(), mp3File.size)
                assertEquals(expected.size, actual.size, "Byte count mismatch across swap (repeated or truncated)")
                assertContentEquals(expected, actual, "Bytes across swap must match lighter file bit-for-bit")

                // Verify every single MP3 frame index from 120 to frameCount - 1 appears once, in order.
                val startFrame = (targetOffset / frameSize).toInt()
                assertEquals((frameCount - startFrame) * frameSize, actual.size)
                for (i in 0 until (frameCount - startFrame)) {
                    val off = i * frameSize
                    assertEquals(0xFF.toByte(), actual[off])
                    assertEquals(0xFB.toByte(), actual[off + 1])
                    val frameIndex = ByteBuffer.wrap(actual, off + 4, 4).order(ByteOrder.BIG_ENDIAN).int
                    assertEquals(startFrame + i, frameIndex, "Frame $i out of order or repeated")
                }
            }
        } finally {
            releaseRacingChunk.countDown()
            prefetchDir.deleteRecursively()
        }
    }

    /**
     * Point 1: if the line dies during a mid-song change-over (before the replacement attempt
     * produces its first sound), the song stays in route recovery rather than failing with an
     * error, and resumes on its own from where it was when the line returns 20 s later.
     */
    @Test fun midSongChangeOverOutageRecoversAfterTwentySecondsWithoutError() {
        val durationSec = 180
        val mp3ByRate = mapOf(
            256 to syntheticMp3(durationSeconds = durationSec, bitrateKbps = 256),
            128 to syntheticMp3(durationSeconds = durationSec, bitrateKbps = 128),
            96 to syntheticMp3(durationSeconds = durationSec, bitrateKbps = 96),
        )
        val stall256Gate = CountDownLatch(1)
        try {
            ThrottledServer(
                mp3ByRate = mp3ByRate,
                durationSeconds = durationSec,
                sourceBitRateKbps = 1411,
                advertisesMp3Ranges = true,
                initialKbps = 780,
            ).use { server ->
                Fixture(server.url).use { f ->
                    val c = f.controller
                    c.setAutoplay(false); c.setCrossfade(0)
                    c.setStreamingQuality(StreamingQualityPreference(StreamingQuality.Automatic, StreamingQuality.Automatic))
                    c.setNetworkCostClass(NetworkCostClass.Unmetered)
                    awaitUntil(5_000L) { server.extensionsFetched.get() > 0 }

                    val song = AndroidTrack(OWNER, "s1", "Tunnel Song", "Artist", "Album",
                        durationMilliseconds = durationSec * 1_000L, albumRawId = "alb-1")
                    c.playQueue(listOf(song), 0, AndroidQueueSource.Album, "Album", "alb-1")

                    // Wait until playing at 256 kbps past 2 s.
                    awaitUntil(15_000L, { "phase=${c.state.value.phase} pos=${c.state.value.positionMilliseconds} reqs=${server.streamRequests()}" }) {
                        c.state.value.phase == "Progressing" &&
                            c.state.value.positionMilliseconds >= 2_000L &&
                            server.streamRequests().any { it.maxBitRate == "256" }
                    }
                    val sessionId = assertNotNull(c.state.value.playbackSessionId)
                    val attempt256 = assertNotNull(c.state.value.attemptId)

                    // Drop speed to 160 kbps and hold the 256 stream after 70,000 bytes: always two slow
                    // windows, which the steady speed needs to fall below 256, and never the three
                    // that start readLighterAhead. ExoPlayer drains its buffer and triggers a direct
                    // mid-song change-over on Buffering.
                    server.throttleKbps.set(160)
                    server.holdStream("s1", "256", afterAdditionalBytes = 70_000L, gate = stall256Gate)
                    // The moment the change-over leaves attempt256 (next getSong for s1), kill the line.
                    val songLookupsBeforeSwap = server.getSongCount.get()
                    server.refuseOnGetSongAfter.set(songLookupsBeforeSwap)
                    ControllableShadowAudioTrack.speedFactor.set(8)

                    awaitUntil(20_000L, {
                        "phase=${c.state.value.phase} pos=${c.state.value.positionMilliseconds} err=${c.state.value.error} " +
                            "attempt=${c.state.value.attemptId} playWhenReady=${c.state.value.playWhenReady} " +
                            "refuse=${server.refuseConnections.get()} getSong=${server.getSongCount.get()}"
                    }) {
                        server.refuseConnections.get() &&
                            c.state.value.attemptId != attempt256 &&
                            c.state.value.phase == "Buffering"
                    }
                    val posBeforeOutage = c.state.value.positionMilliseconds
                    assertTrue(posBeforeOutage >= 2_000L, "Expected playback past 2 s before outage, got $posBeforeOutage")

                    // Stay offline for 20 simulated seconds: playback must keep wanting to play
                    // with no error (route recovery active).
                    val outageStart = SystemClock.elapsedRealtime()
                    while (SystemClock.elapsedRealtime() - outageStart < 20_000L) {
                        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
                        Thread.sleep(5)
                        assertTrue(c.state.value.playWhenReady, "Must stay playing/waiting through 20 s outage: ${c.state.value}")
                        assertNull(c.state.value.error, "Must not surface an error during change-over outage: ${c.state.value}")
                        assertEquals("Buffering", c.state.value.phase)
                    }

                    // Bring the line back after 20 s without touching play() or network callbacks:
                    // route recovery brings the song back on its own from where it was.
                    server.refuseOnGetSongAfter.set(Int.MAX_VALUE)
                    server.clearStreamHold()
                    stall256Gate.countDown()
                    server.throttleKbps.set(0)
                    ControllableShadowAudioTrack.speedFactor.set(1)
                    server.refuseConnections.set(false)

                    awaitUntil(20_000L, {
                        "phase=${c.state.value.phase} pos=${c.state.value.positionMilliseconds} err=${c.state.value.error} " +
                            "attempt=${c.state.value.attemptId} reqs=${server.streamRequests()}"
                    }, stepMs = 250L, sleepMs = 5L) {
                        c.state.value.phase == "Progressing" &&
                            c.state.value.positionMilliseconds >= posBeforeOutage + 500L
                    }
                    assertEquals(sessionId, c.state.value.playbackSessionId, "Must recover in the same session")
                    assertNull(c.state.value.error)
                    assertTrue(c.state.value.positionMilliseconds >= posBeforeOutage, "Position must resume from where it was")
                }
            }
        } finally { stall256Gate.countDown() }
    }

    /**
     * Point 5: pressing Next onto a fully preloaded song after slow windows keeps the Original
     * already on the phone and makes zero new requests to the server.
     */
    @Test fun nextOntoFullyPreloadedSongAfterSlowWindowsKeepsOriginalWithoutServerRequest() {
        val mp3ByRate = mapOf(
            256 to syntheticMp3(durationSeconds = 12, bitrateKbps = 256),
            128 to syntheticMp3(durationSeconds = 12, bitrateKbps = 128),
            96 to syntheticMp3(durationSeconds = 12, bitrateKbps = 96),
        )
        ThrottledServer(
            mp3ByRate = mp3ByRate,
            durationSeconds = 40,
            durationById = mapOf("s1" to 40, "s2" to 6),
            sourceBitRateKbps = 1411,
            advertisesMp3Ranges = true,
            initialKbps = 0,
        ).use { server ->
            Fixture(server.url).use { f ->
                val c = f.controller
                c.setAutoplay(false); c.setCrossfade(0)
                c.setStreamingQuality(StreamingQualityPreference(StreamingQuality.Automatic, StreamingQuality.Automatic))
                c.setNetworkCostClass(NetworkCostClass.Unmetered)
                awaitUntil(5_000L) { server.extensionsFetched.get() > 0 }

                val s1 = AndroidTrack(OWNER, "s1", "First Song", "Artist", "Album",
                    durationMilliseconds = 40_000L, albumRawId = "alb-1")
                val s2 = AndroidTrack(OWNER, "s2", "Preloaded Song", "Artist", "Album",
                    durationMilliseconds = 6_000L, albumRawId = "alb-1")
                c.playQueue(listOf(s1, s2), 0, AndroidQueueSource.Album, "Album", "alb-1")

                // Wait until s1 is playing and s2 is completely preloaded as Original.
                awaitUntil(15_000L, {
                    "phase=${c.state.value.phase} preloadComplete=${f.isPreloadComplete()} reqs=${server.streamRequests()}"
                }) {
                    c.state.value.phase == "Progressing" && f.isPreloadComplete()
                }
                assertTrue(
                    server.streamRequests().any { it.id == "s2" && it.maxBitRate == null },
                    "Preloaded s2 should have been fetched as Original: ${server.streamRequests()}",
                )

                // Record slow windows before pressing Next, simulating a line drop before takeover.
                f.recordSlowWindows(speedKbps = 180.0, count = 3)
                val requestsBeforeNext = server.streamRequests().size

                c.next()
                awaitUntil(10_000L, {
                    "idx=${c.state.value.currentIndex} phase=${c.state.value.phase} pos=${c.state.value.positionMilliseconds} reqs=${server.streamRequests()}"
                }) {
                    c.state.value.currentIndex == 1 &&
                        c.state.value.phase == "Progressing" &&
                        c.state.value.positionMilliseconds >= 1_000L
                }
                assertEquals(
                    requestsBeforeNext,
                    server.streamRequests().size,
                    "Next onto a fully preloaded song must ask the server for nothing: ${server.streamRequests()}",
                )
                assertNull(c.state.value.error)
            }
        }
    }

    /**
     * Point 7: a refused selectQueue tap (e.g. details fail to load) while the playing song's
     * transfer is held for lighterAhead leaves both as they are, and the song goes on past what it had,
     * whichever of the two brings the rest.
     */
    @Test fun aRefusedChoiceWhileTheOriginalIsHeldLeavesThePlayingSongGoing() {
        val durationSec = 180
        val mp3ByRate = mapOf(
            256 to syntheticMp3(durationSeconds = durationSec, bitrateKbps = 256),
            128 to syntheticMp3(durationSeconds = durationSec, bitrateKbps = 128),
            96 to syntheticMp3(durationSeconds = durationSec, bitrateKbps = 96),
        )
        val hold128Gate = CountDownLatch(1)
        try {
            ThrottledServer(
                mp3ByRate = mp3ByRate,
                durationSeconds = durationSec,
                sourceBitRateKbps = 1411,
                advertisesMp3Ranges = true,
                initialKbps = 780,
            ).use { server ->
                Fixture(server.url).use { f ->
                    val c = f.controller
                    c.setAutoplay(false); c.setCrossfade(0)
                    c.setStreamingQuality(StreamingQualityPreference(StreamingQuality.Automatic, StreamingQuality.Automatic))
                    c.setNetworkCostClass(NetworkCostClass.Unmetered)
                    awaitUntil(5_000L) { server.extensionsFetched.get() > 0 }

                    val s1 = AndroidTrack(OWNER, "s1", "Playing Song", "Artist", "Album",
                        durationMilliseconds = durationSec * 1_000L, albumRawId = "alb-1")
                    c.playQueue(listOf(s1), 0, AndroidQueueSource.Album, "Album", "alb-1")

                    awaitUntil(15_000L, { "phase=${c.state.value.phase} reqs=${server.streamRequests()}" }) {
                        c.state.value.phase == "Progressing" &&
                            c.state.value.positionMilliseconds >= 1_500L &&
                            server.streamRequests().any { it.maxBitRate == "256" }
                    }

                    // Drop speed to 240 kbps and pause 128 kbps after its header so lighterAhead
                    // holds s1's original transfer without becoming ready to swap yet.
                    server.holdStream("s1", "128", afterAdditionalBytes = 16_384L, gate = hold128Gate)
                    server.throttleKbps.set(240)
                    awaitUntil(20_000L, {
                        "held=${f.isOriginalTransferHeld()} phase=${c.state.value.phase} reqs=${server.streamRequests()}"
                    }) {
                        f.isOriginalTransferHeld()
                    }
                    assertTrue(f.hasCurrentRead(), "Control: currentRead must exist while playing")

                    // Tap another song whose details fail to load (refused selectQueue).
                    server.failGetSongId.set("s2")
                    val s2 = AndroidTrack(OWNER, "s2", "Broken Song", "Artist", "Album 2",
                        durationMilliseconds = 120_000L, albumRawId = "alb-2")
                    c.playQueue(listOf(s2), 0, AndroidQueueSource.Album, "Album 2", "alb-2")

                    awaitUntil(5_000L, { "err=${c.state.value.error} held=${f.isOriginalTransferHeld()}" }) {
                        c.state.value.error != null
                    }
                    assertTrue(f.hasCurrentRead(), "Refused selectQueue must keep currentRead intact")
                    assertTrue(c.state.value.playWhenReady, "Playing song must keep playing after refused tap")

                    // Lift throttle and release the 128 hold, then verify s1 buffers and plays
                    // well past where it was held without hanging.
                    val bufferedBefore = f.exo().bufferedPosition
                    server.clearStreamHold()
                    hold128Gate.countDown()
                    server.throttleKbps.set(0)
                    ControllableShadowAudioTrack.speedFactor.set(4)
                    awaitUntil(10_000L, {
                        "phase=${c.state.value.phase} pos=${c.state.value.positionMilliseconds} buf=${f.exo().bufferedPosition} before=$bufferedBefore"
                    }) {
                        f.exo().bufferedPosition >= bufferedBefore + 5_000L &&
                            c.state.value.positionMilliseconds >= bufferedBefore + 1_000L
                    }
                    assertEquals(0, c.state.value.currentIndex)
                    assertEquals("Automatic Song", c.state.value.title)
                }
            }
        } finally { hold128Gate.countDown() }
    }

    /**
     * Round 4 Point A: a gaplessly preloaded, incomplete FLAC with > 60 s in hand (ExoPlayer's
     * ~50 s buffer plus > 10 s unread in the preload file) when the line drops to 100 kbit/s
     * must drain its local file, change over to a lighter MP3, and keep playing without hanging.
     */
    @Test fun preloadedIncompleteFlacWithOverSixtySecondsInHandChangesOverAt100Kbps() {
        val flacDurationSec = 180
        val flacBody = syntheticFlac(durationSeconds = flacDurationSec)
        val flacBitRateKbps = ((flacBody.size.toLong() * 8L) / (flacDurationSec * 1_000L)).toInt()
        val mp3ByRate = mapOf(
            256 to syntheticMp3(durationSeconds = flacDurationSec, bitrateKbps = 256),
            128 to syntheticMp3(durationSeconds = flacDurationSec, bitrateKbps = 128),
            96 to syntheticMp3(durationSeconds = flacDurationSec, bitrateKbps = 96),
        )
        // Preload ~80 s of the 180 s FLAC before throttling to 100 kbit/s: even after 3 slow
        // windows arrive, ExoPlayer holds ~50 s and > 12 s sits unread in the incomplete file.
        val preloadBeforeThrottleBytes = (80L * flacBitRateKbps * 125L)

        ThrottledServer(
            mp3ByRate = mp3ByRate,
            durationSeconds = flacDurationSec,
            durationById = mapOf("s1" to 15, "s2" to flacDurationSec),
            flacById = mapOf("s2" to flacBody),
            bitRateById = mapOf("s1" to 1411, "s2" to flacBitRateKbps),
            sourceBitRateKbps = 1411,
            advertisesMp3Ranges = true,
            initialKbps = 0,
        ).use { server ->
            server.throttleAfterBytes("s2", maxBitRate = null, afterBytes = preloadBeforeThrottleBytes, thenKbps = 100)
            Fixture(server.url).use { f ->
                val c = f.controller
                c.setAutoplay(false); c.setCrossfade(0)
                c.setStreamingQuality(StreamingQualityPreference(StreamingQuality.Automatic, StreamingQuality.Automatic))
                c.setNetworkCostClass(NetworkCostClass.Unmetered)
                awaitUntil(5_000L) { server.extensionsFetched.get() > 0 }

                val s1 = AndroidTrack(OWNER, "s1", "First Song", "Artist", "Album",
                    durationMilliseconds = 15_000L, albumRawId = "alb-1")
                val s2 = AndroidTrack(OWNER, "s2", "Preloaded FLAC", "Artist", "Album",
                    durationMilliseconds = flacDurationSec * 1_000L, albumRawId = "alb-1")
                c.playQueue(listOf(s1, s2), 0, AndroidQueueSource.Album, "Album", "alb-1")

                // Wait until s2 has preloaded > 75 s (still incomplete) and the server dropped to 100 kbps.
                // Check slightly below preloadBeforeThrottleBytes so buffered bytes in transit do not delay
                // next() long enough for 3 slow preload windows to trigger reconsiderSuccessor().
                // The clock runs slower here, or a busy machine plays the first song to its end before that.
                awaitUntil(25_000L, {
                    "idx=${c.state.value.currentIndex} phase=${c.state.value.phase} preloadBytes=${f.preloadContiguousBytes()} " +
                        "preloadComplete=${f.isPreloadComplete()} throttled=${server.hasThrottledBytes}"
                }, stepMs = 10L, sleepMs = 10L) {
                    c.state.value.phase == "Progressing" &&
                        !f.isPreloadComplete() &&
                        f.preloadContiguousBytes() >= preloadBeforeThrottleBytes - 262_144L &&
                        server.hasThrottledBytes
                }

                // Take over the preloaded incomplete FLAC.
                c.next()
                awaitUntil(10_000L, {
                    "idx=${c.state.value.currentIndex} phase=${c.state.value.phase} pos=${c.state.value.positionMilliseconds}"
                }) {
                    c.state.value.currentIndex == 1 && c.state.value.phase == "Progressing"
                }
                val flacAttempt = assertNotNull(c.state.value.attemptId)
                val flacSession = assertNotNull(c.state.value.playbackSessionId)

                // Wait at 1x playback until all 3 fresh windows are ~100 kbit/s while > 60 s is in hand.
                awaitUntil(20_000L, {
                    "phase=${c.state.value.phase} pos=${c.state.value.positionMilliseconds} " +
                        "buf=${f.exo().bufferedPosition} unread=${f.activePrefetchUnreadBytes()} " +
                        "speed=${f.steadySpeedKbps()} windows=${f.freshWindowCount()}"
                }) {
                    f.allFreshWindowsAtMost(150.0)
                }
                val unreadBeforeSwapSec = f.activePrefetchUnreadBytes() * 0.008 / flacBitRateKbps
                val inHandBeforeSwapSec =
                    ((f.exo().bufferedPosition - f.exo().currentPosition).coerceAtLeast(0L) / 1_000.0) + unreadBeforeSwapSec
                assertTrue(inHandBeforeSwapSec > 60.0, "Control: expected > 60 s in hand, got $inHandBeforeSwapSec s")
                assertTrue(unreadBeforeSwapSec > 12.0, "Control: expected > 12 s unread in preload file, got $unreadBeforeSwapSec s")

                // Speed up playback so the ~68 s in hand drains quickly; it must change over to a
                // lighter MP3 and keep playing instead of hanging on Buffering.
                ControllableShadowAudioTrack.speedFactor.set(4)
                awaitUntil(35_000L, {
                    "phase=${c.state.value.phase} pos=${c.state.value.positionMilliseconds} " +
                        "buf=${f.exo().bufferedPosition} unread=${f.activePrefetchUnreadBytes()} " +
                        "held=${f.isOriginalTransferHeld()} attempt=${c.state.value.attemptId} " +
                        "err=${c.state.value.error} reqs=${server.streamRequests()}"
                }) {
                    c.state.value.attemptId != null &&
                        c.state.value.attemptId != flacAttempt &&
                        c.state.value.phase == "Progressing" &&
                        c.state.value.positionMilliseconds >= 75_000L
                }
                assertEquals(flacSession, c.state.value.playbackSessionId, "Must stay in the same session across change-over")
                assertEquals(1, c.state.value.currentIndex)
                assertNull(c.state.value.error)
                assertTrue(
                    server.streamRequests().any { it.id == "s2" && it.maxBitRate == "96" },
                    "100 kbit/s line should change over to 96 kbps MP3: ${server.streamRequests()}",
                )
            }
        }
    }

    private data class StreamReq(val id: String, val format: String?, val maxBitRate: String?, val range: String?)

    private class ThrottledServer(
        private val mp3ByRate: Map<Int, ByteArray>,
        private val durationSeconds: Int,
        private val sourceBitRateKbps: Int,
        private val advertisesMp3Ranges: Boolean,
        initialKbps: Int,
        private val durationById: Map<String, Int> = emptyMap(),
        private val flacById: Map<String, ByteArray> = emptyMap(),
        private val bitRateById: Map<String, Int> = emptyMap(),
    ) : AutoCloseable {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val pool = Executors.newCachedThreadPool()
        private val requests = CopyOnWriteArrayList<StreamReq>()
        val throttleKbps = AtomicInteger(initialKbps)
        val extensionsFetched = AtomicInteger(0)
        val getSongCount = AtomicInteger(0)
        val refuseConnections = AtomicBoolean(false)
        val refuseOnGetSongAfter = AtomicInteger(Int.MAX_VALUE)
        val failGetSongId = java.util.concurrent.atomic.AtomicReference<String?>(null)
        private data class StreamHold(val id: String, val maxBitRate: String?, val remaining: AtomicLong, val gate: CountDownLatch)
        private data class ByteThrottle(val id: String, val maxBitRate: String?, val remaining: AtomicLong, val thenKbps: Int, val tripped: AtomicBoolean = AtomicBoolean(false))
        @Volatile private var streamHold: StreamHold? = null
        @Volatile private var byteThrottle: ByteThrottle? = null
        @Volatile private var closed = false
        val url: String get() = "http://127.0.0.1:${server.localPort}"

        fun holdStream(id: String, maxBitRate: String?, afterAdditionalBytes: Long, gate: CountDownLatch) {
            streamHold = StreamHold(id, maxBitRate, AtomicLong(afterAdditionalBytes), gate)
        }

        fun clearStreamHold() {
            streamHold = null
        }

        fun throttleAfterBytes(id: String, maxBitRate: String?, afterBytes: Long, thenKbps: Int) {
            byteThrottle = ByteThrottle(id, maxBitRate, AtomicLong(afterBytes), thenKbps)
        }
        val hasThrottledBytes: Boolean get() = byteThrottle?.tripped?.get() == true
        /** Only the song that was asked for slows down: the one before it can still be loading. */
        private fun kbpsFor(id: String): Int =
            byteThrottle?.takeIf { it.id == id && it.tripped.get() }?.thenKbps ?: throttleKbps.get()

        init {
            pool.submit {
                while (!closed) {
                    val socket = try { server.accept() } catch (_: Exception) { break }
                    pool.submit { handle(socket) }
                }
            }
        }

        fun streamRequests(): List<StreamReq> = requests.toList()

        private fun handle(socket: Socket) {
            socket.use { s ->
                if (refuseConnections.get()) return
                val input = s.getInputStream().bufferedReader()
                val line = input.readLine() ?: return
                val target = line.split(' ').getOrNull(1) ?: return
                val headers = mutableMapOf<String, String>()
                while (true) {
                    val h = input.readLine() ?: break
                    if (h.isEmpty()) break
                    val colon = h.indexOf(':')
                    if (colon > 0) headers[h.substring(0, colon).trim().lowercase()] = h.substring(colon + 1).trim()
                }
                val path = target.substringBefore('?')
                val query = target.substringAfter('?', "").split('&').mapNotNull { part ->
                    val eq = part.indexOf('='); if (eq > 0) part.substring(0, eq) to part.substring(eq + 1) else null
                }.toMap()
                val out = s.getOutputStream()
                when {
                    path.contains("/getOpenSubsonicExtensions") -> {
                        extensionsFetched.incrementAndGet()
                        val ext = if (advertisesMp3Ranges) """[{"name":"dulcetMp3Ranges","versions":[1]}]""" else "[]"
                        val json = """{"subsonic-response":{"status":"ok","version":"1.16.1","openSubsonic":true,"openSubsonicExtensions":$ext}}"""
                        writeJson(out, json)
                    }
                    path.contains("/getSong") -> {
                        val id = query["id"] ?: "s1"
                        if (failGetSongId.get() == id) {
                            val err = """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":70,"message":"not found"}}}"""
                            writeJson(out, err)
                            return
                        }
                        val count = getSongCount.incrementAndGet()
                        if (count > refuseOnGetSongAfter.get()) {
                            refuseConnections.set(true)
                            return
                        }
                        val dur = durationById[id] ?: durationSeconds
                        val suffix = if (id in flacById) "flac" else "wav"
                        val bitRate = bitRateById[id] ?: sourceBitRateKbps
                        val json = """{"subsonic-response":{"status":"ok","version":"1.16.1","song":{"id":"$id","title":"Automatic Song","artist":"Artist","album":"Album","duration":$dur,"bitRate":$bitRate,"suffix":"$suffix"}}}"""
                        writeJson(out, json)
                    }
                    path.contains("/stream") -> {
                        val id = query["id"] ?: "s1"
                        val format = query["format"]
                        val maxBitRate = query["maxBitRate"]
                        val rangeHeader = headers["range"]
                        requests += StreamReq(id, format, maxBitRate, rangeHeader)
                        val dur = durationById[id] ?: durationSeconds
                        val wavHeader = syntheticWavHeader(dur, sampleRate = 44_100, channels = 2)
                        val wavTotalLength = 44L + dur.toLong() * 44_100L * 4L
                        val rateInt = maxBitRate?.toIntOrNull()
                        val isMp3 = format == "mp3" && rateInt != null
                        val mp3Body = if (isMp3) mp3ByRate[rateInt] ?: mp3ByRate.values.first() else null
                        val flacBody = if (!isMp3) flacById[id] else null
                        val bodyBytes = mp3Body ?: flacBody
                        val totalSize = bodyBytes?.size?.toLong() ?: wavTotalLength
                        val mime = when {
                            isMp3 -> "audio/mpeg"
                            flacBody != null -> "audio/flac"
                            else -> "audio/wav"
                        }
                        val etag = if (isMp3) "\"etag-$id-$rateInt\"" else "\"etag-$id-orig\""
                        val canRange = !isMp3 || advertisesMp3Ranges
                        val range = if (canRange) parseRange(rangeHeader, totalSize) else null
                        val start = range?.first ?: 0L
                        val end = range?.second ?: (totalSize - 1L)
                        val len = end - start + 1L
                        val headerText = buildString {
                            if (range != null) {
                                append("HTTP/1.1 206 Partial Content\r\n")
                                append("Content-Range: bytes $start-$end/$totalSize\r\n")
                            } else {
                                append("HTTP/1.1 200 OK\r\n")
                            }
                            append("Content-Type: $mime\r\n")
                            append("Content-Length: $len\r\n")
                            if (canRange) append("Accept-Ranges: bytes\r\n")
                            append("ETag: $etag\r\n")
                            append("Connection: close\r\n\r\n")
                        }
                        out.write(headerText.toByteArray())
                        out.flush()
                        if (bodyBytes != null) streamThrottled(out, id, maxBitRate, bodyBytes, start.toInt(), len.toInt())
                        else streamWavThrottled(out, id, maxBitRate, wavHeader, start, len)
                    }
                    else -> writeJson(out, """{"subsonic-response":{"status":"ok","version":"1.16.1"}}""")
                }
            }
        }

        private fun noteBytesSent(id: String, maxBitRate: String?, bytesJustSent: Int): Boolean {
            val trigger = byteThrottle
            if (trigger != null && trigger.id == id && trigger.maxBitRate == maxBitRate) {
                if (trigger.remaining.addAndGet(-bytesJustSent.toLong()) <= 0L) trigger.tripped.set(true)
            }
            val hold = streamHold ?: return false
            if (hold.id != id || hold.maxBitRate != maxBitRate) return false
            if (hold.remaining.addAndGet(-bytesJustSent.toLong()) <= 0L) {
                hold.gate.await(30, TimeUnit.SECONDS)
                return refuseConnections.get()
            }
            return false
        }

        private fun streamWavThrottled(out: java.io.OutputStream, id: String, maxBitRate: String?, wavHeader: ByteArray, start: Long, length: Long) {
            var sent = 0L
            val chunk = ByteArray(4_096)
            var nextDueNs = System.nanoTime()
            while (sent < length && !closed && !refuseConnections.get()) {
                val n = minOf(chunk.size.toLong(), length - sent).toInt()
                val pos = start + sent
                if (pos < wavHeader.size) {
                    val hdrCount = minOf(n, (wavHeader.size - pos).toInt())
                    wavHeader.copyInto(chunk, 0, pos.toInt(), pos.toInt() + hdrCount)
                    if (hdrCount < n) chunk.fill(0, hdrCount, n)
                } else {
                    chunk.fill(0, 0, n)
                }
                val kbps = kbpsFor(id)
                if (kbps > 0) {
                    val chunkNs = (n.toLong() * 8_000_000L) / kbps.toLong()
                    nextDueNs = maxOf(nextDueNs, System.nanoTime()) + chunkNs
                    val sleepNs = nextDueNs - System.nanoTime()
                    if (sleepNs > 0L) {
                        try { Thread.sleep(sleepNs / 1_000_000L, (sleepNs % 1_000_000L).toInt()) }
                        catch (_: InterruptedException) { return }
                    }
                }
                try { out.write(chunk, 0, n); out.flush() } catch (_: Exception) { return }
                sent += n
                if (noteBytesSent(id, maxBitRate, n)) return
            }
        }

        private fun streamThrottled(out: java.io.OutputStream, id: String, maxBitRate: String?, body: ByteArray, start: Int, length: Int) {
            var sent = 0
            var nextDueNs = System.nanoTime()
            while (sent < length && !closed && !refuseConnections.get()) {
                val kbps = kbpsFor(id)
                val chunkSize = if (kbps in 1..200) 512 else 4_096
                val n = minOf(chunkSize, length - sent)
                if (kbps > 0) {
                    val chunkNs = (n.toLong() * 8_000_000L) / kbps.toLong()
                    nextDueNs = maxOf(nextDueNs, System.nanoTime()) + chunkNs
                    val sleepNs = nextDueNs - System.nanoTime()
                    if (sleepNs > 0L) {
                        try { Thread.sleep(sleepNs / 1_000_000L, (sleepNs % 1_000_000L).toInt()) }
                        catch (_: InterruptedException) { return }
                    }
                }
                try {
                    out.write(body, start + sent, n)
                    out.flush()
                } catch (_: Exception) { return }
                sent += n
                if (noteBytesSent(id, maxBitRate, n)) return
            }
        }

        private fun parseRange(header: String?, total: Long): Pair<Long, Long>? {
            if (header == null || !header.startsWith("bytes=")) return null
            val spec = header.removePrefix("bytes=").trim()
            val dash = spec.indexOf('-')
            if (dash < 0) return null
            val start = spec.substring(0, dash).toLongOrNull() ?: return null
            val endStr = spec.substring(dash + 1)
            val end = if (endStr.isEmpty()) total - 1 else (endStr.toLongOrNull() ?: return null).coerceAtMost(total - 1)
            return if (start in 0..end && end < total) start to end else null
        }

        private fun writeJson(out: java.io.OutputStream, json: String) {
            val bytes = json.toByteArray()
            val h = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
            out.write(h.toByteArray()); out.write(bytes); out.flush()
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
        private val dbName = "automatic-${UUID.randomUUID()}.db"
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
                    val client = AuthenticatedEndpointClient(AuthenticatedEndpointCredentials(baseUrl, "fixture", "fixture", true), "test.song")
                    try { client.request("getSong", mapOf("id" to id)) } finally { client.close() }
                },
                resolve = null,
                enqueueDelivery = onDelivery,
                localPlans = localPlans,
            ),
            serverContact = serverContact,
        )

        fun exo(): ExoPlayer = (AndroidPlaybackController::class.java.getDeclaredField("engine")
            .apply { isAccessible = true }.get(controller) as AndroidMedia3Engine).player as ExoPlayer

        @Suppress("UNCHECKED_CAST")
        fun attemptGain(attemptId: String): Float {
            val map = AndroidPlaybackController::class.java.getDeclaredField("attemptGains")
                .apply { isAccessible = true }.get(controller) as Map<String, Float>
            return map[attemptId] ?: 1f
        }

        @Suppress("UNCHECKED_CAST")
        fun isPreloadComplete(): Boolean {
            val attempt = AndroidPlaybackController::class.java.getDeclaredField("preloadAttempt")
                .apply { isAccessible = true }.get(controller) as AttemptId? ?: return false
            val resources = AndroidPlaybackController::class.java.getDeclaredField("prefetchResources")
                .apply { isAccessible = true }.get(controller) as Map<AttemptId, AndroidPrefetchPlaybackResource>
            return resources[attempt]?.isComplete == true
        }

        fun recordSlowWindows(speedKbps: Double, count: Int) {
            val estimator = AndroidPlaybackController::class.java.getDeclaredField("speedEstimator")
                .apply { isAccessible = true }.get(controller) as PlaybackSpeedEstimator
            val now = estimator.now()
            repeat(count) { i -> estimator.noteWindow(speedKbps, now + i * 0.001) }
        }

        fun isOriginalTransferHeld(): Boolean {
            val factory = AndroidPlaybackController::class.java.getDeclaredField("activeDataSourceFactory")
                .apply { isAccessible = true }.get(controller) as AndroidPlaybackDataSourceFactory?
            return factory?.isHeld == true
        }

        fun hasCurrentRead(): Boolean = AndroidPlaybackController::class.java.getDeclaredField("currentRead")
            .apply { isAccessible = true }.get(controller) != null

        @Suppress("UNCHECKED_CAST")
        fun preloadContiguousBytes(): Long {
            val attempt = AndroidPlaybackController::class.java.getDeclaredField("preloadAttempt")
                .apply { isAccessible = true }.get(controller) as AttemptId? ?: return 0L
            val resources = AndroidPlaybackController::class.java.getDeclaredField("prefetchResources")
                .apply { isAccessible = true }.get(controller) as Map<AttemptId, AndroidPrefetchPlaybackResource>
            return resources[attempt]?.contiguousBytes ?: 0L
        }

        @Suppress("UNCHECKED_CAST")
        fun activePrefetchUnreadBytes(): Long {
            val plan = AndroidPlaybackController::class.java.getDeclaredField("activePlan")
                .apply { isAccessible = true }.get(controller) as PlaybackPlan? ?: return 0L
            val attempt = plan.androidAttemptId ?: return 0L
            val resources = AndroidPlaybackController::class.java.getDeclaredField("prefetchResources")
                .apply { isAccessible = true }.get(controller) as Map<AttemptId, AndroidPrefetchPlaybackResource>
            return resources[attempt]?.unreadContiguousBytes ?: 0L
        }

        fun steadySpeedKbps(): Int {
            val estimator = AndroidPlaybackController::class.java.getDeclaredField("speedEstimator")
                .apply { isAccessible = true }.get(controller) as PlaybackSpeedEstimator
            return estimator.steadySpeedKbps()
        }

        fun freshWindowCount(): Int {
            val estimator = AndroidPlaybackController::class.java.getDeclaredField("speedEstimator")
                .apply { isAccessible = true }.get(controller) as PlaybackSpeedEstimator
            return estimator.freshWindows().size
        }

        fun allFreshWindowsAtMost(maxKbps: Double): Boolean {
            val estimator = AndroidPlaybackController::class.java.getDeclaredField("speedEstimator")
                .apply { isAccessible = true }.get(controller) as PlaybackSpeedEstimator
            val fresh = estimator.freshWindows()
            return fresh.size >= PlaybackSpeedEstimator.MAX_WINDOWS && fresh.all { it.speedKbps <= maxKbps }
        }

        override fun close() {
            controller.close(); store.close(); context.deleteDatabase(dbName)
            AndroidServerIdentity.requireValidation(OWNER)
        }
    }

    @Implements(AudioTrack::class)
    class ControllableShadowAudioTrack : ShadowAudioTrack() {
        @RealObject private lateinit var realTrack: AudioTrack
        private var nextDueNs = 0L

        @Implementation
        fun write(audioData: ByteBuffer, sizeInBytes: Int, writeMode: Int): Int {
            if (writeMode == AudioTrack.WRITE_NON_BLOCKING && sizeInBytes > 0) {
                val now = System.nanoTime()
                if (now < nextDueNs) return 0
                val byteRate = realTrack.sampleRate.coerceAtLeast(8_000).toLong() *
                    realTrack.channelCount.coerceAtLeast(1) * 2L
                val factor = speedFactor.get().coerceAtLeast(1).toLong()
                val writeNs = sizeInBytes.toLong() * 1_000_000_000L / byteRate / factor
                nextDueNs = maxOf(now - 20_000_000L, nextDueNs) + writeNs
            }
            return Shadow.directlyOn(
                realTrack, AudioTrack::class.java, "write",
                ClassParameter.from(ByteBuffer::class.java, audioData),
                ClassParameter.from(Int::class.javaPrimitiveType!!, sizeInBytes),
                ClassParameter.from(Int::class.javaPrimitiveType!!, writeMode),
            )
        }

        companion object {
            val speedFactor = AtomicInteger(1)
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
        const val OWNER = "provider:automatic-quality"

        fun registerTestMp3Decoder() {
            val format = MediaFormat.createAudioFormat("audio/mpeg", 44_100, 2)
            val caps = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                .setMediaFormat(format)
                .setIsEncoder(false)
                .build()
            val codecInfo = MediaCodecInfoBuilder.newBuilder()
                .setName("OMX.test.mp3.decoder")
                .setIsEncoder(false)
                .setIsSoftwareOnly(true)
                .setCapabilities(caps)
                .build()
            ShadowMediaCodecList.addCodec(codecInfo)
            val pcmFrame = ByteArray(1152 * 2 * 2) // 1152 stereo 16-bit PCM samples per MPEG-1 Layer III frame
            ShadowMediaCodec.addDecoder(
                "OMX.test.mp3.decoder",
                ShadowMediaCodec.CodecConfig(4_096, 8_192, object : ShadowMediaCodec.CodecConfig.Codec {
                    override fun process(input: ByteBuffer, output: ByteBuffer) {
                        input.position(input.limit())
                        val take = minOf(pcmFrame.size, output.remaining())
                        output.put(pcmFrame, 0, take)
                    }
                }),
            )
        }

        fun registerTestFlacDecoder() {
            val format = MediaFormat.createAudioFormat("audio/flac", 44_100, 1)
            val caps = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                .setMediaFormat(format)
                .setIsEncoder(false)
                .build()
            val codecInfo = MediaCodecInfoBuilder.newBuilder()
                .setName("OMX.test.flac.decoder")
                .setIsEncoder(false)
                .setIsSoftwareOnly(true)
                .setCapabilities(caps)
                .build()
            ShadowMediaCodecList.addCodec(codecInfo)
            val pcmFrame = ByteArray(4_096 * 2) // 4096 mono 16-bit PCM samples per FLAC frame
            ShadowMediaCodec.addDecoder(
                "OMX.test.flac.decoder",
                ShadowMediaCodec.CodecConfig(16_384, 16_384, object : ShadowMediaCodec.CodecConfig.Codec {
                    override fun process(input: ByteBuffer, output: ByteBuffer) {
                        input.position(input.limit())
                        val take = minOf(pcmFrame.size, output.remaining())
                        output.put(pcmFrame, 0, take)
                    }
                }),
            )
        }

        /** Valid 44.1 kHz 16-bit mono verbatim FLAC stream (~705 kbit/s) accepted by Media3 FlacExtractor. */
        fun syntheticFlac(durationSeconds: Int): ByteArray {
            val blockSize = 4_096
            val sampleRate = 44_100
            val frameCount = ((durationSeconds.toLong() * sampleRate) / blockSize).toInt().coerceAtLeast(1)
            val totalSamples = frameCount.toLong() * blockSize
            val out = ByteArrayOutputStream(frameCount * (blockSize * 2 + 12) + 64)
            out.write(byteArrayOf('f'.code.toByte(), 'L'.code.toByte(), 'a'.code.toByte(), 'C'.code.toByte()))
            // STREAMINFO block (last = 0x80, length = 34).
            out.write(byteArrayOf(0x80.toByte(), 0x00, 0x00, 0x22))
            val info = ByteBuffer.allocate(34).order(ByteOrder.BIG_ENDIAN)
            info.putShort(blockSize.toShort()) // minBlockSize
            info.putShort(blockSize.toShort()) // maxBlockSize
            info.put(0); info.put(0); info.put(0) // minFrameSize (unknown)
            info.put(0); info.put(0); info.put(0) // maxFrameSize (unknown)
            val packed = (sampleRate.toLong() shl 44) or (0L shl 41) or (15L shl 36) or (totalSamples and 0xF_FFFF_FFFFL)
            info.putLong(packed)
            info.put(ByteArray(16)) // MD5 (unset)
            out.write(info.array())

            val silenceSubframe = ByteArray(1 + blockSize * 2).apply { this[0] = 0x02 } // verbatim, 0 wasted bits
            val headerBuf = ByteArray(10)
            for (i in 0 until frameCount) {
                var hLen = 0
                headerBuf[hLen++] = 0xFF.toByte()
                headerBuf[hLen++] = 0xF8.toByte() // sync + fixed blocksize
                headerBuf[hLen++] = 0xC9.toByte() // 4096 samples, 44.1 kHz
                headerBuf[hLen++] = 0x08.toByte() // mono, 16-bit
                when {
                    i < 0x80 -> headerBuf[hLen++] = i.toByte()
                    i < 0x800 -> {
                        headerBuf[hLen++] = (0xC0 or (i ushr 6)).toByte()
                        headerBuf[hLen++] = (0x80 or (i and 0x3F)).toByte()
                    }
                    else -> {
                        headerBuf[hLen++] = (0xE0 or (i ushr 12)).toByte()
                        headerBuf[hLen++] = (0x80 or ((i ushr 6) and 0x3F)).toByte()
                        headerBuf[hLen++] = (0x80 or (i and 0x3F)).toByte()
                    }
                }
                headerBuf[hLen++] = flacCrc8(headerBuf, hLen - 1)
                val crc16 = flacCrc16(headerBuf, hLen, silenceSubframe)
                out.write(headerBuf, 0, hLen)
                out.write(silenceSubframe)
                out.write((crc16 ushr 8) and 0xFF)
                out.write(crc16 and 0xFF)
            }
            return out.toByteArray()
        }

        private fun flacCrc8(data: ByteArray, length: Int): Byte {
            var crc = 0
            for (i in 0 until length) {
                crc = crc xor (data[i].toInt() and 0xFF)
                repeat(8) { crc = if ((crc and 0x80) != 0) ((crc shl 1) xor 0x07) and 0xFF else (crc shl 1) and 0xFF }
            }
            return crc.toByte()
        }

        private fun flacCrc16(header: ByteArray, headerLen: Int, body: ByteArray): Int {
            var crc = 0
            fun feed(b: Byte) {
                crc = crc xor ((b.toInt() and 0xFF) shl 8)
                repeat(8) { crc = if ((crc and 0x8000) != 0) ((crc shl 1) xor 0x8005) and 0xFFFF else (crc shl 1) and 0xFFFF }
            }
            for (i in 0 until headerLen) feed(header[i])
            for (b in body) feed(b)
            return crc
        }

        fun syntheticWavHeader(seconds: Int, sampleRate: Int, channels: Int): ByteArray {
            val blockAlign = channels * 2
            val byteRate = sampleRate * blockAlign
            val data = seconds * byteRate
            val buf = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            buf.put("RIFF".toByteArray()); buf.putInt(36 + data); buf.put("WAVE".toByteArray())
            buf.put("fmt ".toByteArray()); buf.putInt(16); buf.putShort(1); buf.putShort(channels.toShort())
            buf.putInt(sampleRate); buf.putInt(byteRate); buf.putShort(blockAlign.toShort()); buf.putShort(16)
            buf.put("data".toByteArray()); buf.putInt(data)
            return buf.array()
        }

        /** Valid constant-bitrate MPEG-1 Layer III frames at 44.1 kHz stereo. */
        fun syntheticMp3(durationSeconds: Int, bitrateKbps: Int): ByteArray {
            val frames = ((durationSeconds * 44_100L) / 1152L).toInt().coerceAtLeast(1)
            return indexedMp3(frameCount = frames, bitrateKbps = bitrateKbps)
        }

        /** Constant-bitrate MP3 frames where bytes 4..7 of each frame carry its big-endian index. */
        fun indexedMp3(frameCount: Int, bitrateKbps: Int): ByteArray {
            val bitrateIndex = when (bitrateKbps) {
                96 -> 7
                128 -> 9
                192 -> 11
                256 -> 13
                320 -> 14
                else -> error("unsupported bitrate $bitrateKbps")
            }
            val frameSize = (144 * bitrateKbps * 1000) / 44_100
            val out = ByteArray(frameCount * frameSize)
            val b2 = (bitrateIndex shl 4).toByte() // 44.1 kHz (00), padding=0, private=0
            for (i in 0 until frameCount) {
                val off = i * frameSize
                out[off] = 0xFF.toByte()
                out[off + 1] = 0xFB.toByte() // MPEG-1, Layer III, no CRC
                out[off + 2] = b2
                out[off + 3] = 0x00.toByte() // stereo
                out[off + 4] = (i ushr 24).toByte()
                out[off + 5] = (i ushr 16).toByte()
                out[off + 6] = (i ushr 8).toByte()
                out[off + 7] = i.toByte()
            }
            return out
        }
    }
}
