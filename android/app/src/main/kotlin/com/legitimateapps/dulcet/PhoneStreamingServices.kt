package com.legitimateapps.dulcet

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import com.legitimateapps.dulcet.ui.streamingServiceName
import com.legitimateapps.dulcet.core.StreamingAnswer
import com.legitimateapps.dulcet.core.StreamingConnection
import com.legitimateapps.dulcet.core.StreamingField
import com.legitimateapps.dulcet.core.StreamingServiceKind
import com.legitimateapps.dulcet.core.StreamingStep
import com.legitimateapps.dulcet.library.StreamingProblem
import com.legitimateapps.dulcet.library.StreamingServicesSession
import com.legitimateapps.dulcet.search.SearchAccount
import com.legitimateapps.dulcet.shared.R as SharedR
import com.legitimateapps.dulcet.ui.DulcetIcons
import com.legitimateapps.dulcet.ui.details
import com.legitimateapps.dulcet.ui.rememberArtwork

/** Account, Streaming services: what Radio plays new songs from. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun StreamingServicesPage(services: StreamingServicesSession, account: SearchAccount, back: () -> Unit) {
    val state by services.state.collectAsState()
    LaunchedEffect(services) { services.refresh() }
    var leaving by remember { mutableStateOf<StreamingConnection?>(null) }
    fun name(service: String) = state.kinds[service]?.name ?: streamingServiceName(service)
    var query by remember(services) { mutableStateOf("") }
    val app = if (LocalContext.current.packageName.endsWith(".dev")) "dulcet-dev" else "dulcet"
    val scroll = rememberScrollState()
    val step = state.step
    if (step != null) {
        // Even the fields' own state must stay out of the activity bundle.
        CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
            StreamingStepPage(services, step, name(step.service), state.sending)
        }
        return
    }
    // Leaving the page while a service is still asked for its first step gives that up.
    val leave = { if (state.connecting != null) services.cancel(); back() }
    BackHandler(onBack = leave)
    val searchable = state.connections.size + state.offered.size + state.offeredBelow.size > 8
    val text = if (searchable) query.trim() else ""
    fun matches(id: String) = name(id).contains(text, ignoreCase = true)
    val connections = state.connections.filter { matches(it.service) }
    fun isOpen(id: String) = matches(id) && state.connections.none { it.own && it.service == id }
    val offers = state.offered.filter(::isOpen)
    val more = state.offeredBelow.filter(::isOpen)
    Scaffold(contentWindowInsets = WindowInsets(0), modifier = Modifier.testTag("account.streaming.page"), topBar = {
        Column {
            TopAppBar(title = { Text(stringResource(R.string.streaming_services)) }, navigationIcon = {
                IconButton(leave, Modifier.testTag("account.streaming.back")) { Icon(DulcetIcons.ArrowBack, stringResource(R.string.action_back)) }
            })
            if (searchable) {
                val focus = LocalFocusManager.current
                PhoneSearchField(query, { query = it }, { focus.clearFocus() }, "streaming.search",
                    hint = stringResource(R.string.search_title), avatar = false, windowInsets = WindowInsets(0))
            }
        }
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).imePadding().verticalScroll(scroll).navigationBarsPadding()) {
            if (text.isNotEmpty() && connections.isEmpty() && offers.isEmpty() && more.isEmpty()) {
                Text(stringResource(R.string.streaming_no_matches), Modifier.padding(DulcetSpacing.pageGutter), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            connections.forEachIndexed { index, connection ->
                ConnectedService(connection, name(connection.service), { ServiceIcon(connection.service, state.kinds[connection.service], account) }, busy = state.connecting != null, connecting = state.connecting == connection.service,
                    connect = { services.connect(connection.service, app) },
                    moveUp = if (text.isEmpty() && index > 0) { { services.move(index, index - 1) } } else null,
                    moveDown = if (text.isEmpty() && index < connections.lastIndex) { { services.move(index, index + 1) } } else null,
                    disconnect = if (connection.own) { { leaving = connection } } else null)
            }
            if (connections.isNotEmpty() && offers.isNotEmpty()) HorizontalDivider(Modifier.padding(vertical = DulcetSpacing.s))
            val offer: @Composable (String) -> Unit = { service ->
                val kind = state.kinds[service]
                SettingRow(title = name(service),
                    supporting = if (state.connections.any { it.service == service }) stringResource(SharedR.string.streaming_own_account)
                        else listOfNotNull(kind?.needs, if (kind?.tried == false) stringResource(R.string.streaming_untested) else null).ifEmpty { null }?.joinToString("\u00A0· "),
                    leading = { ServiceIcon(service, kind, account) }, tag = "streaming.offered.$service",
                    trailing = { ConnectButton(service, name(service), stringResource(R.string.connect), state.connecting == service, state.connecting == null) { services.connect(service, app) } })
            }
            offers.forEach { offer(it) }
            if (more.isNotEmpty()) {
                Text(stringResource(R.string.streaming_more), Modifier.padding(horizontal = DulcetSpacing.pageGutter, vertical = DulcetSpacing.s).semantics { heading() },
                    style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                more.forEach { offer(it) }
            }
        }
    }
    leaving?.let { connection ->
        AlertDialog(onDismissRequest = { leaving = null }, modifier = Modifier.testTag("streaming.disconnect.ask"),
            title = { Text(stringResource(R.string.streaming_disconnect_ask, name(connection.service))) },
            confirmButton = {
                TextButton({ leaving = null; services.disconnect(connection) }) { Text(stringResource(R.string.streaming_disconnect), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton({ leaving = null }) { Text(stringResource(R.string.cancel)) } })
    }
    state.problem?.let { problem ->
        AlertDialog(onDismissRequest = services::dismissProblem, modifier = Modifier.testTag("streaming.problem"),
            title = { Text(stringResource(R.string.streaming_not_connected)) },
            text = { Text(when (problem) {
                StreamingProblem.Unreachable -> stringResource(SharedR.string.library_server_unreachable)
                is StreamingProblem.Refused -> problem.reason ?: stringResource(R.string.streaming_refused)
            }) },
            confirmButton = { TextButton(services::dismissProblem) { Text(stringResource(R.string.playlist_edit_close)) } })
    }
}

@Composable
private fun ConnectButton(service: String, name: String, label: String, connecting: Boolean, enabled: Boolean, connect: () -> Unit) {
    if (connecting) CircularProgressIndicator(Modifier.size(DulcetSizes.icon), strokeWidth = DulcetPlayerSizes.miniProgressThickness)
    else {
        val spoken = "$label $name"
        FilledTonalButton(connect, Modifier.testTag("streaming.connect.$service").semantics { contentDescription = spoken }, enabled = enabled) { Text(label) }
    }
}

@Composable
private fun ConnectedService(connection: StreamingConnection, name: String, icon: @Composable () -> Unit, busy: Boolean, connecting: Boolean, connect: () -> Unit,
                             moveUp: (() -> Unit)?, moveDown: (() -> Unit)?, disconnect: (() -> Unit)?) {
    var menu by remember { mutableStateOf(false) }
    val detail = connection.details() + listOfNotNull(if (connection.working) stringResource(SharedR.string.streaming_connected) else null)
    SettingRow(title = name,
        supporting = detail.takeIf { it.isNotEmpty() }?.metadataLine(),
        leading = icon, tag = "streaming.connected.${connection.service}",
        trailing = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!connection.working && !connection.own) Text(stringResource(SharedR.string.streaming_not_working), color = MaterialTheme.colorScheme.error)
                if (!connection.working && connection.own) ConnectButton(connection.service, name, stringResource(SharedR.string.library_sign_in_again), connecting, !busy, connect)
                if (moveUp != null || moveDown != null || disconnect != null) Box(Modifier.trailingOptical()) {
                    IconButton({ menu = true }, Modifier.testTag("streaming.menu.${connection.service}")) {
                        Icon(DulcetIcons.MoreVert, stringResource(R.string.playlist_track_menu))
                    }
                    DropdownMenu(menu, { menu = false }) {
                        moveUp?.let { PhoneMenuItem({ Text(stringResource(SharedR.string.queue_move_up)) }, { menu = false; it() }, leadingIcon = { Icon(DulcetIcons.ArrowUp, null) }) }
                        moveDown?.let { PhoneMenuItem({ Text(stringResource(SharedR.string.queue_move_down)) }, { menu = false; it() }, leadingIcon = { Icon(DulcetIcons.ArrowDown, null) }) }
                        disconnect?.let {
                            PhoneMenuItem({ Text(stringResource(R.string.streaming_disconnect), color = MaterialTheme.colorScheme.error) }, { menu = false; it() },
                                Modifier.testTag("streaming.disconnect.${connection.service}"),
                                leadingIcon = { Icon(DulcetIcons.Close, null, tint = MaterialTheme.colorScheme.error) })
                        }
                    }
                }
            }
        })
}

/** The service's own mark on its own color: the server's, else the one this app has, else its first letter. */
@Composable
private fun ServiceIcon(service: String, kind: StreamingServiceKind?, account: SearchAccount) {
    val mark = when (service) {
        "apple_music" -> R.drawable.service_apple_music
        "spotify" -> R.drawable.service_spotify
        "tidal" -> R.drawable.service_tidal
        "ytmusic" -> R.drawable.service_ytmusic
        "deezer" -> R.drawable.service_deezer
        "qobuz" -> R.drawable.service_qobuz
        "soundcloud" -> R.drawable.service_soundcloud
        else -> null
    }
    val sent = rememberArtwork(account, kind?.symbol, 96, transparent = true)
    Box(Modifier.size(DulcetSizes.genreTile).background(DulcetServiceColors.of(service, kind?.color), MaterialTheme.shapes.small), contentAlignment = Alignment.Center) {
        if (sent != null) Icon(sent, null, Modifier.size(DulcetSizes.icon), tint = Color.White)
        else if (mark != null) Icon(painterResource(mark), null, Modifier.size(DulcetSizes.icon), tint = Color.White)
        else Text((kind?.name ?: streamingServiceName(service)).take(1), color = Color.White, style = MaterialTheme.typography.titleMedium)
    }
}

/** What a service asks before it is connected: a form, its page, or a moment's wait. Leaving it gives the sign-in up. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StreamingStepPage(services: StreamingServicesSession, step: StreamingStep, name: String, sending: Boolean) {
    BackHandler(onBack = services::cancel)
    val typed = services.typed
    val cookies = step.fields.mapNotNull { field -> field.cookie?.let { ServiceCookie(field.key, it, field.required, field.whole) } }
    val signInUrl = step.url?.takeIf { step.type == "form" && cookies.isNotEmpty() && it.startsWith("https://") }
    fun value(field: StreamingField) = typed[field.key] ?: field.text
    val complete = step.fields.all { !it.required || it.type == "note" || !value(it).isNullOrBlank() }
    Scaffold(contentWindowInsets = WindowInsets(0), modifier = Modifier.testTag("streaming.step"), topBar = {
        TopAppBar(title = { Text(name) }, navigationIcon = {
            IconButton(services::cancel, Modifier.testTag("streaming.step.cancel")) { Icon(DulcetIcons.Close, stringResource(R.string.cancel)) }
        }, actions = {
            if (step.type == "form" && signInUrl == null) TextButton({
                services.answer(step.fields.filter { it.type != "note" }.mapNotNull { field ->
                    value(field)?.let { StreamingAnswer(field.key, if (field.type == "text") it.trim() else if (field.type == "secret") it.trim('\n', '\r') else it, field.type == "switch") }
                })
            }, Modifier.testTag("streaming.step.send"), enabled = complete && !sending) {
                // One without anything to fill in is a page to read and agree to.
                Text(stringResource(if (step.fields.all { it.type == "note" }) R.string.streaming_continue else R.string.connect))
            }
        })
    }) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).navigationBarsPadding().imePadding(), contentAlignment = Alignment.Center) {
            when {
                sending || step.type == "wait" -> Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(DulcetSpacing.l)) {
                    CircularProgressIndicator()
                    step.progress?.let { Text(it, Modifier.padding(horizontal = DulcetSpacing.xl), textAlign = TextAlign.Center) }
                }
                signInUrl != null -> Column(Modifier.fillMaxSize()) {
                    (step.error ?: step.fields.firstNotNullOfOrNull { it.error })?.let { Text(it, Modifier.padding(DulcetSpacing.l), color = MaterialTheme.colorScheme.error) }
                    ServiceSignIn(signInUrl, cookies, Modifier.fillMaxSize()) { found ->
                        services.answer(found.map { StreamingAnswer(it.key, it.value) })
                    }
                }
                step.type == "open" -> StreamingOpen(services, step)
                else -> StreamingForm(step, ::value) { field, text -> typed[field.key] = text }
            }
        }
    }
}

/** The service's page, in a tab of the browser the person already uses; the server hears from it how it went. */
@Composable
private fun StreamingOpen(services: StreamingServicesSession, step: StreamingStep) {
    val context = LocalContext.current
    LaunchedEffect(services, step) {
        step.url?.let { if (services.shouldOpenBrowser(step)) openTab(context, it) }
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(DulcetSpacing.l)) {
        step.code?.let { code -> SelectionContainer { Text(code, Modifier.testTag("streaming.code"), style = MaterialTheme.typography.displaySmall, fontFamily = FontFamily.Monospace) } }
        step.text?.let { Text(it, Modifier.padding(horizontal = DulcetSpacing.xl), color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center) }
        step.url?.let { url -> Button({ openTab(context, url) }, Modifier.testTag("streaming.open")) { Text(stringResource(R.string.streaming_sign_in)) } }
    }
}

private fun openTab(context: Context, url: String) {
    val page = Uri.parse(url)
    if (page.scheme != "https" && page.scheme != "http") return
    // The extra is what makes a browser open it as a tab over this app; one that knows no tabs opens it as a page.
    val tab = Intent(Intent.ACTION_VIEW, page).addCategory(Intent.CATEGORY_BROWSABLE)
        .putExtras(Bundle().apply { putBinder("android.support.customtabs.extra.SESSION", null as IBinder?) })
    runCatching { context.startActivity(tab) }
}

@Composable
private fun StreamingForm(step: StreamingStep, value: (StreamingField) -> String?, type: (StreamingField, String) -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(DulcetSpacing.pageGutter), verticalArrangement = Arrangement.spacedBy(DulcetSpacing.l)) {
        step.title?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
        val (options, questions) = step.fields.partition { it.advanced && !it.required && it.error == null }
        questions.forEach { StreamingQuestion(it, value(it), type) }
        step.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        step.text?.let {
            if (step.fields.all { field -> field.type == "note" }) Text(it)
            else Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        if (options.isNotEmpty()) {
            var expanded by remember(step.fields) { mutableStateOf(false) }
            TextButton({ expanded = !expanded }) {
                Text(stringResource(R.string.streaming_more_options))
                Icon(if (expanded) DulcetIcons.ExpandMore else DulcetIcons.ChevronRight, null)
            }
            if (expanded) options.forEach { StreamingQuestion(it, value(it), type) }
        }
    }
}

@Composable
private fun StreamingQuestion(field: StreamingField, value: String?, type: (StreamingField, String) -> Unit) {
    val context = LocalContext.current
    val label = field.label ?: field.key
    val tag = Modifier.testTag("streaming.field.${field.key}")
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(DulcetSpacing.xs)) {
        when (field.type) {
            "note" -> Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant)
            "switch" -> Row(tag.fillMaxWidth().toggleable(value == "true", role = Role.Switch) { type(field, it.toString()) }, verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.weight(1f)); Switch(value == "true", null)
            }
            "choice" -> {
                Text(label, style = MaterialTheme.typography.labelLarge)
                field.options.forEach { option ->
                    Row(Modifier.fillMaxWidth().selectable(value == option.text, role = Role.RadioButton) { type(field, option.text) }.padding(vertical = DulcetSpacing.m),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(DulcetSpacing.m)) {
                        RadioButton(value == option.text, null); Text(option.title ?: option.text)
                    }
                }
            }
            else -> OutlinedTextField(value.orEmpty(), { type(field, it) }, tag.fillMaxWidth(), label = { Text(label) }, singleLine = true, isError = field.error != null,
                visualTransformation = if (field.type == "secret") PasswordVisualTransformation() else VisualTransformation.None,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false,
                    keyboardType = if (field.type == "secret") KeyboardType.Password else KeyboardType.Text))
        }
        field.help?.takeIf { it.isNotBlank() }?.let {
            Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        field.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        field.link?.let { link -> TextButton({ openTab(context, link) }) { Text(field.linkTitle ?: stringResource(R.string.streaming_help)) } }
    }
}
