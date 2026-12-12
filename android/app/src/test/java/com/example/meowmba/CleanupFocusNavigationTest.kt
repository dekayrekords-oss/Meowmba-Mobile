package com.example.meowmba

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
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
@OptIn(ExperimentalTestApi::class)
class CleanupFocusNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun keyboardFocusTabsToRealTileEnterActivatesAndBackClosesMenu() {
        val selected = mutableListOf<String>()
        var closes = 0
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalDensity provides Density(LocalDensity.current.density, 1f),
                ) {
                    LocalInputModeManager.current.requestInputMode(InputMode.Keyboard)
                    BackgroundTiles(true, { closes++ }, { selected += it })
                }
            }
        }

        val chat = compose.onNode(hasText("Chat") and hasClickAction())
        val avatar = compose.onNode(hasText("Show avatar") and hasClickAction())
        chat.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        chat.performKeyInput { pressKey(Key.Tab) }
        avatar.assertIsFocused()
        avatar.performKeyInput { pressKey(Key.Enter) }
        assertEquals(listOf("Show avatar"), selected)

        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        assertEquals(1, closes)
    }
}
