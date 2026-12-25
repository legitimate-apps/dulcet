package com.legitimateapps.dulcet

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.legitimateapps.dulcet.core.StreamingQuality
import com.legitimateapps.dulcet.core.StreamingQualityPreference
import com.legitimateapps.dulcet.playback.StreamingQualitySettings
import org.junit.After
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The signed-in phone app's Playback settings page carries the streaming-quality choice (spec
 * §12.5), and a choice made there is the one the playback service reads: saved on the device in
 * the core's form.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = AndroidSearchTestApplication::class)
class PhoneStreamingQualityTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @After fun clean() {
        resetSettingsSingleton()
        RuntimeEnvironment.getApplication().getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun aCellularCapChosenInTheAccountDialogIsSavedForTheNextSong() {
        val app = RuntimeEnvironment.getApplication()
        val settings = StreamingQualitySettings.get(app)
        assertEquals(StreamingQualitySettings.Default, settings.preference.value, "nothing chosen is Automatic on both")
        assertEquals(StreamingQuality.Automatic, StreamingQualitySettings.choices.first())

        compose.onNodeWithTag("account.open").performClick()
        compose.onNodeWithTag("account.playback").performScrollTo().performClick()
        compose.onNodeWithTag("quality.section").assertIsDisplayed()
        compose.onNodeWithTag("quality.unmetered").assertTextContains("Automatic")
        compose.onNodeWithTag("quality.metered").performClick()
        compose.onNodeWithTag("quality.metered.automatic").assertIsDisplayed()
        compose.onNodeWithTag("quality.metered.128").performClick()
        compose.waitForIdle()

        compose.onNodeWithTag("quality.metered").assertTextContains("128 kbps", substring = true)
        val expected = StreamingQualityPreference(StreamingQuality.Automatic, StreamingQuality.Kbps128)
        assertEquals(expected, settings.preference.value)
        // What the service reads after a restart: the stored value, not this process's memory.
        val stored = app.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .getString("preference", null)
        assertEquals(expected, StreamingQualityPreference.decode(stored))

        // A stored Original stays Original on a later read.
        resetSettingsSingleton()
        val explicitOriginal = StreamingQualityPreference(StreamingQuality.Original, StreamingQuality.Original)
        app.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
            .putString("preference", explicitOriginal.encoded())
            .commit()
        assertEquals(explicitOriginal, StreamingQualitySettings.get(app).preference.value)
    }

    private fun resetSettingsSingleton() {
        val field = StreamingQualitySettings::class.java.getDeclaredField("instance")
        field.isAccessible = true
        field.set(null, null)
    }

    private companion object {
        const val PREFERENCES = "dulcet.streaming-quality"
    }
}
