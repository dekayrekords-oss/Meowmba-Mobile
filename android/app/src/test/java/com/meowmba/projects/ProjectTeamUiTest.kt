package com.meowmba.projects

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Exercise the actual delegation controls and animated Desk with local, deterministic replies. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h915dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ProjectTeamUiTest {
    @get:Rule val rule = createComposeRule()

    @Test fun visitDeskDuringHandoffAndReturnToSavedAnswer() {
        val report = CompletableDeferred<String>()
        val calls = mutableListOf<String>()
        val backend = object : TeamBackend {
            var checkpoint: String? = null
            override fun routes() = listOf(TeamRoute("device", "On device", "Local test", true))
            override fun load() = checkpoint
            override fun store(data: String) { checkpoint = data }
            override suspend fun ask(member: Teammate, prompt: String): String {
                calls += member.name
                return when (calls.size) {
                    1 -> "Scout the plot and check the water supply."
                    2 -> report.await()
                    3 -> "Drip irrigation works here."
                    else -> "Plant basil in the sunny corner."
                }
            }
        }
        rule.mainClock.autoAdvance = false
        rule.setContent {
            val scope = rememberCoroutineScope()
            val coordinator = remember { TeamCoordinator(scope, backend) }
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    TeamPanel(coordinator, "garden", "Garden", "Plan a herb garden")
                }
            }
        }
        fun settle() {
            rule.mainClock.advanceTimeBy(400)
            rule.waitForIdle()
        }
        fun click(label: String) {
            rule.onNodeWithText(label).performScrollTo().performClick()
            settle()
        }
        settle()
        click("Delegate work")
        click("Watch on Desk")
        rule.onNodeWithTag("desk_cat", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("1 · Scout · working").assertIsDisplayed()
        rule.mainClock.advanceTimeBy(1100)
        rule.onNodeWithText("Back to project").performClick()
        settle()
        rule.onNodeWithTag("desk_cat", useUnmergedTree = true).assertDoesNotExist()
        assertEquals(listOf("Meow", "Scout"), calls)
        rule.runOnIdle { report.complete("The corner gets six hours of sun.") }
        settle()
        rule.onNodeWithText("Plant basil in the sunny corner.").performScrollTo().assertIsDisplayed()
        assertEquals(listOf("Meow", "Scout", "Check", "Meow"), calls)
        assertTrue(backend.checkpoint.orEmpty().contains("Plant basil in the sunny corner."))
    }
}
