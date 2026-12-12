package com.example.meowmba.core.agent

import android.app.ActivityManager
import android.content.Context
import android.os.PowerManager
import com.example.meowmba.core.agent.bundles.Lfm3BundleRegistry
import com.example.meowmba.core.agent.bundles.Lfm3BundleSpec
import com.example.meowmba.core.agent.bundles.Lfm3Capability
import com.example.meowmba.core.agent.bundles.Lfm3FileRole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Experimental QA adapter using pinned media API v1. Each request requires an
 * explicit acknowledgement because modality RAM/quality are not phone-tested.
 * No URI/recorder/network/cloud access,
 * automatic download/model selection, owner history or automatic playback.
 * All events are local inference results, never action/tool receipts. */
internal class Lfm3MediaQa(context: Context) {
    private val context = context.applicationContext ?: context
    private val ownedRequests = ConcurrentHashMap<Long, Job>()
    private val ownedActive = AtomicReference<ActiveTurn?>()
    private val speechOwner = Any()
    private val memoryNoticeOwner = Any()
    private val ownershipLock = Any()
    private var unloadInProgress = false
    @Volatile private var ownedTicket: Any? = null
    init { speechCache = this.context.cacheDir.canonicalFile }

    sealed interface Event {
        /** App cleanup/retry status, never generated text or a speech result. */
        data class Progress(val message: String) : Event
        data class PartialText(val text: String) : Event
        data class CompletedText(val text: String, val metrics: Metrics) : Event
        /** A capped utterance is explicitly incomplete; the UI must say so. */
        data class SpeechReady(val file: File, val info: Lfm3WavInfo, val complete: Boolean, val metrics: Metrics) : Event
    }
    data class Metrics(val bundleId: String, val runtimeCommit: String, val contextTokens: Int,
                       val finishReason: String, val openMillis: Double, val prefillMillis: Double, val decodeMillis: Double,
                       val privateChannelOpen: Boolean = false, val filterStopped: Boolean = false) {
        val complete: Boolean get() = finishReason == "eog" && !privateChannelOpen && !filterStopped
        val limited: Boolean get() = !complete
    }

    /** Caller explicitly chooses VISION or OMNI. RGB must already be bounded;
     * do not decode an arbitrary compressed file before validating its bounds. */
    fun caption(bundleId: String, rgb: ByteArray, width: Int, height: Int,
                prompt: String = "Describe this image briefly. Do not invent details.",
                experimentalAcknowledged: Boolean = false): Flow<Event> = recoverMedia(bundleId, Lfm3Capability.VISION_INPUT) { recovery -> flow {
        requireExperimental(experimentalAcknowledged)
        val spec = requireSpec(bundleId, Lfm3Capability.VISION_INPUT)
        Lfm3MediaProfiles.requireImageShape(spec, width, height)
        val input = (recovery.payload as? ImageInput) ?: ImageInput(
            Lfm3MediaInputs.rgbCopy(rgb, width, height, Lfm3MediaProfiles.imageSide(spec)), width, height, Lfm3MediaInputs.prompt(prompt)
        ).also { recovery.payload = it; recovery.canReplay = true }
        val outputLimit = Lfm3MediaProfiles.textOutputTokens(spec)
        use(spec, RequestKind.TEXT, outputLimit, recovery, begin = { engine, generation ->
            Lfm3Native.beginImage(engine.handle, input.rgb, input.width, input.height, messages(input.prompt), outputLimit, generation)
        })
    } }.flowOn(LocalInferenceRuntime.dispatcher)

    /** Supplied finite 16 kHz PCM only. Reject other rates before copying PCM
     * or acquiring a model; the loaded native diagnostic is also checked before
     * encoding. No resampler or live-ASR claim is hidden in this operation. */
    fun transcribe(bundleId: String, pcm: FloatArray, sampleRate: Int,
                   experimentalAcknowledged: Boolean = false): Flow<Event> = recoverMedia(bundleId, Lfm3Capability.AUDIO_INPUT) { recovery -> flow {
        requireExperimental(experimentalAcknowledged)
        val spec = requireSpec(bundleId, Lfm3Capability.AUDIO_INPUT)
        val input = (recovery.payload as? AudioInput) ?: AudioInput(
            Lfm3MediaInputs.asrPcmCopy(pcm, sampleRate), sampleRate
        ).also { recovery.payload = it; recovery.canReplay = true }
        use(spec, RequestKind.TEXT, TEXT_OUTPUT_TOKENS, recovery, begin = { engine, generation ->
            check(engine.inputRate == input.sampleRate) { "Audio rate must be ${engine.inputRate} Hz for this bundle." }
            Lfm3Native.beginAudio(engine.handle, input.pcm, input.sampleRate, messages("Transcribe the supplied audio accurately."), TEXT_OUTPUT_TOKENS, generation)
        })
    } }.flowOn(LocalInferenceRuntime.dispatcher)

    /** Strict canonical PCM16/mono 16 kHz WAV only; validate its finite payload
     * and rate before allocating float PCM or acquiring a model. No resampling. */
    fun transcribeWav(bundleId: String, bytes: ByteArray,
                      experimentalAcknowledged: Boolean = false): Flow<Event> = recoverMedia(bundleId, Lfm3Capability.AUDIO_INPUT) { recovery -> flow {
        requireExperimental(experimentalAcknowledged)
        val spec = requireSpec(bundleId, Lfm3Capability.AUDIO_INPUT)
        val input = (recovery.payload as? AudioInput) ?: Lfm3MediaInputs.asrWavDecode(bytes).let {
            AudioInput(it.samples, it.sampleRate)
        }.also { recovery.payload = it; recovery.canReplay = true }
        use(spec, RequestKind.TEXT, TEXT_OUTPUT_TOKENS, recovery, begin = { engine, generation ->
            check(engine.inputRate == input.sampleRate) { "Audio rate must be ${engine.inputRate} Hz for this bundle." }
            Lfm3Native.beginAudio(engine.handle, input.pcm, input.sampleRate,
                messages("Transcribe the supplied audio accurately."), TEXT_OUTPUT_TOKENS, generation)
        })
    } }.flowOn(LocalInferenceRuntime.dispatcher)

    /** Caller explicitly requests speech from AUDIO or OMNI. A generated WAV
     * is saved to new app cache and returned for a separate playback action. */
    fun speak(bundleId: String, text: String, experimentalAcknowledged: Boolean = false): Flow<Event> = recoverMedia(bundleId, Lfm3Capability.AUDIO_OUTPUT) { recovery -> flow {
        requireExperimental(experimentalAcknowledged)
        val spec = requireSpec(bundleId, Lfm3Capability.AUDIO_OUTPUT)
        val request = (recovery.payload as? String) ?: Lfm3MediaInputs.speech(text)
            .also { recovery.payload = it; recovery.canReplay = true }
        use(spec, RequestKind.SPEECH, SPEECH_OUTPUT_STEPS, recovery, begin = { engine, generation ->
            Lfm3Native.beginSpeech(engine.handle, request, SPEECH_OUTPUT_STEPS, generation)
        })
    } }.flowOn(LocalInferenceRuntime.dispatcher)

    private class RecoveryRequest {
        var engine: Engine? = null
        var initialTicket: Any? = null
        var voiceTicket: Any? = null
        var payload: Any? = null
        var canReplay = false
        var capability: Lfm3Capability? = null
    }
    private data class ImageInput(val rgb: ByteArray, val width: Int, val height: Int, val prompt: String)
    private data class AudioInput(val pcm: FloatArray, val sampleRate: Int)

    private fun recoverMedia(bundleId: String, capability: Lfm3Capability,
                             primary: (RecoveryRequest) -> Flow<Event>): Flow<Event> = flow {
        val spec = requireSpec(bundleId, capability)
        val recovery = RecoveryRequest().also { it.capability = capability }
        val requestId = nextId()
        val job = checkNotNull(currentCoroutineContext()[Job])
        try {
        synchronized(ownershipLock) {
            check(!unloadInProgress) { "This local media session is still unloading. Retry after cleanup finishes." }
            requests[requestId] = job
            ownedRequests[requestId] = job
        }
        emitAll(LocalMemoryRecovery.stream(
            primary = { flow {
                lastMetrics = null
                recovery.engine = null
                recovery.initialTicket = LocalInferenceRuntime.models.releaseTicket()
                recovery.voiceTicket = com.example.meowmba.core.audio.LocalVoiceRuntime.memoryTicket()
                recovery.canReplay = recovery.payload != null
                emitAll(primary(recovery))
            } },
            isPublishedOutput = { event -> when (event) {
                is Event.Progress -> false
                is Event.PartialText -> event.text.isNotEmpty()
                else -> true
            } },
            notice = { Event.Progress(it.message) },
            release = { LocalInferenceRuntime.releaseForMemoryRecovery(recovery.engine, recovery.initialTicket, recovery.voiceTicket) },
            admission = { requireMemory(spec, resident = false, capability = capability) },
            canReplay = { recovery.canReplay },
        )) } finally {
            requests.remove(requestId)
            ownedRequests.remove(requestId)
        }
    }

    private enum class RequestKind { TEXT, SPEECH }
    private suspend fun FlowCollector<Event>.use(spec: Lfm3BundleSpec, kind: RequestKind, limit: Int,
                                                recovery: RecoveryRequest,
                                                begin: (Engine, Long) -> Unit) {
        requireRuntime()
        check(limit in 1..512)
        try {
            LocalInferenceRuntime.models.withModelSuspending(
                key = Lfm3MediaProfiles.cacheKey(spec),
                canReuse = { engine: Engine -> engine.ready && !engine.failed },
                create = {
                    recovery.initialTicket = LocalInferenceRuntime.models.releaseTicket()
                    ownedTicket = recovery.initialTicket
                    requireMemory(spec, resident = false, capability = recovery.capability)
                    // Verification may suspend; the pool has already closed the
                    // previous runtime and holds its lease throughout.
                    val bundle = Lfm3QaChat.store(context).verified(spec)
                        ?: error("Install the complete ${spec.label} bundle from Local models first.")
                    currentCoroutineContext().ensureActive()
                    requireMemory(spec, resident = false, capability = recovery.capability)
                    // Allocate every managed ownership field before open returns
                    // a native handle, with no suspension after open.
                    Engine(spec).apply {
                        recovery.engine = this
                        initialize(bundle.modelFile.path, bundle.file(spec.files.single { it.role == Lfm3FileRole.PROJECTOR }.name).path)
                    }
                },
            ) { engine ->
                recovery.engine = engine
                recovery.initialTicket = LocalInferenceRuntime.models.releaseTicket()
                ownedTicket = recovery.initialTicket
                requireMemory(spec, resident = true, capability = recovery.capability)
                val generation = nextId()
                val turn = ActiveTurn(checkNotNull(currentCoroutineContext()[Job]), engine.handle, generation)
                check(active.compareAndSet(null, turn)) { "Another media generation owns the model lease." }
                ownedActive.set(turn)
                var savedWav: File? = null
                var failure: Throwable? = null
                var filter: Lfm3PublicText? = null
                var snapshot: JSONObject? = null
                lastMetrics = null
                fun captureMetrics(phase: String): JSONObject {
                    val native = runCatching { JSONObject(Lfm3Native.diagnostics(engine.handle)) }.getOrNull()
                    val matches = native?.optLong("generation_id", -1L) == generation
                    return (if (matches) checkNotNull(native) else JSONObject())
                        .put("managed_generation_id", generation)
                        .put("diagnostics_generation_matches", matches)
                        .put("managed_bundle_id", spec.id)
                        .put("metrics_phase", phase)
                        .put("private_channel_open", filter?.privateChannelOpen ?: JSONObject.NULL)
                        .put("filter_stopped", filter?.stopped ?: JSONObject.NULL)
                        .put("public_utf8_bytes", filter?.text?.toByteArray(Charsets.UTF_8)?.size ?: 0)
                        .put("requested_output_tokens", limit)
                        .also { snapshot = it; lastMetrics = it.toString() }
                }
                try {
                    // The pool owns the published native handle before any
                    // diagnostic allocation/parse can throw.
                    requireCurrent(turn)
                    engine.readIdentity()
                    Lfm3GenerationGuard(
                        readSafety = { requireMemory(spec, resident = true, capability = recovery.capability) },
                        cancelNative = { Lfm3Native.cancel(engine.handle, generation) },
                    ).protect { guard ->
                        guard.nativeCall { nativeCall(turn) { begin(engine, generation) } }
                        requireCurrent(turn)
                        val initial = JSONObject(Lfm3Native.diagnostics(engine.handle))
                        val prefixOpen = if (kind == RequestKind.TEXT) Lfm3MediaRuntimePolicy.requirePrefix(spec,
                            initial.getString("thinking_policy"), initial.getBoolean("reasoning_prefix_open")) else false
                        val utf8 = Lfm3Utf8()
                        val text = Lfm3PublicText(prefixOpen)
                        filter = text
                        var wav: ByteArray? = null
                        var eventCount = 0
                        var textBytes = 0
                        while (!text.stopped) {
                            requireCurrent(turn)
                            val event = guard.nativeCall { nativeCall(turn) { Lfm3Native.nextEvent(engine.handle, generation) } } ?: break
                            requireCurrent(turn)
                            check(++eventCount <= 1024) { "Local media event limit exceeded." }
                            when (event[0]) {
                            Lfm3Native.EVENT_TEXT_UTF8 -> {
                                check(kind == RequestKind.TEXT && wav == null) { "Speech produced an unexpected text event." }
                                textBytes = Math.addExact(textBytes, event.size - 1)
                                check(textBytes <= MAX_TEXT_BYTES) { "Local media text limit exceeded." }
                                val delta = text.append(utf8.append(event.copyOfRange(1, event.size)))
                                if (delta.isNotEmpty()) { requireCurrent(turn); emit(Event.PartialText(delta)) }
                            }
                            Lfm3Native.EVENT_PCM16_WAV -> {
                                check(kind == RequestKind.SPEECH && wav == null && textBytes == 0) { "Unexpected or duplicate speech event." }
                                check(event.size <= Lfm3Pcm16Wav.MAX_BYTES + 1) { "Speech event exceeds its byte limit." }
                                wav = event.copyOfRange(1, event.size).also { Lfm3Pcm16Wav.inspect(it) }
                            }
                            else -> error("Unknown local media event.")
                            }
                        }
                        // Capture this generation's terminal counters before
                        // cancel/control handling can replace its finish reason.
                        val diagnostics = captureMetrics("native_stream_ended")
                        if (text.stopped) Lfm3Native.cancel(engine.handle, generation)
                        requireCurrent(turn)
                        utf8.finish()
                        val metrics = metrics(spec, diagnostics, text)
                        if (kind == RequestKind.TEXT) {
                            check(wav == null)
                            val answer = Lfm3CompletionPolicy.requirePublicAnswer(text.finish(), metrics.finishReason,
                                text.privateChannelOpen, text.stopped)
                            guard.finish()
                            requireCurrent(turn)
                            engine.ready = true
                            LocalAiPressureEvents.dismissOwner(memoryNoticeOwner)
                            emit(Event.CompletedText(answer, metrics))
                        } else {
                            val bytes = checkNotNull(wav) { "Local speech did not produce a playable WAV. Retry a shorter passage." }
                            val info = Lfm3Pcm16Wav.inspect(bytes)
                            guard.finish()
                            savedWav = saveWav(bytes)
                            requireCurrent(turn)
                            engine.ready = true
                            LocalAiPressureEvents.dismissOwner(memoryNoticeOwner)
                            emit(Event.SpeechReady(checkNotNull(savedWav), info, metrics.complete, metrics))
                            // FlowOn may buffer/drop this event on cancellation.
                            // Only the UI's synchronous claim transfers file
                            // ownership; emit returning is not that claim.
                        }
                    }
                } catch (error: Throwable) {
                    failure = error
                    // Optional diagnostics must not replace cancellation, OOM
                    // or another primary failure or prevent the abort signal.
                    runCatching {
                        val report = snapshot ?: captureMetrics("generation_failed")
                        report.put("managed_failure_type", error.javaClass.name)
                        if (error is Lfm3NoPublicAnswer) report.put("no_public_answer_reason", error.reason.name)
                        lastMetrics = report.toString()
                    }
                    engine.failed = true
                    runCatching { Lfm3Native.cancel(turn.handle, turn.generation) }
                    runCatching { LocalInferenceRuntime.requestReleaseOwned(recovery.engine, recovery.initialTicket) }
                    throw error
                } finally {
                    // Clear first, unconditionally: a diagnostics parse/allocation
                    // failure must never strand active and block later turns.
                    active.compareAndSet(turn, null)
                    ownedActive.compareAndSet(turn, null)
                    if (snapshot == null) runCatching { captureMetrics("generation_finally") }
                    // Only this request's new cache file may be removed. A
                    // cancelled/stale generation cannot leave a playable result.
                    if (failure != null) {
                        try {
                            // A collector may already have claimed an event
                            // before cancellation. Its UI owns that file now.
                            pendingSpeech.cleanupOwner(speechOwner) { path -> deleteSpeech(context, File(path)) }
                        }
                        catch (cleanup: Throwable) {
                            val original = failure
                            if (original != null) original.addSuppressed(cleanup) else throw cleanup
                        }
                    }
                }
            }
        } catch (error: Throwable) {
            // This also covers failures before ActiveTurn construction, such
            // as Java OOM after a cold engine has become pool-owned.
            runCatching { LocalInferenceRuntime.requestReleaseOwned(recovery.engine, recovery.initialTicket) }
            throw error
        }
    }

    /** Per-screen cancellation spans preparation, recovery and the retry gap. */
    fun cancelOwned() {
        LocalAiPressureEvents.dismissOwner(memoryNoticeOwner)
        ownedRequests.values.forEach { it.cancel(CancellationException("This local media request was cancelled")) }
        ownedActive.get()?.let { runCatching { Lfm3Native.cancel(it.handle, it.generation) } }
    }

    /** Background/disposal cleanup cannot cancel a newer screen or text turn,
     * including a later turn reusing the same native engine. */
    suspend fun unloadOwned() {
        val jobs = synchronized(ownershipLock) {
            check(!unloadInProgress) { "This local media session is already unloading" }
            unloadInProgress = true
            try { ownedRequests.values.toList() }
            catch (failure: Throwable) { unloadInProgress = false; throw failure }
        }
        try {
            check(jobs.none { it === currentCoroutineContext()[Job] }) { "A local media worker cannot unload itself" }
            cancelOwned()
            withContext(NonCancellable) {
                jobs.forEach { it.join() }
                // A cancelled cold open can publish its ticket while join waits.
                // No new request on this adapter can register during this phase.
                LocalInferenceRuntime.releaseOwned(null, ownedTicket)
                pendingSpeech.cleanupOwner(speechOwner) { path -> deleteSpeechInCache(cacheForCleanup(), File(path)) }
            }
        } finally {
            LocalAiPressureEvents.dismissOwner(memoryNoticeOwner)
            synchronized(ownershipLock) { unloadInProgress = false }
        }
    }

    private fun requireRuntime() = LocalInferenceRuntimeProfile.requirePackage(context.packageName)

    private fun requireExperimental(acknowledged: Boolean) {
        requireRuntime()
        check(acknowledged) { "LFM3 media is experimental and has not passed phone memory or quality tests. Acknowledge this before running locally." }
    }

    private fun requireSpec(id: String, capability: Lfm3Capability): Lfm3BundleSpec {
        requireRuntime()
        val spec = checkNotNull(Lfm3BundleRegistry.byId(id)) { "Unknown local bundle." }
        require(spec.id != Lfm3BundleRegistry.TEXT.id && capability in spec.capabilities) { "This bundle does not support the requested media input/output." }
        return spec
    }

    private fun requireMemory(spec: Lfm3BundleSpec, resident: Boolean, capability: Lfm3Capability?) {
        val memory = ActivityManager.MemoryInfo()
        checkNotNull(context.getSystemService(ActivityManager::class.java)).getMemoryInfo(memory)
        if (!Lfm3MediaMemoryPolicy.allows(spec, memory.totalMem, memory.availMem, memory.lowMemory, resident)) {
            val required = if (resident) Lfm3MediaMemoryPolicy.ONGOING_RESERVE_BYTES else Lfm3MediaMemoryPolicy.coldFreeBytes(spec)
            LocalAiPressureEvents.record(spec.label, memory.availMem, required,
                if (capability == Lfm3Capability.VISION_INPUT) "vision" else "audio", memoryNoticeOwner)
            throw LocalMemoryAdmission(spec.label, memory.availMem, required)
        }
        val power = context.getSystemService(PowerManager::class.java)
        check(checkNotNull(power).currentThermalStatus < PowerManager.THERMAL_STATUS_MODERATE) { "Let the phone cool before using local media." }
    }

    private class Engine(private val spec: Lfm3BundleSpec) : AutoCloseable {
        var handle = 0L
            private set
        var ready = false
        var failed = false
        var inputRate = 0
            private set
        fun initialize(model: String, projector: String) {
            check(handle == 0L)
            handle = Lfm3Native.openBundle(model, projector, spec.id,
                Lfm3MediaProfiles.contextTokens(spec), Lfm3MediaProfiles.threads(spec))
        }
        fun readIdentity() {
            val diagnostic = JSONObject(Lfm3Native.diagnostics(handle))
            check(diagnostic.optInt("media_api_version") == 1 && diagnostic.getString("runtime_commit") == spec.runtime.commit &&
                diagnostic.getString("bundle_id") == spec.id) { "The native media runtime/bundle does not match its registry." }
            inputRate = diagnostic.optInt("audio_input_sample_rate")
        }
        override fun close() {
            if (handle != 0L) { Lfm3Native.close(handle); handle = 0L }
        }
    }

    private suspend fun <T> nativeCall(turn: ActiveTurn, call: () -> T): T = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { runCatching { Lfm3Native.cancel(turn.handle, turn.generation) } }
        if (continuation.isActive) try { continuation.resume(call()) }
        catch (error: Throwable) { if (continuation.isActive) continuation.resumeWithException(error) }
    }

    private suspend fun requireCurrent(turn: ActiveTurn) {
        currentCoroutineContext().ensureActive()
        check(active.get() === turn) { "Stale local media result." }
    }

    private fun metrics(spec: Lfm3BundleSpec, diagnostic: JSONObject, text: Lfm3PublicText): Metrics {
        check(diagnostic.optBoolean("diagnostics_generation_matches", false)) { "Native media diagnostics belong to another generation." }
        check(diagnostic.getString("runtime_commit") == spec.runtime.commit && diagnostic.getString("bundle_id") == spec.id)
        return Metrics(spec.id, spec.runtime.commit, diagnostic.getInt("context_tokens"), diagnostic.getString("finish_reason"),
            diagnostic.getDouble("open_ms"), diagnostic.getDouble("prefill_ms"), diagnostic.getDouble("decode_ms"),
            text.privateChannelOpen, text.stopped)
    }

    private fun saveWav(bytes: ByteArray): File {
        Lfm3Pcm16Wav.inspect(bytes)
        val cache = context.cacheDir.canonicalFile
        val parent = File(cache, "lfm3-speech")
        check(!Files.isSymbolicLink(parent.toPath())) { "Speech cache must not be a link." }
        check(parent.mkdir() || parent.isDirectory)
        check(parent.canonicalFile.parentFile == cache)
        check(parent.usableSpace >= bytes.size.toLong() + 32L * MIB) { "Not enough app cache space for speech." }
        val id = UUID.randomUUID().toString()
        val stage = File(parent, ".tmp-$id")
        val output = File(parent, "$id.wav")
        var stageOwned = false
        var registered = false
        try {
            check(!output.exists()) { "Speech UUID target already exists." }
            pendingSpeech.created(output.absolutePath, speechOwner)
            registered = true
            check(stage.createNewFile()) { "Speech UUID staging file already exists." }
            stageOwned = true
            FileOutputStream(stage).use { it.write(bytes); it.fd.sync() }
            Files.move(stage.toPath(), output.toPath(), StandardCopyOption.ATOMIC_MOVE)
            return output
        } catch (error: Throwable) {
            // Never delete an existing UUID target merely because a collision
            // check or an uncertain move failed. Only this created staging file
            // is known to be owned before a successful promotion returns.
            if (stageOwned) try { Files.deleteIfExists(stage.toPath()) }
            catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
            // If promotion had an uncertain outcome, retain this exact new UUID
            // in pending cleanup rather than forgetting an existing output.
            if (registered && !output.exists()) pendingSpeech.abandon(output.absolutePath)
            throw error
        }
    }

    companion object {
        const val CONTEXT_TOKENS = 2048
        const val THREADS = 4
        const val TEXT_OUTPUT_TOKENS = 192
        const val SPEECH_OUTPUT_STEPS = 512
        private const val MAX_TEXT_BYTES = 24 * 1024
        private const val MIB = 1024L * 1024
        private val sequence = AtomicLong()
        private val requests = ConcurrentHashMap<Long, Job>()
        private class ActiveTurn(val job: Job, val handle: Long, val generation: Long)
        private val active = AtomicReference<ActiveTurn?>()
        private val pendingSpeech = Lfm3SpeechOwnership()
        @Volatile var lastMetrics: String? = null
            private set
        private fun nextId(): Long = sequence.incrementAndGet().also { check(it > 0L) { "Local media generation sequence exhausted." } }
        private fun messages(prompt: String): String = JSONArray()
            .put(JSONObject().put("role", "system").put("content", BasicChatPolicy.SYSTEM_INSTRUCTION))
            .put(JSONObject().put("role", "user").put("content", prompt)).toString()

        /** Signals without waiting on Main. Call unload() from a coroutine to
         * wait for full native release before another bundle is installed. */
        fun cancelActive() {
            requests.values.forEach { it.cancel(CancellationException("Local media request cancelled")) }
            active.get()?.let { runCatching { Lfm3Native.cancel(it.handle, it.generation) } }
        }

        suspend fun unload() {
            cancelActive()
            Lfm3QaChat.cancelActive()
            withContext(NonCancellable) {
                LocalInferenceRuntime.withReleasedBundleFiles {
                    // Hold the model lease so no new request can publish a WAV
                    // while cleanup takes ownership of the unclaimed results.
                    pendingSpeech.cleanup { path -> deleteSpeechInCache(cacheForCleanup(), File(path)) }
                }
            }
        }

        @Volatile private var speechCache: File? = null
        private fun cacheForCleanup(): File = checkNotNull(speechCache) { "Speech cache is unavailable" }

        /** Must be called synchronously by the collector before stale-result
         * checks. False means no ownership was transferred; do not play it. */
        fun claimSpeech(file: File, acceptOwnership: () -> Unit): Boolean =
            pendingSpeech.claim(file.absolutePath, acceptOwnership)

        /** Delete only an app-created speech result, never an arbitrary caller
         * path. The UI should discard it after playback or when dismissed. */
        fun deleteSpeech(context: Context, file: File) {
            val cache = (context.applicationContext ?: context).cacheDir.canonicalFile
            deleteSpeechInCache(cache, file)
        }

        private fun deleteSpeechInCache(cache: File, file: File) {
            val parent = File(cache, "lfm3-speech")
            require(!Files.isSymbolicLink(parent.toPath()) && parent.canonicalFile.parentFile == cache)
            require(file.parentFile?.canonicalFile == parent.canonicalFile && !Files.isSymbolicLink(file.toPath()) &&
                file.name.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.wav"))) {
                "Only app-created local speech may be deleted."
            }
            Files.deleteIfExists(file.toPath())
        }
    }
}
