package com.legitimateapps.dulcet.tv

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.OutlinedButton
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import com.legitimateapps.dulcet.core.AccountConnectionRequest
import com.legitimateapps.dulcet.core.AndroidOwnDevice
import com.legitimateapps.dulcet.core.StreamingFind
import com.legitimateapps.dulcet.join.JoinArrival
import com.legitimateapps.dulcet.join.JoinHelping
import com.legitimateapps.dulcet.join.JoinKind
import com.legitimateapps.dulcet.join.JoinNewDevice
import com.legitimateapps.dulcet.join.JoinSquare
import com.legitimateapps.dulcet.join.NewDeviceHere
import com.legitimateapps.dulcet.join.OwnDevices
import com.legitimateapps.dulcet.join.here
import com.legitimateapps.dulcet.join.isGood
import com.legitimateapps.dulcet.join.joinEndedWords
import com.legitimateapps.dulcet.join.joinKind
import com.legitimateapps.dulcet.join.lines
import com.legitimateapps.dulcet.join.needsSignIn
import com.legitimateapps.dulcet.join.serverInstance
import com.legitimateapps.dulcet.join.servicesLink
import com.legitimateapps.dulcet.join.title
import com.legitimateapps.dulcet.join.words
import com.legitimateapps.dulcet.library.StreamingProblem
import com.legitimateapps.dulcet.library.StreamingServicesSession
import com.legitimateapps.dulcet.search.SearchAccount
import com.legitimateapps.dulcet.shared.R as SharedR
import com.legitimateapps.dulcet.ui.ArtworkEntity
import com.legitimateapps.dulcet.ui.DulcetIcons
import com.legitimateapps.dulcet.ui.serviceNames
import com.legitimateapps.dulcet.ui.streamingServiceName
import kotlinx.coroutines.delay

/** Three and three, read out one by one. */
@Composable
private fun TvJoinDigits(digits: String, style: TextStyle, modifier: Modifier = Modifier) {
    val spoken = stringResource(SharedR.string.join_code_spoken, digits.toList().joinToString(" "))
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Text("${digits.take(3)} ${digits.drop(3)}", modifier.testTag("tv.join.digits").semantics { contentDescription = spoken },
            style = style, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

/**
 * Beside the fields of the sign-in page: a signed-in phone scans the square or types the code, and typing an address with the remote is
 * spared. Nothing until somebody could come in with it, and nothing the remote stops on. [onSignedIn] gets an account with this
 * television's own key, [onPassword] one that only lacks the password.
 */
@Composable
internal fun TvJoinPanel(onSignedIn: (JoinArrival.SignedIn) -> Unit, onPassword: (AccountConnectionRequest) -> Unit, connecting: Boolean, modifier: Modifier = Modifier,
    newCode: FocusRequester = remember { FocusRequester() }, onNewCode: (Boolean) -> Unit = {}) {
    val context = LocalContext.current
    val here = remember { NewDeviceHere(context) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(here) { lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { here.wait() } }
    // Still on this page after trying: that sign-in didn't work out, and the next code comes up.
    LaunchedEffect(connecting) { if (!connecting) here.television.again() }
    val step by here.television.step.collectAsStateWithLifecycle()
    val shown by here.television.shown.collectAsStateWithLifecycle()
    val signedIn by rememberUpdatedState(onSignedIn)
    val password by rememberUpdatedState(onPassword)
    LaunchedEffect(step) {
        when (val arrival = (step as? JoinNewDevice.Step.Ended)?.arrival) {
            is JoinArrival.SignedIn -> signedIn(arrival)
            is JoinArrival.Password -> password(arrival.request)
            else -> Unit
        }
    }
    val ended = (step as? JoinNewDevice.Step.Ended)?.let { joinEndedWords(context, it.arrival, here.me, there = null) }
    TvJoinPanelContent(shown, step == JoinNewDevice.Step.SigningIn, ended, here.me.kind.here(context), here.television::newCode, modifier, newCode, onNewCode)
}

@Composable
internal fun TvJoinPanelContent(shown: JoinNewDevice.Shown?, signingIn: Boolean, ended: String?, here: String, newCode: () -> Unit, modifier: Modifier = Modifier,
    focus: FocusRequester = remember { FocusRequester() }, onNewCode: (Boolean) -> Unit = {}) {
    if (shown == null && !signingIn) return
    val colors = MaterialTheme.colorScheme
    Column(modifier.testTag("tv.join.panel"), verticalArrangement = Arrangement.spacedBy(TvSpacing.m)) {
        Text(stringResource(if (signingIn) SharedR.string.join_continue_there else SharedR.string.join_panel_title),
            Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(
            if (signingIn) stringResource(SharedR.string.join_asks_there, here) else ended ?: stringResource(SharedR.string.join_panel_body),
            Modifier.semantics { if (signingIn || ended != null) liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodyMedium, color = if (ended != null && !signingIn) colors.error else colors.onSurfaceVariant,
        )
        if (shown != null && !signingIn) {
            // The digits first: with large text the page may end inside the square, and nothing here takes the remote down to it.
            shown.code?.let { TvJoinDigits(it, MaterialTheme.typography.headlineLarge) }
                ?: run {
                    // The fields beside it send the remote here themselves: by its place on the screen Left would find the switch below them.
                    DisposableEffect(focus) { onNewCode(true); onDispose { onNewCode(false) } }
                    OutlinedButton(newCode, Modifier.focusRequester(focus).testTag("tv.join.newCode")) { Text(stringResource(SharedR.string.join_new_code)) }
                }
            JoinSquare(shown.ticket, TV_JOIN_SQUARE)
        }
    }
}

@Composable
internal fun TvServiceCovers(account: SearchAccount?, songs: List<StreamingFind>, size: Int) {
    if (songs.isEmpty()) return
    Row(Modifier.clearAndSetSemantics {}, horizontalArrangement = Arrangement.spacedBy(-size.dp / 3)) {
        songs.take(3).forEach { TvArtwork(account, it.coverArt, size, ArtworkEntity.Song) }
    }
}

@Composable
internal fun TvConnectService(account: SearchAccount, services: StreamingServicesSession, songs: List<StreamingFind>, leave: () -> Unit) {
    val state by services.state.collectAsStateWithLifecycle()
    var phone by remember(services) { mutableStateOf(false) }
    var last by remember(services) { mutableStateOf<String?>(null) }
    val scroll = rememberScrollState()
    val step = state.step
    val app = stringResource(R.string.phone_link_scheme)
    val address = step?.shortUrl
    val cookies = step?.fields?.any { it.cookie != null } == true
    val service = state.connecting
    val problem = state.problem
    val retry = last?.takeIf { it.isNotEmpty() }
    val back = {
        if (phone || services.state.value.connecting != null || services.state.value.problem != null) {
            services.cancel()
            phone = false
        } else leave()
    }
    DisposableEffect(services) { onDispose { services.cancel() } }
    val arrivals = remember(services) { state.arrivals }
    LaunchedEffect(state.arrivals) { if (state.arrivals > arrivals) leave() }
    Dialog(onDismissRequest = back, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        KeepScreenOn()
        Surface(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().testTag("tv.services.square").padding(horizontal = TV_PAGE_GUTTER, vertical = TV_SAFE_VERTICAL),
                contentAlignment = Alignment.Center) {
                when {
                    phone -> {
                        val context = LocalContext.current
                        val lifecycle = LocalLifecycleOwner.current.lifecycle
                        var server by remember(account) { mutableStateOf<String?>(null) }
                        LaunchedEffect(account) { server = serverInstance(context, account.providerInstanceId) }
                        LaunchedEffect(services, lifecycle) {
                            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                                while (true) { services.refreshed(); delay(4_000) }
                            }
                        }
                        val link = server?.let { servicesLink(app, it, state.person, state.personName) }
                        TvServiceSquare(link, title = null, phone = true) {
                            serviceNames(state.available, 3, account.providerInstanceId)?.let {
                                Text(it, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            TvServiceCancel(back)
                        }
                    }
                    problem != null && retry != null -> {
                        val focus = remember { FocusRequester() }
                        FocusWhenWindowFocused(focus)
                        Column(Modifier.widthIn(max = TV_JOIN_TEXT), verticalArrangement = Arrangement.spacedBy(TvSpacing.l)) {
                            TvServiceTitle(account, retry, state.kinds[retry])
                            Text(when (problem) {
                                StreamingProblem.Unreachable -> stringResource(SharedR.string.library_server_unreachable)
                                is StreamingProblem.Refused -> problem.reason ?: stringResource(R.string.tv_services_failed)
                            }, style = MaterialTheme.typography.bodyLarge)
                            OutlinedButton({ services.connect(retry, app) }, Modifier.focusRequester(focus)) {
                                Text(stringResource(SharedR.string.devices_try_again))
                            }
                        }
                    }
                    service == null -> {
                        LaunchedEffect(services) { services.opened() }
                        TvServiceChoices(account, state, songs, scroll, last, onPhone = { last = ""; phone = true }) {
                            last = it
                            services.connect(it, app)
                        }
                    }
                    step != null && !address.isNullOrBlank() -> {
                        val kind = state.kinds[service]
                        val title = (step.personName ?: state.personName)?.let {
                            stringResource(R.string.tv_services_for, kind?.name ?: streamingServiceName(service), it)
                        }
                        TvServiceSquare(address, title, step.code, homeOnly = step.homeOnly) {
                            if (step.type == "form" && !cookies) {
                                TvServiceForm(services, step, state.sending, kind?.name ?: streamingServiceName(service))
                            } else {
                                TvServiceTitle(account, service, kind)
                                step.text?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
                                TvServiceCancel(back)
                            }
                        }
                    }
                    // Only the phone app can return the cookies of a sign-in page.
                    step?.type == "open" || cookies -> {
                        LaunchedEffect(step) { phone = true; services.cancel() }
                    }
                    step?.type == "form" -> TvServiceForm(services, step, state.sending, state.kinds[service]?.name ?: streamingServiceName(service))
                    else -> Column(Modifier.widthIn(max = TV_JOIN_TEXT), verticalArrangement = Arrangement.spacedBy(TvSpacing.l)) {
                        TvServiceTitle(account, service, state.kinds[service])
                        (step?.progress ?: step?.text ?: step?.title)?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
                        TvLoadingProgress("tv.services.wait")
                        TvServiceCancel(back)
                    }
                }
            }
        }
    }
}

/** Account → Add a device. A television only shows the code; being in front of it is the yes. */
@Composable
internal fun TvAddDeviceScreen(leave: () -> Unit) {
    EnterRoute()
    val here = LocalTvHelping.current ?: return
    var fresh by rememberSaveable { mutableStateOf(true) }
    LaunchedEffect(here) {
        if (fresh) here.helping.opened()
        fresh = false
    }
    val step by here.helping.step.collectAsStateWithLifecycle()
    LifecycleStartEffect(here) {
        here.start()
        onStopOrDispose { here.stop() }
    }
    KeepScreenOn()
    TvAddDeviceContent(step, here.helping::sendAway, here.helping::back, leave)
}

@Composable
private fun KeepScreenOn() {
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
}

@Composable
internal fun TvAddDeviceContent(step: JoinHelping.Step, sendAway: () -> Unit, back: () -> Unit, leave: () -> Unit) {
    val context = LocalContext.current
    TvSettingsPage("devices.add.surface") {
        item { TvPageHeader(stringResource(SharedR.string.join_add), listSpacing = TvSpacing.l) }
        item {
            Column(Modifier.tvInkColumn().widthIn(max = TV_JOIN_TEXT), verticalArrangement = Arrangement.spacedBy(TvSpacing.l)) {
                val said: @Composable (String) -> Unit = {
                    Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.headlineSmall)
                }
                val note: @Composable (String) -> Unit = {
                    Text(it, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                when (step) {
                    is JoinHelping.Step.Showing -> {
                        said(stringResource(SharedR.string.join_add_wants, step.device.title(context)))
                        TvJoinDigits(step.code, MaterialTheme.typography.displayLarge)
                        note(stringResource(SharedR.string.join_add_type_there))
                    }
                    is JoinHelping.Step.Ended, is JoinHelping.Step.Failed -> {
                        val words = step.words(context).orEmpty()
                        if (step.isGood) said(words)
                        else Text(words, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.error)
                    }
                    JoinHelping.Step.Working -> TvLoadingProgress("devices.add.working")
                    else -> {
                        note(stringResource(SharedR.string.join_add_open_tv))
                        note(stringResource(SharedR.string.join_add_looking))
                    }
                }
            }
        }
        // One row all the way through, whatever it says: the remote rests on it and never loses its place.
        item(key = "devices.add.action") {
            val over = step is JoinHelping.Step.Ended || step is JoinHelping.Step.Failed
            val signIn = LocalTvSignInAgain.current?.takeIf { step.needsSignIn }
            TvSettingRow(
                stringResource(when {
                    step is JoinHelping.Step.Showing -> SharedR.string.join_add_not_now
                    step.isGood -> SharedR.string.join_add_another
                    signIn != null -> SharedR.string.library_sign_in_again
                    over -> SharedR.string.devices_try_again
                    else -> SharedR.string.join_back
                }),
                "devices.add.action", default = true, withRoute = true,
                onClick = if (step is JoinHelping.Step.Showing) sendAway else signIn ?: if (over) back else leave,
            )
        }
    }
}

/** Account → Devices. Choosing one asks whether to take it out; [LocalTvAccountActions] signs this very one out. */
@Composable
internal fun TvDevicesScreen() {
    EnterRoute()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val devices = remember { OwnDevices(context, scope) }
    val state by devices.state.collectAsStateWithLifecycle()
    val actions = LocalTvAccountActions.current
    var removing by remember { mutableStateOf<AndroidOwnDevice?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(devices) { devices.load() }
    removing?.let { device ->
        TvConfirmDialog(
            tag = "devices.remove",
            title = stringResource(SharedR.string.devices_remove_question, device.title(context)),
            body = stringResource(SharedR.string.devices_remove_body),
            safeLabel = stringResource(R.string.tv_cancel), safeTag = "devices.remove.cancel",
            destructiveLabel = stringResource(SharedR.string.devices_remove), destructiveTag = "devices.remove.confirm",
            onSafe = { removing = null },
            onDestructive = {
                removing = null
                devices.remove(device) { failed = true }
            },
        )
    }
    TvSettingsPage("devices.surface") {
        item { TvPageHeader(stringResource(SharedR.string.devices_title), subtitle = stringResource(SharedR.string.devices_note), listSpacing = TvSpacing.l) }
        if (failed) item {
            Text(stringResource(SharedR.string.devices_remove_failed), Modifier.tvInkColumn().semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.error)
        }
        when (val now = state) {
            OwnDevices.State.Loading -> item { TvLoadingProgress("devices.loading") }
            OwnDevices.State.Failed -> item {
                TvNotice(stringResource(SharedR.string.devices_failed), "devices.failed", stringResource(SharedR.string.devices_try_again), "devices.retry", onAction = devices::load)
            }
            is OwnDevices.State.Loaded -> {
                if (now.devices.isEmpty()) item {
                    Text(stringResource(SharedR.string.devices_none), Modifier.tvInkColumn(), style = MaterialTheme.typography.bodyLarge)
                }
                now.devices.forEachIndexed { index, device ->
                    item(key = device.id) {
                        TvSettingRow(device.title(context), "devices.row.$index", supporting = device.lines(context).joinToString(" · "),
                            leading = { Icon(device.joinKind.tvIcon, null) }, default = index == 0) {
                            failed = false
                            if (device.isThisOne) actions?.requestSignOut?.invoke() else removing = device
                        }
                    }
                }
            }
        }
    }
}

private val JoinKind.tvIcon get() = when (this) {
    JoinKind.PHONE -> DulcetIcons.Phone
    JoinKind.TABLET -> DulcetIcons.Tablet
    JoinKind.TV -> DulcetIcons.Tv
    JoinKind.COMPUTER -> DulcetIcons.Computer
}

