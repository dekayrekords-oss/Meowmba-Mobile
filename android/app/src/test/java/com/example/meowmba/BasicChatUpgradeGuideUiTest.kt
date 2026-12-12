package com.example.meowmba

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.example.meowmba.core.config.PublicBuildPolicy
import com.example.meowmba.core.security.SecureStorageManager
import com.example.meowmba.ui.companion.BasicChatUpgradeGuide
import com.example.meowmba.ui.companion.ChatOverlay
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BasicChatUpgradeGuideUiTest {
    private val compose = createComposeRule()
    private val registerTestActivity = object : ExternalResource() {
        override fun before() {
            // Release QA deliberately has no ui-test-manifest Activity. Register
            // it only in this Robolectric sandbox, BEFORE ActivityScenario starts.
            val app = ApplicationProvider.getApplicationContext<Application>()
            val component = ComponentName(app.packageName, ComponentActivity::class.java.name)
            val packages = shadowOf(app.packageManager)
            packages.addActivityIfNotPresent(component).apply {
                enabled = true
                applicationInfo = app.applicationInfo
            }
            packages.addIntentFilterForActivity(component, IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                addCategory(Intent.CATEGORY_DEFAULT)
            })
        }
    }
    @get:Rule val rules: RuleChain = RuleChain.outerRule(registerTestActivity).around(compose)

    /** Canvas avoids Robolectric's unsupported PixelCopy wait; last window is the synthetic sheet. */
    private fun captureSyntheticGuide(name: String) {
        compose.waitForIdle()
        compose.runOnIdle {
            try {
                val view = WindowInspector.getGlobalWindowViews().last {
                    it.visibility == View.VISIBLE && it.isAttachedToWindow && it.width > 0 && it.height > 0
                }
                val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                try {
                    view.draw(Canvas(bitmap))
                    val file = File("build/reports/qa229-upgrade/$name.png")
                    check(file.parentFile?.let { it.isDirectory || it.mkdirs() } == true)
                    file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                } finally { bitmap.recycle() }
            } catch (error: Exception) {
                // Optional diagnostic capture must not replace the navigation assertions.
                println("QA_UPGRADE_CAPTURE_FAILED=$name:${error.javaClass.simpleName}")
            }
        }
    }

    @Test fun upgradeEntryIsExplicitAndCancelPreservesChatDraft() {
        val storage = mock(SecureStorageManager::class.java)
        val guide = mutableStateOf(false)
        var localOpens = 0
        compose.setContent { MaterialTheme { Box(Modifier.fillMaxSize()) {
            ChatOverlay(true, {}, installedApps = emptyList(),
                onGetBetterAnswers = { guide.value = true })
            if (guide.value) BasicChatUpgradeGuide(storage, { localOpens++ }, {}, {}, { guide.value = false })
        } } }
        compose.onNodeWithTag("basic_chat_upgrade_guide").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).performTextInput("Keep my draft")
        compose.onNodeWithText("Get better answers").performClick()
        compose.onNodeWithText("Keep current AI").performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).assertTextContains("Keep my draft")
        compose.runOnIdle { assertEquals(0, localOpens); verifyNoInteractions(storage) }
        compose.onNodeWithText("Get better answers").performClick()
        compose.onNodeWithTag("basic_chat_upgrade_guide").assertExists()
    }

    @Test fun upgradeEntryIsAbsentForOtherProviders() {
        compose.setContent { MaterialTheme { Box(Modifier.fillMaxSize()) {
            ChatOverlay(true, {}, installedApps = emptyList(), onGetBetterAnswers = null)
        } } }
        compose.onNodeWithText("Get better answers").assertDoesNotExist()
    }

    @Test fun localActionOnlyNavigatesWithoutConfiguration() {
        val storage = mock(SecureStorageManager::class.java)
        var opens = 0
        compose.setContent { MaterialTheme {
            BasicChatUpgradeGuide(storage, { opens++ }, {}, {}, {})
        } }
        captureSyntheticGuide("guide-412x915")
        compose.onNodeWithText("Review local models").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, opens); verifyNoInteractions(storage) }
    }

    @Test fun openRouterSetupDoesNotSelectConfigureOrOpenNetworkOnEntryOrCancel() {
        assumeTrue(PublicBuildPolicy.optionalChatEnabled)
        val storage = mock(SecureStorageManager::class.java)
        var saved = 0
        var selected = 0
        var dismissed = 0
        var externalLinks = 0
        compose.setContent { CompositionLocalProvider(LocalUriHandler provides object : UriHandler {
            override fun openUri(uri: String) { externalLinks++ }
        }) { MaterialTheme {
            BasicChatUpgradeGuide(storage, {}, { saved++ }, { selected++ }, { dismissed++ })
        } } }
        compose.onNodeWithText("Set up OpenRouter").performScrollTo().performClick()
        compose.onNodeWithText("OpenRouter setup").assertExists()
        compose.onNodeWithText("Save & use this AI").performScrollTo().assertIsNotEnabled()
        captureSyntheticGuide("openrouter-blank-412x915")
        compose.onNodeWithText("Back to choices").performScrollTo().performClick()
        compose.onNodeWithText("Set up OpenRouter").performScrollTo().performClick()
        compose.onNodeWithText("Keep current AI").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(0, saved); assertEquals(0, selected); assertEquals(0, externalLinks)
            assertEquals(1, dismissed)
            verify(storage, never()).configureOptionalChat(anyString(), anyString(), anyString(), anyString())
            verify(storage, never()).savePreference(anyString(), anyString())
            verify(storage, never()).saveApiKey(anyString(), anyString())
        }
    }
}
