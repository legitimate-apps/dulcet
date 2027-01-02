@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package com.legitimateapps.dulcet

import com.legitimateapps.dulcet.search.conformance.ensurePlayback

import android.content.Context
import android.media.AudioManager
import android.net.Uri
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.SessionError
import com.legitimateapps.dulcet.core.*
import com.legitimateapps.dulcet.playback.*
import com.legitimateapps.dulcet.search.conformance.HostCredentialCipher
import com.legitimateapps.dulcet.search.conformance.closeLibraryReader
import com.legitimateapps.dulcet.search.conformance.settleOnMain
import com.legitimateapps.dulcet.search.conformance.waitOnMain
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [HostCredentialCipher::class], instrumentedPackages = ["com.legitimateapps.dulcet"])
@OptIn(UnstableApi::class)
class AndroidAutoAndSystemControlsTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val server = CarTestServer()
    private var serviceController: ServiceController<PlaybackService>? = null
    private var browser: MediaBrowser? = null

    @After fun tearDown() {
        runCatching { browser?.release() }; browser = null
        runCatching { serviceController?.destroy() }; serviceController = null
        closeLibraryReader(timeoutMillis = 30_000)
        server.close()
        SystemArtworkProvider.clearAccount()
        context.deleteDatabase("dulcet.db")
        context.getSharedPreferences("dulcet.widget", Context.MODE_PRIVATE).edit().clear().commit()
        File(context.filesDir, "dulcet-widget-art.jpg").delete()
    }

    private fun startCar(
        listener: MediaBrowser.Listener? = null,
    ): Pair<PlaybackService, MediaBrowser> {
        AndroidAccountCredentialStore(context).save("Car", server.url, "SECRET_USER", "SECRET_PW", true)
        val service = Robolectric.buildService(PlaybackService::class.java).create().also { serviceController = it }.get()
        service.ensurePlayback()
        val builder = MediaBrowser.Builder(context, service.sessions.single().token)
        listener?.let(builder::setListener)
        val future = builder.buildAsync()
        await("connect") { future.isDone }
        return service to future.get().also { browser = it }
    }

    /** The app's clock moves by [stepMs] in 10 real ms: no faster than real, or the app gives up on a slow machine's server. */
    private fun await(what: String, timeoutMs: Long = 15_000L, stepMs: Long = 10L, done: () -> Boolean) {
        waitOnMain(what, timeoutMillis = timeoutMs, advanceMainByMillis = stepMs, condition = done)
    }

    @Test fun playDuringRestoreStartsTheSavedSongOnce() = duringRestore(pause = false)
    @Test fun pauseDuringRestoreCancelsPlay() = duringRestore(pause = true)

    @Test fun browsingBeforeTheQueueOpensWaitsForTheSavedAccount() {
        AndroidAccountCredentialStore(context).save("Car", server.url, "u", "p", true)
        val service = Robolectric.buildService(PlaybackService::class.java).create().also { serviceController = it }.get()
        val info = androidx.media3.session.MediaSession.ControllerInfo.createTestOnlyControllerInfo(
            context.packageName, 12345, 12345, 1, 1, true, android.os.Bundle.EMPTY, false)
        val session = assertNotNull(service.onGetSession(info))
        assertNull(service.playback)
        val future = MediaBrowser.Builder(context, session.token).buildAsync()
        await("connect before queue opens") { future.isDone }
        val client = future.get().also { browser = it }
        val recent = client.getChildren(SystemMediaLibrary.RECENT, 0, 20, null)
        await("recent albums while restoring") { recent.isDone }
        assertEquals(androidx.media3.session.LibraryResult.RESULT_SUCCESS, recent.get().resultCode)
        assertEquals(listOf("Album 000"), assertNotNull(recent.get().value).map { it.mediaMetadata.title.toString() })
    }

    private fun duringRestore(pause: Boolean) {
        val account = AndroidAccountCredentialStore(context).save("Car", server.url, "u", "p", true)
        com.legitimateapps.dulcet.search.conformance.leaveEarlierRun(context, account.id, server.url, listOf("good-2"), emptyList())
        val service = Robolectric.buildService(PlaybackService::class.java).create().also { serviceController = it }.get()
        val info = androidx.media3.session.MediaSession.ControllerInfo.createTestOnlyControllerInfo(
            context.packageName, 12345, 12345, 1, 1, true, android.os.Bundle.EMPTY, false)
        val session = assertNotNull(service.onGetSession(info))
        session.player.play()
        val choice = AndroidPlaybackController.playbackChoice
        session.player.play()
        assertEquals(choice, AndroidPlaybackController.playbackChoice)
        if (pause) session.player.pause()
        assertNull(service.playback)
        await("saved song") { service.playback != null }
        val player = assertNotNull(service.playback)
        assertEquals("good-2", player.state.value.queue.single().track.rawId)
        assertSame(session, service.sessions.single())
        if (!pause) await("saved Play") { player.state.value.playWhenReady }
        assertEquals(!pause, player.state.value.playWhenReady)
        assertEquals(if (pause) choice + 1 else choice, AndroidPlaybackController.playbackChoice)
    }

    @Test fun pauseCancelsTheCarsPendingPlayAndItsNextSong() {
        val (service, client) = startCar()
        val player = assertNotNull(service.playback)
        val warm = client.getChildren(SystemMediaLibrary.RECENT, 0, 1, null)
        await("open contact") { warm.isDone }
        client.setMediaItem(MediaItem.Builder().setMediaId(SystemMediaLibrary.SHUFFLE_SERVER).build())
        client.prepare()
        client.play()
        await("song lookup") { server.songRequested }
        assertTrue(PlaybackService.opening(player.providerInstanceId))
        assertFalse(player.additionStartsPlayback)
        player.addToQueue(listOf(AndroidTrack(player.providerInstanceId, "next", "Next")),
            AndroidQueueInsertion.PlayNext, AndroidQueueSource.Library, "Songs")
        client.pause()
        await("car pause before the server answers", timeoutMs = 2_000) { !PlaybackService.opening(player.providerInstanceId) }
        assertFalse(player.state.value.playWhenReady)
        assertEquals(1, player.state.value.droppedAdditions?.trackCount)
    }

    @Test fun preparingInTheCarStaysSilentAndPauseOvertakesTheLookup() {
        val (service, client) = startCar()
        val player = assertNotNull(service.playback)
        val warm = client.getChildren(SystemMediaLibrary.RECENT, 0, 1, null)
        await("open contact") { warm.isDone }
        client.setMediaItem(MediaItem.Builder().setMediaId(SystemMediaLibrary.SHUFFLE_SERVER).build())
        client.prepare()
        await("held lookup") { server.songRequested }
        assertFalse(service.sessions.single().player.playWhenReady)
        assertFalse(PlaybackService.opening(player.providerInstanceId))
        client.play()
        await("pending Play") { service.sessions.single().player.playWhenReady }
        client.pause()
        await("Pause before the answer", timeoutMs = 2_000) { player.loadingChoice == null }
        assertFalse(service.sessions.single().player.playWhenReady)
        assertFalse(player.state.value.playWhenReady)
    }

    @Test fun aColdCarChoiceOutlivesTheBrowserUntilPause() {
        val (service, client) = startCar()
        val player = assertNotNull(service.playback)
        val warm = client.getChildren(SystemMediaLibrary.RECENT, 0, 1, null)
        await("open contact") { warm.isDone }
        client.setMediaItem(MediaItem.Builder().setMediaId(SystemMediaLibrary.SHUFFLE_SERVER).build())
        client.play()
        await("song lookup") { server.songRequested }
        client.release()
        browser = null
        val request = assertNotNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedService)
        assertEquals(PlaybackService::class.java.name, request.component?.className)
        service.onStartCommand(request, 0, 7)
        assertTrue(PlaybackService.opening(player.providerInstanceId))
        assertNotEquals(7, shadowOf(service).stopSelfResultId)
        player.pause()
        await("release the start") { shadowOf(service).stopSelfResultId == 7 }
    }

    @Test fun aBackgroundCarChoiceMustReachTheForegroundBeforeAskingForFocus() {
        val (service, client) = startCar()
        val player = assertNotNull(service.playback)
        val audio = shadowOf(context.getSystemService(AudioManager::class.java)!!)
        val before = audio.lastAudioFocusRequest
        shadowOf(service).setThrowInStartForeground(IllegalStateException())
        client.setMediaItem(MediaItem.Builder().setMediaId(SystemMediaLibrary.SHUFFLE_SERVER).build())
        client.prepare()
        client.play()
        await("foreground refusal") { player.state.value.error != null }
        assertSame(before, audio.lastAudioFocusRequest)
        assertFalse(PlaybackService.opening(player.providerInstanceId))
        assertFalse(player.state.value.playWhenReady)
    }

    @Test fun playSentWithARejectedCarChoiceDoesNotResumeThePausedSong() {
        val (service, client) = startCar()
        val player = assertNotNull(service.playback)
        val warm = client.getChildren(SystemMediaLibrary.RECENT, 0, 1, null)
        await("open contact") { warm.isDone }
        player.playQueue(listOf(AndroidTrack(player.providerInstanceId, "good-2", "Good")), 0, AndroidQueueSource.Library, "Songs")
        await("previous song") { player.state.value.playWhenReady && player.sessionPlayer.playWhenReady }
        player.pause()
        val before = AndroidPlaybackController.playbackChoice
        client.setMediaItem(MediaItem.Builder().setMediaId("unknown").build())
        client.prepare()
        client.play()
        await("rejected selection") { AndroidPlaybackController.playbackChoice != before }
        assertFalse(player.state.value.playWhenReady)
        assertFalse(player.sessionPlayer.playWhenReady)
        client.play()
        await("separate play") { player.sessionPlayer.playWhenReady }
        assertEquals("good-2", player.state.value.queue.first().track.rawId)
    }

    @Test fun theCarGetsOnlyTheRequestedPageOfRootFolders() {
        val (_, client) = startCar()
        fun folders(page: Int): List<String> {
            val result = client.getChildren(SystemMediaLibrary.ROOT, page, 2, null)
            await("root folders") { result.isDone }
            return assertNotNull(result.get().value).map { it.mediaId }
        }
        assertEquals(listOf(SystemMediaLibrary.LIBRARY, SystemMediaLibrary.PLAYLISTS), folders(0))
        assertEquals(listOf(SystemMediaLibrary.RADIO, SystemMediaLibrary.RECENT), folders(1))
        assertTrue(folders(2).isEmpty())
    }

    @Test fun silentServerStillReturnsAnErrorToTheCar() {
        server.silent = true
        val (_, client) = startCar()
        val future = client.getChildren(SystemMediaLibrary.RECENT, 0, 100, null)
        await("timeout error", timeoutMs = 15_000L, stepMs = 500L) { future.isDone }
        val result = future.get()
        assertEquals(SessionError.ERROR_IO, result.resultCode)
        assertEquals("Server not reachable", result.sessionError?.message)
    }

    @Test fun artworkProviderHidesCredentialsAndRevokesAfterSignOut() {
        val (service, client) = startCar()
        val provider = Robolectric.setupContentProvider(SystemArtworkProvider::class.java, SystemArtworkProvider.authority(context))
        val future = client.getChildren(SystemMediaLibrary.RECENT, 0, 20, null)
        await("recent") { future.isDone }
        val uri = assertNotNull(assertNotNull(future.get().value).first().mediaMetadata.artworkUri)
        assertEquals("content", uri.scheme)
        assertFalse(listOf("127.0.0.1", "SECRET_USER", "SECRET_PW", "cov-secret").any { uri.toString().contains(it) })
        provider.openFile(uri, "r").use { pfd ->
            val bytes = FileInputStream(pfd.fileDescriptor).use { it.readBytes() }
            assertTrue(bytes.size >= 8 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte())
        }
        assertFailsWith<SecurityException> { provider.openFile(uri, "w") }
        assertFailsWith<FileNotFoundException> { provider.openFile(Uri.parse("content://${SystemArtworkProvider.authority(context)}/c/bad"), "r") }
        service.releasePlayback()
        assertFailsWith<FileNotFoundException> { provider.openFile(uri, "r") }
    }

    @Test fun signOutWithNoControllerAliveStillClearsTheWidget() {
        AndroidAccountCredentialStore(context).save("Car", server.url, "SECRET_USER", "SECRET_PW", true)
        PlaybackWidgetState.publish(context, "Last Song", "Artist", playing = false, hasSession = true)
        val art = File(context.filesDir, "dulcet-widget-art.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        PlaybackService.releaseBindings.incrementAndGet()
        try {
            val service = Robolectric.buildService(PlaybackService::class.java).create().also { serviceController = it }.get()
            assertNull(service.playback)
            service.releasePlayback()
        } finally { PlaybackService.releaseBindings.decrementAndGet() }
        kotlinx.coroutines.runBlocking { PlaybackWidgetState.drain() }
        val prefs = context.getSharedPreferences("dulcet.widget", Context.MODE_PRIVATE)
        assertFalse(prefs.getBoolean("hasSession", true))
        assertNotEquals("Last Song", prefs.getString("title", null))
        assertFalse(art.exists())
    }

    @Test fun failedSongAdvancesQueueWithoutCrashing() {
        val (service, client) = startCar()
        val warm = client.getChildren(SystemMediaLibrary.RECENT, 0, 1, null)
        await("open contact") { warm.isDone }
        val controller = assertNotNull(service.playback)
        val accountId = assertNotNull(AndroidAccountCredentialStore(context).activeAccountId())
        controller.playQueue(
            listOf(
                AndroidTrack(accountId, "bad-1", "Bad", "Artist", "Album", durationMilliseconds = 40_000),
                AndroidTrack(accountId, "good-2", "Good", "Artist", "Album", durationMilliseconds = 40_000),
            ),
            0,
            AndroidQueueSource.Album,
            "Album",
            "alb-0",
        )
        await("queue moves past failed song") { controller.state.value.currentIndex == 1 }
        assertEquals("good-2", controller.state.value.queue[1].track.rawId)
    }

    @Test fun onlineListDoesNotReloadRepeatedly() {
        server.albumCount = 120
        var watching = false
        var notifications = 0
        var clientRef: MediaBrowser? = null
        val (_, client) = startCar(object : MediaBrowser.Listener {
            override fun onChildrenChanged(browser: MediaBrowser, parentId: String, itemCount: Int, params: MediaLibraryService.LibraryParams?) {
                if (watching && parentId == SystemMediaLibrary.ALBUMS) {
                    notifications += 1
                    if (notifications <= 5) clientRef?.getChildren(parentId, 0, 100, null)
                }
            }
        })
        clientRef = client
        val sub = client.subscribe(SystemMediaLibrary.ALBUMS, null)
        await("subscribe") { sub.isDone }
        shadowOf(Looper.getMainLooper()).idle()
        watching = true
        val first = client.getChildren(SystemMediaLibrary.ALBUMS, 0, 100, null)
        await("first albums") { first.isDone }
        val more1 = assertNotNull(first.get().value).last().mediaId
        settleOnMain(375, advanceMainByMillis = 40, pollMillis = 15)
        assertTrue(notifications <= 1, "expected at most one initial-contact refresh, got $notifications")
        val second = client.getChildren(SystemMediaLibrary.ALBUMS, 0, 100, null)
        await("second albums") { second.isDone }
        assertEquals(more1, assertNotNull(second.get().value).last().mediaId)
    }

    @Test fun offlineThenOnlineNotifiesCarOnce() {
        var notifications = 0
        var reloadOnNotify = false
        var clientRef: MediaBrowser? = null
        val (_, client) = startCar(object : MediaBrowser.Listener {
            override fun onChildrenChanged(browser: MediaBrowser, parentId: String, itemCount: Int, params: MediaLibraryService.LibraryParams?) {
                if (parentId == SystemMediaLibrary.LIBRARY) {
                    notifications += 1
                    if (reloadOnNotify && notifications <= 3) clientRef?.getChildren(parentId, 0, 100, null)
                }
            }
        })
        clientRef = client
        val sub = client.subscribe(SystemMediaLibrary.LIBRARY, null)
        await("subscribe library") { sub.isDone }
        shadowOf(Looper.getMainLooper()).idle()
        notifications = 0
        val online = client.getChildren(SystemMediaLibrary.LIBRARY, 0, 100, null)
        await("online library") { online.isDone }
        await("initial contact") { notifications >= 1 }

        val accountId = assertNotNull(AndroidAccountCredentialStore(context).activeAccountId())
        val reader = assertNotNull(AndroidLibraryReader.currentFor(accountId))
        reader.setOnline(false)
        await("reader offline") { !reader.isServerReachable }
        notifications = 0
        reloadOnNotify = true
        val offline = client.getChildren(SystemMediaLibrary.LIBRARY, 0, 100, null)
        await("offline library") { offline.isDone }
        reader.setOnline(true)
        await("reader online") { reader.isServerReachable }
        settleOnMain(200, advanceMainByMillis = 40, pollMillis = 10)
        assertEquals(1, notifications)
    }
}

private class CarTestServer : AutoCloseable {
    private val socket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
    val url = "http://127.0.0.1:${socket.localPort}"
    @Volatile var songRequested = false
    @Volatile var silent = false
    @Volatile var albumCount = 1
    private val hold = CountDownLatch(1)
    private val pool = Executors.newCachedThreadPool()

    init {
        pool.submit {
            while (!socket.isClosed) {
                val client = try { socket.accept() } catch (_: Exception) { break }
                try { pool.submit { answer(client) } } catch (_: RejectedExecutionException) { client.close() }
            }
        }
    }

    private fun answer(client: Socket) = client.use {
        if (silent) { hold.await(30, TimeUnit.SECONDS); return@use }
        client.soTimeout = 10_000
        val input = client.getInputStream().bufferedReader()
        val line = input.readLine()?.split(' ') ?: return@use
        while (input.readLine()?.isNotEmpty() == true) {}
        val uri = URI(line[1])
        val endpoint = uri.path.substringAfterLast('/').removeSuffix(".view")
        val params = uri.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }.associate {
            val p = it.split('=', limit = 2)
            URLDecoder.decode(p[0], "UTF-8") to URLDecoder.decode(p.getOrElse(1) { "" }, "UTF-8")
        }
        val out = client.getOutputStream()
        if (endpoint == "getCoverArt") {
            out.write("HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: ${PNG.size}\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(PNG); out.flush(); return@use
        }
        if (endpoint == "stream") {
            if (params["id"] == "bad-1") {
                // As a server says it. A bare 404 is nobody's word about this song, and the queue stops on it (spec §12.12).
                val gone = """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":70,"message":"Song not found"}}}""".toByteArray()
                out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${gone.size}\r\nConnection: close\r\n\r\n".toByteArray())
                out.write(gone)
            } else {
                out.write("HTTP/1.1 200 OK\r\nContent-Type: audio/wav\r\nContent-Length: ${WAV.size}\r\nConnection: close\r\n\r\n".toByteArray())
                out.write(WAV)
            }
            out.flush(); return@use
        }
        val json = when (endpoint) {
            "getScanStatus" -> """{"subsonic-response":{"status":"ok","version":"1.16.1","scanStatus":{"scanning":false,"count":$albumCount,"lastScan":"2026-01-01T00:00:00Z"}}}"""
            "getMusicFolders" -> """{"subsonic-response":{"status":"ok","version":"1.16.1","musicFolders":{"musicFolder":[{"id":1,"name":"Music"}]}}}"""
            "getRandomSongs" -> """{"subsonic-response":{"status":"ok","version":"1.16.1","randomSongs":{"song":[{"id":"held","title":"Held"}]}}}"""
            "getSong" -> {
                if (params["id"] == "held") {
                    songRequested = true
                    hold.await(30, TimeUnit.SECONDS)
                }
                val id = params["id"] ?: "good-2"
                """{"subsonic-response":{"status":"ok","version":"1.16.1","song":{"id":"$id","title":"$id","artist":"Artist","album":"Album","duration":40,"suffix":"wav","contentType":"audio/wav"}}}"""
            }
            "getAlbumList2" -> {
                val offset = params["offset"]?.toIntOrNull() ?: 0
                val size = params["size"]?.toIntOrNull() ?: 100
                val list = (offset until minOf(albumCount, offset + size)).joinToString(",") { i ->
                    """{"id":"alb-$i","name":"Album ${i.toString().padStart(3, '0')}","artist":"Artist","artistId":"art-1","coverArt":"cov-secret","songCount":1,"duration":120}"""
                }
                """{"subsonic-response":{"status":"ok","version":"1.16.1","albumList2":{"album":[$list]}}}"""
            }
            else -> """{"subsonic-response":{"status":"ok","version":"1.16.1"}}"""
        }.toByteArray()
        out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${json.size}\r\nConnection: close\r\n\r\n".toByteArray())
        out.write(json); out.flush()
    }

    override fun close() { hold.countDown(); runCatching { socket.close() }; pool.shutdownNow() }

    companion object {
        private val PNG = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13, 0x49, 0x48, 0x44, 0x52,
            0, 0, 0, 1, 0, 0, 0, 1, 8, 2, 0, 0, 0, 0x90.toByte(), 0x77, 0x53, 0xDE.toByte(),
            0, 0, 0, 12, 0x49, 0x44, 0x41, 0x54, 8, 0xD7.toByte(), 0x63, 0xF8.toByte(), 0xCF.toByte(), 0xC0.toByte(), 0, 0, 3, 1, 1, 0, 0x18, 0xDD.toByte(), 0x8D.toByte(), 0xB0.toByte(),
            0, 0, 0, 0, 0x49, 0x45, 0x4E, 0x44, 0xAE.toByte(), 0x42, 0x60, 0x82.toByte(),
        )
        private val WAV = byteArrayOf(
            0x52, 0x49, 0x46, 0x46, 44, 0, 0, 0, 0x57, 0x41, 0x56, 0x45, 0x66, 0x6D, 0x74, 0x20,
            16, 0, 0, 0, 1, 0, 1, 0, 0x40, 0x1F, 0, 0, 0x80.toByte(), 0x3E, 0, 0, 2, 0, 16, 0,
            0x64, 0x61, 0x74, 0x61, 8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        )
    }
}
