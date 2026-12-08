package com.legitimateapps.dulcet

import android.content.Intent
import com.legitimateapps.dulcet.emulator.ConnectionControlsProof
import com.legitimateapps.dulcet.emulator.ConnectionControlsUi
import com.legitimateapps.dulcet.emulator.ConnectionControlsFixture
import androidx.compose.ui.test.performScrollTo
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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
class AndroidEmulatorAccountConnectProofTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun mp09CurrentReceiptRemovalOfflineCacheAndExplicitReadd() {
        ConnectionControlsProof(compose, connectionsUi(), "phone").currentRemovalAndReadd()
    }

    @Test fun mp09PreservingUpgradeCancelAndDifferentServerRefusal() {
        ConnectionControlsProof(compose, connectionsUi(), "phone").upgradeCancelAndRefusal()
    }

    private var connectionsScenario: ActivityScenario<MainActivity>? = null
    private fun connectionsUi() = object : ConnectionControlsUi {
        override fun connect(fixture: ConnectionControlsFixture, legacy: Boolean) {
            awaitQueuedBroadcastsDelivered()
            connectionsScenario = launch()
            val scenario = checkNotNull(connectionsScenario)
            listOf("account.server" to if (legacy) fixture.legacy else fixture.home,
                "account.username" to fixture.username, "account.password" to fixture.password).forEach { (tag, value) ->
                awaitNode("the real credential field $tag") { exists(tag) }
                compose.onNode(hasTestTag(tag)).performScrollTo()
                touch(tag, scenario)
                awaitNode("keyboard focus on $tag") { focused(tag) }
                replaceText(tag, value)
                check(fieldText(tag) == value) { "Native typing must enter the exact disposable credential in $tag" }
                closeKeyboard(scenario)
            }
            if (legacy) {
                compose.onNode(hasTestTag("account.allow-local-http")).performScrollTo()
                if (toggle("account.allow-local-http") != ToggleableState.On) touch("account.allow-local-http", scenario)
            }
            compose.onNode(hasTestTag("account.submit")).performScrollTo()
            touch("account.submit", scenario)
            awaitNode("the real signed-in navigation", 60_000) { exists("library.open") }
        }
        override fun relaunch() {
            connectionsScenario?.close(); connectionsScenario = null
            endProcessConnection()
            connectionsScenario = launch()
            awaitNode("saved-account navigation after reopening", 60_000) { exists("library.open") }
        }
        override fun openAccount() {
            if (inAccount()) return
            val scenario = checkNotNull(connectionsScenario)
            // Account belongs to the root destinations' toolbars.
            if (!exists("account.open")) {
                awaitNode("the Library destination") { exists("library.open") }
                touch("library.open", scenario)
            }
            awaitNode("Account in the native navigation") { exists("account.open") }
            touch("account.open", scenario)
            awaitNode("the actual Account page") { exists("account.page") }
        }
        override fun openLibrary(): String {
            // System Back leaves the Connections sub-page, then pops the pushed Account page.
            if (exists("account.connections.back")) {
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                awaitNode("Connections returned to Account") { !exists("account.connections.back") }
            }
            if (exists("account.page")) {
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                awaitNode("Account page closed") { !exists("account.page") }
            }
            awaitNode("the authenticated Browse navigation", 60_000) { exists("browse.open") }
            touch("browse.open", checkNotNull(connectionsScenario))
            awaitNode("the real or retained fixture album", 60_000) { exists("library.home.0.item.0") }
            return label("library.home.0.item.0")
        }
        override fun activate(tag: String) {
            show(tag)
            awaitNode("$tag is enabled") { enabled(tag) }
            touch(tag, checkNotNull(connectionsScenario))
            if (tag.startsWith("connections.")) awaitNode("the Connections action settled") { !exists("connections.busy") }
        }
        override fun enterAddress(value: String) {
            val tag = "connections.https-address"
            show(tag)
            touch(tag, checkNotNull(connectionsScenario))
            awaitNode("the HTTPS address has keyboard focus") { focused(tag) }
            // END is line-relative and the IME need not honor a hardware Select All shortcut.
            // Real backward/forward Delete clears both sides of any native cursor/selection.
            val length = fieldText(tag).length
            repeat(length + 2) { instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DEL) }
            repeat(length + 2) { instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_FORWARD_DEL) }
            compose.waitForIdle()
            check(fieldText(tag).isEmpty()) { "Native backward and forward Delete must empty the HTTPS address" }
            type(value)
            check(fieldText(tag) == value) { "Native keyboard entry must preserve the complete HTTPS address" }
            // Witness the actual IME window rather than inferring its presence from the
            // Activity's insets.
            val automation = instrumentation.uiAutomation
            val windowFlag = android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            val previousWindowFlag = automation.serviceInfo.flags and windowFlag
            val service = automation.serviceInfo
            service.flags = service.flags or windowFlag
            automation.serviceInfo = service
            try {
                awaitNode("the address field's keyboard") { connectionsKeyboardShown() }
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                awaitNode("Back dismissed the keyboard") { !connectionsKeyboardShown() }
            } finally {
                val restored = automation.serviceInfo
                restored.flags = (restored.flags and windowFlag.inv()) or previousWindowFlag
                automation.serviceInfo = restored
            }
        }
        override fun show(tag: String) {
            val scenario = checkNotNull(connectionsScenario)
            // Connections is its own Account page: enter it through its row, and leave it by its
            // Back for the root page's controls (Sign Out).
            if (tag.startsWith("connections.") && !exists("connections.section")) {
                awaitNode("the Connections row on the Account page") { exists("account.connections") }
                compose.onNode(hasTestTag("account.connections")).performScrollTo()
                touch("account.connections", scenario)
                awaitNode("the actual Connections page") { exists("connections.section") }
            } else if (tag.startsWith("account.") && exists("account.connections.back")) {
                touch("account.connections.back", scenario)
                awaitNode("the Account root page") { !exists("account.connections.back") }
            }
            // List rows merge their text for TalkBack; the proof's tags sit on the unmerged texts.
            awaitNode("the production control $tag") {
                compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            if (tag.startsWith("connections.") || tag.startsWith("account.")) compose.onNode(hasTestTag(tag), useUnmergedTree = true).performScrollTo()
        }
        override fun close() {
            connectionsScenario?.close(); connectionsScenario = null
            endProcessConnection()
        }
    }
    private fun inAccount() = exists("account.page") || exists("account.connections.back")
    private fun connectionsKeyboardShown() = instrumentation.uiAutomation.windows.any {
        it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD
    }


    @Test fun aPersonReachesEveryConnectStateOnTheWayFromAnEmptyInstallToTheLibraryAndBackAfterARelaunch() {
        val probe = DisposableServerProbe.fromInstrumentation()
        awaitQueuedBroadcastsDelivered()
        val store = AndroidAccountCredentialStore(context)
        check(store.activeAccountId() == null) { "The proof starts from an install with no saved account" }
        val ui = context.getSharedPreferences("dulcet.ui", 0)
        val tabBefore = ui.getString("tab", null)
        val observed = mutableListOf<String>()
        var connectOverKeyboard = false
        ServerRelay(probe.baseUrl).use { relay ->
            try {
                launch().use { scenario ->
                    awaitNode("the connect form") { exists("account.submit") }
                    check(label("account.submit") == text(R.string.connect)) { "Idle shows Connect, not ${label("account.submit")}" }
                    check(statusCards().isEmpty()) { "Idle shows no status: ${statusCards()}" }
                    observed += "idle"

                    touch("account.server", scenario)
                    awaitNode("the keyboard, for the server address") { keyboardShown(scenario) }
                    replaceText("account.server", relay.url)
                    touch("account.username", scenario)
                    awaitNode("the username field focused") { focused("account.username") }
                    type(DisposableServerProbe.USER)
                    touch("account.password", scenario)
                    awaitNode("the password field focused") { focused("account.password") }
                    type(WRONG_PASSWORD)
                    check(fieldText("account.server") == relay.url) { "The server field holds ${fieldText("account.server")}" }
                    check(fieldText("account.username") == DisposableServerProbe.USER) { "The username field holds what was typed" }
                    connectOverKeyboard = visibleAboveKeyboard("account.submit", scenario)
                    closeKeyboard(scenario)
                    touch("account.allow-local-http", scenario)
                    awaitNode("local HTTP allowed") { toggle("account.allow-local-http") == ToggleableState.On }

                    // The server's own refusal of the password.
                    touch("account.submit", scenario)
                    awaitNode("the server's refusal of the password") { cardSays("account.status.failed", SharedR.string.error_auth_title) }
                    check(relay.serverAnsweredErrorCode(40)) { "The server must itself have refused the password (Subsonic error 40)" }
                    check(!cardSays("account.status.failed", SharedR.string.error_unreachable_title)) {
                        "A wrong password must not read as a server that could not be reached"
                    }
                    requireNothingSaved(store, "after a refused password")
                    observed += "domain-error(auth, server code 40)"

                    // The same form with the server unreachable.
                    relay.makeUnreachable()
                    val refusedBefore = relay.refusedConnections.get()
                    touch("account.submit", scenario)
                    awaitNode("the unreachable server said") { cardSays("account.status.failed", SharedR.string.error_unreachable_title) }
                    check(relay.refusedConnections.get() > refusedBefore) { "The app must have tried the server" }
                    relay.makeReachable()
                    requireNothingSaved(store, "after an unreachable server")
                    observed += "domain-error(unreachable)"

                    touch("account.password", scenario)
                    awaitNode("the keyboard, for the password") { keyboardShown(scenario) && focused("account.password") }
                    clearField("account.password")
                    type(DisposableServerProbe.PASSWORD)
                    closeKeyboard(scenario)

                    // In progress, held at the relay, then cancelled by the person.
                    relay.hold()
                    touch("account.submit", scenario)
                    awaitNode("the connecting card and Cancel") {
                        exists("account.status.connecting") && label("account.submit") == text(R.string.connect) &&
                            !enabled("account.submit") && label("account.connect.cancel") == text(R.string.cancel) &&
                            enabled("account.connect.cancel")
                    }
                    await("the app's request held in flight") { relay.heldConnections.get() > 0 }
                    check(!enabled("account.password")) { "The form is not editable while connecting" }
                    observed += "in-progress"
                    touch("account.connect.cancel", scenario)
                    awaitNode("Cancel returns the form to idle") {
                        statusCards().isEmpty() && enabled("account.submit") && !exists("account.connect.cancel") &&
                            label("account.submit") == text(R.string.connect)
                    }
                    relay.release()
                    SystemClock.sleep(SETTLE_MILLIS)
                    check(exists("account.submit") && !exists("library.open")) { "A cancelled connect must stay on the form" }
                    requireNothingSaved(store, "after Cancel, once the held request was answered")
                    observed += "cancelled->idle"

                    // The server accepts the account and the device refuses to keep it.
                    val forwardedBefore = relay.forwardedConnections.get()
                    withPreferencesWritesRefused(context) {
                        touch("account.submit", scenario)
                        awaitNode("the account that could not be saved") { exists("account.status.persistence-failed") }
                    }
                    check(relay.forwardedConnections.get() > forwardedBefore) { "The server must have been asked" }
                    check(exists("account.submit") && !exists("library.open")) { "An account that was not saved is not connected" }
                    requireNothingSaved(store, "after the device refused the save")
                    observed += "credential-persistence-error(save)"

                    // Connected: the library, with the server's albums.
                    touch("account.submit", scenario)
                    awaitNode("the library, once connected", 60_000) { exists("library.open") && !exists("account.submit") }
                    val saved = checkNotNull(store.load()) { "A connected account must be saved" }
                    check(saved.username == DisposableServerProbe.USER && saved.serverUrl.startsWith(relay.url)) { "The saved account is the one typed" }
                    check(savedAccountFileNamesAnAccount(context)) { "The saved account must be on disk" }
                    // The server catalog's Recently Added strip lives on Browse.
                    touch("browse.open", scenario)
                    awaitNode("the scrolled library albums", 60_000) {
                        runCatching { compose.onNodeWithTag("library.home").performScrollToNode(hasTestTag("library.home.0")) }.isSuccess
                    }
                    awaitNode("the server's albums in the library", 60_000) { exists("library.home.0.item.0") }
                    observed += "connected"
                }

                // Relaunch into the saved account (spec §13.1, CONF-10b).
                relaunchIntoTheSavedAccountAndReconnect(relay, observed)

                // Relaunch after the Keystore lost the saved account's key.
                endProcessConnection()
                loseSavedAccountKey(context)
                launch().use { scenario ->
                    awaitNode("the unreadable account said at launch") {
                        exists("account.status.persistence-failed") && exists("account.signout-unreadable")
                    }
                    check(!exists("library.open")) { "An unreadable account must not open the library" }
                    check(cardSays("account.status.persistence-failed", R.string.error_unreadable_title)) {
                        "An account that could not be read is said as unreadable, not as one that could not be saved"
                    }
                    observed += "credential-persistence-error(load)"
                    touch("account.signout-unreadable", scenario)
                    awaitNode("the sign-out question") { exists("signout.anyway") }
                    touch("signout.anyway", scenario)
                    awaitNode("the empty form after signing the unreadable account out") {
                        exists("account.submit") && !exists("account.signout-unreadable") && statusCards().isEmpty()
                    }
                    check(store.activeAccountId() == null && !savedAccountFileNamesAnAccount(context)) { "Sign out must remove the account" }
                    observed += "signed-out->idle"
                }
                println("ANDROID EMULATOR ACCOUNT CONNECT OBSERVED surface=phone states=${observed.joinToString(",")} " +
                    "connect-visible-over-keyboard=$connectOverKeyboard")
            } finally {
                forgetSavedAccount(context)
                ui.edit().apply { if (tabBefore == null) remove("tab") else putString("tab", tabBefore) }.commit()
            }
        }
    }

    /** A production saved account relaunch reconnects without a touch. */
    @Test fun aRelaunchIntoTheSavedAccountSendsNothingUntilThePersonTouchesReconnect() {
        val probe = DisposableServerProbe.fromInstrumentation()
        awaitQueuedBroadcastsDelivered()
        val store = AndroidAccountCredentialStore(context)
        check(store.activeAccountId() == null) { "The proof starts from an install with no saved account" }
        val ui = context.getSharedPreferences("dulcet.ui", 0)
        val tabBefore = ui.getString("tab", null)
        val observed = mutableListOf<String>()
        ServerRelay(probe.baseUrl).use { relay ->
            try {
                launch().use { scenario ->
                    awaitNode("the connect form") { exists("account.submit") }
                    touch("account.server", scenario)
                    awaitNode("the keyboard, for the server address") { keyboardShown(scenario) }
                    replaceText("account.server", relay.url)
                    touch("account.username", scenario)
                    awaitNode("the username field focused") { focused("account.username") }
                    type(DisposableServerProbe.USER)
                    touch("account.password", scenario)
                    awaitNode("the password field focused") { focused("account.password") }
                    type(DisposableServerProbe.PASSWORD)
                    closeKeyboard(scenario)
                    touch("account.allow-local-http", scenario)
                    awaitNode("local HTTP allowed") { toggle("account.allow-local-http") == ToggleableState.On }
                    touch("account.submit", scenario)
                    awaitNode("the library, once connected", 60_000) { exists("library.open") && !exists("account.submit") }
                    // The server catalog's Recently Added strip lives on Browse.
                    touch("browse.open", scenario)
                    awaitNode("the scrolled library albums", 60_000) {
                        runCatching { compose.onNodeWithTag("library.home").performScrollToNode(hasTestTag("library.home.0")) }.isSuccess
                    }
                    awaitNode("the server's albums in the library", 60_000) { exists("library.home.0.item.0") }
                    observed += "connected"
                }
                relaunchIntoTheSavedAccountAndReconnect(relay, observed)
                println("ANDROID EMULATOR SAVED ACCOUNT RELAUNCH OBSERVED surface=phone states=${observed.joinToString(",")}")
            } finally {
                forgetSavedAccount(context)
                ui.edit().apply { if (tabBefore == null) remove("tab") else putString("tab", tabBefore) }.commit()
            }
        }
    }

    /** A new process reader automatically reconnects the saved account in place. */
    private fun relaunchIntoTheSavedAccountAndReconnect(relay: ServerRelay, observed: MutableList<String>) {
        endProcessConnection()
        val triedBefore = relay.acceptedConnections.get()
        launch().use { scenario ->
            awaitNode("the saved Home") { exists("listenNow.surface") }
            check(!exists("account.submit")) { "A saved account must not be asked for again" }
            awaitNode("automatic reconnect starts without a touch", 60_000) { relay.acceptedConnections.get() > triedBefore }
            // The server catalog's Recently Added strip lives on Browse.
            touch("browse.open", scenario)
                    awaitNode("the scrolled library albums", 60_000) {
                        runCatching { compose.onNodeWithTag("library.home").performScrollToNode(hasTestTag("library.home.0")) }.isSuccess
                    }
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
     * The app opened from the launcher, and in front: its window holds the focus, as a person waits for
     * the app before touching it. A touch sent before then went to the launcher (OBSERVED in core-ci
     * run 37638393461).
     */
    private fun launch(): ActivityScenario<MainActivity> = ActivityScenario.launch<MainActivity>(
        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setClassName(context, MainActivity::class.java.name)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    ).also { scenario ->
        var activity: MainActivity? = null
        scenario.onActivity { activity = it }
        awaitWindowInFront(instrumentation, { activity })
    }

    private fun requireNothingSaved(store: AndroidAccountCredentialStore, moment: String) {
        check(store.activeAccountId() == null) { "No account may be saved $moment" }
        check(!savedAccountFileNamesAnAccount(context)) { "No account may be on disk $moment" }
    }

    /**
     * A finger on the control: a down and an up at its centre on the screen, delivered by the system
     * to whatever window lies there. Refuses a control off the screen or under the keyboard.
     */
    private fun touch(tag: String, scenario: ActivityScenario<MainActivity>) {
        compose.waitForIdle()
        val node = compose.onNode(hasTestTag(tag)).fetchSemanticsNode()
        val x = node.positionOnScreen.x + node.size.width / 2f
        val y = node.positionOnScreen.y + node.size.height / 2f
        val (width, height) = screen(scenario)
        check(x in 0f..width.toFloat() && y in 0f..height.toFloat()) { "$tag is off the screen at ($x, $y)" }
        keyboardTop(scenario)?.let { top -> check(y < top) { "$tag lies under the keyboard (y=$y, keyboard from $top)" } }
        val down = SystemClock.uptimeMillis()
        listOf(MotionEvent.ACTION_DOWN to down, MotionEvent.ACTION_UP to down + 60).forEach { (action, time) ->
            val event = MotionEvent.obtain(down, time, action, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            check(instrumentation.uiAutomation.injectInputEvent(event, true)) { "The touch on $tag was not delivered" }
            event.recycle()
        }
        compose.waitForIdle()
    }

    private fun type(text: String) {
        instrumentation.sendStringSync(text)
        compose.waitForIdle()
    }

    private fun clearField(tag: String) {
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_MOVE_END)
        compose.waitForIdle()
        // Delete until the field actually reads empty, re-reading it after every press. A fixed
        // press count assumed each key event landed; one dropped on a loaded emulator left text
        // behind and the check failed only at the end (core-ci run 47987045001 attempt 1). The
        // bound sits well above any field's length, so a dropped press is retried rather than
        // mistaken for a field that cannot be emptied.
        var presses = 0
        while (fieldText(tag).isNotEmpty()) {
            check(presses < MAX_CLEAR_PRESSES) { "$tag still held text after $presses backspaces" }
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DEL)
            compose.waitForIdle()
            presses++
        }
    }

    /** The field holds [text], typed over whatever the channel put there. */
    private fun replaceText(tag: String, text: String) {
        clearField(tag)
        type(text)
    }

    /** Back closes the keyboard, as a person does before reaching what it covers. */
    private fun closeKeyboard(scenario: ActivityScenario<MainActivity>) {
        if (!keyboardShown(scenario)) return
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        awaitNode("Back closes the keyboard") { !keyboardShown(scenario) }
    }

    private fun visibleAboveKeyboard(tag: String, scenario: ActivityScenario<MainActivity>): Boolean {
        val node = compose.onNode(hasTestTag(tag)).fetchSemanticsNode()
        val bottom = node.positionOnScreen.y + node.size.height
        return bottom <= (keyboardTop(scenario) ?: screen(scenario).second)
    }

    private fun screen(scenario: ActivityScenario<MainActivity>): Pair<Int, Int> {
        var size = 0 to 0
        scenario.onActivity { size = it.windowManager.currentWindowMetrics.bounds.let { b -> b.width() to b.height() } }
        return size
    }

    private fun keyboardShown(scenario: ActivityScenario<MainActivity>) = keyboardTop(scenario) != null

    /** Where the keyboard begins on the screen, or null while none is shown. */
    private fun keyboardTop(scenario: ActivityScenario<MainActivity>): Int? {
        var top: Int? = null
        scenario.onActivity { activity ->
            val decor = activity.window.decorView
            val insets = ViewCompat.getRootWindowInsets(decor) ?: return@onActivity
            if (!insets.isVisible(WindowInsetsCompat.Type.ime())) return@onActivity
            val origin = IntArray(2).also(decor::getLocationOnScreen)
            top = origin[1] + decor.height - insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
        }
        return top
    }

    private fun text(id: Int) = context.getString(id)

    private fun exists(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()

    private fun statusCards(): List<String> = compose.onAllNodes(SemanticsMatcher("a status card") {
        it.config.getOrElse(SemanticsProperties.TestTag) { "" }.startsWith("account.status.")
    }).fetchSemanticsNodes().map { it.config[SemanticsProperties.TestTag] }

    private fun cardSays(tag: String, title: Int) =
        compose.onAllNodes(hasText(text(title)) and hasAnyAncestor(hasTestTag(tag))).fetchSemanticsNodes().isNotEmpty()

    /** Closes the process's connection to the account and waits until it is closed: what a new process starts without. */
    private fun endProcessConnection() {
        val closed = java.util.concurrent.CountDownLatch(1)
        com.legitimateapps.dulcet.core.AndroidLibraryReader.closeCurrent { closed.countDown() }
        check(closed.await(60, java.util.concurrent.TimeUnit.SECONDS)) { "The library reader did not close" }
    }

    private fun saysOffline() = compose.onAllNodes(hasText(text(SharedR.string.library_reason_offline), substring = true))
        .fetchSemanticsNodes().isNotEmpty()

    private fun label(tag: String): String = compose.onNode(hasTestTag(tag)).fetchSemanticsNode().config
        .getOrElse(SemanticsProperties.Text) { emptyList() }.joinToString("") { it.text }

    // EditableText contains the visual transformation, including password masking.
    // Compare the actual input while still delivering every edit through native keyboard events.
    private fun fieldText(tag: String): String = checkNotNull(
        compose.onNode(hasTestTag(tag)).fetchSemanticsNode().config.getOrNull(SemanticsProperties.InputText)
    ) { "$tag must expose its input text" }.text

    private fun enabled(tag: String) = SemanticsProperties.Disabled !in compose.onNode(hasTestTag(tag)).fetchSemanticsNode().config

    private fun toggle(tag: String) = compose.onNode(hasTestTag(tag)).fetchSemanticsNode().config
        .getOrNull(SemanticsProperties.ToggleableState)

    private fun focused(tag: String) = compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes()
        .any { it.config.getOrElse(SemanticsProperties.Focused) { false } }

    private fun awaitNode(what: String, timeoutMillis: Long = 30_000, condition: () -> Boolean) =
        compose.waitUntil(what, timeoutMillis) { runCatching(condition).getOrDefault(false) }

    private companion object {
        const val WRONG_PASSWORD = "not-the-password"

        /** A bound, never an expectation: clearing re-reads the field, so this only ends a stuck loop. */
        const val MAX_CLEAR_PRESSES = 256

        /** Long enough for a held request, released, to be answered by the local server. */
        const val SETTLE_MILLIS = 3_000L
    }
}
