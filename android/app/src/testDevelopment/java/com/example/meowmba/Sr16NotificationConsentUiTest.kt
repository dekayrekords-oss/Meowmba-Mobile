package com.example.meowmba

import android.content.Context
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
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h720dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Sr16NotificationConsentUiTest {
    @get:Rule val rule = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private lateinit var driver: AndroidSmartRing
    @Before fun setup() {
        AndroidSmartRing::class.java.getDeclaredField("displaySingleton").apply { isAccessible = true }.set(null, null)
        for (name in listOf("ring_connection", "smart_ring_sr16"))
            rule.activity.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().apply()
        driver = AndroidSmartRing.getDisplay(rule.activity)
        driver.state.value = RingState(profile = RingProfile.SR16,
            sr16 = Sr16State(notificationPackages = "messages.app", capabilities = Sr16Capabilities(notifications = true)))
        rule.setContent { MeowmbaTheme { Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            val state by driver.state.collectAsState()
            Sr16RingSettings(state, driver)
        } } }
        rule.onNodeWithText("LED & notifications").performClick()
    }
    @Test fun declineKeepsForwardingOffAndAcceptanceThenWithdrawalControlsIt() {
        rule.onNodeWithContentDescription("Forward selected apps").performScrollTo().performClick()
        rule.onNodeWithText("Notifications on your SR16 ring").assertIsDisplayed()
        rule.onNodeWithText("Message text will stay hidden. The ring receives the app identity and a generic new-notification notice.").assertExists()
        rule.onNodeWithText("Not now").performClick()
        rule.runOnIdle {
            assertFalse(driver.state.value.sr16.notificationConsent)
            assertFalse(driver.state.value.sr16.notificationsEnabled)
        }
        rule.onNodeWithContentDescription("Forward selected apps").performClick()
        rule.onNodeWithText("Agree and continue").performClick()
        rule.runOnIdle {
            assertTrue(driver.state.value.sr16.notificationConsent)
            assertTrue(driver.state.value.sr16.notificationsEnabled)
            assertFalse(driver.state.value.sr16.notificationContent)
        }
        rule.onNodeWithContentDescription("Include message text").performScrollTo().performClick()
        rule.onNodeWithText("Message text will be included. Titles and messages may contain private information visible on your ring.").assertExists()
        rule.onNodeWithText("Not now").performClick()
        rule.runOnIdle { assertFalse(driver.state.value.sr16.notificationContent) }
        rule.onNodeWithContentDescription("Include message text").performClick()
        rule.onNodeWithText("Agree and continue").performClick()
        rule.runOnIdle { assertTrue(driver.state.value.sr16.notificationContent) }
        rule.onNodeWithText("Withdraw notification consent").performScrollTo().performClick()
        rule.runOnIdle {
            assertFalse(driver.state.value.sr16.notificationConsent)
            assertFalse(driver.state.value.sr16.notificationsEnabled)
            assertFalse(driver.state.value.sr16.notificationContent)
            assertEquals("messages.app", driver.state.value.sr16.notificationPackages)
        }
    }
    @Test fun settingsRequiresConsentWithoutAutomaticallyEnablingForwarding() {
        rule.onNodeWithText("Notification access settings").performScrollTo().performClick()
        rule.onNodeWithText("Notifications on your SR16 ring").assertIsDisplayed()
        rule.onNodeWithText("Not now").performClick()
        rule.runOnIdle {
            assertFalse(driver.state.value.sr16.notificationConsent)
            assertNull(shadowOf(rule.activity.application).nextStartedActivity)
        }
        rule.onNodeWithText("Notification access settings").performClick()
        rule.onNodeWithText("Agree and continue").performClick()
        rule.runOnIdle {
            assertTrue(driver.state.value.sr16.notificationConsent)
            assertFalse(driver.state.value.sr16.notificationsEnabled)
            assertEquals(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS,
                shadowOf(rule.activity.application).nextStartedActivity.action)
        }
    }
}
