package com.legitimateapps.dulcet

import com.legitimateapps.dulcet.search.conformance.ensurePlayback

import android.content.Intent
import com.legitimateapps.dulcet.playback.PlaybackService
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [FixtureAccountStore::class],
    instrumentedPackages = ["com.legitimateapps.dulcet"])
class PlaybackServiceOwnershipTest {
    @Test fun localBindingRegistersTheProductionSessionWithoutAControllerConnection() {
        val lifecycle = Robolectric.buildService(PlaybackService::class.java).create()
        val service = lifecycle.get()
        try {
            val binder = service.onBind(Intent(PlaybackService.LOCAL_BIND)) as PlaybackService.LocalBinder
            assertSame(service, binder.service)
            com.legitimateapps.dulcet.search.conformance.waitOnMain("local playback") { service.playback != null }
            val playback = assertNotNull(service.playback)
            assertEquals(1, service.sessions.size, "Local binding must register service ownership")
            val sessionPlayer = service.sessions.single().player
            val wrapped = when (sessionPlayer) {
                is androidx.media3.common.ForwardingPlayer -> sessionPlayer.wrappedPlayer
                is androidx.media3.common.ForwardingSimpleBasePlayer ->
                    androidx.media3.common.ForwardingSimpleBasePlayer::class.java.getDeclaredMethod("getPlayer")
                        .apply { isAccessible = true }.invoke(sessionPlayer)
                else -> sessionPlayer
            }
            assertSame(playback.sessionPlayer, wrapped)
            service.onUnbind(Intent(PlaybackService.LOCAL_BIND))
            assertEquals(1, service.sessions.size)
        } finally { lifecycle.destroy() }
        assertTrue(service.sessions.isEmpty())
    }

    @Test fun aDetachedSessionCanBeUsedAgainOrReleased() {
        val lifecycle = Robolectric.buildService(PlaybackService::class.java).create()
        val service = lifecycle.get()
        try {
            val player = assertNotNull(service.ensurePlayback())
            val session = service.sessions.single()
            service.removeSession(session)
            assertSame(player, service.ensurePlayback())
            assertSame(session, service.sessions.single())
            service.removeSession(session)
            service.releasePlayback()
            assertTrue(player.isClosed)
        } finally { lifecycle.destroy() }
    }

    @Test fun mediaBrowserCanSubscribeToTheBrowseRootAndBuiltInFolders() {
        val lifecycle = Robolectric.buildService(PlaybackService::class.java).create()
        val service = lifecycle.get()
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        service.ensurePlayback()
        val session = service.sessions.single()
        val future = androidx.media3.session.MediaBrowser.Builder(context, session.token).buildAsync()
        fun drain() = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        try {
            drain()
            assertTrue(future.isDone, "the app's browser connects to the production session")
            val browser = future.get()
            val root = browser.getLibraryRoot(null)
            drain()
            assertEquals(androidx.media3.session.LibraryResult.RESULT_SUCCESS, root.get().resultCode)
            val rootId = assertNotNull(root.get().value).mediaId
            val children = browser.getChildren(rootId, 0, 100, null)
            drain()
            assertEquals(listOf("Library", "Playlists", "Radio", "Recently played"),
                assertNotNull(children.get().value).map { it.mediaMetadata.title.toString() })
            for (item in assertNotNull(children.get().value)) {
                val subscription = browser.subscribe(item.mediaId, null)
                drain()
                assertEquals(androidx.media3.session.LibraryResult.RESULT_SUCCESS, subscription.get().resultCode,
                    "built-in folders must pass Media3 default getItem subscription validation")
            }
            browser.release()
        } finally { androidx.media3.session.MediaController.releaseFuture(future); lifecycle.destroy() }
    }

    // Exercise the shared module's internal production callback without widening its API.
    @Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
    @Test fun anUntrustedControllerCannotGainAccessByClaimingOurPackageName() {
        val lifecycle = Robolectric.buildService(PlaybackService::class.java).create()
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())
        try {
            lifecycle.get().ensurePlayback()
            val callback = com.legitimateapps.dulcet.playback.SystemMediaLibrary(context, scope) { null }
            val claimedIdentity = androidx.media3.session.MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                context.packageName, 12345, 12345, 1, 1, false, android.os.Bundle.EMPTY, false)
            val result = callback.onConnectAsync(lifecycle.get().sessions.single(), claimedIdentity).get()
            assertFalse(result.isAccepted, "Media3's trust check must authorize the UID; a claimed package is insufficient")
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            lifecycle.destroy()
        }
    }

}

/** Only account storage is replaced; service, controller and Media3 session are production. */
@Implements(AndroidAccountCredentialStore::class)
class FixtureAccountStore {
    @Implementation fun load(): StoredAccount = StoredAccount("service-fixture", "Fixture",
        "http://127.0.0.1:9", "USER_CANARY", "PASSWORD_CANARY", true)
    @Implementation fun activeAccountId(): String = "service-fixture"
}

/**
 * Spec §12.5: the service hands the controller the saved choice and the default network's cost, and
 * follows both as they change, so the next item resolves at the quality for the network it is on.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [FixtureAccountStore::class],
    instrumentedPackages = ["com.legitimateapps.dulcet"])
class PlaybackServiceStreamingQualityTest {
    @Test fun theControllerFollowsTheSavedChoiceAndTheNetworksCost() {
        val application = org.robolectric.RuntimeEnvironment.getApplication()
        val settings = com.legitimateapps.dulcet.playback.StreamingQualitySettings.get(application)
        settings.set(com.legitimateapps.dulcet.core.StreamingQualityPreference(
            com.legitimateapps.dulcet.core.StreamingQuality.Original, com.legitimateapps.dulcet.core.StreamingQuality.Kbps192))
        val lifecycle = Robolectric.buildService(PlaybackService::class.java).create()
        try {
            val playback = assertNotNull(lifecycle.get().ensurePlayback())
            val connectivity = org.robolectric.Shadows.shadowOf(
                application.getSystemService(android.net.ConnectivityManager::class.java))
            val callback = connectivity.networkCallbacks.single()
            val network = org.robolectric.shadows.ShadowNetwork.newInstance(1)
            fun report(notMetered: Boolean) {
                val capabilities = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
                if (notMetered) org.robolectric.Shadows.shadowOf(capabilities)
                    .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                callback.onCapabilitiesChanged(network, capabilities)
            }

            // Before the OS has classified a network, the metered choice applies.
            assertEquals(com.legitimateapps.dulcet.core.StreamingQuality.Kbps192, playback.nextStreamingQuality)
            report(notMetered = true)
            assertEquals(com.legitimateapps.dulcet.core.StreamingQuality.Original, playback.nextStreamingQuality)
            settings.set(com.legitimateapps.dulcet.core.StreamingQualityPreference(
                com.legitimateapps.dulcet.core.StreamingQuality.Kbps256, com.legitimateapps.dulcet.core.StreamingQuality.Kbps192))
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals(com.legitimateapps.dulcet.core.StreamingQuality.Kbps256, playback.nextStreamingQuality)
            report(notMetered = false)
            assertEquals(com.legitimateapps.dulcet.core.StreamingQuality.Kbps192, playback.nextStreamingQuality)
        } finally {
            lifecycle.destroy()
            application.getSharedPreferences("dulcet.streaming-quality", 0).edit().clear().commit()
        }
        assertTrue(org.robolectric.Shadows.shadowOf(
            application.getSystemService(android.net.ConnectivityManager::class.java)).networkCallbacks.isEmpty(),
            "the service's network callback is removed with the service")
    }

    /** The first song must not resolve before the network is classified: the controller reads it at creation. */
    @Test fun theNetworkIsClassifiedWhenTheServiceIsCreatedBeforeAnyCallback() {
        val application = org.robolectric.RuntimeEnvironment.getApplication()
        val settings = com.legitimateapps.dulcet.playback.StreamingQualitySettings.get(application)
        settings.set(com.legitimateapps.dulcet.core.StreamingQualityPreference(
            com.legitimateapps.dulcet.core.StreamingQuality.Original, com.legitimateapps.dulcet.core.StreamingQuality.Kbps96))
        val manager = application.getSystemService(android.net.ConnectivityManager::class.java)
        val shadow = org.robolectric.Shadows.shadowOf(manager)
        val wifi = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
        org.robolectric.Shadows.shadowOf(wifi).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        shadow.setNetworkCapabilities(manager.activeNetwork, wifi)
        val lifecycle = Robolectric.buildService(PlaybackService::class.java).create()
        try {
            val playback = assertNotNull(lifecycle.get().ensurePlayback())
            // No callback has been delivered: the looper is not idled and none is invoked.
            assertEquals(com.legitimateapps.dulcet.core.StreamingQuality.Original, playback.nextStreamingQuality)
        } finally {
            lifecycle.destroy()
            shadow.setNetworkCapabilities(manager.activeNetwork, null)
            application.getSharedPreferences("dulcet.streaming-quality", 0).edit().clear().commit()
        }
    }
}
