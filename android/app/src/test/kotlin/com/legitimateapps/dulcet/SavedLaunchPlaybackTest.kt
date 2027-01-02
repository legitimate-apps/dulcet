package com.legitimateapps.dulcet

import android.content.Context
import android.content.Intent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.legitimateapps.dulcet.core.AndroidPlaybackController
import com.legitimateapps.dulcet.core.AndroidPlaybackStorage
import com.legitimateapps.dulcet.playback.PlaybackService
import com.legitimateapps.dulcet.search.ProductionSearchHostDependencies
import com.legitimateapps.dulcet.search.SearchAccount
import com.legitimateapps.dulcet.search.SearchHostDependencies
import com.legitimateapps.dulcet.search.SearchPresenter
import com.legitimateapps.dulcet.search.conformance.HostCredentialCipher
import com.legitimateapps.dulcet.search.conformance.LoopbackLibraryServer
import com.legitimateapps.dulcet.search.conformance.closeLibraryReader
import com.legitimateapps.dulcet.search.conformance.awaitController
import com.legitimateapps.dulcet.search.conformance.leaveEarlierRun
import com.legitimateapps.dulcet.search.conformance.waitOnMain
import kotlinx.coroutines.runBlocking
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

/** Historical test identifiers remain stable for parity evidence; assertions use automatic reconnect. */
/** A saved account reconnects and delivers its outbox with the restored queue still paused. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [HostCredentialCipher::class], instrumentedPackages = ["com.legitimateapps.dulcet"],
    qualifiers = "w411dp-h891dp-port")
class SavedLaunchPlaybackTest {
    @get:Rule val compose = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()
    private val server = LoopbackLibraryServer()
    private var service: ServiceController<PlaybackService>? = null

    @After fun close() {
        service?.destroy()
        closeLibraryReader()
        server.close()
        context.deleteDatabase("dulcet.db")
        context.getSharedPreferences("dulcet.ui", 0).edit().clear().commit()
    }

    @Test fun signingInAgainDuringRestoreKeepsTheSavedQueue() {
        val store = AndroidAccountCredentialStore(context)
        val saved = store.save("Fixture", server.url, "earlier-run", "earlier-run", true)
        leaveEarlierRun(context, saved.id, server.url, listOf("jazz-song-1"), emptyList())
        val owner = Robolectric.buildService(PlaybackService::class.java).create().also { service = it }.get()
        owner.onBind(Intent(PlaybackService.LOCAL_BIND))
        // Behind the account read on storage, before its reply on the paused main looper.
        runBlocking(AndroidPlaybackStorage.accountDispatcher) {
            checkNotNull(store.saveAuthenticatedContinuation(saved, saved.copy(password = "new")))
        }
        val player = owner.awaitController()
        waitOnMain("the restored queue") { player.state.value.queue.isNotEmpty() }
        assertEquals("jazz-song-1", player.state.value.queue.single().track.rawId)
        assertFalse(player.state.value.playWhenReady)
    }

    @Test fun aRelaunchWithAQueueAndAnUnsentPlaySendsNothingUntilReconnectThenDeliversThePlay() {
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
        assertFalse(exists("player.needsReconnect"))
    }

    @Test fun aSavedPlayerShowsAuthenticationFailureAndManualReconnect() {
        server.scanFailureCode = 40
        val saved = AndroidAccountCredentialStore(context).save("Fixture", server.url, "u", "p", true)
        leaveEarlierRun(context, saved.id, server.url, queue = listOf("jazz-song-1"), unsentPlays = emptyList())
        launch(SearchAccount(saved.id, server.url, "u", "p", true))
        await("the full player") { exists("player.mini") }
        click("player.mini")
        await("authentication words and reconnect in the player") {
            exists("player.savedLine") && exists("player.reconnect")
        }
        val node = compose.onAllNodesWithTag("player.savedLine", useUnmergedTree = true).fetchSemanticsNodes().single()
        assertTrue(node.config[androidx.compose.ui.semantics.SemanticsProperties.Text].any {
            it.text.contains(context.getString(com.legitimateapps.dulcet.shared.R.string.library_error_credentials), ignoreCase = true)
        }, "The authentication failure is stated in the player")
    }

    private fun launch(account: SearchAccount): AndroidPlaybackController {
        val controller = Robolectric.buildService(PlaybackService::class.java).create().also { service = it }
        controller.get().onBind(Intent(PlaybackService.LOCAL_BIND))
        val playback = controller.get().awaitController()
        val dependencies = object : SearchHostDependencies {
            override fun loadAccount(context: Context): SearchAccount = account
            override fun createPresenter(account: SearchAccount, context: Context, foreground: Boolean): SearchPresenter =
                ProductionSearchHostDependencies.createPresenter(account, context, foreground)
        }
        // As MainActivity hosts a saved account.
        compose.setContent { MaterialTheme { PhoneApp(account, dependencies, PhonePlaybackRequests(), playback, restoredAccount = true) } }
        compose.waitForIdle()
        return playback
    }

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun click(tag: String) {
        await(tag) { exists(tag) }
        compose.onNodeWithTag(tag).performClick()
        compose.waitForIdle()
    }

    private fun await(what: String, condition: () -> Boolean) {
        waitOnMain(what, compose = compose, detail = { "requests=${server.endpoints()}" }, condition = condition)
    }
}
