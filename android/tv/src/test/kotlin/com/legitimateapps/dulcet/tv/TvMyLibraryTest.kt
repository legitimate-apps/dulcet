package com.legitimateapps.dulcet.tv

import androidx.activity.ComponentActivity
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.tv.material3.MaterialTheme
import com.legitimateapps.dulcet.core.AndroidLibraryEntity
import com.legitimateapps.dulcet.core.AndroidLibraryEntityKind
import com.legitimateapps.dulcet.core.AndroidLibraryReader
import com.legitimateapps.dulcet.library.MyLibraryAlbum
import com.legitimateapps.dulcet.library.MyLibrarySession
import com.legitimateapps.dulcet.library.MyLibrarySong
import com.legitimateapps.dulcet.search.SearchAccount
import com.legitimateapps.dulcet.search.conformance.FakeMyLibrarySource
import com.legitimateapps.dulcet.search.conformance.LoopbackLibraryServer
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The TV's My Library / Browse split (spec §29.4) over TvLibraryEntry — the real top bar, routes,
 * focus memory and production session/reader; the server is a loopback fixture and My Library is
 * seated from a fake standing where the core's `AndroidMyLibrary` facade lands. Every move is a
 * remote key; nothing is clicked or focused semantically.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w960dp-h540dp-land-television")
class TvMyLibraryTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val context = RuntimeEnvironment.getApplication()
    private val server = LoopbackLibraryServer()
    private val account = SearchAccount("provider:tv-mylibrary", server.url, "u", "p", true)
    private val myLibrarySessions = mutableListOf<MyLibrarySession>()

    @After fun close() {
        myLibrarySessions.forEach(MyLibrarySession::close)
        var closed = false
        AndroidLibraryReader.closeCurrent { closed = true }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        while (!closed && System.nanoTime() < deadline) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        server.close()
        context.deleteDatabase("dulcet.db")
        context.getSharedPreferences("dulcet.ui", 0).edit().clear().commit()
    }

    @Test fun tvCompositionDoesNotInstantiateFeature() {
        server.dulcetDiscoverWishlist = true
        // Prove the fixture's advertisement independently; the baseline TV need not discover
        // extensions when no feature facade is opened.
        val extensions = org.json.JSONObject(java.net.URI(server.url + "/rest/getOpenSubsonicExtensions.view?f=json")
            .toURL().readText()).getJSONObject("subsonic-response").getJSONArray("openSubsonicExtensions")
        val names = (0 until extensions.length()).map { extensions.getJSONObject(it).getString("name") }
        assertTrue(names.containsAll(listOf("dulcetDiscover", "dulcetWishlist")))
        host(FakeMyLibrarySource(available = false))
        // The catalog is Browse's (server rows in Browse, personal rows in Library): open it for the
        // positive baseline read.
        await("the Library's initial focus on its first section") { focused("library.view.playlists") }
        browseByRemote()
        await("positive baseline catalog response") { server.requests("getAlbumList2").isNotEmpty() }
        for (endpoint in listOf("searchDulcetDiscover", "getDulcetWishlist", "addToDulcetWishlist")) {
            assertTrue(server.requests(endpoint).isEmpty(), "TV must not create Discover: $endpoint")
        }
    }

    private fun host(source: FakeMyLibrarySource) {
        val myLibrary = MyLibrarySession(source).also { myLibrarySessions += it }
        compose.setContent { MaterialTheme { TvLibraryEntry(account, playback = null, myLibrary = myLibrary) { _, _ -> } } }
        compose.waitForIdle()
        // These tests exercise Library; enter it from the new Listen Now landing tab by remote.
        await("Listen Now") { exists("listenNow.surface") }
        val tabs=listOf("listenNow.open","radio.open","search.open","library.open","browse.open","tv.account.open")
        repeat(6) { if(tabs.none(::focused)) key(Key.DirectionUp) }
        repeat(8) { if(!focused("listenNow.open")) key(Key.DirectionLeft) }
        assertFocused("listenNow.open")
        key(Key.DirectionRight)
        assertFocused("radio.open")
        key(Key.DirectionRight)
        assertFocused("library.open")
        key(Key.DirectionCenter)
    }

    // ---- The split -----------------------------------------------------------------------------------

    @Test fun aServerWithMyLibrarySplitsTheBarAndBrowseKeepsTheCatalog() {
        host(FakeMyLibrarySource(albums = listOf(album("album-kept", "Kind of Blue"))))
        // One initial focus: the left pane's first section, never a Recently Added card as well.
        await("My library's home, the remote on its first section") { focused("mylibrary.view.playlists") }
        await("Recently Added") { exists("mylibrary.recent.album.0") }
        settle()
        assertFocused("mylibrary.view.playlists")
        // The name is on the focusable card alone, so a screen reader and a lookup by name meet it once.
        val named = compose.onAllNodes(hasText("Kind of Blue") and hasAnyAncestor(hasTestTag("mylibrary.surface"))).fetchSemanticsNodes()
        assertEquals(listOf("mylibrary.recent.album.0"), named.map { it.config.getOrElse(SemanticsProperties.TestTag) { "?" } })
        assertTrue(exists("mylibrary.surface"))
        assertTrue(exists("browse.open"), "the bar has the Browse tab")
        assertTrue(selected("library.open"), "the bar's Library tab is lit")

        // UP from the card crosses to the bar; where it lands on the bar is geometric, so walk
        // along the bar to Browse from whichever tab the remote first rests on.
        browseByRemote()
        await("the catalog's first card") { exists("library.home.0.item.0") }
        key(Key.DirectionRight)
        await("RIGHT from Browse's sections reaches the catalog's first card") { focused("library.home.0.item.0") }
        assertTrue(server.requests("getAlbumList2").isNotEmpty(), "Browse reads the whole catalog")
        assertTrue(selected("browse.open"), "the bar's Browse tab is lit")
    }

    @Test fun theSplitArrivingWhileLibraryShowsKeepsTheRemoteInLibrary() {
        // The extension is learned after Library opened (a cold launch's handshake): the unsplit root
        // shows and takes its initial focus, then My Library replaces it under the same lit tab. The
        // remote must land in My Library, not fall off the screen it was on onto another tab.
        val source = FakeMyLibrarySource(available = false, albums = listOf(album("album-kept", "Kind of Blue")))
        host(source)
        await("the unsplit root, the remote on its first section") { focused("library.view.playlists") }
        compose.runOnUiThread { source.available = true; source.republish() }
        await("My library replaces it") { exists("mylibrary.surface") }
        await("the remote in My library") { focusedTags().any { it.startsWith("mylibrary.") } }
        repeat(20) { shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(10) }
        compose.waitForIdle()
        assertTrue(focusedTags().any { it.startsWith("mylibrary.") }, "focus stays in My library; focused=${focusedTags()}")
        assertTrue(selected("library.open"), "the bar's Library tab is lit")
    }

    @Test fun withoutTheExtensionTheLibraryIsTheCatalogHomeAndAlbumsOfferNoMembership() {
        host(FakeMyLibrarySource(available = false))
        // Without the extension Library is the unsplit library root, on its first section; the
        // server catalog is Browse's (server rows in Browse, personal rows in Library).
        await("the library root, the remote on its first section") { focused("library.view.playlists") }
        assertTrue(exists("library.surface"))
        assertTrue(exists("browse.open"), "the bar has the Browse tab on every server")
        assertFalse(exists("mylibrary.surface"), "no My library screen")
        browseByRemote()
        await("the catalog's first card") { exists("library.home.0.item.0") }
        key(Key.DirectionRight)
        await("RIGHT from Browse's sections reaches the catalog's first card") { focused("library.home.0.item.0") }
        // The album screen offers no membership control without the extension — including in its
        // More menu.
        key(Key.DirectionCenter)
        await("the loaded album, the remote on Play") { exists("album.more") && focused("album.play") }
        focus("album.more")
        key(Key.DirectionCenter)
        await("the album's menu") { exists("album.menu") }
        assertFalse(exists("album.library"), "no Add to library without the extension")
    }

    @Test fun theEmptyLibraryPointsToBrowseWhichTheRemoteOpens() {
        host(FakeMyLibrarySource())
        await("the empty state beside My library's first section, the remote on that section") {
            exists("mylibrary.browse") && focused("mylibrary.view.playlists")
        }
        settle()
        assertFocused("mylibrary.view.playlists")
        key(Key.DirectionRight)
        await("RIGHT from the section reaches the empty state's Browse") { focused("mylibrary.browse") }
        key(Key.DirectionCenter)
        await("Browse") { exists("library.surface") }
        assertTrue(selected("browse.open"))
    }

    // ---- Add and remove, by remote -------------------------------------------------------------------

    @Test fun anAlbumAddsAndRemovesFromItsScreenByRemote() {
        val source = FakeMyLibrarySource()
        host(source)
        await("the empty state beside the first section") { exists("mylibrary.browse") && focused("mylibrary.view.playlists") }
        key(Key.DirectionRight)
        await("the empty state's Browse") { focused("mylibrary.browse") }
        key(Key.DirectionCenter)
        await("Browse, the remote on its first section") { exists("library.surface") && focused("library.view.artists") }
        await("the catalog's first card") { exists("library.home.0.item.0") }
        key(Key.DirectionRight)
        await("RIGHT from Browse's sections reaches the catalog's first card") { focused("library.home.0.item.0") }

        // The first home card opens its album; membership is a More-menu action.
        key(Key.DirectionCenter)
        await("the album, the remote on Play") { exists("album.surface") && focused("album.play") }
        focus("album.more")
        key(Key.DirectionCenter)
        await("the album's menu, with Add to library") { exists("album.library") }
        assertEquals("Add to library", text("album.library"))

        focus("album.library")
        key(Key.DirectionCenter)
        assertEquals(listOf(true to AndroidLibraryEntity(AndroidLibraryEntityKind.Album, "newest-1")), source.writes.toList())

        focus("album.more")
        key(Key.DirectionCenter)
        await("Remove, the album now a member") { exists("album.library") && text("album.library") == "Remove from library" }
        focus("album.library")
        key(Key.DirectionCenter)
        assertEquals(listOf(
            true to AndroidLibraryEntity(AndroidLibraryEntityKind.Album, "newest-1"),
            false to AndroidLibraryEntity(AndroidLibraryEntityKind.Album, "newest-1"),
        ), source.writes.toList())
        focus("album.more")
        key(Key.DirectionCenter)
        await("Add again, the album removed") { exists("album.library") && text("album.library") == "Add to library" }
    }

    @Test fun aSongRemovesFromItsRowInTheLibraryByRemote() {
        val source = FakeMyLibrarySource(songs = listOf(
            MyLibrarySong("song-kept", "Flamenco Sketches", "album-kept", "Kind of Blue", "Miles Davis", 326_000, null, pending = false)))
        host(source)
        await("the song beside the first section") { exists("mylibrary.recent.track.0") && focused("mylibrary.view.playlists") }
        key(Key.DirectionRight)
        await("RIGHT from the section reaches the song in Recently Added") { focused("mylibrary.recent.track.0") }
        // The row's Remove is in its long-Select menu.
        compose.onNodeWithTag("mylibrary.recent.track.0").performSemanticsAction(SemanticsActions.OnLongClick)
        compose.waitForIdle()
        await("the row's menu") { exists("mylibrary.recent.track.0.actions.library") }
        focus("mylibrary.recent.track.0.actions.library")
        key(Key.DirectionCenter)
        assertEquals(listOf(false to AndroidLibraryEntity(AndroidLibraryEntityKind.Track, "song-kept")), source.writes.toList())
        await("the song gone") { exists("mylibrary.empty") }
    }

    // ---- Helpers -------------------------------------------------------------------------------------

    /**
     * UP from the screen to the bar, along it to Browse, and select it. Where UP lands on the bar is
     * geometric, so walk along from whichever tab the remote first rests on. Browse opens on its
     * first section, Artists: its one initial focus, as Library's is its first section.
     */
    private fun browseByRemote() {
        val bar = listOf("listenNow.open", "radio.open", "library.open", "browse.open", "search.open")
        var ups = 0
        while (bar.none(::focused) && ups < 4) { key(Key.DirectionUp); ups += 1 }
        assertTrue(bar.any(::focused), "UP from the screen reaches the bar; focused=${focusedTags()}")
        var along = 0
        while (!focused("browse.open") && along < 6) {
            // Browse sits between Library and Search.
            key(if (focused("search.open")) Key.DirectionLeft else Key.DirectionRight)
            along += 1
        }
        assertFocused("browse.open")
        key(Key.DirectionCenter)
        await("Browse, the remote on its first section") { exists("library.surface") && focused("library.view.artists") }
        assertTrue(selected("browse.open"), "the bar's Browse tab is lit")
    }

    private fun album(id: String, title: String) =
        MyLibraryAlbum(id, title, "Fixture Artist", "artist-1", 1959, null, 6, explicitlyAdded = true, memberSongCount = 0, pending = false)

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (!runCatching(condition).getOrDefault(false)) {
            compose.waitForIdle()
            check(System.nanoTime() < deadline) { "never: $what; focused=${focusedTags()}" }
            Thread.sleep(10)
        }
    }

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun focused(tag: String): Boolean = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes()
        .any { it.config.getOrElse(SemanticsProperties.Focused) { false } }

    private fun selected(tag: String): Boolean = compose.onAllNodesWithTag(tag).fetchSemanticsNodes()
        .any { it.config.getOrElse(SemanticsProperties.Selected) { false } }

    private fun text(tag: String): String = compose.onAllNodesWithTag(tag).fetchSemanticsNodes()
        .first().config.getOrElse(SemanticsProperties.Text) { emptyList() }.joinToString("\n") { it.text }

    private fun focusedTags(): List<String> = compose.onAllNodes(SemanticsMatcher("focused") {
        it.config.getOrElse(SemanticsProperties.Focused) { false }
    }, useUnmergedTree = true).fetchSemanticsNodes().map { it.config.getOrElse(SemanticsProperties.TestTag) { "?" } }

    private fun focus(tag: String) {
        compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.RequestFocus)
        compose.waitForIdle()
        assertFocused(tag)
    }

    /** Lets every pending focus request run, so a late claim would have moved the remote by now. */
    private fun settle() {
        repeat(20) { shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(10) }
        compose.waitForIdle()
    }
    private fun assertFocused(tag: String) = assertTrue(focused(tag), "$tag holds focus; focused=${focusedTags()}")

    private fun key(key: Key) {
        compose.onAllNodes(isRoot()).onLast().performKeyInput { pressKey(key) }
        compose.waitForIdle()
    }
}
