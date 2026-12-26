package com.legitimateapps.dulcet

import android.os.Looper
import com.legitimateapps.dulcet.core.*
import com.legitimateapps.dulcet.library.LibrarySession
import com.legitimateapps.dulcet.library.OutsideAlbum
import com.legitimateapps.dulcet.library.OutsideSong
import com.legitimateapps.dulcet.playback.PlaybackBinding
import com.legitimateapps.dulcet.search.SearchAccount
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

/**
 * End-to-end phone tests for streaming service songs against a real loopback HTTP server,
 * the real [AndroidLibraryReader] / [LibrarySession], and the real [AndroidPlaybackController] queue.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ServiceSongsIntegrationTest {
    private val context = RuntimeEnvironment.getApplication()
    private val provider = "provider:service-songs-${UUID.randomUUID()}"
    private lateinit var server: ServiceSongsLoopbackServer
    private var session: LibrarySession? = null
    private var controller: AndroidPlaybackController? = null

    @Before fun setUp() {
        server = ServiceSongsLoopbackServer()
    }

    @After fun tearDown() {
        controller?.close()
        session?.close()
        closeReader()
        server.close()
        context.deleteDatabase("dulcet.db")
    }

    @Test fun albumWithSongsOneAndFourMissingStartsWithOneAndGetsFourAtItsPlace() {
        val releaseFour = CountDownLatch(1)
        val fourRequested = CountDownLatch(1)
        server.connectedServices = listOf("apple_music")
        server.onFind = { keys, _ ->
            when {
                "song-1" in keys -> """
                    {"found":[{"key":"song-1","song":{"id":"svc-1","title":"One","artist":"Artist","duration":180,"suffix":"mp3","dulcetService":"apple_music"}}],
                     "waiting":["song-4"],"missing":[],"albumFound":true}
                """.trimIndent()
                "song-4" in keys -> {
                    fourRequested.countDown()
                    assertTrue(releaseFour.await(10, TimeUnit.SECONDS), "song-4 request released")
                    """
                        {"found":[{"key":"song-4","song":{"id":"svc-4","title":"Four","artist":"Artist","duration":200,"suffix":"mp3","dulcetService":"apple_music"}}],
                         "waiting":[],"missing":[],"albumFound":true}
                    """.trimIndent()
                }
                else -> """{"found":[],"waiting":[],"missing":[],"albumFound":true}"""
            }
        }

        val (lib, playback, binding) = openStack()
        lib.streamingServices.opened()
        await("streaming service connected") { lib.streamingServices.state.value.canPlay }

        val albumItem = discoverItem("album-1", "album", "Album")
        val songs = listOf(
            OutsideSong(discoverItem("song-1", "song", "One")),
            OutsideSong(discoverItem("song-2", "song", "Two"), track = localTrack("local-2", "Two")),
            OutsideSong(discoverItem("song-3", "song", "Three"), track = localTrack("local-3", "Three")),
            OutsideSong(discoverItem("song-4", "song", "Four")),
        )
        lib.streamingServices.songs.play(
            songs = songs,
            playback = binding,
            album = OutsideAlbum(albumItem, trackCount = 4),
            source = AndroidQueueSource.Album,
            sourceRawId = "lib-album",
            name = "Album",
        )

        // Starts immediately with song 1 + already-held songs 2 & 3 while song 4 is still waiting.
        await("starts with song 1 and held songs 2 & 3") {
            playback.state.value.queue.map { it.track.rawId } == listOf("svc-1", "local-2", "local-3")
        }
        assertEquals(0, playback.state.value.currentIndex)
        assertTrue(fourRequested.await(10, TimeUnit.SECONDS), "filler asks for waiting song 4")

        // Play Next chosen by the listener stays right after song 1 when song 4 arrives.
        assertTrue(playback.addToQueue(
            listOf(localTrack("next-track", "Next")),
            AndroidQueueInsertion.PlayNext,
            AndroidQueueSource.Library,
            "Library",
        ))
        await("play next inserted") {
            playback.state.value.queue.map { it.track.rawId } == listOf("svc-1", "next-track", "local-2", "local-3")
        }

        releaseFour.countDown()
        await("song 4 placed at its position") {
            playback.state.value.queue.map { it.track.rawId } == listOf("svc-1", "next-track", "local-2", "local-3", "svc-4")
        }
        assertEquals("svc-1", lib.streamingServices.songs.state.value.found["song-1"]?.rawId)
        assertEquals("svc-4", lib.streamingServices.songs.state.value.found["song-4"]?.rawId)
    }

    @Test fun startingSomethingElseWhileLookingLeavesNewQueueAlone() {
        val findStarted = CountDownLatch(1)
        val releaseFind = CountDownLatch(1)
        server.connectedServices = listOf("soundcloud")
        server.onFind = { keys, _ ->
            findStarted.countDown()
            assertTrue(releaseFind.await(10, TimeUnit.SECONDS), "held find released")
            val found = keys.joinToString(",") { key ->
                """{"key":"$key","song":{"id":"svc-$key","title":"$key","artist":"Artist","duration":180,"suffix":"mp3","dulcetService":"soundcloud"}}"""
            }
            """{"found":[$found],"waiting":[],"missing":[],"albumFound":true}"""
        }

        val (lib, playback, binding) = openStack()
        lib.streamingServices.opened()
        await("streaming service connected") { lib.streamingServices.state.value.canPlay }

        val songs = listOf(
            OutsideSong(discoverItem("s-1", "song", "One"), track = localTrack("local-1", "One")),
            OutsideSong(discoverItem("s-2", "song", "Two")),
        )
        lib.streamingServices.songs.play(
            songs = songs,
            playback = binding,
            album = OutsideAlbum(discoverItem("alb", "album", "Album"), trackCount = 2),
            source = AndroidQueueSource.Album,
            sourceRawId = "lib-album",
            name = "Album",
        )
        await("initial held track queued") { playback.state.value.queue.map { it.track.rawId } == listOf("local-1") }
        assertTrue(findStarted.await(10, TimeUnit.SECONDS), "service lookup in flight for s-2")

        // Listener starts something else while s-2 is still being looked for.
        playback.playQueue(
            listOf(localTrack("other-1", "Other One"), localTrack("other-2", "Other Two")),
            0,
            AndroidQueueSource.Library,
            "Other",
        )
        await("new queue active") { playback.state.value.queue.map { it.track.rawId } == listOf("other-1", "other-2") }

        // Late answer arrives from the server; it must never touch the new queue.
        releaseFind.countDown()
        drainMillis(300)
        assertEquals(listOf("other-1", "other-2"), playback.state.value.queue.map { it.track.rawId })
        assertNull(lib.streamingServices.songs.state.value.looking)
    }

    @Test fun withoutConnectedServiceNoFindRequestGoesOut() {
        server.connectedServices = emptyList()
        val (lib, playback, binding) = openStack()
        lib.streamingServices.opened()
        await("streaming page read with no services") { server.endpoints.contains("getDulcetStreaming") }
        assertFalse(lib.streamingServices.state.value.canPlay)

        val albumItem = discoverItem("album-none", "album", "Album")
        val missing = discoverItem("missing-2", "song", "Two")
        lib.streamingServices.songs.findAlbum(listOf(missing), albumItem, trackCount = 2)
        lib.streamingServices.songs.play(
            songs = listOf(
                OutsideSong(discoverItem("here-1", "song", "One"), track = localTrack("local-1", "One")),
                OutsideSong(missing),
            ),
            playback = binding,
            album = OutsideAlbum(albumItem, trackCount = 2),
            source = AndroidQueueSource.Album,
            sourceRawId = "lib-album",
            name = "Album",
        )
        await("held song plays without touching streaming service") {
            playback.state.value.queue.map { it.track.rawId } == listOf("local-1")
        }
        drainMillis(200)
        assertEquals(0, server.findRequests.size, "No findDulcetStreamingSongs request may go out without a connected service")
    }

    @Test fun playDuringPageSearchStartsWithFirstAnswerHoldingItsSong() {
        val batch1Started = CountDownLatch(1)
        val releaseBatch1 = CountDownLatch(1)
        val releaseBatch2 = CountDownLatch(1)
        server.connectedServices = listOf("apple_music")
        server.onFind = { keys, _ ->
            if ("s-01" in keys) {
                batch1Started.countDown()
                assertTrue(releaseBatch1.await(10, TimeUnit.SECONDS), "batch 1 released")
                val found = """{"key":"s-01","song":{"id":"svc-01","title":"Song 1","artist":"Artist","duration":180,"suffix":"mp3","dulcetService":"apple_music"}}"""
                val missing = keys.filter { it != "s-01" }.joinToString(",") { "\"$it\"" }
                """{"found":[$found],"waiting":[],"missing":[$missing],"albumFound":true}"""
            } else {
                assertTrue(releaseBatch2.await(10, TimeUnit.SECONDS), "batch 2 released")
                """{"found":[],"waiting":[],"missing":[${keys.joinToString(",") { "\"$it\"" }}],"albumFound":true}"""
            }
        }
        try {
            val (lib, playback, binding) = openStack()
            lib.streamingServices.opened()
            await("streaming service connected") { lib.streamingServices.state.value.canPlay }

            val albumItem = discoverItem("long-album", "album", "Long Album")
            val items = (1..27).map { i -> discoverItem("s-%02d".format(i), "song", "Song $i") }
            lib.streamingServices.songs.findAlbum(items, albumItem, trackCount = 27)
            assertTrue(batch1Started.await(10, TimeUnit.SECONDS), "page search batch 1 in flight")

            lib.streamingServices.songs.play(
                songs = items.map { OutsideSong(it) },
                playback = binding,
                album = OutsideAlbum(albumItem, trackCount = 27),
                source = AndroidQueueSource.Library,
                name = "Long Album",
            )
            // Release batch 1 while batch 2 stays blocked: Play must start immediately from batch 1.
            releaseBatch1.countDown()
            await("starts immediately from batch 1 while batch 2 is still blocked") {
                playback.state.value.queue.map { it.track.rawId } == listOf("svc-01")
            }
            assertEquals(1, server.findRequests.count { "s-01" in it }, "Play joins the page search without duplicating batch 1")
        } finally {
            releaseBatch1.countDown()
            releaseBatch2.countDown()
        }
    }

    @Test fun deadlineStopsLookingClearsRingAndSaysNothingPlayableOnce() {
        val findStarted = CountDownLatch(1)
        val releaseFind = CountDownLatch(1)
        server.connectedServices = listOf("apple_music")
        server.onFind = { keys, _ ->
            findStarted.countDown()
            releaseFind.await(10, TimeUnit.SECONDS)
            val found = keys.joinToString(",") { key ->
                """{"key":"$key","song":{"id":"svc-$key","title":"$key","artist":"Artist","duration":180,"suffix":"mp3","dulcetService":"apple_music"}}"""
            }
            """{"found":[$found],"waiting":[],"missing":[],"albumFound":true}"""
        }
        try {
            val (lib, playback, binding) = openStack()
            lib.streamingServices.opened()
            await("streaming service connected") { lib.streamingServices.state.value.canPlay }

            var nothingPlayable = 0
            val albumItem = discoverItem("slow-album", "album", "Slow Album")
            val songs = listOf(
                OutsideSong(discoverItem("slow-1", "song", "Slow One")),
                OutsideSong(discoverItem("slow-2", "song", "Slow Two")),
            )
            lib.streamingServices.songs.play(
                songs = songs,
                playback = binding,
                album = OutsideAlbum(albumItem, trackCount = 2),
                source = AndroidQueueSource.Library,
                name = "Slow Album",
                timeoutMillis = 250L,
                onNothingPlayable = { nothingPlayable++ },
            )
            assertTrue(findStarted.await(10, TimeUnit.SECONDS), "lookup started")
            assertEquals("slow-1", lib.streamingServices.songs.state.value.looking)

            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(300))
            await("deadline triggers nothing-playable notice") { nothingPlayable == 1 }
            assertNull(lib.streamingServices.songs.state.value.looking, "progress ring cleared at deadline")
            assertTrue(playback.state.value.queue.isEmpty(), "nothing started before deadline")

            // Late server answer arrives after the deadline: nothing may start and the notice stays once.
            releaseFind.countDown()
            drainMillis(250)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(300))
            assertTrue(playback.state.value.queue.isEmpty(), "late answer after deadline must not start playback")
            assertEquals(1, nothingPlayable, "nothing playable said once")
        } finally {
            releaseFind.countDown()
        }
    }

    @Test fun joinedAlbumSearchEndingWithoutAnswerLetsWaitingPlayContinue() {
        val attempts = java.util.concurrent.atomic.AtomicInteger(0)
        val attempt2Started = CountDownLatch(1)
        val releaseAttempt2 = CountDownLatch(1)
        server.connectedServices = listOf("apple_music")
        server.onFind = { keys, _ ->
            when (val n = attempts.incrementAndGet()) {
                1 -> null
                2 -> {
                    attempt2Started.countDown()
                    releaseAttempt2.await(30, TimeUnit.SECONDS)
                    null
                }
                in 3..5 -> null
                else -> """{"found":[{"key":"${keys.first()}","song":{"id":"svc-1","title":"One","artist":"Artist","duration":180,"suffix":"mp3","dulcetService":"apple_music"}}],"waiting":[],"missing":[]}"""
            }
        }
        try {
            val (lib, playback, binding) = openStack()
            lib.streamingServices.opened()
            await("streaming service connected") { lib.streamingServices.state.value.canPlay }

            val albumItem = discoverItem("silent-album", "album", "Silent Album")
            val song1 = discoverItem("s-1", "song", "One")
            lib.streamingServices.songs.findAlbum(listOf(song1), albumItem, trackCount = 1)

            // Wait for attempt 2 to hit the server so 1 of the 5 silent waits is already behind us (< 5 s join limit left).
            await("second silent attempt starts") {
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))
                attempt2Started.count == 0L
            }

            lib.streamingServices.songs.play(
                songs = listOf(OutsideSong(song1)),
                playback = binding,
                album = OutsideAlbum(albumItem, trackCount = 1),
                source = AndroidQueueSource.Library,
                name = "Silent Album",
            )
            releaseAttempt2.countDown()

            // Advance the looper while the joined search finishes its remaining 4 silent waits on Main.immediate.
            await("waiting play continues and queues svc-1") {
                if (attempts.get() <= 5) shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))
                playback.state.value.queue.map { it.track.rawId } == listOf("svc-1")
            }
            assertTrue(attempts.get() >= 6, "Play moved on after the joined search ended")
        } finally {
            releaseAttempt2.countDown()
        }
    }

    @Test fun albumAnswerAfterSingleMissPlaysTappedSong() {
        val albumFindStarted = CountDownLatch(1)
        val releaseAlbumFind = CountDownLatch(1)
        val singleMissAnswered = CountDownLatch(1)
        server.connectedServices = listOf("apple_music")
        server.onFind = { keys, albumTitle ->
            if (albumTitle != null) {
                albumFindStarted.countDown()
                assertTrue(releaseAlbumFind.await(30, TimeUnit.SECONDS), "album find released")
                """{"found":[{"key":"s-1","song":{"id":"svc-1","title":"One","artist":"Artist","duration":180,"suffix":"mp3","dulcetService":"apple_music"}}],"waiting":[],"missing":[],"albumFound":true}"""
            } else {
                singleMissAnswered.countDown()
                """{"found":[],"waiting":[],"missing":[${keys.joinToString(",") { "\"$it\"" }}]}"""
            }
        }
        try {
            val (lib, playback, binding) = openStack()
            lib.streamingServices.opened()
            await("streaming service connected") { lib.streamingServices.state.value.canPlay }

            val albumItem = discoverItem("slow-album-match", "album", "Slow Album")
            val song1 = discoverItem("s-1", "song", "One")
            lib.streamingServices.songs.findAlbum(listOf(song1), albumItem, trackCount = 1)
            assertTrue(albumFindStarted.await(10, TimeUnit.SECONDS), "page album search in flight")

            var otherwiseCalls = 0
            lib.streamingServices.songs.play(
                songs = listOf(OutsideSong(song1)),
                playback = binding,
                album = OutsideAlbum(albumItem, trackCount = 1),
                source = AndroidQueueSource.Library,
                name = "Slow Album",
                otherwise = { otherwiseCalls++ },
            )

            // Past the 5 s join limit, Play asks for s-1 alone and hears a miss while the album search still runs.
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(5_100))
            assertTrue(singleMissAnswered.await(10, TimeUnit.SECONDS), "single-song miss answered")
            drainMillis(200)
            assertEquals(0, otherwiseCalls, "single miss must not run otherwise while album search still runs")
            assertEquals("s-1", lib.streamingServices.songs.state.value.looking, "still waiting for album search")

            // The album search now brings s-1; it must play.
            releaseAlbumFind.countDown()
            await("album answer plays tapped song") {
                playback.state.value.queue.map { it.track.rawId } == listOf("svc-1")
            }
            assertEquals(0, otherwiseCalls, "otherwise never ran")
            assertNull(lib.streamingServices.songs.state.value.looking)
        } finally {
            releaseAlbumFind.countDown()
        }
    }

    private fun openStack(): Triple<LibrarySession, AndroidPlaybackController, PlaybackBinding> {
        val account = SearchAccount(provider, server.url, "listener", "fixture-password", allowLocalHttp = true)
        val lib = LibrarySession(context, account, foreground = true).also { session = it }
        lib.start()
        val playback = AndroidPlaybackController(
            context,
            PlaybackEndpointAccount(provider, server.url, "listener", "fixture-password", allowLocalHttp = true),
        ).also { controller = it }
        val binding = PlaybackBinding().apply { bind(playback) }
        return Triple(lib, playback, binding)
    }

    private fun discoverItem(id: String, kind: String, title: String) = DiscoverItem(
        id = id,
        kind = kind,
        target = DiscoverTarget(if (kind == "album") DiscoverKind.Album else DiscoverKind.Song, id),
        title = title,
        artist = "Artist",
        year = 2024,
        releaseDate = "2024",
        artworkId = null,
        disc = 1,
        position = 1,
        listenCount = null,
        primaryType = null,
        links = emptyList(),
        wishable = true,
        availability = DiscoverAvailability("notHeld", "unknown", null, null, null, null, emptyList()),
    )

    private fun localTrack(rawId: String, title: String) = AndroidTrack(
        providerInstanceId = provider,
        rawId = rawId,
        title = title,
        artist = "Artist",
        album = "Album",
        durationMilliseconds = 180_000L,
        albumRawId = "lib-album",
    )

    private fun await(description: String, timeoutMillis: Long = 30_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (!condition()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.nanoTime() >= deadline) fail("Timed out waiting for: $description")
            Thread.sleep(15)
        }
    }

    private fun drainMillis(millis: Long) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis)
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15)
        }
    }

    private fun closeReader() {
        val done = CountDownLatch(1)
        AndroidLibraryReader.closeCurrent { done.countDown() }
        await("reader closed") { done.count == 0L }
    }

    private class ServiceSongsLoopbackServer : AutoCloseable {
        @Volatile var connectedServices: List<String> = emptyList()
        @Volatile var onFind: (keys: List<String>, albumTitle: String?) -> String? = { _, _ ->
            """{"found":[],"waiting":[],"missing":[]}"""
        }
        val endpoints = CopyOnWriteArrayList<String>()
        val findRequests = CopyOnWriteArrayList<List<String>>()
        private val executor = Executors.newCachedThreadPool()
        private val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = this@ServiceSongsLoopbackServer.executor
            createContext("/rest/") { exchange ->
                val endpoint = exchange.requestURI.path.removePrefix("/rest/").removeSuffix(".view")
                endpoints += endpoint
                val params = parseParams(exchange.requestURI.rawQuery, exchange.requestBody.readBytes().decodeToString())
                if (endpoint == "stream") {
                    val bytes = ByteArray(128)
                    exchange.responseHeaders.add("Content-Type", "audio/mpeg")
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                    return@createContext
                }
                val body = when (endpoint) {
                    "ping" -> """{"subsonic-response":{"status":"ok","version":"1.16.1","openSubsonic":true}}"""
                    "getScanStatus" -> """{"subsonic-response":{"status":"ok","version":"1.16.1","scanStatus":{"scanning":false,"count":10,"lastScan":"2026-01-01T00:00:00Z"}}}"""
                    "getOpenSubsonicExtensions" -> """{"subsonic-response":{"status":"ok","version":"1.16.1","openSubsonicExtensions":[{"name":"dulcetStreaming","versions":[1]}]}}"""
                    "getDulcetStreaming" -> {
                        val services = connectedServices.mapIndexed { i, svc ->
                            """{"id":"conn-$i","service":"$svc","own":true,"working":true}"""
                        }.joinToString(",")
                        """{"subsonic-response":{"status":"ok","version":"1.16.1","dulcetStreaming":{"service":[$services],"available":["apple_music","soundcloud"]}}}"""
                    }
                    "findDulcetStreamingSongs" -> {
                        val songsJson = params["songs"].orEmpty()
                        val array = if (songsJson.isBlank()) JSONArray() else JSONArray(songsJson)
                        val keys = (0 until array.length()).mapNotNull { i ->
                            array.optJSONObject(i)?.optString("key")?.takeIf { it.isNotBlank() }
                        }
                        val albumTitle = params["album"]?.takeIf { it.isNotBlank() }?.let {
                            JSONObject(it).optString("title").takeIf { t -> t.isNotBlank() }
                        }
                        findRequests += keys
                        val payload = onFind(keys, albumTitle)
                        if (payload == null) """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":0,"message":"unavailable"}}}"""
                        else """{"subsonic-response":{"status":"ok","version":"1.16.1","dulcetStreamingSongs":$payload}}"""
                    }
                    "getSong" -> {
                        val id = params["id"].orEmpty()
                        val serviceField = if (id.startsWith("svc-")) ""","dulcetService":"apple_music"""" else ""
                        """{"subsonic-response":{"status":"ok","version":"1.16.1","song":{"id":"$id","title":"$id","artist":"Artist","album":"Album","duration":180,"suffix":"mp3"$serviceField}}}"""
                    }
                    else -> """{"subsonic-response":{"status":"ok","version":"1.16.1"}}"""
                }.toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }
        val url: String = "http://127.0.0.1:${http.address.port}"

        private fun parseParams(query: String?, formBody: String): Map<String, String> = buildMap {
            for (raw in listOfNotNull(query, formBody.takeIf { it.isNotBlank() })) {
                for (pair in raw.split('&')) {
                    if (pair.isBlank()) continue
                    val idx = pair.indexOf('=')
                    if (idx <= 0) continue
                    val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                    val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                    put(k, v)
                }
            }
        }

        override fun close() {
            http.stop(0)
            executor.shutdownNow()
        }
    }
}
