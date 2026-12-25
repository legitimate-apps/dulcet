package com.legitimateapps.dulcet.core

import android.content.Context
import android.media.AudioTrack
import android.net.Uri
import android.os.Handler
import android.os.Looper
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
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.coroutines.CoroutineContext
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [AndroidSoundCheckTest.CapturingShadowAudioTrack::class])
@OptIn(ExperimentalCoroutinesApi::class)
class AndroidSoundCheckTest {
    @Before fun setUp() {
        val handler = Handler(Looper.getMainLooper())
        Dispatchers.setMain(object : MainCoroutineDispatcher() {
            override val immediate: MainCoroutineDispatcher get() = this
            override fun isDispatchNeeded(context: CoroutineContext) = Looper.myLooper() != handler.looper
            override fun dispatch(context: CoroutineContext, block: Runnable) { handler.post(block) }
        })
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("listening-session", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences(SoundCheck.PREFERENCES_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        CapturingShadowAudioTrack.reset()
    }

    @After fun tearDown() {
        CapturingShadowAudioTrack.reset()
        Dispatchers.resetMain()
    }

    @Test fun arithmeticAndLimits() {
        assertNull(SoundCheck.gain(enabled = false, trackGainDb = -8.0, trackPeak = null))
        assertNull(SoundCheck.gain(enabled = true, trackGainDb = -8.0, trackPeak = null, isAtmos = true))
        for (bad in listOf(null, Double.NaN, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY, -40.01, 40.01)) {
            assertNull(SoundCheck.gain(enabled = true, trackGainDb = bad, trackPeak = null), "gain=$bad")
        }
        assertEquals(0.5011872f, SoundCheck.gain(true, -8.0, null)!!, 1e-5f)
        assertEquals(0.25118864f, SoundCheck.gain(true, -14.0, null)!!, 1e-5f)
        assertEquals(0.1f, SoundCheck.gain(true, -22.0, null)!!, 1e-6f)
        assertEquals(0.1f, SoundCheck.gain(true, -40.0, null)!!, 1e-6f)
        for (loud in listOf(-2.0, 0.0, 6.0, 40.0)) {
            assertEquals(1f, SoundCheck.gain(true, loud, null)!!, 1e-6f)
        }
        assertEquals(0.5f, SoundCheck.gain(true, 0.0, 2.0)!!, 1e-6f)
        assertEquals(0.25f, SoundCheck.gain(true, -8.0, 4.0)!!, 1e-6f)
        assertEquals(0.5011872f, SoundCheck.gain(true, -8.0, 1.5)!!, 1e-5f)
        assertEquals(0.1f, SoundCheck.gain(true, 0.0, 10.0)!!, 1e-6f)
        for (ignoredPeak in listOf(0.0, -1.0, 0.9, 1.0, 10.01, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertEquals(0.5011872f, SoundCheck.gain(true, -8.0, ignoredPeak)!!, 1e-5f, "peak=$ignoredPeak")
        }
    }

    @Test fun gaplessPreparedBoundaryAndSwitchTogglePlayEachSongAtItsOwnLevel() {
        val amp = 16_000.toShort()
        val s1Expected = (amp * SoundCheck.gain(true, -8.0, null)!!).roundToInt() // ~8019
        val s2Expected = (-amp * SoundCheck.gain(true, -14.0, null)!!).roundToInt() // ~-4019
        TestServer(
            mapOf(
                "s1" to constantWave(seconds = 20, sample = amp),
                "s2" to constantWave(seconds = 20, sample = (-amp).toShort()),
                "s3" to constantWave(seconds = 6, sample = amp),
            ),
        ).use { server ->
            Fixture(server.url).use { f ->
                // Store s1's gain only in cache_track to verify stored-song fallback when AndroidTrack omits it.
                f.store.database.seenCacheQueries.insertTrack(
                    server_id = "provider", raw_id = "s1", album_raw_id = "alb-1", album_ordinal = 0,
                    title = "Song s1", normalized_title = "song s1", album_title = "Album",
                    normalized_album_title = "album", artist_name = "Artist", artist_raw_id = null,
                    disc_number = 1, track_number = 1, duration_milliseconds = 20_000, source_container = "wav",
                    artwork_key = null, starred = null, starred_at = null, user_rating = null, play_count = null,
                    played = null, fetched_at_wall = 1, fetched_epoch = null, issue_seq = 1, last_access_wall = 1,
                    atmos = 0, track_gain_db = -8.0, track_peak = null, genre = null,
                )
                val c = f.controller
                c.setAutoplay(false)
                c.setCrossfade(0)
                c.setSoundCheck(true)
                c.playQueue(
                    listOf(
                        AndroidTrack("provider", "s1", "Song s1", albumRawId = "alb-1", durationMilliseconds = 20_000),
                        AndroidTrack("provider", "s2", "Song s2", albumRawId = "alb-1", durationMilliseconds = 20_000, trackGainDb = -14.0),
                        AndroidTrack("provider", "s3", "Song s3", albumRawId = "alb-1", durationMilliseconds = 6_000, trackGainDb = -14.0),
                    ),
                    0, AndroidQueueSource.Album, "Album", "alb-1",
                )

                awaitUntil(10_000L, { "s1->s2 preload items=${f.exo().mediaItemCount} pos=${f.exo().currentPosition}" }) {
                    f.exo().mediaItemCount == 2 && CapturingShadowAudioTrack.count() > 0
                }
                c.seek(19_600L)
                awaitUntil(10_000L, { "s1->s2 advance idx=${c.state.value.currentIndex} pos=${f.exo().currentPosition}" }) {
                    c.state.value.currentIndex == 1 && f.exo().mediaItemCount == 2 && f.preloadAttempt() != null
                }

                // Every sample before the first negative sample belongs to s1; every negative sample to s2.
                // Check the tail right up to the boundary (skipping Media3's short anti-click seek fade-in)
                // and every sample of s2 from sample 0 across the gapless handover.
                val beforeToggle = CapturingShadowAudioTrack.snapshot()
                val firstS2 = beforeToggle.indexOfFirst { it < 0 }
                assertTrue(firstS2 >= 500, "Expected s1 positive samples before s2 negative samples, got firstS2=$firstS2")
                val s1Samples = beforeToggle.subList(0, firstS2)
                val s1Tail = s1Samples.takeLast(500)
                val s2EarlySamples = beforeToggle.subList(firstS2, beforeToggle.size)
                assertTrue(s1Samples.max() <= s1Expected + 1, "s1 must never exceed $s1Expected; max=${s1Samples.max()}")
                assertTrue(s1Tail.all { abs(it - s1Expected) <= 1 },
                    "s1 tail must stay at $s1Expected up to its last sample; min=${s1Tail.min()}, max=${s1Tail.max()}, last=${s1Tail.last()}")
                assertTrue(s2EarlySamples.isNotEmpty() && s2EarlySamples.all { abs(it - s2Expected) <= 1 },
                    "s2 must start at $s2Expected from sample 0; first=${s2EarlySamples.firstOrNull()}, min=${s2EarlySamples.minOrNull()}, max=${s2EarlySamples.maxOrNull()}")

                // Toggle Sound Check OFF while s2 is playing and s3 is already prepared ahead.
                val preparedS3BeforeToggle = f.preloadAttempt()
                CapturingShadowAudioTrack.reset()
                c.setSoundCheck(false)
                awaitUntil(10_000L, { "s3 re-preload attempt=${f.preloadAttempt()} items=${f.exo().mediaItemCount}" }) {
                    val after = f.preloadAttempt()
                    after != null && after != preparedS3BeforeToggle && f.exo().mediaItemCount == 2
                }
                assertNotEquals(preparedS3BeforeToggle, f.preloadAttempt())
                c.seek(19_600L)
                awaitUntil(10_000L, { "s2->s3 advance idx=${c.state.value.currentIndex} samples=${CapturingShadowAudioTrack.count()}" }) {
                    c.state.value.currentIndex == 2 && CapturingShadowAudioTrack.hasPositive()
                }

                val afterToggle = CapturingShadowAudioTrack.snapshot()
                val firstS3 = afterToggle.indexOfFirst { it > 0 }
                assertTrue(firstS3 >= 500, "Expected remaining s2 negative samples before s3 positive samples, got firstS3=$firstS3")
                val s2Remaining = afterToggle.subList(0, firstS3)
                val s2Tail = s2Remaining.takeLast(500)
                val s3Samples = afterToggle.subList(firstS3, afterToggle.size)
                assertTrue(s2Remaining.min() >= s2Expected - 1, "Playing s2 must never jump louder than $s2Expected; min=${s2Remaining.min()}")
                assertTrue(s2Tail.all { abs(it - s2Expected) <= 1 },
                    "Turning off Sound Check must leave playing s2 at $s2Expected; min=${s2Tail.min()}, max=${s2Tail.max()}, last=${s2Tail.last()}")
                assertTrue(s3Samples.all { it.toInt() == amp.toInt() },
                    "Re-prepared s3 must play untouched at $amp from sample 0; first=${s3Samples.first()}, min=${s3Samples.min()}, max=${s3Samples.max()}")
            }
        }
    }

    private class Fixture(baseUrl: String) : AutoCloseable {
        private val context = RuntimeEnvironment.getApplication()
        private val dbName = "soundcheck-${UUID.randomUUID()}.db"
        val store = DulcetDatabaseStore.open(DulcetDriverFactory(context, dbName).createDriver())
        val controller = AndroidPlaybackController(
            context, PlaybackEndpointAccount("provider", baseUrl, "fixture", "fixture", true),
            AndroidPlaybackControllerBoundaries(
                store = store, player = null, prepareSource = null, loadSong = ::songJson,
                resolve = { r ->
                    PlaybackResolutionResult.Resolved(RemotePlaybackWirePlan(
                        r.playbackSessionId, r.attemptId, r.itemId, PlaybackDeliveryPath.Legacy,
                        PlaybackDeliveryProtocol.HttpProgressive, AudioContainer.Wav,
                        PlaybackWireTranscodeDecision.LegacyHint(null, null),
                        endpoint = "stream", parameters = mapOf("id" to r.itemId.rawId), resolutionRequest = r,
                    ))
                },
                enqueueDelivery = {},
            ),
        )

        fun exo(): ExoPlayer = (AndroidPlaybackController::class.java.getDeclaredField("engine")
            .apply { isAccessible = true }.get(controller) as AndroidMedia3Engine).player as ExoPlayer

        fun preloadAttempt(): AttemptId? = AndroidPlaybackController::class.java.getDeclaredField("preloadAttempt")
            .apply { isAccessible = true }.get(controller) as? AttemptId

        override fun close() { controller.close(); store.close(); context.deleteDatabase(dbName) }
    }

    private class TestServer(private val bodies: Map<String, ByteArray>) : AutoCloseable {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val pool = Executors.newCachedThreadPool()
        @Volatile private var closed = false
        val url: String = "http://127.0.0.1:${server.localPort}"

        init { pool.submit { while (!closed) { val s = try { server.accept() } catch (_: Exception) { break }; pool.submit { handle(s) } } } }

        private fun handle(socket: java.net.Socket) {
            socket.use { s ->
                val reader = s.getInputStream().bufferedReader()
                val target = reader.readLine()?.split(" ")?.getOrNull(1) ?: return
                var range: String? = null
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Range:", ignoreCase = true)) range = line.substringAfter(":").trim()
                }
                val id = Uri.parse("http://localhost$target").getQueryParameter("id").orEmpty()
                val body = bodies[id] ?: return
                val match = range?.let { Regex("bytes=([0-9]+)-([0-9]*)").matchEntire(it) }
                val start = match?.groupValues?.get(1)?.toInt()?.coerceIn(0, body.lastIndex) ?: 0
                val end = match?.groupValues?.get(2)?.toIntOrNull()?.coerceAtMost(body.lastIndex) ?: body.lastIndex
                val header = if (match != null) "HTTP/1.1 206 Partial Content\r\nContent-Type: audio/wav\r\nAccept-Ranges: bytes\r\nContent-Range: bytes $start-$end/${body.size}\r\nContent-Length: ${end - start + 1}\r\nConnection: close\r\n\r\n"
                else "HTTP/1.1 200 OK\r\nContent-Type: audio/wav\r\nAccept-Ranges: bytes\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                val out = s.getOutputStream()
                out.write(header.toByteArray())
                out.write(body, start, end - start + 1)
                out.flush()
            }
        }

        override fun close() { closed = true; runCatching { server.close() }; pool.shutdownNow() }
    }

    @Implements(AudioTrack::class)
    class CapturingShadowAudioTrack : ShadowAudioTrack() {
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
            val pos = audioData.position()
            val written: Int = Shadow.directlyOn(
                realTrack, AudioTrack::class.java, "write",
                ClassParameter.from(ByteBuffer::class.java, audioData),
                ClassParameter.from(Int::class.javaPrimitiveType!!, sizeInBytes),
                ClassParameter.from(Int::class.javaPrimitiveType!!, writeMode),
            )
            if (written >= 2) {
                val dup = audioData.duplicate().order(ByteOrder.LITTLE_ENDIAN)
                synchronized(samples) {
                    var i = pos
                    val end = pos + written
                    while (i + 1 < end) {
                        val sample = dup.getShort(i)
                        if (sample.toInt() != 0) samples.add(sample)
                        i += 2
                    }
                }
            }
            return written
        }

        companion object {
            private val samples = ArrayList<Short>()
            fun reset() = synchronized(samples) { samples.clear() }
            fun count(): Int = synchronized(samples) { samples.size }
            fun hasPositive(): Boolean = synchronized(samples) { samples.any { it > 0 } }
            fun snapshot(): List<Short> = synchronized(samples) { samples.toList() }
        }
    }

    private fun awaitUntil(timeoutMs: Long = 5_000L, detail: () -> String = { "" }, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50L))
            if (predicate()) return
            Thread.sleep(5L)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(predicate(), "Timed out: ${detail()}")
    }

    private companion object {
        fun songJson(id: String) = AuthenticatedEndpointResponse(
            200, """{"subsonic-response":{"status":"ok","song":{"id":"$id","title":"Song $id","duration":20,"suffix":"wav"}}}""".toByteArray(),
            "<redacted-url>", AuthenticatedEndpointResponseHeaders("application/json", null, null, null, null),
            RequestTrace.observed("getSong", "GET", "<redacted-url>", AuthenticationLocation.None,
                emptySet(), emptySet(), emptySet(), AccountConnectionContract.protocolVersion, null),
        )

        fun constantWave(seconds: Int, sample: Short, sampleRate: Int = 8_000): ByteArray {
            val samples = seconds * sampleRate
            val data = samples * 2
            val buf = ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN)
            buf.put("RIFF".toByteArray()); buf.putInt(36 + data); buf.put("WAVE".toByteArray())
            buf.put("fmt ".toByteArray()); buf.putInt(16); buf.putShort(1); buf.putShort(1)
            buf.putInt(sampleRate); buf.putInt(sampleRate * 2); buf.putShort(2); buf.putShort(16)
            buf.put("data".toByteArray()); buf.putInt(data)
            repeat(samples) { buf.putShort(sample) }
            return buf.array()
        }
    }
}
