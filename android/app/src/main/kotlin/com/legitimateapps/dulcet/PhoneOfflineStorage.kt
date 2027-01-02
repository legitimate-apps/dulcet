package com.legitimateapps.dulcet

import android.os.StatFs
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import com.legitimateapps.dulcet.downloads.LocalCanDownload
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.legitimateapps.dulcet.core.OfflineLibraryStats
import com.legitimateapps.dulcet.downloads.OfflineStoragePresentation
import com.legitimateapps.dulcet.downloads.rememberOfflineStorage
import com.legitimateapps.dulcet.ui.DulcetIcons
import kotlinx.coroutines.launch
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/**
 * The phone's Downloads & storage settings page: a usage bar with its legend, the automatic
 * downloads switch, usage rows, the cache limit as a single-choice dialog, and Clear streaming
 * cache with its result in the row (the app has no snackbar surface, so the row reports it).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DownloadsStoragePage(back: () -> Unit) {
    val storage = rememberOfflineStorage()
    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_downloads_storage)) },
                navigationIcon = {
                    IconButton(onClick = back, modifier = Modifier.testTag("account.storage.back")) {
                        Icon(DulcetIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
            )
        },
    ) { padding ->
        val current = storage
        if (current == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            return@Scaffold
        }
        DownloadsStorageContent(current, Modifier.padding(padding))
    }
}

/** Clear streaming cache: an action, stating only what Clear can really free. */
@Composable
internal fun ClearCacheRow(stats: OfflineLibraryStats, onClear: () -> Unit) {
    val clearable = stats.clearableCacheBytes > 0
    SettingRow(
        title = stringResource(R.string.settings_clear_cache),
        supporting = if (clearable) stringResource(R.string.restyle_cache_frees, formatStorageSize(stats.clearableCacheBytes))
            // The total sits right above this row, so a cache that still holds something says what it is.
            else if (stats.totalCacheBytes > 0) stringResource(R.string.restyle_cache_only_in_use)
            else stringResource(R.string.restyle_cache_nothing_to_clear),
        titleColor = if (clearable) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
        tag = "offline.cache.clear",
        onClick = onClear,
        enabled = clearable,
    )
}

@Composable
private fun DownloadsStorageContent(storage: OfflineStoragePresentation, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val freeBytes = remember(storage.stats) { runCatching { StatFs(context.filesDir.absolutePath).availableBytes }.getOrDefault(0L) }
    var budgetOpen by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var confirmAutomaticOff by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    fun toggleAutomatic(enabled: Boolean) {
        if (enabled || storage.stats.automaticOnlyCount == 0) storage.actions.automatic(enabled)
        else confirmAutomaticOff = true
    }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    Box(modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).testTag("offline.storage")) {
        MetadataText(listOf(stringResource(R.string.settings_usage_free), formatStorageSize(freeBytes)).metadataLine(),
            Modifier.padding(16.dp).testTag("offline.usage"), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        StorageSectionTitle(stringResource(R.string.restyle_downloads_section))
        if (LocalCanDownload.current) {
            val queued = if (storage.reachedAccountLimit) 0 else storage.stats.queuedAutomaticCount
            val automaticTotal = storage.stats.completedAutomaticCount + queued
            val waitingWiFi = storage.stats.waitingForWiFiAutomaticCount
            SettingRow(
                title = stringResource(R.string.settings_automatic_downloads),
                supporting = if (storage.settings.automaticDownloadsEnabled) {
                    when {
                        waitingWiFi > 0 && storage.stats.completedAutomaticCount > 0 ->
                            stringResource(com.legitimateapps.dulcet.shared.R.string.offline_automatic_waiting_for_wifi, storage.stats.completedAutomaticCount, waitingWiFi)
                        waitingWiFi > 0 ->
                            stringResource(com.legitimateapps.dulcet.shared.R.string.offline_automatic_waiting_for_wifi_only, waitingWiFi)
                        storage.lacksSpace && queued > 0 ->
                            stringResource(com.legitimateapps.dulcet.shared.R.string.download_not_enough_space)
                        else ->
                            stringResource(com.legitimateapps.dulcet.shared.R.string.offline_automatic_progress, storage.stats.completedAutomaticCount, automaticTotal)
                    }
                } else null,
                supportingTag = if (storage.settings.automaticDownloadsEnabled) "offline.automatic.progress" else null,
                trailing = {
                    Switch(
                        storage.settings.automaticDownloadsEnabled,
                        ::toggleAutomatic,
                        Modifier.testTag("offline.automatic"),
                    )
                },
                onClick = { toggleAutomatic(!storage.settings.automaticDownloadsEnabled) },
            )
            SettingRow(
                title = stringResource(com.legitimateapps.dulcet.shared.R.string.offline_download_over_mobile_data),
                trailing = {
                    Switch(
                        storage.allowMobileData,
                        storage.actions::allowMobileData,
                        Modifier.testTag("offline.cellular"),
                    )
                },
                onClick = { storage.actions.allowMobileData(!storage.allowMobileData) },
            )
        } else {
            SettingRow(title = stringResource(com.legitimateapps.dulcet.shared.R.string.offline_downloads_off))
        }
        StorageSectionTitle(stringResource(R.string.settings_storage_section))
        SettingRow(
            title = stringResource(com.legitimateapps.dulcet.shared.R.string.offline_downloads),
            trailing = { StorageValue(formatStorageSize(storage.stats.downloadBytes)) },
            tag = "offline.download.usage",
        )
        SettingRow(
            title = stringResource(com.legitimateapps.dulcet.shared.R.string.offline_streaming_cache),
            trailing = { StorageValue(formatStorageSize(storage.stats.cacheBytes)) },
            tag = "offline.cache.usage",
        )
        SettingRow(
            title = stringResource(com.legitimateapps.dulcet.shared.R.string.offline_artwork_cache),
            trailing = { StorageValue(formatStorageSize(storage.stats.artworkBytes)) },
            tag = "offline.artwork.usage",
        )
        StorageSectionTitle(stringResource(R.string.restyle_cache_section))
        SettingRow(
            title = stringResource(R.string.settings_cache_limit),
            supporting = cacheBudgetLabel(storage.settings.cacheBudgetBytes),
            tag = "offline.cache.limit",
            onClick = { budgetOpen = true },
        )
        ClearCacheRow(storage.stats) {
            if (!clearing) confirmClear = true
        }
    }
    SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(16.dp).testTag("offline.cache.cleared"))
    }
    if (LocalCanDownload.current && confirmAutomaticOff) {
        val count = storage.stats.automaticOnlyCount
        val songs = context.resources.getQuantityString(
            com.legitimateapps.dulcet.shared.R.plurals.library_count_tracks, count, count.toString())
        DulcetDialog(
            title = stringResource(com.legitimateapps.dulcet.shared.R.string.offline_automatic_off_title),
            onDismiss = { confirmAutomaticOff = false },
            confirmLabel = stringResource(com.legitimateapps.dulcet.shared.R.string.offline_automatic_off_action),
            dismissLabel = stringResource(R.string.cancel),
            confirmTag = "offline.automatic.off.confirm",
            dismissTag = "offline.automatic.off.cancel",
            destructive = true,
            onConfirm = { confirmAutomaticOff = false; storage.actions.automatic(false) },
        ) {
            Text(stringResource(com.legitimateapps.dulcet.shared.R.string.offline_automatic_off_body,
                songs, formatStorageSize(storage.stats.automaticOnlyBytes)))
        }
    }
    if (confirmClear) {
        val clearable = storage.stats.clearableCacheBytes
        DulcetDialog(
            title = stringResource(com.legitimateapps.dulcet.shared.R.string.offline_clear_cache_title),
            onDismiss = { confirmClear = false },
            confirmLabel = stringResource(R.string.settings_clear_cache),
            dismissLabel = stringResource(R.string.cancel),
            confirmTag = "offline.cache.clear.confirm",
            dismissTag = "offline.cache.clear.cancel",
            destructive = true,
            onConfirm = {
                confirmClear = false
                if (!clearing) {
                    clearing = true
                    storage.actions.clearCache(
                        onFailure = {
                            clearing = false
                            scope.launch { snackbar.showSnackbar(context.getString(com.legitimateapps.dulcet.shared.R.string.offline_cache_clear_failed)) }
                        },
                        onComplete = {
                            clearing = false
                            scope.launch { snackbar.showSnackbar(context.getString(com.legitimateapps.dulcet.shared.R.string.offline_cache_cleared)) }
                        },
                    )
                }
            },
        ) {
            Text(
                if (clearable > 0) stringResource(com.legitimateapps.dulcet.shared.R.string.offline_clear_cache_body, formatStorageSize(clearable))
                else stringResource(com.legitimateapps.dulcet.shared.R.string.offline_clear_cache_body_generic),
            )
        }
    }
    if (budgetOpen) {
        val budgets = listOf(0L, 256L * 1024 * 1024, 512L * 1024 * 1024, 1024L * 1024 * 1024, 2L * 1024 * 1024 * 1024)
        ChoiceDialog(
            title = stringResource(R.string.settings_cache_limit),
            choices = budgets.map { SettingChoice("offline.cache.budget.$it", cacheBudgetLabel(it)) },
            selected = "offline.cache.budget.${storage.settings.cacheBudgetBytes}",
            onChoose = { index -> budgetOpen = false; storage.actions.cacheBudget(budgets[index]) },
            onDismiss = { budgetOpen = false },
        )
    }
}

@Composable
private fun StorageValue(value: String) {
    Text(value, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** The budget choices' human labels; the stored setting keeps its real byte value. */
@Composable
private fun cacheBudgetLabel(bytes: Long): String = when (bytes) {
    0L -> stringResource(R.string.settings_cache_limit_off)
    256L * 1024 * 1024 -> stringResource(R.string.settings_cache_limit_256mb)
    512L * 1024 * 1024 -> stringResource(com.legitimateapps.dulcet.shared.R.string.offline_cache_512mb)
    1024L * 1024 * 1024 -> stringResource(R.string.settings_cache_limit_1gb)
    2L * 1024 * 1024 * 1024 -> stringResource(com.legitimateapps.dulcet.shared.R.string.offline_cache_2gb)
    else -> formatStorageSize(bytes)
}

@Composable
private fun StorageSectionTitle(title: String) {
    Text(title, Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
        style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
}

/** A byte count at two to three significant figures with decimal units: "11.9 kB", "1.0 MB". */
internal fun formatStorageSize(bytes: Long): String {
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
