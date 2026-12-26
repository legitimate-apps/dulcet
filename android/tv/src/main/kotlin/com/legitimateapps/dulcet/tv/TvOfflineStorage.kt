package com.legitimateapps.dulcet.tv

import com.legitimateapps.dulcet.core.OfflineLibraryStats
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import com.legitimateapps.dulcet.downloads.LocalCanDownload
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Switch
import androidx.tv.material3.Text
import com.legitimateapps.dulcet.downloads.rememberOfflineStorage
import com.legitimateapps.dulcet.shared.R as SharedR

/**
 * Free space, said as a quiet aside on the page title's own line: a row of its own cost the page the
 * height that kept Clear and what it frees on screen.
 */
@Composable
private fun TvStorageTitle(stats: OfflineLibraryStats?) {
    val context = LocalContext.current
    val freeBytes = remember(stats) { runCatching { android.os.StatFs(context.filesDir.absolutePath).availableBytes }.getOrDefault(0L) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(TvSpacing.xl)) {
        Text(stringResource(R.string.tv_downloads_storage), style = MaterialTheme.typography.displaySmall,
            modifier = Modifier.weight(1f).alignByBaseline())
        Text(listOf(stringResource(R.string.tv_storage_free), tvStorageSize(freeBytes)).joinToString(" · "),
            style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.alignByBaseline().padding(end = TV_ROW_INSET).testTag("offline.usage"))
    }
}

/**
 * Downloads & storage, its own TV destination opened from Account (spec §12.4), on the phone's row
 * model: a Downloads section (the Automatic downloads switch row, downloaded music as a trailing
 * value), a Streaming cache section (usage as a trailing value, the cache limit as a row whose
 * value and chevron open a radio choice, Clear streaming cache saying what it frees and then what
 * it did). Read-only figures are not focus stops. A TV has no cellular link, so nothing here
 * mentions one.
 */
@Composable
internal fun TvStorageScreen() {
    EnterRoute()
    val storage = rememberOfflineStorage()
    val context = LocalContext.current
    var choosingBudget by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var confirmAutomaticOff by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    var cleared by remember { mutableStateOf(false) }
    var clearFailed by remember { mutableStateOf(false) }
    val budgets = listOf(0L, 256L * 1024 * 1024, 512L * 1024 * 1024, 1024L * 1024 * 1024, 2L * 1024 * 1024 * 1024)
    TvSettingsPage("account.storage.surface", header = { TvStorageTitle(storage?.stats) }) {
        if (storage != null) {
            item(key = "downloads") {
                Column(Modifier.testTag("offline.storage"), verticalArrangement = Arrangement.spacedBy(TvSpacing.xs)) {
                    TvSettingsHeader(stringResource(R.string.tv_storage_downloads_section))
                    if (LocalCanDownload.current) {
                        val waitingWiFi = storage.stats.waitingForWiFiAutomaticCount
                        val queued = if (storage.reachedAccountLimit) 0 else storage.stats.queuedAutomaticCount
                        androidx.tv.material3.ListItem(
                            scale = TvRowScale,
                            selected = false,
                            onClick = {
                                val next = !storage.settings.automaticDownloadsEnabled
                                if (next || storage.stats.automaticOnlyCount == 0) storage.actions.automatic(next)
                                else confirmAutomaticOff = true
                            },
                            modifier = Modifier.tvFocus("offline.automatic", default = true),
                            supportingContent = if (storage.settings.automaticDownloadsEnabled) ({
                                Text(
                                    when {
                                        waitingWiFi > 0 && storage.stats.completedAutomaticCount > 0 ->
                                            stringResource(SharedR.string.offline_automatic_waiting_for_wifi, storage.stats.completedAutomaticCount, waitingWiFi)
                                        waitingWiFi > 0 ->
                                            stringResource(SharedR.string.offline_automatic_waiting_for_wifi_only, waitingWiFi)
                                        storage.lacksSpace && queued > 0 ->
                                            stringResource(SharedR.string.download_not_enough_space)
                                        else ->
                                            stringResource(SharedR.string.offline_automatic_progress,
                                                storage.stats.completedAutomaticCount,
                                                storage.stats.completedAutomaticCount + queued)
                                    },
                                    color = tvRowLineColor(),
                                    modifier = Modifier.testTag("offline.automatic.progress"),
                                )
                            }) else null,
                            trailingContent = {
                                Switch(checked = storage.settings.automaticDownloadsEnabled, onCheckedChange = null)
                            },
                            headlineContent = { Text(stringResource(SharedR.string.offline_automatic_downloads)) },
                        )
                    } else {
                        Text(stringResource(SharedR.string.offline_downloads_off))
                    }
                    TvInfoRow(stringResource(SharedR.string.offline_downloads), "offline.download.usage", tvStorageSize(storage.stats.downloadBytes))
                }
            }
            item(key = "streaming-cache") {
                Column(verticalArrangement = Arrangement.spacedBy(TvSpacing.xs)) {
                    TvSettingsHeader(stringResource(R.string.tv_streaming_cache))
                    TvInfoRow(stringResource(SharedR.string.offline_streaming_cache), "offline.cache.usage", tvStorageSize(storage.stats.cacheBytes))
                    TvInfoRow(stringResource(SharedR.string.offline_artwork_cache), "offline.artwork.usage", tvStorageSize(storage.stats.artworkBytes))
                    TvSettingRow(
                        stringResource(R.string.tv_cache_limit), "offline.cache.limit",
                        value = budgetLabel(context, storage.settings.cacheBudgetBytes),
                    ) { choosingBudget = true }
                    TvClearCacheRow(storage.stats, clearing, cleared, clearFailed) {
                        confirmClear = true
                    }
                }
            }
        }
    }
    if (LocalCanDownload.current && confirmAutomaticOff && storage != null) {
        val count = storage.stats.automaticOnlyCount
        val songs = context.resources.getQuantityString(SharedR.plurals.library_count_tracks, count, count.toString())
        TvConfirmDialog(
            tag = "offline.automatic.off.dialog",
            title = stringResource(SharedR.string.offline_automatic_off_title),
            body = stringResource(SharedR.string.offline_automatic_off_body, songs, tvStorageSize(storage.stats.automaticOnlyBytes)),
            safeLabel = stringResource(R.string.tv_cancel),
            safeTag = "offline.automatic.off.cancel",
            destructiveLabel = stringResource(SharedR.string.offline_automatic_off_action),
            destructiveTag = "offline.automatic.off.confirm",
            onSafe = { confirmAutomaticOff = false },
            onDestructive = { confirmAutomaticOff = false; storage.actions.automatic(false) },
        )
    }
    if (confirmClear && storage != null) {
        val clearable = storage.stats.clearableCacheBytes
        TvConfirmDialog(
            tag = "offline.cache.clear.dialog",
            title = stringResource(SharedR.string.offline_clear_cache_title),
            body = if (clearable > 0) stringResource(SharedR.string.offline_clear_cache_body, tvStorageSize(clearable))
                else stringResource(SharedR.string.offline_clear_cache_body_generic),
            safeLabel = stringResource(R.string.tv_cancel),
            safeTag = "offline.cache.clear.cancel",
            destructiveLabel = stringResource(R.string.tv_clear_streaming_cache),
            destructiveTag = "offline.cache.clear.confirm",
            onSafe = { confirmClear = false },
            onDestructive = {
                confirmClear = false
                clearing = true
                cleared = false
                clearFailed = false
                storage.actions.clearCache(
                    onFailure = { clearing = false; clearFailed = true },
                    onComplete = { clearing = false; cleared = true },
                )
            },
        )
    }
    if (choosingBudget && storage != null) {
        TvChoiceDialog(
            tag = "offline.cache.budget", surfaceTag = "offline.cache.budget.menu",
            title = stringResource(R.string.tv_cache_limit),
            choices = budgets,
            choiceTag = { it.toString() },
            choiceLabel = { budgetLabel(context, it) },
            selected = budgets.firstOrNull { it == storage.settings.cacheBudgetBytes },
            onChoose = { storage.actions.cacheBudget(it); choosingBudget = false },
            onDismiss = { choosingBudget = false },
        )
    }
}

private fun budgetLabel(context: android.content.Context, bytes: Long): String = when (bytes) {
    0L -> context.getString(R.string.tv_cache_limit_off)
    256L * 1024 * 1024 -> context.getString(R.string.tv_cache_limit_256mb)
    512L * 1024 * 1024 -> context.getString(SharedR.string.offline_cache_512mb)
    1024L * 1024 * 1024 -> context.getString(R.string.tv_cache_limit_1gb)
    2L * 1024 * 1024 * 1024 -> context.getString(SharedR.string.offline_cache_2gb)
    else -> tvStorageSize(bytes)
}

/**
 * A byte count at two to three significant figures with decimal units ("11.9 kB", "1.0 MB"), the
 * phone's own formatting, so both surfaces state the same size the same way.
 */
internal fun tvStorageSize(bytes: Long): String {
    val units = arrayOf("B", "kB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = 0
    while (value >= 1000.0 && unit < units.lastIndex) {
        value /= 1000.0
        unit++
    }
    var rounded = BigDecimal.valueOf(value).round(MathContext(3, RoundingMode.HALF_UP))
    if (unit < units.lastIndex && rounded.compareTo(BigDecimal(1000)) >= 0) {
        unit++
        value /= 1000.0
        rounded = BigDecimal.valueOf(value).round(MathContext(3, RoundingMode.HALF_UP))
    }
    var number = rounded.stripTrailingZeros().toPlainString()
    if (unit > 0 && !number.contains('.')) {
        val integral = number.toLongOrNull()
        if (integral != null && integral < 10) number = "$number.0"
    }
    return "$number ${units[unit]}"
}

/**
 * Clear streaming cache, stating only what Clear can really free: a playing or queued song's bytes stay after it.
 * A row with nothing to clear stays focusable and does nothing, since the remote is on it the moment a clear finishes.
 */
@Composable
internal fun TvClearCacheRow(stats: OfflineLibraryStats, clearing: Boolean, cleared: Boolean, clearFailed: Boolean, onClear: () -> Unit) {
    TvSettingRow(
        stringResource(R.string.tv_clear_streaming_cache), "offline.cache.clear",
        supporting = when {
            clearing -> stringResource(R.string.tv_clearing_streaming_cache)
            clearFailed -> stringResource(SharedR.string.offline_cache_clear_failed)
            cleared -> stringResource(SharedR.string.offline_cache_cleared)
            stats.clearableCacheBytes > 0 -> stringResource(R.string.tv_cache_frees, tvStorageSize(stats.clearableCacheBytes))
            // The total sits right above this row, so a cache that still holds something says what it is.
            stats.totalCacheBytes > 0 -> stringResource(R.string.tv_cache_only_in_use)
            else -> stringResource(R.string.tv_cache_nothing_to_clear)
        },
    ) { if (!clearing && stats.clearableCacheBytes > 0) onClear() }
}
