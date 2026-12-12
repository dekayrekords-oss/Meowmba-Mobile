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
import com.example.meowmba.core.audio.WakePhraseMatcher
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

/** One opt-in acoustic test. No owner preferences/keys/conversations, saved audio or network model. */
class QaSpokenBargeInDeviceTest {
    private val gold = "where is my brother now"
    private val reply = ("Gentle rivers travel beyond peaceful gardens while silver stars shimmer above quiet hills, " +
        "and soft evening breezes carry pleasant melodies across the valley. ").repeat(10)

    /** Only observes callback order/ground-truth equality; recognition and capture remain real Sherpa. */
    private class Capture(private val real: SherpaAsrEngine, private val gold: String) :
        SpeechEngine by real, SpeechAudioCapture by real {
        val targetFinals = AtomicInteger()
        val finalWasTarget = AtomicBoolean()
        private fun result(next: (String) -> Unit): (String) -> Unit = { text ->
            val match = WakePhraseMatcher.normalize(text) == gold
            finalWasTarget.set(match)
            if (match) targetFinals.incrementAndGet()
            next(text) // Never retained, printed or used to fake a recognition result.
        }
        override fun startListening(onResult: (String) -> Unit, onError: (Int) -> Unit) =
            real.startListening(result(onResult), onError)
        override fun swapCallbacks(onResult: (String) -> Unit, onError: (Int) -> Unit) =
            real.swapCallbacks(result(onResult), onError)
    }

    @Test fun realOfflinePlaybackIsInterruptedByExternalSpeechAndAcceptsOnlyItsFinal() = runBlocking {
        Qa229DeviceGuard.requireTarget()
        assertEquals("Wrong dedicated QA profile", "2.0.30-qa245-voice1", BuildConfig.VERSION_NAME)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertEquals("Existing microphone grant required; fixture never grants it", PackageManager.PERMISSION_GRANTED,
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val sherpa = SherpaAsrEngine(context, scope)
        val capture = Capture(sherpa, gold)
        val store = ViewModelStore()
        val offlineReady = CompletableDeferred<Boolean>()
        val platformStarted = AtomicBoolean()
        val startedAt = AtomicReference<Long>()
        val signal = AtomicReference<LocalInferenceCancellation?>()
        val producerObservedStop = AtomicBoolean()
        val providerRequests = AtomicInteger()
        val secondRequestFollowedTargetFinal = AtomicBoolean()
        val outputManagerStoppedBeforeFreshReply = AtomicBoolean()
        val lateProducerPacket = AtomicBoolean()
        lateinit var vm: CompanionViewModel
        val main = Handler(Looper.getMainLooper())
        val tts = TextToSpeechManager(context, platformFactory = { application, initialized ->
            var engine: TextToSpeech? = null
            engine = TextToSpeech(application) { status ->
                main.post {
                    // Match production's candidate selection, but never permit an uninstalled voice.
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
                }
            }
            checkNotNull(engine)
        }, neuralEnabled = { false })
        val provider = object : ModelProvider {
            override val name = "Synthetic bounded local test producer"
            override suspend fun generate(prompt: String): ModelResponse = ModelResponse.Complete("{\"tool\":null}")
            override fun generateStreaming(prompt: String): Flow<ModelResponse> = flow {
                val number = providerRequests.incrementAndGet()
                if (number == 1) {
                    val stop = currentCoroutineContext()[LocalInferenceCancellation]
                    checkNotNull(stop) { "Response turn did not expose its native stop signal" }
                    signal.set(stop)
                    emit(ModelResponse.Partial(reply))
                    withTimeout(35_000) { while (!stop.isStopRequested) delay(20) }
                    producerObservedStop.set(true)
                    lateProducerPacket.set(true)
                    emit(ModelResponse.Partial("__STALE_TEST_PACKET__")) // The epoch fence must reject this.
                } else {
                    secondRequestFollowedTargetFinal.set(capture.finalWasTarget.get())
                    // Record before a fresh reply can mark the output manager busy again.
                    // This is manager state, not an acoustic playback-stop latency measurement.
                    outputManagerStoppedBeforeFreshReply.set(!tts.isSpeaking())
                    emit(ModelResponse.Complete("The complete synthetic utterance was received."))
                }
            }
        }
        val oldIdle = System.getProperty("meowmba.idleAnimations")
        System.setProperty("meowmba.idleAnimations", "false")
        var completed = false
        try {
            assertTrue("Installed local streaming recognition model is unavailable", sherpa.isAvailable)
            instrumentation.runOnMainSync {
                vm = ViewModelProvider(store, object : ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST")
                    override fun <T : ViewModel> create(modelClass: Class<T>): T = CompanionViewModel(
                        captureEngine = capture, ttsManager = tts, secureStorage = null, memoryRepository = null,
                        elapsedRealtimeMs = SystemClock::elapsedRealtime) as T
                })[CompanionViewModel::class.java]
                vm.setSpeechMode(SpeechMode.ALWAYS)
                vm.setBargeIn(true)
                vm.currentProvider = provider
                val productionStarted = tts.onSpeechStarted
                tts.onSpeechStarted = {
                    productionStarted?.invoke()
                    if (startedAt.compareAndSet(null, SystemClock.elapsedRealtime())) {
                        platformStarted.set(true)
                        println("BARGE_TTS_STARTED=true")
                    }
                }
                vm.onUserTextSubmitted("Describe a calm outdoor landscape at length.")
            }
            val installedVoice = withTimeout(8_000) { offlineReady.await() }
            assumeTrue("No already-installed offline English voice; no download or network voice permitted", installedVoice)
            println("BARGE_OFFLINE_VOICE_READY=true")
            withTimeout(12_000) {
                while (!platformStarted.get() || !capture.isListening.value || signal.get() == null) delay(20)
            }
            // Host also requires a genuine own-PID recorder-start marker and three seconds after observing it.
            while (SystemClock.elapsedRealtime() - checkNotNull(startedAt.get()) < 3_000) {
                assertFalse("Echo alone requested interruption", checkNotNull(signal.get()).isStopRequested)
                assertEquals("Echo alone reached model routing", 1, providerRequests.get())
                delay(25)
            }
            assertFalse("Echo alone requested interruption", checkNotNull(signal.get()).isStopRequested)
            println("BARGE_ECHO_ONLY_PRESERVED=true")
            println("BARGE_READY_FOR_EXTERNAL_PHRASE=true")
            withTimeout(18_000) {
                while (!checkNotNull(signal.get()).isStopRequested) delay(20)
            }
            println("BARGE_PRODUCER_STOP_REQUESTED=true")
            withTimeout(3_000) {
                while (!producerObservedStop.get()) delay(10)
            }
            assertTrue("Synthetic producer did not observe native stop", producerObservedStop.get())
            println("BARGE_PRODUCER_STOP_OBSERVED=true")
            withTimeout(10_000) { while (providerRequests.get() < 2) delay(20) }
            delay(500)
            assertTrue("Output manager was still busy before the fresh reply", outputManagerStoppedBeforeFreshReply.get())
            println("BARGE_OUTPUT_MANAGER_STOPPED_BEFORE_FRESH_REPLY=true")
            assertTrue("Complete public ground truth was not recognized exactly once", capture.targetFinals.get() == 1)
            assertTrue("A draft rather than the final utterance reached model routing", secondRequestFollowedTargetFinal.get())
            assertEquals("Duplicate or draft model routes", 2, providerRequests.get())
            assertTrue("Synthetic producer did not exercise the stale packet fence", lateProducerPacket.get())
            assertFalse("Old producer packet escaped the response fence", vm.uiState.value.features.deskReplyText.orEmpty().contains("__STALE_TEST_PACKET__"))
            println("BARGE_FINAL_MATCH=true")
            println("BARGE_FINAL_COUNT=1")
            println("BARGE_REQUEST_COUNT=2")
            println("BARGE_DRAFT_ROUTED=false")
            completed = true
        } finally {
            instrumentation.runOnMainSync { store.clear() }
            withContext(NonCancellable) {
                try { withTimeout(5_000) { sherpa.destroyAndAwait() } }
                finally { scope.cancel(); tts.shutdown() }
            }
            if (oldIdle == null) System.clearProperty("meowmba.idleAnimations") else System.setProperty("meowmba.idleAnimations", oldIdle)
            println("BARGE_CLEANUP_COMPLETE=true")
            if (completed) println("BARGE_ACOUSTIC_CASE_COMPLETE=true")
        }
    }
}
