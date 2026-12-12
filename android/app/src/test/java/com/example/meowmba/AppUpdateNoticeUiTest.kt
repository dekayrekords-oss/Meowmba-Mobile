package com.example.meowmba

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.example.meowmba.core.update.*
import com.example.meowmba.ui.companion.AppUpdateNotice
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
class AppUpdateNoticeUiTest {
    @get:Rule val rule = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    @Test fun smallScreenNoticeHasSeparateActionsAndCanBeDismissed() {
        val state = mutableStateOf(AppUpdateNoticeState(AppUpdateStatus.Available(211)))
        var updates = 0
        rule.setContent { MeowmbaTheme {
            AppUpdateNotice(state.value, onUpdate = { updates++ }, onLater = { state.value = dismissUpdate(state.value) })
        } }
        rule.onNodeWithText("Meowmba update available").assertIsDisplayed()
        val update = rule.onNodeWithText("Update").assertIsDisplayed()
        val later = rule.onNodeWithText("Later").assertIsDisplayed()
        assertTrue(update.fetchSemanticsNode().boundsInRoot.right <= later.fetchSemanticsNode().boundsInRoot.left)
        update.performClick()
        rule.runOnIdle { assertEquals(1, updates) }
        rule.runOnIdle {
            val view = rule.activity.window.decorView
            val bitmap = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
            view.draw(android.graphics.Canvas(bitmap))
            val file = java.io.File("build/reports/app-update/notice-320.png")
            file.parentFile?.mkdirs()
            file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        later.performClick()
        rule.onNodeWithText("Meowmba update available").assertDoesNotExist()
    }
}
