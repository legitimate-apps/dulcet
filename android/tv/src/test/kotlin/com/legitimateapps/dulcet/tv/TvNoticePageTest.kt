package com.legitimateapps.dulcet.tv

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import com.legitimateapps.dulcet.StoredAccount
import com.legitimateapps.dulcet.core.AndroidLibraryCachedReason
import com.legitimateapps.dulcet.core.AndroidLibraryFreshness
import com.legitimateapps.dulcet.core.AndroidLibraryReader
import com.legitimateapps.dulcet.core.ListenNowShelf
import com.legitimateapps.dulcet.library.LibraryConnectionState
import com.legitimateapps.dulcet.library.LibraryLifecycle
import com.legitimateapps.dulcet.library.LibrarySession
import com.legitimateapps.dulcet.search.SearchAccount
import com.legitimateapps.dulcet.search.conformance.LoopbackLibraryServer
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** At rest a TV page shows a row whole or not at all: nothing stays in the bands that fade its top and bottom. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w960dp-h540dp-land-television")
class TvNoticePageTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context = RuntimeEnvironment.getApplication()
    private val server = LoopbackLibraryServer().apply { dulcetHome = true }
    private val account = SearchAccount("tv-notice-page", server.url, "u", "p", true)
    private var session: LibrarySession? = null

    /** The room under the tab bar on a 1080p television. */
    private val page = 466.dp

    @After fun close() {
        session?.close()
        var closed = false
        AndroidLibraryReader.closeCurrent { closed = true }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        while (!closed && System.nanoTime() < deadline) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5) }
        server.close()
        context.deleteDatabase("dulcet.db")
    }

    /** Waits until the session is connected and the latest publication of every shelf is [atRest], so no read is left to move the page. */
    private fun awaitShelves(what: String, atRest: (AndroidLibraryFreshness) -> Boolean) {
        fun latest() = ListenNowShelf.home.associate { shelf ->
            shelf.wireName to session!!.observation.value.surfaces["listenNow.${shelf.wireName}"]?.lastOrNull()?.freshness
        }
        try {
            compose.waitUntil(60_000) {
                shadowOf(Looper.getMainLooper()).idle()
                session!!.connection.value is LibraryConnectionState.Online && latest().values.all { it != null && atRest(it) }
            }
        } catch (timeout: ComposeTimeoutException) {
            throw AssertionError("$what: connection=${session!!.connection.value} shelves=${latest()}", timeout)
        }
        compose.waitForIdle()
    }

    /** Every tagged node's bounds from one fetch: a finder for each would idle in between, and the page could change under them. */
    private fun places(): Map<String, List<DpRect>> {
        val places = mutableMapOf<String, MutableList<DpRect>>()
        fun visit(node: SemanticsNode) {
            node.config.getOrNull(SemanticsProperties.TestTag)?.let { tag ->
                val box = node.boundsInRoot
                places.getOrPut(tag) { mutableListOf() } +=
                    with(compose.density) { DpRect(box.left.toDp(), box.top.toDp(), box.right.toDp(), box.bottom.toDp()) }
            }
            node.children.forEach(::visit)
        }
        visit(compose.onRoot(useUnmergedTree = true).fetchSemanticsNode())
        return places
    }

    private fun Map<String, List<DpRect>>.only(vararg tags: String): DpRect {
        val found = tags.flatMap { get(it).orEmpty() }
        assertEquals(1, found.size, "one ${tags.joinToString(" or ")} among $keys")
        return found.single()
    }

    @Test fun aNoticeShiftsTheWholePageAndKeepsItsHeaderRhythm() {
        compose.setContent {
            MaterialTheme {
                val current = remember { LibrarySession(context, account, true) }.also { session = it }
                CompositionLocalProvider(tvSteadyBringIntoView(), LocalTvRouteFocus provides remember { TvRouteFocus() }) {
                    Box(Modifier.height(page)) { TvListenNow(account, current, null, TvNavigator({}, {})) }
                }
                LibraryLifecycle(current)
            }
        }
        // Opening the page reads every shelf, and the connect that starts with the session reads them all again. A refresh made
        // before that ends is overtaken by it: Recent goes back to reading and the notice passes to the next failed shelf.
        awaitShelves("connected, with every shelf read") { it == AndroidLibraryFreshness.Live }
        val initial = places()
        val initialSurface = initial.only("listenNow.surface")
        val initialTitle = initial.only("listenNow.titleRow")
        val initialShelf = initial.only("listenNow.recent")
        server.failHome = true
        compose.runOnUiThread { session!!.refresh() }
        awaitShelves("every shelf's refresh failed") {
            it is AndroidLibraryFreshness.Unavailable ||
                (it as? AndroidLibraryFreshness.Cached)?.reason is AndroidLibraryCachedReason.Failed
        }
        val settled = places()
        val surface = settled.only("listenNow.surface")
        val title = settled.only("listenNow.titleRow")
        val shelf = settled.only("listenNow.recent")
        // Cached failures and unavailable reads share the slot, body alignment and retry action.
        val notice = settled.only("listenNow.recent.freshness", "listenNow.recent.unavailable")
        val action = settled.only("listenNow.recent.retry")
        assertEquals(TV_PAGE_TOP.value, (title.top - surface.top).value, 0.6f)
        assertEquals((initialTitle.top - initialSurface.top).value, (title.top - surface.top).value, 0.6f)
        assertEquals(TvSpacing.l.value, (shelf.top - title.bottom).value, 0.6f)
        assertEquals((initialShelf.top - initialTitle.bottom).value, (shelf.top - title.bottom).value, 0.6f)
        assertEquals((TvSpacing.l + TvSpacing.s).value, (surface.top - action.bottom).value, 0.6f)
        assertEquals((TV_PAGE_GUTTER + TV_NOTICE_PADDING.calculateLeftPadding(androidx.compose.ui.unit.LayoutDirection.Ltr)).value,
            notice.left.value, 0.6f)
        assertTrue(surface.top > initialSurface.top, "the notice has its own space above the content")
    }

    @Test fun anAccountAtItsFootLeavesNoRowInTheTopFade() {
        compose.setContent {
            MaterialTheme {
                val current = remember { LibrarySession(context, account, true) }.also { session = it }
                CompositionLocalProvider(tvSteadyBringIntoView(), LocalTvRouteFocus provides remember { TvRouteFocus() },
                    LocalTvAccountActions provides TvAccountActions(saved = true, requestSignOut = {},
                        savedServers = listOf(SERVER_ROW), addServer = {}, activeServerId = SERVER_ROW.id)) {
                    Box(Modifier.height(page)) { TvAccountScreen(account, TvNavigator({}, {})) }
                }
                LibraryLifecycle(current)
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("account.surface").performScrollToIndex(4)
        compose.waitForIdle()
        compose.onNodeWithTag("tv.account.signout").performSemanticsAction(SemanticsActions.RequestFocus)
        compose.waitForIdle()
        val surface = compose.onNodeWithTag("account.surface").getBoundsInRoot()
        val range = compose.onNodeWithTag("account.surface").fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue(range.maxValue() > 0f, "the page overflows, or this proves nothing")
        assertTrue(range.value() >= range.maxValue() - 1f, "the page rests at its foot: ${range.value()} of ${range.maxValue()}")
        // Robolectric's rows are taller than a television's, so this holds the foot's room, not one row's place: the captures
        // measure where Add server lands. 27 dp of edge band and the 20 dp that takes the row above it out of the top fade.
        val density = compose.density.density
        val row = compose.onNodeWithTag("tv.account.signout").fetchSemanticsNode().unclippedBoundsInRoot().second / density
        assertTrue(row <= surface.bottom.value - 47f, "the last row ends at $row of ${surface.bottom}")
    }

    private companion object {
        val SERVER_ROW = StoredAccount("tv-notice-page", "Fixture server", "https://example.invalid", "u", "p", false)
    }

    private fun SemanticsNode.unclippedBoundsInRoot(): Pair<Float, Float> =
        positionInRoot.y to positionInRoot.y + size.height
}
