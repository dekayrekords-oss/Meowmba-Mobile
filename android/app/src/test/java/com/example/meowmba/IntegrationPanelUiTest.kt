package com.example.meowmba

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.example.meowmba.core.agent.tools.ToolRegistry
import com.example.meowmba.core.integration.IntegrationController
import com.example.meowmba.core.security.SecureStorageManager
import com.example.meowmba.ui.companion.IntegrationPanel
import com.example.meowmba.ui.theme.MeowmbaTheme
import kotlinx.coroutines.*
import org.junit.*
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h720dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IntegrationPanelUiTest {
    @get:Rule val rule = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    @Test fun controlsAndSimulationRemainUsableOnSmallPhone() {
        val storage = mock(SecureStorageManager::class.java)
        `when`(storage.context).thenReturn(rule.activity)
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val controller = IntegrationController(storage, null, owner, ToolRegistry())
        try {
            rule.setContent { MeowmbaTheme { Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) { IntegrationPanel(controller) {} } } }
            rule.onNodeWithText("Open controls").performClick()
            rule.onNodeWithText("Video captions").performScrollTo().performClick()
            rule.onNodeWithText("Test robot simulation").performScrollTo().performClick()
            rule.onNodeWithText("Physical robot control is unavailable until its stop protocol is validated.").performScrollTo().assertIsDisplayed()
            rule.runOnIdle {
                val view = rule.activity.window.decorView
                val image = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
                view.draw(android.graphics.Canvas(image))
                val file = java.io.File("build/reports/integration/controls-320.png"); file.parentFile.mkdirs()
                file.outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; image.recycle()
            }
        } finally { controller.cancelLiveNow(); owner.cancel() }
    }
}
