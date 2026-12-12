package com.example.meowmba

import android.app.Application
import android.content.Context
import android.provider.Settings
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.example.meowmba.core.ring.AndroidSmartRing
import com.example.meowmba.core.ring.RingAction
import com.example.meowmba.core.ring.RingMode
import com.example.meowmba.core.ring.RingReading
import com.example.meowmba.core.ring.RingSensor
import com.example.meowmba.core.ring.RingState
import com.example.meowmba.core.ring.SmartRingActivity
import com.example.meowmba.core.ring.ringAllowedPackages
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A fresh test application must own the driver's settings-intent queue. */
class PlayR08UiApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Robolectric can retain app statics while replacing Application between
        // test methods. Reset before SmartRingActivity constructs its own driver.
        AndroidSmartRing::class.java.getDeclaredField("singleton").apply {
            isAccessible = true
        }.set(null, null)
    }
}

/** Exercises the Play activity's own content, without Bluetooth or OS grants. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = PlayR08UiApplication::class, qualifiers = "w320dp-h720dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlayR08UiTest {
    @get:Rule val rule = createAndroidComposeRule<SmartRingActivity>()
    private val driver get() = AndroidSmartRing.get(rule.activity)
    private val application: Application get() = RuntimeEnvironment.getApplication()

    @Before fun resetOnlyTheInMemoryRobolectricRingFixture() {
        assertEquals("com.meow.meowmba", rule.activity.packageName)
        assertTrue(BuildConfig.RING_CONTROLS_ENABLED)
        assertFalse(BuildConfig.PHONE_AUTOMATION_ENABLED)
        rule.runOnIdle {
            val ownerContext = AndroidSmartRing::class.java.getDeclaredField("context").apply {
                isAccessible = true
            }.get(driver)
            assertSame("The driver must launch settings through this test's application",
                application, ownerContext)
            driver.setControlsConsent(false)
            driver.state.value = RingState(allowlist = rule.activity.packageName)
        }
        rule.waitForIdle()
        // ActivityScenario's launch is unrelated to settings requests under test.
        while (shadowOf(application).nextStartedActivity != null) { }
    }

    @Test fun productionPageExposesR08AndNoDisplayRingFeatures() {
        rule.onNodeWithText("Smart Ring").assertIsDisplayed()
        rule.onNodeWithText("R08 / QRing").assertIsDisplayed()
        rule.onNodeWithText("Scan / reconnect").assertIsDisplayed()
        rule.onNodeWithText("Disconnect").assertIsDisplayed()
        assertNoDisplayRingUi()
        rule.onNodeWithText("Test gestures & ring sensors").performScrollTo().performClick()
        rule.onNodeWithContentDescription("Gesture tester (consume inputs without actions)")
            .performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText("Sensor tests").performScrollTo().assertIsDisplayed()
        rule.onNodeWithContentDescription("Test Heart rate").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText("Connect the ring to enable sensor tests.")
            .performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("These are values computed by the ring.", substring = true)
            .performScrollTo().assertIsDisplayed()
        assertNoDisplayRingUi()
        rule.runOnIdle {
            assertFalse(driver.state.value.controlsConsent)
            assertFalse(driver.state.value.testing)
            assertNull(driver.state.value.activeSensor)
        }
        assertNull(shadowOf(application).nextStartedActivity)
    }

    @Test fun declineRetriggerAgreementAndWithdrawalFollowTheProductionConsentFlow() {
        rule.onNodeWithContentDescription("Pause ring controls")
            .performScrollTo().assertIsNotEnabled()
        openDisclosure()
        rule.onNodeWithText("Meow uses Android's AccessibilityService API", substring = true)
            .assertIsDisplayed()
        rule.onNodeWithText("The ring service processes app controls locally.", substring = true)
            .performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("You can decline, pause controls, withdraw consent here", substring = true)
            .performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Not now").performClick()
        rule.runOnIdle {
            assertFalse(driver.state.value.controlsConsent)
            driver.setPaused(false)
            driver.setTesting(true)
            assertTrue(driver.state.value.paused)
            assertFalse(driver.state.value.testing)
            driver.openAccessibility()
        }
        assertNull("Declining must not launch Android permission settings",
            shadowOf(application).nextStartedActivity)
        openDisclosure()
        rule.onNodeWithText("Agree and continue").performClick()
        rule.runOnIdle {
            assertTrue(driver.state.value.controlsConsent)
            assertTrue(driver.state.value.paused)
            assertFalse(driver.state.value.testing)
            assertFalse("The app has not granted Android Accessibility access",
                driver.state.value.accessibility)
            assertTrue(application.getSharedPreferences("smart_ring", Context.MODE_PRIVATE)
                .getBoolean("controls_consent_v3", false))
        }
        assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS,
            shadowOf(application).nextStartedActivity?.action)
        assertNull(shadowOf(application).nextStartedActivity)
        rule.onNodeWithText("Enable ring controls").assertDoesNotExist()
        rule.runOnIdle {
            driver.setPaused(false)
            driver.setTesting(true)
            assertFalse(driver.state.value.paused)
            assertTrue(driver.state.value.testing)
        }
        rule.onNodeWithText("Withdraw ring controls consent").performScrollTo().performClick()
        rule.runOnIdle {
            assertFalse(driver.state.value.controlsConsent)
            assertTrue(driver.state.value.paused)
            assertFalse(driver.state.value.testing)
            assertFalse(application.getSharedPreferences("smart_ring", Context.MODE_PRIVATE)
                .getBoolean("controls_consent_v3", true))
        }
        rule.onNodeWithContentDescription("Pause ring controls")
            .performScrollTo().assertIsNotEnabled()
        openDisclosure()
        rule.onNodeWithText("Not now").performClick()
        assertNull(shadowOf(application).nextStartedActivity)
    }

    @Test fun connectedR08PromptsForConsentAndDeclineLeavesItOff() {
        // This is a UI fixture, not a Bluetooth connection or physical acceptance.
        rule.runOnIdle {
            driver.state.value = driver.state.value.copy(
                connected = true, status = "Connected", selectedName = "R08_4D04")
        }
        rule.onNodeWithText("Enable ring controls").assertIsDisplayed()
        rule.onNodeWithText("Not now").performClick()
        rule.onNodeWithText("Enable ring controls").assertDoesNotExist()
        rule.onNodeWithText("Selected: R08_4D04").performScrollTo().assertIsDisplayed()
        rule.runOnIdle {
            assertTrue(driver.state.value.connected)
            assertFalse(driver.state.value.controlsConsent)
            assertTrue(driver.state.value.paused)
        }
        openDisclosure()
        rule.onNodeWithText("Not now").performClick()
        assertNull(shadowOf(application).nextStartedActivity)
    }

    @Test fun appScopeModesTesterAndOnDemandReadingsRemainReachable() {
        agreeToDisclosure()
        rule.runOnIdle {
            driver.state.value = driver.state.value.copy(
                connected = true, status = "Connected", selectedName = "R08_4D04",
                sensors = driver.state.value.sensors +
                    (RingSensor.HEART_RATE to RingReading("74 bpm", "Received from ring", 1234)))
        }
        rule.onNodeWithText("Test gestures & ring sensors").performScrollTo().performClick()
        rule.onNodeWithContentDescription("Gesture tester (consume inputs without actions)")
            .performScrollTo().assertIsEnabled().performClick()
        rule.runOnIdle { assertTrue(driver.state.value.testing) }
        rule.onNodeWithText("Live ring tester").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("↓ Next").performScrollTo().performClick()
        rule.onNodeWithText("Preview: Next").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("74 bpm").performScrollTo().assertIsDisplayed()
        rule.onNodeWithContentDescription("Test Heart rate").performScrollTo().assertIsEnabled()
        rule.runOnIdle {
            assertEquals("Preview tiles do not confirm physical input", 0L, driver.state.value.inputSequence)
            assertTrue(driver.state.value.verifiedGestures.isEmpty())
            assertNull(driver.state.value.activeSensor)
        }
        rule.onNodeWithText("Hide gesture tester & sensors").performScrollTo().performClick()
        rule.onNodeWithText("Sensor tests").assertDoesNotExist()
        rule.runOnIdle { assertFalse(driver.state.value.testing) }

        rule.onNodeWithText("App access & diagnostics").performScrollTo().performClick()
        rule.onNodeWithContentDescription("Allow all apps")
            .performScrollTo().assertIsOff().performClick().assertIsOn()
        rule.runOnIdle { assertTrue(driver.state.value.allApps) }
        rule.onNodeWithContentDescription("Allow all apps").performClick().assertIsOff()
        rule.onNodeWithText("Allowed app package IDs").performScrollTo()
            .performTextReplacement("com.meow.meowmba, com.android.settings")
        rule.runOnIdle {
            assertFalse(driver.state.value.allApps)
            assertEquals(setOf("com.meow.meowmba", "com.android.settings"),
                ringAllowedPackages(driver.state.value.allowlist))
        }
        rule.onNodeWithText("Share diagnostic log").performScrollTo().assertIsDisplayed()

        rule.onNodeWithText("Use scroll & click controls").performScrollTo().performClick()
        rule.runOnIdle {
            assertEquals(RingMode.NAVIGATION, driver.state.value.mode)
            assertEquals(RingAction.CLICK, driver.state.value.mappings["Single tap"])
            assertTrue(driver.state.value.paused)
        }
        rule.onNodeWithText("Customize gesture bindings").performScrollTo().performClick()
        rule.onNodeWithText("Single tap: Click target").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("1 tap + Next: Move target right").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Mode: Scrolling and navigation").performScrollTo().performClick()
        rule.onNodeWithText("Media control").assertIsDisplayed()
        rule.onNodeWithText("Photo taking").assertIsDisplayed().performClick()
        rule.runOnIdle {
            assertEquals(RingMode.CAMERA, driver.state.value.mode)
            assertTrue(driver.state.value.paused)
        }
        assertNoDisplayRingUi()
    }

    private fun openDisclosure() {
        rule.onNodeWithText("Open Accessibility settings").performScrollTo().performClick()
        rule.onNodeWithText("Enable ring controls").assertIsDisplayed()
    }

    private fun agreeToDisclosure() {
        openDisclosure()
        rule.onNodeWithText("Agree and continue").performClick()
        // Finish the Compose click before inspecting Robolectric's intent queue.
        rule.runOnIdle {
            assertTrue(driver.state.value.controlsConsent)
            assertTrue(driver.state.value.paused)
            assertFalse(driver.state.value.accessibility)
        }
        assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS,
            shadowOf(application).nextStartedActivity?.action)
    }

    private fun assertNoDisplayRingUi() {
        rule.onAllNodes(hasText("SR16", substring = true, ignoreCase = true), useUnmergedTree = true)
            .assertCountEquals(0)
        listOf("Two rings, separate jobs", "SR16 features", "LED & notifications",
            "Notification access settings", "Automatic measurements", "Activity & health records")
            .forEach { rule.onNodeWithText(it).assertDoesNotExist() }
    }
}
