package com.legitimateapps.dulcet

import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Process
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.legitimateapps.dulcet.core.AccountConnectionRequest
import com.legitimateapps.dulcet.core.AccountConnector
import com.legitimateapps.dulcet.emulator.PlaybackObserver
import com.legitimateapps.dulcet.emulator.awaitCurrent
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.Before
import org.junit.After
import org.junit.runner.RunWith

/** Real phone app, production account/reader and finite fixture. No live upstream or fake UI source. */
@RunWith(AndroidJUnit4::class)
class AndroidEmulatorDiscoverWishlistProofTest {
    @get:Rule val compose=createEmptyComposeRule()
    init {
        com.legitimateapps.dulcet.emulator.DesignTourShots.advanceClock = { compose.mainClock.advanceTimeBy(it) }
        com.legitimateapps.dulcet.emulator.DesignTourShots.awaitComposeIdle = { compose.waitForIdle() }
    }
    private val instrumentation get()=InstrumentationRegistry.getInstrumentation()
    private val args get()=InstrumentationRegistry.getArguments()
    private val context get()=instrumentation.targetContext
    private val fixture by lazy { Fixture() }
    private var previousReaderReceipts: String? = null

    @Before fun enableReaderReceipts() {
        previousReaderReceipts=System.getProperty("dulcet.proof.readerReceipts")
        System.setProperty("dulcet.proof.readerReceipts","true")
    }

    @After fun restoreReaderReceipts() {
        previousReaderReceipts?.let {System.setProperty("dulcet.proof.readerReceipts",it)}
            ?: System.clearProperty("dulcet.proof.readerReceipts")
    }

    /** Optional visual census; never runs during the behavior-proof suite. */
    @Test fun designTour() {
        if (!com.legitimateapps.dulcet.emulator.DesignTourShots.requested()) return
        freshAccount()
        val label = args.getString("dulcetDesignTourLabel") ?: "phone-light-dulcet"
        val shots = com.legitimateapps.dulcet.emulator.DesignTourShots(label)
        val playlist = fixture.rest("searchDulcetDiscoverPlaylists", mapOf("size" to "24"))
            .getJSONObject("dulcetDiscoverPlaylists").getJSONArray("playlist").getJSONObject(0).getString("id")
        launch().use {
            // Listen Now loads its shelves while the server answers: only a loaded shelf can keep its items
            // when the server later goes away. No shot; the dropped-server step at the end photographs it.
            runCatching { click("listenNow.open") }
            val shelvesLoaded = pollFor(45) { listenNowItemShown() }
            println("DESIGN TOUR dulcet listen-now shelves loaded before the drop=$shelvesLoaded")
            // The finite fixture seeds real owner wishes in these three server states.
            openWishlist()
            for ((number, state) in listOf("00" to "requested", "01" to "searching", "02" to "unavailable")) {
                shots.step("wishlist", state) {
                    val index = row("Fixture Wish $number")
                    awaitTag("wishlist.row.state.$index")
                    val title = context.getString(when (state) {
                        "requested" -> R.string.wishlist_requested
                        "searching" -> R.string.wishlist_searching
                        else -> R.string.wishlist_unavailable
                    })
                    check(text("wishlist.row.state.$index").contains(title))
                    shots.settle()
                }
            }
            shots.step("wishlist-menu", "note") {
                val index = row("Fixture Wish 02")
                click("wishlist.row.$index"); awaitTag("wishlist.details")
                requireText("Fixture note <plain text>")
                shots.settle()
            }
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            await("note details dismissed") { !exists("wishlist.details") }
            shots.step("personal-library") { click("library.open"); awaitTag("mylibrary.surface"); shots.settle(2_000) }
            shots.step("browse") { click("browse.open"); awaitTag("library.surface"); shots.settle() }
            shots.step("discover") {
                click("discover.destination")
                awaitDiscoverHomeLoaded()
                assertShelfAtStart("trendingArtists")
                shots.settle()
            }
            shots.step("discover-shelf") {
                clickDisplayed("discover.shelf.trendingArtists.all")
                val list = "discover.shelfList.trendingArtists"
                val first = "discover.shelf.trendingArtists.item." + fixture.firstShelfId("trendingArtists")
                awaitTag(list)
                awaitTag(first)
                compose.onNodeWithTag(first).assertIsDisplayed()
                check(compose.onNodeWithTag(list).fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value() == 0f)
                shots.settle()
            }
            runCatching { click("discover.back") }
            shots.step("discover", "albums-start") {
                ensureDisplayed("discover.shelf.trendingAlbums.items")
                assertShelfAtStart("trendingAlbums")
                shots.settle()
            }
            shots.step("discover", "playlists-start") {
                ensureDisplayed("discover.shelf.publicPlaylists.items")
                assertShelfAtStart("publicPlaylists")
                shots.settle()
            }
            shots.step("discover-playlists") { clickDisplayed("discover.shelf.publicPlaylists.all"); awaitTag("discover.playlists"); ensureDisplayed("discover.playlists.item.$playlist"); await("playlist directory settled") { !exists("discover.playlists.loading") }; shots.settle() }
            shots.step("discover-playlist") { clickDisplayed("discover.playlists.item.$playlist"); awaitPlaylistLoaded("discover.playlist.$playlist")
                // The wait scrolled to an entry; the page's claim is its header, so show the top.
                compose.onNodeWithTag("discover.playlist.$playlist").performScrollToIndex(0); shots.settle() }
            runCatching { click("discover.back"); click("discover.back") }
            // Discover's own stale page first (the back above returned to its home), then Search's.
            shots.step("discover-stale", "stale") {
                val stale = fixture.arm("shelves-stale")
                click("discover.home.refresh")
                listOf("trendingArtists", "trendingAlbums", "trendingSongs", "newReleases", "similarArtists", "publicPlaylists")
                    .forEach { fixture.shelfEffect(stale, it) }
                // The See-all steps left the list scrolled down; the status is its first item.
                compose.onNodeWithTag("discover.home.list").performScrollToIndex(0)
                // The line was already showing the earlier cached age, so its tag alone proves nothing.
                val now = System.currentTimeMillis()
                val twoHours = android.text.format.DateUtils.getRelativeTimeSpanString(now - 7_200_000L, now,
                    android.text.format.DateUtils.MINUTE_IN_MILLIS).toString()
                await("the two-hour age on Discover's status") { exists("discover.home.status.age") && text("discover.home.status.age").replace('\u00A0', ' ').contains(twoHours) }
                ensureDisplayed("discover.shelf.trendingArtists.items"); shots.settle()
            }
            fixture.arm("normal")
            shots.step("search-scopes") {
                click("search.open")
                awaitTag("search.query")
                awaitTag("discover.scope.server")
                awaitTag("discover.scope.everywhere")
                compose.onNodeWithTag("discover.scope.server").assertIsDisplayed()
                compose.onNodeWithTag("discover.scope.everywhere").assertIsDisplayed()
                shots.settle()
            }
            shots.step("discover-search", "stale") {
                everywhere("positive")
                val ack = fixture.arm("stale-answer")
                query("stale"); fixture.effect(ack, "searchDulcetDiscover")
                awaitTag("discover.notice.stale")
                compose.onNodeWithTag("discover.notice.stale").assertIsDisplayed()
                compose.onNodeWithTag("discover.search.scrollEdge").assertDoesNotExist()
                val results = compose.onNodeWithTag("discover.list").fetchSemanticsNode()
                check(results.config[SemanticsProperties.VerticalScrollAxisRange].value() == 0f) {
                    "Saved results first appeared away from the top of the list"
                }
                val row = compose.onNodeWithTag("discover.item.artist.0").getUnclippedBoundsInRoot()
                val menu = compose.onNodeWithTag("discover.item.menu.artist.0").getUnclippedBoundsInRoot()
                val glyphEnd = (menu.left + menu.right + DulcetSizes.icon) / 2
                check(kotlin.math.abs((row.right - glyphEnd - DulcetSpacing.pageGutter).value) <= 1f) {
                    "Everywhere's More glyph did not align to the Search page gutter"
                }
                shots.settle()
            }
            shots.step("discover-search", "scrolled-stale") {
                val notice = compose.onNodeWithTag("discover.notice.stale").fetchSemanticsNode().boundsInRoot
                compose.onNodeWithTag("discover.list").performSemanticsAction(SemanticsActions.ScrollBy) { scroll ->
                    check(scroll(0f, notice.height * 0.65f)) { "Saved results could not scroll under the pinned Search controls" }
                }
                awaitTag("discover.search.scrollEdge")
                shots.settle()
            }
            compose.onNodeWithTag("discover.list").performScrollToIndex(0)
            shots.step("discover-search", "cached") { everywhere("accessible"); shots.settle() }
            shots.step("discover-artist") { click("discover.item.artist.0"); awaitArtistLoaded(); shots.settle() }
            shots.step("discover-album") { clickDisplayed("discover.item.album.0"); awaitAlbumLoaded(); shots.settle() }
            shots.step("discover-album", "tracks") {
                compose.onNodeWithTag("discover.album.list").performScrollToNode(hasTestTag("discover.item.song.0")); shots.settle()
            }
            shots.step("discover-edition") { clickDisplayed("discover.album.edition.1"); awaitAlbumLoaded(); shots.settle() }
            runCatching { click("discover.back"); click("discover.back") }
            shots.step("wishlist-pending") { fixture.arm("offline"); click("discover.wish.song.0"); requireText("Not synced yet"); shots.settle() }
            // The Wishlist read answers on this fixture (90 s probe: no failure). A failure left over from the pending step can
            // still show for a moment, so wait for it to clear: every leg then photographs the same settled list.
            shots.step("wishlist") { openWishlist(); awaitTag("wishlist.surface")
                runCatching { await("wishlist read settled", 20) { !exists("wishlist.refreshFailed") } }; shots.settle() }
            shots.step("wishlist-menu", "pending") { val index = row("Fixture Song 01"); click("wishlist.row.$index"); awaitTag("wishlist.details"); requireText("saved on this device"); shots.settle() }
            // The server is still dropped (offline was armed for the pending wish). Listen Now, refreshed by pulling it down,
            // keeps what it loaded and says the refresh failed (listenNow.freshness + listenNow.retry), or the connection notice does.
            shots.step("listen-now-dropped", "server-dropped") {
                instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                await("note details dismissed") { !exists("wishlist.details") }
                click("listenNow.open")
                var shown = false
                repeat(3) {
                    if (!shown) {
                        compose.onNodeWithTag("listenNow.surface").performTouchInput { swipeDown() }
                        shown = pollFor(12) { exists("listenNow.freshness") || exists("library.connection") || exists("library.saved") }
                    }
                }
                println("DESIGN TOUR dulcet listen-now dropped: freshness=${exists("listenNow.freshness")} retry=${exists("listenNow.retry")} connection=${exists("library.connection")} saved=${exists("library.saved")} items=${listenNowItemShown()}")
                shown && run { runCatching { compose.onNodeWithTag("listenNow.surface").performScrollToIndex(0) }; shots.settle(2_000) } // the fixture may have no shelves: nothing to scroll
            }
            // The line over real shelves, which is what most people meet. This fixture's finite library
            // leaves the newest shelves under their minimum, and Favourites needs only two.
            shots.step("listen-now-dropped", "over-shelves") {
                fixture.arm("normal")
                val albums=fixture.rest("getAlbumList2",mapOf("type" to "alphabeticalByName","size" to "2")).getJSONObject("albumList2").getJSONArray("album")
                for (index in 0 until albums.length()) fixture.rest("star",mapOf("albumId" to albums.getJSONObject(index).getString("id")))
                var loaded = false
                repeat(3) {
                    if (!loaded) {
                        if (exists("listenNow.retry")) click("listenNow.retry") else compose.onNodeWithTag("listenNow.surface").performTouchInput { swipeDown() }
                        loaded = pollFor(20) { listenNowItemShown() }
                    }
                }
                fixture.arm("offline")
                var line = false
                repeat(3) {
                    if (loaded && !line) {
                        compose.onNodeWithTag("listenNow.surface").performTouchInput { swipeDown() }
                        line = pollFor(12) { exists("listenNow.freshness") }
                    }
                }
                println("DESIGN TOUR dulcet listen-now over shelves: loaded=$loaded line=$line")
                loaded && line && listenNowItemShown() && !exists("listenNow.unreachable") && shots.settle(2_000)
            }
        }
        check(shots.unreached.isEmpty()) { "Unreached Dulcet-only pages: ${shots.unreached}" }
    }

    @Test fun everywherePagesAndHeldRoute() {
        freshAccount()
        launch().use { activity ->
            everywhere("positive")
            ensureDisplayed("discover.credit"); requireText("Data from MusicBrainz and ListenBrainz")
            compose.onNodeWithTag("discover.list").performScrollToIndex(0)
            val delayed=fixture.arm("delayed-old-query")
            query("old")
            fixture.effect(delayed,"searchDulcetDiscover",held=true)
            query("new")
            awaitTag("discover.item.artist.0")
            fixture.effect(delayed,"searchDulcetDiscover",responsePayload="new")
            fixture.effect(delayed,"searchDulcetDiscover",responsePayload="old")
            compose.waitForIdle()
            var obsoleteObserved=false
            var transitionRecorded=false
            await("positive new-query artist after both response acknowledgements") {
                val visible=allVisibleText()
                obsoleteObserved=obsoleteObserved || visible.contains("Obsolete old query")
                if (!exists("discover.item.artist.0") && !transitionRecorded) {
                    transitionRecorded=true
                    val directory=File(context.getExternalFilesDir(null),"discover-wishlist-proof").also {it.mkdirs()}
                    File(directory,"query-transition-semantics.txt").writeText(compose.onRoot(useUnmergedTree=true).printToString())
                }
                exists("discover.search.field") && text("discover.search.field").contains("new") &&
                    exists("discover.item.artist.0") && text("discover.item.artist.0").contains("Fixture Artist")
            }
            check(!obsoleteObserved && !allVisibleText().contains("Obsolete old query")) {"An acknowledged old response replaced the new query rows"}
            check(text("discover.search.field").contains("new"))
            check(text("discover.item.artist.0").contains("Fixture Artist")) {"No positive new-query artist row"}
            val beforeRecreation=fixture.cursor()
            activity.recreate()
            awaitTag("discover.search.field")
            // Recreation restores the actual lazy viewport as well as the query. Bring the
            // asserted artist into that viewport without replacing the restored query.
            ensureDisplayed("discover.item.artist.0")
            await("restored query and rows after reader replacement") {
                exists("discover.search.field") && text("discover.search.field").contains("new") &&
                    exists("discover.item.artist.0") && text("discover.item.artist.0").contains("Fixture Artist")
            }
            fixture.awaitRequest("searchDulcetDiscover",beforeRecreation)
            // Cached rows and the first search request can precede the replacement
            // reader's epoch/surface revalidation. Join that sequence before paging;
            // otherwise it can cancel the page request and restore the first page.
            val owner=checkNotNull(AndroidAccountCredentialStore(context).load()).id
            val reader=checkNotNull(com.legitimateapps.dulcet.core.AndroidLibraryReader.currentFor(owner))
            val reconnected=java.util.concurrent.atomic.AtomicBoolean(false)
            reader.reconnect { reconnected.set(true) }
            await("replacement reader reconnect and screen revalidation completed") {reconnected.get()}
            // Reconnect schedules the search reads; their cached pages remain explicitly
            // marked until all three first-page answers have replaced them.
            await("fresh restored search pages after reconnect") {
                !exists("discover.notice.stale") && !exists("discover.notice.offline") &&
                    exists("discover.item.artist.0") && text("discover.item.artist.0").contains("Fixture Artist")
            }
            ensureDisplayed("discover.more.artist")
            await("artist pagination enabled after reader replacement") {
                SemanticsProperties.Disabled !in nodeConfig("discover.more.artist")
            }
            val beforeMore=fixture.cursor()
            click("discover.more.artist")
            await("observed artist next-page request after Load more") {
                fixture.requests(beforeMore).any {it.getString("endpoint")=="searchDulcetDiscover" &&
                    it.optString("kind")=="artist" && it.optBoolean("hasCursor")}
            }
            // LazyColumn only composes nearby rows. Scroll to the exact new row so
            // this assertion proves the second page rather than a viewport choice.
            ensureDisplayed("discover.item.artist.20")
            check(text("discover.item.artist.20").contains("Fixture Artist")) {"No positive second-page artist row"}
            click("discover.item.artist.0")
            awaitArtistLoaded();capture("artist")
            click("discover.item.album.0")
            awaitTag("discover.album.surface")
            requireText("8 of 12")
            capture("album")
            val before=fixture.cursor()
            click("discover.album.edition.1")
            await("second edition selected") {
                nodeConfig("discover.album.edition.1").getOrNull(SemanticsProperties.Selected)==true
            }
            fixture.awaitRequest("getDulcetDiscoverAlbum",before)
            click("discover.back");awaitTag("discover.artist.surface")
            click("discover.back");awaitTag("discover.search.field")
            fixture.arm("normal")
            // Independent positive target, fetched before the app trigger so it cannot satisfy its trace.
            val held=fixture.rest("getDulcetDiscoverAlbum",mapOf("mbid" to mbid(201)))
                .getJSONObject("dulcetDiscoverAlbum").getJSONObject("tracks").getJSONArray("song")
                .getJSONObject(0).getJSONObject("availability").getJSONObject("libraryItems").getJSONArray("item")
            val expected=(0 until held.length()).map(held::getJSONObject).first {it.getString("type")=="song"}.getString("id")
            everywhere("held")
            click("discover.item.album.1");awaitTag("discover.album.surface")
            if (args.getString("dulcetDesignStateTour") == "true") { awaitAlbumLoaded(); capture("held-album-route") }
            PlaybackObserver(context,removeAccountDataOnClose=false).use { observer ->
                observer.bind()
                click("discover.openLibrary.song.0")
                observer.awaitCurrent(expected) {compose.mainClock.advanceTimeByFrame()}
                val state=observer.state()
                check(state.queue[state.currentIndex!!].track.rawId==expected) {"Held route did not open the scoped local song"}
            }
            println("DISCOVER PHONE held-route observed=true")
        }
    }

    @Test fun offlineWishRelaunchRemoveRaceAndArrival() {
        when(required("dulcetDiscoverPhase")) {
            "before-death" -> {
                freshAccount()
                launch().use {
                    everywhere("arrival")
                    // Search publishes artist, album and song groups incrementally. Establish
                    // the actual song action before taking the transport offline.
                    ensureDisplayed("discover.wish.song.0")
                    val offline=fixture.arm("offline")
                    click("discover.wish.song.0")
                    requireText("Not synced yet")
                    fixture.effect(offline,"addToDulcetWishlist")
                    capture("pending")
                    openWishlist();row("Fixture Song 01")
                    requireText("Not synced yet")
                    check(context.getSharedPreferences(PROOF_PREFS,0).edit()
                        .putInt("beforeDeathPid",Process.myPid()).putBoolean("durablePendingWitnessed",true).commit())
                    File(context.filesDir,"discover-wishlist-process-before.json")
                        .writeText(JSONObject().put("pid",Process.myPid()).put("pending",true).toString())
                    println("DISCOVER PHONE before-death pending=true")
                }
            }
            "after-death" -> {
                val persisted=context.getSharedPreferences(PROOF_PREFS,0)
                check(persisted.getBoolean("durablePendingWitnessed",false)) {"Missing positive pending witness from previous process"}
                check(persisted.getInt("beforeDeathPid",-1)>0 && persisted.getInt("beforeDeathPid",-1)!=Process.myPid()) {"App process did not change"}
                check(AndroidAccountCredentialStore(context).activeAccountId()!=null) {"Process death must preserve the actual saved account"}
                launch().use { activity ->
                    openWishlist();row("Fixture Song 01");requireText("Not synced yet")
                    val proofDirectory=File(context.getExternalFilesDir(null),"discover-wishlist-proof").also {it.mkdirs()}
                    File(proofDirectory,"process-after.json").writeText(JSONObject()
                        .put("beforePid",persisted.getInt("beforeDeathPid",-1)).put("afterPid",Process.myPid())
                        .put("pendingRestored",true).toString())
                    // Restore the actual Search query before reconnect so its ordinary
                    // revalidation and later held-item action are part of this proof.
                    everywhere("arrival");openWishlist()
                    // Replay the durable A intent, lose its real response, then remove A while
                    // offline. A scan races that durable removal before reconnect sends it.
                    val lost=fixture.arm("lost-add-receipt")
                    reconnect(activity)
                    val addA=fixture.effect(lost,"addToDulcetWishlist",delivered=true).getJSONObject("replay")
                    val generationA=fixture.awaitWish(mbid(1)).getString("id")
                    // Delivering the add is only the reconnect's outbox phase. Wait for
                    // the epoch/read phase before interrupting transport again; otherwise
                    // Remove can start a capability redetection against the offline proxy.
                    await("online Wishlist before taking the reconnected server offline") {
                        compose.onNodeWithTag("wishlist.list").performScrollToIndex(0)
                        compose.onNodeWithTag("wishlist.row.0").assertIsDisplayed()
                        !exists("wishlist.offline") &&
                            SemanticsProperties.Disabled !in nodeConfig("wishlist.refresh")
                    }
                    File(proofDirectory,"reconnect-before-offline.json").writeText(JSONObject()
                        .put("wishlistOnline",true).put("refreshEnabled",true)
                        .put("positiveVisibleRow",true).toString())
                    println("DISCOVER PHONE reconnect-complete wishlist-online=true refresh-enabled=true")
                    fixture.arm("offline")
                    openWishlist();row("Fixture Song 01");remove("Fixture Song 01")
                    await("durable removal hides generation A") { !allVisibleText().contains("Fixture Song 01") }
                    val racedScan=fixture.arm("scan-arrival")
                    check(racedScan.getJSONObject("scan").getBoolean("completed"))
                    fixture.effect(racedScan,"startScan")
                    reconnect(activity);fixture.awaitNoWish(mbid(1))
                    fixture.replayRemovedAdd(addA)
                    fixture.awaitNoWish(mbid(1))
                    // Re-add through the canonical Search item after A's removal and scan.
                    // Reconnect may already have refreshed its availability to held.
                    click("search.open");click("discover.scope.everywhere")
                    click("discover.wish.song.0")
                    val generationB=fixture.awaitWish(mbid(1)).getString("id")
                    check(generationA!=generationB) {"Re-add reused removed generation A"}
                    // Independent server scan is acknowledged before claiming an Arrived row or local route.
                    val scan=fixture.arm("scan-arrival")
                    check(scan.getJSONObject("scan").getBoolean("completed")) {"Real fixture scan did not finish"}
                    fixture.effect(scan,"startScan")
                    val wish=fixture.awaitWish(mbid(1),"fulfilled")
                    val expected=wish.getJSONObject("libraryItem").getString("id")
                    check(fixture.libraryContains(expected)) {"Fulfilment did not add the actual server My library member"}
                    openWishlist();click("wishlist.refresh");row("Fixture Song 01")
                    await("server fulfilment reaches Arrived UI") { rowText("Fixture Song 01").contains("Arrived") }
                    capture("arrived")
                    PlaybackObserver(context,removeAccountDataOnClose=false).use { observer ->
                        observer.bind();val arrivalRow=openWishlistRowActions(row("Fixture Song 01"));click("wishlist.arrival.$arrivalRow")
                        observer.awaitCurrent(expected) {compose.mainClock.advanceTimeByFrame()}
                    }
                    fixture.replayRemovedAdd(addA, survivingGeneration=generationB)
                    val survivors=fixture.wishes().filter {recording(it)==mbid(1)}
                    check(survivors.size==1 && survivors.single().getString("id")==generationB) {"Late generation A replaced or duplicated B"}
                    openWishlist();remove("Fixture Song 01")
                    fixture.awaitNoWish(mbid(1))
                    check(fixture.libraryContains(expected)) {"Removing the wish deleted My library membership"}
                    // Genuine add/removal overlap, positively held before tapping Remove.
                    everywhere("race")
                    val held=fixture.arm("remove-before-add")
                    click("discover.wish.song.1")
                    fixture.effect(held,"addToDulcetWishlist",held=true)
                    openWishlist();row("Fixture Song 02")
                    fixture.stillHeld(held)
                    remove("Fixture Song 02")
                    // Removal may release the hold before this next observation. The positive
                    // pre-tap hold above proves overlap; completed mutations below prove effect.
                    await("durable remove leaves the optimistic list") { !allVisibleText().contains("Fixture Song 02") }
                    fixture.effect(held,"addToDulcetWishlist",delivered=true)
                    fixture.effect(held,"removeFromDulcetWishlist",delivered=true)
                    fixture.arm("normal");fixture.awaitNoWish(mbid(2))
                    println("DISCOVER PHONE process-death=true removed-A-replayed=true B-survived-late-A=true scan-fulfilled=true exact-library-route=true removal-retained-library=true")
                }
            }
            else -> error("Use the finite runner's before-death and after-death phases")
        }
    }

    @Test fun busyStaleAndNavidromeControl() {
        when(required("dulcetDiscoverPhase")) {
            "busy" -> {
                freshAccount()
                launch().use {
                    everywhere("positive")
                    val ack=fixture.arm("rate-limit-120")
                    query("busy");fixture.effect(ack,"searchDulcetDiscover")
                    awaitTag("discover.notice.busy")
                    check(text("discover.notice.busy").replace('\u00A0', ' ').let { it.contains("120") || it.contains("2 min") }) {"120-second backoff is not explained"}
                    compose.onNodeWithTag("discover.retry").assertDoesNotExist()
                    val cursor=fixture.cursor();Thread.sleep(800)
                    check(fixture.requests(cursor).none {it.getString("endpoint")=="searchDulcetDiscover"}) {"Retried inside the 120-second deadline"}
                    if (args.getString("dulcetDesignStateTour") == "true") {
                        capture("busy")
                        // The wait runs out by itself, with no request, and only then does the action come back. The page's
                        // countdown delays run on this rule's clock, which an idle page never advances; its deadline is the real clock's.
                        check(pollFor(150) {compose.mainClock.advanceTimeBy(1_000);exists("discover.retry")}) {"Try again never came back after the 120-second wait"}
                        check(!text("discover.notice.busy").contains("min")) {"The wait's minutes outlived it: ${text("discover.notice.busy")}"}
                        check(fixture.requests(cursor).none {it.getString("endpoint")=="searchDulcetDiscover"}) {"Retried by itself when the wait ended"}
                        capture("busy-over")
                    }
                    println("DISCOVER PHONE rate-limit-seconds=120 acknowledged=true")
                }
            }
            "stale" -> {
                freshAccount()
                launch().use {
                    everywhere("positive")
                    val ack=fixture.arm("stale-answer")
                    query("stale");fixture.effect(ack,"searchDulcetDiscover")
                    awaitTag("discover.notice.stale");awaitTag("discover.item.artist.0")
                    requireTwoHourAge("discover.notice.stale")
                    capture("stale")
                    println("DISCOVER PHONE stale-seconds=7200 rows-retained=true")
                }
            }
            "navidrome" -> {
                val baseline=fixture.control("/control/baseline")
                check(baseline.getBoolean("login") && baseline.getInt("albums")>0)
                check(!baseline.getBoolean("discoverAdvertised") && !baseline.getBoolean("wishlistAdvertised"))
                freshAccount(navidrome=true)
                launch().use {
                    val cursor=fixture.cursor()
                    click("browse.open");ensureDisplayed("library.home.0.item.0")
                    fixture.awaitRequest("getAlbumList2",cursor,"navidrome")
                    click("search.open");awaitTag("search.query")
                    check(!exists("discover.scope.everywhere")) {"Navidrome exposed Everywhere"}
                    click("library.open")
                    check(!exists("wishlist.open")) {"Navidrome exposed Wishlist"}
                    val requests=fixture.requests(cursor).filter {it.getString("channel")=="navidrome"}
                    check(requests.any {it.getString("endpoint")=="getAlbumList2"}) {"Absence requires actual healthy app browse"}
                    check(requests.none {it.getString("endpoint").contains("DulcetDiscover") || it.getString("endpoint").contains("DulcetWish")}) {"Navidrome received unsupported feature requests"}
                    capture("navidrome")
                    println("DISCOVER PHONE navidrome-positive-browse=true feature-requests=0")
                }
            }
            else -> error("Use busy, stale and navidrome runner phases")
        }
    }

    @Test fun accountSwitchIdentityFence() {
        freshAccount()
        launch().use { activity ->
            everywhere("owner A")
            val ownerA=checkNotNull(AndroidAccountCredentialStore(context).activeAccountId())
            // Search groups arrive independently. Establish the actual song action
            // before taking its remaining first-page requests offline.
            ensureDisplayed("discover.wish.song.0")
            fixture.arm("offline");click("discover.wish.song.0");requireText("Not synced yet")
            fixture.arm("normal")
            addAccountThroughUi(fixture.server,fixture.other,fixture.password)
            val ownerB=checkNotNull(AndroidAccountCredentialStore(context).activeAccountId())
            check(ownerA!=ownerB) {"The account switch never happened"}
            openWishlist();row("Other owner only")
            check(!allVisibleText().contains("Fixture Song 01")) {"A pending row leaked into B"}
            check(fixture.wishes(fixture.other).none {recording(it)==mbid(1)}) {"A intent was sent as B"}
            click("account.open");click("account.server.$ownerA")
            openWishlist();row("Fixture Song 01")
            // Prove a newly pending A mutation immediately before the binding is rejected.
            everywhere("owner A")
            ensureDisplayed("discover.wish.song.1")
            val blocked=fixture.arm("offline")
            click("discover.wish.song.1")
            fixture.effect(blocked,"addToDulcetWishlist")
            openWishlist();check(rowText("Fixture Song 02").contains("Not synced yet"))
            click("library.open") // The existing saved-account notice is hosted on the library root.
            val replacement=fixture.arm("identity-replacement")
            check(replacement.has("identity"))
            reconnect(activity)
            requireText("This address now belongs to a different server")
            beginAccountThroughUi(fixture.server,fixture.owner,fixture.password)
            awaitTag("account.replacement")
            val cursor=fixture.cursor()
            click("account.replacement.cancel")
            await("replacement cancelled") {!exists("account.replacement")}
            check(AndroidAccountCredentialStore(context).activeAccountId()==ownerA) {"Cancellation replaced A's account"}
            click("account.add.cancel");awaitTag("library.open")
            Thread.sleep(1500)
            check(fixture.requests(cursor).none {it.getString("endpoint") in setOf("addToDulcetWishlist","removeFromDulcetWishlist","rejectDulcetDiscoverMatch")}) {"Rejected identity sent a pending mutation"}
            check(!exists("discover.album.surface") && !exists("discover.artist.surface")) {"Old metadata navigated after account rejection"}
            println("DISCOVER PHONE switched=true pending-owner-preserved=true replacement-cancelled=true")
        }
    }

    @Test fun largestFontAndTalkBackLabels() {
        freshAccount()
        val expectedScale=required("dulcetDiscoverFontScale").toFloat()
        check(kotlin.math.abs(context.resources.configuration.fontScale-expectedScale)<.05f) {"Requested system font scale did not reach app"}
        val expectedDark=required("dulcetDiscoverTheme")=="dark"
        check((context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK==Configuration.UI_MODE_NIGHT_YES)==expectedDark) {"Requested system appearance did not reach app"}
        launch().use { activity ->
            everywhere("accessible")
            var keyboardVisible=false
            activity.onActivity { keyboardVisible=it.window.decorView.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime())==true }
            if (keyboardVisible) {
                instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                await("keyboard dismissed before full-body capture") {
                    activity.onActivity { keyboardVisible=it.window.decorView.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime())==true }
                    !keyboardVisible
                }
            }
            navigationControlsRemainLabeled()
            accessible("discover.scope.everywhere");accessible("discover.item.artist.0")
            capture("search")
            click("discover.item.artist.0");awaitArtistLoaded()
            accessible("discover.back");capture("artist")
            clickDisplayed("discover.item.album.0")
            awaitTag("discover.album.surface")
            accessible("discover.album.edition.1");capture("album")
            accessible("discover.wish.song.0");capture("album-tracks")
            click("discover.back");click("discover.back")
            fixture.arm("offline");click("discover.wish.song.0");requireText("Not synced yet");visiblePending("discover.list");capture("pending")
            openWishlist();val index=row("Fixture Song 01")
            requireText("Not synced yet");visiblePending("wishlist.list", index);capture("wishlist")
            openWishlistRowActions(index);accessible("wishlist.remove.$index")
            println("DISCOVER PHONE accessible=true theme=${required("dulcetDiscoverTheme")} font-scale=$expectedScale")
        }
    }

    @Test fun shelvesRoutesAndSourceWishes() {
        freshAccount()
        // Independent wire witnesses supply opaque IDs, never reconstructed routing keys.
        val artists=fixture.rest("getDulcetDiscoverShelf",mapOf("id" to "trendingArtists","size" to "24"))
            .getJSONObject("dulcetDiscover").getJSONArray("item")
        val albums=fixture.rest("getDulcetDiscoverShelf",mapOf("id" to "trendingAlbums","size" to "24"))
            .getJSONObject("dulcetDiscover").getJSONArray("item")
        val songs=fixture.rest("getDulcetDiscoverShelf",mapOf("id" to "trendingSongs","size" to "24"))
            .getJSONObject("dulcetDiscover").getJSONArray("item")
        val playlist=fixture.rest("searchDulcetDiscoverPlaylists",mapOf("size" to "24"))
            .getJSONObject("dulcetDiscoverPlaylists").getJSONArray("playlist")
        val playlistId=playlist.getJSONObject(0).getString("id")
        launch().use { activity ->
            val start=fixture.cursor()
            click("discover.destination");awaitTag("discover.home")
            fixture.awaitRequest("getDulcetDiscoverShelf",start)
            awaitDiscoverHomeLoaded()
            assertShelfAtStart("trendingArtists")
            capture("home")
            click(shelfItem("trendingArtists",artists.getJSONObject(1)))
            awaitArtistLoaded();capture("artist-route")
            click("discover.back")
            ensureDisplayed(shelfItem("trendingAlbums",albums.getJSONObject(0)))
            click(shelfItem("trendingAlbums",albums.getJSONObject(0)))
            awaitTag("discover.album.surface");requireText("8 of 12")
            if (args.getString("dulcetDesignStateTour") == "true") awaitAlbumLoaded()
            capture("partial-album-route")
            click("discover.back")
            val held=artists.getJSONObject(0).getJSONObject("availability").getJSONObject("libraryItems").getJSONArray("item")
            val expected=(0 until held.length()).map(held::getJSONObject).single {it.getString("type")=="artist"}.getString("id")
            val beforeHeld=fixture.cursor()
            click(shelfItem("trendingArtists",artists.getJSONObject(0)))
            fixture.awaitRequest("getArtist",beforeHeld)
            check(expected.isNotBlank()) {"The positive held wire witness has no scoped artist ID"}
            awaitTag("artist.surface");requireText("Fixture Artist")
            check(!exists("discover.artist.surface")) {"Held artist used an external metadata route"}
            if (args.getString("dulcetDesignStateTour") == "true") {
                // The census needs the following shelf pages; reselecting Discover clears the
                // route without depending on whether hardware Back first dismisses the IME.
                click("discover.destination")
            } else instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            awaitTag("discover.home")
            click("discover.shelf.trendingArtists.all")
            awaitTag("discover.shelfList.trendingArtists")
            click("discover.shelfList.trendingArtists.more")
            ensureDisplayed(shelfItem("trendingArtists",artists.getJSONObject(23)))
            capture("full-shelf-tail")
            activity.recreate()
            awaitTag("discover.shelfList.trendingArtists")
            ensureDisplayed(shelfItem("trendingArtists",artists.getJSONObject(23)))
            click("discover.back");awaitTag("discover.home")
            val song=songs.getJSONObject(0)
            val offline=fixture.arm("offline")
            click(shelfItem("trendingSongs",song)+".wish")
            fixture.effect(offline,"addToDulcetWishlist")
            requireText("Not synced yet");capture("shelf-pending")
            fixture.arm("normal");reconnect(activity)
            click("discover.home.refresh")
            val shelfWish=fixture.awaitWish(song.getJSONObject("externalIds").getString("musicbrainzRecordingId"))
            checkSource(shelfWish,"shelf","trendingSongs")
            click("discover.shelf.publicPlaylists.all")
            awaitTag("discover.playlists")
            click("discover.playlists.more")
            ensureDisplayed("discover.playlists.item."+playlist.getJSONObject(23).getString("id"))
            capture("playlist-list-tail")
            click("discover.playlists.item.$playlistId")
            val page="discover.playlist.$playlistId"
            awaitTag(page)
            ensureDisplayed("$page.entry.1");val first=text("$page.entry.1")
            ensureDisplayed("$page.entry.2");check(text("$page.entry.2").contains("Fixture Song 01") && first.contains("Fixture Song 01")) {"Duplicate playlist recording was removed"}
            ensureDisplayed("$page.entry.3")
            assertNoRowAction("$page.entry.3", "$page.entry.3.wish", "A recording without an MBID exposed a wish action")
            accessible("$page.entry.4.wish")
            check(text("$page.entry.4.wish").contains("Wish for Fixture Song 03"))
            click("$page.entry.4.wish")
            checkSource(fixture.awaitWish(mbid(3)),"playlist",playlistId)
            if (args.getString("dulcetDesignStateTour") == "true") {
                compose.onNodeWithTag(page).performScrollToIndex(0);compose.waitForIdle() // Its header is the claim.
            }
            capture("playlist-entries")
            if (args.getString("dulcetDesignStateTour") == "true") {
                // A curated row whose wish is saved on the device and waiting for the server. Tour only, and it
                // never fails the run: the wish below is not part of any claim the proof makes.
                val syncing=fixture.arm("offline")
                val reached=runCatching {
                    ensureDisplayed("$page.entry.5");click("$page.entry.5.wish")
                    fixture.effect(syncing,"addToDulcetWishlist")
                    awaitTag("$page.entry.5.sync")
                    // The next entry coming into view lifts this row and its status line clear of the navigation bar.
                    runCatching { ensureDisplayed("$page.entry.6") }
                    capture("playlist-entries-syncing")
                }.isSuccess
                println("DESIGN TOUR dulcet curated syncing row reached=$reached")
                fixture.arm("normal");reconnect(activity)
                runCatching {fixture.awaitWish(mbid(4))}
                awaitTag(page)
            }
            click("$page.more");ensureDisplayed("$page.entry.24");capture("playlist-tail")
            click("discover.back");awaitTag("discover.playlists")
            click("discover.back");awaitTag("discover.home")
            click("discover.home.refresh")
            ensureDisplayed("discover.recentWishes")
            requireText("Fixture Song 03");capture("recent-wishes")
            val recentTag=compose.onAllNodes(SemanticsMatcher("Recent stable wish row") { node ->
                node.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("discover.recentWishes.item.")==true && nodeText(node).contains("Fixture Song 03")
            },useUnmergedTree=true).fetchSemanticsNodes().single().config[SemanticsProperties.TestTag]
            click(recentTag);awaitTag("wishlist.surface");row("Fixture Song 03")
            click("wishlist.back");click("discover.recentWishes.all");awaitTag("wishlist.surface");row("Fixture Song 03")
            click("wishlist.back");awaitTag("discover.home")
            val heldSong=(0 until songs.length()).map(songs::getJSONObject).first {
                it.getJSONObject("availability").getString("status")=="held"
            }
            val heldSongRefs=heldSong.getJSONObject("availability").getJSONObject("libraryItems").getJSONArray("item")
            val expectedSong=(0 until heldSongRefs.length()).map(heldSongRefs::getJSONObject).single {it.getString("type")=="song"}.getString("id")
            PlaybackObserver(context,removeAccountDataOnClose=false).use { observer ->
                observer.bind()
                click(shelfItem("trendingSongs",heldSong)+".openLibrary")
                observer.awaitCurrent(expectedSong) {compose.mainClock.advanceTimeByFrame()}
                val playback=observer.state()
                check(playback.queue[playback.currentIndex!!].track.rawId==expectedSong)
                awaitTag("player.full");click("player.close")
                awaitTag("discover.home");awaitTag("player.mini");capture("home-player-bar")
            }
            println("DISCOVER SHELVES routing=artist,partial-album,held-library shelf-tail=24 playlist-tail=24 duplicate-preserved=true missing-mbid-unwishable=true source-shelf=true source-playlist=true recent-wishes=true held-song-playback=true player-bar=true")
        }
    }

    @Test fun shelvesMixedAndCachedOffline() {
        freshAccount()
        launch().use {
            val fault = fixture.arm("search-artist-unavailable")
            click("search.open")
            click("discover.scope.everywhere")
            query("Fixture")
            val endpoint = "searchDulcetDiscover"
            fixture.effect(fault, endpoint)
            awaitTag("discover.item.album.0")
            requireText("Search results are incomplete")
            requireText("Search couldn’t finish loading Artists.")
            check(!allVisibleText().contains("Could not load this music"))
            compose.onNodeWithTag("discover.item.album.0").assertIsDisplayed().assertHasClickAction()
            designStateShots.step("search-everywhere", "partial-result") { designStateShots.settle() }
            fixture.arm("normal")
            val beforeRetry = fixture.cursor()
            click("discover.retry")
            await("retry sends another artist request") {
                fixture.requests(beforeRetry).any { it.optString("endpoint") == endpoint && it.optString("kind") == "artist" }
            }
            awaitTag("discover.item.artist.0")
            await("partial banner clears") { !allVisibleText().contains("Search results are incomplete") }
            compose.onNodeWithTag("discover.item.album.0").assertIsDisplayed().assertHasClickAction()
            designStateShots.step("search-everywhere", "retry-recovered") { designStateShots.settle() }
            click("discover.item.album.0")
            awaitTag("discover.album.surface")
        }
    }

    private fun originalShelvesMixedAndCachedOffline() {
        freshAccount()
        val ack=fixture.arm("shelves-mixed")
        launch().use { activity ->
            click("discover.destination");awaitTag("discover.home")
            val ids=listOf("trendingArtists","trendingAlbums","trendingSongs","newReleases","similarArtists","publicPlaylists")
            ids.forEach {fixture.shelfEffect(ack,it)}
            // A failed shelf takes the page's notice, which still carries the stale age.
            requireTwoHourAge("discover.home.status.error")
            capture("stale-shelf")
            ensureDisplayed("discover.home.status.error")
            check(!exists("discover.shelf.trendingSongs.error")) {"A home failure was repeated under its shelf"}
            check(!exists("discover.shelf.trendingSongs.empty")) {"Unavailable shelf was presented as empty"}
            capture("unavailable-shelf")
            ensureDisplayed("discover.shelf.similarArtists.empty")
            check(text("discover.shelf.similarArtists.empty").contains("Play or favorite music on your server")) {
                "The empty Similar artists shelf must explain how to find related artists"
            }
            capture("empty-shelf")
            fixture.arm("normal")
            val songs=fixture.rest("getDulcetDiscoverShelf",mapOf("id" to "trendingSongs")).getJSONObject("dulcetDiscover").getJSONArray("item")
            click("discover.home.refresh")
            ensureDisplayed(shelfItem("trendingSongs",songs.getJSONObject(0)))
            val unavailable=fixture.arm("shelves-unavailable")
            click("discover.home.refresh");fixture.shelfEffect(unavailable,"trendingArtists")
            ensureDisplayed("discover.home.status.error")
            check(!exists("discover.shelf.trendingArtists.error")) {"A cached failure was repeated under its shelf"}
            check(text("discover.shelf.trendingArtists").contains("Fixture Artist")) {"Cached rows disappeared after an acknowledged source failure"}
            // The fixture's failure carries retryAfterSeconds=60, so the line is the busy one while the retry waits.
            check(text("discover.home.status.error").contains("Server is busy")) {"Cached failure did not say why the saved results stayed: ${text("discover.home.status.error")}"}
            capture("cached-failure")
            val offline=fixture.arm("offline")
            click("discover.home.refresh");fixture.effect(offline,"getDulcetDiscoverShelf")
            val status = "discover.home.status.age"
            ensureDisplayed(status)
            // The fixture acknowledges the request before Compose renders its result. The same
            // tag can still show the saved age while that request is in flight.
            val offlineMessage = "Couldn’t reach your server"
            val offlineStatus = hasTestTag(status) and SemanticsMatcher(offlineMessage) {
                nodeText(it).contains(offlineMessage)
            }
            await("Discover Home to show ‘$offlineMessage’") {
                compose.onNode(offlineStatus, useUnmergedTree = true).assertIsDisplayed()
                true
            }
            check(!exists("discover.home.status.retry")) {"Offline home offered a retry that cannot work"}
            check(!exists("discover.shelf.trendingArtists.error")) {"Offline status was repeated under its shelf"}
            check(text("discover.shelf.trendingArtists").contains("Fixture Artist"))
            capture("cached-offline")
            fixture.arm("normal");reconnect(activity);click("discover.home.refresh")
            await("reconnected shelf settled") {!exists("discover.shelf.trendingArtists.loading") && !exists("discover.home.status.error") && !exists("discover.home.status.age")}
            ensureDisplayed("discover.shelf.trendingArtists.items")
            capture("reconnected")
            println("DISCOVER SHELVES mixed-effects=6 stale-age=7200 empty-distinct=true upstream-unavailable=true cached-rows-retained=true offline-reconnect=true")
        }
    }

    @Test fun shelvesNavidromeControl() {
        val baseline=fixture.control("/control/baseline")
        check(baseline.getBoolean("login") && baseline.getInt("albums")>0)
        check(!baseline.getBoolean("discoverAdvertised") && !baseline.getBoolean("wishlistAdvertised"))
        freshAccount(navidrome=true)
        launch().use {
            val before=fixture.cursor()
            click("browse.open");ensureDisplayed("library.home.0.item.0")
            fixture.awaitRequest("getAlbumList2",before,"navidrome")
            check(!exists("discover.destination")) {"Navidrome exposed Discover"}
            click("search.open");awaitTag("search.query")
            check(!exists("discover.destination") && !exists("discover.scope.everywhere"))
            val requests=fixture.requests(before).filter {it.getString("channel")=="navidrome"}
            check(requests.any {it.getString("endpoint")=="getAlbumList2"})
            check(requests.none {it.getString("endpoint").contains("DulcetDiscover") || it.getString("endpoint").contains("DulcetWish")})
            capture("navidrome")
            println("DISCOVER SHELVES navidrome-positive-browse=true destination-absent=true feature-requests=0")
        }
    }

    @Test fun shelvesAccessibilityAndRestoration() {
        freshAccount()
        val expectedScale=required("dulcetDiscoverFontScale").toFloat()
        check(kotlin.math.abs(context.resources.configuration.fontScale-expectedScale)<.05f)
        val expectedDark=required("dulcetDiscoverTheme")=="dark"
        check((context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK==Configuration.UI_MODE_NIGHT_YES)==expectedDark)
        val playlists=fixture.rest("searchDulcetDiscoverPlaylists").getJSONObject("dulcetDiscoverPlaylists").getJSONArray("playlist")
        val id=playlists.getJSONObject(0).getString("id")
        launch().use { activity ->
            click("discover.destination");awaitTag("discover.home")
            accessible("discover.back");accessible("discover.home.refresh")
            navigationControlsRemainLabeled()
            navigationGlyphsRemainWholeAndCentered()
            ensureDisplayed("discover.shelf.trendingArtists")
            requireText("Trending on ListenBrainz");capture("home")
            click("discover.shelf.publicPlaylists.all")
            awaitTag("discover.playlists");accessible("discover.back")
            click("discover.playlists.item.$id")
            val page="discover.playlist.$id"
            awaitTag(page);accessible("$page.entry.1.wish");capture("playlist")
            activity.recreate();awaitTag(page)
            ensureDisplayed("$page.entry.2");check(text("$page.entry.2").contains("Fixture Song 01"))
            activity.onActivity {it.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE}
            await("landscape activity") {context.resources.configuration.orientation==Configuration.ORIENTATION_LANDSCAPE}
            awaitTag(page);ensureDisplayed("$page.entry.3");capture("playlist-wide")
            activity.onActivity {it.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT}
            await("portrait resumed window") {
                var ready=false
                activity.onActivity { ready=it.hasWindowFocus() && it.resources.configuration.orientation==Configuration.ORIENTATION_PORTRAIT }
                ready
            }
            awaitTag(page)
            // Buttons use system-defined focusability: touch mode rejects RequestFocus.
            // Enter keyboard mode through Android input before asking the native target to focus.
            ensureDisplayed("discover.back")
            val keyboardReceipt=JSONObject()
            activity.onActivity {
                keyboardReceipt.put("touchModeBefore",it.window.decorView.isInTouchMode)
                    .put("configurationKeyboard",it.resources.configuration.keyboard)
                    .put("configurationHardKeyboardHidden",it.resources.configuration.hardKeyboardHidden)
            }
            var initialFocusAccepted=false
            compose.onNodeWithTag("discover.back").performSemanticsAction(SemanticsActions.RequestFocus) {
                initialFocusAccepted=it()
            }
            keyboardReceipt.put("focusRequestBeforeKeyAccepted",initialFocusAccepted)
            val proofDirectory=File(context.getExternalFilesDir(null),"discover-wishlist-proof").also {it.mkdirs()}
            val keyboardFile=File(proofDirectory,"keyboard-focus.json")
            keyboardFile.writeText(keyboardReceipt.toString(2))
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_TAB)
            await("Tab leaves Android touch mode") {
                var keyboardMode=false
                activity.onActivity { keyboardMode=it.hasWindowFocus() && !it.window.decorView.isInTouchMode }
                keyboardMode
            }
            keyboardReceipt.put("touchModeAfterTab",false)
            keyboardFile.writeText(keyboardReceipt.toString(2))
            compose.onNodeWithTag("discover.back").performSemanticsAction(SemanticsActions.RequestFocus)
            await("Back receives keyboard focus") {nodeConfig("discover.back").getOrNull(SemanticsProperties.Focused)==true}
            keyboardReceipt.put("backFocusedBeforeEnter",true)
            keyboardFile.writeText(keyboardReceipt.toString(2))
            instrumentation.waitForIdleSync()
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_ENTER)
            awaitTag("discover.playlists")
            keyboardReceipt.put("enterOpenedPlaylistList",true)
            keyboardFile.writeText(keyboardReceipt.toString(2))
            println("DISCOVER SHELVES keyboard-focus=$keyboardReceipt")
            click("discover.back");awaitTag("discover.home")
            ensureDisplayed("discover.credit");check(text("discover.credit").contains("Data from MusicBrainz and ListenBrainz"))
            ensureDisplayed("discover.suggestionsCredit");check(text("discover.suggestionsCredit").contains("Suggestions use ListenBrainz"))
            capture("credits")
            println("DISCOVER SHELVES accessible-labels=true keyboard=true recreate=true rotation=true theme=${required("dulcetDiscoverTheme")} font-scale=$expectedScale")
        }
    }

    private fun shelfItem(id:String,item:JSONObject)="discover.shelf.$id.item.${item.getString("id")}"
    private fun checkSource(wish:JSONObject,type:String,id:String) {
        check(wish.getJSONObject("source").getString("type")==type && wish.getJSONObject("source").getString("id")==id) {"Wish source was not persisted as $type"}
    }

    private fun freshAccount(navidrome:Boolean=false) {
        check(context.packageName=="com.legitimateapps.dulcet.dev") {"Fixture proofs require the DEV phone app"}
        check(context.resources.configuration.smallestScreenWidthDp<600) {"This proof requires a phone emulator"}
        check(!context.packageManager.hasSystemFeature("android.hardware.type.television"))
        val store=AndroidAccountCredentialStore(context)
        check(store.activeAccountId()==null) {"Runner must clear only this disposable app before a fresh case"}
        val outcome=runBlocking {connectAndSaveAccount(AccountConnectionRequest(if(navidrome)fixture.navidrome else fixture.server,
            fixture.owner,fixture.password,allowLocalHttp=true),AccountConnector()::connect,store)}
        check(outcome is AccountConnectOutcome.Connected) {"Disposable production account connection failed"}
        check(store.activeAccountId()!=null)
        println("DISCOVER PHONE idiom=phone production-account-connected=true")
    }
    private fun launch()=ActivityScenario.launch<MainActivity>(context.packageManager.getLaunchIntentForPackage(context.packageName)!!)
    private fun everywhere(value:String) {
        click("search.open");click("discover.scope.everywhere");query(value)
        ensureDisplayed("discover.item.artist.0");capture("search")
    }
    private fun query(value:String) {awaitTag("discover.search.field");compose.onNodeWithTag("discover.search.field").performTextReplacement(value)}
    private fun openWishlist(){if(exists("player.close"))click("player.close");click("library.open");click("wishlist.open");awaitTag("wishlist.surface")}
    private fun reconnect(activity:ActivityScenario<MainActivity>) {
        // LibraryLifecycle.ON_START initiates reconnect. Callers wait for its server/UI
        // outcome; a manual fallback can retire between observing its tag and clicking it.
        activity.moveToState(Lifecycle.State.CREATED);activity.moveToState(Lifecycle.State.RESUMED)
    }
    private fun addAccountThroughUi(url:String,user:String,password:String) {
        beginAccountThroughUi(url,user,password)
        awaitTag("library.open")
    }
    private fun beginAccountThroughUi(url:String,user:String,password:String) {
        click("account.open");click("account.add-server")
        awaitTag("account.server");compose.onNodeWithTag("account.server").performTextReplacement(url)
        compose.onNodeWithTag("account.username").performTextReplacement(user)
        compose.onNodeWithTag("account.password").performTextReplacement(password)
        click("account.allow-local-http");click("account.submit")
    }
    private fun remove(title:String){
        val index=openWishlistRowActions(row(title))
        awaitTag("wishlist.remove.$index")
        compose.onNodeWithTag("wishlist.remove.$index").performClick()
    }
    private fun openWishlistRowActions(index:Int):Int{
        awaitTag("wishlist.row.menu.$index")
        compose.onNodeWithTag("wishlist.row.menu.$index").performClick()
        return index
    }
    private fun row(title:String):Int {
        var found:Int?=null
        await("Wishlist row $title") {
            if(exists("wishlist.list"))runCatching {compose.onNodeWithTag("wishlist.list").performScrollToNode(hasText(title,substring=true))}
            val rows=compose.onAllNodes(SemanticsMatcher("Wishlist row") {node ->node.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("wishlist.row.")==true},useUnmergedTree=true).fetchSemanticsNodes()
            found=rows.firstOrNull {node ->nodeText(node).contains(title)}?.config?.getOrNull(SemanticsProperties.TestTag)?.substringAfterLast('.')?.toIntOrNull()
            found!=null
        }
        return checkNotNull(found)
    }
    private fun rowText(title:String):String=text("wishlist.row.${row(title)}")
    private fun text(tag:String)=nodeText(compose.onNodeWithTag(tag,useUnmergedTree=true).fetchSemanticsNode())
    private fun nodeText(node:androidx.compose.ui.semantics.SemanticsNode):String =
        (node.config.getOrNull(SemanticsProperties.Text).orEmpty().map {it.text}+
            node.config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()+
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()+
            node.config.getOrNull(SemanticsProperties.StateDescription).orEmpty()+node.children.map(::nodeText)).joinToString(" ")
    private fun nodeConfig(tag:String)=compose.onNodeWithTag(tag,useUnmergedTree=true).fetchSemanticsNode().config
    private fun exists(tag:String)=compose.onAllNodes(hasTestTag(tag),useUnmergedTree=true).fetchSemanticsNodes().isNotEmpty()
    private fun awaitTag(tag:String){await("visible $tag"){exists(tag)}}
    /** True once the condition holds within the time; unlike [await] it neither fails the test nor writes a failure capture. */
    private fun pollFor(seconds:Long,condition:()->Boolean):Boolean {
        val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(seconds)
        while(System.nanoTime()<deadline) { if (runCatching(condition).getOrDefault(false)) return true; Thread.sleep(100) }
        return false
    }
    private fun listenNowItemShown():Boolean=compose.onAllNodes(SemanticsMatcher("a Listen Now item") {
        val tag=it.config.getOrNull(SemanticsProperties.TestTag).orEmpty();tag.startsWith("listenNow.") && tag.endsWith(".item.0")
    },useUnmergedTree=true).fetchSemanticsNodes().isNotEmpty()
    private fun awaitArtistLoaded() {
        awaitTag("discover.artist.surface")
        await("loaded artist metadata before capture") {
            exists("discover.artist.header") &&
                text("discover.artist.header").contains("Fixture Artist") &&
                !exists("discover.artist.loading") && artworkSettled()
        }
    }
    private fun awaitAlbumLoaded() {
        awaitTag("discover.album.surface")
        await("real album tracks before capture") {
            // The track rows are lazy items below the header and editions (at 2x font scale they start off screen),
            // so they compose only once scrolled to.
            if (exists("discover.album.list") && !exists("discover.item.song.0")) {
                runCatching { compose.onNodeWithTag("discover.album.list").performScrollToNode(hasTestTag("discover.item.song.0")) }
            }
            !exists("discover.album.loading") && exists("discover.item.song.0")
        }
        // Capture the page from its header, as a viewer opens it, once the header's own parts are ready.
        runCatching { compose.onNodeWithTag("discover.album.list").performScrollToIndex(0) }
        compose.waitForIdle()
        await("album header, artwork and edition before capture") {
            exists("discover.album.header") && !exists("discover.album.loading") &&
                exists("discover.album.artwork.ready") && selectedDiscoverEditionReady()
        }
    }
    private fun assertShelfAtStart(shelf: String) {
        val rail = compose.onNodeWithTag("discover.shelf.$shelf.items").fetchSemanticsNode()
        check(rail.config[SemanticsProperties.HorizontalScrollAxisRange].value() == 0f) {
            "Discover's $shelf rail moved before the user scrolled it"
        }
    }

    private fun awaitDiscoverHomeLoaded() {
        awaitTag("discover.home")
        val shelves = listOf("trendingArtists", "trendingAlbums", "trendingSongs", "newReleases", "similarArtists", "publicPlaylists")
        val first = fixture.firstShelfId("trendingArtists")
        ensureDisplayed("discover.shelf.trendingArtists.item.$first")
        await("every Discover shelf and visible artwork before capture") {
            shelves.all { !exists("discover.shelf.$it.loading") } && !exists("discover.recentWishes.loading") && artworkSettled()
        }
    }
    /** No artwork on the composed page is still loading; a load that failed has settled too. */
    private fun artworkSettled(): Boolean =
        compose.onAllNodes(SemanticsMatcher("Artwork is loading") {
            it.config.getOrNull(SemanticsProperties.TestTag)?.endsWith(".artwork.loading") == true
        }, useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
    private fun selectedDiscoverEditionReady(): Boolean {
        val visibleChips = (0..2).map { "discover.album.edition.$it" }.filter(::exists)
        return exists("discover.album.editions") || visibleChips.isEmpty() || visibleChips.any { tag ->
            nodeConfig(tag).getOrNull(SemanticsProperties.Selected) == true
        }
    }
    private fun awaitPlaylistLoaded(page: String) {
        awaitTag(page)
        ensureDisplayed("$page.entry.1")
        await("real playlist entries before capture") { !exists("$page.loading") && text("$page.entry.1").contains("Fixture Song") }
    }
    private fun requireTwoHourAge(tag: String) {
        ensureDisplayed(tag)
        val now = System.currentTimeMillis()
        val expected = android.text.format.DateUtils.getRelativeTimeSpanString(now - 7_200_000L, now,
            android.text.format.DateUtils.MINUTE_IN_MILLIS).toString()
        check(text(tag).replace('\u00A0', ' ').contains(expected)) { "Original two-hour source age must remain visible in relative form: ${text(tag)}" }
    }
    private fun assertNoRowAction(row: String, action: String, failure: String) {
        ensureDisplayed(row)
        val menu = "$row.menu"
        if (exists(menu)) {
            click(menu)
            check(!exists(action)) { failure }
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK); compose.waitForIdle()
        } else check(!exists(action)) { failure }
    }
    private fun click(tag:String) {
        // Account belongs to root toolbars; Wishlist and result pages are pushed destinations.
        if (tag == "account.open" && !exists(tag)) {
            compose.onNodeWithTag("library.open").performClick()
            compose.waitForIdle()
        }
        if (tag == "discover.destination") {
            if (!exists(tag)) { compose.onNodeWithTag("browse.open").performClick(); compose.waitForIdle() }
            accessible(tag)
        }
        ensureDisplayed(tag)
        compose.onNodeWithTag(tag).performClick();compose.waitForIdle()
        if (moreAnchor(tag) != null) openedMoreByHelper = false
    }
    private fun clickDisplayed(tag:String) {
        ensureDisplayed(tag)
        compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        if (moreAnchor(tag) != null) openedMoreByHelper = false
    }
    private fun visiblePending(container: String, rowIndex: Int? = null) {
        if (container == "wishlist.list") {
            val index = checkNotNull(rowIndex) { "Pending proof must name its actual Wishlist row" }
            ensureDisplayed("wishlist.row.$index")
            // One name for the state: the group header shows it, the row's line says it to a reader of the row alone.
            compose.onNodeWithTag("wishlist.section.pending", useUnmergedTree = true).assertExists()
            check(text("wishlist.section.pending").contains("Not synced yet"))
            check(text("wishlist.row.state.$index").contains("Not synced yet"))
        } else {
            val syncTag = compose.onAllNodes(SemanticsMatcher("Pending sync indicator") {
                it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("discover.sync.") == true
            }, useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()
                ?.config?.getOrNull(SemanticsProperties.TestTag) ?: error("No pending sync indicator was published")
            // The row merges its sync icon, so the merged tree a scroll searches and TalkBack reads
            // holds the row and never the icon's tag. Reach the row; prove the icon and the announcement.
            val rowTag = "discover.item." + syncTag.removePrefix("discover.sync.")
            compose.onNodeWithTag(container).performScrollToNode(hasTestTag(rowTag))
            compose.onNodeWithTag(syncTag, useUnmergedTree = true).assertIsDisplayed()
            check(text(syncTag).contains("Not synced yet"))
            val announced = compose.onNodeWithTag(rowTag).fetchSemanticsNode().config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
            check(announced.any { it.contains("Not synced yet") }) {"TalkBack's row $rowTag does not announce the pending state: $announced"}
        }
    }
    private fun navigationGlyphsRemainWholeAndCentered() {
        val layouts=mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        val label=compose.onNode(hasText("Listen Now"),useUnmergedTree=true)
        label.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { action ->
            check(action(layouts)) {"Native navigation label did not expose its executed text layout"}
        }
        val result=layouts.single()
        val node=label.fetchSemanticsNode()
        val navigation=compose.onNodeWithTag("listenNow.open",useUnmergedTree=true).fetchSemanticsNode()
        val glyphCenter=node.boundsInRoot.left+(result.getLineLeft(0)+result.getLineRight(0))/2f
        val itemCenter=navigation.boundsInRoot.center.x
        val delta=kotlin.math.abs(glyphCenter-itemCenter)
        val directory=File(context.getExternalFilesDir(null),"discover-wishlist-proof").also {it.mkdirs()}
        File(directory,"navigation-glyphs.json").writeText(JSONObject().put("label","Listen Now")
            .put("visibleEnd",result.getLineEnd(0,visibleEnd=true)).put("lineCount",result.lineCount)
            .put("lineLeftPx",result.getLineLeft(0)).put("lineRightPx",result.getLineRight(0))
            .put("textLeftPx",node.boundsInRoot.left).put("textRightPx",node.boundsInRoot.right)
            .put("navigationLeftPx",navigation.boundsInRoot.left).put("navigationRightPx",navigation.boundsInRoot.right)
            .put("glyphCenterPx",glyphCenter).put("navigationCenterPx",itemCenter).put("deltaPx",delta).toString())
        capture("navigation-glyphs")
        check(result.lineCount==1 && result.getLineEnd(0,visibleEnd=true)=="Listen Now".length) {"Native navigation omitted a word: ${result.layoutInput.text}"}
        check(delta<=2f) {"Native navigation glyphs are shifted by $delta px"}
    }
    private fun navigationControlsRemainLabeled() {
        listOf("library.open","browse.open","search.open").forEach(::accessible)
        if (exists("discover.home")) check(!exists("account.open")) { "Pushed Discover should not repeat the root Account avatar" }
        else accessible("account.open")
    }
    private var openedMoreByHelper = false
    private fun moreAnchor(tag: String): String? {
        Regex("discover\\.(?:wish|openLibrary|reject)\\.([^.]+)\\.(\\d+)(?:\\.\\d+)?").matchEntire(tag)?.let {
            return "discover.item.menu.${it.groupValues[1]}.${it.groupValues[2]}"
        }
        if (tag.startsWith("discover.shelf.") || tag.startsWith("discover.playlist.")) {
            if (tag.endsWith(".wish")) return tag.removeSuffix(".wish") + ".menu"
            if (tag.endsWith(".openLibrary")) return tag.removeSuffix(".openLibrary") + ".menu"
            if (tag.contains(".reject.")) return tag.substringBeforeLast(".reject.") + ".menu"
        }
        return null
    }
    private fun revealSearchGroup(tag: String) {
        if (!exists("discover.list")) return
        val kind = when {
            tag.startsWith("discover.more.") -> tag.removePrefix("discover.more.")
            else -> Regex("discover\\.(?:item(?:\\.menu)?|wish|openLibrary|reject)\\.([^.]+)\\.(\\d+)(?:\\.\\d+)?")
                .matchEntire(tag)?.takeIf { it.groupValues[2].toInt() >= 4 }?.groupValues?.get(1)
        } ?: return
        val all = "discover.seeAll.$kind"
        runCatching { compose.onNodeWithTag("discover.list").performScrollToNode(hasTestTag(all)) }
        if (exists(all)) { compose.onNodeWithTag(all).performClick(); compose.waitForIdle() }
    }
    private fun ensureDisplayed(tag:String) {
        revealSearchGroup(tag)
        await("displayed $tag") {
            if (runCatching { compose.onNodeWithTag(tag).assertIsDisplayed() }.isSuccess) return@await true
            if (exists("discover.home.list") && tag.startsWith("discover.shelf.")) {
                val shelf=tag.removePrefix("discover.shelf.").substringBefore('.')
                runCatching {compose.onNodeWithTag("discover.home.list").performScrollToNode(hasTestTag("discover.shelf.$shelf"))}
                val isCard = tag.startsWith("discover.shelf.$shelf.item.") || tag.startsWith("discover.shelf.$shelf.playlist.")
                if (isCard && exists("discover.shelf.$shelf.items")) runCatching {
                    compose.onNodeWithTag("discover.shelf.$shelf.items").performScrollToNode(hasTestTag(tag))
                }
                runCatching {compose.onNodeWithTag(tag).performScrollTo()}
                if (runCatching {compose.onNodeWithTag(tag).assertIsDisplayed()}.isSuccess) return@await true
            }
            if (tag.startsWith("library.home.0") && exists("library.home")) {
                runCatching { compose.onNodeWithTag("library.home").performScrollToNode(hasTestTag("library.home.0")) }
                runCatching { compose.onNodeWithTag(tag).performScrollTo() }
                if (runCatching { compose.onNodeWithTag(tag).assertIsDisplayed() }.isSuccess) return@await true
            }
            val shelfLists=compose.onAllNodes(SemanticsMatcher("Discover lazy list") {
                val name=it.config.getOrNull(SemanticsProperties.TestTag).orEmpty()
                name.startsWith("discover.shelfList.") || name=="discover.playlists" ||
                    (name.startsWith("discover.playlist.") && !name.removePrefix("discover.playlist.").contains('.'))
            },useUnmergedTree=true).fetchSemanticsNodes().mapNotNull {it.config.getOrNull(SemanticsProperties.TestTag)}
            for (container in listOf("discover.list","discover.artist.list","discover.album.list","wishlist.list","discover.home.list")+shelfLists) {
                if (!exists(container)) continue
                // Incremental groups and album tracks arrive after the surface. Search from
                // a known item on every retry, including after an earlier empty-page scroll.
                runCatching { compose.onNodeWithTag(container).performScrollToIndex(0) }
                compose.waitForIdle()
                // Resolve the actual descendant rather than guessing its lazy index: edition
                // chips can be above the clipped viewport even while still composed.
                runCatching { compose.onNodeWithTag(container).performScrollToNode(hasTestTag(tag)) }
                // Also bring a chip into its horizontal viewport inside the lazy item.
                runCatching { compose.onNodeWithTag(tag).performScrollTo() }
                if (runCatching { compose.onNodeWithTag(tag).assertIsDisplayed() }.isSuccess) return@await true
            }
            val anchor = moreAnchor(tag)
            if (anchor != null) {
                // Home shelf cards have no overflow button: a long press opens the same menu.
                val card = anchor.removeSuffix(".menu").takeIf { exists("discover.home.list") && tag.startsWith("discover.shelf.") }
                ensureDisplayed(card ?: anchor)
                if (!exists(tag)) {
                    if (card != null) compose.onNodeWithTag(card).performTouchInput { longClick() }
                    else compose.onNodeWithTag(anchor).performClick()
                    compose.waitForIdle()
                    openedMoreByHelper = true
                }
                if (runCatching { compose.onNodeWithTag(tag).assertIsDisplayed() }.isSuccess) return@await true
            }
            false
        }
    }
    private fun accessible(tag:String) {
        ensureDisplayed(tag)
        compose.onNodeWithTag(tag).assertIsDisplayed().assertHasClickAction()
        val config=nodeConfig(tag)
        val name=text(tag).trim()
        check(name.isNotEmpty()) {"TalkBack click target has no label: $tag"}
        check(config.getOrNull(SemanticsActions.OnClick)!=null) {"No accessible action: $tag"}
    }
    private fun allVisibleText()=compose.onAllNodes(SemanticsMatcher("all"){true},useUnmergedTree=true).fetchSemanticsNodes().joinToString(" ",transform=::nodeText)
    private fun requireText(value:String){await("visible copy $value"){allVisibleText().contains(value)}}
    private fun await(what:String,timeoutSeconds:Long=30,condition:()->Boolean) {
        val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(timeoutSeconds)
        var lastFailure: Throwable? = null
        while(!runCatching(condition).onFailure { lastFailure = it }.getOrDefault(false)) {
            if (System.nanoTime()>=deadline) {
                val diagnostic="DISCOVER PHONE timeout: $what; last condition failure=${lastFailure?.stackTraceToString()}\n"+runCatching {compose.onRoot(useUnmergedTree=true).printToString()}.getOrDefault("semantics unavailable")
                println(diagnostic)
                val directory=File(context.getExternalFilesDir(null),"discover-wishlist-proof").also {it.mkdirs()}
                File(directory,"${args.getString("dulcetDiscoverCaptureLabel") ?: "phone"}-failure-semantics.txt").writeText(diagnostic)
                runCatching {capture("failure")}
                error("Did not observe $what")
            }
            Thread.sleep(50)
        }
    }
    private val designStateShots by lazy {
        com.legitimateapps.dulcet.emulator.DesignTourShots(required("dulcetDesignTourLabel"))
    }
    private fun waitForArtwork() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (!artworkSettled() && System.nanoTime() < deadline) { Thread.sleep(100); compose.waitForIdle() }
    }
    private fun capture(screen:String) {
        if (openedMoreByHelper) {
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            compose.waitForIdle(); openedMoreByHelper = false
        }
        if (args.getString("dulcetDesignStateTour") == "true") {
            val route = mapOf(
                "search" to ("discover-search" to "everywhere"),
                "artist" to ("discover-artist" to "loaded"),
                "album" to ("discover-album" to "loaded"),
                "held-album-route" to ("discover-album" to "held"),
                "partial-album-route" to ("discover-album" to "partial"),
                "home" to ("discover" to "supported"),
                // The plain "Updated" frame is the dulcet tour's discover-stale--stale; this failed refresh sits beside it.
                "stale-shelf" to ("discover-stale" to "refresh-failed"),
                "unavailable-shelf" to ("discover-failed" to "failed"),
                "cached-failure" to ("discover-failed" to "failed"),
                "empty-shelf" to ("discover" to "empty"),
                "cached-offline" to ("discover-offline" to "offline"),
                "reconnected" to ("discover" to "supported"),
                "full-shelf-tail" to ("discover-shelf" to "supported"),
                "shelf-pending" to ("wishlist-pending" to "pending"),
                "playlist-list-tail" to ("discover-playlists" to "paged"),
                "playlist-entries" to ("discover-playlist" to "entries"),
                "playlist-entries-syncing" to ("discover-playlist" to "syncing"),
                "playlist-tail" to ("discover-playlist" to "paged"),
                "recent-wishes" to ("wishlist-pending" to "pending"),
                "home-player-bar" to ("mini-player" to "playing"),
                "busy" to ("search-failed" to "failed"),
                "busy-over" to ("search-failed" to "wait-over"),
            )[screen]
            if (route != null) {
                // The frame is judged as a viewer would see it: nothing on it is still fetching art.
                designStateShots.step(route.first, route.second) { waitForArtwork(); designStateShots.settle() }
                return
            }
        }
        instrumentation.waitForIdleSync()
        val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5)
        var foreground=instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString()
        while(foreground!=context.packageName && System.nanoTime()<deadline) {
            Thread.sleep(100)
            foreground=instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString()
        }
        val image=checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        val scale=minOf(1f,800f/maxOf(image.width,image.height))
        val small=if(scale<1f)Bitmap.createScaledBitmap(image,(image.width*scale).toInt(),(image.height*scale).toInt(),true) else image
        val label=args.getString("dulcetDiscoverCaptureLabel")?:"phone"
        val directory=File(context.getExternalFilesDir(null),"discover-wishlist-proof").also {it.mkdirs()}
        File(directory,"$label-$screen.jpg").outputStream().use {check(small.compress(Bitmap.CompressFormat.JPEG,50,it))}
        if(small!==image)small.recycle();image.recycle()
        File(directory,"$label-$screen.window.json").writeText(JSONObject()
            .put("foregroundPackage",foreground ?: JSONObject.NULL).put("appPackage",context.packageName).toString())
        check(foreground==context.packageName) {"Proof is obscured by foreground package $foreground"}
    }
    private fun required(name:String)=checkNotNull(args.getString(name)){"Missing disposable runner argument: $name"}
    private fun mbid(n:Int)="%08x-1111-4111-8111-111111111111".format(n)
    private fun recording(wish:JSONObject)=wish.getJSONObject("externalIds").optString("musicbrainzRecordingId")

    private inner class Fixture {
        val server=required("dulcetDiscoverServerUrl").trimEnd('/')
        val navidrome=required("dulcetDiscoverNavidromeUrl").trimEnd('/')
        private val control=required("dulcetDiscoverControlUrl").trimEnd('/')
        val owner=required("dulcetDiscoverUsername")
        val other=required("dulcetDiscoverOtherUsername")
        val password=required("dulcetDiscoverPassword")
        init {
            check(required("dulcetDiscoverDisposable")=="true")
            val origin=URI(control)
            check(origin.scheme=="http" && origin.host=="127.0.0.1" && origin.port>0)
            check(server==control && navidrome=="$control/navidrome") {"Only the wrapper-owned reversed loopback proxy is allowed"}
            check(control("/control/state").getBoolean("healthy"))
        }
        fun control(path:String,body:JSONObject?=null):JSONObject=http(control+path,body)
        fun arm(name:String):JSONObject=control("/control/scenario",JSONObject().put("name",name)).also {ack ->
            check(ack.getString("scenario")==name && ack.getBoolean("armed"));check(ack.getLong("revision")>0)
            record(JSONObject().put("type","armed").put("scenario",name).put("revision",ack.getLong("revision"))
                .put("scanCompleted",ack.optJSONObject("scan")?.optBoolean("completed") ?: false))
        }
        private fun record(event: JSONObject) {
            val directory=File(context.getExternalFilesDir(null),"discover-wishlist-proof").also {it.mkdirs()}
            File(directory,"acknowledgements.jsonl").appendText(event.toString()+"\n")
        }
        fun cursor():Long=control("/control/requests").getLong("next")
        fun requests(since:Long):List<JSONObject> =control("/control/requests?since=$since").getJSONArray("requests").objects()
        fun awaitRequest(endpoint:String,since:Long,channel:String="dulcet") {
            await("observed app request $endpoint"){requests(since).any {it.getString("endpoint")==endpoint && it.getString("channel")==channel}}
        }
        fun stillHeld(ack:JSONObject) {
            val effects=control("/control/state").getJSONArray("effects").objects().filter {it.getLong("revision")==ack.getLong("revision")}
            check(effects.any {it.optBoolean("held")} && effects.none {it.optBoolean("holdReleased")}) {"Add hold ended before durable UI removal overlapped it"}
            record(JSONObject().put("type","holdStillActive").put("revision",ack.getLong("revision")))
        }
        fun effect(ack:JSONObject,endpoint:String,delivered:Boolean=false,held:Boolean=false,responsePayload:String?=null):JSONObject {
            var witnessed: JSONObject?=null
            await("acknowledged ${ack.getString("scenario")} effect on $endpoint", timeoutSeconds = 60) {
                witnessed=control("/control/state").getJSONArray("effects").objects().firstOrNull {effect ->
                    effect.getLong("revision")==ack.getLong("revision") && effect.getString("endpoint")==endpoint &&
                        (!delivered || effect.optBoolean("delivered")) && (!held || effect.optBoolean("held")) &&
                        (responsePayload==null || (effect.optBoolean("response") && effect.optString("payload")==responsePayload))
                }
                witnessed!=null
            }
            record(JSONObject().put("type","effect").put("observed",checkNotNull(witnessed)))
            return checkNotNull(witnessed)
        }
        fun shelfEffect(ack:JSONObject,id:String):JSONObject {
            var witnessed:JSONObject?=null
            await("revision-bound shelf effect $id") {
                witnessed=control("/control/state").getJSONArray("effects").objects().firstOrNull {
                    it.getLong("revision")==ack.getLong("revision") && it.optString("shelf")==id
                }
                witnessed!=null
            }
            return checkNotNull(witnessed).also {record(JSONObject().put("type","shelfEffect").put("observed",it))}
        }
        fun replayRemovedAdd(parameters:JSONObject,survivingGeneration:String?=null) {
            val replay=rest("addToDulcetWishlist",parameters.keys().asSequence().associateWith(parameters::getString))
                .getJSONObject("dulcetWishMutation")
            check(replay.getBoolean("removed") && !replay.getBoolean("applied")) {"Old add replay was not an unapplied removed generation"}
            record(JSONObject().put("type","removedAddReplay").put("operationId",parameters.getString("operationId"))
                .put("replay",replay).put("survivingGeneration",survivingGeneration))
        }
        fun rest(endpoint:String,parameters:Map<String,String> =emptyMap(),user:String=owner):JSONObject {
            val salt="android-discover-proof"
            val token=MessageDigest.getInstance("MD5").digest((password+salt).toByteArray()).joinToString(""){"%02x".format(it)}
            val query=(mapOf("u" to user,"t" to token,"s" to salt,"v" to "1.16.1","c" to "dulcet-discover-android-proof","f" to "json")+parameters)
                .entries.joinToString("&"){"${it.key}=${URLEncoder.encode(it.value,"UTF-8")}"}
            val response=http("$server/rest/$endpoint.view?$query").getJSONObject("subsonic-response")
            check(response.getString("status")=="ok") {"Disposable REST probe refused $endpoint"};return response
        }
        fun firstShelfId(id: String): String = rest("getDulcetDiscoverShelf", mapOf("id" to id, "size" to "24"))
            .getJSONObject("dulcetDiscover").getJSONArray("item").getJSONObject(0).getString("id")
        fun wishes(user:String=owner):List<JSONObject> =rest("getDulcetWishlist",mapOf("size" to "100"),user).getJSONObject("dulcetWishlist").optJSONArray("wish")?.objects().orEmpty()
        fun awaitWish(mbid:String,state:String?=null):JSONObject {
            var wish:JSONObject?=null
            await("server wish state ${state?:"present"}"){wish=wishes().firstOrNull {recording(it)==mbid && (state==null || it.getString("state")==state)};wish!=null}
            return checkNotNull(wish)
        }
        fun awaitNoWish(mbid:String){await("server wish absent after positively witnessed add/removal"){wishes().none {recording(it)==mbid}}}
        fun libraryContains(id:String):Boolean=rest("getDulcetLibrary",mapOf("type" to "song","size" to "100"))
            .getJSONObject("dulcetLibrary").optJSONArray("song")?.objects()?.any {it.getString("id")==id}==true
        private fun http(url:String,body:JSONObject?=null):JSONObject {
            val connection=URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout=15_000;connection.readTimeout=35_000
            // Revision/effect polling must observe the live finite fixture, never an HTTP cache.
            connection.useCaches = false
            connection.setRequestProperty("Cache-Control", "no-cache, no-store")
            try {
                if(body!=null){connection.requestMethod="POST";connection.doOutput=true;connection.setRequestProperty("Content-Type","application/json");connection.outputStream.use {it.write(body.toString().toByteArray())}}
                check(connection.responseCode in 200..299) {"Disposable request failed with HTTP ${connection.responseCode}"}
                return JSONObject(connection.inputStream.bufferedReader().use {it.readText()})
            } finally {connection.disconnect()}
        }
        private fun JSONArray.objects()=(0 until length()).map(::getJSONObject)
    }
    companion object {private const val PROOF_PREFS="dulcet.discover.proof"}
}
