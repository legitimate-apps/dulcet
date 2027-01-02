package com.legitimateapps.dulcet

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.legitimateapps.dulcet.search.conformance.awaitEntry
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test

/**
 * The phone app, launched signed in, carries the account entry in its navigation bar, and the entry
 * reaches Sign out (spec §14.7). SignOutSheetTest renders the entry alone; this proves the shell
 * shows it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = AndroidSearchTestApplication::class)
class PhoneAccountEntryTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun theSearchRootKeepsTheAccountEntry() {
        compose.awaitEntry("search.open").performClick()
        compose.onNodeWithTag("account.open").assertIsDisplayed().performClick()
        compose.onNodeWithTag("account.page").assertIsDisplayed()
    }

    @Test fun theSignedInPhoneAppOffersTheAccountAndItsSignOut() {
        compose.awaitEntry("search.open").assertIsDisplayed()
        compose.onNodeWithTag("account.open").performClick()
        compose.onNodeWithTag("account.page").assertIsDisplayed()
        compose.onNodeWithText("credential-user-canary").assertIsDisplayed()
        compose.onNodeWithTag("account.signout").performScrollTo().assertIsDisplayed()
    }
}
