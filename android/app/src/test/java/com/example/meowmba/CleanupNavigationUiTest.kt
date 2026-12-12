package com.example.meowmba

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import com.example.meowmba.ui.companion.BackgroundTiles
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h640dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CleanupNavigationUiTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @Test fun narrowLargeTextMenuScrollsToRenamedDestinationsAndKeepsTheirKeys() = verifyMenu(1.6f)

    @Test @Config(qualifiers = "w760dp-h360dp-land")
    fun landscapeMenuKeepsItsLastRowReachable() = verifyMenu(1.3f)

    @Test @Config(qualifiers = "w720dp-h840dp")
    fun unfoldedMenuKeepsItsRoutesAndBackHandler() = verifyMenu(1f)

    private fun verifyMenu(fontScale: Float) {
        val selected = mutableListOf<String>()
        var closes = 0
        compose.setContent {
            MaterialTheme {
                val density = LocalDensity.current.density
                CompositionLocalProvider(LocalDensity provides Density(density, fontScale = fontScale)) {
                    BackgroundTiles(visible = true, onClose = { closes++ }, onTileClick = { selected += it })
                }
            }
        }
        compose.onNodeWithText("Conversation and home").assertExists()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Connections"))
        compose.onNodeWithText("Connections").performClick()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("AI and models"))
        compose.onNodeWithText("AI and models").performClick()
        assertEquals(listOf("Tools", "LLM"), selected)
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Avatar"))
        compose.onNodeWithText("Avatar").assertIsDisplayed().performClick()
        assertEquals(listOf("Tools", "LLM", "Avatar"), selected)
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        assertEquals(1, closes)
        compose.onNodeWithContentDescription("Close menu").performClick()
        assertEquals(2, closes)
    }
}
