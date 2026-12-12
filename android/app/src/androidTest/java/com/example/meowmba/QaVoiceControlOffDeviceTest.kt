package com.example.meowmba

import android.Manifest
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import com.example.meowmba.core.agent.LocalInferenceCancellation
import com.example.meowmba.core.agent.ModelProvider
import com.example.meowmba.core.agent.ModelResponse
import com.example.meowmba.core.audio.SherpaAsrEngine
import com.example.meowmba.core.audio.SpeechAudioCapture
import com.example.meowmba.core.audio.SpeechEngine
import com.example.meowmba.core.audio.TextToSpeechManager
import com.example.meowmba.ui.companion.CompanionViewModel
import com.example.meowmba.ui.companion.InteractionState
import com.example.meowmba.ui.companion.SpeechMode
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.ConcurrentHashMap

/** OFF policy lifecycle, not acoustic recognition: no external clip, owner storage or model service. */
class QaVoiceControlOffDeviceTest {
    private class Capture(private val real: SherpaAsrEngine) :
        SpeechEngine by real, SpeechAudioCapture by real {
        val starts = AtomicInteger()
        override fun startListening(onResult: (String) -> Unit, onError: (Int) -> Unit) {
            starts.incrementAndGet()
            real.startListening(onResult, onError)
        }
    }

    private fun watchActive(vm: CompanionViewModel): Boolean {
        fun field(name: String): Any? = CompanionViewModel::class.java.getDeclaredField(name)
            .apply { isAccessible = true }.get(vm)
        return field("interruptionEngine") != null ||
            (field("interruptionPartialJob") as? Job)?.isActive == true ||
            (field("interruptionStabilityJob") as? Job)?.isActive == true
    }

    @Test fun defaultOffKeepsPlaybackHalfDuplexAndManualStopAndFollowUpStillWork() = runBlocking {
        Qa229DeviceGuard.requireTarget()
        assertTrue("Wrong dedicated QA profile", BuildConfig.VERSION_NAME in setOf("2.0.30-qa245-voice2", "2.0.30-qa245-memory-release1"))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertEquals("Existing microphone permission required; never grant it here", PackageManager.PERMISSION_GRANTED,
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val sherpa = SherpaAsrEngine(context, scope)
        val capture = Capture(sherpa)
        val store = ViewModelStore()
        val offlineReady = CompletableDeferred<Boolean>()
        val playbackStage = AtomicInteger(1)
        val startedStages = ConcurrentHashMap.newKeySet<Int>()
        val finishedStages = ConcurrentHashMap.newKeySet<Int>()
        val producerRequests = AtomicInteger()
        val producerObservedStop = AtomicBoolean()
        val stopSignal = AtomicReference<LocalInferenceCancellation?>()
        val main = Handler(Looper.getMainLooper())
        lateinit var vm: CompanionViewModel
        val tts = TextToSpeechManager(context, platformFactory = { application, initialized ->
            var engine: TextToSpeech? = null
            engine = TextToSpeech(application) { status -> main.post {
                val candidate = if (status == TextToSpeech.SUCCESS) runCatching {
                    engine?.voices?.filter { !it.isNetworkConnectionRequired && it.locale.language == "en" }
                        ?.maxByOrNull { it.quality }
                }.getOrNull() else null
                val installed = candidate != null &&
                    TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in candidate.features.orEmpty() &&
                    runCatching { engine?.isLanguageAvailable(candidate.locale) ?: TextToSpeech.LANG_NOT_SUPPORTED }
                        .getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED) >= TextToSpeech.LANG_AVAILABLE
                offlineReady.complete(installed)
                initialized(if (installed) status else TextToSpeech.ERROR)
            } }
            checkNotNull(engine)
        }, neuralEnabled = { false })
        val longReply = ("Gentle rivers travel beyond peaceful gardens while silver stars shimmer above quiet hills. ").repeat(16)
        val provider = object : ModelProvider {
            override val name = "Synthetic bounded local OFF-policy producer"
            override suspend fun generate(prompt: String): ModelResponse = ModelResponse.Complete("{\"tool\":null}")
            override fun generateStreaming(prompt: String): Flow<ModelResponse> = flow {
                when (producerRequests.incrementAndGet()) {
                    1 -> {
                        val stop = checkNotNull(currentCoroutineContext()[LocalInferenceCancellation])
                        stopSignal.set(stop)
                        emit(ModelResponse.Partial(longReply))
                        withTimeout(30_000) { while (!stop.isStopRequested) delay(20) }
                        producerObservedStop.set(true)
                        emit(ModelResponse.Partial("__STALE_OFF_POLICY_PACKET__"))
                    }
                    2, 3 -> emit(ModelResponse.Complete("All done."))
                    else -> error("Unexpected room utterance or duplicate route; quiet test window required")
                }
            }
        }
        val oldIdle = System.getProperty("meowmba.idleAnimations")
        System.setProperty("meowmba.idleAnimations", "false")
        var completed = false
        try {
            withTimeout(40_000) {
                assertTrue("Installed local streaming recognition model unavailable", sherpa.isAvailable)
                instrumentation.runOnMainSync {
                    vm = ViewModelProvider(store, object : ViewModelProvider.Factory {
                        @Suppress("UNCHECKED_CAST")
                        override fun <T : ViewModel> create(modelClass: Class<T>): T = CompanionViewModel(
                            captureEngine = capture, ttsManager = tts, secureStorage = null, memoryRepository = null,
                            elapsedRealtimeMs = SystemClock::elapsedRealtime) as T
                    })[CompanionViewModel::class.java]
                    assertFalse("Fresh null-storage default must be spoken interruption OFF", vm.uiState.value.bargeInEnabled)
                    vm.setBargeIn(false) // Explicitly preserve OFF; never enable the experimental path.
                    vm.setConversationMode(false)
                    vm.setSpeechMode(SpeechMode.ALWAYS)
                    assertTrue("Fixture requires existing in-memory mic enablement", vm.uiState.value.isMicEnabled)
                    vm.currentProvider = provider
                    val productionStarted = tts.onSpeechStarted
                    val productionFinished = tts.onSpeechFinished
                    tts.onSpeechStarted = {
                        productionStarted?.invoke()
                        val stage = playbackStage.get()
                        // A streamed reply can start several queued sentences.
                        if (startedStages.add(stage)) println("VOICE_OFF_TTS_STARTED_STAGE=$stage")
                    }
                    tts.onSpeechFinished = {
                        val stage = playbackStage.get()
                        val managerIdle = !tts.isSpeaking()
                        if (stage >= 2 && stage in startedStages && managerIdle && finishedStages.add(stage)) {
                            // Log the actual completion callback before the production
                            // handler can synchronously open its follow-up recorder.
                            println("VOICE_OFF_TTS_FINISHED_STAGE=$stage")
                        }
                        productionFinished?.invoke()
                    }
                    println("VOICE_OFF_DEFAULT_OFF=true")
                    vm.onUserTextSubmitted("Describe a calm outdoor landscape at length.")
                }
                assumeTrue("No already-installed offline English voice; no download/network voice allowed",
                    withTimeout(8_000) { offlineReady.await() })
                println("VOICE_OFF_OFFLINE_READY=true")
                withTimeout(12_000) { while (1 !in startedStages || stopSignal.get() == null) delay(20) }
                val captureStartsBefore = capture.starts.get()
                val began = SystemClock.elapsedRealtime()
                println("VOICE_OFF_OFF_WINDOW_BEGIN=true")
                while (SystemClock.elapsedRealtime() - began < 5_000) {
                    assertFalse("Spoken interruption unexpectedly enabled", vm.uiState.value.bargeInEnabled)
                    assertFalse("OFF opened an interruption watch", watchActive(vm))
                    assertFalse("OFF listened during playback", capture.isListening.value)
                    assertEquals("OFF started capture during playback", captureStartsBefore, capture.starts.get())
                    assertTrue("Long playback ended before the safety observation completed", tts.isSpeaking())
                    assertFalse("OFF requested model stop during playback", checkNotNull(stopSignal.get()).isStopRequested)
                    assertEquals("Playback echo routed another request", 1, producerRequests.get())
                    delay(40)
                }
                println("VOICE_OFF_OFF_WINDOW_COMPLETE=true")

                println("VOICE_OFF_MANUAL_STOP_REQUESTED=true")
                instrumentation.runOnMainSync { vm.onMicClick() }
                withTimeout(4_000) {
                    while (!checkNotNull(stopSignal.get()).isStopRequested || !producerObservedStop.get()) delay(20)
                }
                assertFalse("Manual Stop left the production output manager busy", tts.isSpeaking())
                assertFalse("Late old model output crossed the fence",
                    vm.uiState.value.features.deskReplyText.orEmpty().contains("__STALE_OFF_POLICY_PACKET__"))
                println("VOICE_OFF_MANUAL_PRODUCER_STOP_OBSERVED=true")
                println("VOICE_OFF_MANUAL_OUTPUT_STOPPED=true")
                withTimeout(5_000) {
                    while (!capture.isListening.value || capture.starts.get() <= captureStartsBefore) delay(20)
                }
                assertEquals(InteractionState.LISTENING, vm.uiState.value.interactionState)
                // Real recorder start is separately corroborated from own-PID lifecycle metadata by the host.
                delay(1_500)
                assertTrue("Manual capture ended early", capture.isListening.value)
                println("VOICE_OFF_MANUAL_CAPTURE_REQUESTED=true")
                instrumentation.runOnMainSync { vm.setMicEnabled(false) }
                sherpa.stopAndAwait(2_000)
                assertFalse(capture.isListening.value)
                println("VOICE_OFF_MIC_OFF_AFTER_MANUAL=true")

                instrumentation.runOnMainSync {
                    playbackStage.set(2)
                    vm.setConversationMode(true)
                    vm.setMicEnabled(true)
                    vm.onUserTextSubmitted("Give a short synthetic reply.")
                }
                withTimeout(8_000) { while (2 !in startedStages || 2 !in finishedStages) delay(20) }
                println("VOICE_OFF_FOLLOWUP_COMPLETION_OBSERVED=true")
                withTimeout(5_000) {
                    while (!capture.isListening.value || vm.uiState.value.interactionState != InteractionState.LISTENING) delay(20)
                }
                assertFalse(vm.uiState.value.bargeInEnabled)
                delay(1_000)
                assertTrue("Normal follow-up capture ended early", capture.isListening.value)
                println("VOICE_OFF_FOLLOWUP_CAPTURE_REQUESTED=true")
                instrumentation.runOnMainSync { vm.setMicEnabled(false) }
                sherpa.stopAndAwait(2_000)
                assertFalse(capture.isListening.value)
                val startsAfterMicOff = capture.starts.get()
                println("VOICE_OFF_MIC_OFF_AFTER_FOLLOWUP=true")
                instrumentation.runOnMainSync {
                    playbackStage.set(3)
                    vm.onUserTextSubmitted("Give another short synthetic reply.")
                }
                withTimeout(8_000) { while (3 !in startedStages || 3 !in finishedStages) delay(20) }
                delay(600)
                assertFalse("Mic OFF reopened capture after a completed reply", capture.isListening.value)
                assertEquals(startsAfterMicOff, capture.starts.get())
                assertFalse(watchActive(vm))
                assertEquals("Unexpected or duplicate model routes", 3, producerRequests.get())
                println("VOICE_OFF_MIC_PRIVACY_PRESERVED=true")
                println("VOICE_OFF_REQUEST_COUNT=3")
                completed = true
            }
        } finally {
            instrumentation.runOnMainSync { store.clear() }
            withContext(NonCancellable) {
                try { withTimeout(5_000) { sherpa.destroyAndAwait() } }
                finally { scope.cancel(); tts.shutdown() }
            }
            if (oldIdle == null) System.clearProperty("meowmba.idleAnimations") else System.setProperty("meowmba.idleAnimations", oldIdle)
            println("VOICE_OFF_CLEANUP_COMPLETE=true")
            if (completed) println("VOICE_OFF_CASE_COMPLETE=true")
        }
    }
}
