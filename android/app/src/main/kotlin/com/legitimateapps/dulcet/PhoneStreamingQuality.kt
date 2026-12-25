package com.legitimateapps.dulcet

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.legitimateapps.dulcet.core.DownloadQuality
import com.legitimateapps.dulcet.core.StreamingQuality
import com.legitimateapps.dulcet.downloads.DownloadSettings
import com.legitimateapps.dulcet.downloads.label
import com.legitimateapps.dulcet.playback.SoundCheckSettings
import com.legitimateapps.dulcet.playback.StreamingQualitySettings
import com.legitimateapps.dulcet.playback.label
import com.legitimateapps.dulcet.shared.R as SharedR
import com.legitimateapps.dulcet.ui.DulcetIcons

/**
 * The phone's Playback settings page (spec §12.5): streaming quality for Wi-Fi and mobile data,
 * and download quality, each opening a radio-choice dialog.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlaybackSettingsPage(
    back: () -> Unit,
    settings: StreamingQualitySettings = StreamingQualitySettings.get(LocalContext.current),
    downloadSettings: DownloadSettings = DownloadSettings.get(LocalContext.current),
    soundCheckSettings: SoundCheckSettings = SoundCheckSettings.get(LocalContext.current),
) {
    val preference by settings.preference.collectAsStateWithLifecycle()
    val downloadQuality by downloadSettings.quality.collectAsStateWithLifecycle()
    val soundCheckEnabled by soundCheckSettings.enabled.collectAsStateWithLifecycle()

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_playback)) },
                navigationIcon = {
                    IconButton(onClick = back, modifier = Modifier.testTag("account.playback.back")) {
                        Icon(DulcetIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).testTag("quality.section")) {
            QualityRow(
                title = stringResource(R.string.settings_wifi_streaming),
                tag = "quality.unmetered",
                selected = preference.unmetered,
                choices = StreamingQualitySettings.choices,
                wireName = StreamingQuality::wireName,
                label = { it.label(this) },
            ) { settings.set(preference.copy(unmetered = it)) }
            QualityRow(
                title = stringResource(R.string.restyle_mobile_quality),
                tag = "quality.metered",
                selected = preference.metered,
                choices = StreamingQualitySettings.choices,
                wireName = StreamingQuality::wireName,
                label = { it.label(this) },
            ) { settings.set(preference.copy(metered = it)) }
            QualityRow(
                title = stringResource(SharedR.string.download_quality_row),
                tag = "quality.downloads",
                selected = downloadQuality,
                choices = DownloadSettings.qualityChoices,
                wireName = DownloadQuality::wireName,
                label = { it.label(this) },
                choose = downloadSettings::setQuality,
            )
            val hasAutomatic = preference.unmetered == StreamingQuality.Automatic ||
                preference.metered == StreamingQuality.Automatic
            Text(
                text = stringResource(
                    if (hasAutomatic) SharedR.string.audio_quality_automatic_downloads_footnote
                    else SharedR.string.audio_quality_downloads_footnote,
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).testTag("quality.footnote"),
            )
            SettingRow(
                title = stringResource(SharedR.string.playback_sound_check),
                supporting = stringResource(SharedR.string.playback_sound_check_description),
                trailing = {
                    Switch(
                        checked = soundCheckEnabled,
                        onCheckedChange = soundCheckSettings::setEnabled,
                        modifier = Modifier.testTag("playback.sound_check.switch"),
                    )
                },
                tag = "playback.sound_check",
                onClick = { soundCheckSettings.setEnabled(!soundCheckEnabled) },
            )
        }
    }
}

@Composable
private fun <T> QualityRow(
    title: String,
    tag: String,
    selected: T,
    choices: List<T>,
    wireName: (T) -> String,
    label: android.content.Context.(T) -> String,
    choose: (T) -> Unit,
) {
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    SettingRow(title = title, supporting = context.label(selected), tag = tag, onClick = { open = true })
    if (open) {
        ChoiceDialog(
            title = title,
            choices = choices.map { SettingChoice("$tag.${wireName(it)}", context.label(it)) },
            selected = "$tag.${wireName(selected)}",
            onChoose = { index -> open = false; choose(choices[index]) },
            onDismiss = { open = false },
        )
    }
}
