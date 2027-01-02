package com.legitimateapps.dulcet

import androidx.compose.runtime.saveable.rememberSaveable
import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.legitimateapps.dulcet.core.AccountConnectionRequest
import com.legitimateapps.dulcet.core.AndroidOwnDevice
import com.legitimateapps.dulcet.join.HelpingHere
import com.legitimateapps.dulcet.join.JoinArrival
import com.legitimateapps.dulcet.join.JoinDevice
import com.legitimateapps.dulcet.join.JoinHelping
import com.legitimateapps.dulcet.join.JoinKind
import com.legitimateapps.dulcet.join.JoinLink
import com.legitimateapps.dulcet.join.JoinNewPhone
import com.legitimateapps.dulcet.join.JoinSecret
import com.legitimateapps.dulcet.join.JoinSession
import com.legitimateapps.dulcet.join.JoinTicket
import com.legitimateapps.dulcet.join.NewDeviceHere
import com.legitimateapps.dulcet.join.NewDevices
import com.legitimateapps.dulcet.join.OwnDevices
import com.legitimateapps.dulcet.join.here
import com.legitimateapps.dulcet.join.isGood
import com.legitimateapps.dulcet.join.joinEndedWords
import com.legitimateapps.dulcet.join.joinKind
import com.legitimateapps.dulcet.join.lines
import com.legitimateapps.dulcet.join.needsSignIn
import com.legitimateapps.dulcet.join.title
import com.legitimateapps.dulcet.join.words
import com.legitimateapps.dulcet.shared.R as SharedR
import com.legitimateapps.dulcet.ui.DulcetIcons
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** Getting this phone in, and letting others in. It outlives a turned phone, and whoever was said yes to outlives the page. */
internal class JoinViewModel(application: Application) : AndroidViewModel(application) {
    /** What has to be said when no page is there to say it. */
    val notice = MutableStateFlow<String?>(null)

    /** What a link brought, until the page that wants it is there. */
    val link = MutableStateFlow<JoinLink?>(null)
    var song by mutableStateOf<SongLink?>(null)

    val helping = HelpingHere(application, viewModelScope) { notice.value = it }

    /** Others that were let in elsewhere as the person signed in here. */
    val newDevices = NewDevices(application)

    init {
        viewModelScope.launch { helping.helping.step.collect { if (it is JoinHelping.Step.Ended && it.outcome == JoinSession.Outcome.SIGNED_IN) it.by?.let(newDevices::letInAs) } }
    }

    /** This phone as a new device, from opening its page until that is left. */
    var newDevice by mutableStateOf<NewDeviceHere?>(null)
        private set
    var picked by mutableStateOf<JoinNewPhone.Helper?>(null)
        private set
    val typed = Channel<JoinSecret>(1)
    private var waiting: Job? = null
    private var joining: Job? = null

    fun startWaiting() {
        val here = newDevice ?: NewDeviceHere(getApplication()).also { newDevice = it }
        if (waiting == null) waiting = viewModelScope.launch { here.wait() }
    }

    fun stopWaiting() {
        waiting?.cancel()
        waiting = null
    }

    fun pick(helper: JoinNewPhone.Helper) {
        val here = newDevice ?: return
        picked = helper
        joining = viewModelScope.launch { here.phone.join(helper, typed) }
    }

    fun unpick() {
        joining?.cancel()
        joining = null
        picked = null
    }

    fun closeNew() {
        unpick()
        stopWaiting()
        newDevice = null
    }
}

/** Null in tests of the pages around it. */
internal val LocalJoining = staticCompositionLocalOf<JoinViewModel?> { null }

// ---- Parts ----------------------------------------------------------------------------------------------

internal val JoinKind.icon get() = when (this) {
    JoinKind.PHONE -> DulcetIcons.Phone
    JoinKind.TABLET -> DulcetIcons.Tablet
    JoinKind.TV -> DulcetIcons.Tv
    JoinKind.COMPUTER -> DulcetIcons.Computer
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun JoinPageFrame(title: String, tag: String, back: (() -> Unit)?, content: @Composable ColumnScope.() -> Unit) {
    Scaffold(
        modifier = Modifier.testTag(tag),
        topBar = {
            TopAppBar(title = { Text(title) }, navigationIcon = {
                if (back != null) IconButton(back, Modifier.testTag("$tag.back")) {
                    Icon(DulcetIcons.ArrowBack, stringResource(R.string.action_back))
                }
            })
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).imePadding(), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = DulcetSizes.joinPage).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(horizontal = DulcetSpacing.pageGutter, vertical = DulcetSpacing.l),
                verticalArrangement = Arrangement.spacedBy(DulcetSpacing.l),
                content = content,
            )
        }
    }
}

@Composable
private fun JoinHeading(text: String) = Text(text,
    Modifier.fillMaxWidth().semantics { heading(); liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.headlineSmall)

@Composable
private fun JoinNote(text: String, problem: Boolean = false) = Text(text,
    Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyLarge,
    color = if (problem) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun JoinButton(text: String, tag: String, main: Boolean, onClick: () -> Unit) {
    val modifier = Modifier.fillMaxWidth().heightIn(min = DulcetSizes.touchTarget).testTag(tag)
    if (main) Button(onClick, modifier) { Text(text) } else OutlinedButton(onClick, modifier) { Text(text) }
}

@Composable
private fun JoinWaiting() = Box(Modifier.fillMaxWidth().padding(DulcetSpacing.s), contentAlignment = Alignment.Center) {
    CircularProgressIndicator(Modifier.size(28.dp)) // design-token: allow the size between a button's and a page's
}

/** A search that says more once it has found nothing for a while. */
@Composable
private fun JoinSearching(line: String, nothing: String) {
    var long by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(10_000)
        long = true
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(DulcetSpacing.m), verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(DulcetSizes.progressIndicator), strokeWidth = 2.dp) // design-token: allow progress indicator stroke
        Text(line, style = MaterialTheme.typography.bodyLarge)
    }
    if (long) JoinNote(nothing)
}

/** Somebody looks from one screen to another: neither goes dark meanwhile. */
@Composable
private fun StaysOn(on: Boolean = true) {
    val view = LocalView.current
    DisposableEffect(view, on) {
        view.keepScreenOn = on
        onDispose { view.keepScreenOn = false }
    }
}

/** Runs [start] while the page is on screen. A turned phone is still the same visit. */
@Composable
private fun OnScreen(start: () -> Unit, stop: () -> Unit) {
    val activity = LocalContext.current as? Activity
    LifecycleStartEffect(Unit) {
        start()
        onStopOrDispose { if (activity?.isChangingConfigurations != true) stop() }
    }
}

/** Six places over one field. [question] is what it answers, null while nothing can be typed; every new one starts empty. */
@Composable
internal fun JoinCodeField(question: Any?, onCode: (JoinSecret) -> Unit) {
    var digits by remember(question) { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val spoken = stringResource(SharedR.string.join_code_field)
    val keyboard = LocalSoftwareKeyboardController.current
    val colors = MaterialTheme.colorScheme
    LaunchedEffect(question) {
        if (question == null) return@LaunchedEffect
        focus.requestFocus()
        // The field takes the keyboard only once it has been drawn.
        withFrameNanos {}
        keyboard?.show()
    }
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        BasicTextField(
            value = digits,
            onValueChange = { new ->
                val plain = new.mapNotNull { it.digitToIntOrNull() }.take(6).joinToString("")
                if (question != null && plain != digits) {
                    digits = plain
                    JoinSecret.typed(plain)?.let(onCode)
                }
            },
            modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("join.code").semantics { contentDescription = spoken },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, autoCorrectEnabled = false),
            singleLine = true,
            cursorBrush = SolidColor(Color.Transparent),
            decorationBox = {
                Row(Modifier.fillMaxWidth().alpha(if (question == null) 0.5f else 1f), horizontalArrangement = Arrangement.spacedBy(DulcetSpacing.s)) {
                    repeat(6) { place ->
                        val next = question != null && place == digits.length
                        Box(
                            Modifier.weight(1f, fill = false).widthIn(max = DulcetSizes.rowArt).fillMaxWidth().heightIn(min = 60.dp) // design-token: allow a code place
                                .background(colors.surfaceContainerHigh, MaterialTheme.shapes.small)
                                .border(if (next) 2.dp else 1.dp, if (next) colors.primary else colors.outline, MaterialTheme.shapes.small), // design-token: allow a code place's edge
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(digits.getOrNull(place)?.toString().orEmpty(), style = MaterialTheme.typography.headlineMedium,
                                fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                        }
                    }
                }
            },
        )
    }
}

@Composable
private fun JoinDeviceRow(device: JoinDevice, trailing: String?, tag: String, onClick: () -> Unit) {
    val context = LocalContext.current
    androidx.compose.material3.Surface(onClick = onClick, shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.fillMaxWidth().testTag(tag)) {
        Row(Modifier.heightIn(min = 64.dp).padding(horizontal = DulcetSpacing.l, vertical = DulcetSpacing.m), // design-token: allow a one-line card's height
            horizontalArrangement = Arrangement.spacedBy(DulcetSpacing.l), verticalAlignment = Alignment.CenterVertically) {
            Icon(device.kind.icon, null, Modifier.size(DulcetSizes.icon))
            Text(device.title(context), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            if (trailing != null) Text(trailing, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
            else Icon(DulcetIcons.ChevronRight, null, Modifier.size(DulcetSizes.icon))
        }
    }
}

// ---- This phone wants in --------------------------------------------------------------------------------

/** On the sign-in page, above the fields: nothing to type but a code. */
@Composable
internal fun JoinEntry(enabled: Boolean, onOpen: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(DulcetSpacing.s)) {
        OutlinedButton(onOpen, Modifier.fillMaxWidth().heightIn(min = DulcetSizes.touchTarget).testTag("account.join"), enabled = enabled) {
            Text(stringResource(SharedR.string.join_title))
        }
        Text(stringResource(SharedR.string.join_note), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * "Sign in with another device": the signed-in devices at home that have "Add a device" open, and then the code of the one that was picked.
 * [onSignedIn] gets an account with this phone's own key, [onPassword] one that only lacks the password.
 */
@Composable
internal fun JoinPage(model: JoinViewModel, onSignedIn: (JoinArrival.SignedIn) -> Unit, onPassword: (AccountConnectionRequest) -> Unit, back: () -> Unit) {
    val leave = {
        model.closeNew()
        back()
    }
    OnScreen(model::startWaiting, model::stopWaiting)
    StaysOn()
    val here = model.newDevice ?: return
    val step by here.phone.step.collectAsStateWithLifecycle()
    val cards by here.phone.cards.collectAsStateWithLifecycle()
    val picked = model.picked
    val arrival = (step as? JoinNewPhone.Step.Ended)?.arrival
    LaunchedEffect(arrival) {
        if (arrival is JoinArrival.SignedIn) {
            leave()
            onSignedIn(arrival)
        }
    }
    BackHandler { if (picked != null) model.unpick() else leave() }
    if (arrival is JoinArrival.Password) {
        AlertDialog(
            onDismissRequest = leave,
            modifier = Modifier.testTag("join.server"),
            title = { Text(stringResource(SharedR.string.join_your_server)) },
            text = { Text(arrival.request.serverUrl) },
            confirmButton = { TextButton({ leave(); onPassword(arrival.request) }, Modifier.testTag("join.server.yes")) { Text(stringResource(SharedR.string.join_your_server_yes)) } },
            dismissButton = { TextButton(leave, Modifier.testTag("join.server.no")) { Text(stringResource(SharedR.string.join_no)) } },
        )
    }
    JoinPageFrame(stringResource(SharedR.string.join_title), "join", if (picked != null) model::unpick else leave) {
        if (picked != null) {
            JoinTypeCode(step, picked.device, here.me, model)
        } else {
            JoinNote(stringResource(SharedR.string.join_open))
            cards.forEach { one -> JoinDeviceRow(one.device, stringResource(SharedR.string.join_get_code), "join.helper") { model.pick(one) } }
            if (cards.isEmpty()) JoinSearching(stringResource(SharedR.string.join_looking), stringResource(SharedR.string.join_nothing))
        }
    }
}

@Composable
private fun JoinTypeCode(step: JoinNewPhone.Step, helper: JoinDevice, me: JoinDevice, model: JoinViewModel) {
    val context = LocalContext.current
    val name = helper.title(context)
    val ended = when (step) {
        JoinNewPhone.Step.TooManyTries -> stringResource(SharedR.string.join_too_many_tries)
        is JoinNewPhone.Step.Ended -> joinEndedWords(context, step.arrival, me, name)
        else -> null
    }
    if (step == JoinNewPhone.Step.NoCode) {
        JoinHeading(stringResource(SharedR.string.join_no_code, name))
        JoinNote(stringResource(SharedR.string.join_no_code_body))
        JoinWaiting()
        return
    }
    JoinHeading(stringResource(SharedR.string.join_enter, name))
    if (ended != null) {
        JoinNote(ended, problem = true)
        JoinButton(stringResource(SharedR.string.join_back), "join.again", main = true, onClick = model::unpick)
        return
    }
    val typing = step as? JoinNewPhone.Step.Typing
    JoinCodeField(typing) { model.typed.trySend(it) }
    when (typing?.wrong) {
        JoinSession.Answer.WRONG -> JoinNote(stringResource(SharedR.string.join_wrong), problem = true)
        JoinSession.Answer.WRONG_NEW_CODE -> JoinNote(stringResource(SharedR.string.join_wrong_new), problem = true)
        else -> Unit
    }
    // On a television the code is the yes; everywhere else somebody is asked.
    if (step == JoinNewPhone.Step.SigningIn && helper.kind != JoinKind.TV) JoinNote(stringResource(SharedR.string.join_now_let_in, name))
    if (typing == null) JoinWaiting()
    if (typing?.twin == true) JoinNote(stringResource(SharedR.string.join_twin))
}

// ---- This phone lets others in --------------------------------------------------------------------------

/** Account → Add a device: scan the new screen, pick it from the list, or read a new phone the code from here. */
@Composable
internal fun AddDevicePage(model: JoinViewModel, back: () -> Unit) {
    val context = LocalContext.current
    val here = model.helping
    val helping = here.helping
    val step by helping.step.collectAsStateWithLifecycle()
    val found by helping.found.collectAsStateWithLifecycle()
    val givesKeys by helping.givesKeys.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var fresh by rememberSaveable { mutableStateOf(true) }
    LaunchedEffect(helping) {
        if (fresh) helping.opened()
        fresh = false
    }
    OnScreen(here::start, here::stop)
    val link by model.link.collectAsStateWithLifecycle()
    LaunchedEffect(link) {
        val code = (link as? JoinLink.NewDevice ?: return@LaunchedEffect).code
        model.link.value = null
        if (code != null) scope.launch { here.read(code) }
    }
    // While somebody opens Dulcet on the new device, and whenever there is a code to read.
    var early by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        delay(120_000)
        early = false
    }
    StaysOn(early || step is JoinHelping.Step.Showing || step is JoinHelping.Step.Typing)
    // After the yes nothing takes it back, so Back leaves the page and it is told how it ended.
    val stepBack = when {
        // Somebody is in: that was it, and this page has nothing left to go back to.
        step == JoinHelping.Step.Looking || step.isGood || step.needsSignIn || helping.handingOver -> back
        step is JoinHelping.Step.Showing -> helping::sendAway
        else -> helping::back
    }
    BackHandler(onBack = stepBack)
    JoinPageFrame(stringResource(SharedR.string.join_add), "devices.add", stepBack) {
        when (val now = step) {
            JoinHelping.Step.Looking -> {
                JoinNote(stringResource(SharedR.string.join_add_open))
                if (hasCamera(context)) JoinScanner { text -> if (JoinTicket.isOurs(text)) scope.launch { here.scan(text) } }
                if (found.isEmpty()) JoinSearching(stringResource(SharedR.string.join_add_looking), stringResource(SharedR.string.join_add_nothing))
                else {
                    Text(stringResource(SharedR.string.join_add_found), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                    found.forEach { one -> JoinDeviceRow(one.device, null, "devices.add.found") { helping.pick(one) } }
                    if (found.distinctBy { it.device }.size < found.size) JoinNote(stringResource(SharedR.string.join_twins))
                }
            }
            is JoinHelping.Step.Showing -> {
                JoinHeading(stringResource(SharedR.string.join_add_wants, now.device.title(context)))
                val spoken = stringResource(SharedR.string.join_code_spoken, now.code.toList().joinToString(" "))
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Text("${now.code.take(3)} ${now.code.drop(3)}",
                        Modifier.fillMaxWidth().testTag("devices.add.code").semantics { contentDescription = spoken; liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.displayLarge, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                }
                JoinNote(stringResource(SharedR.string.join_add_type_there))
                JoinButton(stringResource(SharedR.string.join_add_not_now), "devices.add.notnow", main = false, onClick = helping::sendAway)
            }
            is JoinHelping.Step.Typing -> {
                JoinHeading(stringResource(SharedR.string.join_enter, now.new.device.title(context)))
                JoinCodeField(now, helping::enter)
                if (now.again) JoinNote(stringResource(SharedR.string.join_wrong), problem = true)
            }
            is JoinHelping.Step.Asking -> {
                JoinHeading(stringResource(SharedR.string.join_add_question, now.name.ifBlank { now.kind.title(context) }))
                JoinNote(stringResource(if (givesKeys == false) SharedR.string.join_add_ask_password else SharedR.string.join_add_ask_keys))
                JoinButton(stringResource(SharedR.string.join_add_let_in), "devices.add.letin", main = true) { helping.say(true) }
                JoinButton(stringResource(SharedR.string.join_add_not_now), "devices.add.notnow", main = false) { helping.say(false) }
            }
            JoinHelping.Step.Working -> JoinWaiting()
            is JoinHelping.Step.Ended, is JoinHelping.Step.Failed -> {
                val said = now.words(context).orEmpty()
                if (now.isGood) JoinHeading(said) else JoinNote(said, problem = true)
                val signIn = LocalAccountActions.current?.signInAgain?.takeIf { now.needsSignIn }
                JoinButton(stringResource(when {
                    signIn != null -> SharedR.string.library_sign_in_again
                    now.isGood -> SharedR.string.join_add_another
                    else -> SharedR.string.devices_try_again
                }), "devices.add.again", main = !now.isGood, onClick = signIn ?: helping::back)
            }
        }
    }
}

private enum class Camera { Ask, On, Refused, Broken }

/** Android asks for the camera only once somebody wants to scan. After that the picture is there as soon as the page is. */
@Composable
private fun JoinScanner(onText: (String) -> Unit) {
    val context = LocalContext.current
    fun allowed() = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    var camera by remember { mutableStateOf(if (allowed()) Camera.On else Camera.Ask) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { camera = if (it) Camera.On else Camera.Refused }
    // Back from the system's settings, or from the app that had the camera.
    LifecycleResumeEffect(Unit) {
        if (camera == Camera.Broken || (camera == Camera.Refused && allowed())) camera = Camera.On
        onPauseOrDispose {}
    }
    when (camera) {
        Camera.Ask -> JoinButton(stringResource(SharedR.string.join_add_scan), "devices.add.scan", main = true) { ask.launch(Manifest.permission.CAMERA) }
        Camera.On -> {
            val spoken = stringResource(SharedR.string.join_add_camera)
            // All of it is in sight on a phone on its side too, with the start of the list.
            val most = minOf(DulcetSizes.joinCamera, LocalConfiguration.current.screenHeightDp.dp * 3 / 5)
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                QrCamera(Modifier.widthIn(max = most).fillMaxWidth().aspectRatio(1f).clip(MaterialTheme.shapes.large)
                    .testTag("devices.add.camera").semantics { contentDescription = spoken }, onBroken = { camera = Camera.Broken }, onText)
            }
        }
        Camera.Refused -> {
            JoinNote(stringResource(SharedR.string.join_add_camera_off))
            JoinButton(stringResource(SharedR.string.join_add_camera_settings), "devices.add.settings", main = false) {
                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
            }
        }
        Camera.Broken -> JoinNote(stringResource(SharedR.string.join_add_camera_broken))
    }
}

// ---- The devices that were let in -----------------------------------------------------------------------

/** Account → Devices. Taking this very device off the list is signing out, and [onSignOut] asks that itself. */
@Composable
internal fun DevicesPage(onSignOut: () -> Unit, back: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val devices = remember { OwnDevices(context, scope) }
    val state by devices.state.collectAsStateWithLifecycle()
    var removing by remember { mutableStateOf<AndroidOwnDevice?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(devices) { devices.load() }
    BackHandler(onBack = back)
    removing?.let { device ->
        DulcetDialog(
            title = stringResource(SharedR.string.devices_remove_question, device.title(context)),
            onDismiss = { removing = null },
            confirmLabel = stringResource(SharedR.string.devices_remove),
            onConfirm = {
                removing = null
                devices.remove(device) { failed = true }
            },
            dismissLabel = stringResource(R.string.cancel),
            confirmTag = "devices.remove.confirm", dismissTag = "devices.remove.cancel", destructive = true,
        ) { Text(stringResource(SharedR.string.devices_remove_body)) }
    }
    JoinPageFrame(stringResource(SharedR.string.devices_title), "devices", back) {
        if (failed) JoinNote(stringResource(SharedR.string.devices_remove_failed), problem = true)
        when (val now = state) {
            OwnDevices.State.Loading -> JoinWaiting()
            OwnDevices.State.Failed -> {
                JoinNote(stringResource(SharedR.string.devices_failed))
                JoinButton(stringResource(SharedR.string.devices_try_again), "devices.retry", main = false, onClick = devices::load)
            }
            is OwnDevices.State.Loaded -> {
                if (now.devices.isEmpty()) JoinNote(stringResource(SharedR.string.devices_none))
                now.devices.forEach { device ->
                    Row(Modifier.fillMaxWidth().testTag("devices.row"), horizontalArrangement = Arrangement.spacedBy(DulcetSpacing.l), verticalAlignment = Alignment.CenterVertically) {
                        Icon(device.joinKind.icon, null, Modifier.size(DulcetSizes.icon))
                        Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
                            Text(device.title(context), style = MaterialTheme.typography.bodyLarge)
                            device.lines(context).forEach { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        }
                        val remove = stringResource(SharedR.string.devices_remove)
                        TextButton({ failed = false; if (device.isThisOne) onSignOut() else removing = device }, Modifier.semantics { contentDescription = "$remove, ${device.title(context)}" }) {
                            Text(remove, color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
                JoinNote(stringResource(SharedR.string.devices_note))
            }
        }
    }
}

