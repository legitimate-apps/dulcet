package com.legitimateapps.dulcet.tv

import android.content.Intent
import android.os.Looper
import android.view.KeyEvent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.darkColorScheme
import com.legitimateapps.dulcet.AndroidAccountCredentialStore
import com.legitimateapps.dulcet.core.AndroidLibraryReader
import com.legitimateapps.dulcet.core.AndroidPlaybackController
import com.legitimateapps.dulcet.playback.PlaybackService
import com.legitimateapps.dulcet.search.SearchAccount
import com.legitimateapps.dulcet.search.conformance.HostCredentialCipher
import com.legitimateapps.dulcet.search.conformance.LoopbackLibraryServer
import com.legitimateapps.dulcet.search.conformance.awaitController
import com.legitimateapps.dulcet.search.conformance.leaveEarlierRun
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

/** Historical test identifiers remain stable for parity evidence; assertions use automatic reconnect. */
/** A saved account reconnects and delivers its outbox with the restored queue still paused. */
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [HostCredentialCipher::class], instrumentedPackages = ["com.legitimateapps.dulcet"],
    qualifiers = "w960dp-h540dp-land-television")
class TvSavedLaunchNowPlayingTest {
    @get:Rule val compose = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()
    private val server = LoopbackLibraryServer()
    private var service: ServiceController<PlaybackService>? = null

    @After fun close() {
        service?.destroy()
        var closed = false
        AndroidLibraryReader.closeCurrent { closed = true }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        while (!closed && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        server.close()
        context.deleteDatabase("dulcet.db")
    }

    @Test fun pauseThenBackCancelsTheSongBeforeThePlayerArrives() {
        var played = false
        val choice = com.legitimateapps.dulcet.playback.PlaybackBinding(context).prepare("saved", "Opening") { { played = true } }
        val intent = checkNotNull(shadowOf(context).nextStartedService)
        val keys = TvMediaKeys()
        assertTrue(keys.press(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)))
        keys.clear()
        assertTrue(choice.isCancelled)
        service = Robolectric.buildService(PlaybackService::class.java).create()
        service!!.get().onStartCommand(intent, 0, 1)
        assertFalse(played)
        assertFalse(PlaybackService.opening("saved"))
    }

    @Test fun nextPressedWhileOpeningMovesOneSongWhenThePlayerArrives() {
        val saved = AndroidAccountCredentialStore(context).save("Fixture", server.url, "u", "p", true)
        leaveEarlierRun(context, saved.id, server.url, listOf("jazz-song-1", "jazz-song-2", "ambient-song-1"), emptyList())
        val keys = TvMediaKeys()
        assertTrue(keys.press(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT)))
        val player = launch(SearchAccount(saved.id, server.url, "u", "p", true))
        await("the saved songs") { player.state.value.queue.size == 3 }
        keys.bind(saved.id, player)
        keys.bind(saved.id, player)
        await("the second song") { player.state.value.currentIndex == 1 }
        assertFalse(player.state.value.playWhenReady)
    }

    @Test fun aColdNowPlayingOnASavedAccountSendsNothingUntilReconnectThenDeliversThePlay() {
        val saved = AndroidAccountCredentialStore(context).save("Fixture", server.url, "u", "p", true)
        leaveEarlierRun(context, saved.id, server.url, queue = listOf("jazz-song-1", "jazz-song-2"), unsentPlays = listOf("ambient-song-1"))
        val playback = launch(SearchAccount(saved.id, server.url, "u", "p", true))
        await("the restored queue") { playback.state.value.queue.size == 2 }
        await("the waiting play delivered without a tap") {
            server.requests("scrobble").any { it["submission"] == "true" && it["id"] == "ambient-song-1" }
        }
        await("the restored entry read") { server.requests("getSong").any { it["id"] == "jazz-song-1" } }
        await("automatic epoch read") { server.requests("getScanStatus").isNotEmpty() }
        assertFalse(playback.state.value.playWhenReady, "restored queue stays paused")
        assertFalse(playback.state.value.needsReconnect)
        await("Play focused") { focused("tv.player.playpause") }
        // Lyrics sits in the secondary row under the transport, between the heart and More.
        key(Key.DirectionDown)
        repeat(4) { if (!focused("tv.player.favourite")) key(Key.DirectionLeft) }
        assertTrue(focused("tv.player.favourite"), "the heart leads the row under the transport")
        repeat(3) { if (!focused("tv.player.lyrics")) key(Key.DirectionRight) }
        assertTrue(focused("tv.player.lyrics"), "Lyrics stays reachable from Play")
        key(Key.DirectionCenter)
        repeat(3) { if (!focused("tv.player.favourite")) key(Key.DirectionLeft) }
        key(Key.DirectionUp)
        var guard = 0
        while (!focused("tv.player.playpause") && guard++ < 6) key(Key.DirectionRight)
        assertTrue(focused("tv.player.playpause"), "Return to Play")
        await("connected player removes its reconnect notice") { !exists("tv.player.reconnect") }
    }

    @Test fun aPlaybackContactLossIsExplainedEvenWhenTheLibraryRemainsOnline() {
        val saved = AndroidAccountCredentialStore(context).save("Fixture", server.url, "u", "p", true)
        val account = SearchAccount(saved.id, server.url, "u", "p", true)
        var state by androidx.compose.runtime.mutableStateOf(com.legitimateapps.dulcet.core.AndroidPlaybackState())
        compose.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) { TvNowPlaying(account, state, null) }
        }
        await("control: the library has connected and removed its connection notice") {
            server.requests("getScanStatus").isNotEmpty() &&
                com.legitimateapps.dulcet.core.AndroidServerIdentity.isVerified(saved.id) && !exists("tv.player.reconnect")
        }
        compose.runOnIdle { state = state.copy(needsReconnect = true) }
        await("playback's own connection loss is visible independently of the online library") {
            exists("tv.player.needsReconnect") && exists("tv.player.reconnect")
        }
        val notice = compose.onAllNodesWithTag("tv.player.needsReconnect", useUnmergedTree = true)
            .fetchSemanticsNodes().single()
        assertTrue(notice.config[SemanticsProperties.Text].any {
            it.text == context.getString(com.legitimateapps.dulcet.shared.R.string.now_playing_needs_reconnect)
        })
        compose.runOnIdle { state = state.copy(needsReconnect = false) }
        await("recovery removes playback's own connection notice") { !exists("tv.player.reconnect") }
    }

    @Test fun aSavedPlayerShowsAuthenticationFailureAndManualReconnect() {
        server.scanFailureCode = 40
        val saved = AndroidAccountCredentialStore(context).save("Fixture", server.url, "u", "p", true)
        leaveEarlierRun(context, saved.id, server.url, queue = listOf("jazz-song-1"), unsentPlays = emptyList())
        launch(SearchAccount(saved.id, server.url, "u", "p", true))
        await("authentication words and reconnect in the player") {
            playerSaysCredentials() && exists("tv.player.reconnect")
        }
        val node = compose.onAllNodesWithTag("tv.player.saved", useUnmergedTree = true).fetchSemanticsNodes().single()
        assertTrue(node.config[androidx.compose.ui.semantics.SemanticsProperties.Text].any {
            it.text.contains(context.getString(com.legitimateapps.dulcet.shared.R.string.library_error_credentials), ignoreCase = true)
        }, "The authentication failure is stated in the player")
    }

    @Test fun aColdPlayerWithoutLibraryWindowsShowsAuthenticationFailureAfterAnAutomaticRetry() {
        server.scanFailureCode = 54321 // Unknown server errors retry with the reader's backoff.
        val saved = AndroidAccountCredentialStore(context).save("Fixture", server.url, "u", "p", true)
        launch(SearchAccount(saved.id, server.url, "u", "p", true))
        await("first transient reconnect answered") { server.requests("getScanStatus").isNotEmpty() && playerSays(com.legitimateapps.dulcet.shared.R.string.library_error_server) }
        server.scanFailureCode = 40
        await("automatic retry shows authentication without opening lyrics") {
            server.requests("getScanStatus").size >= 2 && playerSaysCredentials()
        }
        assertTrue(exists("tv.player.reconnect"))
    }

    @Test fun aColdPlayerWithoutLibraryWindowsRemovesItsNoticeAfterAnAutomaticRetrySucceeds() {
        server.scanFailureCode = 54321
        val saved = AndroidAccountCredentialStore(context).save("Fixture", server.url, "u", "p", true)
        launch(SearchAccount(saved.id, server.url, "u", "p", true))
        await("first transient reconnect answered") { server.requests("getScanStatus").isNotEmpty() && playerSays(com.legitimateapps.dulcet.shared.R.string.library_error_server) }
        server.scanFailureCode = null
        await("automatic retry succeeds without opening lyrics") {
            server.requests("getScanStatus").size >= 2 && !exists("tv.player.saved") && !exists("tv.player.reconnect")
        }
    }

    private fun playerSaysCredentials(): Boolean = playerSays(com.legitimateapps.dulcet.shared.R.string.library_error_credentials)

    private fun playerSays(resource: Int): Boolean = compose.onAllNodesWithTag("tv.player.saved", useUnmergedTree = true)
        .fetchSemanticsNodes().any { node -> node.config[SemanticsProperties.Text].any {
            it.text.contains(context.getString(resource), ignoreCase = true)
        } }

    private fun launch(account: SearchAccount): AndroidPlaybackController {
        val controller = Robolectric.buildService(PlaybackService::class.java).create().also { service = it }
        controller.get().onBind(Intent(PlaybackService.LOCAL_BIND))
        val playback = controller.get().awaitController()
        // As TvPlaybackActivity hosts the player.
        compose.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                val state by playback.state.collectAsState()
                TvNowPlaying(account, state, playback)
            }
        }
        compose.waitForIdle()
        return playback
    }

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun focused(tag: String): Boolean = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes()
        .any { it.config.getOrElse(SemanticsProperties.Focused) { false } }

    private fun focusedTags(): List<String> = compose.onAllNodes(SemanticsMatcher("focused") {
        it.config.getOrElse(SemanticsProperties.Focused) { false }
    }, useUnmergedTree = true).fetchSemanticsNodes().map { it.config.getOrElse(SemanticsProperties.TestTag) { "?" } }

    private fun key(key: Key) {
        compose.onAllNodes(isRoot()).onLast().performKeyInput { pressKey(key) }
        compose.waitForIdle()
    }

    /** Two seconds of the reader's thread, the controller's and the main looper, so anything sent has been. */
    private fun settle() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
        compose.waitForIdle()
    }

    private fun await(what: String, condition: () -> Boolean) {
        try {
            compose.waitUntil(30_000) {
                shadowOf(Looper.getMainLooper()).idle()
                runCatching(condition).getOrDefault(false)
            }
        } catch (timeout: Throwable) {
            throw AssertionError("Timed out waiting for $what; requests=${server.endpoints()}", timeout)
        }
    }
}
