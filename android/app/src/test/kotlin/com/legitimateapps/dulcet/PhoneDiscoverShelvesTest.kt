package com.legitimateapps.dulcet

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.legitimateapps.dulcet.core.*
import com.legitimateapps.dulcet.library.DiscoverWishlistSession
import com.legitimateapps.dulcet.search.conformance.FakeDiscoverWishlistSource
import kotlin.test.*
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],qualifiers="w411dp-h891dp-port")
class PhoneDiscoverShelvesTest {
    @get:Rule val compose=createAndroidComposeRule<ComponentActivity>()
    private val source=FakeDiscoverWishlistSource()
    private val session=DiscoverWishlistSession(source)
    private val age=DiscoverAge(null,7200,System.currentTimeMillis(),true,false)
    private val artist=source.item("artist").copy(id="opaque:Artist/A")
    @After fun close()=session.close()

    @Test fun curatedPlaylistOffersPlayAndShuffleForItsHeldLocalSongs() {
        val held = source.item("song", "Held song").copy(availability = DiscoverAvailability(
            "held", "known", "recording", 1, 2, null,
            listOf(DiscoverLibraryRef("provider:test", "song", "local-song"))))
        val remote = source.item("song", "Remote song")
        source.playlistAnswer = { id, _ -> DiscoverResult.Value(DiscoverPlaylist(
            DiscoverPlaylistSummary(id, "Public mix", "Fixture creator", 2),
            listOf(DiscoverPlaylistEntry(1, held), DiscoverPlaylistEntry(2, remote)), null, age)) }
        var selected: Triple<String, List<DiscoverItem>, Boolean>? = null
        compose.setContent { MaterialTheme {
            PhoneDiscoverPlaylist(session, "opaque:playlist", PhoneActions({}, {}, {}, { _, _, _ -> }, { _, _, _ -> error("not here") }), playMatches = { title, items, shuffle ->
                selected = Triple(title, items, shuffle)
            })
        } }
        compose.onNodeWithTag("discover.playlist.opaque:playlist.availability").assertTextContains("1 of 2 on the server")
        // The header's count is checkable: the rows say which of them are the held ones.
        compose.onNodeWithTag("discover.playlist.opaque:playlist.entry.1.availability", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("discover.playlist.opaque:playlist.play").performClick()
        assertEquals(Triple("Public mix", listOf(held), false), selected)
        compose.onNodeWithTag("discover.playlist.opaque:playlist.shuffle").performClick()
        assertEquals(Triple("Public mix", listOf(held), true), selected)
        compose.onNodeWithTag("discover.playlist.more").assertExists()
    }
    @Test fun refusedCredentialsKeepPlayAndShuffleLimitedToDownloadedMatches() {
        fun match(id: String) = source.item("song", id).copy(availability = DiscoverAvailability(
            "held", "known", "recording", 1, 1, null, listOf(DiscoverLibraryRef("provider:test", "song", id))
        ))
        val downloaded = match("downloaded")
        val streamed = match("streamed")
        source.playlistAnswer = { id, _ -> DiscoverResult.Value(DiscoverPlaylist(
            DiscoverPlaylistSummary(id, "Public mix", null, 2),
            listOf(DiscoverPlaylistEntry(1, streamed), DiscoverPlaylistEntry(2, downloaded)), null, age
        )) }
        val calls = mutableListOf<Pair<List<DiscoverItem>, Boolean>>()
        compose.setContent { MaterialTheme {
            PhoneDiscoverPlaylist(
                session, "offline-mix", PhoneActions({}, {}, {}, { _, _, _ -> }, { _, _, _ -> error("not here") }),
                playMatches = { _, items, shuffle -> calls += items to shuffle },
                downloadedOnly = true,
                isDownloaded = { it.id == "downloaded" },
            )
        } }
        compose.onNodeWithTag("discover.playlist.offline-mix.play").assertIsEnabled().performClick()
        compose.onNodeWithTag("discover.playlist.offline-mix.shuffle").assertIsEnabled().performClick()
        assertEquals(listOf(listOf(downloaded) to false, listOf(downloaded) to true), calls)
    }
}
