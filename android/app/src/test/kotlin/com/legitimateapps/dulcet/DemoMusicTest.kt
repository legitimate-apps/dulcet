package com.legitimateapps.dulcet

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Looper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.legitimateapps.dulcet.core.AccountConnectionRequest
import com.legitimateapps.dulcet.core.AccountConnectionResult
import com.legitimateapps.dulcet.core.AndroidAccountData
import com.legitimateapps.dulcet.core.CapabilitySet
import com.legitimateapps.dulcet.core.ConnectedAccount
import com.legitimateapps.dulcet.core.DomainError
import com.legitimateapps.dulcet.core.UserPermissions
import com.legitimateapps.dulcet.search.SearchAccount
import com.legitimateapps.dulcet.search.SearchHostDependencies
import com.legitimateapps.dulcet.search.SearchPresenter
import com.legitimateapps.dulcet.search.conformance.closeLibraryReader
import com.legitimateapps.dulcet.search.conformance.waitOnMain
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class DemoMusicTest {
    @get:Rule val compose = createComposeRule()

    private val application: Application = RuntimeEnvironment.getApplication()
    private val cipher = PlaintextCipher()

    @After fun clean() {
        closeLibraryReader()
        application.getSharedPreferences(AndroidAccountCredentialStore.PREFERENCES_NAME, 0).edit().clear().commit()
        application.getSharedPreferences(AccountRemovalJournal.PREFERENCES_NAME, 0).edit().clear().commit()
    }

    @Test fun guestRuleMatchesOnlyGuestPrefixOnDemoHostAndRedactsSecrets() {
        assertTrue(DemoMusic.isGuest("https://dulcet-demo.legitimateapps.com", "guest-abc123"))
        assertTrue(DemoMusic.isGuest("https://dulcet-demo.legitimateapps.com/", "guest-"))
        assertTrue(DemoMusic.isGuest("https://DULCET-DEMO.legitimateapps.com:443/sub", "guest-42"))

        assertFalse(DemoMusic.isGuest("https://dulcet-demo.legitimateapps.com", "demo"))
        assertFalse(DemoMusic.isGuest("https://dulcet-demo.legitimateapps.com", "guest"))
        assertFalse(DemoMusic.isGuest("https://dulcet-demo.legitimateapps.com", "Guest-abc"))
        assertFalse(DemoMusic.isGuest("https://dulcet-demo.legitimateapps.com", ""))
        assertFalse(DemoMusic.isGuest("https://dulcet-demo.legitimateapps.com", null))
        assertFalse(DemoMusic.isGuest("https://music.example.invalid", "guest-abc123"))
        assertFalse(DemoMusic.isGuest("https://dulcet-demo.legitimateapps.com.evil.invalid", "guest-abc123"))
        assertFalse(DemoMusic.isGuest("https://evil.invalid/?dulcet-demo.legitimateapps.com", "guest-abc123"))
        assertFalse(DemoMusic.isGuest("not a url", "guest-abc123"))

        val guest = DemoMusic.Guest("guest-secret-user", "secret-demo-password")
        assertFalse(guest.toString().contains("guest-secret-user"))
        assertFalse(guest.toString().contains("secret-demo-password"))
    }

    @Test fun demoTapSignsInViaLocalFakeServerAndLeavesFormFieldsEmptyOnSuccessFailureCancelAndOwnSignIn() {
        var nextStatus = 503
        var nextBody = ""
        var holdLatch: CountDownLatch? = null
        var lastMethod = ""
        var lastBody = "unset"
        var lastCacheControl: String? = null
        var lastCookie: String? = null

        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        val executor = Executors.newCachedThreadPool()
        server.executor = executor
        server.createContext("/guest") { exchange ->
            lastMethod = exchange.requestMethod
            lastBody = exchange.requestBody.readBytes().decodeToString()
            lastCacheControl = exchange.requestHeaders.getFirst("Cache-Control")
            lastCookie = exchange.requestHeaders.getFirst("Cookie")
            holdLatch?.await(5, TimeUnit.SECONDS)
            val bytes = nextBody.toByteArray()
            exchange.sendResponseHeaders(nextStatus, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()

        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val store = AndroidAccountCredentialStore(application, cipher)
            var nextConnectResult: suspend (AccountConnectionRequest) -> AccountConnectionResult = { request ->
                AccountConnectionResult.Connected(
                    ConnectedAccount(
                        normalizedBaseUrl = request.serverUrl,
                        allowsLocalHttp = request.allowLocalHttp,
                        protocolVersion = "1.16.1",
                        openSubsonic = true,
                        serverType = "Dulcet Demo",
                        serverVersion = "1",
                        capabilities = CapabilitySet(emptyMap(), UserPermissions(true, true, false, false, false), true),
                        requests = emptyList(),
                        canonicalUsername = request.username,
                        serverIdentity = "demo-id",
                    ),
                )
            }
            val demoServer = DemoServer(baseUrl, allowLocalHttp = true) {
                DemoMusic.newGuest("$baseUrl/guest")
            }
            val viewModel = AccountConnectViewModel(
                application = application,
                gateway = AccountConnectionGateway { request -> nextConnectResult(request) },
                credentialStore = store,
                defaults = object : ChannelDefaults { override val preconfiguredServerUrl: String? = null },
                accountData = FakeAccountData(mutableListOf()),
                playbackRelease = FakePlayback(mutableListOf()),
                demoServer = demoServer,
            )

            // 503 -> Full; verifies POST, empty body, no cache, no cookies, and empty form fields.
            viewModel.startDemo()
            settle("503 full") { viewModel.demo.value == DemoConnectStatus.Failed(DemoMusic.Refusal.Full) }
            assertEquals("POST", lastMethod)
            assertEquals("", lastBody)
            assertEquals("no-store", lastCacheControl)
            assertNull(lastCookie)
            assertEmptyFields(viewModel.state.value)

            // 429 -> Full.
            nextStatus = 429
            viewModel.startDemo()
            settle("429 full") { viewModel.demo.value == DemoConnectStatus.Failed(DemoMusic.Refusal.Full) }
            assertEmptyFields(viewModel.state.value)

            // Malformed 200 containing a secret -> Unreachable without leaking body in exception.
            nextStatus = 200
            nextBody = """{"username":"guest-leak-check","password":"pw-leak-check"""
            val failure = runBlocking { assertFailsWith<DemoMusic.Refusal.Unreachable> { DemoMusic.newGuest("$baseUrl/guest") } }
            assertFalse((failure.message.orEmpty() + failure.toString()).contains("leak-check"))

            // Valid 200 guest + failed OpenSubsonic sign-in -> Unreachable and fields remain empty.
            nextStatus = 200
            nextBody = """{"username":"guest-fail","password":"demo-password-fail"}"""
            nextConnectResult = { AccountConnectionResult.Failed(DomainError.Transport.Unreachable) }
            viewModel.startDemo()
            settle("connect failure") { viewModel.demo.value == DemoConnectStatus.Failed(DemoMusic.Refusal.Unreachable) }
            assertEmptyFields(viewModel.state.value)
            assertNull(store.load())

            // Cancel while in flight -> Idle, fields empty, nothing saved.
            val gate = CompletableDeferred<Unit>()
            nextConnectResult = {
                gate.await()
                AccountConnectionResult.Failed(DomainError.Transport.Unreachable)
            }
            viewModel.startDemo()
            settle("running") { viewModel.demo.value == DemoConnectStatus.Running }
            assertEmptyFields(viewModel.state.value)
            viewModel.cancelDemo()
            gate.complete(Unit)
            settle("cancelled") { viewModel.demo.value == DemoConnectStatus.Idle }
            assertEmptyFields(viewModel.state.value)
            assertNull(store.load())

            // Concurrent own-server sign-in drops the demo guest.
            val guestLatch = CountDownLatch(1)
            holdLatch = guestLatch
            nextBody = """{"username":"guest-dropped","password":"demo-password-dropped"}"""
            nextConnectResult = { request ->
                AccountConnectionResult.Connected(
                    ConnectedAccount(
                        normalizedBaseUrl = request.serverUrl,
                        allowsLocalHttp = request.allowLocalHttp,
                        protocolVersion = "1.16.1",
                        openSubsonic = true,
                        serverType = "Own Server",
                        serverVersion = "1",
                        capabilities = CapabilitySet(emptyMap(), UserPermissions(true, true, false, false, false), true),
                        requests = emptyList(),
                        canonicalUsername = request.username,
                        serverIdentity = "own-id",
                    ),
                )
            }
            viewModel.startDemo()
            settle("demo running before own sign-in") { viewModel.demo.value == DemoConnectStatus.Running }
            viewModel.updateServerUrl("https://own.example.invalid")
            viewModel.updateUsername("alice")
            viewModel.updatePassword("alice-pass")
            viewModel.submitOrCancel()
            guestLatch.countDown()
            holdLatch = null
            settle("own server wins") { viewModel.state.value.status is AccountConnectStatus.Connected }
            assertEquals("alice", store.load()?.username)
            assertEquals(DemoConnectStatus.Idle, viewModel.demo.value)

            // Clean store and verify full UI + success path keeps fields empty even across process-death restore.
            store.delete()
            val freshModel = AccountConnectViewModel(
                application = application,
                gateway = AccountConnectionGateway { request ->
                    AccountConnectionResult.Connected(
                        ConnectedAccount(
                            normalizedBaseUrl = DemoMusic.SERVER_URL,
                            allowsLocalHttp = false,
                            protocolVersion = "1.16.1",
                            openSubsonic = true,
                            serverType = "Dulcet Demo",
                            serverVersion = "1",
                            capabilities = CapabilitySet(emptyMap(), UserPermissions(true, true, false, false, false), true),
                            requests = emptyList(),
                            canonicalUsername = request.username,
                            serverIdentity = "demo-id",
                        ),
                    )
                },
                credentialStore = store,
                defaults = object : ChannelDefaults { override val preconfiguredServerUrl: String? = null },
                accountData = FakeAccountData(mutableListOf()),
                playbackRelease = FakePlayback(mutableListOf()),
                demoServer = demoServer,
            )
            nextStatus = 200
            nextBody = """{"username":"guest-ok-77","password":"demo-password-77"}"""
            val noDependencies = object : SearchHostDependencies {
                override fun loadAccount(context: Context): SearchAccount? = null
                override fun createPresenter(account: SearchAccount, context: Context, foreground: Boolean): SearchPresenter = error("unused")
            }
            compose.setContent { AccountConnectScreen(freshModel, noDependencies) }
            compose.onNodeWithText("14 free albums. No server needed.").performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("demo.try").performScrollTo().assertIsDisplayed().performClick()
            waitOnMain("demo connected", timeoutMillis = 5_000, compose = compose) {
                freshModel.state.value.status is AccountConnectStatus.Connected
            }
            val saved = assertNotNull(store.load())
            assertEquals("guest-ok-77", saved.username)
            assertEquals("demo-password-77", saved.password)
            assertTrue(saved.isDemoGuest)
            assertEmptyFields(freshModel.state.value)

            // Process death: a new ViewModel restoring the saved demo guest still keeps all form fields empty.
            val restoredModel = AccountConnectViewModel(
                application = application,
                gateway = AccountConnectionGateway { AccountConnectionResult.Failed(DomainError.Transport.Unreachable) },
                credentialStore = store,
                defaults = object : ChannelDefaults { override val preconfiguredServerUrl: String? = null },
                accountData = FakeAccountData(mutableListOf()),
                playbackRelease = FakePlayback(mutableListOf()),
            )
            assertIs<AccountConnectStatus.Saved>(restoredModel.state.value.status)
            assertEmptyFields(restoredModel.state.value)
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    @Test fun connectYourServerDeletesGuestDataAndWorksOfflineWithoutAsking() {
        val store = AndroidAccountCredentialStore(application, cipher)
        val guest = store.save("Dulcet Demo", DemoMusic.SERVER_URL, GUEST_CANARY, PASSWORD_CANARY, false)
        assertTrue(guest.isDemoGuest)
        plantRows(guest.id)
        val artwork = File(application.cacheDir, "artwork/${sha256(guest.id)}/cover.image")
            .apply { parentFile!!.mkdirs(); writeText("image-bytes-$ARTWORK_CANARY") }
        val download = File(application.noBackupFilesDir, "downloads/$DOWNLOAD_FILE")
            .apply { parentFile!!.mkdirs(); writeText("audio-bytes-$DOWNLOAD_CANARY") }
        val before = foundCanaries()
        assertEquals(setOf(artwork.name), before.getValue(ARTWORK_CANARY))
        assertEquals(setOf(download.name), before.getValue(DOWNLOAD_CANARY))
        assertTrue(before.getValue(GUEST_CANARY).isNotEmpty())
        assertTrue(before.getValue(PASSWORD_CANARY).isNotEmpty())
        assertTrue(before.getValue(ROW_CANARY).isNotEmpty())

        val viewModel = AccountConnectViewModel(
            application = application,
            gateway = AccountConnectionGateway { error("Connect your server must not contact the server") },
            credentialStore = store,
            defaults = object : ChannelDefaults { override val preconfiguredServerUrl: String? = null },
            playbackRelease = FakePlayback(mutableListOf()),
        )
        settle("sign-out idle") { viewModel.signOut.state.value == SignOutState.Idle }

        // Guest Account page shows only Demo music, Connect your server, and Settings.
        val actions = AccountActions(
            serverName = DemoMusic.HOST,
            username = GUEST_CANARY,
            savedServers = listOf(guest),
            addServer = {},
            requestSignOut = { error("Guest must not use ordinary Sign out") },
            isDemoGuest = true,
            endDemo = viewModel.signOut::signOutDiscardingChanges,
        )
        compose.setContent {
            CompositionLocalProvider(LocalAccountActions provides actions) {
                AccountPage(back = {})
            }
        }
        compose.onNodeWithText("Demo music").assertIsDisplayed()
        compose.onNodeWithTag("demo.end").assertIsDisplayed()
        compose.onNodeWithTag("account.playback").assertIsDisplayed()
        compose.onNodeWithTag("account.storage").assertIsDisplayed()
        compose.onNodeWithText(GUEST_CANARY).assertDoesNotExist()
        compose.onNodeWithText(DemoMusic.HOST).assertDoesNotExist()
        compose.onNodeWithTag("account.add-server").assertDoesNotExist()
        compose.onNodeWithTag("account.connections").assertDoesNotExist()
        compose.onNodeWithTag("account.devices.add").assertDoesNotExist()
        compose.onNodeWithTag("account.signout").assertDoesNotExist()

        val observedStates = mutableListOf<SignOutState>()
        compose.onNodeWithTag("demo.end").performClick()
        observedStates += viewModel.signOut.state.value
        waitOnMain("guest removal finished", timeoutMillis = 30_000, compose = compose) {
            observedStates += viewModel.signOut.state.value
            viewModel.signOut.state.value == SignOutState.Idle && store.load() == null
        }

        assertTrue(observedStates.none { it is SignOutState.Checking || it is SignOutState.Confirm || it is SignOutState.Offer || it is SignOutState.Unknown },
            "Connect your server must sign out without asking: $observedStates")
        assertNull(store.load())
        assertFalse(guest.id in cipher.keys)
        assertTrue(AccountRemovalJournal(application).pending().isEmpty())
        assertEquals(emptyMap(), foundCanaries().filterValues { it.isNotEmpty() }, "Guest data survived Connect your server")
        assertEmptyFields(viewModel.state.value)
        assertIs<AccountConnectStatus.Idle>(viewModel.state.value.status)
    }

    private fun assertEmptyFields(state: AccountConnectUiState) {
        assertEquals("", state.serverUrl)
        assertEquals("", state.username)
        assertEquals("", state.password)
    }

    private fun plantRows(serverId: String) {
        runBlocking { AndroidAccountData(application, serverId).pendingPlays() }
        val database = SQLiteDatabase.openDatabase(application.getDatabasePath("dulcet.db").path, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            database.execSQL(
                "INSERT OR REPLACE INTO cache_binding(server_id, normalized_base_url, username, created_at_wall) VALUES (?, ?, ?, ?)",
                arrayOf<Any>(serverId, DemoMusic.SERVER_URL, GUEST_CANARY, 1_788_000_000_000L),
            )
            database.execSQL(
                "INSERT INTO resume_position(server_id, raw_id, position_milliseconds) VALUES (?, ?, ?)",
                arrayOf<Any>(serverId, ROW_CANARY, 12_000L),
            )
            database.execSQL(
                "INSERT INTO download(server_id, raw_id, transcode_profile, download_id, state, file_relative_path, expected_byte_length, file_size_bytes) VALUES (?, ?, ?, ?, 'complete', ?, ?, ?)",
                arrayOf<Any>(serverId, "song-0", "original", "demo-download-canary", DOWNLOAD_FILE, 32L, 32L),
            )
            database.execSQL(
                "INSERT INTO download_policy_state(server_id, raw_id, transcode_profile, expected_container, source_duration_milliseconds, source_size_bytes, enqueue_sequence, auth_generation, updated_at_wall_clock) VALUES (?, ?, ?, 'mp3', 1000, 32, 0, 0, ?)",
                arrayOf<Any>(serverId, "song-0", "original", 1_788_000_000_000L),
            )
        } finally {
            database.close()
        }
    }

    private fun foundCanaries(): Map<String, Set<String>> {
        val roots = listOf(
            application.dataDir,
            application.cacheDir,
            application.noBackupFilesDir,
            application.filesDir,
            application.getDatabasePath("dulcet.db").parentFile!!,
        )
        val files = roots.flatMap { root -> root.walk().filter { it.isFile }.toList() }.distinctBy { it.canonicalPath }
        return CANARIES.associateWith { canary ->
            files.filter { file ->
                val text = file.readBytes().toString(Charsets.ISO_8859_1)
                val decoded = Regex("[A-Za-z0-9+/]{16,}={0,2}").findAll(text).mapNotNull { run ->
                    runCatching { java.util.Base64.getDecoder().decode(run.value).toString(Charsets.ISO_8859_1) }.getOrNull()
                }
                (sequenceOf(text) + decoded).any { it.contains(canary) }
            }.map(File::getName).toSet()
        }
    }

    private fun settle(what: String, done: () -> Boolean) {
        waitOnMain(what, timeoutMillis = 15_000, condition = done)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    private companion object {
        const val GUEST_CANARY = "guest-canary-8e2b4a10"
        const val PASSWORD_CANARY = "password-canary-9d1f3c72"
        const val ROW_CANARY = "row-canary-5b7a1e24"
        const val ARTWORK_CANARY = "artwork-canary-3c9f6d41"
        const val DOWNLOAD_CANARY = "download-canary-7a4e2b85"
        const val DOWNLOAD_FILE = "demo-canary-song.bin"
        val CANARIES = listOf(GUEST_CANARY, PASSWORD_CANARY, ROW_CANARY, ARTWORK_CANARY, DOWNLOAD_CANARY)
    }
}
