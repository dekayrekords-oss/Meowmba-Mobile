package com.example.meowmba.core.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.getFeatureConfig
import com.example.meowmba.core.diagnostics.LoopTelemetry
import com.example.meowmba.core.thermal.ThermalGovernor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * Always-on speech-to-text on a dedicated [AudioRecord] + sherpa streaming
 * zipformer. Android's SpeechRecognizer (AiAi / Google) is BUSY or
 * rate-limited on this Fold, so face-mode "just talk" has to live here —
 * the same hardware path as the wake-word spotter, never both at once.
 */
class SherpaAsrEngine internal constructor(
    context: Context,
    private val scope: CoroutineScope,
    private val audioSource: Int,
    private val bluetoothSco: Boolean,
    private val recognizerFactory: (() -> Recognizer)?,
    private val modelsAvailable: (() -> Boolean)?,
    private val loadDispatcher: CoroutineDispatcher,
    private val decodeDispatcher: CoroutineDispatcher,
    idleScope: CoroutineScope?,
    /** Test seam for session ownership: replaces microphone capture only. */
    private val captureBody: (suspend () -> Unit)? = null,
) : SpeechEngine, SpeechAudioCapture {
    constructor(
        context: Context,
        scope: CoroutineScope,
        /** Mic source. Meta glasses: BLUETOOTH_SCO via [bluetoothSco]. */
        audioSource: Int = MediaRecorder.AudioSource.VOICE_RECOGNITION,
        /**
         * True = capture from a Bluetooth SCO headset (Ray-Ban Meta glasses show
         * up as one). Starts the SCO link and prefers the BT device explicitly —
         * without setCommunicationDevice the phone keeps using its own mic even
         * with SCO on. Sherpa needs 16kHz; an 8kHz SCO link is upsampled 2x.
         */
        bluetoothSco: Boolean = false,
    ) : this(context, scope, audioSource, bluetoothSco, null, null, Dispatchers.IO, Dispatchers.Default, null)
    private val context = context.applicationContext ?: context
    override val deliversFinalResults = true
    override val continuousCapture = true
    override val finalizationPending get() = finalizer?.hasPending == true
    @Volatile private var activeSpeechAudio = false
    override val hasActiveSpeechAudio get() = running && activeSpeechAudio
    /** A cloud refiner needs the original audio even when local words are poor. */
    @Volatile var forwardEndpointAudio = false
    @Volatile var isInVoiceCall: () -> Boolean = { false }

    /** True when a Bluetooth SCO audio device is connected right now. */
    fun bluetoothHeadsetConnected(): Boolean {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
            ?: return false
        return am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS).any {
            it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        }
    }

    private var scoStarted = false

    override val isAvailable: Boolean
        get() = !destroyed && (modelsAvailable?.invoke() ?: VoiceModelStore(context).asrReady())

    private val _isListening = MutableStateFlow(false)
    override val isListening = _isListening.asStateFlow()

    /** True while the thermal governor is refusing to run the microphone. */
    val thermalSuspended: Boolean get() = !ThermalGovernor.allowAlwaysOnMic()

    private val _partialResults = MutableStateFlow("")
    override val partialResults = _partialResults.asStateFlow()

    @Volatile private var onResult: ((String) -> Unit)? = null
    @Volatile private var onError: ((Int) -> Unit)? = null

    @Volatile private var recognizer: Recognizer? = null
    @Volatile private var latestUse: Any? = null
    private var closePending = false // Guarded by captureMutex; failed native close stays owned.
    @Volatile private var captureJob: Job? = null
    private var restartAfterDrain = false // Guarded by this engine's monitor.
    private val captureMutex = Mutex()
    private val records = NativeAudioStreamOwner<AudioRecord> { it.release() }
    private val streams = NativeAudioStreamOwner<Stream> { it.release() }
    @Volatile private var destroyed = false
    @Volatile private var finalizer: SpeechFinalizer? = null
    private val idleJob = SupervisorJob(idleScope?.coroutineContext?.get(Job))
    private val idleRelease = IdleResourceRelease(
        CoroutineScope((idleScope?.coroutineContext ?: loadDispatcher) + idleJob),
        ticket = ::memoryTicket,
        release = { tryUnloadIdle(it); Unit },
    )
    private val asrMemoryOwner = AsrMemoryRecovery.Owner { tryUnloadIdle(memoryTicket()) }
    private val cleanupOwner = NativeAudioCleanupOwner {
        captureMutex.withLock {
            withContext(NonCancellable + loadDispatcher) { closeRecognizerLocked() }
            lastHeardPcm = ShortArray(0)
        }
    }

    init { AsrMemoryRecovery.shared.register(asrMemoryOwner) }

    /** Visibility/pressure never stop listening or load a model. Active and
     * queued demand owns the cache until its capture/decode has acknowledged. */
    internal fun setAppVisible(visible: Boolean) = idleRelease.setAppVisible(visible)
    internal fun requestTrimRelease() = idleRelease.requestTrimRelease()
    internal fun memoryTicket(): Any? = if (!destroyed && recognizer != null) latestUse else null

    /** Reversible eviction is distinct from destroy: the next listen/pre-roll
     * lazily reloads. Never wait behind a live microphone or free its pointer.
     * A failed close remains quarantined until a later close succeeds. */
    internal suspend fun tryUnloadIdle(expectedTicket: Any?): Boolean {
        if (expectedTicket == null || !captureMutex.tryLock()) return false
        try {
            return withContext(NonCancellable + loadDispatcher) {
                if (destroyed || latestUse !== expectedTicket || recognizer == null) return@withContext false
                closeRecognizerLocked()
                true
            }
        } finally { captureMutex.unlock() }
    }

    private fun closeRecognizerLocked() {
        try {
            streams.releasePending()
            records.releasePending()
            recognizer?.release()
            recognizer = null
            latestUse = null
            closePending = false
        } catch (failure: Throwable) {
            closePending = true
            throw failure
        }
    }

    /** Retain late native creation before the cancellable dispatcher return.
     * Destruction waits on captureMutex; no cancelled load can lose a handle. */
    private suspend fun ensureRecognizerLocked(): Recognizer? {
        if (closePending) withContext(NonCancellable + loadDispatcher) { closeRecognizerLocked() }
        // Rotate only after a quarantined close succeeds: that close clears
        // its old ticket and must not erase the replacement's idle deadline.
        latestUse = Any()
        recognizer?.let { return it }
        var made: Recognizer? = null
        try {
            cleanupOwner.beforeNativeAllocation()
            withContext(loadDispatcher) {
                made = recognizerFactory?.invoke() ?: buildRecognizer()
                recognizer = made
            }
            currentCoroutineContext().ensureActive()
            if (destroyed) return null
            made = null
            return recognizer
        } finally {
            // A destroy request owns cleanup after the mutex is released.
            // Otherwise close an unused late result before another demand.
            if (!destroyed && made != null) try {
                withContext(NonCancellable + loadDispatcher) { closeRecognizerLocked() }
            } catch (_: Throwable) { /* Exact failed owner remains quarantined. */ }
        }
    }

    @Volatile
    private var running = false
    @Volatile private var finishRequested = false

    override fun finishInput(): Boolean {
        if (!running) return false
        if (finalizationPending) return true
        finishRequested = true
        return true
    }

    @Volatile
    /** Audio of the last delivered final, never a newer endpoint waiting in the queue. */
    var lastHeardPcm: ShortArray = ShortArray(0)
        private set

    override fun snapshotCapturedAudio(): CapturedSpeechAudio? =
        lastHeardPcm.takeIf { it.isNotEmpty() }?.let {
            CapturedSpeechAudio(it.copyOf(), SAMPLE_RATE)
        }

    /**
     * Optional final decoder. The live recognizer retains capture, provisional
     * captions and endpointing; the selected local decoder supplies final text.
     * Null keeps streaming-only finalization.
     */
    @Volatile
    var finalTranscriptRefiner: FinalTranscriptRefiner? = null
        set(value) { synchronized(this) { if (!destroyed || value == null) field = value } }

    @Synchronized override fun startListening(onResult: (String) -> Unit, onError: (Int) -> Unit) {
        if (destroyed) {
            onError(android.speech.SpeechRecognizer.ERROR_CLIENT)
            return
        }
        this.onResult = onResult
        this.onError = onError
        _partialResults.value = ""
        if (!isAvailable) {
            onError(android.speech.SpeechRecognizer.ERROR_CLIENT)
            return
        }
        start()
    }

    @Synchronized override fun swapCallbacks(onResult: (String) -> Unit, onError: (Int) -> Unit) {
        if (destroyed) return
        this.onResult = onResult
        this.onError = onError
    }

    @Synchronized override fun stopListening() {
        onResult = null
        onError = null
        _isListening.value = false
        _partialResults.value = ""
        stop()
    }

    @Synchronized override fun destroy() {
        destroyed = true
        AsrMemoryRecovery.shared.unregister(asrMemoryOwner)
        idleRelease.close()
        idleJob.cancel()
        stopListening()
        finalTranscriptRefiner = null
        // Native decode/read cannot be interrupted mid-call. Dispose after it
        // exits, off main, even if the owning ViewModel scope was cancelled.
        cleanupOwner.request()
    }

    suspend fun destroyAndAwait() {
        val worker = captureJob
        destroy()
        check(worker !== currentCoroutineContext()[Job]) { "An ASR capture worker cannot await its own destruction" }
        withContext(NonCancellable) { worker?.join(); cleanupOwner.await() }
    }

    /**
     * Only one capture loop may exist. The test and the launch have to be a
     * single step: two callers racing through a volatile read both see "not
     * running", both start a loop, and the mic ends up with two recognizers
     * decoding it — which is how seven DefaultDispatch workers ended up in
     * `captureLoop` at once.
     */
    @Synchronized
    private fun start() {
        if (destroyed || running) return
        // stop() only requests cancellation. A session opened while the old
        // loop drains must start after it acknowledges: refusing here left the
        // caller believing its session was open with no microphone, so speech
        // after a barge-in watch ended was never heard. stop() cancels this.
        if (captureJob?.isCompleted == false) {
            restartAfterDrain = true
            return
        }
        restartAfterDrain = false
        if (!ThermalGovernor.allowAlwaysOnMic()) {
            // No onError on purpose. An error callback invites the caller to
            // retry, and retrying a device at THERMAL_STATUS_SEVERE is exactly
            // the restart loop that turns "warm" into "too hot to hold".
            Log.w(TAG, "ASR start refused: thermal status ${ThermalGovernor.currentStatus()}")
            return
        }
        // Reserve demand before launch, including a lazy job cancelled before
        // its body starts. Completion, rather than stop(), is acknowledgement.
        val use = idleRelease.beginUse()
        running = true
        activeSpeechAudio = false
        finishRequested = false
        _isListening.value = true
        // A cancelled AudioRecord.read/native decode may still be returning.
        // Wait for its finally/release before starting another stream. Checking
        // the PARENT scope's isActive allowed the old loop to resume when a
        // new session set the shared running flag back to true.
        val job = try {
            scope.launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
                captureMutex.withLock {
                    currentCoroutineContext().ensureActive()
                    if (destroyed) return@withLock
                    val body = captureBody
                    if (body != null) body() else captureLoop()
                }
            }
        } catch (failure: Throwable) {
            running = false
            _isListening.value = false
            idleRelease.endUse(use)
            throw failure
        }
        // Publish before registering: a cancelled parent may have completed
        // this lazy job without executing any body/finally block.
        captureJob = job
        job.invokeOnCompletion {
            try {
                synchronized(this@SherpaAsrEngine) {
                    if (captureJob === job) {
                        running = false
                        _isListening.value = false
                        captureJob = null
                        // Before endUse, so idle cleanup cannot evict between sessions.
                        if (restartAfterDrain) runCatching { start() }
                    }
                }
            } finally { idleRelease.endUse(use) }
        }
        job.start()
    }

    @Synchronized fun stop() {
        running = false
        restartAfterDrain = false
        _isListening.value = false
        try { finalizer?.close() }
        finally { captureJob?.cancel() }
    }

    suspend fun stopAndAwait(timeoutMs: Long = 800L) {
        stop()
        val job = captureJob ?: return
        if (job === currentCoroutineContext()[Job]) return
        withTimeoutOrNull(timeoutMs) { job.join() }
        if (job.isCompleted && captureJob === job) captureJob = null
    }

    private suspend fun captureLoop() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            running = false
            _isListening.value = false
            withContext(Dispatchers.Main) {
                onError?.invoke(android.speech.SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
            }
            return
        }

        // On a cold start the decoder can take seconds to load. Let AudioRecord
        // hold the first words in its bounded PCM buffer during that load.
        // The capture mutex stays held until BOTH the recorder and the loader
        // finish. Cancellation releases the mic before waiting on a native load.
        val cold = recognizer == null || closePending
        coroutineScope {
            val loading = async(start = if (cold) CoroutineStart.DEFAULT else CoroutineStart.UNDISPATCHED) {
                try { ensureRecognizerLocked() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    Log.w(TAG, "ASR init failed", failure)
                    null
                }
            }
            try { captureAudio(cold) { loading.await() } }
            finally { loading.cancel() }
        }
    }

    private suspend fun captureAudio(cold: Boolean, decoder: suspend () -> Recognizer?) {
        try {
        if (bluetoothSco) {
            // Route the glasses' mic before opening AudioRecord. minSdk 31 so
            // setCommunicationDevice is always available (BLUETOOTH_CONNECT is
            // declared in the manifest).
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
            val scoDevice = am?.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)
                ?.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            if (am != null && scoDevice != null) {
                runCatching {
                    am.startBluetoothSco()
                    am.isBluetoothScoOn = true
                    am.setCommunicationDevice(scoDevice)
                    scoStarted = true
                    Log.i(TAG, "Bluetooth SCO routing requested for glasses mic")
                }.onFailure { Log.w(TAG, "SCO start failed", it) }
            } else {
                Log.w(TAG, "bluetoothSco requested but no SCO device connected — using built-in path")
            }
        }

        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL, ENCODING)
        if (minBuf <= 0) {
            stopScoRouting()
            withContext(Dispatchers.Main.immediate) { onError?.invoke(android.speech.SpeechRecognizer.ERROR_AUDIO) }
            return
        }
        val record = try {
            records.adopt { AudioRecord(
                if (scoStarted) MediaRecorder.AudioSource.VOICE_COMMUNICATION else audioSource,
                SAMPLE_RATE, CHANNEL, ENCODING,
                recorderBufferBytes(minBuf, SAMPLE_RATE, cold),
            ) }
        } catch (e: Exception) {
            Log.w(TAG, "AudioRecord construction failed", e)
            null
        }
        // 8kHz SCO links (older HFP) can't do 16k — retry at 8k and upsample.
        var scoRate8k = false
        val effectiveRecord = if (record != null && record.state == AudioRecord.STATE_INITIALIZED) {
            record
        } else {
            records.releasePending()
            if (scoStarted) {
                scoRate8k = true
                try {
                    records.adopt { AudioRecord(
                        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                        8000, CHANNEL, ENCODING,
                        recorderBufferBytes(minBuf, 8_000, cold),
                    ) }.let { fallback ->
                        if (fallback.state == AudioRecord.STATE_INITIALIZED) fallback
                        else { records.releasePending(); null }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "8k SCO AudioRecord failed", e)
                    null
                }
            } else null
        }
        if (effectiveRecord == null) {
            stopScoRouting()
            withContext(Dispatchers.Main.immediate) { onError?.invoke(android.speech.SpeechRecognizer.ERROR_AUDIO) }
            return
        }

        var sessionFinalizer: SpeechFinalizer? = null
        try {
            // The endpoint can run 30s. A 20s ring silently dropped the first ten
            // seconds of a long utterance before the final Whisper pass saw it.
            val uttered = PcmRingBuffer(AsrCaptureBounds.PCM_CAPACITY)
            lastHeardPcm = ShortArray(0)
            val activeFinalizer = SpeechFinalizer(
                CoroutineScope(scope.coroutineContext + Dispatchers.Default),
                refine = { audio -> finalTranscriptRefiner?.transcribe(audio) },
                deliver = { text, audio ->
                    withContext(Dispatchers.Main.immediate) {
                        if (running) {
                            // Publish this final's audio immediately before its
                            // callback. Capture must not replace it at enqueue time
                            // while an earlier utterance is still being refined.
                            lastHeardPcm = audio
                            Log.i(TAG, "ASR final delivered characters=${text.length}")
                            runCatching { onResult?.invoke(text) }
                        }
                    }
                },
                discard = {
                    withContext(Dispatchers.Main.immediate) {
                        if (running) { lastHeardPcm = ShortArray(0); onResult?.invoke("") }
                    }
                },
                onTooQuiet = {
                    withContext(Dispatchers.Main.immediate) {
                        if (running) {
                            lastHeardPcm = ShortArray(0)
                            onError?.invoke(SpeechCaptureFeedback.TOO_QUIET)
                        }
                    }
                },
                timing = { queueMs, refinementMs ->
                    Log.i(TAG, "ASR finalization queueMs=$queueMs refineMs=$refinementMs")
                },
            )
            sessionFinalizer = activeFinalizer
            finalizer = activeFinalizer
            currentCoroutineContext().ensureActive()
            if (!running) return
            effectiveRecord.startRecording()
            check(effectiveRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Microphone did not start" }
            Log.i(TAG, "ASR capture rate=${effectiveRecord.sampleRate} channels=${effectiveRecord.channelCount} " +
                "source=${effectiveRecord.audioSource} routeType=${effectiveRecord.routedDevice?.type ?: -1} " +
                "bufferFrames=${effectiveRecord.bufferSizeInFrames} finalRefiner=${finalTranscriptRefiner != null}")
            val rec = decoder()
            currentCoroutineContext().ensureActive()
            if (!running) return
            if (rec == null) {
                running = false
                _isListening.value = false
                withContext(Dispatchers.Main.immediate) { onError?.invoke(android.speech.SpeechRecognizer.ERROR_CLIENT) }
                return
            }
            val s = streams.adopt { rec.createStream() }
            if (!s.isValid) {
                Log.w(TAG, "createStream failed")
                withContext(Dispatchers.Main.immediate) { onError?.invoke(android.speech.SpeechRecognizer.ERROR_CLIENT) }
                return
            }
            Log.i(TAG, "always-on ASR listening")
            val pcm = ShortArray(CHUNK_SAMPLES)
            val fullFrame = FloatArray(CHUNK_SAMPLES * if (scoRate8k) 2 else 1)
            val signalGate = SpeechEnergyGate(effectiveRecord.sampleRate).also {
                it.setThresholdScale(ThermalGovernor.asrGateScale())
            }
            val preRoll = PcmRingBuffer(PRE_ROLL_SAMPLES)
            var gateOpen = false
            var thermalCheck = 0
            // Calls have an independent final pass. A speculative draft can use
            // two consistent 100 ms frames without changing the final transcript.
            val preview = StreamingTranscriptPreview(stableForMs =
                if (isInVoiceCall() && finalTranscriptRefiner != null) 90L else 240L)
            var decodeNanos = 0L

            while (running && currentCoroutineContext().isActive) {
                val read = effectiveRecord.read(pcm, 0, pcm.size)
                currentCoroutineContext().ensureActive()
                if (read < 0) {
                    Log.w(TAG, "ASR AudioRecord read failed code=$read")
                    withContext(Dispatchers.Main.immediate) {
                        if (running) onError?.invoke(android.speech.SpeechRecognizer.ERROR_AUDIO)
                    }
                    break
                }
                if (read == 0) continue
                InputSoundLevel.publishPcm(pcm, read)
                LoopTelemetry.hit("asr.chunk")
                if (++thermalCheck >= THERMAL_CHECK_CHUNKS) {
                    thermalCheck = 0
                    if (!ThermalGovernor.allowAlwaysOnMic()) {
                        Log.w(TAG, "thermal status ${ThermalGovernor.currentStatus()}: releasing microphone")
                        break
                    }
                    // Only between utterances. Raising the floor under somebody
                    // who is already talking would clip the rest of their turn.
                    if (!gateOpen) signalGate.setThresholdScale(ThermalGovernor.asrGateScale())
                }
                val gateIsOpen = signalGate.shouldDecode(pcm, read)
                if (gateIsOpen) activeSpeechAudio = true
                val finishQuietTail = AsrCaptureEndpoint.finishOnQuietTail(
                    gateOpen, gateIsOpen, uttered.size,
                )
                val open = gateIsOpen || finishRequested || finishQuietTail
                if (!open) {
                    // Only quiet is buffered: it is what precedes the next
                    // rising edge, the same lead-in trick VadGate uses in front
                    // of the keyword spotter. Without the replay below an energy
                    // gate silently eats the first word of every utterance.
                    preRoll.append(pcm, read, repeatEach = 1)
                    gateOpen = false
                    LoopTelemetry.hit("asr.gate_skip")
                    continue
                }
                LoopTelemetry.hit("asr.decoding_chunk")
                if (!gateOpen) {
                    gateOpen = true
                    val lead = preRoll.snapshot()
                    if (lead.isNotEmpty()) {
                        uttered.append(lead, lead.size, repeatEach = if (scoRate8k) 2 else 1)
                        s.acceptWaveform(buildAsrFrame(lead, lead.size, scoRate8k, fullFrame), SAMPLE_RATE)
                    }
                    preRoll.clear()
                }
                // Store at the rate advertised to Whisper and audio consumers.
                // Previously 8k SCO was incorrectly sent to Whisper as 16k.
                uttered.append(pcm, read, repeatEach = if (scoRate8k) 2 else 1)

                // Sherpa wants 16kHz. Repeat samples from an 8kHz SCO link 2x
                // to preserve timebase; this does not add missing bandwidth.
                s.acceptWaveform(buildAsrFrame(pcm, read, scoRate8k, fullFrame), SAMPLE_RATE)

                val forcedEndpoint = finishRequested || finishQuietTail ||
                    uttered.size >= SAMPLE_RATE * AsrCaptureBounds.MAX_ENDPOINT_SECONDS
                if (forcedEndpoint) {
                    finishRequested = false
                    // Flush decoder look-ahead without permanently closing the
                    // shared continuous stream's feature extractor.
                    s.acceptWaveform(FloatArray(SAMPLE_RATE / 2), SAMPLE_RATE)
                }

                val decodeStarted = System.nanoTime()
                LoopTelemetry.measure("asr.decode") {
                    while (rec.isReady(s)) rec.decode(s)
                }
                currentCoroutineContext().ensureActive()
                decodeNanos += System.nanoTime() - decodeStarted
                val text = SpokenText.polish(rec.resultText(s))
                val stablePreview = preview.update(text, System.nanoTime() / 1_000_000L)
                if (stablePreview != _partialResults.value) {
                    _partialResults.value = stablePreview
                }

                // The final pass reads all captured PCM. A stable complete question
                // need not also wait for the streaming decoder's blank-token lookahead.
                val refinedQuestion = isInVoiceCall() && finalTranscriptRefiner != null &&
                    VoiceEndpointing.readyForFinalPass(text, stablePreview)
                val quiet = signalGate.hasEndpointSilenceFor(text)
                val finishQuestion = !forcedEndpoint && refinedQuestion && !quiet &&
                    signalGate.hasQuestionTail(stableQuestion = true, decoderEndpoint = rec.isEndpoint(s))
                if (forcedEndpoint || finishQuestion || (quiet && (refinedQuestion || rec.isEndpoint(s)))) {
                    if (finishQuestion) Log.i(TAG, "ASR relative quiet after stable question")
                    rec.reset(s)
                    signalGate.reset()
                    preRoll.clear()
                    gateOpen = false
                    preview.reset()
                    val audio = uttered.snapshot()
                    uttered.clear()
                    Log.i(TAG, "ASR endpoint ${AsrPcmSummary.from(audio, SAMPLE_RATE)} " +
                        "decodeMs=${decodeNanos / 1_000_000L} characters=${text.length}")
                    if (forwardEndpointAudio) {
                        withContext(Dispatchers.Main.immediate) {
                            if (running) { lastHeardPcm = audio; onResult?.invoke(text) }
                        }
                    } else if (!activeFinalizer.offer(text, audio) && running) {
                        Log.w(TAG, "ASR refinement queue full")
                        withContext(Dispatchers.Main.immediate) {
                            onError?.invoke(android.speech.SpeechRecognizer.ERROR_RECOGNIZER_BUSY)
                        }
                    }
                    activeSpeechAudio = false
                    decodeNanos = 0L
                    _partialResults.value = ""
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (running) {
                Log.w(TAG, "ASR capture loop failed", e)
                withContext(Dispatchers.Main.immediate) {
                    onError?.invoke(android.speech.SpeechRecognizer.ERROR_AUDIO)
                }
            }
        } finally {
            activeSpeechAudio = false
            InputSoundLevel.clear("sherpa_pcm")
            runCatching { sessionFinalizer?.close() }
            if (finalizer === sessionFinalizer) finalizer = null
            runCatching { effectiveRecord.stop() }
            runCatching { records.releasePending() }
            runCatching { streams.releasePending() }
        }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w(TAG, "ASR microphone setup/cleanup failed", failure)
            withContext(Dispatchers.Main.immediate) {
                if (running) onError?.invoke(android.speech.SpeechRecognizer.ERROR_AUDIO)
            }
        } finally { stopScoRouting() }
    }

    private fun stopScoRouting() {
        if (!scoStarted) return
        scoStarted = false
        runCatching {
            val manager = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
            manager?.clearCommunicationDevice()
            manager?.stopBluetoothSco()
            manager?.isBluetoothScoOn = false
        }
    }

    /**
     * Transcribes a finished PCM buffer with the cached streaming recognizer.
     *
     * This is how a one-breath command survives the wake handoff: the keyword
     * spotter cannot produce text, so everything said around the wake phrase
     * lives only in its pre-roll. Decoding that buffer here recovers the words
     * instead of losing the first syllables to recognizer startup.
     *
     * Returns null when the ASR models are not installed or decoding failed.
     * MUST NOT be called while this engine's capture loop is running — the
     * caller stops it first (wake standby and always-on never hold the mic at
     * once, and the spotter has already released AudioRecord by wake time).
     */
    suspend fun transcribePcm(pcm: ShortArray): String? {
        // Never wait behind an active open-mic session for a pre-roll request.
        if (destroyed || pcm.isEmpty() || running) return null
        val use = synchronized(this) { if (destroyed) null else idleRelease.beginUse() } ?: return null
        return try { captureMutex.withLock {
            currentCoroutineContext().ensureActive()
            if (destroyed || pcm.isEmpty()) return@withLock null
            if (running || captureJob?.isCompleted == false) return@withLock null
            if (!isAvailable) return@withLock null
            val rec = try { ensureRecognizerLocked() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    Log.w(TAG, "pre-roll ASR init failed", failure)
                    null
                } ?: return@withLock null
            val result = withContext(decodeDispatcher) {
                runCatching {
                    val s = streams.adopt { rec.createStream() }
                    try {
                        if (!s.isValid) {
                            Log.w(TAG, "pre-roll createStream failed")
                            return@runCatching null
                        }
                        val frame = FloatArray(pcm.size)
                        for (i in pcm.indices) frame[i] = pcm[i] / PCM16_FULL_SCALE
                        s.acceptWaveform(frame, SAMPLE_RATE)
                        // Flush the tail: without inputFinished the last chunk can
                        // sit undecoded and the transcript loses trailing words.
                        s.inputFinished()
                        while (rec.isReady(s)) rec.decode(s)
                        SpokenText.polish(rec.resultText(s))
                    } finally {
                        runCatching { streams.releasePending() }
                    }
                }.getOrElse {
                    if (it is CancellationException) throw it
                    Log.w(TAG, "pre-roll transcription failed", it)
                    null
                }
            }
            currentCoroutineContext().ensureActive()
            if (destroyed) null else result
        } } finally { idleRelease.endUse(use) }
    }

    /**
     * PCM16 to a normalised float frame for sherpa, upsampling 2x when the mic
     * came up on an 8kHz SCO link.
     *
     * [reuse] is the per-loop scratch buffer; it is only handed back when the
     * frame is exactly one full chunk, which is the common case, so the steady
     * state allocates nothing.
     */
    private fun buildAsrFrame(
        src: ShortArray,
        count: Int,
        scoRate8k: Boolean,
        reuse: FloatArray,
    ): FloatArray {
        val want = count * if (scoRate8k) 2 else 1
        val frame = if (want == reuse.size) reuse else FloatArray(want)
        if (scoRate8k) {
            for (i in 0 until count) {
                val v = src[i] / PCM16_FULL_SCALE
                frame[2 * i] = v
                frame[2 * i + 1] = v
            }
        } else {
            for (i in 0 until count) frame[i] = src[i] / PCM16_FULL_SCALE
        }
        return frame
    }

    private fun buildRecognizer(): Recognizer {
        val store = VoiceModelStore(context)
        val pack = store.resolvedAsr()
            ?: error("ASR pack not ready")
        if (!pack.encoder.contains("int8")) {
            error("refusing non-int8 ASR encoder ${pack.encoder}")
        }
        val dir = File(store.root, pack.dir).absolutePath
        Log.i(TAG, "loading ASR pack ${pack.dir} (${pack.modelType})")
        return NativeRecognizer(OnlineRecognizer(
            assetManager = null,
            config = OnlineRecognizerConfig(
                featConfig = getFeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = "$dir/${pack.encoder}",
                        decoder = "$dir/${pack.decoder}",
                        joiner = "$dir/${pack.joiner}",
                    ),
                    tokens = "$dir/${pack.tokens}",
                    modelType = pack.modelType,
                    numThreads = 3,
                ),
                endpointConfig = EndpointConfig(
                    rule1 = EndpointRule(false, 3.2f, 0.0f),
                    // The energy gate adds more time for ambiguous or unfinished speech.
                    rule2 = EndpointRule(true, VoiceEndpointing.FAST_ACOUSTIC_MS / 1000f, 0.0f),
                    rule3 = EndpointRule(false, 0.0f, AsrCaptureBounds.MAX_ENDPOINT_SECONDS.toFloat()),
                ),
                enableEndpoint = true,
                decodingMethod = "modified_beam_search",
                maxActivePaths = 8,
            ),
        ))
    }

    /** Small native boundary used by the ownership tests without loading JNI,
     * recording audio or mocking a live SDK pointer. The production adapter
     * preserves the same recognizer/stream calls and owns their exact handles. */
    internal interface Recognizer {
        fun createStream(): Stream
        fun reset(stream: Stream)
        fun decode(stream: Stream)
        fun isEndpoint(stream: Stream): Boolean
        fun isReady(stream: Stream): Boolean
        fun resultText(stream: Stream): String
        fun release()
    }
    internal interface Stream {
        val isValid: Boolean
        fun acceptWaveform(samples: FloatArray, sampleRate: Int)
        fun inputFinished()
        fun release()
    }
    private class NativeStream(val native: OnlineStream) : Stream {
        override val isValid get() = native.ptr != 0L
        override fun acceptWaveform(samples: FloatArray, sampleRate: Int) = native.acceptWaveform(samples, sampleRate)
        override fun inputFinished() = native.inputFinished()
        override fun release() = native.release()
    }
    private class NativeRecognizer(private val native: OnlineRecognizer) : Recognizer {
        override fun createStream(): Stream = NativeStream(native.createStream())
        override fun reset(stream: Stream) = native.reset((stream as NativeStream).native)
        override fun decode(stream: Stream) = native.decode((stream as NativeStream).native)
        override fun isEndpoint(stream: Stream) = native.isEndpoint((stream as NativeStream).native)
        override fun isReady(stream: Stream) = native.isReady((stream as NativeStream).native)
        override fun resultText(stream: Stream) = native.getResult((stream as NativeStream).native).text
        override fun release() = native.release()
    }

    companion object {
        // PCM16 mono, four seconds on cold start (128 KB at 16 kHz).
        // AudioRecord.read still requests one 100 ms frame at a time.
        internal fun recorderBufferBytes(minimum: Int, rate: Int, cold: Boolean): Int =
            maxOf(minimum * 4, SAMPLE_RATE, if (cold) rate * 2 * 4 else 0)

        private const val TAG = "SherpaAsr"
        private const val SAMPLE_RATE = AsrCaptureBounds.SAMPLE_RATE
        private const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
        private const val CHUNK_SAMPLES = SAMPLE_RATE / 10
        private const val PCM16_FULL_SCALE = 32_768.0f
        /**
         * Raw audio kept so a rising gate edge can replay what it cost to detect.
         * 500 ms comfortably covers the onset an energy threshold sleeps through.
         */
        private const val PRE_ROLL_SAMPLES = SAMPLE_RATE / 2
        /** Thermal is re-read once a second, not once per 100 ms chunk. */
        private const val THERMAL_CHECK_CHUNKS = 10
    }
}
