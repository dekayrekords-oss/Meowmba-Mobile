package com.example.meowmba

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.example.meowmba.core.audio.SpokenInterruptionSensitivity
import com.example.meowmba.core.ring.SmartRingActivity
import com.example.meowmba.ui.companion.SpokenInterruptionControls
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Reuses the already-proven release UI harness; no mic, preferences, models or network. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = PlayR08UiApplication::class, qualifiers = "w360dp-h740dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SpokenInterruptionSettingsUiTest {
    @get:Rule val rule = createAndroidComposeRule<SmartRingActivity>()

    @Test fun offControlClearlyDisablesSensitivityAndKeepsManualControlsExplained() {
        var changes = 0
        rule.activityRule.scenario.onActivity { activity -> activity.setContent { MaterialTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                SpokenInterruptionControls(false, SpokenInterruptionSensitivity.BALANCED,
                    { changes++ }, { changes++ })
            }
        } } }
        rule.onNodeWithTag("spoken-interruption-toggle").assertIsOff()
        rule.onNodeWithText("Inactive while spoken interruption is off.").assertExists()
        for (key in listOf("low", "balanced", "high")) {
            rule.onNodeWithTag("spoken-interruption-sensitivity-$key").assertIsNotEnabled()
        }
        rule.onNodeWithTag("spoken-interruption-sensitivity-balanced").assertIsSelected()
        rule.onNodeWithText("On-screen Stop and the microphone button remain available.", substring = true).assertExists()
        rule.onNodeWithTag("spoken-interruption-sensitivity-high").performScrollTo().performTouchInput { click() }
        rule.runOnIdle { assertEquals(0, changes) }
    }

    @Test fun enablingAllowsOneExplicitSensitivityChoiceAndDisablingKeepsThatChoice() {
        val enabled = mutableStateOf(false)
        val sensitivity = mutableStateOf(SpokenInterruptionSensitivity.BALANCED)
        var toggleChanges = 0
        var sensitivityChanges = 0
        rule.activityRule.scenario.onActivity { activity -> activity.setContent { MaterialTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                SpokenInterruptionControls(enabled.value, sensitivity.value,
                    { enabled.value = it; toggleChanges++ },
                    { sensitivity.value = it; sensitivityChanges++ })
            }
        } } }
        rule.onNodeWithTag("spoken-interruption-toggle").performClick().assertIsOn()
        rule.onNodeWithTag("spoken-interruption-sensitivity-high").performScrollTo().assertIsEnabled().performClick()
        rule.onNodeWithTag("spoken-interruption-sensitivity-high").assertIsSelected()
        rule.onNodeWithTag("spoken-interruption-toggle").performScrollTo().performClick().assertIsOff()
        rule.onNodeWithTag("spoken-interruption-sensitivity-high").assertIsSelected().assertIsNotEnabled()
        rule.runOnIdle {
            assertEquals(2, toggleChanges)
            assertEquals(1, sensitivityChanges)
            assertEquals(SpokenInterruptionSensitivity.HIGH, sensitivity.value)
        }
    }

    @Test fun lowChoiceDescribesPhraseSteadinessAndDoesNotToggleTheFeature() {
        var toggles = 0
        var choice: SpokenInterruptionSensitivity? = null
        rule.activityRule.scenario.onActivity { activity -> activity.setContent { MaterialTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                SpokenInterruptionControls(true, SpokenInterruptionSensitivity.BALANCED,
                    { toggles++ }, { choice = it })
            }
        } } }
        rule.onNodeWithText("Controls phrase length and how long it remains steady.").assertExists()
        rule.onNodeWithTag("spoken-interruption-sensitivity-low").performScrollTo().performClick()
        rule.runOnIdle {
            assertEquals(0, toggles)
            assertEquals(SpokenInterruptionSensitivity.LOW, choice)
        }
    }
}
