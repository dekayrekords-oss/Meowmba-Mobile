package com.example.meowmba.core.audio

import android.app.Application
import android.content.Context
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Answers
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class TextToSpeechLazyInitTest {
    private data class Spoken(val text: String, val mode: Int, val id: String, val pitch: Float, val rate: Float)

    private class Platform(var voices: Set<Voice>, var voiceResult: Int) {
        var listener: UtteranceProgressListener? = null
        var chosenVoice: Voice? = null
        var pitch = 1f
        var rate = 1f
        var stops = 0
        var shutdowns = 0
        var speakResult = TextToSpeech.SUCCESS
        val spoken = mutableListOf<Spoken>()
        val engine: TextToSpeech = Mockito.mock(TextToSpeech::class.java) { call ->
            when (call.method.name) {
                "getVoices" -> voices
                "setVoice" -> { chosenVoice = call.arguments[0] as Voice; voiceResult }
                "setPitch" -> { pitch = call.arguments[0] as Float; TextToSpeech.SUCCESS }
                "setSpeechRate" -> { rate = call.arguments[0] as Float; TextToSpeech.SUCCESS }
                "setOnUtteranceProgressListener" -> {
                    listener = call.arguments[0] as UtteranceProgressListener
                    TextToSpeech.SUCCESS
                }
                "speak" -> {
                    spoken += Spoken(call.arguments[0].toString(), call.arguments[1] as Int,
                        call.arguments[3] as String, pitch, rate)
                    speakResult
                }
                "stop" -> { stops++; TextToSpeech.SUCCESS }
                "shutdown" -> { shutdowns++; null }
                "isSpeaking" -> false
                else -> Answers.RETURNS_DEFAULTS.answer(call)
            }
        }
    }

    private class Factory {
        val offlineLow = Voice("offline-low", Locale.US, Voice.QUALITY_LOW, Voice.LATENCY_NORMAL, false, emptySet())
        val offlineBest = Voice("offline-best", Locale.US, Voice.QUALITY_HIGH, Voice.LATENCY_NORMAL, false, emptySet())
        val network = Voice("network-best", Locale.US, Voice.QUALITY_VERY_HIGH, Voice.LATENCY_NORMAL, true, emptySet())
        var voices: Set<Voice> = setOf(offlineLow, network, offlineBest)
        var voiceResult = TextToSpeech.SUCCESS
        var synchronousStatus: Int? = null
        var onCreate: (() -> Unit)? = null
        val engines = mutableListOf<Platform>()
        val initializers = mutableListOf<(Int) -> Unit>()
        fun create(@Suppress("UNUSED_PARAMETER") context: Context, initialized: (Int) -> Unit): TextToSpeech {
            assertEquals(Looper.getMainLooper(), Looper.myLooper())
            val platform = Platform(voices, voiceResult)
            engines += platform
            initializers += initialized
            onCreate?.invoke()
            synchronousStatus?.let(initialized)
            return platform.engine
        }
        fun finish(status: Int = TextToSpeech.SUCCESS, index: Int = initializers.lastIndex) {
            initializers[index](status)
            idle()
        }
        companion object {
            fun idle() { shadowOf(Looper.getMainLooper()).idle() }
        }
    }

    private lateinit var factory: Factory
    private lateinit var manager: TextToSpeechManager
    private var neuralSelected = false
    private var neuralCreates = 0
    private var neuralSpeaking = false
    private var neuralEnqueues = 0
    private var neuralShutdowns = 0
    private var neuralOnCreate: (() -> Unit)? = null

    @Before fun setup() {
        factory = Factory()
        val neural = Mockito.mock(LocalNeuralSpeech::class.java) { call ->
            when (call.method.name) {
                "enqueue" -> { neuralEnqueues++; neuralSpeaking = true; null }
                "isSpeaking" -> neuralSpeaking
                "stop" -> { neuralSpeaking = false; null }
                "shutdown" -> { neuralShutdowns++; neuralSpeaking = false; null }
                else -> Answers.RETURNS_DEFAULTS.answer(call)
            }
        }
        manager = TextToSpeechManager(RuntimeEnvironment.getApplication(), factory::create,
            { neuralSelected }, { neuralCreates++; neuralOnCreate?.invoke(); neural })
    }

    @After fun teardown() {
        manager.shutdown()
        idle()
    }

    private fun idle() { Factory.idle() }
    private fun first(): Platform = factory.engines.first()
    private fun initialize(text: String = "First"): Platform {
        manager.speak(text)
        idle()
        factory.finish()
        return first()
    }

    @Test fun constructionStatusControlsAndUnusedDisposalCreateNoBackend() {
        assertFalse(manager.isSpeaking())
        manager.setPitch(1.3f)
        manager.setSpeechRate(.8f)
        manager.setExpression(VoiceExpression(1.05f, .95f))
        manager.stop()
        manager.shutdown()
        idle()
        assertTrue(factory.engines.isEmpty())
        assertEquals(0, neuralCreates)
    }

    @Test fun callPreparesOneSilentOfflineVoiceAndReusesItForPlayback() {
        manager.prepareForCall()
        manager.prepareForCall()
        idle()
        assertEquals(1, factory.engines.size)
        factory.finish()
        assertFalse(manager.isSpeaking())
        assertTrue(first().spoken.isEmpty())
        manager.speak("The answer")
        idle()
        assertEquals(listOf("The answer"), first().spoken.map { it.text })
        assertEquals(1, factory.engines.size)
    }

    @Test fun canceledOrNeuralCallDoesNotStartThePlatformVoice() {
        manager.prepareForCall()
        manager.stop()
        idle()
        assertTrue(factory.engines.isEmpty())
        neuralSelected = true
        manager.prepareForCall()
        idle()
        assertTrue(factory.engines.isEmpty())
        assertEquals(0, neuralCreates)
    }

    @Test fun firstPlatformUtteranceWaitsForMainThreadOfflineInitialization() {
        manager.speak("First")
        assertTrue(manager.isSpeaking())
        assertTrue(factory.engines.isEmpty())
        idle()
        assertEquals(1, factory.engines.size)
        assertTrue(first().spoken.isEmpty())
        factory.finish()
        assertEquals(factory.offlineBest, first().chosenVoice)
        assertEquals(listOf("First"), first().spoken.map { it.text })
        assertEquals(TextToSpeech.QUEUE_FLUSH, first().spoken.single().mode)
    }

    @Test fun backgroundCallerStillConstructsPlatformOnMain() {
        Thread { manager.speak("Background request") }.apply {
            start(); join(1000); assertFalse(isAlive)
        }
        assertTrue(factory.engines.isEmpty())
        assertTrue(manager.isSpeaking())
        idle()
        factory.finish()
        assertEquals(listOf("Background request"), first().spoken.map { it.text })
    }

    @Test fun pitchAndRateSetBeforeInitializationAreRetained() {
        manager.setPitch(1.4f)
        manager.setSpeechRate(.7f)
        val platform = initialize()
        assertEquals(1.4f, platform.spoken.single().pitch, 0f)
        assertEquals(.7f, platform.spoken.single().rate, 0f)
    }

    @Test fun flushReplacesPendingChunksAndAddPreservesOrderedTail() {
        manager.speak("Discarded")
        manager.speakMore("Also discarded")
        idle()
        manager.speak("Replacement")
        manager.speakMore("Tail")
        idle()
        factory.finish()
        assertEquals(listOf("Replacement", "Tail"), first().spoken.map { it.text })
        assertEquals(listOf(TextToSpeech.QUEUE_FLUSH, TextToSpeech.QUEUE_ADD), first().spoken.map { it.mode })
    }

    @Test fun callbacksRunOnMainWithoutActorLockAndFinishOnlyFinalChunk() {
        var starts = 0
        var finishes = 0
        var ranges = 0
        var firstAudio = 0
        fun checkThread() {
            assertEquals(Looper.getMainLooper(), Looper.myLooper())
            assertFalse(Thread.holdsLock(manager))
        }
        manager.onSpeechStarted = { checkThread(); starts++ }
        manager.onSpeechFinished = { checkThread(); finishes++ }
        manager.onWordBoundary = { _, _ -> checkThread(); ranges++ }
        manager.speak("First") { checkThread(); firstAudio++ }
        manager.speakMore("Second")
        idle()
        factory.finish()
        val platform = first()
        val one = platform.spoken[0].id
        val two = platform.spoken[1].id
        Thread {
            platform.listener!!.onStart(one)
            platform.listener!!.onRangeStart(one, 0, 3, 0)
            platform.listener!!.onDone(one)
        }.apply { start(); join(1000); assertFalse(isAlive) }
        assertEquals(0, starts)
        idle()
        assertEquals(1, starts)
        assertEquals(1, firstAudio)
        assertEquals(1, ranges)
        assertEquals(0, finishes)
        platform.listener!!.onStart(two)
        platform.listener!!.onError(two, TextToSpeech.ERROR_SYNTHESIS)
        platform.listener!!.onError(two)
        idle()
        assertEquals(1, finishes)
        assertEquals(1, starts)
        assertFalse(manager.isSpeaking())
    }

    @Test fun stopCancelsPendingSpeechAndFencesLateInitBeforeNewRequest() {
        manager.speak("Cancelled")
        idle()
        manager.stop()
        idle()
        factory.finish(index = 0)
        assertTrue(first().spoken.isEmpty())
        assertEquals(1, first().shutdowns)
        assertFalse(manager.isSpeaking())
        manager.speak("Retry")
        idle()
        assertEquals(2, factory.engines.size)
        factory.finish(index = 1)
        assertEquals(listOf("Retry"), factory.engines[1].spoken.map { it.text })
        factory.finish(index = 0)
        assertTrue(first().spoken.isEmpty())
    }

    @Test fun shutdownFencesLateInitializationAndFutureRequests() {
        manager.speak("Cancelled")
        idle()
        manager.shutdown()
        idle()
        factory.finish(index = 0)
        manager.speak("Never")
        manager.speakMore("Never")
        idle()
        assertEquals(1, factory.engines.size)
        assertEquals(1, first().shutdowns)
        assertTrue(first().spoken.isEmpty())
        assertFalse(manager.isSpeaking())
    }

    @Test fun shutdownDuringConstructionCannotPublishLateCandidate() {
        factory.onCreate = { manager.shutdown() }
        manager.speak("Cancelled")
        idle()
        factory.finish()
        assertTrue(first().spoken.isEmpty())
        assertEquals(1, first().shutdowns)
    }

    @Test fun failedInitFinishesOnceAndAppendCannotCreateRetryLoop() {
        var finished = 0
        manager.onSpeechFinished = { finished++ }
        manager.speak("Unavailable")
        manager.speakMore("Tail")
        idle()
        factory.finish(TextToSpeech.ERROR)
        assertEquals(1, finished)
        assertTrue(first().spoken.isEmpty())
        assertFalse(manager.isSpeaking())
        manager.speakMore("Another generated chunk")
        idle()
        assertEquals(1, factory.engines.size)
        manager.speak("Explicit retry")
        idle()
        factory.finish(index = 1)
        assertEquals(listOf("Explicit retry"), factory.engines[1].spoken.map { it.text })
    }

    @Test fun networkOnlyVoicesAndRejectedOfflineSelectionNeverSpeak() {
        factory.voices = setOf(factory.network)
        manager.speak("Private text")
        idle()
        factory.finish()
        assertTrue(first().spoken.isEmpty())
        assertNull(first().chosenVoice)
        factory.voices = setOf(factory.offlineBest)
        factory.voiceResult = TextToSpeech.ERROR
        manager.speak("Try offline")
        idle()
        factory.finish(index = 1)
        assertTrue(factory.engines[1].spoken.isEmpty())
        assertFalse(manager.isSpeaking())
    }

    @Test fun missingInitCallbackTimesOutWithBoundedExplicitRetry() {
        var finished = 0
        manager.onSpeechFinished = { finished++ }
        manager.speak("Waiting")
        idle()
        shadowOf(Looper.getMainLooper()).idleFor(TextToSpeechManager.INIT_TIMEOUT_MS + 1, TimeUnit.MILLISECONDS)
        assertEquals(1, finished)
        assertEquals(1, first().shutdowns)
        assertFalse(manager.isSpeaking())
        factory.finish(index = 0)
        assertTrue(first().spoken.isEmpty())
        manager.speak("Retry")
        idle()
        factory.finish(index = 1)
        assertEquals(1, factory.engines[1].spoken.size)
    }

    @Test fun initQueueIsBoundedAndOverflowCannotSpeakOldContents() {
        var finished = 0
        manager.onSpeechFinished = { finished++ }
        manager.speak("One")
        idle()
        repeat(TextToSpeechManager.MAX_PENDING_UTTERANCES) { manager.speakMore("Chunk") }
        idle()
        assertEquals(1, finished)
        factory.finish()
        assertTrue(first().spoken.isEmpty())
        assertFalse(manager.isSpeaking())
        manager.speakMore("No automatic retry")
        idle()
        assertEquals(1, factory.engines.size)
        manager.speak("New request")
        idle()
        factory.finish(index = 1)
        assertEquals(1, factory.engines[1].spoken.size)
    }

    @Test fun aNewFlushFencesAPostedOldOverflowFailure() {
        manager.speak("One")
        idle()
        repeat(TextToSpeechManager.MAX_PENDING_UTTERANCES) { manager.speakMore("Chunk") }
        manager.speak("Replacement")
        idle()
        factory.finish()
        assertEquals(listOf("Replacement"), first().spoken.map { it.text })
        assertEquals(0, first().shutdowns)
    }

    @Test fun oversizedInitTextIsBoundedBeforeAnyEngineIsConstructed() {
        var finished = 0
        manager.onSpeechFinished = { finished++ }
        manager.speak("x".repeat(TextToSpeechManager.MAX_WAITING_CHARS + 1))
        idle()
        assertTrue(factory.engines.isEmpty())
        assertFalse(manager.isSpeaking())
        assertEquals(1, finished)
    }

    @Test fun synchronousFactorySuccessWaitsForCandidatePublication() {
        factory.synchronousStatus = TextToSpeech.SUCCESS
        manager.speak("First")
        idle()
        assertEquals(1, first().spoken.size)
        assertEquals(factory.offlineBest, first().chosenVoice)
    }

    @Test fun duplicateInitFailureAfterSuccessCannotStopReadySpeech() {
        initialize()
        factory.finish(TextToSpeech.ERROR, 0)
        assertEquals(0, first().shutdowns)
        assertEquals(1, first().spoken.size)
        assertTrue(manager.isSpeaking())
    }

    @Test fun staleRangeDoneAndStartCallbacksAreSuppressedAfterStop() {
        var callbacks = 0
        manager.onSpeechStarted = { callbacks++ }
        manager.onSpeechFinished = { callbacks++ }
        manager.onWordBoundary = { _, _ -> callbacks++ }
        val platform = initialize()
        val id = platform.spoken.single().id
        platform.listener!!.onStart(id)
        platform.listener!!.onRangeStart(id, 0, 1, 0)
        platform.listener!!.onDone(id)
        manager.stop()
        idle()
        platform.listener!!.onStart(null)
        platform.listener!!.onRangeStart(null, 0, 1, 0)
        idle()
        assertEquals(0, callbacks)
    }

    @Test fun neuralOnlySpeechAndPreviewDoNotBindPlatform() {
        neuralSelected = true
        manager.speak("Local voice")
        idle()
        assertEquals(1, neuralCreates)
        assertEquals(1, neuralEnqueues)
        assertTrue(manager.isSpeaking())
        manager.previewLocalVoice("af_heart")
        idle()
        assertEquals(2, neuralEnqueues)
        assertTrue(factory.engines.isEmpty())
        manager.shutdown()
        idle()
        assertEquals(1, neuralShutdowns)
    }

    @Test fun shutdownInsideNeuralConstructionDisposesLateWrapperWithoutSpeech() {
        neuralSelected = true
        neuralOnCreate = { manager.shutdown() }
        manager.speak("Cancelled")
        idle()
        assertEquals(1, neuralCreates)
        assertEquals(1, neuralShutdowns)
        assertEquals(0, neuralEnqueues)
        assertTrue(factory.engines.isEmpty())
    }

    @Test fun concurrentShutdownDuringNeuralConstructionCannotEnqueueAfterClosure() {
        neuralSelected = true
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        neuralOnCreate = { entered.countDown(); assertTrue(release.await(5, TimeUnit.SECONDS)) }
        val create = Thread { manager.speak("Cancelled") }
        create.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val close = Thread { manager.shutdown() }
        close.start()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (close.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.yield()
        assertEquals(Thread.State.BLOCKED, close.state)
        release.countDown()
        create.join(5000)
        close.join(5000)
        assertFalse(create.isAlive)
        assertFalse(close.isAlive)
        idle()
        assertEquals(1, neuralCreates)
        assertEquals(1, neuralShutdowns)
        assertEquals(0, neuralEnqueues)
        assertFalse(manager.isSpeaking())
    }

    @Test fun switchToNeuralCancelsPendingPlatformBindWithoutLateSpeech() {
        manager.speak("Pending platform")
        idle()
        neuralSelected = true
        manager.speak("Chosen local voice")
        idle()
        factory.finish(index = 0)
        assertTrue(first().spoken.isEmpty())
        assertEquals(1, first().shutdowns)
        assertEquals(1, neuralEnqueues)
    }
}
