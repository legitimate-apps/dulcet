package com.legitimateapps.dulcet

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import com.legitimateapps.dulcet.core.*
import com.legitimateapps.dulcet.library.DiscoverWishlistSession
import com.legitimateapps.dulcet.search.conformance.FakeDiscoverWishlistSource
import androidx.compose.ui.semantics.SemanticsProperties
import kotlin.test.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],qualifiers="w411dp-h891dp-port")
class PhoneDiscoverTest {
    @get:Rule val compose=createAndroidComposeRule<ComponentActivity>()
    private val source=FakeDiscoverWishlistSource()
    private val session=DiscoverWishlistSession(source)
    @org.junit.After fun close()=session.close()
    @Test fun aWaitThatHasEndedOffersTheRetryAndNoLongerCountsMinutes() {
        failedSearch(DiscoverFailure("rate-limited",System.currentTimeMillis()-1_000,true))
        compose.onNodeWithTag("discover.retry").assertIsEnabled()
        compose.onNodeWithTag("discover.notice.busy").assertTextEquals("Server is busy.")
    }
    @Test fun editionSelectionShowsOnlySelectedTracks() {
        source.albums[null]=DiscoverAlbum(source.item("album"),listOf(DiscoverEdition("one",null,12,emptyList()),DiscoverEdition("two",null,9,emptyList())),"one",source.page(listOf(source.item("song",title="First edition"))))
        source.albums["two"]=source.albums[null]!!.copy(selectedReleaseId="two",tracks=source.page(listOf(source.item("song",title="Second edition"))))
        compose.setContent { MaterialTheme { PhoneDiscoverAlbum(session,"album",{},{}) } }
        compose.onNodeWithTag("discover.album.list").performScrollToNode(hasText("First edition"))
        compose.onNodeWithText("First edition").assertExists()
        compose.onNodeWithTag("discover.album.edition.1").performClick()
        compose.onNodeWithTag("discover.album.list").performScrollToNode(hasText("Second edition"))
        compose.onNodeWithText("Second edition").assertExists()
        compose.onNodeWithText("First edition").assertDoesNotExist()
        assertEquals("two",source.selected.last())
    }
    @Test fun emptyEditionExplainsThatNoSongsAreListed() {
        source.albums[null] = DiscoverAlbum(source.item("album"), emptyList(), "empty-edition", source.page(emptyList()))
        compose.setContent { MaterialTheme { PhoneDiscoverAlbum(session, "album", {}, {}) } }
        compose.onNodeWithTag("discover.album.list").performScrollToNode(hasTestTag("discover.album.tracks.empty"))
        compose.onNodeWithTag("discover.album.tracks.empty").assertTextContains("No songs are listed", substring = true)
    }
    @Test fun artistDetailNamesItsLibraryHeaderAndPrimaryWish() {
        compose.setContent { MaterialTheme { PhoneDiscoverArtist(session,"artist",{},{},{}) } }
        compose.onNodeWithTag("discover.artist.header").assertIsDisplayed()
        revealAction("discover.wish.artist.0")
        compose.onNodeWithTag("discover.wish.artist.0").assertTextContains("Add to wishlist")
    }
    @Test fun albumDetailNamesItsLibraryHeaderAndPrimaryWish() {
        compose.setContent { MaterialTheme { PhoneDiscoverAlbum(session,"album",{},{}) } }
        compose.onNodeWithTag("discover.album.header").assertIsDisplayed()
        revealAction("discover.wish.album.0")
        compose.onNodeWithTag("discover.wish.album.0").assertTextContains("Add to wishlist")
    }
    @Test
    @Config(sdk=[35],qualifiers="w411dp-h891dp-port",fontScale=2f)
    fun largestTextCardArtworkOpensTheAlbum() {
        var opened:String?=null
        compose.setContent { MaterialTheme { PhoneDiscoverArtist(session,"artist",{}, { opened=it }, {}) } }
        compose.onNodeWithTag("discover.artist.list").performScrollToNode(hasTestTag("discover.item.album.0"))
        compose.onNodeWithTag("discover.item.album.0").performTouchInput { click(Offset(8f,8f)) }
        compose.waitForIdle()
        assertEquals("album",opened)
    }
    @Test
    @Config(sdk=[35],qualifiers="w411dp-h891dp-port",fontScale=2f)
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun largestTextResultKeepsFullAccessibleTitleWithinTwoLinesAndWorkingMenuActions() {
        val title="A long recording title that must remain readable"
        val local=DiscoverLibraryRef("provider:test","song","local-song")
        var opened: DiscoverLibraryRef? = null
        val held=source.item("song").copy(title=title,
            availability=DiscoverAvailability("held","known",null,null,null,null,listOf(local)))
        compose.setContent { MaterialTheme {
            DiscoverItemRow(session,held,0,WishSource("search",null),{ opened = it },{},{})
        } }
        val layouts=mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNodeWithText(title,useUnmergedTree=true).assertTextEquals(title)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals(2f,layouts.single().layoutInput.density.fontScale)
        assertTrue(layouts.single().size.width>20,"Positive native text measurement")
        // The visible contract is two lines with ellipsis; accessibility and layout retain the complete title.
        assertEquals(title, layouts.single().layoutInput.text.text)
        assertEquals(2, layouts.single().layoutInput.maxLines)
        assertEquals(2, layouts.single().lineCount)
        revealAction("discover.openLibrary.song.0")
        compose.onNodeWithTag("discover.openLibrary.song.0").assertIsDisplayed().assertHasClickAction().performClick()
        assertEquals(local, opened)
        revealAction("discover.wish.song.0")
        compose.onNodeWithTag("discover.wish.song.0").assertIsDisplayed().assertHasClickAction().performClick()
        assertEquals(1, source.added)
    }
    @Test
    @Config(sdk=[35],qualifiers="w411dp-h891dp-port",fontScale=2f)
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun largestTextAlbumTrackKeepsFullAccessibleTitleWithinTwoLinesAndWorkingMenuActions() {
        val title="A long recording title that must remain readable"
        val local=DiscoverLibraryRef("provider:test","song","local-song")
        var opened: DiscoverLibraryRef? = null
        val held=source.item("song").copy(title=title,
            availability=DiscoverAvailability("held","known",null,null,null,null,listOf(local)))
        compose.setContent { MaterialTheme {
            DiscoverTrackRow(session,held,0,WishSource("album","album"),{ opened = it })
        } }
        val layouts=mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNodeWithText(title,useUnmergedTree=true).assertTextEquals(title)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals(2f,layouts.single().layoutInput.density.fontScale)
        assertTrue(layouts.single().size.width>20,"Positive native text measurement")
        // The visible contract is two lines with ellipsis; accessibility and layout retain the complete title.
        assertEquals(title, layouts.single().layoutInput.text.text)
        assertEquals(2, layouts.single().layoutInput.maxLines)
        assertEquals(2, layouts.single().lineCount)
        revealAction("discover.openLibrary.song.0")
        compose.onNodeWithTag("discover.openLibrary.song.0").assertIsDisplayed().assertHasClickAction().performClick()
        assertEquals(local, opened)
        revealAction("discover.wish.song.0")
        compose.onNodeWithTag("discover.wish.song.0").assertIsDisplayed().assertHasClickAction().performClick()
        assertEquals(1, source.added)
    }
    @Test fun albumCardKeepsArtCleanAndMovesActionsIntoItsMenu() {
        val local=DiscoverLibraryRef("provider:test","album","local-album")
        val held=source.item("album").copy(availability=DiscoverAvailability("held","known",null,12,12,null,listOf(local)))
        var opened:String?=null; var openedLibrary:DiscoverLibraryRef?=null
        compose.setContent { MaterialTheme { DiscoverAlbumCard(session,held,0,WishSource("artist","artist"),{openedLibrary=it},{opened=it}) } }
        compose.onNodeWithTag("discover.openLibrary.album.0").assertDoesNotExist()
        compose.onNodeWithTag("discover.reject.album.0.0").assertDoesNotExist()
        compose.onNodeWithTag("discover.item.menu.album.0").assertDoesNotExist()
        compose.onNodeWithTag("discover.item.album.0").performSemanticsAction(SemanticsActions.OnLongClick)
        revealAction("discover.openLibrary.album.0")
        compose.onNodeWithTag("discover.openLibrary.album.0").assertIsDisplayed()
        compose.onNodeWithTag("discover.reject.album.0.0").assertIsDisplayed()
        revealAction("discover.openLibrary.album.0")
        compose.onNodeWithTag("discover.openLibrary.album.0").performClick()
        assertEquals("local-album",openedLibrary?.id)
        compose.onNodeWithTag("discover.item.album.0").performSemanticsAction(SemanticsActions.OnClick)
        assertEquals("album",opened)
    }
    @Test fun anArtistsOwnDiscoverAlbumCardShowsTheYearAloneAndNotAFullDate() {
        val dated=source.item("album").copy(artist="Fixture Artist 00",releaseDate="2026-03-04")
        compose.setContent { MaterialTheme { DiscoverAlbumCard(session,dated,0,WishSource("artist","artist"),{},{},omitArtist=true) } }
        val shown=compose.onNodeWithTag("discover.item.album.0").fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text }
        assertEquals(listOf(dated.title, "2026", "Not in your library"), shown)
        val title = compose.onNodeWithText(dated.title, useUnmergedTree = true).getBoundsInRoot()
        val year = compose.onNodeWithText("2026", useUnmergedTree = true).getBoundsInRoot()
        assertTrue(year.top - title.bottom in 0.dp..(DulcetSpacing.xs + 1.dp),
            "A one-line card title leaves its unused line below the caption")
    }
    @Test fun aHeldAlbumLeadsWithOpeningItAndWishingDropsBelow() {
        val local=DiscoverLibraryRef("provider:test","album","local-album")
        val held=source.item("album").copy(availability=DiscoverAvailability("held","known",null,12,12,null,listOf(local)))
        compose.setContent { MaterialTheme { DiscoverDetailHeader(session,held,WishSource("album","album"),"header",null,{},{}) } }
        val top={ tag:String -> compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.top }
        assertTrue(top("discover.openLibrary.album.0") < top("discover.wish.album.0"))
    }
    @Test fun heldAlbumPairsPlayAndLibraryAndStacksThePairAtLargeText() {
        val local = DiscoverLibraryRef("provider:test", "album", "local-album")
        val held = source.item("album").copy(availability = DiscoverAvailability("held", "known", null, 12, 12, null, listOf(local)))
        val scale = androidx.compose.runtime.mutableStateOf(1f)
        compose.setContent {
            val density = androidx.compose.ui.platform.LocalDensity.current
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(density.density, scale.value)
            ) {
                MaterialTheme { DiscoverDetailHeader(session, held, WishSource("album", "album"), "header", null, {}, {}, playLibrary = {}) }
            }
        }
        fun bounds(action: String) = compose.onNodeWithTag("discover.$action.album.0").getBoundsInRoot()
        val play = bounds("play")
        val open = bounds("openLibrary")
        assertEquals(play.top, open.top)
        val widthDifference = (play.right - play.left) - (open.right - open.left)
        assertTrue(kotlin.math.abs(widthDifference.value) <= 1f, "Action widths differ by $widthDifference")
        val gap = open.left - play.right
        assertTrue(kotlin.math.abs((gap - DulcetSpacing.m).value) <= 1f, "Action gap was $gap")
        assertTrue(open.bottom <= bounds("wish").top)
        compose.runOnIdle { scale.value = 2f }
        assertTrue(bounds("play").bottom <= bounds("openLibrary").top)
        assertTrue(bounds("openLibrary").bottom <= bounds("wish").top)
        assertEquals(bounds("play").right - bounds("play").left, bounds("openLibrary").right - bounds("openLibrary").left)
    }

    @Test fun editionDatesReadAsDatesAtEveryPrecision() {
        assertEquals("Mar 4, 2026",discoverEditionDate("2026-03-04",java.util.Locale.US))
        assertEquals("Mar 2026",discoverEditionDate("2026-03",java.util.Locale.US))
        assertEquals("2026",discoverEditionDate("2026",java.util.Locale.US))
        assertEquals("unknown",discoverEditionDate("unknown",java.util.Locale.US))
        assertEquals("2026-13-04",discoverEditionDate("2026-13-04",java.util.Locale.US))
    }
    @Test fun albumCardMenuOffersWishForNotHeldMusic() {
        compose.setContent { MaterialTheme { DiscoverAlbumCard(session,source.item("album"),0,WishSource("artist","artist"),{},{}) } }
        compose.onNodeWithTag("discover.wish.album.0").assertDoesNotExist()
        compose.onNodeWithTag("discover.item.album.0").performSemanticsAction(SemanticsActions.OnLongClick)
        revealAction("discover.wish.album.0")
        compose.onNodeWithTag("discover.wish.album.0").assertIsDisplayed()
        revealAction("discover.wish.album.0")
        compose.onNodeWithTag("discover.wish.album.0").performClick()
        assertEquals(1,source.added)
    }
    /** The page's answer, released only after the loading page has been laid out, as a network answer is. */
    private class HeldDetails(private val fake: FakeDiscoverWishlistSource) : com.legitimateapps.dulcet.library.DiscoverWishlistSource by fake {
        val held = mutableListOf<() -> Unit>()
        var artist: DiscoverArtist? = null
        override fun album(mbid: String, releaseId: String?, completion: (DiscoverResult<DiscoverAlbum>) -> Unit) =
            fake.album(mbid, releaseId) { result -> held += { completion(result) } }
        override fun artist(mbid: String, completion: (DiscoverResult<DiscoverArtist>) -> Unit) =
            fake.artist(mbid) { result -> held += { completion(artist?.let { DiscoverResult.Value(it) } ?: result) } }
        fun release() { held.toList().also { held.clear() }.forEach { it() } }
    }
    @Test fun anAlbumThatArrivesAfterItsLoadingPageOpensAtItsHeaderAndAvailability() {
        val local=DiscoverLibraryRef("provider:test","album","local-album")
        source.albums[null]=DiscoverAlbum(source.item("album").copy(availability=DiscoverAvailability("partlyHeld","known",null,8,12,null,listOf(local))),
            listOf(DiscoverEdition("one",null,30,emptyList()),DiscoverEdition("two",null,30,emptyList())),"one",
            source.page((0 until 30).map { source.item("song",title="Track $it") }))
        val details=HeldDetails(source)
        val heldSession=DiscoverWishlistSession(details)
        try {
            compose.setContent { MaterialTheme { PhoneDiscoverAlbum(heldSession,"album",{},{}) } }
            compose.onNodeWithTag("discover.album.loading").assertExists()
            compose.runOnIdle { assertTrue(details.held.isNotEmpty(), "The album answer must still be held") ; details.release() }
            compose.onNodeWithTag("discover.album.header").assertIsDisplayed()
            compose.onNodeWithTag("discover.availability.album.0", useUnmergedTree = true)
                .assertIsDisplayed().assertTextContains("8 of 12", substring = true)
        } finally { heldSession.close() }
    }
    @Test fun anArtistThatArrivesAfterItsLoadingPageOpensAtItsHeader() {
        val details=HeldDetails(source)
        details.artist=DiscoverArtist(source.item("artist"),source.page((0 until 40).map { source.item("album",title="Album $it") }))
        val heldSession=DiscoverWishlistSession(details)
        try {
            compose.setContent { MaterialTheme { PhoneDiscoverArtist(heldSession,"artist",{},{},{}) } }
            compose.onNodeWithTag("discover.artist.loading").assertExists()
            compose.runOnIdle { assertTrue(details.held.isNotEmpty(), "The artist answer must still be held") ; details.release() }
            compose.onNodeWithTag("discover.artist.header").assertIsDisplayed()
        } finally { heldSession.close() }
    }
    private fun revealAction(tag: String) {
        if (compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()) return
        val suffix = tag.substringAfter("discover.").substringAfter('.')
        val trigger = "discover.item.menu.$suffix"
        if (compose.onAllNodesWithTag(trigger).fetchSemanticsNodes().isNotEmpty()) compose.onNodeWithTag(trigger).performClick()
        else compose.onNodeWithTag("discover.item.$suffix").performSemanticsAction(SemanticsActions.OnLongClick)
        compose.waitForIdle()
    }
    @Test fun whatTheServerDoesNotHaveIsAskedForWithOneTap() {
        val here=source.item("album",title="Here").copy(id="here",availability=DiscoverAvailability("held","known","name",null,null,null,emptyList()))
        val missing=source.item("album",title="Missing").copy(id="missing")
        source.publish(source.state.copy(query="mis",groups=listOf(DiscoverGroup("album",source.page(listOf(here,missing)),false,null))))
        val elsewhere=PhoneSearchElsewhere(session,{}, {})
        compose.setContent { MaterialTheme {
            val found=rememberSearchMissing(elsewhere,"mis")!!
            androidx.compose.foundation.lazy.LazyColumn { missingFromServer(found) }
        } }
        compose.onNodeWithText("Missing").assertIsDisplayed(); compose.onNodeWithText("Here").assertDoesNotExist()
        compose.onNodeWithTag("search.request.0").performClick()
        assertEquals(1,source.added)
    }
}
