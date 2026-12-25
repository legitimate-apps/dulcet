package com.legitimateapps.dulcet

import com.legitimateapps.dulcet.join.listsDevices
import com.legitimateapps.dulcet.join.JoinLink
import com.legitimateapps.dulcet.join.joinWorks
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.produceState
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.legitimateapps.dulcet.library.LibraryConnectionState
import com.legitimateapps.dulcet.library.LibrarySession
import com.legitimateapps.dulcet.library.StreamingServicesSession
import com.legitimateapps.dulcet.shared.R as SharedR
import com.legitimateapps.dulcet.ui.DulcetIcons

/**
 * The phone's Account page: identity, the saved servers with the active one checked, and the
 * entries to the Playback and Downloads & storage pages, with Sign out last (spec §14.7's dialogs
 * stay untouched). A pushed page, not a dialog. [back] pops the route; a sub-page's Back returns
 * to the account root first.
 */
@Composable
internal fun AccountPage(back: () -> Unit, services: StreamingServicesSession? = null, library: LibrarySession? = null) {
    val actions = LocalAccountActions.current ?: return
    var section by rememberSaveable { mutableStateOf("root") }
    BackHandler(enabled = section != "root") { section = "root" }
    val joining = LocalJoining.current
    val link = joining?.link?.collectAsStateWithLifecycle()?.value
    LaunchedEffect(link, actions.isDemoGuest) { if (!actions.isDemoGuest && link is JoinLink.NewDevice) section = "add" }
    when (section) {
        "add" -> if (!actions.isDemoGuest && joining != null) AddDevicePage(joining, back = { section = "root" })
        "devices" -> if (!actions.isDemoGuest) DevicesPage(onSignOut = { section = "root"; actions.requestSignOut() }, back = { section = "root" })
        "playback" -> PlaybackSettingsPage(back = { section = "root" })
        "connections" -> if (!actions.isDemoGuest) ConnectionSettingsPage(back = { section = "root" })
        "storage" -> DownloadsStoragePage(back = { section = "root" })
        "streaming" -> if (!actions.isDemoGuest && services != null) StreamingServicesPage(services, back = { section = "root" })
        else -> AccountHome(actions, back, services, library, openStreaming = { section = "streaming" },
            openAdd = if (!actions.isDemoGuest && joining != null && joinWorks) ({ section = "add" }) else null, openDevices = { section = "devices" },
            openConnections = { section = "connections" }, openPlayback = { section = "playback" }, openStorage = { section = "storage" })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AccountHome(actions: AccountActions, back: () -> Unit, services: StreamingServicesSession?, library: LibrarySession?,
                        openStreaming: () -> Unit, openConnections: () -> Unit, openPlayback: () -> Unit, openStorage: () -> Unit,
                        openAdd: (() -> Unit)?, openDevices: () -> Unit) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        contentWindowInsets = WindowInsets(0),
        modifier = Modifier.testTag("account.page"),
        topBar = {
            LargeTopAppBar(
                title = { Text(stringResource(SharedR.string.account_signout_account_title)) },
                navigationIcon = {
                    IconButton(onClick = back, modifier = Modifier.testTag("account.back")) {
                        Icon(DulcetIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
                scrollBehavior = scrollBehavior,
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding)
                .nestedScroll(scrollBehavior.nestedScrollConnection)
                .verticalScroll(rememberScrollState())
                .testTag("account.list"),
        ) {
            if (actions.isDemoGuest) {
                val connection = library?.connection?.collectAsState()?.value
                val unreachable = connection is LibraryConnectionState.Offline ||
                    (connection is LibraryConnectionState.Failed && connection.readerOffline)
                SettingRow(
                    title = stringResource(SharedR.string.demo_name),
                    leading = { Icon(DulcetIcons.MusicNote, null) },
                    tag = "account.demo.title",
                )
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = DulcetSpacing.pageGutter, vertical = DulcetSpacing.s),
                    verticalArrangement = Arrangement.spacedBy(DulcetSpacing.s),
                ) {
                    if (unreachable) library?.let { session ->
                        OutlinedButton(
                            onClick = session::retry,
                            modifier = Modifier.fillMaxWidth().heightIn(min = DulcetSizes.touchTarget).testTag("account.demo.retry"),
                        ) { Text(stringResource(SharedR.string.library_try_again)) }
                    }
                    actions.endDemo?.let { endDemo ->
                        Button(
                            onClick = endDemo,
                            modifier = Modifier.fillMaxWidth().heightIn(min = DulcetSizes.touchTarget).testTag("demo.end"),
                        ) { Text(stringResource(SharedR.string.demo_end)) }
                    }
                    if (unreachable) {
                        Text(
                            stringResource(SharedR.string.demo_unreachable),
                            Modifier.testTag("demo.note"),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                AccountHeading(stringResource(R.string.settings_section))
                SettingRow(
                    title = stringResource(R.string.settings_playback),
                    leading = { Icon(DulcetIcons.Tune, null) },
                    trailingChevron = true,
                    tag = "account.playback",
                    onClick = openPlayback,
                )
                SettingRow(
                    title = stringResource(R.string.settings_downloads_storage),
                    leading = { Icon(DulcetIcons.Download, null) },
                    trailingChevron = true,
                    tag = "account.storage",
                    onClick = openStorage,
                )
                return@Column
            }
            SettingRow(
                title = actions.username,
                supporting = actions.serverName,
                leading = { AccountMonogram(actions.username) },
            )
            AccountHeading(stringResource(R.string.settings_servers))
            actions.savedServers.forEach { server ->
                val active = actions.isActiveServer(server)
                SettingRow(
                    title = server.serverName,
                    leading = { Icon(DulcetIcons.LibraryMusic, null) },
                    // The header above already names the active account's user.
                    supporting = if (active) server.serverUrl else "${server.username}\n${server.serverUrl}",
                    trailing = if (active) {
                        {
                            SettingsTrailingGlyph(
                                DulcetIcons.Check,
                                endInset = 3.dp, // design-token: allow optical offset, check path ends at x=21 of 24
                                contentDescription = stringResource(R.string.settings_server_active),
                            )
                        }
                    } else null,
                    tag = "account.server.${server.id}",
                    onClick = if (active) null else { { actions.selectServer(server.id) } },
                )
            }
            actions.addServer?.let { addServer ->
                SettingRow(
                    title = stringResource(R.string.settings_add_server),
                    leading = { Icon(DulcetIcons.Add, contentDescription = null) },
                    tag = "account.add-server",
                    onClick = addServer,
                )
            }
            SettingRow(
                title = stringResource(R.string.restyle_connections),
                leading = { Icon(DulcetIcons.Dns, null) },
                trailingChevron = true,
                tag = "account.connections", onClick = openConnections,
            )
            if (services != null) {
                LaunchedEffect(services) { services.refresh() }
                // Only where the server plays from a service.
                if (services.state.collectAsState().value.available.isNotEmpty()) SettingRow(
                    title = stringResource(R.string.streaming_services),
                    leading = { Icon(DulcetIcons.Radio, null) },
                    trailingChevron = true,
                    tag = "account.streaming", onClick = openStreaming,
                )
            }
            if (openAdd != null) {
                AccountHeading(stringResource(SharedR.string.devices_title))
                SettingRow(
                    title = stringResource(SharedR.string.join_add),
                    leading = { Icon(DulcetIcons.Add, null) },
                    trailingChevron = true,
                    tag = "account.devices.add", onClick = openAdd,
                )
                // Only where the server gives each device a key of its own.
                val context = LocalContext.current
                val lists by produceState(false) { value = listsDevices(context) == true }
                if (lists) SettingRow(
                    title = stringResource(SharedR.string.devices_title),
                    leading = { Icon(DulcetIcons.Phone, null) },
                    trailingChevron = true,
                    tag = "account.devices", onClick = openDevices,
                )
            }
            AccountHeading(stringResource(R.string.settings_section))
            SettingRow(
                title = stringResource(R.string.settings_playback),
                leading = { Icon(DulcetIcons.Tune, null) },
                trailingChevron = true,
                tag = "account.playback",
                onClick = openPlayback,
            )
            SettingRow(
                title = stringResource(R.string.settings_downloads_storage),
                leading = { Icon(DulcetIcons.Download, null) },
                trailingChevron = true,
                tag = "account.storage",
                onClick = openStorage,
            )
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            SettingRow(
                title = stringResource(SharedR.string.account_signout_action),
                titleColor = MaterialTheme.colorScheme.error,
                leading = { Icon(DulcetIcons.Logout, null, tint = MaterialTheme.colorScheme.error) },
                tag = "account.signout",
                onClick = actions.requestSignOut,
            )
        }
    }
}

/** A section heading on the Account page, on the same edge as the text of the rows under it. */
@Composable
private fun AccountHeading(text: String) {
    Text(
        text,
        Modifier.padding(start = 72.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
    )
}

/** The saved server the app is signed in to: the same user on the same host the account holds. */
private fun AccountActions.isActiveServer(server: StoredAccount): Boolean =
    server.username == username &&
        (runCatching { java.net.URI(server.serverUrl).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: server.serverUrl) == serverName

@Composable
private fun AccountMonogram(username: String) {
    Surface(Modifier.size(40.dp), shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                username.firstOrNull()?.uppercase() ?: "?",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
    }
}

/**
 * A settings row with optional leading and trailing content. Put a picker's current value in
 * [supporting], and use [trailingChevron] for push navigation. With [onClick] the whole row activates.
 * A row without [leading] starts its text on the 16 dp keyline.
 */
@Composable
internal fun SettingRow(
    title: String,
    modifier: Modifier = Modifier,
    supporting: String? = null,
    titleColor: Color = Color.Unspecified,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    trailingChevron: Boolean = false,
    tag: String? = null,
    supportingTag: String? = null,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
) {
    ListItem(
        headlineContent = { Text(title, color = titleColor, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        supportingContent = supporting?.let {
            {
                Text(
                    it,
                    color = if (enabled) Color.Unspecified else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = if (supportingTag != null) Modifier.testTag(supportingTag) else Modifier,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        leadingContent = leading?.let { icon ->
            {
                Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) { icon() }
            }
        },
        trailingContent = if (trailingChevron) {
            { SettingsTrailingGlyph(DulcetIcons.ChevronRight, endInset = DulcetSpacing.s) }
        } else trailing,
        modifier = modifier
            .let { if (tag != null) it.testTag(tag) else it }
            .let { if (onClick != null) it.clickable(enabled = enabled, onClick = onClick) else it },
    )
}

/** Place a settings glyph's visible end on the row's trailing keyline. */
@Composable
private fun SettingsTrailingGlyph(icon: ImageVector, endInset: Dp, contentDescription: String? = null) {
    Icon(icon, contentDescription, modifier = Modifier.offset(x = endInset))
}

/** One choice of a single-choice settings dialog: its row tag and its label. */
internal class SettingChoice(val tag: String, val label: String)

/**
 * The single-choice dialog for a setting: radio rows with the current value marked, [note] as the
 * one supporting line, and choosing applies at once and dismisses.
 */
@Composable
internal fun ChoiceDialog(
    title: String,
    choices: List<SettingChoice>,
    selected: String?,
    onChoose: (Int) -> Unit,
    onDismiss: () -> Unit,
    note: String? = null,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                if (note != null) {
                    Text(
                        note,
                        Modifier.padding(bottom = 12.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                choices.forEachIndexed { index, choice ->
                    val isSelected = choice.tag == selected
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag(choice.tag)
                            .selectable(selected = isSelected, role = Role.RadioButton, onClick = { onChoose(index) })
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = isSelected, onClick = null)
                        Text(choice.label, Modifier.padding(start = 12.dp), style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

/** Connection controls keep their own behavior inside the account settings hierarchy. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ConnectionSettingsPage(back: () -> Unit) {
    Scaffold(contentWindowInsets = WindowInsets(0), topBar = {
        androidx.compose.material3.TopAppBar(title = { Text(stringResource(R.string.restyle_connections)) },
            navigationIcon = { IconButton(back, Modifier.testTag("account.connections.back")) {
                Icon(DulcetIcons.ArrowBack, stringResource(R.string.action_back))
            } })
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())) {
            ConnectionSettingsSection()
        }
    }
}
