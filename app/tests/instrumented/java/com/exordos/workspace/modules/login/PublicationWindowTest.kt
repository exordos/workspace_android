package com.exordos.workspace.modules.login

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.espresso.Espresso.closeSoftKeyboard
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import com.exordos.workspace.MainActivity

@RunWith(AndroidJUnit4::class)
class PublicationWindowTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun organizationInputSurvivesRotationAndSubmitRemainsReachableWithKeyboard() {
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, compose.activity.requestedOrientation)
        val fixture = "https://example.org"
        compose.onNodeWithContentDescription("Адрес организации")
            .performClick().performTextReplacement(fixture)
        compose.waitUntil(10_000) { keyboardVisible() }
        try {
            compose.activityRule.scenario.onActivity {
                it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
            compose.waitUntil(10_000) {
                windowReady(Configuration.ORIENTATION_LANDSCAPE)
            }
            compose.onNodeWithContentDescription("Адрес организации").assertTextContains(fixture)
            assertSubmitReachable()
            compose.activityRule.scenario.onActivity {
                it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            }
            compose.waitUntil(10_000) {
                windowReady(Configuration.ORIENTATION_PORTRAIT)
            }
            compose.onNodeWithContentDescription("Адрес организации").assertTextContains(fixture)
            assertSubmitReachable()
        } finally {
            compose.activityRule.scenario.onActivity {
                it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
    }

    private fun windowReady(orientation: Int): Boolean {
        val activity = compose.activity
        return compose.runOnUiThread {
            activity.resources.configuration.orientation == orientation && activity.hasWindowFocus()
        }
    }

    private fun assertSubmitReachable() {
        // Finish dismissing the previous window's IME before tapping the field in the new window.
        closeSoftKeyboard()
        compose.onNodeWithContentDescription("Адрес организации").performScrollTo().performClick()
        compose.waitUntil(10_000) { keyboardVisible() }
        val button = compose.onNodeWithText("Войти")
        // Configuration changes precede the final window and IME layout.
        compose.waitUntil(10_000) { button.performScrollTo().isDisplayed() && keyboardVisible() }
        button.assertIsDisplayed()
        assertTrue("The submit button must be reachable with the keyboard visible", keyboardVisible())
    }

    private fun keyboardVisible(): Boolean {
        val activity = compose.activity
        return compose.runOnUiThread {
            val editor = activity.currentFocus ?: return@runOnUiThread false
            val manager = activity.getSystemService(InputMethodManager::class.java)
            val insets = ViewCompat.getRootWindowInsets(activity.window.decorView)
            val ime = WindowInsetsCompat.Type.ime()
            activity.hasWindowFocus() && manager.isActive(editor) && manager.isAcceptingText &&
                insets?.isVisible(ime) == true && insets.getInsets(ime).bottom > 0
        }
    }
}
