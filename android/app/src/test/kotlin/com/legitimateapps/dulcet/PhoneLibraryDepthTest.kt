package com.legitimateapps.dulcet

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.legitimateapps.dulcet.core.*
import com.legitimateapps.dulcet.library.*
import com.legitimateapps.dulcet.playback.PlaybackBinding
import com.legitimateapps.dulcet.search.*
import com.legitimateapps.dulcet.search.conformance.LoopbackLibraryServer
import com.legitimateapps.dulcet.search.conformance.closeLibraryReader
import com.legitimateapps.dulcet.search.conformance.waitOnMain
import kotlin.test.*
import org.junit.After
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-port")
class PhoneLibraryDepthTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context = RuntimeEnvironment.getApplication()
    private val server = LoopbackLibraryServer().apply { librarySongs = (1..8).map { "song-$it" to "Song $it" } }
    private val account = SearchAccount("depth-account", server.url, "u", "p", true)
    private lateinit var session: LibrarySession
    private var album by mutableStateOf<String?>(null)
    private val actions = PhoneActions(openAlbum = { album = it }, openArtist = {}, back = { album = null },
        playAlbum = { _, _, _ -> }, playArtist = { _, _, _ -> null })

    @After fun close() {
        closeLibraryReader()
        server.close()
        context.deleteDatabase("dulcet.db")
    }

    private fun host(actions: PhoneActions = this.actions) {
        compose.setContent {
            MaterialTheme {
                session = remember { LibrarySession(context, account, true) }
                if (album == null) LibraryHome(account, session, actions)
                else AlbumScreen(account, session, album!!, null, actions)
                LibraryLifecycle(session)
            }
        }
    }

    @Test fun emptyDownloadedViewOffersLibraryExitWithoutNetworkRetryOrFilters() {
        host()
        compose.onNodeWithTag("library.view.downloaded").performScrollTo().performClick()
        await("empty downloaded state") { exists("library.downloaded.empty") }
        compose.onNodeWithTag("library.downloaded.retry").assertDoesNotExist()
        compose.onNodeWithTag("library.downloaded.freshness").assertDoesNotExist()
        compose.onNodeWithTag("library.downloaded.filter.downloaded").assertDoesNotExist()
        compose.onNodeWithTag("library.downloaded.filter.favorites").assertDoesNotExist()
        compose.onNodeWithTag("library.downloaded.browse").assertExists()
    }

    @Test fun filteredDownloadsKeepTheirSelectionAndOfferShowAllInsteadOfSayingNoDownloads() {
        host()
        await("library depth snapshot") { session.depth.value != null }
        compose.runOnIdle { session.setCategoryFilter("downloaded", "favorites") }
        await("favorites filter saved") { session.depth.value?.filter("downloaded") == "favorites" }
        compose.onNodeWithTag("library.view.downloaded").performScrollTo().performClick()
        await("show all action on filtered downloads") { exists("library.downloaded.showAll") }
        compose.onNodeWithTag("library.downloaded.filter.favorites").assertIsSelected()
        compose.onNodeWithText("No favorite downloads").assertIsDisplayed()
        compose.onNodeWithTag("library.downloaded.showAll").performClick()
        await("downloads filter reset to all") { exists("library.downloaded.browse") && session.depth.value?.filter("downloaded") == "all" }
        assertEquals("all", session.depth.value?.filter("downloaded"))
    }

    @Test fun downloadedFavoritesAndSortProjectOnlyTheSelectedPlayableRows() {
        fun track(id: String, title: String, favorite: Boolean, plays: Long) = AndroidLibraryItem.Track(
            id, title, null, null, "Artist", null, null, null, 1_000L, null, null, favorite, null, plays,
            AndroidLibraryPlayability.Downloaded, false)
        val rows = listOf(track("z", "Zulu", true, 2), track("hidden", "Middle", false, 99), track("a", "Alpha", true, 8))
        assertEquals(listOf("a", "z"), projectDownloadedTracks(rows, "title", "favorites").map { it.rawId })
        assertEquals(listOf("z", "a"), projectDownloadedTracks(rows, "titleDescending", "favorites").map { it.rawId })
        assertEquals(listOf("a", "z"), projectDownloadedTracks(rows, "mostPlayed", "favorites").map { it.rawId })
        assertEquals(listOf("hidden", "a", "z"), projectDownloadedTracks(rows, "mostPlayed", "all").map { it.rawId })
    }

    @Test fun aTapInSongsQueuesABoundedRunAroundTheSong() {
        fun song(id: String, playability: AndroidLibraryPlayability = AndroidLibraryPlayability.Downloaded) =
            AndroidLibraryItem.Track(id, "Song", null, null, "Artist", null, null, null, 1_000L, null, null, false, null, 0, playability, false)
        // One that cannot play now beside each that can: it takes no place in the run.
        val songs = List(2_000) { listOf(song("t$it"), song("off$it", AndroidLibraryPlayability.UnavailableOffline)) }.flatten()
        fun run(index: Int) = songsRun(songs, "t$index").map { it.rawId }
        assertEquals((900 until 1_500).map { "t$it" }, run(1_000))
        assertEquals((0 until 500).map { "t$it" }, run(0))
        assertEquals((1_899 until 2_000).map { "t$it" }, run(1_999))
    }

    @Test fun initialSavedCategorySnapshotArrivesWithoutAnotherRead() {
        val reader = AndroidLibraryReader.forAccount(context, account.toReaderAccount(), true)
        reader.setLibraryCategory("albums", "ByYear", "favorites")
        session = LibrarySession(context, account, true)
        waitOnMain("initial saved category snapshot") { session.depth.value != null }
        assertEquals("ByYear", session.depth.value!!.sort("albums"))
        assertEquals("favorites", session.depth.value!!.filter("albums"))
        session.close()
    }

    @Test fun pinningAnAlbumExposesThePinnedDestinationAndUnpinRemovesItWithoutChangingFavorites() {
        host()
        compose.onNodeWithTag("library.view.albums").performClick()
        await("first album row") { exists("library.albums.item.0") }
        compose.onNodeWithTag("library.albums.item.0").performClick()
        await("album menu") { exists("album.menu") }
        compose.onNodeWithTag("album.menu").performClick()
        await("album pin action") { exists("album.pin") }
        compose.onNodeWithTag("album.pin").performClick()
        await("album pin count") { session.depth.value?.pinCount == 1 }
        assertEquals("album", session.depth.value!!.pinKind(0))
        assertTrue(server.requests("star").isEmpty(), "pin is distinct from a server favorite")
        compose.onNodeWithTag("album.back").performClick()
        await("pinned destination row") { exists("library.view.pinned") }
        compose.onNodeWithTag("library.view.pinned").performScrollTo().performClick()
        await("first pinned item") { exists("library.pinned.item.0") }
        assertTrue(text("library.pinned.item.0").contains("Album 1"))
        assertTrue(text("library.pinned.item.0").contains("Album ·"), "Pins identify their kind in supporting text")
        compose.onNodeWithTag("library.pinned.item.0.menu").performClick()
        compose.onNodeWithTag("library.pinned.unpin.0").performClick()
        await("unpinned album removed") { session.depth.value?.pinCount == 0 && !exists("library.pinned.item.0") }
    }

    @Test fun rapidCategoryAndPinChangesKeepTheLastIntentBeforeSnapshotsReturn() {
        host()
        val surface = session.openAlbums(AndroidAlbumListType.AlphabeticalByName)
        try {
            await("albums and depth loaded") { surface.state.value?.items?.isNotEmpty() == true && session.depth.value != null }
            val album = surface.state.value!!.items.first()
            var saved: LibraryDepthState? = null
            compose.runOnIdle {
                session.setCategorySort("albums", "ByYear")
                session.setCategoryFilter("albums", "favorites")
                session.togglePin(album)
                session.togglePin(album)
                AndroidLibraryReader.forAccount(context, account.toReaderAccount(), true).libraryDepthState { saved = it }
            }
            await("saved depth state callback") { saved != null }
            assertEquals("ByYear", saved!!.sort("albums"))
            assertEquals("favorites", saved!!.filter("albums"))
            assertEquals(0, saved!!.pinCount)
            await("session depth reflects last intent") { session.depth.value?.filter("albums") == "favorites" && session.depth.value?.pinCount == 0 }
        } finally { surface.close() }
    }

    @Test fun songsShuffleRequestsTheWholeCatalogInsteadOfShufflingTheVisiblePage() {
        val provider = account.providerInstanceId
        server.songsByGenre = mapOf("Jazz" to checkNotNull(server.librarySongs))
        server.holdStreams = true
        AndroidPlaybackController(context, PlaybackEndpointAccount(provider, server.url, "u", "p", true)).use { player ->
            val binding = PlaybackBinding().apply { bind(player) }
            host(actions.copy(shuffleAll = { shuffle, title -> shuffle.start(binding, provider, title) {} }))
            compose.onNodeWithTag("library.view.songs").performClick()
            await("first song row") { exists("library.songs.track.0") }
            assertTrue(server.requests("search3").any { it["query"] == "" })
            compose.onNodeWithTag("library.songs.shuffleAll").performClick()
            await("shuffled songs played") { player.state.value.queue.isNotEmpty() }
            assertEquals((1..8).map { "song-$it" }.toSet(), player.state.value.queue.map { it.track.rawId }.toSet())
            assertTrue(player.state.value.shuffle)
            assertTrue(server.requests("getRandomSongs").all { it["size"] == "500" })
            assertTrue(server.requests("getRandomSongs").isNotEmpty())
        }
    }

    @Test fun anEmptyFilteredSongsListDoesNotOfferCatalogWideShuffleBesideShowAll() {
        host()
        compose.onNodeWithTag("library.view.songs").performClick()
        await("first song row") { exists("library.songs.track.0") }
        compose.onNodeWithTag("library.songs.filter.favorites").performClick()
        await("show all on empty filtered songs") { exists("library.songs.showAll") }
        compose.onNodeWithTag("library.songs.empty").assertIsDisplayed()
        compose.onNodeWithTag("library.songs.shuffleAll").assertDoesNotExist()
        compose.onNodeWithTag("library.songs.showAll").performClick()
        await("songs restored after show all") { exists("library.songs.track.0") }
        compose.onNodeWithTag("library.songs.shuffleAll").assertExists()
    }

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun text(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().config.getOrElse(SemanticsProperties.Text) { emptyList() }.joinToString { it.text }
    private fun await(what: String, condition: () -> Boolean) {
        waitOnMain(
            what,
            compose = compose,
            detail = { "${session.depth.value?.pinCount} pins; pinned frames=${session.observation.value.surfaces["pinned"]}: " + compose.onRoot().printToString() },
            condition = condition,
        )
    }
}
