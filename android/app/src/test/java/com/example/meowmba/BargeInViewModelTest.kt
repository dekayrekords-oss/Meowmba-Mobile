package com.example.meowmba

import androidx.lifecycle.viewModelScope
import android.content.Context
import com.example.meowmba.core.agent.ModelProvider
import com.example.meowmba.core.agent.ModelResponse
import com.example.meowmba.core.audio.BargeInPartialPolicy
import com.example.meowmba.core.audio.SelfVoiceFilter
import com.example.meowmba.core.audio.SpeechEngine
import com.example.meowmba.core.audio.SpeechSynthesizer
import com.example.meowmba.core.audio.SpokenInterruptionSensitivity
import com.example.meowmba.core.security.SecureStorageManager
import com.example.meowmba.ui.companion.CompanionViewModel
import com.example.meowmba.ui.companion.InteractionState
import com.example.meowmba.ui.companion.SpeechMode
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.`when`
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify

/** Deterministic selected-engine ownership tests; no mic, JNI, models or network. */
@OptIn(ExperimentalCoroutinesApi::class)
class BargeInViewModelTest {
    private class ContinuousEngine : SpeechEngine {
        override val continuousCapture = true
        override val deliversFinalResults = true
        override val isListening = MutableStateFlow(false)
        override val partialResults = MutableStateFlow("")
        val results = mutableListOf<(String) -> Unit>()
        val errors = mutableListOf<(Int) -> Unit>()
        var starts = 0
        var swaps = 0
        var stops = 0
        override fun startListening(onResult: (String) -> Unit, onError: (Int) -> Unit) {
            starts++; results += onResult; errors += onError
            partialResults.value = ""; isListening.value = true
        }
        override fun swapCallbacks(onResult: (String) -> Unit, onError: (Int) -> Unit) {
            swaps++; results += onResult; errors += onError
        }
        override fun stopListening() {
            stops++; isListening.value = false; partialResults.value = ""
        }
        override fun destroy() = stopListening()
    }

    private class Playback : SpeechSynthesizer {
        override var onSpeechStarted: (() -> Unit)? = null
        override var onSpeechFinished: (() -> Unit)? = null
        override var onWordBoundary: ((Int, Int) -> Unit)? = null
        val spoken = mutableListOf<String>()
        var stops = 0
        var finishSynchronouslyOnStop = false
        override fun speak(text: String) { spoken += text }
        override fun stop() { stops++; if (finishSynchronouslyOnStop) onSpeechFinished?.invoke() }
        override fun shutdown() = Unit
    }

    private class Provider : ModelProvider {
        override val name = "Synthetic provider"
        var requests = 0
        var beforeReply: (() -> Unit)? = null
        override fun generateStreaming(prompt: String): Flow<ModelResponse> = flow {
            requests++
            beforeReply?.invoke()
            emit(ModelResponse.Complete("This is the completed synthetic answer."))
        }
        override suspend fun generate(prompt: String): ModelResponse = ModelResponse.Complete("{\"tool\":null}")
    }

    private suspend fun TestScope.withVm(
        enableInterruption: Boolean = true,
        storage: SecureStorageManager? = null,
        body: suspend TestScope.(CompanionViewModel, ContinuousEngine, Playback, Provider) -> Unit,
    ) {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        System.setProperty("meowmba.idleAnimations", "false")
        val engine = ContinuousEngine()
        val playback = Playback()
        val provider = Provider()
        // No platform speechService: this reproduces the missing Sherpa-like
        // selected-engine collector rather than accidentally testing the old lane.
        val vm = CompanionViewModel(captureEngine = engine, ttsManager = playback, secureStorage = storage,
            ioDispatcher = dispatcher, elapsedRealtimeMs = { testScheduler.currentTime })
        vm.setSpeechMode(SpeechMode.ALWAYS)
        vm.currentProvider = provider
        if (enableInterruption) {
            vm.setInterruptionSensitivity(SpokenInterruptionSensitivity.HIGH)
            vm.setBargeIn(true)
        }
        try { body(vm, engine, playback, provider) }
        finally { vm.viewModelScope.cancel(); Dispatchers.resetMain() }
    }

    private fun trackReply(vm: CompanionViewModel, text: String) {
        val filter = CompanionViewModel::class.java.getDeclaredField("selfVoiceFilter")
            .apply { isAccessible = true }.get(vm) as SelfVoiceFilter
        filter.begin(text)
    }

    private fun memoryPreferences(values: MutableMap<String, Any>): SecureStorageManager {
        val storage = mock(SecureStorageManager::class.java)
        `when`(storage.context).thenReturn(mock(Context::class.java))
        `when`(storage.getBooleanPreference(anyString(), anyBoolean())).thenAnswer {
            values[it.getArgument<String>(0)] as? Boolean ?: it.getArgument<Boolean>(1)
        }
        `when`(storage.getPreference(anyString())).thenAnswer { values[it.getArgument<String>(0)] as? String }
        doAnswer { values[it.getArgument<String>(0)] = it.getArgument<Boolean>(1); null }
            .`when`(storage).saveBooleanPreference(anyString(), anyBoolean())
        doAnswer { values[it.getArgument<String>(0)] = it.getArgument<String>(1); null }
            .`when`(storage).savePreference(anyString(), anyString())
        return storage
    }

    @Test fun freshDefaultOffDoesNotOpenPlaybackCaptureOrInterruptNovelSpeech() = runTest {
        withVm(enableInterruption = false) { vm, engine, playback, provider ->
            assertFalse(vm.uiState.value.bargeInEnabled)
            assertEquals(SpokenInterruptionSensitivity.BALANCED, vm.uiState.value.features.interruptionSensitivity)
            playback.onSpeechStarted?.invoke(); runCurrent()
            val stops = playback.stops
            engine.partialResults.value = "please explain the moon"
            advanceTimeBy(1_000); runCurrent()
            assertEquals(stops, playback.stops)
            assertTrue(engine.results.isEmpty())
            assertFalse(engine.isListening.value)
            assertEquals(0, provider.requests)
            assertEquals(InteractionState.SPEAKING, vm.uiState.value.interactionState)
        }
    }

    @Test fun legacyDefaultTrueDoesNotOptIntoNewInterruptionAndNewChoicesPersist() = runTest {
        val values = mutableMapOf<String, Any>("barge_in" to true, "onboarding_done" to true,
            "microphone_killed" to false, "existing_feature_choice" to "retained")
        val storage = memoryPreferences(values)
        withVm(enableInterruption = false, storage = storage) { vm, _, _, _ ->
            assertFalse(vm.uiState.value.bargeInEnabled)
            assertFalse(values.containsKey("spoken_interruption_enabled_v2"))
            verify(storage, never()).getBooleanPreference("barge_in", true)
            vm.setBargeIn(true)
            vm.setInterruptionSensitivity(SpokenInterruptionSensitivity.LOW)
            assertEquals(true, values["spoken_interruption_enabled_v2"])
            assertEquals("low", values["spoken_interruption_sensitivity_v2"])
            assertEquals("retained", values["existing_feature_choice"])
        }
        withVm(enableInterruption = false, storage = storage) { vm, _, _, _ ->
            assertTrue(vm.uiState.value.bargeInEnabled)
            assertEquals(SpokenInterruptionSensitivity.LOW, vm.uiState.value.features.interruptionSensitivity)
            vm.setBargeIn(false)
        }
        withVm(enableInterruption = false, storage = storage) { vm, _, _, _ ->
            assertFalse(vm.uiState.value.bargeInEnabled)
            assertEquals(SpokenInterruptionSensitivity.LOW, vm.uiState.value.features.interruptionSensitivity)
        }
    }

    @Test fun manualInterruptStillStopsOutputWhenSpokenInterruptionIsOff() = runTest {
        withVm(enableInterruption = false) { vm, engine, playback, _ ->
            playback.onSpeechStarted?.invoke(); runCurrent()
            val stops = playback.stops
            vm.interrupt(); runCurrent()
            assertEquals(stops + 1, playback.stops)
            assertEquals(InteractionState.LISTENING, vm.uiState.value.interactionState)
            assertTrue(engine.isListening.value)
            assertFalse(vm.uiState.value.bargeInEnabled)
        }
    }

    @Test fun unknownSavedSensitivityFallsBackWithoutEnablingInterruption() = runTest {
        val values = mutableMapOf<String, Any>("onboarding_done" to true, "microphone_killed" to false,
            "spoken_interruption_sensitivity_v2" to "unknown-future-value")
        withVm(enableInterruption = false, storage = memoryPreferences(values)) { vm, _, _, _ ->
            assertFalse(vm.uiState.value.bargeInEnabled)
            assertEquals(SpokenInterruptionSensitivity.BALANCED, vm.uiState.value.features.interruptionSensitivity)
            assertFalse(values.containsKey("spoken_interruption_enabled_v2"))
        }
    }

    @Test fun completedReplyFollowUpStillListensWithSpokenInterruptionOff() = runTest {
        withVm(enableInterruption = false) { vm, engine, playback, _ ->
            vm.setConversationMode(true)
            playback.onSpeechStarted?.invoke(); runCurrent()
            playback.onSpeechFinished?.invoke(); runCurrent()
            advanceTimeBy(150); runCurrent()
            assertFalse(vm.uiState.value.bargeInEnabled)
            assertEquals(InteractionState.LISTENING, vm.uiState.value.interactionState)
            assertTrue(engine.isListening.value)
        }
    }

    @Test fun enablingDuringPlaybackStartsWatchAndDisablingLeavesReplyRunning() = runTest {
        withVm(enableInterruption = false) { vm, engine, playback, _ ->
            playback.onSpeechStarted?.invoke(); runCurrent()
            val outputStops = playback.stops
            assertFalse(engine.isListening.value)
            vm.setBargeIn(true); runCurrent()
            assertTrue(engine.isListening.value)
            engine.partialResults.value = "please explain the moon"; runCurrent()
            vm.setBargeIn(false)
            advanceTimeBy(1_000); runCurrent()
            assertEquals(outputStops, playback.stops)
            assertEquals(InteractionState.SPEAKING, vm.uiState.value.interactionState)
            assertFalse(engine.isListening.value)
        }
    }

    @Test fun sensitivityChangeCancelsOldCandidateWithoutRestartingRecorderOrReply() = runTest {
        withVm { vm, engine, playback, provider ->
            playback.onSpeechStarted?.invoke(); runCurrent()
            engine.partialResults.value = "please explain the moon"; runCurrent()
            advanceTimeBy(100); runCurrent()
            val starts = engine.starts
            val captureStops = engine.stops
            val outputStops = playback.stops
            vm.setInterruptionSensitivity(SpokenInterruptionSensitivity.LOW)
            advanceTimeBy(150); runCurrent()
            assertEquals(outputStops, playback.stops)
            assertEquals(starts, engine.starts)
            assertEquals(captureStops, engine.stops)
            engine.partialResults.value = "please explain the moon again"; runCurrent()
            advanceTimeBy(599); runCurrent()
            assertEquals(outputStops, playback.stops)
            advanceTimeBy(2); runCurrent()
            assertEquals(outputStops + 1, playback.stops)
            assertEquals(0, provider.requests)
        }
    }

    @Test fun turningOffOrChangingSensitivityDoesNotCancelTransferredUserUtterance() = runTest {
        withVm { vm, engine, playback, provider ->
            playback.onSpeechStarted?.invoke(); runCurrent()
            engine.partialResults.value = "please explain the moon"; runCurrent()
            advanceTimeBy(181); runCurrent()
            val captureStops = engine.stops
            val starts = engine.starts
            vm.setBargeIn(false)
            vm.setInterruptionSensitivity(SpokenInterruptionSensitivity.LOW)
            assertEquals(captureStops, engine.stops)
            assertEquals(starts, engine.starts)
            assertTrue(engine.isListening.value)
            assertEquals(InteractionState.LISTENING, vm.uiState.value.interactionState)
            engine.results.last().invoke("why does the moon change shape"); runCurrent()
            assertEquals(1, provider.requests)
        }
    }

    @Test fun stableNovelSherpaPartialStopsOutputAndTransfersRecorderWithoutExecutingDraft() = runTest {
        withVm { vm, engine, playback, provider ->
            playback.onSpeechStarted?.invoke(); runCurrent()
            val starts = engine.starts
            val stops = engine.stops
            val outputStops = playback.stops
            engine.partialResults.value = "please open the calendar"
            runCurrent(); advanceTimeBy(BargeInPartialPolicy.DEFAULT_STABLE_MS - 1); runCurrent()
            assertEquals(outputStops, playback.stops)
            advanceTimeBy(2); runCurrent()
            assertEquals(outputStops + 1, playback.stops)
            assertEquals(InteractionState.LISTENING, vm.uiState.value.interactionState)
            assertEquals(starts, engine.starts)
            assertEquals(stops, engine.stops)
            assertEquals(1, engine.swaps)
            assertTrue(engine.isListening.value)
            assertEquals(0, provider.requests)
            assertTrue(playback.spoken.isEmpty())
            // A final correction, not the earlier actionable draft, owns routing.
            engine.results.last().invoke("why does the moon change shape")
            runCurrent()
            assertEquals(1, provider.requests)
            assertTrue(playback.spoken.any { it.contains("completed synthetic answer") })
        }
    }

    @Test fun explicitNonEchoWakePartialRetainsImmediateInterruption() = runTest {
        withVm { vm, engine, playback, provider ->
            playback.onSpeechStarted?.invoke(); runCurrent()
            val stops = playback.stops
            engine.partialResults.value = "hey meow"
            runCurrent()
            assertEquals(stops + 1, playback.stops)
            assertEquals(InteractionState.LISTENING, vm.uiState.value.interactionState)
            assertEquals(0, provider.requests)
        }
    }

    @Test fun ownReplyAndItsWakeOrStopWordsNeverBypassEchoFilter() = runTest {
        withVm { vm, engine, playback, provider ->
            val text = "Meow can stop talking about the calendar now"
            trackReply(vm, text)
            playback.onSpeechStarted?.invoke(); runCurrent()
            val stops = playback.stops
            for (partial in listOf(text, "meow", "stop")) {
                engine.partialResults.value = partial
                runCurrent(); advanceTimeBy(250); runCurrent()
            }
            assertEquals(stops, playback.stops)
            assertEquals(InteractionState.SPEAKING, vm.uiState.value.interactionState)
            assertEquals(0, provider.requests)
        }
    }

    @Test fun disablingBargeInCancelsCandidateAndRejectsOldFinal() = runTest {
        withVm { vm, engine, playback, provider ->
            playback.onSpeechStarted?.invoke(); runCurrent()
            val oldFinal = engine.results.last()
            engine.partialResults.value = "please explain the stars"; runCurrent()
            vm.setBargeIn(false)
            val stops = playback.stops
            advanceTimeBy(250); runCurrent()
            oldFinal("why does the moon change shape")
            assertEquals(stops, playback.stops)
            assertEquals(0, provider.requests)
            assertEquals(InteractionState.SPEAKING, vm.uiState.value.interactionState)
            assertFalse(engine.isListening.value)
        }
    }

    @Test fun microphoneOffCancelsPartialTimerAndOldCallbacks() = runTest {
        withVm { vm, engine, playback, provider ->
            playback.onSpeechStarted?.invoke(); runCurrent()
            val oldFinal = engine.results.last()
            engine.partialResults.value = "please explain the stars"; runCurrent()
            vm.setMicEnabled(false)
            val stops = playback.stops
            advanceTimeBy(250); runCurrent()
            oldFinal("why does the moon change shape")
            assertEquals(stops, playback.stops)
            assertEquals(0, provider.requests)
            assertFalse(engine.isListening.value)
            assertFalse(vm.uiState.value.isMicEnabled)
        }
    }

    @Test fun transferredRecorderIgnoresOldInterruptionFinalAndLatePlaybackCompletion() = runTest {
        withVm { vm, engine, playback, provider ->
            playback.finishSynchronouslyOnStop = true
            playback.onSpeechStarted?.invoke(); runCurrent()
            val oldFinal = engine.results.last()
            engine.partialResults.value = "please explain the stars"
            runCurrent(); advanceTimeBy(181); runCurrent()
            val starts = engine.starts
            val stops = engine.stops
            val outputStops = playback.stops
            oldFinal("why does the moon change shape")
            playback.onSpeechFinished?.invoke()
            runCurrent()
            assertEquals(0, provider.requests)
            assertEquals(starts, engine.starts)
            assertEquals(stops, engine.stops)
            assertEquals(outputStops, playback.stops)
            assertTrue(engine.isListening.value)
            assertEquals(InteractionState.LISTENING, vm.uiState.value.interactionState)
        }
    }

    @Test fun nextTtsChunkRetiresOldFollowUpBeforeOpeningNewWatch() = runTest {
        withVm { vm, engine, playback, provider ->
            vm.setConversationMode(true)
            playback.onSpeechStarted?.invoke(); runCurrent()
            playback.onSpeechFinished?.invoke(); runCurrent()
            assertEquals(InteractionState.LISTENING, vm.uiState.value.interactionState)
            val oldFollowFinal = engine.results.last()
            playback.onSpeechStarted?.invoke(); runCurrent()
            val starts = engine.starts
            val stops = engine.stops
            val outputStops = playback.stops
            // Both the old capture watchdog and its follow-up timeout used to
            // be able to stop this same recorder after a streamed TTS gap.
            advanceTimeBy(8_100); runCurrent()
            oldFollowFinal("why does the moon change shape")
            assertEquals(starts, engine.starts)
            assertEquals(stops, engine.stops)
            assertEquals(outputStops, playback.stops)
            assertTrue(engine.isListening.value)
            assertEquals(InteractionState.SPEAKING, vm.uiState.value.interactionState)
            assertEquals(0, provider.requests)
        }
    }

    @Test fun ordinaryNonEchoFinalCanInterruptWithoutWakeOrStopPhrase() = runTest {
        withVm { _, engine, playback, provider ->
            playback.onSpeechStarted?.invoke(); runCurrent()
            val stops = playback.stops
            val captureStops = engine.stops
            val oldFinal = engine.results.last()
            provider.beforeReply = {
                // The final first retires the interrupted reply, then the normal
                // answer path supersedes again to establish its new response epoch.
                // Both idempotent playback stops must precede any new output.
                assertEquals(stops + 2, playback.stops)
                assertEquals(captureStops + 1, engine.stops)
                assertTrue(playback.spoken.isEmpty())
            }
            oldFinal("why does the moon change shape")
            runCurrent()
            assertEquals(stops + 2, playback.stops)
            assertEquals(1, provider.requests)
            assertEquals(1, playback.spoken.size)
            val stoppedAfterReply = playback.stops
            oldFinal("why does the moon change shape")
            runCurrent()
            assertEquals(stoppedAfterReply, playback.stops)
            assertEquals(captureStops + 1, engine.stops)
            assertEquals(1, provider.requests)
            assertEquals(1, playback.spoken.size)
        }
    }
}
