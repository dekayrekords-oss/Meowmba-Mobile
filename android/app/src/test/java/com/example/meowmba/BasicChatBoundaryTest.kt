package com.example.meowmba

import android.content.Context
import com.example.meowmba.core.agent.BasicChatPolicy
import com.example.meowmba.core.agent.BasicChatProvider
import com.example.meowmba.core.agent.ModelResponse
import com.example.meowmba.core.audio.MicOwner
import com.example.meowmba.core.security.SecureStorageManager
import com.example.meowmba.ui.companion.CompanionViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.*
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.eq

@OptIn(ExperimentalCoroutinesApi::class)
class BasicChatBoundaryTest {
    private val models = TestCompanionModels()
    private val storage = mock(SecureStorageManager::class.java)
    private val context = mock(Context::class.java)
    @Before fun setup() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        System.setProperty("meowmba.idleAnimations", "false")
        `when`(storage.context).thenReturn(context)
        MicOwner.resetForTest()
    }
    @After fun cleanup() {
        models.close()
        MicOwner.resetForTest()
        Dispatchers.resetMain()
    }
    @Test fun publicRestoredCloudChoiceAndDirectEntryCannotReachDevelopmentAdapters() = runTest {
        org.junit.Assume.assumeFalse(BuildConfig.EXTERNAL_INTEGRATIONS_ENABLED)
        `when`(storage.getPreference("selected_model")).thenReturn("OpenRouter (Cloud)")
        val vm = CompanionViewModel(secureStorage = storage, elapsedRealtimeMs = { 0L }).also(models::add)
        vm.onModelSelected("OpenRouter (Cloud)")
        assertEquals(BasicChatPolicy.LABEL, vm.uiState.value.selectedModel)
        vm.openComputerTools(); vm.openComputerTerminal(); vm.saveServiceKey("spotify", "synthetic-key")
        vm.saveSongRecognitionKey("synthetic-key")
        assertEquals(com.example.meowmba.core.config.PublicBuildPolicy.UNAVAILABLE, vm.uiState.value.captionText)
        assertTrue(vm.addMcpConnector("server", "https://example.invalid", "synthetic-key").isFailure)
        verify(storage, never()).saveApiKey(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString())
    }
    @Test fun oneShotAdvancedPlanningIsRefusedWithoutLoadingAssets() = runTest {
        assertTrue(BasicChatProvider(context).generate("send an email") is ModelResponse.Error)
        verifyNoInteractions(context)
    }
    @Test fun basicTurnsCannotDispatchComputerPhoneBrowserOrProjectRequests() = runTest {
        val vm = CompanionViewModel(secureStorage = storage, elapsedRealtimeMs = { 0L }).also(models::add)
        vm.onModelSelected(BasicChatPolicy.LABEL)
        for (request in listOf("Run on Computer: echo hello", "control my phone", "make a website about cats", "create a project for my business")) {
            vm.onUserTextSubmitted(request)
            assertFalse(vm.uiState.value.phoneControlAwaitingGoal)
            assertNull(vm.uiState.value.browserGoal)
            assertNull(vm.uiState.value.activeProjectId)
            assertFalse(vm.uiState.value.projectWorkBusy)
        }
        assertFalse(mockingDetails(storage).invocations.any { it.method.name == "savePreference" && it.arguments.firstOrNull() == "computer_task_draft" })
    }
    @Test fun cameraPrivacyOffDoesNotReachBasicInference() = runTest {
        val vm = CompanionViewModel(secureStorage = storage, elapsedRealtimeMs = { 0L }).also(models::add)
        vm.onModelSelected(BasicChatPolicy.LABEL)
        vm.onUserTextSubmitted("camera off")
        assertFalse(vm.uiState.value.isCameraEnabled)
        verify(storage).saveBooleanPreference("camera_enabled", false)
    }
    @Test fun includedChatDispatchesAppOpeningBeforeChatInference() = runTest {
        val vm = CompanionViewModel(secureStorage = storage, elapsedRealtimeMs = { 0L }).also(models::add)
        vm.onModelSelected(BasicChatPolicy.LABEL)
        val orchestrator = mock(com.example.meowmba.core.agent.runtime.AgentOrchestrator::class.java,
            org.mockito.stubbing.Answer { call ->
                if (call.method.name == "submit") com.example.meowmba.core.agent.runtime.SubmitResult.Rejected("synthetic dispatch proof")
                else org.mockito.Answers.RETURNS_DEFAULTS.answer(call)
            })
        CompanionViewModel::class.java.getDeclaredField("agentOrchestrator").apply {
            isAccessible = true; set(vm, orchestrator)
        }
        clearInvocations(context)
        vm.onUserTextSubmitted("Hey Meow, open YouTube")
        val calls = mockingDetails(orchestrator).invocations.filter { it.method.name == "submit" }
        assertEquals(1, calls.size)
        assertEquals("phone.launch_app", calls.single().arguments[1])
        assertEquals("youtube", (calls.single().arguments[2] as Map<*, *>) ["name"].toString().lowercase())
        assertEquals("synthetic dispatch proof", vm.uiState.value.captionText)
        verify(context, never()).assets
    }
    @Test fun compoundAppRequestExplainsBoundaryWithoutDispatch() = runTest {
        val vm = CompanionViewModel(secureStorage = storage, elapsedRealtimeMs = { 0L }).also(models::add)
        vm.onModelSelected(BasicChatPolicy.LABEL)
        val orchestrator = mock(com.example.meowmba.core.agent.runtime.AgentOrchestrator::class.java)
        CompanionViewModel::class.java.getDeclaredField("agentOrchestrator").apply {
            isAccessible = true; set(vm, orchestrator)
        }
        vm.onUserTextSubmitted("open YouTube and search for cats")
        verifyNoInteractions(orchestrator)
        assertTrue(vm.uiState.value.captionText.orEmpty().contains("cannot tap or search inside other apps"))
    }
    @Test fun selectedBasicStatusNamesActualModelAndLocalSourceWithoutClaimingReady() = runTest {
        val vm = CompanionViewModel(secureStorage = storage, elapsedRealtimeMs = { 0L }).also(models::add)
        vm.onModelSelected(BasicChatPolicy.LABEL)
        val status = vm.uiState.value.loadedModels
        assertTrue(status.basicChatSelected)
        assertFalse(status.basicChatPackaged)
        assertEquals(com.example.meowmba.ui.companion.ModelSource.LOCAL, status.activeSource)
        assertEquals(BasicChatPolicy.MODEL_NAME, status.localName)
        assertTrue(status.localRuntime.contains("basic CPU"))
        assertFalse(status.localPath.endsWith("gemma.bin"))
    }
}
