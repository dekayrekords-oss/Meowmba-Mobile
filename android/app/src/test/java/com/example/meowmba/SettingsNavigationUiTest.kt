package com.example.meowmba

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.example.meowmba.core.media.*
import com.example.meowmba.core.security.SecureStorageManager
import com.example.meowmba.ui.companion.SettingsScreen
import com.example.meowmba.ui.onboarding.ImageGenerationSetup
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h915dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsNavigationUiTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private val storage = mock(SecureStorageManager::class.java)

    @Test fun overviewHasCardsNotLongFormsAndLoadsNoModelCatalog() {
        compose.setContent { MaterialTheme {
            SettingsScreen(secureStorage = storage, onClose = {})
        } }
        compose.onNodeWithText("Images").assertExists()
        compose.onNodeWithText("Voice replies and TTS").assertDoesNotExist()
        compose.onNodeWithText("Workers AI API token").assertDoesNotExist()
        render("settings-cards-light")
        compose.onNodeWithText("Voice & behavior").performClick()
        compose.onNodeWithText("Voice replies and TTS").assertExists()
        compose.onNodeWithText("Images").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back to settings").performClick()
        compose.onNodeWithText("Images").assertExists()
    }

    @Test fun darkAppearancePageKeepsLightAndDarkOptions() {
        compose.setContent { MaterialTheme(colorScheme = darkColorScheme()) {
            SettingsScreen(secureStorage = storage, onClose = {})
        } }
        render("settings-cards-dark")
        compose.onNodeWithText("Appearance").performScrollTo().performClick()
        compose.onNodeWithText("Dark").assertExists()
        compose.onNodeWithText("Light").assertExists()
        compose.onNodeWithText("App theme").assertExists()
        compose.onNodeWithText("Music & video").assertDoesNotExist()
        render("settings-appearance-dark")
    }

    @Test fun imageSetupRequiresConsentAndPersistsTheExplicitChoice() {
        compose.setContent { MaterialTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) { ImageGenerationSetup(storage) }
        } }
        compose.onNodeWithText("AI Horde").performScrollTo().performClick()
        compose.onNodeWithText("Use this option").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("I understand anonymous generations are shared for dataset use.").performScrollTo().performClick()
        compose.onNodeWithText("Use this option").performScrollTo().performClick()
        verify(storage).savePreference(ImageServiceSettings.PROVIDER, ImageService.HORDE.name)
        verify(storage).saveBooleanPreference(ImageServiceSettings.HORDE_CONSENT, true)
        compose.onNodeWithText("Saved on this phone.", substring = true).assertExists()
        render("settings-horde-consent")
    }

    @Test fun cloudflareNeedsAccountAndTokenAndMasksItsKey() {
        compose.setContent { MaterialTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) { ImageGenerationSetup(storage) }
        } }
        compose.onNodeWithText("Cloudflare").performScrollTo().performClick()
        compose.onNodeWithText("Use this option").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Account ID (32 characters)").performScrollTo().performTextInput("a".repeat(32))
        compose.onNodeWithText("Workers AI API token").performScrollTo()
            .assert(SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.Password))
            .performTextInput("test-cloudflare-token")
        compose.onNodeWithText("Use this option").performScrollTo().performClick()
        verify(storage).saveApiKey(ImageServiceSettings.CF_KEY, "test-cloudflare-token")
        verify(storage).savePreference(ImageServiceSettings.CF_ACCOUNT, "a".repeat(32))
        verify(storage).savePreference(ImageServiceSettings.PROVIDER, ImageService.CLOUDFLARE.name)
    }

    @Test fun providerSettingsMovedToLlmAndOldSettingsCannotOverwriteThem() {
        `when`(storage.getApiKey("openai")).thenReturn("original-test-key")
        var opened = false
        compose.setContent { MaterialTheme {
            SettingsScreen(secureStorage = storage, onClose = {}, onOpenModels = { opened = true })
        } }
        compose.onNodeWithText("AI & models").performClick()
        compose.onNodeWithText("OpenAI Cloud").assertDoesNotExist()
        compose.onNodeWithText("Vision model").assertDoesNotExist()
        compose.onNodeWithText("OpenRouter (openrouter.ai)").assertDoesNotExist()
        compose.onNodeWithText("Open LLM settings").performClick()
        assertTrue(opened)
        compose.onNodeWithContentDescription("Back to settings").performClick()
        assertFalse(mockingDetails(storage).invocations.any {
            it.method.name.startsWith("save") && it.arguments.firstOrNull() in listOf("openai", "openrouter", "openrouter_vision")
        })
    }

    @Test fun imageProviderDraftIsNotSavedByMerelyBrowsingChoices() {
        compose.setContent { MaterialTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) { ImageGenerationSetup(storage) }
        } }
        compose.onNodeWithText("AI Horde").performScrollTo().performClick()
        compose.onNodeWithText("Cloudflare").performScrollTo().performClick()
        verify(storage, never()).savePreference(anyString(), anyString())
        verify(storage, never()).saveApiKey(anyString(), anyString())
    }

    private fun render(name: String) {
        compose.waitForIdle()
        compose.runOnIdle {
            val root = compose.activity.window.decorView
            val bitmap = android.graphics.Bitmap.createBitmap(root.width, root.height, android.graphics.Bitmap.Config.ARGB_8888)
            root.draw(android.graphics.Canvas(bitmap))
            java.io.File("build/reports/$name.png").apply { parentFile.mkdirs() }.outputStream().use {
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            bitmap.recycle()
        }
    }
}
