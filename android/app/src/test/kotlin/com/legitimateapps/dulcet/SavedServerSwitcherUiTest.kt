package com.legitimateapps.dulcet

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.legitimateapps.dulcet.core.*
import com.legitimateapps.dulcet.search.*
import com.legitimateapps.dulcet.search.conformance.waitOnMain
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
class SavedServerSwitcherUiTest {
    @get:Rule val compose = createComposeRule()
    private val context = RuntimeEnvironment.getApplication()
    private val store = AndroidAccountCredentialStore(context, PlaintextCipher())
    @After fun clean() {
        store.savedAccountIds().forEach(store::remove)
        context.getSharedPreferences(AccountRemovalJournal.PREFERENCES_NAME, 0).edit().clear().commit()
    }

    @Test fun accountMenuSwitchesSavedServersAndOffersAddWithoutSettingsNavigation() {
        val a = store.saveAdditional(StoredAccount("", "First Server", "https://music.invalid/first", "alice", "secret", false))
        val b = store.saveAdditional(StoredAccount("", "Second Server", "https://music.invalid/second", "alice", "secret", false))
        var added = false
        var releases = 0
        compose.setContent {
            val scope = rememberCoroutineScope()
            var active by remember { mutableStateOf(requireNotNull(store.load())) }
            val actions = AccountActions(active.serverName, active.username, activeServerId = active.id, savedServers = store.savedAccounts(),
                selectServer = { id -> scope.launch {
                    if (selectSavedServer(id, store, PlaybackRelease { releases++; true })) active = requireNotNull(store.load())
                } },
                addServer = { added = true }, requestSignOut = {})
            var accountOpen by remember { mutableStateOf(false) }
            CompositionLocalProvider(
                LocalAccountActions provides actions,
                LocalOpenAccount provides { accountOpen = true },
            ) {
                if (accountOpen) AccountPage(back = { accountOpen = false }) else AccountAvatarAction()
            }
        }
        fun assertActive(server: StoredAccount) {
            val active = hasContentDescription(context.getString(R.string.settings_server_active))
            compose.onAllNodes(active, useUnmergedTree = true).assertCountEquals(1)
            compose.onNode(active and hasAnyAncestor(hasTestTag("account.server.${server.id}")), useUnmergedTree = true).assertExists()
            compose.onNodeWithTag("account.server.${server.id}").assertHasNoClickAction()
        }
        fun awaitActive(server: StoredAccount, label: String) {
            val active = hasContentDescription(context.getString(R.string.settings_server_active)) and
                hasAnyAncestor(hasTestTag("account.server.${server.id}"))
            waitOnMain(label, timeoutMillis = 5_000, compose = compose) {
                store.activeAccountId() == server.id && compose.onAllNodes(active, useUnmergedTree = true).fetchSemanticsNodes().size == 1
            }
            assertActive(server)
        }
        compose.onNodeWithTag("account.open").performClick()
        assertActive(b)
        compose.onNodeWithTag("account.server.${a.id}").performClick()
        awaitActive(a, "active account switched to first server")
        assertEquals(setOf(a.id, b.id), store.savedAccountIds())
        // The account page stays open where the dialog dismissed: both switches are made in it.
        compose.onNodeWithTag("account.server.${b.id}").performClick()
        awaitActive(b, "active account switched to second server")
        assertEquals(2, releases)
        compose.onNodeWithTag("account.add-server").performScrollTo().performClick()
        assertTrue(added)
    }

    @Test fun connectFormShowsDownloadCountAndCancelKeepsTheOriginalAccount() {
        val original = store.saveAdditional(StoredAccount("", "Navidrome", "https://music.invalid", "alice", "secret", false,
            ServerIdentityPolicy.identity("Navidrome")))
        val viewModel = AccountConnectViewModel(context, AccountConnectionGateway {
            AccountConnectionResult.Connected(ConnectedAccount("https://music.invalid", false, "1.16.1", true,
                "Dulcet Server", "1", CapabilitySet(emptyMap(), UserPermissions(true, true, false, false, false), true), emptyList(), "alice"))
        }, store, object : ChannelDefaults { override val preconfiguredServerUrl: String? = null },
            accountData = FakeAccountData(mutableListOf()), playbackRelease = PlaybackRelease { error("Cancel must not retire playback") })
        val dependencies = object : SearchHostDependencies {
            override fun loadAccount(context: Context): SearchAccount? = null
            override fun createPresenter(account: SearchAccount, context: Context, foreground: Boolean): SearchPresenter = error("No library before consent")
        }
        compose.setContent { AccountConnectScreen(viewModel, dependencies) }
        compose.onNodeWithTag("account.submit").performScrollTo().performClick()
        waitOnMain("replacement offer or connect completion", timeoutMillis = 5_000, compose = compose) {
            viewModel.replacement.offer.value != null || viewModel.state.value.status != AccountConnectStatus.Connecting
        }
        assertNotNull(viewModel.replacement.offer.value, "The submitted state is ${viewModel.state.value.status}")
        compose.onNodeWithTag("account.replacement").assertIsDisplayed()
        compose.onNodeWithText("The server at this address has changed. Replacing it removes 0 downloads from this device, along with its saved library and queue. Cancel keeps your account unchanged.").assertIsDisplayed()
        compose.onNodeWithTag("account.replacement.cancel").performClick()
        waitOnMain("connect status idle after cancel", timeoutMillis = 5_000, compose = compose) {
            viewModel.state.value.status == AccountConnectStatus.Idle
        }
        assertEquals(original, store.load())
        compose.onNodeWithTag("account.replacement").assertDoesNotExist()
    }
}
