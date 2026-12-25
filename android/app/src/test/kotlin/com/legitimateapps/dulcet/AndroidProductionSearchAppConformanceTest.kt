package com.legitimateapps.dulcet

import android.app.Application
import android.content.Intent
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.legitimateapps.dulcet.search.*
import com.legitimateapps.dulcet.search.conformance.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, shadows = [HostCredentialCipher::class],
    instrumentedPackages = ["com.legitimateapps.dulcet"], qualifiers = "w420dp-h900dp")
class AndroidProductionSearchAppConformanceTest {
    private val environment = ProductionSearchEnvironment()
    private val compose = createAndroidComposeRule<MainActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(environment).around(compose)

    @Test fun conf41ProductionQueryMergesAndRoutesOpaqueId() {
        val app = RuntimeEnvironment.getApplication()
        compose.onNodeWithTag("search.open").performClick()
        compose.onNodeWithTag("search.query").performTextInput("D")
        assertSingleCharacterLocalRows()
        compose.onNodeWithTag("search.query").performTextInput("ulcet")
        waitOnMain("production merged search results", timeoutMillis = 15_000, compose = compose) {
            compose.onNodeWithTag("search.results").fetchSemanticsNode().config[SearchObservation]
                .rows.any { it.item.title == "Dulcet Health Probe" }
        }
        val serverOnly = compose.onNodeWithTag("search.results").fetchSemanticsNode().config[SearchObservation]
            .assertMergedOrder(environment)
        result(0).assertTextContains(environment.overlap.title)
        result(1).assertTextContains(environment.localOnly.title)
        result(2).assertTextContains(serverOnly.title)
        result(0).assertTextContains("Dulcet Health Probe")
        assertNull(shadowOf(app).nextStartedActivity, "Rendering must not activate a result")
        result(1).performClick()
        val routed = assertNotNull(shadowOf(app).nextStartedActivity)
        // The local-only row is a track: activating it plays it through this app's own player entry,
        // carrying the opaque id exactly as the row had it (album and artist rows open library pages).
        assertEquals(com.legitimateapps.dulcet.core.SearchResultType.Track, environment.localOnly.type, "setup: the row is a track")
        assertEquals(com.legitimateapps.dulcet.playback.PlaybackIntents.ACTION_PLAY_TRACK, routed.action)
        assertEquals(app.packageName, routed.`package`)
        assertEquals(environment.localOnly.id.rawId, routed.getStringExtra(com.legitimateapps.dulcet.playback.PlaybackIntents.SONG))
        assertEquals(environment.account.providerInstanceId,
            routed.getStringExtra(com.legitimateapps.dulcet.playback.PlaybackIntents.PROVIDER))
        val diagnostics = routed.toUri(Intent.URI_INTENT_SCHEME) + environment.account.toString() +
            org.robolectric.shadows.ShadowLog.getLogs().joinToString { it.msg.orEmpty() }
        for (canary in listOf(environment.account.username, environment.account.password)) {
            assertFalse(diagnostics.contains(canary), "Credential canary leaked")
        }
        val canaries = listOf("user-canary-!", "password-canary-!", "token-canary-!", "salt-canary-!", "query-canary-!")
        val redacted = com.legitimateapps.dulcet.core.Redactor.redactUrl(
            "http://127.0.0.1:4533/rest/search3.view?u=${canaries[0]}&p=${canaries[1]}&t=${canaries[2]}&s=${canaries[3]}&query=${canaries[4]}")
        assertEquals("http://127.0.0.1:4533/rest/search3.view?<redacted>", redacted)
        for (canary in canaries) assertFalse(redacted.contains(canary), "Query canary leaked")
        println("CONF-41 OBSERVED production app query: cached replacement index=0 local-only index=1 server-only index=2 opaque activation unchanged")
    }
    /** Publication ranking is checked separately from the lazy grouped visual order. */
    private fun result(index: Int): SemanticsNodeInteraction {
        val tag = "search.result.$index"
        compose.onNodeWithTag("search.results").performScrollToNode(hasTestTag(tag))
        return compose.onNodeWithTag(tag)
    }

    private fun assertSingleCharacterLocalRows() {
        waitOnMain("single-character local search rows", timeoutMillis = 5_000, compose = compose) {
            compose.onNodeWithTag("search.results").fetchSemanticsNode().config[SearchObservation]
                .rows.any { it.item.id == environment.localOnly.id }
        }
        val state = compose.onNodeWithTag("search.results").fetchSemanticsNode().config[SearchObservation]
        assertEquals(com.legitimateapps.dulcet.core.AndroidLibrarySearchScope.DeviceWhileServerPending, state.scope,
            "A first-character query is answered from the device")
        assertFalse(state.serverPending, "No server answer is coming for one character")
        assertTrue(state.rows.isNotEmpty() && state.rows.all {
            it.source == com.legitimateapps.dulcet.core.AndroidLibrarySearchRowSource.Device
        }, "Every first-character result is a committed device row")
        val ids = state.rows.map { it.item.id }
        assertEquals(ids.size, ids.toSet().size, "No row is shown twice")
        assertEquals(1, ids.count { it == environment.overlap.id })
        assertEquals(1, ids.count { it == environment.localOnly.id })
        result(0).assertTextContains("Dulcet")
        result(1).assertTextContains(environment.localOnly.title)
        println("CONF-41 OBSERVED first-character query returns committed local library rows (${state.rows.size} device rows)")
    }
}
