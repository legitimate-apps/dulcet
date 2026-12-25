package com.legitimateapps.dulcet.tv

import android.content.Intent
import com.legitimateapps.dulcet.emulator.ConnectionControlsProof
import com.legitimateapps.dulcet.emulator.ConnectionControlsUi
import com.legitimateapps.dulcet.emulator.ConnectionControlsFixture
import android.os.SystemClock
import android.view.KeyEvent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.legitimateapps.dulcet.AndroidAccountCredentialStore
import com.legitimateapps.dulcet.emulator.DisposableServerProbe
import com.legitimateapps.dulcet.emulator.ServerRelay
import com.legitimateapps.dulcet.emulator.await
import com.legitimateapps.dulcet.emulator.awaitQueuedBroadcastsDelivered
import com.legitimateapps.dulcet.emulator.awaitWindowInFront
import com.legitimateapps.dulcet.emulator.forgetSavedAccount
import com.legitimateapps.dulcet.emulator.loseSavedAccountKey
import com.legitimateapps.dulcet.emulator.savedAccountFileNamesAnAccount
import com.legitimateapps.dulcet.emulator.serverAnsweredErrorCode
import com.legitimateapps.dulcet.emulator.withPreferencesWritesRefused
import com.legitimateapps.dulcet.shared.R as SharedR
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Historical test identifiers remain stable for parity evidence; assertions use automatic reconnect. */
/** Production account-connect states, persistence failures and automatic saved-account relaunch. */
@RunWith(AndroidJUnit4::class)
class AndroidTvEmulatorAccountConnectProofTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun mp09CurrentReceiptRemovalOfflineCacheAndExplicitReadd() {
        check(context.packageManager.hasSystemFeature("android.software.leanback"))
        ConnectionControlsProof(compose, connectionsUi(), "tv").currentRemovalAndReadd()
    }

    @Test fun mp09PreservingUpgradeCancelAndDifferentServerRefusal() {
        check(context.packageManager.hasSystemFeature("android.software.leanback"))
        ConnectionControlsProof(compose, connectionsUi(), "tv").upgradeCancelAndRefusal()
    }

    private var connectionsScenario: ActivityScenario<TvSearchActivity>? = null
    private fun connectionsUi() = object : ConnectionControlsUi {
        override fun connect(fixture: ConnectionControlsFixture, legacy: Boolean) {
            awaitQueuedBroadcastsDelivered()
            connectionsScenario = launch()
            val scenario = checkNotNull(connectionsScenario)
            listOf("tv.connect.server" to if (legacy) fixture.legacy else fixture.home,
                "tv.connect.username" to fixture.username, "tv.connect.password" to fixture.password).forEach { (tag, value) ->
                connectionsFocus(tag)
                enter(tag, value, scenario, replacing = fieldText(tag).length)
                check(fieldText(tag) == value) { "The TV keyboard must enter the exact disposable credential in $tag" }
            }
            if (legacy) {
                connectionsFocus("tv.connect.allow-local-http")
                if (!checked("tv.connect.allow-local-http")) remote(KeyEvent.KEYCODE_DPAD_CENTER)
            }
            connectionsFocus("tv.connect.submit"); remote(KeyEvent.KEYCODE_DPAD_CENTER)
            awaitNode("the actual signed-in TV navigation", 60_000) { exists("library.open") }
        }
        override fun relaunch() {
            connectionsScenario?.close(); connectionsScenario = null
            endProcessConnection()
            connectionsScenario = launch()
            awaitNode("saved-account TV navigation after reopening", 60_000) { exists("library.open") }
        }
        override fun openAccount() {
            connectionsTab("tv.account.open")
            awaitNode("the actual TV Account screen") { exists("account.surface") }
        }
        override fun openLibrary(): String {
            awaitNode("the authenticated TV Browse navigation", 60_000) { exists("browse.open") }
            connectionsTab("browse.open")
            awaitNode("the real or retained fixture album", 60_000) { exists("library.home.0.item.0") }
            return label("library.home.0.item.0")
        }
        override fun activate(tag: String) {
            connectionsPage(tag)
            connectionsFocus(tag)
            check(onScreen(tag, checkNotNull(connectionsScenario))) { "Remote focus must bring $tag onto the screen" }
            remote(KeyEvent.KEYCODE_DPAD_CENTER)
            if (tag.startsWith("connections.")) awaitNode("the Connections action settled") { !exists("connections.busy") }
        }
        override fun enterAddress(value: String) {
            val tag = "connections.https-address"
            connectionsPage(tag)
            connectionsFocus(tag)
            enter(tag, value, checkNotNull(connectionsScenario), replacing = fieldText(tag).length)
            check(fieldText(tag) == value) { "TV keyboard input must retain the complete HTTPS address" }
        }
        override fun show(tag: String) {
            connectionsPage(tag)
            val route = tag.substringAfterLast('.')
            val focusTag = when {
                tag.startsWith("connections.status.") || tag.startsWith("connections.address.") ||
                    tag.startsWith("connections.label.") || tag.startsWith("connections.checked.") -> "connections.remove.$route"
                tag == "connections.automatic" && exists("connections.remove.home") -> "connections.remove.home"
                tag == "connections.offline" || tag == "connections.automatic" -> "connections.https-address"
                tag == "connections.error" -> "connections.add"
                else -> tag
            }
            connectionsFocus(focusTag)
            awaitNode("the actual route text $tag") { exists(tag) }
        }
        override fun close() {
            connectionsScenario?.close(); connectionsScenario = null
            endProcessConnection()
        }
    }

    /**
     * Connections is its own Account child destination: the remote enters it through its Account
     * row, and Back returns to Account for the Account page's own controls (Sign Out).
     */
    private fun connectionsPage(tag: String) {
        val page = "account.connections.surface"
        if (tag.startsWith("connections.") && !exists(page)) {
            connectionsFocus("account.connections"); remote(KeyEvent.KEYCODE_DPAD_CENTER)
            awaitNode("the actual TV Connections page") { exists(page) }
        } else if (tag.startsWith("tv.account.") && exists(page)) {
            remote(KeyEvent.KEYCODE_BACK)
            // The Account route claims its default or restored focus as it reopens; a press sent
            // before that claim lands is lost to the claim.
            awaitNode("remote focus settled on the TV Account screen") {
                !exists(page) && exists("account.surface") && focusedTags().any { !it.startsWith("connections.") }
            }
        }
    }

    /** Every move is a real remote event; no RequestFocus or semantics click supplies arrival. */
    private fun connectionsFocus(tag: String) {
        repeat(48) {
            if (focused(tag)) return
            val target = compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()
            val current = compose.onAllNodes(SemanticsMatcher("focused") {
                it.config.getOrElse(SemanticsProperties.Focused) { false }
            }, useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()
            // Sign out is the Account page's last row: only DOWN reaches it. Its lazy node can be
            // composed off screen with a position above the focused row, which would send the
            // remote back up to the navigation bar.
            val direction = if (tag != "tv.account.signout" && target != null && current != null &&
                target.positionOnScreen.y < current.positionOnScreen.y)
                KeyEvent.KEYCODE_DPAD_UP else KeyEvent.KEYCODE_DPAD_DOWN
            remote(direction)
            println("CONNECTIONS TV FOCUS target=$tag press=$it key=$direction focus=${focusedTags()}")
        }
        check(focused(tag)) { "The TV remote could not reach $tag; focus=${focusedTags()}" }
    }
    private fun connectionsTab(tag: String) {
        val tabs = listOf("listenNow.open", "radio.open", "search.open", "library.open", "browse.open", "tv.account.open")
        repeat(24) { if (tabs.none(::focused)) remote(KeyEvent.KEYCODE_DPAD_UP) }
        check(tabs.any(::focused)) { "UP must return remote focus to the TV section bar" }
        repeat(tabs.size) {
            if (focused(tag)) { remote(KeyEvent.KEYCODE_DPAD_CENTER); return }
            val current = tabs.indexOfFirst(::focused)
            check(current >= 0) { "TV section-bar focus disappeared" }
            remote(if (tabs.indexOf(tag) > current) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT)
        }
        error("The native remote could not reach $tag")
    }


    @Test fun aPersonWithTheRemoteReachesEveryConnectStateFromAnEmptyInstallToTheLibraryAndBackAfterARelaunch() {
        check(context.packageManager.hasSystemFeature("android.software.leanback")) {
            "This proof must run on an Android TV device or emulator"
        }
        val probe = DisposableServerProbe.fromInstrumentation()
        awaitQueuedBroadcastsDelivered()
        val store = AndroidAccountCredentialStore(context)
        check(store.activeAccountId() == null) { "The proof starts from an install with no saved account" }
        val observed = mutableListOf<String>()
        var keyboardAtLaunch = false
        var keyboardsInTheWay = 0
        ServerRelay(probe.baseUrl).use { relay ->
            try {
                launch().use { scenario ->
                    awaitNode("the connect form, the remote on the server address") { focused("tv.connect.server") }
                    keyboardAtLaunch = !keyboardStaysDown(scenario)
                    check(!keyboardAtLaunch) { "The keyboard came up at launch, before the server address was selected" }
                    check(label("tv.connect.submit") == text(R.string.tv_connect)) { "Idle shows Connect" }
                    check(!exists("tv.connect.status")) { "Idle shows no status" }
                    observed += "idle"

                    enter("tv.connect.server", relay.url, scenario)
                    remote(KeyEvent.KEYCODE_DPAD_DOWN)
                    awaitNode("DOWN reaches the username") { focused("tv.connect.username") }
                    enter("tv.connect.username", DisposableServerProbe.USER, scenario)
                    remote(KeyEvent.KEYCODE_DPAD_DOWN)
                    awaitNode("DOWN reaches the password") { focused("tv.connect.password") }
                    enter("tv.connect.password", WRONG_PASSWORD, scenario)
                    remote(KeyEvent.KEYCODE_DPAD_DOWN)
                    awaitNode("DOWN reaches the local-HTTP switch") { focused("tv.connect.allow-local-http") }
                    check(!keyboardShown(scenario)) { "No keyboard on the switch" }
                    remote(KeyEvent.KEYCODE_DPAD_CENTER)
                    awaitNode("the centre key allows local HTTP") { checked("tv.connect.allow-local-http") }
                    remote(KeyEvent.KEYCODE_DPAD_DOWN)
                    awaitNode("DOWN reaches Connect") { focused("tv.connect.submit") }
                    check(!keyboardShown(scenario)) { "Connect must not be under a keyboard" }
                    check(onScreen("tv.connect.submit", scenario)) { "Connect must be on the screen when the remote is on it" }
                    check(fieldText("tv.connect.server") == relay.url) { "The server field holds ${fieldText("tv.connect.server")}" }
                    check(fieldText("tv.connect.username") == DisposableServerProbe.USER) { "The username field holds what was typed" }

                    // The server's own refusal of the password.
                    remote(KeyEvent.KEYCODE_DPAD_CENTER)
                    awaitNode("the server's refusal of the password") { status()?.startsWith(text(SharedR.string.error_auth_title)) == true }
                    check(relay.serverAnsweredErrorCode(40)) { "The server must itself have refused the password (Subsonic error 40)" }
                    check(focused("tv.connect.submit")) { "The remote stays on Connect after a failure" }
                    requireNothingSaved(store, "after a refused password")
                    observed += "domain-error(auth, server code 40)"

                    // The same form with the server unreachable.
                    relay.makeUnreachable()
                    val refusedBefore = relay.refusedConnections.get()
                    remote(KeyEvent.KEYCODE_DPAD_CENTER)
                    awaitNode("the unreachable server said") { status()?.startsWith(text(SharedR.string.error_unreachable_title)) == true }
                    check(relay.refusedConnections.get() > refusedBefore) { "The app must have tried the server" }
                    relay.makeReachable()
                    requireNothingSaved(store, "after an unreachable server")
                    observed += "domain-error(unreachable)"

                    // Back up to the password, with the remote, to correct it.
                    remote(KeyEvent.KEYCODE_DPAD_UP)
                    awaitNode("UP reaches the switch") { focused("tv.connect.allow-local-http") }
                    remote(KeyEvent.KEYCODE_DPAD_UP)
                    awaitNode("UP reaches the password") { focused("tv.connect.password") }
                    enter("tv.connect.password", DisposableServerProbe.PASSWORD, scenario, replacing = WRONG_PASSWORD.length)
                    remote(KeyEvent.KEYCODE_DPAD_DOWN)
                    remote(KeyEvent.KEYCODE_DPAD_DOWN)
                    awaitNode("back on Connect") { focused("tv.connect.submit") }

                    // In progress, held at the relay. Centre on the disabled primary must be inert.
                    relay.hold()
                    remote(KeyEvent.KEYCODE_DPAD_CENTER)
                    awaitNode("connecting, and Cancel") {
                        label("tv.connect.submit") == text(R.string.tv_connect_busy) &&
                            disabled("tv.connect.submit") && label("tv.connect.cancel") == text(R.string.tv_cancel)
                    }
                    await("the app's request held in flight") { relay.heldConnections.get() > 0 }
                    check(focused("tv.connect.submit")) { "The remote stays on the disabled Connecting button" }
                    remote(KeyEvent.KEYCODE_DPAD_CENTER)
                    check(disabled("tv.connect.submit") && exists("tv.connect.cancel")) {
                        "Pressing Centre again must leave the connection in progress"
                    }
                    observed += "in-progress"
                    remote(KeyEvent.KEYCODE_DPAD_RIGHT)
                    awaitNode("RIGHT reaches the separate Cancel") { focused("tv.connect.cancel") }
                    remote(KeyEvent.KEYCODE_DPAD_CENTER)
                    awaitNode("Cancel returns the form to idle and focus to Connect") {
                        !exists("tv.connect.cancel") && label("tv.connect.submit") == text(R.string.tv_connect) &&
                            focused("tv.connect.submit") && !disabled("tv.connect.submit")
                    }
                    relay.release()
                    SystemClock.sleep(SETTLE_MILLIS)
                    check(exists("tv.connect.submit") && !exists("library.surface")) { "A cancelled connect must stay on the form" }
                    requireNothingSaved(store, "after Cancel, once the held request was answered")
                    observed += "cancelled->idle"

                    // The server accepts the account and the device refuses to keep it.
                    val forwardedBefore = relay.forwardedConnections.get()
                    withPreferencesWritesRefused(context) {
                        remote(KeyEvent.KEYCODE_DPAD_CENTER)
                        awaitNode("the account that could not be saved") { status() == text(R.string.tv_error_persistence_title) + "\n" + text(R.string.tv_error_persistence) }
                    }
                    check(relay.forwardedConnections.get() > forwardedBefore) { "The server must have been asked" }
                    check(!exists("library.surface")) { "An account that was not saved is not connected" }
                    requireNothingSaved(store, "after the device refused the save")
                    observed += "credential-persistence-error(save)"

                    // Connected: Browse, with the remote on it and no keyboard.
                    remote(KeyEvent.KEYCODE_DPAD_CENTER)
                    openBrowseFromHome()
                    check(!keyboardShown(scenario)) { "No keyboard over the library" }
                    val saved = checkNotNull(store.load()) { "A connected account must be saved" }
                    check(saved.username == DisposableServerProbe.USER && saved.serverUrl.startsWith(relay.url)) { "The saved account is the one typed" }
                    check(savedAccountFileNamesAnAccount(context)) { "The saved account must be on disk" }
                    awaitNode("the server's albums in Browse", 60_000) { exists("library.home.0.item.0") }
                    observed += "connected"
                }

                // Relaunch into the saved account (spec §13.1, CONF-10b).
                relaunchIntoTheSavedAccountAndReconnect(relay, observed)

                // Relaunch after the Keystore lost the saved account's key.
                endProcessConnection()
                loseSavedAccountKey(context)
                launch().use { scenario ->
                    awaitNode("the connect form, with Sign out for the unreadable account") {
                        exists("tv.connect.submit") && exists("tv.account.signout")
                    }
                    check(!exists("library.surface")) { "An unreadable account must not open the library" }
                    awaitNode("the unreadable account said") { status() == text(R.string.tv_error_unreadable_title) + "\n" + text(R.string.tv_error_unreadable) }
                    observed += "credential-persistence-error(load)"
                    // Sign out is reached by the remote: down from the form, past Connect.
                    // A field that brings up the keyboard as the remote passes takes the D-pad until
                    // Back closes it; each one is counted.
                    var presses = 0
                    while (!focused("tv.account.signout") && presses++ < 8) {
                        if (keyboardShown(scenario)) { keyboardsInTheWay += 1; remote(KeyEvent.KEYCODE_BACK) }
                        remote(KeyEvent.KEYCODE_DPAD_DOWN)
                    }
                    check(focused("tv.account.signout")) { "DOWN must reach Sign out" }
                    check(keyboardsInTheWay == 0) { "$keyboardsInTheWay keyboards came up on fields the remote only passed over" }
                    remote(KeyEvent.KEYCODE_DPAD_CENTER)
                    awaitNode("the sign-out question, the remote on Stay") { focused("signout.stay") }
                    remote(KeyEvent.KEYCODE_DPAD_RIGHT)
                    awaitNode("RIGHT reaches Sign out anyway") { focused("signout.anyway") }
                    remote(KeyEvent.KEYCODE_DPAD_CENTER)
                    awaitNode("the empty form after signing the unreadable account out") {
                        exists("tv.connect.submit") && !exists("tv.account.signout") && !exists("signout.unknown")
                    }
                    check(store.activeAccountId() == null && !savedAccountFileNamesAnAccount(context)) { "Sign out must remove the account" }
                    observed += "signed-out->idle"
                }
                println("ANDROID TV EMULATOR ACCOUNT CONNECT OBSERVED surface=tv leanback=true states=${observed.joinToString(",")} " +
                    "keyboard-at-launch=$keyboardAtLaunch keyboards-in-the-way-to-sign-out=$keyboardsInTheWay")
            } finally {
                forgetSavedAccount(context)
            }
        }
    }

    /** A saved account reconnects on Android TV without a remote action. */
    @Test fun aRelaunchIntoTheSavedAccountSendsNothingUntilTheRemoteChoosesReconnect() {
        check(context.packageManager.hasSystemFeature("android.software.leanback")) {
            "This proof must run on an Android TV device or emulator"
        }
        val probe = DisposableServerProbe.fromInstrumentation()
        awaitQueuedBroadcastsDelivered()
        val store = AndroidAccountCredentialStore(context)
        check(store.activeAccountId() == null) { "The proof starts from an install with no saved account" }
        val observed = mutableListOf<String>()
        ServerRelay(probe.baseUrl).use { relay ->
            try {
                launch().use { scenario ->
                    awaitNode("the connect form, the remote on the server address") { focused("tv.connect.server") }
                    enter("tv.connect.server", relay.url, scenario)
                    remote(KeyEvent.KEYCODE_DPAD_DOWN)
                    awaitNode("DOWN reaches the username") { focused("tv.connect.username") }
                    enter("tv.connect.username", DisposableServerProbe.USER, scenario)
                    remote(KeyEvent.KEYCODE_DPAD_DOWN)
                    awaitNode("DOWN reaches the password") { focused("tv.connect.password") }
                    enter("tv.connect.password", DisposableServerProbe.PASSWORD, scenario)
                    remote(KeyEvent.KEYCODE_DPAD_DOWN)
                    awaitNode("DOWN reaches the local-HTTP switch") { focused("tv.connect.allow-local-http") }
                    remote(KeyEvent.KEYCODE_DPAD_CENTER)
                    awaitNode("the centre key allows local HTTP") { checked("tv.connect.allow-local-http") }
                    remote(KeyEvent.KEYCODE_DPAD_DOWN)
                    awaitNode("DOWN reaches Connect") { focused("tv.connect.submit") }
                    remote(KeyEvent.KEYCODE_DPAD_CENTER)
                    openBrowseFromHome()
                    awaitNode("the server's albums in Browse", 60_000) { exists("library.home.0.item.0") }
                    observed += "connected"
                }
                relaunchIntoTheSavedAccountAndReconnect(relay, observed)
                println("ANDROID TV EMULATOR SAVED ACCOUNT RELAUNCH OBSERVED surface=tv leanback=true states=${observed.joinToString(",")}")
            } finally {
                forgetSavedAccount(context)
            }
        }
    }

    /** A new process reader automatically reconnects the saved account in place. */
    private fun relaunchIntoTheSavedAccountAndReconnect(relay: ServerRelay, observed: MutableList<String>) {
        endProcessConnection()
        val triedBefore = relay.acceptedConnections.get()
        launch().use { scenario ->
            awaitNode("the saved Home") { exists("listenNow.surface") }
            check(!exists("tv.connect.submit")) { "A saved account must not be asked for again" }
            awaitNode("automatic reconnect starts without a remote action", 60_000) { relay.acceptedConnections.get() > triedBefore }
            openBrowseFromHome()
            awaitNode("automatic reconnect in place", 60_000) {
                relay.acceptedConnections.get() > triedBefore && !saysOffline() && exists("library.home.0.item.0")
            }
            awaitNode("the connected library removes its reconnect notice") {
                !exists("library.saved") && !exists("library.reconnect")
            }
            observed += "auto-reconnected(relaunch, tried=${relay.acceptedConnections.get() - triedBefore})"
        }
    }

    /**
     * The app opened and in front: its window holds the focus, so the remote's keys reach it and not
     * the launcher (where a phone touch went in core-ci run 37638393461).
     */
    private fun launch(): ActivityScenario<TvSearchActivity> = ActivityScenario.launch<TvSearchActivity>(
        Intent(Intent.ACTION_MAIN).setClassName(context, TvSearchActivity::class.java.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    ).also { scenario ->
        var activity: TvSearchActivity? = null
        scenario.onActivity { activity = it }
        awaitWindowInFront(instrumentation, { activity })
    }

    /**
     * Home is the landing destination; the server's albums are Browse's (server rows in Browse,
     * personal rows in Library), reached with the real remote along the bar.
     */
    private fun openBrowseFromHome() {
        awaitNode("Listen Now after connection", 60_000) { exists("listenNow.surface") }
        val tabs = listOf("listenNow.open", "radio.open", "search.open", "library.open", "browse.open", "tv.account.open")
        awaitNode("Home has a place for the remote") {
            tabs.any(::focused) || focusedTags().any { it.startsWith("listenNow.") }
        }
        repeat(8) { if (tabs.none(::focused)) remote(KeyEvent.KEYCODE_DPAD_UP) }
        repeat(8) { if (!focused("listenNow.open")) remote(KeyEvent.KEYCODE_DPAD_LEFT) }
        check(focused("listenNow.open")) { "The remote must reach Home in the bar; focus=${focusedTags()}" }
        remote(KeyEvent.KEYCODE_DPAD_RIGHT)
        awaitNode("RIGHT from Listen Now reaches Radio") { focused("radio.open") }
        remote(KeyEvent.KEYCODE_DPAD_RIGHT)
        awaitNode("RIGHT from Radio reaches Library") { focused("library.open") }
        remote(KeyEvent.KEYCODE_DPAD_RIGHT)
        awaitNode("RIGHT from Library reaches Browse") { focused("browse.open") }
        remote(KeyEvent.KEYCODE_DPAD_CENTER)
        awaitNode("Browse opened from Home", 60_000) { exists("library.surface") }
    }

    private fun requireNothingSaved(store: AndroidAccountCredentialStore, moment: String) {
        check(store.activeAccountId() == null) { "No account may be saved $moment" }
        check(!savedAccountFileNamesAnAccount(context)) { "No account may be on disk $moment" }
    }

    /**
     * Types [value] into the field the remote is on: the keyboard stays down until the centre key
     * selects the field and brings it up, [replacing] characters are taken back first, and Back closes
     * the keyboard, leaving the remote on the field.
     */
    private fun enter(tag: String, value: String, scenario: ActivityScenario<TvSearchActivity>, replacing: Int = 0) {
        check(focused(tag)) { "The remote must be on $tag" }
        check(keyboardStaysDown(scenario)) { "The keyboard came up on $tag before the centre key selected it" }
        remote(KeyEvent.KEYCODE_DPAD_CENTER)
        awaitNode("the TV's keyboard, for $tag") { keyboardShown(scenario) }
        if (replacing > 0) {
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_MOVE_END)
            compose.waitForIdle()
            // Re-read the field after every press, as the phone proof does: a fixed count assumed
            // each key event landed, and the emulator drops one under load.
            var presses = 0
            while (fieldText(tag).isNotEmpty()) {
                check(presses < MAX_CLEAR_PRESSES) { "$tag still held text after $presses backspaces" }
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DEL)
                compose.waitForIdle()
                presses++
            }
        }
        instrumentation.sendStringSync(value)
        compose.waitForIdle()
        remote(KeyEvent.KEYCODE_BACK)
        awaitNode("Back closes the keyboard and stays on $tag") { !keyboardShown(scenario) && focused(tag) }
    }

    private fun remote(code: Int) {
        instrumentation.sendKeyDownUpSync(code)
        compose.waitForIdle()
    }

    private fun text(id: Int) = context.getString(id)

    private fun exists(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()

    private fun focused(tag: String) = compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes()
        .any { it.config.getOrElse(SemanticsProperties.Focused) { false } }

    /** The tags of what holds focus now, for a failure to say where the remote is. */
    private fun focusedTags(): List<String> = runCatching {
        compose.onAllNodes(SemanticsMatcher("focused") { it.config.getOrElse(SemanticsProperties.Focused) { false } }, useUnmergedTree = true)
            .fetchSemanticsNodes().map { it.config.getOrElse(SemanticsProperties.TestTag) { "(untagged)" } }
    }.getOrDefault(emptyList())

    private fun status(): String? = runCatching { label("tv.connect.status", separator = "\n") }.getOrNull()

    private fun disabled(tag: String) = compose.onNode(hasTestTag(tag)).fetchSemanticsNode().config
        .contains(SemanticsProperties.Disabled)

    private fun label(tag: String, separator: String = ""): String = compose.onNode(hasTestTag(tag)).fetchSemanticsNode().config
        .getOrElse(SemanticsProperties.Text) { emptyList() }.joinToString(separator) { it.text }

    // EditableText contains the visual transformation, including password masking.
    // Compare the actual input while still delivering every edit through native keyboard events.
    private fun fieldText(tag: String): String = checkNotNull(
        compose.onNode(hasTestTag(tag)).fetchSemanticsNode().config.getOrNull(SemanticsProperties.InputText)
    ) { "$tag must expose its input text" }.text

    private fun checked(tag: String) = compose.onNode(hasTestTag(tag)).fetchSemanticsNode().config
        .getOrNull(SemanticsProperties.ToggleableState) == androidx.compose.ui.state.ToggleableState.On

    /** Closes the process's connection to the account and waits until it is closed: what a new process starts without. */
    private fun endProcessConnection() {
        val closed = java.util.concurrent.CountDownLatch(1)
        com.legitimateapps.dulcet.core.AndroidLibraryReader.closeCurrent { closed.countDown() }
        check(closed.await(60, java.util.concurrent.TimeUnit.SECONDS)) { "The library reader did not close" }
    }

    private fun saysOffline() = compose.onAllNodes(hasText(text(SharedR.string.library_reason_offline), substring = true))
        .fetchSemanticsNodes().isNotEmpty()

    private fun onScreen(tag: String, scenario: ActivityScenario<TvSearchActivity>): Boolean {
        val node = compose.onNode(hasTestTag(tag)).fetchSemanticsNode()
        var height = 0
        scenario.onActivity { height = it.windowManager.currentWindowMetrics.bounds.height() }
        return node.positionOnScreen.y >= 0 && node.positionOnScreen.y + node.size.height <= height
    }

    /**
     * The keyboard is down and stays down for [KEYBOARD_SETTLE_MILLIS]: the keyboard comes up a moment
     * after focus lands, so one look straight after a key press cannot tell that it will not.
     */
    private fun keyboardStaysDown(scenario: ActivityScenario<TvSearchActivity>): Boolean {
        val until = SystemClock.uptimeMillis() + KEYBOARD_SETTLE_MILLIS
        while (SystemClock.uptimeMillis() < until) {
            compose.waitForIdle()
            if (keyboardShown(scenario)) return false
            SystemClock.sleep(100)
        }
        return !keyboardShown(scenario)
    }

    private fun keyboardShown(scenario: ActivityScenario<TvSearchActivity>): Boolean {
        var shown = false
        scenario.onActivity { activity ->
            shown = ViewCompat.getRootWindowInsets(activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        }
        return shown
    }

    /** Waits for [condition]; a timeout also says what held the focus and which tags were there. */
    private fun awaitNode(what: String, timeoutMillis: Long = 30_000, condition: () -> Boolean) {
        try {
            compose.waitUntil(what, timeoutMillis) { runCatching(condition).getOrDefault(false) }
        } catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("$what: never, within $timeoutMillis ms; focus on ${focusedTags()}; " +
                "library.surface=${exists("library.surface")} library.saved=${exists("library.saved")} " +
                "library.reconnect=${exists("library.reconnect")} tv.connect.submit=${exists("tv.connect.submit")}", timeout)
        }
    }

    private companion object {
        const val WRONG_PASSWORD = "not-the-password"

        /** A bound, never an expectation: clearing re-reads the field, so this only ends a stuck loop. */
        const val MAX_CLEAR_PRESSES = 256

        /** How long a field must keep the keyboard down after the remote lands on it. */
        const val KEYBOARD_SETTLE_MILLIS = 1_500L

        /** Long enough for a held request, released, to be answered by the local server. */
        const val SETTLE_MILLIS = 3_000L
    }
}
