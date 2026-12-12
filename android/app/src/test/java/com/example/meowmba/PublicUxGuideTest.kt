package com.example.meowmba

import android.content.Context
import com.example.meowmba.core.agent.AppGuide
import com.example.meowmba.core.agent.BasicChatPolicy
import com.example.meowmba.core.audio.MicOwner
import com.example.meowmba.core.config.PublicBuildPolicy
import com.example.meowmba.core.flow.*
import com.example.meowmba.core.security.SecureStorageManager
import com.example.meowmba.ui.companion.*
import com.example.meowmba.ui.flow.needsAttention
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import com.example.meowmba.core.agent.RemoteModelProvider
import com.example.meowmba.core.agent.ModelResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.*

@OptIn(ExperimentalCoroutinesApi::class)
class PublicUxGuideTest {
    private val models = TestCompanionModels()
    private val storage = mock(SecureStorageManager::class.java)
    private val context = mock(Context::class.java)
    @Before fun setup() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        System.setProperty("meowmba.idleAnimations", "false")
        `when`(storage.context).thenReturn(context)
        MicOwner.resetForTest()
    }
    @After fun cleanup() { models.close(); MicOwner.resetForTest(); Dispatchers.resetMain() }
    private fun vm() = CompanionViewModel(secureStorage = storage, elapsedRealtimeMs = { 0L }).also(models::add)

    @Test fun includedModelAnswersSetupWithoutInferenceOrToolDispatch() = runTest {
        if (BuildConfig.EXTERNAL_INTEGRATIONS_ENABLED) return@runTest
        val vm = vm()
        vm.onModelSelected(BasicChatPolicy.LABEL)
        vm.onUserTextSubmitted("How do I use Flow?")
        assertTrue(vm.uiState.value.showAppGuide)
        assertEquals(AppGuide.Topic.FLOW, vm.uiState.value.guideTopic)
        assertTrue(vm.uiState.value.captionText.orEmpty().contains("Keep in mind"))
        assertFalse(vm.uiState.value.phoneControlAwaitingGoal)
        assertNull(vm.uiState.value.browserGoal)
    }
    @Test fun includedModelCanOpenARequestedSetupPage() = runTest {
        if (BuildConfig.EXTERNAL_INTEGRATIONS_ENABLED) return@runTest
        val vm = vm(); vm.onModelSelected(BasicChatPolicy.LABEL)
        vm.onUserTextSubmitted("Open AI and models")
        assertTrue(vm.uiState.value.showModelManager)
        assertFalse(vm.uiState.value.showAppGuide)
        assertEquals("Opened AI & models.", vm.uiState.value.captionText)
        assertNull(AppGuide.requestedAction("I wish I could open the background settings later"))
    }
    @Test fun explicitMemoryRequestReportsMissingStorageInsteadOfInventingSuccess() = runTest {
        if (BuildConfig.EXTERNAL_INTEGRATIONS_ENABLED) return@runTest
        val vm = vm(); vm.onModelSelected(BasicChatPolicy.LABEL)
        vm.onUserTextSubmitted("Remember that I like gardening")
        assertEquals("Memory storage isn't configured yet.", vm.uiState.value.captionText)
        assertFalse(vm.uiState.value.showAppGuide)
    }
    @Test fun guideProgressCanPauseAndResumeInRequestedOrder() {
        val vm = vm()
        vm.startAppGuide()
        assertEquals(AppGuide.Topic.MODELS, vm.uiState.value.guideTopic)
        vm.nextAppGuideStep()
        assertEquals(AppGuide.Topic.APPEARANCE, vm.uiState.value.guideTopic)
        vm.pauseAppGuide()
        assertFalse(vm.uiState.value.guideHints)
        vm.startAppGuide()
        assertEquals(1, vm.uiState.value.guideStage)
        vm.nextAppGuideStep()
        assertEquals(AppGuide.Topic.CONNECTIONS, vm.uiState.value.guideTopic)
        vm.nextAppGuideStep()
        assertEquals(AppGuide.Topic.PERSONALITY, vm.uiState.value.guideTopic)
        vm.nextAppGuideStep()
        assertEquals(AppGuide.Topic.FLOW, vm.uiState.value.guideTopic)
        verify(storage).savePreference("guide_stage_v1", "4")
    }
    @Test fun modelsPanelClosesChatAndGuideInsteadOfStackingThem() {
        val vm = vm()
        vm.openChat(); vm.openTool("LLM")
        assertFalse(vm.uiState.value.isChatExpanded)
        assertTrue(vm.uiState.value.showModelManager)
        vm.openAppGuide(AppGuide.Topic.MODELS)
        assertFalse(vm.uiState.value.showModelManager)
        vm.openAppGuideAction("AI & models")
        assertFalse(vm.uiState.value.showAppGuide)
        assertTrue(vm.uiState.value.showModelManager)
    }
    @Test fun cloudSelectionNeedsNewExplicitConsent() {
        if (BuildConfig.EXTERNAL_INTEGRATIONS_ENABLED) return
        val vm = vm()
        vm.onModelSelected(BasicChatPolicy.LABEL)
        vm.onModelSelected("OpenRouter (Cloud)")
        assertEquals(BasicChatPolicy.LABEL, vm.uiState.value.selectedModel)
        assertTrue(vm.uiState.value.showModelManager)
        assertEquals(BasicChatPolicy.LABEL, PublicBuildPolicy.modelSelection("OpenRouter (Cloud)"))
        assertEquals("OpenRouter (Cloud)", PublicBuildPolicy.modelSelection("OpenRouter (Cloud)", true))
        assertEquals(BasicChatPolicy.LABEL, PublicBuildPolicy.modelSelection("OpenCode Zen (Cloud)", true))
    }
    @Test fun homeRulesPreserveOnlyExplicitAvatarOrDockExceptions() {
        assertEquals(AppTheme.FLOW, HomeDestinationPolicy.destination(AppTheme.COMPANION, false, false))
        assertEquals(AppTheme.FLOW, HomeDestinationPolicy.destination(AppTheme.DESK, true, false))
        assertEquals(AppTheme.COMPANION, HomeDestinationPolicy.destination(AppTheme.FLOW, false, true))
        assertEquals(AppTheme.COMPANION, HomeDestinationPolicy.destination(AppTheme.COMPANION, true, false))
        assertEquals(AppTheme.FLOW, HomeDestinationPolicy.destination(AppTheme.FLOW, true, false))
    }
    @Test fun freshLowPriorityUpdateStillAppearsInAttentionContents() {
        val item = FlowItem("message", FlowKind.PEOPLE, "Message update", "New", FlowAction("open", "Open"), null,
            Urgency.USEFUL, Certainty.LIKELY, listOf("notif"))
        val snapshot = FlowSnapshot.EMPTY.copy(main = item, signals = listOf(Signal("notif", "New from someone", true)))
        assertEquals(listOf(item), needsAttention(snapshot))
        assertTrue(needsAttention(snapshot.copy(signals = listOf(Signal("notif", "Old", false)))).isEmpty())
    }
    @Test fun guideDoesNotTurnOrdinaryConversationIntoASettingAction() {
        assertNull(AppGuide.match("I like cats because my background music is relaxing"))
        assertEquals(AppGuide.Topic.MODELS, AppGuide.match("what does that mean", AppGuide.Topic.MODELS))
        assertEquals(AppGuide.Topic.CAPABILITIES, AppGuide.match("what can you do?"))
        assertEquals(AppGuide.Topic.CONNECTIONS, AppGuide.match("how do I connect Spotify?"))
        assertEquals(0, AppGuide.stage("bad"))
        assertEquals(5, AppGuide.stage("999"))
    }
    @Test fun optionalOpenRouterChatUsesFreeRouterAndCorrectEndpoint() = runTest {
        var url = ""
        var auth = ""
        val client = HttpClient(MockEngine { request ->
            url = request.url.toString()
            auth = request.headers[HttpHeaders.Authorization].orEmpty()
            respond("data: {\"choices\":[{\"delta\":{\"content\":\"Hello\"}}]}\n\ndata: [DONE]\n\n",
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream"))
        }) { install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) } }
        val provider = RemoteModelProvider("OpenRouter", "https://openrouter.ai/api/v1", "synthetic-key", "openrouter/free", clientOverride = client)
        try {
            val reply = provider.generate("Hello")
            assertEquals("https://openrouter.ai/api/v1/chat/completions", url)
            assertEquals("Bearer synthetic-key", auth)
            assertEquals(ModelResponse.Complete("Hello"), reply)
        } finally { provider.close() }
    }
    @Test fun visibleFeatureQuestionsHaveSpecificGuides() {
        for (feature in listOf("weather", "navigation", "notes", "Desk", "workflows", "projects", "Studio", "LOOI", "brain", "browser")) {
            val topic = AppGuide.match("How do I use $feature?")
            assertNotNull(feature, topic)
            assertNotEquals(feature, AppGuide.Topic.CAPABILITIES, topic)
            assertTrue(AppGuide.content(topic!!).actions.isNotEmpty())
        }
    }
    @Test fun restoredPartialProfileCannotEnableCloudChat() {
        val endpoint = "https://openrouter.ai/api/v1"
        assertFalse(PublicBuildPolicy.optionalChatConfigured("openrouter", false, "key", "openrouter/free", endpoint))
        assertFalse(PublicBuildPolicy.optionalChatConfigured("openrouter", true, "key", "openrouter/free", "http://localhost"))
        assertFalse(PublicBuildPolicy.optionalChatConfigured("openrouter", true, null, "openrouter/free", endpoint))
        assertFalse(PublicBuildPolicy.optionalChatConfigured("openrouter", true, "key", null, endpoint))
        assertTrue(PublicBuildPolicy.optionalChatConfigured("openrouter", true, "key", "openrouter/free", endpoint))
    }
    @Test fun publicChatTransportIsNarrowAndUsesHttps() {
        assertTrue(PublicBuildPolicy.allowsChatEndpoint("openrouter", "https://openrouter.ai/api/v1"))
        assertFalse(PublicBuildPolicy.allowsChatEndpoint("openrouter", "https://example.org/api/v1"))
        assertFalse(PublicBuildPolicy.allowsChatEndpoint("openrouter", "http://openrouter.ai/api/v1"))
        assertFalse(PublicBuildPolicy.allowsChatEndpoint("custom", "https://127.0.0.1/v1"))
        assertFalse(PublicBuildPolicy.allowsChatEndpoint("custom", "https://computer.local/v1"))
        assertFalse(PublicBuildPolicy.allowsChatEndpoint("opencode", "https://opencode.ai/v1"))
        if (!BuildConfig.EXTERNAL_INTEGRATIONS_ENABLED) assertThrows(IllegalStateException::class.java) { PublicBuildPolicy.requireIntegrations() }
    }
}
