package com.example.meowmba.core.audio

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.ArrayDeque

/** Speech backends are constructed only for an actual request to that backend. */
class TextToSpeechManager internal constructor(
    private val context: Context,
    private val platformFactory: (Context, (Int) -> Unit) -> TextToSpeech,
    private val neuralEnabled: (Context) -> Boolean,
    private val neuralFactory: (() -> LocalNeuralSpeech)? = null,
) : SpeechSynthesizer {
    constructor(context: Context) : this(
        context.applicationContext,
        { application, initialized -> TextToSpeech(application, TextToSpeech.OnInitListener { initialized(it) }) },
        { application -> LocalVoices.enabled(application) && LocalVoicePack(application).ready() },
    )

    private enum class PlatformState { IDLE, STARTING, READY, FAILED, CLOSED }
    private data class Utterance(
        val id: String, val text: String, val flush: Boolean, val expression: VoiceExpression,
    )

    private var tts: TextToSpeech? = null
    private var platformState = PlatformState.IDLE
    private var platformEpoch = 0L
    private var queueEpoch = 0L
    private var initTimeout: Runnable? = null
    private val waiting = ArrayDeque<Utterance>()
    private var waitingChars = 0
    @Volatile private var closed = false
    // Only the lightweight managed wrapper is serialized here, never native
    // synthesis. A late wrapper cannot escape an overlapping shutdown.
    private val neuralLifecycleLock = Any()
    private var neuralDisposed = false
    private val neuralLazy = lazy {
        neuralFactory?.invoke() ?: LocalNeuralSpeech(context.applicationContext,
            started = { if (!closed) onSpeechStarted?.invoke() },
            finished = { if (!closed) onSpeechFinished?.invoke() },
            failed = { if (!closed) LocalVoiceRuntime.lastError.value = it })
    }

    override var onSpeechStarted: (() -> Unit)? = null
    override var onSpeechFinished: (() -> Unit)? = null
    override var onWordBoundary: ((start: Int, end: Int) -> Unit)? = null

    private var pendingUtterances = 0
    private val activeIds = mutableSetOf<String>()
    private val startCallbacks = mutableMapOf<String, () -> Unit>()
    private var speakingStarted = false
    private var oldestPendingAtMs = 0L
    private var utteranceSeq = 0L
    private var expression = VoiceExpression()
    private val mainHandler = Handler(Looper.getMainLooper())
    private fun onMain(block: () -> Unit) { mainHandler.post(block) }

    fun setPitch(pitch: Float) {
        val value = pitch.takeIf { it.isFinite() }?.coerceIn(.5f, 2f) ?: 1f
        synchronized(this) { expression = expression.copy(pitch = value) }
        onMain { synchronized(this) { tts.takeIf { !closed && platformState == PlatformState.READY } }?.setPitch(value) }
    }

    fun setSpeechRate(rate: Float) {
        val value = rate.takeIf { it.isFinite() }?.coerceIn(.5f, 2f) ?: 1f
        synchronized(this) { expression = expression.copy(rate = value) }
        onMain { synchronized(this) { tts.takeIf { !closed && platformState == PlatformState.READY } }?.setSpeechRate(value) }
    }

    override fun setExpression(expression: VoiceExpression) {
        synchronized(this) { this.expression = expression.bounded() }
    }

    /** Pending initialization also gates the mic; a status query never creates a backend. */
    fun isSpeaking(): Boolean {
        if (closed) return false
        if (synchronized(neuralLifecycleLock) {
                !neuralDisposed && neuralLazy.isInitialized() && neuralLazy.value.isSpeaking()
            }) return true
        val snapshot = synchronized(this) {
            Triple(pendingUtterances, platformState, Pair(tts, oldestPendingAtMs))
        }
        if (snapshot.first <= 0) return false
        return snapshot.second == PlatformState.STARTING ||
            runCatching { snapshot.third.first?.isSpeaking == true }.getOrDefault(false) ||
            System.currentTimeMillis() - snapshot.third.second < 20_000L
    }

    override fun speak(text: String) = enqueue(text, flush = true)
    override fun speak(text: String, onStarted: () -> Unit) = enqueue(text, flush = true, onStarted = onStarted)
    override fun speakMore(text: String) = enqueue(text, flush = false)

    fun previewLocalVoice(id: String) {
        if (closed) return
        stop()
        if (closed) return
        val voice = LocalVoices.find(id)
        withNeural { it.enqueue("Hi, I'm " + voice.name + ". What would you like to do next?", true, voice) }
    }

    private fun enqueue(raw: String, flush: Boolean, onStarted: (() -> Unit)? = null) {
        val text = SpeechText.clean(raw)
        if (text.isBlank() || closed) return
        if (neuralEnabled(context)) {
            // A backend change cannot leave a queued platform request speaking later.
            cancelPlatform(releaseStarting = true)
            if (closed) return
            LocalVoiceRuntime.lastError.value = null
            val rate = synchronized(this) { expression.rate }
            withNeural { it.enqueue(text, flush, rate = rate, onStarted = onStarted) }
            return
        }
        stopExistingNeural()
        var overflowEpoch: Pair<Long, Long>? = null
        synchronized(this) {
            if (closed || (platformState == PlatformState.FAILED && !flush)) return
            if (platformState == PlatformState.FAILED) platformState = PlatformState.IDLE
            if (flush) clearPendingLocked()
            if (activeIds.size >= MAX_PENDING_UTTERANCES || waitingChars + text.length > MAX_WAITING_CHARS) {
                overflowEpoch = Pair(platformEpoch, queueEpoch)
            } else {
                if (pendingUtterances == 0) oldestPendingAtMs = System.currentTimeMillis()
                val id = "memba_utterance_" + utteranceSeq++
                activeIds.add(id)
                if (onStarted != null) startCallbacks[id] = onStarted
                pendingUtterances = activeIds.size
                waiting.addLast(Utterance(id, text, flush, expression))
                waitingChars += text.length
            }
        }
        val failedEpoch = overflowEpoch
        if (failedEpoch != null) onMain { failPlatform(failedEpoch.first, "Offline speech initialization queue is full.",
            expectedQueueEpoch = failedEpoch.second, completeRejectedRequest = true) }
        else onMain { drainPending() }
    }

    /** Resolve the offline platform voice while the caller is speaking. Never
     * synthesize a greeting or load a second backend alongside a neural voice. */
    internal fun prepareForCall() {
        val requested = synchronized(this) {
            if (closed || platformState != PlatformState.IDLE) return
            queueEpoch
        }
        onMain {
            if (!closed && !neuralEnabled(context)) drainPending(prepareEpoch = requested)
        }
    }

    /** Main-thread construction and submission; no actor lock spans backend or user callbacks. */
    private fun drainPending(prepareEpoch: Long? = null) {
        val starting = synchronized(this) {
            if (closed || (waiting.isEmpty() && prepareEpoch != queueEpoch)) return
            when (platformState) {
                PlatformState.IDLE -> { platformState = PlatformState.STARTING; ++platformEpoch }
                PlatformState.READY -> null
                else -> return
            }
        }
        if (starting != null) {
            var candidate: TextToSpeech? = null
            try {
                candidate = platformFactory(context) { status ->
                    // Even a synchronous factory callback runs after candidate publication.
                    onMain { candidate?.let { completeInitialization(starting, it, status) } }
                }
                val engine = checkNotNull(candidate)
                val publish = synchronized(this) {
                    if (!closed && platformState == PlatformState.STARTING && platformEpoch == starting) {
                        tts = engine
                        true
                    } else false
                }
                if (!publish) { runCatching { engine.shutdown() }; return }
                val timeout = Runnable { failPlatform(starting, "Offline speech initialization timed out.", initializationOnly = true) }
                val scheduleTimeout = synchronized(this) {
                    if (!closed && tts === engine && platformEpoch == starting && platformState == PlatformState.STARTING) {
                        initTimeout = timeout
                        true
                    } else false
                }
                if (scheduleTimeout) mainHandler.postDelayed(timeout, INIT_TIMEOUT_MS)
            } catch (_: Exception) {
                failPlatform(starting, "Offline speech initialization failed.")
                runCatching { candidate?.shutdown() }
            }
            return
        }
        while (true) {
            val item = synchronized(this) {
                val engine = tts
                if (closed || platformState != PlatformState.READY || engine == null || waiting.isEmpty()) return
                val request = waiting.removeFirst()
                waitingChars -= request.text.length
                Triple(engine, request, platformEpoch)
            }
            val (engine, request, epoch) = item
            if (!isActive(engine, epoch, request.id)) continue
            val result = runCatching {
                engine.setPitch(request.expression.pitch)
                engine.setSpeechRate(request.expression.rate)
                val params = Bundle().apply { putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, request.id) }
                engine.speak(request.text, if (request.flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, params, request.id)
            }.getOrDefault(TextToSpeech.ERROR)
            if (result == TextToSpeech.ERROR) finishOne(engine, epoch, request.id)
        }
    }

    private fun completeInitialization(epoch: Long, engine: TextToSpeech, status: Int) {
        if (!isStarting(engine, epoch)) return
        val offline = if (status == TextToSpeech.SUCCESS) runCatching {
            engine.voices?.filter { !it.isNetworkConnectionRequired && it.locale.language == "en" }
                ?.maxByOrNull { it.quality }
        }.getOrNull() else null
        // Successful initialization alone never permits a network/default voice.
        if (offline == null || runCatching { engine.setVoice(offline) }.getOrDefault(TextToSpeech.ERROR) != TextToSpeech.SUCCESS) {
            failPlatform(epoch, "No usable offline English speech voice is available.")
            return
        }
        if (!isStarting(engine, epoch)) return
        if (!runCatching { setupListener(engine, epoch) }.getOrDefault(false)) {
            failPlatform(epoch, "Offline speech callbacks could not be registered.")
            return
        }
        val timeout = synchronized(this) {
            if (closed || tts !== engine || platformEpoch != epoch || platformState != PlatformState.STARTING) return
            platformState = PlatformState.READY
            initTimeout.also { initTimeout = null }
        }
        timeout?.let { mainHandler.removeCallbacks(it) }
        drainPending()
    }

    private fun isCurrent(engine: TextToSpeech, epoch: Long): Boolean = synchronized(this) {
        !closed && tts === engine && platformEpoch == epoch &&
            (platformState == PlatformState.STARTING || platformState == PlatformState.READY)
    }

    private fun isStarting(engine: TextToSpeech, epoch: Long): Boolean = synchronized(this) {
        isCurrent(engine, epoch) && platformState == PlatformState.STARTING
    }

    private fun isActive(engine: TextToSpeech, epoch: Long, id: String?): Boolean = synchronized(this) {
        id != null && isCurrent(engine, epoch) && id in activeIds
    }

    private fun setupListener(engine: TextToSpeech, epoch: Long): Boolean =
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = onMain {
                val callbacks = synchronized(this@TextToSpeechManager) {
                    if (!isActive(engine, epoch, utteranceId) || speakingStarted) return@onMain
                    speakingStarted = true
                    Pair(startCallbacks.remove(utteranceId), onSpeechStarted)
                }
                callbacks.first?.invoke()
                if (isActive(engine, epoch, utteranceId)) callbacks.second?.invoke()
            }
            override fun onDone(utteranceId: String?) = onMain { finishOne(engine, epoch, utteranceId) }
            override fun onError(utteranceId: String?) = onMain { finishOne(engine, epoch, utteranceId) }
            override fun onError(utteranceId: String?, status: Int) = onMain { finishOne(engine, epoch, utteranceId) }
            override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) = onMain {
                val callback = synchronized(this@TextToSpeechManager) {
                    if (isActive(engine, epoch, utteranceId)) onWordBoundary else null
                }
                callback?.invoke(start, end)
            }
        }) == TextToSpeech.SUCCESS

    private fun finishOne(engine: TextToSpeech, epoch: Long, id: String?) {
        val finishedEpoch = synchronized(this) {
            if (!isActive(engine, epoch, id) || !activeIds.remove(id)) return
            startCallbacks.remove(id)
            pendingUtterances = activeIds.size
            if (pendingUtterances > 0) return
            speakingStarted = false
            queueEpoch
        }
        notifyFinished(finishedEpoch)
    }

    private fun notifyFinished(expectedEpoch: Long) = onMain {
        val callback = synchronized(this) {
            if (!closed && activeIds.isEmpty() && queueEpoch == expectedEpoch) onSpeechFinished else null
        }
        callback?.invoke()
    }

    private fun clearPendingLocked() {
        queueEpoch++
        waiting.clear()
        waitingChars = 0
        activeIds.clear()
        startCallbacks.clear()
        pendingUtterances = 0
        speakingStarted = false
    }

    private fun failPlatform(expectedEpoch: Long, message: String, initializationOnly: Boolean = false,
        expectedQueueEpoch: Long? = null, completeRejectedRequest: Boolean = false) {
        val failure = synchronized(this) {
            if (closed || platformEpoch != expectedEpoch || platformState == PlatformState.FAILED ||
                (initializationOnly && platformState != PlatformState.STARTING) ||
                (expectedQueueEpoch != null && queueEpoch != expectedQueueEpoch)) return
            val hadPending = activeIds.isNotEmpty() || completeRejectedRequest
            val engine = tts
            tts = null
            platformState = PlatformState.FAILED
            platformEpoch++
            initTimeout?.let { mainHandler.removeCallbacks(it) }
            initTimeout = null
            clearPendingLocked()
            Triple(engine, hadPending, queueEpoch)
        }
        runCatching { failure.first?.shutdown() }
        android.util.Log.w("MeowTts", message)
        if (failure.second) notifyFinished(failure.third)
    }

    private fun cancelPlatform(releaseStarting: Boolean) {
        val cancelled = synchronized(this) {
            clearPendingLocked()
            val engine = tts
            val release = releaseStarting && platformState == PlatformState.STARTING
            if (release) {
                tts = null
                platformState = PlatformState.IDLE
                platformEpoch++
                initTimeout?.let { mainHandler.removeCallbacks(it) }
                initTimeout = null
            }
            Pair(engine, release)
        }
        onMain {
            runCatching { if (cancelled.second) cancelled.first?.shutdown() else cancelled.first?.stop() }
                .onFailure { android.util.Log.w("MeowTts", "Offline speech cleanup failed.") }
        }
    }

    private fun withNeural(use: (LocalNeuralSpeech) -> Unit) {
        synchronized(neuralLifecycleLock) {
            if (closed || neuralDisposed) return
            val backend = neuralLazy.value
            if (closed) { disposeNeuralLocked(); return }
            // LocalNeuralSpeech only queues work here; its actual generation and
            // main-thread user callbacks run after this wrapper operation.
            use(backend)
        }
    }

    private fun stopExistingNeural() = synchronized(neuralLifecycleLock) {
        if (!neuralDisposed && neuralLazy.isInitialized()) neuralLazy.value.stop()
    }

    private fun disposeNeuralLocked() {
        if (!neuralDisposed && neuralLazy.isInitialized()) {
            neuralDisposed = true
            neuralLazy.value.shutdown()
        }
    }

    override fun stop() {
        cancelPlatform(releaseStarting = true)
        stopExistingNeural()
    }

    override fun shutdown() {
        val engine = synchronized(this) {
            if (closed) return
            closed = true
            platformState = PlatformState.CLOSED
            platformEpoch++
            initTimeout?.let { mainHandler.removeCallbacks(it) }
            initTimeout = null
            clearPendingLocked()
            tts.also { tts = null }
        }
        synchronized(neuralLifecycleLock) { disposeNeuralLocked() }
        onMain { runCatching { engine?.shutdown() }
            .onFailure { android.util.Log.w("MeowTts", "Offline speech cleanup failed.") } }
    }

    internal companion object {
        const val MAX_PENDING_UTTERANCES = 32
        const val MAX_WAITING_CHARS = 32 * 1024
        const val INIT_TIMEOUT_MS = 10_000L
    }
}
