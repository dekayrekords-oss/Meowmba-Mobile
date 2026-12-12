package com.example.meowmba

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.example.meowmba.core.ring.RingProfile
import com.example.meowmba.ui.companion.RingRolePicker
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
class DualRingUiTest {
    @get:Rule val rule = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    @Test fun bothConnectionStatusesStayVisibleWhenChangingSettingsAtSmallWidth() {
        var profile by mutableStateOf(RingProfile.R08)
        rule.setContent { MeowmbaTheme { Column(Modifier.fillMaxSize()) {
            RingRolePicker(profile, mouseConnected = true, displayConnected = true) { profile = it }
        } } }
        rule.onNodeWithText("SR16 · notifications & sensors · Connected", substring = true).assertIsDisplayed().performClick()
        rule.runOnIdle { assertEquals(RingProfile.SR16, profile) }
        rule.onNodeWithText("R08 · mouse controls · Connected", substring = true).assertIsDisplayed().performClick()
        rule.runOnIdle { assertEquals(RingProfile.R08, profile) }
    }
}
