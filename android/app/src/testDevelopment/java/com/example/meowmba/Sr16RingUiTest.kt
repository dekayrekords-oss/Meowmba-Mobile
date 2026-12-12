package com.example.meowmba

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.example.meowmba.core.ring.*
import com.example.meowmba.ui.companion.Sr16RingSettings
import com.example.meowmba.ui.theme.MeowmbaTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h720dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Sr16RingUiTest {
    @get:Rule val rule = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    @Test fun notificationSelectAllUsesOnlyListedAppsAndKeepsContentHidden() {
        val driver = AndroidSmartRing.getDisplay(rule.activity)
        val mouse = AndroidSmartRing.get(rule.activity)
        val originalMouse = mouse.state.value
        driver.state.value = RingState(profile = RingProfile.SR16, sr16 = Sr16State(
            capabilities = Sr16Capabilities(notifications = true, music = true, input = true)))
        val expected = driver.allowedAppChoices().map { it.first }.toSet()
        assertTrue(expected.isNotEmpty())
        rule.setContent { MeowmbaTheme { Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            val state by driver.state.collectAsState()
            Sr16RingSettings(state, driver)
        } } }
        rule.onNodeWithText("Media controls").assertIsDisplayed()
        rule.onNodeWithText("LED & notifications").performClick()
        rule.onNodeWithText("Choose notification apps (0)").performScrollTo().performClick()
        rule.onNodeWithText("Select all").performClick()
        rule.runOnIdle {
            assertEquals(expected, ringAllowedPackages(driver.state.value.sr16.notificationPackages))
            assertFalse(driver.state.value.sr16.notificationContent)
            assertEquals(originalMouse, mouse.state.value)
        }
        rule.onNodeWithText("Clear selection").performClick()
        rule.runOnIdle { assertTrue(ringAllowedPackages(driver.state.value.sr16.notificationPackages).isEmpty()) }
    }
    @Test fun displayAndSchedulesRemainUsableOnSmallPhoneAndRequireValidChanges() {
        val driver = AndroidSmartRing.getDisplay(rule.activity)
        val confirmed = Sr16Schedule(true, 0, 1439, 60)
        val state = RingState(profile = RingProfile.SR16, connected = true, sr16 = Sr16State(
            firmware = "2.5.5", ledEnabled = true, capabilities = Sr16Capabilities(notifications = true, led = true, heartRate = true),
            schedules = mapOf(Sr16Measure.HEART_RATE to confirmed), status = "Connected"))
        rule.setContent { MeowmbaTheme { Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) { Sr16RingSettings(state, driver) } } }
        rule.onNodeWithText("LED & notifications").performClick()
        rule.onNodeWithText("Text for ring").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Send text to ring").assertIsNotEnabled()
        rule.onNodeWithText("Android notification access is off").performScrollTo().assertIsDisplayed()
        assertFalse(state.sr16.notificationsEnabled); assertFalse(state.sr16.notificationContent)
        rule.onNodeWithText("Automatic measurements").performScrollTo().performClick()
        rule.onNodeWithText("Save heart rate schedule").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText("From HH:mm").performScrollTo().performTextReplacement("25:00")
        rule.onNodeWithText("Save heart rate schedule").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText("From HH:mm").performScrollTo().performTextReplacement("06:00")
        rule.onNodeWithText("Save heart rate schedule").performScrollTo().assertIsEnabled()
        rule.waitForIdle()
        rule.runOnIdle {
            val view = rule.activity.window.decorView
            val bitmap = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
            view.draw(android.graphics.Canvas(bitmap))
            val file = java.io.File("build/reports/smart-ring/sr16-schedule-320.png"); file.parentFile.mkdirs()
            file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
        }
    }
}
