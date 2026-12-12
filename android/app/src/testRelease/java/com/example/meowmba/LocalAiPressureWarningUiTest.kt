package com.example.meowmba

import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.example.meowmba.core.agent.LocalAiPressureEvents
import com.example.meowmba.core.agent.LocalSystemRam
import com.example.meowmba.core.ring.SmartRingActivity
import com.example.meowmba.ui.companion.LocalAiPressureWarning
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Reuses the existing release Activity; no new test manifest, provider,
 * permissions, microphone or network. Only the synthetic warning is clicked. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = PlayR08UiApplication::class, qualifiers = "w412dp-h915dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LocalAiPressureWarningUiTest {
    @get:Rule val rule = createAndroidComposeRule<SmartRingActivity>()
    private val mib = 1024L * 1024
    private val request = LocalAiPressureEvents.Block(1, "Local text", 1024 * mib, 3072 * mib, "text", 0)
    private val memory = LocalSystemRam(8 * 1024 * mib, 2048 * mib, false, 200 * mib)

    @Test fun checkingMemoryOnlyRefreshesAndKeepsTheWarningAvailable() {
        var refreshes = 0; var reviews = 0; var dismissals = 0
        rule.activityRule.scenario.onActivity { activity -> activity.setContent { MaterialTheme {
            LocalAiPressureWarning(request, memory, { refreshes++ }, { reviews++ }, { dismissals++ })
        } } }
        rule.onNodeWithText("Local text needs at least 3072 MiB available RAM.").assertIsDisplayed()
        rule.onNodeWithText("Latest Android estimate: 2048 MiB available.").assertIsDisplayed()
        rule.onNodeWithText("Close unused apps yourself, then check memory and retry your request. You can also choose a smaller local model.").assertIsDisplayed()
        rule.onNodeWithText("Check memory").performClick()
        rule.onNodeWithText("Check memory").performClick()
        rule.onNodeWithText("Local AI needs more headroom").assertIsDisplayed()
        rule.runOnIdle { assertEquals(2, refreshes); assertEquals(0, reviews); assertEquals(0, dismissals) }
    }

    @Test fun dismissDoesNotRefreshOrChangeTheModel() {
        val shown = mutableStateOf(true)
        var refreshes = 0; var reviews = 0; var dismissals = 0
        rule.activityRule.scenario.onActivity { activity -> activity.setContent { MaterialTheme {
            if (shown.value) LocalAiPressureWarning(request, memory,
                { refreshes++ }, { reviews++ }, { dismissals++; shown.value = false })
        } } }
        rule.onNodeWithText("Not now").performClick()
        rule.onNodeWithText("Local AI needs more headroom").assertDoesNotExist()
        rule.runOnIdle { assertEquals(0, refreshes); assertEquals(0, reviews); assertEquals(1, dismissals) }
    }

    @Test fun localModelActionOnlyCallsTheExplicitNavigationCallback() {
        var refreshes = 0; var reviews = 0; var dismissals = 0
        rule.activityRule.scenario.onActivity { activity -> activity.setContent { MaterialTheme {
            LocalAiPressureWarning(request, memory, { refreshes++ }, { reviews++ }, { dismissals++ })
        } } }
        rule.onNodeWithText("Local models").performClick()
        rule.runOnIdle { assertEquals(0, refreshes); assertEquals(1, reviews); assertEquals(0, dismissals) }
    }
}
