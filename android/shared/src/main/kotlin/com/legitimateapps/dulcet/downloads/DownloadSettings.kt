package com.legitimateapps.dulcet.downloads

import android.content.Context
import android.content.SharedPreferences
import com.legitimateapps.dulcet.core.DownloadQuality
import com.legitimateapps.dulcet.shared.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Device-scoped download settings: mobile-data permission and download quality.
 * Stored per device (surviving sign-out), matching [com.legitimateapps.dulcet.playback.StreamingQualitySettings].
 */
public class DownloadSettings private constructor(
    private val context: Context,
    private val preferences: SharedPreferences,
) {
    private val mutableAllowMobileData = MutableStateFlow(preferences.getBoolean(KEY_ALLOW_MOBILE_DATA, false))
    private val mutableQuality = MutableStateFlow(DownloadQuality.decode(preferences.getString(KEY_DOWNLOAD_QUALITY, null)))

    public val allowMobileData: StateFlow<Boolean> = mutableAllowMobileData.asStateFlow()
    public val quality: StateFlow<DownloadQuality> = mutableQuality.asStateFlow()

    public fun setAllowMobileData(enabled: Boolean) {
        preferences.edit().putBoolean(KEY_ALLOW_MOBILE_DATA, enabled).apply()
        mutableAllowMobileData.value = enabled
        AndroidDownloads.notifyAllowMobileDataChanged(enabled)
    }

    public fun setQuality(quality: DownloadQuality) {
        preferences.edit().putString(KEY_DOWNLOAD_QUALITY, quality.wireName).apply()
        mutableQuality.value = quality
        AndroidDownloads.notifyDownloadQualityChanged(quality)
    }

    public companion object {
        public val qualityChoices: List<DownloadQuality> = DownloadQuality.entries

        private const val PREFERENCES_NAME = "dulcet.downloads"
        private const val KEY_ALLOW_MOBILE_DATA = "allow_mobile_data"
        private const val KEY_DOWNLOAD_QUALITY = "download_quality"
        private var instance: DownloadSettings? = null

        @Synchronized
        public fun get(context: Context): DownloadSettings {
            val application = context.applicationContext
            instance?.takeIf { it.context === application }?.let { return it }
            return DownloadSettings(
                application,
                application.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
            ).also { instance = it }
        }
    }
}

public fun DownloadQuality.label(context: Context): String = when (val kbps = maxBitRateKbps) {
    null -> context.getString(R.string.streaming_quality_original)
    else -> context.getString(R.string.streaming_quality_kbps, kbps)
}
