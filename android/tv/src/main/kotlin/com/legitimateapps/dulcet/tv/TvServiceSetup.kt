package com.legitimateapps.dulcet.tv

import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.tv.material3.Button
import androidx.tv.material3.ListItem
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.OutlinedButton
import androidx.tv.material3.Switch
import androidx.tv.material3.Text
import com.legitimateapps.dulcet.core.StreamingAnswer
import com.legitimateapps.dulcet.core.StreamingField
import com.legitimateapps.dulcet.core.StreamingFind
import com.legitimateapps.dulcet.core.StreamingServiceKind
import com.legitimateapps.dulcet.core.StreamingStep
import com.legitimateapps.dulcet.join.JoinSquare
import com.legitimateapps.dulcet.library.StreamingServicesSession
import com.legitimateapps.dulcet.search.SearchAccount
import com.legitimateapps.dulcet.shared.R as SharedR
import com.legitimateapps.dulcet.ui.details
import com.legitimateapps.dulcet.ui.rememberArtwork
import com.legitimateapps.dulcet.ui.streamingServiceName

@Composable
private fun ServiceIcon(account: SearchAccount, service: String, kind: StreamingServiceKind?) {
    val picture = rememberArtwork(account, kind?.symbol, TV_ROW_ART_REQUEST, transparent = true)
    val color = kind?.color?.takeIf { it.length == 7 && it.startsWith('#') }?.drop(1)?.toIntOrNull(16)
    Box(Modifier.size(TV_CONTROL_HEIGHT).background(color?.let { Color(0xFF000000.toInt() or it) } ?: Color.Black,
        RoundedCornerShape(TV_CONTROL_RADIUS)), contentAlignment = Alignment.Center) {
        if (picture != null) Image(picture, null, Modifier.size(TV_MENU_ICON))
        else Text((kind?.name ?: streamingServiceName(service)).take(1), color = Color.White, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
internal fun TvServiceTitle(account: SearchAccount, service: String, kind: StreamingServiceKind?) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(TvSpacing.m)) {
        ServiceIcon(account, service, kind)
        Text(kind?.name ?: streamingServiceName(service), style = MaterialTheme.typography.headlineMedium)
    }
}

@Composable
private fun ServiceColumns(left: @Composable () -> Unit, right: @Composable () -> Unit) {
    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(TvSpacing.xxl), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).tvInkColumn(), verticalArrangement = Arrangement.spacedBy(TvSpacing.l)) {
            left()
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { right() }
    }
}

@Composable
internal fun TvServiceChoices(account: SearchAccount, state: StreamingServicesSession.State, songs: List<StreamingFind>,
                             scroll: ScrollState, last: String?, onPhone: () -> Unit, connect: (String) -> Unit) {
    val needsApp = stringResource(R.string.tv_services_needs_app)
    val offered = state.offered
    val more = state.offeredBelow
    val repairs = state.connections.filter { it.own && !it.working }.map { it.service }
    val actions = repairs + offered + more
    val target = last?.takeIf { it.isEmpty() || it in actions } ?: actions.firstOrNull()
    val focus = remember(target) { FocusRequester() }
    FocusWhenWindowFocused(focus)
    ServiceColumns(left = {
        TvServiceCovers(account, songs, TV_SERVICES_COVER)
        Text(stringResource(R.string.tv_streaming_stations), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        OutlinedButton(onPhone, if (target.isNullOrEmpty()) Modifier.focusRequester(focus) else Modifier) {
            Text(stringResource(R.string.tv_services_phone))
        }
    }) {
        Column(Modifier.fillMaxWidth().verticalScroll(scroll).padding(vertical = TvSpacing.s),
            verticalArrangement = Arrangement.spacedBy(TvSpacing.s)) {
            TvPageHeader(stringResource(R.string.tv_services_title), Modifier.tvInkColumn(), listSpacing = TvSpacing.s)
            state.connections.forEach { connection ->
                val service = connection.service
                val kind = state.kinds[service]
                val name = kind?.name ?: streamingServiceName(service)
                val detail = connection.details()
                if (connection.own && !connection.working) {
                    TvDialogRow(name, "tv.services.repair.$service",
                        if (target == service) Modifier.focusRequester(focus) else Modifier,
                        leading = { ServiceIcon(account, service, kind) },
                        supporting = if (kind?.needsApp == true) stringResource(SharedR.string.library_sign_in_again) + "\n" + needsApp
                            else (listOf(stringResource(SharedR.string.library_sign_in_again)) + detail).joinToString("\u00a0· ")) { connect(service) }
                } else {
                    Row(Modifier.tvInkColumn(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(TvSpacing.m)) {
                        ServiceIcon(account, service, kind)
                        Column {
                            Text(name, style = MaterialTheme.typography.titleMedium)
                            val status = stringResource(if (connection.working) SharedR.string.streaming_connected else SharedR.string.streaming_not_working)
                            Text((listOf(status) + detail).joinToString("\u00a0· "), style = MaterialTheme.typography.bodyMedium,
                                color = if (connection.working) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
            (offered + more).forEachIndexed { index, service ->
                if (index == offered.size) TvSettingsHeader(stringResource(R.string.tv_services_more))
                val kind = state.kinds[service]
                TvDialogRow(kind?.name ?: streamingServiceName(service), "tv.services.$service",
                    if (target == service) Modifier.focusRequester(focus) else Modifier,
                    leading = { ServiceIcon(account, service, kind) }, supporting = if (kind?.needsApp == true) needsApp else kind?.needs) { connect(service) }
            }
        }
    }
}

@Composable
internal fun TvServiceCancel(cancel: () -> Unit) {
    val focus = remember { FocusRequester() }
    FocusWhenWindowFocused(focus)
    OutlinedButton(cancel, Modifier.focusRequester(focus)) { Text(stringResource(R.string.tv_cancel)) }
}

@Composable
internal fun TvServiceSquare(link: String?, title: String?,
                            code: String? = null, phone: Boolean = false, homeOnly: Boolean = false, left: @Composable () -> Unit) {
    ServiceColumns(left) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(TvSpacing.m)) {
            if (title != null) Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
            val scan = stringResource(R.string.tv_services_scan)
            if (link != null) JoinSquare(link, TV_SERVICES_SQUARE, Modifier.weight(1f, fill = false).widthIn(max = TV_SERVICES_SQUARE).aspectRatio(1f),
                spoken = if (phone) stringResource(R.string.tv_streaming_square) else scan)
            Text(if (phone) stringResource(R.string.tv_services_phone) else scan, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
            if (homeOnly) Text(stringResource(R.string.tv_services_home_only), style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (phone) Text(stringResource(R.string.tv_streaming_on_phone), style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (code != null) Text(code, style = MaterialTheme.typography.displayMedium, fontFamily = FontFamily.Monospace, textAlign = TextAlign.Center)
        }
    }
}

@Composable
internal fun TvServiceForm(services: StreamingServicesSession, step: StreamingStep, sending: Boolean, name: String) {
    val typed = services.typed
    fun value(field: StreamingField) = typed[field.key] ?: field.text
    // Settings hardly anybody needs stay as they are; the phone's page has them.
    val fields = step.fields.filterNot { it.advanced && !it.required && it.error == null }
    val first = fields.firstOrNull { it.type != "note" }
    val focus = remember(step.fields) { FocusRequester() }
    FocusWhenWindowFocused(focus)
    Column(Modifier.widthIn(max = TV_JOIN_TEXT).fillMaxWidth().verticalScroll(rememberScrollState()).padding(TvSpacing.l),
        verticalArrangement = Arrangement.spacedBy(TvSpacing.l)) {
        TvPageHeader(step.title ?: name, listSpacing = TvSpacing.l)
        step.text?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
        step.error?.let { Text(it, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.error) }
        fields.forEach { field ->
            val label = field.label ?: field.key
            val tag = "tv.services.field.${field.key}"
            val start = if (field == first) Modifier.focusRequester(focus) else Modifier
            val answer = value(field)
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(TvSpacing.xs)) {
                when (field.type) {
                    "note" -> Text(label, style = MaterialTheme.typography.bodyLarge)
                    "switch" -> ListItem(
                        selected = false, scale = TvRowScale, enabled = !sending, modifier = start.testTag(tag),
                        onClick = { typed[field.key] = (answer != "true").toString() },
                        headlineContent = { Text(label) },
                        trailingContent = { Switch(checked = answer == "true", onCheckedChange = null) },
                    )
                    "choice" -> {
                        Text(label, style = MaterialTheme.typography.titleMedium)
                        field.options.forEachIndexed { index, option ->
                            TvDialogRow(option.title ?: option.text, "$tag.$index", if (index == 0) start else Modifier,
                                selected = answer == option.text, radio = true, enabled = !sending) { typed[field.key] = option.text }
                        }
                    }
                    else -> {
                        val secret = field.type == "secret"
                        TvField(label, answer.orEmpty(), { typed[field.key] = it }, !sending, tag,
                            KeyboardOptions(autoCorrectEnabled = false, keyboardType = if (secret) KeyboardType.Password else KeyboardType.Text,
                                imeAction = ImeAction.Next),
                            visual = if (secret) PasswordVisualTransformation() else VisualTransformation.None, modifier = start)
                    }
                }
                field.help?.let { Text(it, maxLines = 2, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                field.error?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
            }
        }
        val complete = fields.all { !it.required || it.type == "note" || !value(it).isNullOrBlank() }
        Button(onClick = {
            services.answer(step.fields.filter { it.type != "note" }.mapNotNull { field ->
                value(field)?.let { StreamingAnswer(field.key, when (field.type) {
                    "text" -> it.trim()
                    "secret" -> it.trim('\n', '\r')
                    else -> it
                }, field.type == "switch") }
            })
        }, modifier = if (first == null) Modifier.focusRequester(focus) else Modifier, enabled = complete && !sending) {
            Text(stringResource(R.string.tv_services_continue))
        }
        if (sending) TvLoadingProgress("tv.services.sending")
    }
}
