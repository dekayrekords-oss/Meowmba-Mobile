package com.example.meowmba

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.test.core.app.ApplicationProvider
import com.example.meowmba.ui.companion.ChatAppearance
import com.example.meowmba.ui.companion.ChatOverlay
import com.example.meowmba.ui.companion.ChatUiMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class ChatOverlayUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun activeCallShowsOneStatusAndKeepsHangupReachable() {
        val speaking = mutableStateOf(false)
        var hungUp = false
        compose.setContent {
            MaterialTheme {
                ChatOverlay(isExpanded = true, onClose = {}, callActive = true, speaking = speaking.value,
                    onCallClick = { hungUp = true })
            }
        }
        compose.onNodeWithText("Call active · Go ahead").assertIsDisplayed()
        compose.runOnIdle { speaking.value = true }
        compose.onNodeWithText("Speaking · Tap the mic to interrupt").assertIsDisplayed()
        compose.onNodeWithText("Call active · Go ahead").assertDoesNotExist()
        compose.onNodeWithContentDescription("End voice call").performClick()
        compose.runOnIdle { assertTrue(hungUp) }
    }

    @Test fun `chat themes are available and keep typed drafts while switching`() {
        val preferences = ApplicationProvider.getApplicationContext<Context>()
            .getSharedPreferences("meow_chat_appearance", Context.MODE_PRIVATE)
        val visible = mutableStateOf(true)
        compose.setContent { MaterialTheme { Box(Modifier.fillMaxSize()) {
            if (visible.value) ChatOverlay(true, {}, installedApps = emptyList())
        } } }
        compose.onNode(hasSetTextAction()).performTextInput("Keep this draft")
        val theme = compose.onNodeWithText("Theme")
        for (style in listOf(ChatAppearance.Meow, ChatAppearance.Gpt, ChatAppearance.Claude, ChatAppearance.Terminal)) {
            theme.performClick()
            compose.onNode(hasText(style.label) and hasAnyAncestor(isPopup())).assertIsDisplayed().performClick()
            theme.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, style.label))
            compose.onNode(hasSetTextAction()).assertTextContains("Keep this draft")
            compose.runOnIdle { assertEquals(style.key, preferences.getString("theme", null)) }
        }
        compose.runOnIdle { visible.value = false }
        compose.waitForIdle()
        compose.runOnIdle { visible.value = true }
        theme.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Terminal"))
    }

    @Test fun `cooling notice leaves the chat controls accessible`() {
        assumeTrue(BuildConfig.QA_CHAT_CODING)
        val warning = "Phone is hot. Animations paused until it cools."
        compose.setContent { MaterialTheme { Box(Modifier.fillMaxSize()) {
            ChatOverlay(true, {}, installedApps = emptyList(), statusBanner = { Text(warning) })
        } } }
        val warningBounds = compose.onNodeWithText(warning).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val theme = compose.onNodeWithText("Theme").assertIsDisplayed()
        val fullScreen = compose.onNodeWithText("Full screen").assertIsDisplayed()
        assertTrue(theme.fetchSemanticsNode().boundsInRoot.bottom <= warningBounds.top)
        assertTrue(fullScreen.fetchSemanticsNode().boundsInRoot.bottom <= warningBounds.top)
        theme.performClick()
        compose.onNodeWithText("Claude-style").assertIsDisplayed().performClick()
        fullScreen.performClick()
        compose.onNodeWithText("Exit full screen").assertIsDisplayed()
        compose.onNodeWithText(warning).assertIsDisplayed()
    }

    @Test fun `drafts stay with their project after state restoration`() {
        val project = mutableStateOf("A")
        val restoration = StateRestorationTester(compose)
        restoration.setContent { MaterialTheme { Box(Modifier.fillMaxSize()) {
            ChatOverlay(true, {}, conversationKey = project.value)
        } } }
        compose.onNode(hasSetTextAction()).performTextInput("Draft A")
        compose.runOnIdle { project.value = "B" }
        compose.onNode(hasSetTextAction()).performTextInput("Draft B")
        restoration.emulateSavedInstanceStateRestore()
        compose.onNode(hasSetTextAction()).assertTextContains("Draft B")
        compose.runOnIdle { project.value = "A" }
        compose.onNode(hasSetTextAction()).assertTextContains("Draft A")
    }

    @Test fun `draft survives collapse and reopening`() {
        val expanded = mutableStateOf(true)
        compose.setContent { MaterialTheme { Box(Modifier.fillMaxSize()) {
            ChatOverlay(expanded.value, onClose = { expanded.value = false })
        } } }
        compose.onNode(hasSetTextAction()).performTextInput("Keep this draft")
        compose.onNodeWithContentDescription("Collapse chat").performClick()
        compose.waitForIdle()
        compose.runOnIdle { expanded.value = true }
        compose.onNode(hasSetTextAction()).assertTextContains("Keep this draft")
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun `Tab completes a typed prompt without sending it`() {
        val sent = mutableListOf<String>()
        compose.setContent { MaterialTheme { Box(Modifier.fillMaxSize()) {
            ChatOverlay(true, {}, onSend = { sent.add(it) }, installedApps = emptyList())
        } } }
        val composer = compose.onNode(hasSetTextAction())
        composer.performClick().performTextInput("Check for perf")
        compose.onNodeWithText("Check for performance issues.").assertIsDisplayed()
        composer.performKeyInput { pressKey(Key.Tab) }
        composer.assertTextContains("Check for performance issues.")
        compose.runOnIdle { assertTrue(sent.isEmpty()) }
        compose.onNodeWithContentDescription("Send").performClick()
        compose.runOnIdle { assertEquals(listOf("Check for performance issues."), sent) }
    }

    @Test fun `suggested replies appear after streaming and a tap edits the draft`() {
        val ongoing = mutableStateOf(true)
        val sent = mutableListOf<String>()
        compose.setContent { MaterialTheme { Box(Modifier.fillMaxSize()) {
            ChatOverlay(true, {}, onSend = { sent.add(it) }, thinking = ongoing.value,
                messages = listOf(ChatUiMessage(1, "Meow", "The build is ready.", true)),
                installedApps = emptyList())
        } } }
        val suggestion = compose.onNodeWithText("Show me what changed.")
        suggestion.assertDoesNotExist()
        compose.runOnIdle { ongoing.value = false }
        suggestion.assertIsDisplayed().performClick()
        compose.onNode(hasSetTextAction()).assertTextContains("Show me what changed.")
        compose.runOnIdle { assertTrue(sent.isEmpty()) }
    }

    @Test fun `streaming answer is visible before it enters history`() {
        val reply = mutableStateOf("The answer starts here")
        compose.setContent { MaterialTheme { Box(Modifier.fillMaxSize()) {
            ChatOverlay(true, {}, liveReply = reply.value)
        } } }
        compose.onNodeWithText("The answer starts here").assertIsDisplayed()
        compose.runOnIdle { reply.value = "The answer starts here and continues" }
        compose.onNodeWithText("The answer starts here and continues").assertIsDisplayed()
        compose.onNodeWithContentDescription("Show full conversation").performClick()
        compose.onNodeWithText("The answer starts here and continues").assertIsDisplayed()
    }

    @Test fun `a saved answer survives later task status while progress remains in history`() {
        val answer = "Store evidence and https://www.target.com/deals"
        val live = mutableStateOf<String?>(answer)
        val messages = mutableStateOf(emptyList<com.example.meowmba.ui.companion.ChatUiMessage>())
        compose.setContent { MaterialTheme { Box(Modifier.fillMaxSize()) {
            ChatOverlay(true, {}, messages = messages.value, liveReply = live.value, installedApps = emptyList())
        } } }
        compose.onNodeWithText(answer).assertIsDisplayed()
        compose.runOnIdle {
            messages.value = listOf(
                com.example.meowmba.ui.companion.ChatUiMessage(1, "Meow", answer, true),
                com.example.meowmba.ui.companion.ChatUiMessage(2, "Meow", "Paws finished", true, isAssistantReply = false),
            )
            live.value = null
        }
        compose.onNodeWithText(answer).assertIsDisplayed()
        compose.onNodeWithText("Paws finished").assertDoesNotExist()
        compose.onNodeWithContentDescription("Show full conversation").performClick()
        compose.onNodeWithText("Paws finished").assertIsDisplayed()
    }

    @Test fun `mic transcript does not overwrite typed draft`() {
        val partial = mutableStateOf<String?>(null)
        compose.setContent { MaterialTheme { Box(Modifier.fillMaxSize()) {
            ChatOverlay(true, {}, listening = true, listenPartial = partial.value)
        } } }
        compose.onNode(hasSetTextAction()).performTextInput("My draft")
        compose.runOnIdle { partial.value = "Different spoken words" }
        compose.onNode(hasSetTextAction()).assertTextContains("My draft")
    }
    @Test fun `voice buttons respond and permission feedback remains visible without a transcript`() {
        var micClicks = 0; var callClicks = 0
        val caption = mutableStateOf<String?>("Microphone permission is off. Allow access to speak.")
        val listening = mutableStateOf(false)
        compose.setContent { MaterialTheme { Box(Modifier.fillMaxSize()) {
            ChatOverlay(true, {}, listening = listening.value, listenPartial = caption.value,
                onMicClick = { micClicks++ }, onCallClick = { callClicks++ })
        } } }
        compose.onNodeWithText("Microphone permission is off. Allow access to speak.").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(500)
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Speak").assertIsDisplayed().performClick()
        compose.onNodeWithContentDescription("Start voice call").assertIsDisplayed().performClick()
        compose.runOnIdle { org.junit.Assert.assertEquals("microphone", 1, micClicks); org.junit.Assert.assertEquals("phone", 1, callClicks) }
        compose.runOnIdle { listening.value = true; caption.value = null }
        compose.onNodeWithText("Listening… Tap the mic to finish.").assertIsDisplayed()
    }

}
