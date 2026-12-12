package com.example.meowmba

import androidx.lifecycle.viewModelScope
import com.example.meowmba.core.agent.ModelProvider
import com.example.meowmba.core.agent.ModelResponse
import com.example.meowmba.core.audio.SpeechEngine
import com.example.meowmba.ui.companion.CompanionViewModel
import com.example.meowmba.ui.companion.InteractionState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

/** Real ViewModel turn paths, with controllable recognizer and playback callbacks. */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceRecoveryRegressionTest {
    private class Engine : SpeechEngine {
        override val continuousCapture = true
        override val deliversFinalResults = true
        override val isListening = MutableStateFlow(false)
        override val partialResults = MutableStateFlow("")
        val results = mutableListOf<(String) -> Unit>()
        val errors = mutableListOf<(Int) -> Unit>()
        var submissions = 0
        var stops = 0
        override fun startListening(onResult: (String) -> Unit, onError: (Int) -> Unit) {
            results += onResult; errors += onError; isListening.value = true
        }
        override fun swapCallbacks(onResult: (String) -> Unit, onError: (Int) -> Unit) {
            results += onResult; errors += onError
        }
        override fun finishInput(): Boolean { submissions++; isListening.value = false; return true }
        override fun stopListening() { stops++; isListening.value = false; partialResults.value = "" }
        override fun destroy() = Unit
    }
    private class Provider(private val events: Flow<ModelResponse>) : ModelProvider {
        override val name = "Controlled reply provider"
        override fun generateStreaming(prompt: String) = events
        override suspend fun generate(prompt: String) = ModelResponse.Complete("{\"tool\":null}")
    }
    private suspend fun TestScope.withVm(
        block: suspend TestScope.(CompanionViewModel, Engine, VoicePipelineTest.FakeSpeechSynthesizer) -> Unit,
    ) {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val engine = Engine()
        val tts = VoicePipelineTest.FakeSpeechSynthesizer()
        val vm = CompanionViewModel(elapsedRealtimeMs = { System.nanoTime() / 1_000_000L }, captureEngine = engine, ttsManager = tts, ioDispatcher = dispatcher)
        try { block(vm, engine, tts) } finally { vm.viewModelScope.cancel(); Dispatchers.resetMain() }
    }
    @Test fun repeatedForegroundRequestsShareOnePendingMicStartAndMuteCancelsIt() = runTest { withVm { vm, engine, _ ->
        val released = CompletableDeferred<Unit>()
        var waits = 0
        val wake = object : com.example.meowmba.core.audio.WakeWordEngine {
            override val isRunning = MutableStateFlow(false)
            override var onWake: ((String?) -> Unit)? = null
            override fun start() = Unit
            override fun stop() = Unit
            override suspend fun stopAndAwait(timeoutMs: Long) { waits++; released.await() }
        }
        CompanionViewModel::class.java.getDeclaredField("wakeWordEngine").apply {
            isAccessible = true; set(vm, wake)
        }
        val before = engine.results.size
        repeat(8) { vm.reclaimWakeMicForForeground() }
        runCurrent()
        assertEquals(1, waits)
        assertEquals(before, engine.results.size)
        vm.setMicEnabled(false)
        released.complete(Unit)
        runCurrent()
        assertEquals(before, engine.results.size)
        assertFalse(engine.isListening.value)
    } }
    @Test fun completeOnlyProviderAnswerIsVisibleAndSpoken() = runTest { withVm { vm, _, tts ->
        vm.setSpeechMode(com.example.meowmba.ui.companion.SpeechMode.ALWAYS)
        vm.currentProvider = Provider(flowOf(ModelResponse.Complete("The sky scatters blue light.")))
        vm.onUserTextSubmitted("why is the sky blue")
        runCurrent()
        assertEquals("The sky scatters blue light.", vm.uiState.value.liveAssistantReply)
        assertEquals(listOf("The sky scatters blue light."), tts.spokenTexts)
        assertNull(vm.uiState.value.errorMessage)
    } }
    @Test fun similarExplicitTypedQuestionsAreSeparateTurns() = runTest { withVm { vm, _, tts ->
        vm.setSpeechMode(com.example.meowmba.ui.companion.SpeechMode.ALWAYS)
        vm.currentProvider = Provider(flowOf(ModelResponse.Complete("Here is the answer.")))
        vm.onUserTextSubmitted("why is the moon bright"); runCurrent()
        vm.onUserTextSubmitted("why is venus bright"); runCurrent()
        assertEquals(2, tts.spokenTexts.size)
    } }
    @Test fun finalCorrectionReplacesDraftAndDuplicateTerminalCannotSpeakAgain() = runTest { withVm { vm, _, tts ->
        vm.setSpeechMode(com.example.meowmba.ui.companion.SpeechMode.ALWAYS)
        vm.currentProvider = Provider(flowOf(
            ModelResponse.Partial("The planet is entirely made of a very unusual substance. "),
            ModelResponse.Complete("The planet is rocky."),
            ModelResponse.Complete("A duplicate must not replace this.")))
        vm.onUserTextSubmitted("why is the planet solid")
        runCurrent()
        assertEquals("The planet is rocky.", vm.uiState.value.liveAssistantReply)
        assertEquals("The planet is rocky.", tts.spokenTexts.last())
        assertFalse(tts.spokenTexts.any { it.contains("duplicate") })
    } }
    @Test fun incompleteStreamKeepsActualPartialWithFailureNotice() = runTest { withVm { vm, _, _ ->
        vm.currentProvider = Provider(flowOf(ModelResponse.Partial("This is the part that arrived")))
        vm.onUserTextSubmitted("why do stars shine")
        runCurrent()
        assertTrue(vm.uiState.value.liveAssistantReply.orEmpty().contains("This is the part that arrived"))
        assertTrue(vm.uiState.value.liveAssistantReply.orEmpty().contains("ended before completion"))
        assertEquals(InteractionState.OFFLINE, vm.uiState.value.interactionState)
    } }
    @Test fun typedReplyHonorsImportantModeAndDoesNotLeaveThinkingStuck() = runTest { withVm { vm, _, tts ->
        vm.currentProvider = Provider(flowOf(ModelResponse.Complete("This reply stays in chat.")))
        vm.onUserTextSubmitted("why is the sky blue"); runCurrent()
        assertEquals("This reply stays in chat.", vm.uiState.value.liveAssistantReply)
        assertTrue(tts.spokenTexts.isEmpty())
        assertEquals(InteractionState.IDLE, vm.uiState.value.interactionState)
    } }
    @Test fun safetyClassifierLabelsNeverLeakIntoChatOrSpeech() = runTest { withVm { vm, _, tts ->
        vm.setSpeechMode(com.example.meowmba.ui.companion.SpeechMode.ALWAYS)
        vm.currentProvider = Provider(flowOf(ModelResponse.Partial("User Safety: "), ModelResponse.Complete("User Safety: safe")))
        vm.onUserTextSubmitted("why is the sky blue"); runCurrent()
        assertTrue(tts.spokenTexts.isEmpty())
        assertNotEquals("User Safety: safe", vm.uiState.value.liveAssistantReply)
        assertTrue(vm.uiState.value.errorMessage.orEmpty().contains("classification labels"))
    } }
    @Test fun quietStopsSpeechAndNewTypedAddressReleasesTheLatch() = runTest { withVm { vm, _, tts ->
        vm.setSpeechMode(com.example.meowmba.ui.companion.SpeechMode.ALWAYS)
        vm.currentProvider = Provider(flowOf(ModelResponse.Complete("An answer.")))
        vm.onUserTextSubmitted("why are trees green"); runCurrent()
        val before = tts.spokenTexts.size
        vm.onUserTextSubmitted("be quiet"); runCurrent()
        assertEquals(before, tts.spokenTexts.size)
        assertTrue(vm.uiState.value.liveAssistantReply.orEmpty().contains("stay quiet"))
        vm.onUserTextSubmitted("why is grass green"); runCurrent()
        assertEquals(before + 1, tts.spokenTexts.size)
    } }
    @Test fun mutedFinalReplyReleasesThinkingImmediately() = runTest { withVm { vm, _, tts ->
        vm.setMuted(true)
        vm.currentProvider = Provider(flowOf(ModelResponse.Complete("The Moon reflects sunlight.")))
        vm.onUserTextSubmitted("why is the moon bright")
        runCurrent()
        assertEquals(InteractionState.IDLE, vm.uiState.value.interactionState)
        assertEquals("The Moon reflects sunlight.", vm.uiState.value.liveAssistantReply)
        assertTrue(tts.spokenTexts.isEmpty())
    } }
    @Test fun mutedDirectCommandReleasesListeningImmediately() = runTest { withVm { vm, engine, _ ->
        vm.setMuted(true)
        vm.onMicClick()
        engine.results.last().invoke("what time is it")
        runCurrent()
        assertEquals(InteractionState.IDLE, vm.uiState.value.interactionState)
        assertTrue(vm.uiState.value.liveAssistantReply.orEmpty().any { it.isDigit() })
    } }
    @Test fun interruptionWithoutStopCallbackDoesNotDiscardNextPlaybackCompletion() = runTest { withVm { vm, engine, tts ->
        vm.onUserTextSubmitted("what time is it")
        tts.onSpeechStarted?.invoke()
        vm.interrupt()
        engine.results.last().invoke("what day is it")
        tts.onSpeechStarted?.invoke()
        assertEquals(InteractionState.SPEAKING, vm.uiState.value.interactionState)
        tts.onSpeechFinished?.invoke()
        assertNotEquals(InteractionState.SPEAKING, vm.uiState.value.interactionState)
    } }
    @Test fun latePlaybackCompletionCannotReplaceCurrentMicrophoneCapture() = runTest { withVm { vm, engine, tts ->
        vm.setConversationMode(true)
        vm.onMicClick()
        val count = engine.results.size
        tts.onSpeechFinished?.invoke()
        runCurrent()
        assertEquals(count, engine.results.size)
        assertEquals(InteractionState.LISTENING, vm.uiState.value.interactionState)
    } }
    @Test fun oldAlwaysOnErrorCannotClearReplacementManualCapture() = runTest { withVm { vm, engine, _ ->
        vm.reclaimWakeMicForForeground()
        runCurrent()
        val old = engine.errors.last()
        vm.onMicClick()
        assertEquals(InteractionState.LISTENING, vm.uiState.value.interactionState)
        val stops = engine.stops
        old(7)
        assertEquals(InteractionState.LISTENING, vm.uiState.value.interactionState)
        assertEquals(stops, engine.stops)
    } }
    @Test fun callListensWithoutGreetingAndHangupDiscardsLateSpeechAndModelOutput() = runTest { withVm { vm, engine, tts ->
        val finish = CompletableDeferred<Unit>()
        vm.currentProvider = Provider(flow {
            emit(ModelResponse.Partial("Once the dough has doubled in size, put"))
            finish.await()
            emit(ModelResponse.Complete("Once the dough has doubled in size, put it in the oven."))
        })
        vm.toggleCallMode()
        advanceTimeBy(200); runCurrent()
        assertTrue(engine.isListening.value)
        assertTrue(tts.spokenTexts.isEmpty())
        val oldMic = engine.results.last()
        oldMic("my bread is ready")
        runCurrent()
        assertEquals(listOf("Once the dough has doubled in size,"), tts.spokenTexts)
        vm.toggleCallMode()
        oldMic("why is my bread rising")
        finish.complete(Unit); runCurrent()
        assertFalse(vm.uiState.value.callMode)
        assertEquals(InteractionState.IDLE, vm.uiState.value.interactionState)
        assertNull(vm.uiState.value.liveAssistantReply)
        assertEquals(1, tts.spokenTexts.size)
    } }
    @Test fun disablingTheMicEndsTheCallAndFencesTheRecorder() = runTest { withVm { vm, engine, tts ->
        vm.toggleCallMode()
        advanceTimeBy(200); runCurrent()
        val oldMic = engine.results.last()
        vm.setMicEnabled(false)
        oldMic("what time is it")
        runCurrent()
        assertFalse(vm.uiState.value.callMode)
        assertFalse(engine.isListening.value)
        assertEquals(InteractionState.MUTED, vm.uiState.value.interactionState)
        assertTrue(tts.spokenTexts.isEmpty())
    } }
    @Test fun callKeepsTheRunningBargeInMicForTheNextTurn() = runTest { withVm { vm, engine, tts ->
        vm.setBargeIn(true)
        vm.toggleCallMode()
        advanceTimeBy(200); runCurrent()
        tts.onSpeechStarted?.invoke()
        runCurrent()
        assertTrue(engine.isListening.value)
        val stops = engine.stops
        val duringSpeech = engine.results.last()
        tts.onSpeechFinished?.invoke()
        runCurrent()
        assertTrue(engine.isListening.value)
        assertEquals(stops, engine.stops)
        assertEquals(InteractionState.LISTENING, vm.uiState.value.interactionState)
        duringSpeech("end the call")
        assertTrue(vm.uiState.value.callMode)
        engine.results.last().invoke("end the call")
        runCurrent()
        assertFalse(vm.uiState.value.callMode)
    } }
    @Test fun callMicrophoneCanSubmitAndCancelWedgedAlwaysOnFinalization() = runTest { withVm { vm, engine, tts ->
        vm.toggleCallMode()
        tts.onSpeechStarted?.invoke(); tts.onSpeechFinished?.invoke()
        advanceTimeBy(2_001); runCurrent() // Wait for the bounded recorder handoff, not a stale partial.
        assertTrue(engine.isListening.value)
        engine.partialResults.value = "please tell me the weather"
        runCurrent()
        assertEquals(InteractionState.LISTENING, vm.uiState.value.interactionState)
        vm.onChatMicClick()
        assertEquals(1, engine.submissions)
        vm.onChatMicClick()
        assertEquals(1, engine.submissions)
        assertNotEquals(InteractionState.LISTENING, vm.uiState.value.interactionState)
    } }
    @Test fun directReplyStillAppearsAfterBackgroundMicHandoff() = runTest { withVm { vm, _, tts ->
        vm.handOffListeningToBackground()
        vm.onUserTextSubmitted("what time is it")
        runCurrent()
        assertTrue(vm.uiState.value.liveAssistantReply.orEmpty().any { it.isDigit() })
        assertTrue(tts.spokenTexts.isEmpty())
    } }
    @Test fun askedAboutStateInACallAnswersOfflineAndDoesNotEnableCamera() = runTest { withVm { vm, engine, tts ->
        vm.currentProvider = Provider(flow { error("state question should bypass inference") })
        vm.setCameraEnabled(false)
        vm.toggleCallMode()
        advanceTimeBy(200); runCurrent()
        engine.results.last()("How are you feeling?")
        runCurrent()
        assertEquals(1, tts.spokenTexts.size)
        assertEquals(tts.spokenTexts.single(), vm.uiState.value.liveAssistantReply)
        assertFalse(vm.uiState.value.isCameraEnabled)
        vm.toggleCallMode()
    } }

    @Test fun verifiedLocalStartupCanFinishAfterTheOriginalIdleDeadline() = runTest { withVm { vm, _, tts ->
        vm.setSpeechMode(com.example.meowmba.ui.companion.SpeechMode.ALWAYS)
        vm.currentProvider = Provider(flow {
            delay(30_000)
            emit(ModelResponse.Progress("Preparing local model… 50%"))
            delay(30_000)
            emit(ModelResponse.Progress("Local model verified. Loading it now…"))
            delay(22_000)
            emit(ModelResponse.Complete("Rain falls from clouds."))
        })
        vm.onUserTextSubmitted("why does it rain")
        advanceTimeBy(46_000); runCurrent()
        assertEquals(InteractionState.THINKING, vm.uiState.value.interactionState)
        assertTrue(tts.spokenTexts.isEmpty())
        advanceTimeBy(37_000); runCurrent()
        assertEquals("Rain falls from clouds.", vm.uiState.value.liveAssistantReply)
        assertEquals(listOf("Rain falls from clouds."), tts.spokenTexts)
    } }
    @Test fun hungDirectAnswerTimesOutAndLateFinalCannotResurrectIt() = runTest { withVm { vm, _, tts ->
        val answer = CompletableDeferred<Unit>()
        vm.currentProvider = Provider(flow { answer.await(); emit(ModelResponse.Complete("Too late")) })
        vm.onUserTextSubmitted("why is water wet")
        runCurrent()
        assertEquals(InteractionState.THINKING, vm.uiState.value.interactionState)
        advanceTimeBy(45_001); runCurrent()
        assertEquals(InteractionState.IDLE, vm.uiState.value.interactionState)
        assertTrue(vm.uiState.value.liveAssistantReply.orEmpty().contains("too long"))
        answer.complete(Unit); runCurrent()
        assertFalse(tts.spokenTexts.contains("Too late"))
        assertFalse(vm.uiState.value.liveAssistantReply.orEmpty().contains("Too late"))
    } }
}
