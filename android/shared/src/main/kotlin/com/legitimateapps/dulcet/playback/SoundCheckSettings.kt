package com.legitimateapps.dulcet.playback

import android.content.Context
import android.content.SharedPreferences
import com.legitimateapps.dulcet.core.SoundCheck
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Device-wide Sound Check switch (spec §12.14): off by default, kept across sign-out. */
public class SoundCheckSettings private constructor(private val context: Context, private val preferences: SharedPreferences) {
    private val state = MutableStateFlow(preferences.getBoolean(SoundCheck.ENABLED_KEY, false))
    public val enabled: StateFlow<Boolean> = state.asStateFlow()

    public fun setEnabled(value: Boolean) {
        preferences.edit().putBoolean(SoundCheck.ENABLED_KEY, value).apply()
        state.value = value
    }

    public companion object {
        private var instance: SoundCheckSettings? = null

        @Synchronized
        public fun get(context: Context): SoundCheckSettings {
            val application = context.applicationContext
            instance?.takeIf { it.context === application }?.let { return it }
            return SoundCheckSettings(application,
                application.getSharedPreferences(SoundCheck.PREFERENCES_NAME, Context.MODE_PRIVATE)).also { instance = it }
        }
    }
}
