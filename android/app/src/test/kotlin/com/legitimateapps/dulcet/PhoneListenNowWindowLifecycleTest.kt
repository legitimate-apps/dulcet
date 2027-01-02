package com.legitimateapps.dulcet

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.remember
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.legitimateapps.dulcet.core.AndroidPlaybackState
import com.legitimateapps.dulcet.library.*
import com.legitimateapps.dulcet.search.SearchAccount
import com.legitimateapps.dulcet.search.conformance.LoopbackLibraryServer
import com.legitimateapps.dulcet.search.conformance.closeLibraryReader
import com.legitimateapps.dulcet.search.conformance.waitOnMain
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-port")
class PhoneListenNowWindowLifecycleTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context = RuntimeEnvironment.getApplication()
    private val server = LoopbackLibraryServer().apply { dulcetHome = true }
    private val account = SearchAccount("home-window-account", server.url, "u", "p", true)
    private lateinit var session: LibrarySession

    @After fun close() {
        if (::session.isInitialized) session.close()
        closeLibraryReader()
        server.close()
        context.deleteDatabase("dulcet.db")
    }

    @Test fun refreshUpdatesAnEmptyRecentPlaylistShelfWhileItIsOffscreen() {
        compose.setContent {
            MaterialTheme {
                session = remember { LibrarySession(context, account, true) }
                PhoneListenNow(account, session, PhoneActions(openAlbum = {}, openArtist = {}, back = {},
                    playAlbum = { _, _, _ -> }, playArtist = { _, _, _ -> null }), AndroidPlaybackState(), null)
                LibraryLifecycle(session)
            }
        }
        await("initial recent playlist read and resume card") { recentReads() > 0 && exists("listenNow.resume") }
        // A loaded-empty shelf is never composed now; its window must still receive Refresh.
        await("the empty shelf leaves with its loading look") { !exists("listenNow.recentPlaylists") }
        val before = recentReads()
        server.homePlaylists = listOf("played-playlist" to "Just Played Playlist", "played-2" to "Second Playlist", "played-3" to "Third Playlist")
        compose.runOnIdle { session.refresh() }
        // The window must receive Refresh before its lazy row is composed again.
        await("refreshed recent playlist read") { recentReads() > before }
        await("refreshed recent playlist tile") { exists("listenNow.recentPlaylists.item.0") }
        compose.onNodeWithText("Just Played Playlist").assertIsDisplayed()
    }

    @Test fun theCardLeadsWithTheNewestPlayedAndTheShelfDoesNotRepeatIt() {
        server.homeAlbumCount = 3
        compose.setContent {
            MaterialTheme {
                session = remember { LibrarySession(context, account, true) }
                PhoneListenNow(account, session, PhoneActions(openAlbum = {}, openArtist = {}, back = {},
                    playAlbum = { _, _, _ -> }, playArtist = { _, _, _ -> null }), AndroidPlaybackState(), null)
                LibraryLifecycle(session)
            }
        }
        await("resume card and recent album shelf") { exists("listenNow.resume") && exists("listenNow.recent.item.0") }
        fun titled(title: String) = compose.onAllNodes(hasText(title, substring = true), useUnmergedTree = true).fetchSemanticsNodes().size
        val newest = server.albumTitle("recent", 1)
        kotlin.test.assertEquals(1, titled(newest), "the card, and no tile below it")
        kotlin.test.assertEquals(1, titled(server.albumTitle("recent", 2)), "the next entry leads the shelf")
    }

    /** With nothing playing, the resume offer reads the album it names, so opening the app makes that album's songs known. */
    @Test fun theResumeCardReadsTheAlbumItOffersWhileNothingIsPlaying() {
        compose.setContent {
            MaterialTheme {
                session = remember { LibrarySession(context, account, true) }
                PhoneListenNow(account, session, PhoneActions(openAlbum = {}, openArtist = {}, back = {},
                    playAlbum = { _, _, _ -> }, playArtist = { _, _, _ -> null }), AndroidPlaybackState(), null)
                LibraryLifecycle(session)
            }
        }
        await("resume card") { exists("listenNow.resume") }
        await("offered album read") { server.requests("getAlbum").isNotEmpty() }
        kotlin.test.assertEquals(setOf("recent-1"), server.requests("getAlbum").map { it["id"] }.toSet(), "the offered album, and only it")
    }

    private fun recentReads() = server.requests("getDulcetHome").count { it["shelf"] == "recentPlaylists" }
    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun await(what: String, condition: () -> Boolean) {
        waitOnMain(
            what,
            compose = compose,
            detail = { "recent playlist reads=${recentReads()}: " + compose.onRoot().printToString() },
            condition = condition,
        )
    }
}
