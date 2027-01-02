package com.legitimateapps.dulcet

import com.legitimateapps.dulcet.search.conformance.ensurePlayback

import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.os.Looper
import android.widget.Button
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.legitimateapps.dulcet.core.AndroidDownloadItem
import com.legitimateapps.dulcet.core.AndroidQueueInsertion
import com.legitimateapps.dulcet.core.AndroidQueueSource
import com.legitimateapps.dulcet.core.AndroidTrack
import com.legitimateapps.dulcet.core.AndroidServerIdentity
import com.legitimateapps.dulcet.playback.PlaybackBinding
import com.legitimateapps.dulcet.search.conformance.untitledAlbumAudio
import com.legitimateapps.dulcet.core.AudioContainer
import com.legitimateapps.dulcet.downloads.AndroidDownloads
import com.legitimateapps.dulcet.library.SavedAccountConnection
import com.legitimateapps.dulcet.search.conformance.LoopbackLibraryServer
import com.legitimateapps.dulcet.search.conformance.drainPlaybackStorage
import com.legitimateapps.dulcet.search.conformance.waitOnMain
import kotlinx.coroutines.*
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowStatFs
import java.security.MessageDigest
import java.util.UUID
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.legitimateapps.dulcet.playback.PlaybackService
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config
import org.robolectric.RobolectricTestRunner
import java.io.File
import kotlin.test.*

/**
 * The real service must preserve its already-installed engine item and session when refreshing
 * credentials for the same media owner. Adapter tests separately cover current/preload leases.
 * An ExoPlayer item is installed directly here to avoid making any server or decoder claim.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [SwitchableAccountStore::class],
    instrumentedPackages = ["com.legitimateapps.dulcet"])
class PlaybackBindingContinuityTest {
    @Test fun lockingBeforeTheFirstReplyKeepsOneNotificationAndStartsTheChosenSong() {
        val app = RuntimeEnvironment.getApplication()
        val notifications = checkNotNull(app.getSystemService(NotificationManager::class.java))
        LoopbackLibraryServer().use { server ->
            server.albumPlaybackAudio = untitledAlbumAudio()
            server.holdSongs = true
            val id = "first-play:${UUID.randomUUID()}"
            SwitchableAccountStore.current = StoredAccount(id, "Fixture", server.url, "u", "p", true)
            AndroidServerIdentity.accept(app, id, "fixture")
            SavedAccountConnection.connectedOnTheForm(id)
            val screen = Robolectric.buildActivity(Activity::class.java).setup()
            val activity = screen.get()
            val binding = PlaybackBinding(activity)
            val album = CompletableDeferred<Unit>()
            val play = Button(activity).apply {
                setOnClickListener {
                    binding.prepare(id, "Opening") {
                        album.await()
                        return@prepare { it.playSong(id, "album-song-1", "Opening") }
                    }
                }
            }
            activity.setContentView(play)
            val service = Robolectric.buildService(PlaybackService::class.java)
            try {
                play.performClick()
                val request = assertNotNull(shadowOf(app).nextStartedService)
                assertEquals(PlaybackService::class.java.name, request.component?.className)
                screen.pause().stop()
                // Robolectric records the start intent but leaves delivery to the test.
                val owner = service.create().get()
                assertNull(owner.playback)
                owner.onBind(android.content.Intent(PlaybackService.LOCAL_BIND))
                settle("the bound controller") { owner.playback != null }
                assertTrue(notifications.activeNotifications.single().notification.extras.containsKey(Notification.EXTRA_MEDIA_SESSION))
                owner.onStartCommand(request, 0, 1)
                val first = notifications.activeNotifications.single()
                assertEquals("Opening", first.notification.extras.getCharSequence(Notification.EXTRA_TITLE))
                assertTrue(first.notification.flags and Notification.FLAG_FOREGROUND_SERVICE != 0)
                assertTrue(first.notification.extras.containsKey(Notification.EXTRA_MEDIA_SESSION))
                val surface = owner.sessions.single().player
                assertEquals(Player.STATE_BUFFERING, surface.playbackState)
                assertTrue(surface.isCommandAvailable(Player.COMMAND_CHANGE_MEDIA_ITEMS))
                val playback = assertNotNull(owner.playback)
                assertFalse(playback.additionStartsPlayback)
                assertTrue(playback.addToQueue(listOf(AndroidTrack(id, "album-song-2", "Next")),
                    AndroidQueueInsertion.PlayNext, AndroidQueueSource.Search, "Search"))
                album.complete(Unit)
                settle("the first metadata request") { server.requests("getSong").isNotEmpty() }
                assertTrue(playback.state.value.queue.isEmpty())
                server.releaseSongs()
                waitOnMain("the selected stream reaches the player", advanceMainByMillis = 20) {
                    playback.state.value.validatedBytesConsumed > 0
                }
                assertEquals(listOf("album-song-1", "album-song-2"), playback.state.value.queue.map { it.track.rawId })
                assertSame(surface, owner.sessions.single().player)
                settle("the session takes over the opening notification") { owner.isPlaybackOngoing }
                assertEquals(first.id, notifications.activeNotifications.single().id)
                playback.pause()
                shadowOf(Looper.getMainLooper()).idle()
                val waiting = binding.prepare(id, "Another") { awaitCancellation() }
                owner.onStartCommand(assertNotNull(generateSequence { shadowOf(app).nextStartedService }
                    .firstOrNull { it.action == request.action }), 0, 2)
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(playback.addToQueue(listOf(AndroidTrack(id, "album-song-3", "Later")),
                    AndroidQueueInsertion.AddToQueue, AndroidQueueSource.Search, "Search"))
                val pause = notifications.activeNotifications.single().notification.actions.single().actionIntent
                pause.send()
                owner.onStartCommand(assertNotNull(shadowOf(app).nextStartedService), 0, 3)
                shadowOf(Looper.getMainLooper()).idle()
                owner.triggerNotificationUpdate()
                assertTrue(waiting.isCancelled)
                assertEquals(1, playback.state.value.droppedAdditions?.trackCount)
                assertFalse(playback.state.value.playWhenReady)
                assertTrue(notifications.activeNotifications.isEmpty())

                val reply = CompletableDeferred<Unit>()
                var started = false
                val headphones = binding.prepare(id, "Headphones") {
                    reply.await()
                    return@prepare { started = true }
                }
                owner.onStartCommand(assertNotNull(shadowOf(app).nextStartedService), 0, 4)
                app.sendBroadcast(android.content.Intent(android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY))
                shadowOf(Looper.getMainLooper()).idle()
                reply.complete(Unit)
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(headphones.isCancelled)
                assertFalse(started)
                assertTrue(notifications.activeNotifications.isEmpty())
            } finally {
                server.releaseSongs()
                service.destroy()
                screen.destroy()
                runBlocking { AndroidDownloads.releaseForSignOut(app, id) }
                SwitchableAccountStore.current = null
                drainPlaybackStorage()
                app.deleteDatabase("dulcet.db")
            }
        }
    }

    @Test fun aLateNotificationConnectionDoesNotStopTheSong() {
        val app = RuntimeEnvironment.getApplication()
        val id = "handover"
        LoopbackLibraryServer().use { server ->
            server.holdStreams = true
            SwitchableAccountStore.current = StoredAccount(id, "Fixture", server.url, "u", "p", true)
            AndroidServerIdentity.accept(app, id, "fixture")
            SavedAccountConnection.connectedOnTheForm(id)
            val lifecycle = Robolectric.buildService(PlaybackService::class.java).create()
            val service = lifecycle.get()
            try {
                PlaybackBinding(app).play(id, "Opening") {
                    service.removeSession(service.sessions.single())
                    it.playSong(id, "jazz-song-1", "Blue Hour")
                }
                service.onStartCommand(assertNotNull(shadowOf(app).nextStartedService), 0, 1)
                settle("the started controller") { service.playback != null }
                val player = assertNotNull(service.playback)
                settle("queue accepted") { player.state.value.playWhenReady && !PlaybackService.opening(id) }
                shadowOf(Looper.getMainLooper()).idleFor(5, java.util.concurrent.TimeUnit.SECONDS)
                assertTrue(player.state.value.playWhenReady)
                assertEquals(1, service.sessions.size)
            } finally {
                lifecycle.destroy()
                runBlocking { AndroidDownloads.releaseForSignOut(app, id) }
                SwitchableAccountStore.current = null
            }
        }
    }

    @Test fun cancelledBeforeCreationDischargesTheStartWithoutPlaying() {
        val app = RuntimeEnvironment.getApplication()
        var played = false
        val choice = PlaybackBinding(app).prepare("cancelled", "Opening") { { played = true } }
        val intent = assertNotNull(shadowOf(app).nextStartedService)
        choice.cancel()
        val service = Robolectric.buildService(PlaybackService::class.java).create()
        try {
            assertNotNull(shadowOf(service.get()).lastForegroundNotification)
            service.get().onStartCommand(intent, 0, 7)
            assertFalse(played)
            assertTrue(shadowOf(service.get()).isForegroundStopped)
            assertEquals(7, shadowOf(service.get()).stopSelfResultId)
            assertTrue(checkNotNull(app.getSystemService(NotificationManager::class.java)).activeNotifications.isEmpty())
        } finally { service.destroy() }
    }

    @Test fun refusedStartReportsPlaybackFailureEvenWhenAlreadyBound() {
        val account = StoredAccount("refused", "Fixture", "http://localhost", "u", "p", true)
        SwitchableAccountStore.current = account
        val service = Robolectric.buildService(PlaybackService::class.java).create()
        try {
            val player = assertNotNull(service.get().ensurePlayback())
            val app = RuntimeEnvironment.getApplication()
            assertNull(player.state.value.error)
            shadowOf(service.get()).setThrowInStartForeground(SecurityException())
            var played = false
            PlaybackBinding(app).apply { bind(player) }.play(account.id, "Opening") { played = true }
            service.get().onStartCommand(assertNotNull(shadowOf(app).nextStartedService), 0, 1)
            assertFalse(played)
            assertNotNull(player.state.value.error)
            assertEquals(app.getString(com.legitimateapps.dulcet.shared.R.string.now_playing_failed),
                org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
            assertEquals(1, shadowOf(service.get()).stopSelfResultId)
            assertFalse(player.state.value.playWhenReady)
        } finally { service.destroy(); SwitchableAccountStore.current = null }
    }

    @Test fun theSameSavedAccountKeepsItsInstalledPlayerAndSession() = preservesPlayback { it }

    @Test fun refreshingTheSavedPasswordKeepsItsInstalledPlayerAndSession() =
        preservesPlayback { it.copy(password = "replacement-password") }

    @Test fun anEquivalentSavedUrlKeepsItsInstalledPlayerAndSession() =
        preservesPlayback { it.copy(serverUrl = "HTTP://LOCALHOST:80/") }

    @Test fun aRetainedDownloadOwnerAuthenticatesItsNextMetadataRequestWithTheRefreshedPassword() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val root = File(context.noBackupFilesDir, "downloads")
        WorkManagerTestInitHelper.initializeTestWorkManager(context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        ShadowStatFs.registerStats(root, 1_000_000, 1_000_000, 1_000_000)
        // Downloads wait for Wi-Fi: without one the request under test is never made.
        val connectivity = context.getSystemService(android.net.ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        shadowOf(connectivity).setActiveNetworkInfo(org.robolectric.shadows.ShadowNetworkInfo.newInstance(
            android.net.NetworkInfo.DetailedState.CONNECTED, android.net.ConnectivityManager.TYPE_WIFI, 0, true, android.net.NetworkInfo.State.CONNECTED))
        val wifi = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
        shadowOf(wifi).addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(wifi).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        shadowOf(connectivity).setNetworkCapabilities(connectivity.activeNetwork, wifi)
        LoopbackLibraryServer().use { server ->
            val original = StoredAccount("binding-auth:${UUID.randomUUID()}", "Fixture", server.url, "alice", "old-password", true)
            SwitchableAccountStore.current = original
            SwitchableAccountStore.unreadable = false
            SavedAccountConnection.connectedOnTheForm(original.id)
            val lifecycle = Robolectric.buildService(PlaybackService::class.java).create()
            val service = lifecycle.get()
            val file = File.createTempFile("dulcet-auth-current", ".wav")
            try {
                val playback = assertNotNull(service.ensurePlayback())
                val session = service.sessions.single()
                val engine = enginePlayer(playback.sessionPlayer)
                val item = MediaItem.Builder().setMediaId("installed-current").setUri(file.toURI().toString()).build()
                engine.setMediaItem(item); engine.playWhenReady = true
                val pending = async(Dispatchers.IO) { AndroidDownloads.controller(context) }
                settle("download owner created before password refresh") { pending.isCompleted }
                val downloads = assertNotNull(pending.await())
                assertTrue(downloads.awaitReconciled())
                // Robolectric's network is a phone's: without this the download would wait for Wi-Fi.
                downloads.setAllowMobileData(true)
                val refreshedPassword = "new-password"
                SwitchableAccountStore.current = original.copy(password = refreshedPassword)
                assertSame(playback, service.ensurePlayback())
                assertSame(downloads, AndroidDownloads.existingController(original.id), "The existing download owner stays installed")
                assertSame(session, service.sessions.single())
                assertSame(engine, enginePlayer(playback.sessionPlayer))
                assertEquals(item, engine.currentMediaItem)
                assertTrue(engine.playWhenReady)
                assertFalse(engine.isReleased)

                // A track never seen by this account forces the retained adapter's real getSong.
                val rawId = "future-metadata:${UUID.randomUUID()}"
                downloads.download(listOf(AndroidDownloadItem(rawId, AudioContainer.Wav, 1_000)))
                val manager = WorkManager.getInstance(context)
                settle("the new explicit download registered") {
                    manager.getWorkInfosByTag("dulcet.download.account:${original.id}").get().isNotEmpty()
                }
                val task = manager.getWorkInfosByTag("dulcet.download.account:${original.id}").get().single()
                WorkManagerTestInitHelper.getTestDriver(context)!!.setAllConstraintsMet(task.id)
                settle("the retained adapter's metadata request reached the real server") {
                    server.requests("getSong").any { it["id"] == rawId }
                }
                val request = server.requests("getSong").single { it["id"] == rawId }
                val salt = assertNotNull(request["s"])
                fun token(password: String) = MessageDigest.getInstance("MD5")
                    .digest((password + salt).toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
                assertEquals("alice", request["u"])
                assertEquals(token(refreshedPassword), request["t"], "Future metadata uses the refreshed password")
                assertNotEquals(token(original.password), request["t"], "The previous password must no longer sign new requests")
            } finally {
                lifecycle.destroy()
                AndroidDownloads.releaseForSignOut(context, original.id)
                SwitchableAccountStore.current = null
                SwitchableAccountStore.unreadable = false
                file.delete()
                root.deleteRecursively()
                drainPlaybackStorage()
                context.deleteDatabase("dulcet.db")
            }
        }
    }

    private fun settle(description: String, condition: () -> Boolean) {
        waitOnMain(description, timeoutMillis = 10_000, pollMillis = 5, condition = condition)
    }

    private fun preservesPlayback(replacement: (StoredAccount) -> StoredAccount) {
        val original = StoredAccount("stable-media-owner", "Fixture", "http://localhost", "alice", "fixture", true)
        SwitchableAccountStore.current = original
        SwitchableAccountStore.unreadable = false
        val lifecycle = Robolectric.buildService(PlaybackService::class.java).create()
        val service = lifecycle.get()
        val file = File.createTempFile("dulcet-binding-current", ".wav").apply {
            writeBytes("RIFF\u0000\u0000\u0000\u0000WAVE".encodeToByteArray() + ByteArray(1_024))
        }
        try {
            val first = assertNotNull(service.ensurePlayback())
            val session = service.sessions.single()
            val engine = enginePlayer(first.sessionPlayer)
            val item = MediaItem.Builder().setMediaId("installed-local-current").setUri(file.toURI().toString()).build()
            engine.setMediaItem(item)
            engine.playWhenReady = true
            assertEquals(item, engine.currentMediaItem, "The control requires an installed current engine item")
            assertTrue(engine.playWhenReady, "The control requires existing play intent")
            assertFalse(engine.isReleased)

            SwitchableAccountStore.current = replacement(original)
            val refreshed = assertNotNull(service.ensurePlayback())

            assertSame(session, service.sessions.single(), "The existing media session must stay registered")
            assertSame(engine, enginePlayer(refreshed.sessionPlayer), "The existing engine must remain installed")
            assertFalse(engine.isReleased, "A credential refresh must not release the current engine")
            assertEquals(item, engine.currentMediaItem, "A credential refresh must not clear the current item")
            assertTrue(engine.playWhenReady, "A credential refresh must preserve existing play intent")
        } finally {
            SwitchableAccountStore.current = null
            SwitchableAccountStore.unreadable = false
            lifecycle.destroy()
            file.delete()
        }
    }

    private fun enginePlayer(sessionPlayer: Player): ExoPlayer {
        val bridge = (sessionPlayer as ForwardingPlayer).wrappedPlayer
        val active = if (bridge is ForwardingSimpleBasePlayer)
            ForwardingSimpleBasePlayer::class.java.getDeclaredMethod("getPlayer").apply { isAccessible = true }
                .invoke(bridge) as Player else bridge
        return active as ExoPlayer
    }
}
