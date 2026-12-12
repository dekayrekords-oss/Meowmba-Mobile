package com.example.meowmba.core.agent

import android.app.ActivityManager
import android.content.Context
import android.os.PowerManager
import com.example.meowmba.BuildConfig
import com.example.meowmba.core.agent.bundles.Lfm3BundleRegistry
import com.example.meowmba.core.agent.bundles.Lfm3BundleSources
import com.example.meowmba.core.agent.bundles.Lfm3BundleStore
import com.example.meowmba.core.agent.bundles.Lfm3BundleSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Job
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Packaged local implementation behind BasicChatProvider, preserving its public safety
 * routing. Loading/streaming has no HTTP source or cloud fallback. */
internal class Lfm3QaChat(context: Context, private val conversationScope: String,
    private val spec: Lfm3BundleSpec = Lfm3BundleRegistry.TEXT,
    private val voiceCall: Boolean = false,
    private val previewOnly: Boolean = false,
    private val prior: List<Pair<String, String>>? = null) {
    private val small = spec.id == Lfm3BundleRegistry.SMALL_TEXT.id
    private val direct = spec.id == Lfm3BundleRegistry.DIRECT_TEXT.id
    private val compact = spec.id == Lfm3BundleRegistry.QA_COMPACT_TEXT.id
    init {
        require(spec.id in setOf(Lfm3BundleRegistry.TEXT.id, Lfm3BundleRegistry.SMALL_TEXT.id))
        require(Lfm3BundleRegistry.byId(spec.id)?.fingerprint == spec.fingerprint)
        check(!compact || (BuildConfig.QA_COMPACT_LFM_CHAT && BuildConfig.APPLICATION_ID == QA_PACKAGE && BuildConfig.QA_LFM3_CHAT))
        check(!small || BuildConfig.LOCAL_SMALL_CHAT)
        check(!small || BuildConfig.LOCAL_SMALL_CHAT_COLD_FREE_BYTES > 900L * 1024 * 1024) {
            "Small local chat requires a conservative cold-memory budget"
        }
        check(!small || BuildConfig.LOCAL_SMALL_CHAT_VALIDATED || LocalInferenceRuntimeProfile.diagnosticsProfile) {
            "The small production model has not passed its quality and Android admission gates"
        }
    }
    private val memoryNoticeOwner = Any()
    private val context = context.applicationContext ?: context
    private val store get() = store(context)

    private class RecoveryRequest(val observation: LocalChatTurnObserver.Request? = null) {
        var engine: Engine? = null
        var initialTicket: Any? = null
        var voiceTicket: Any? = null
        var history: List<Pair<String, String>>? = null
        var canReplay = false
        var coldAdmission: JSONObject? = null
    }

    /**
     * Overlap verified loading with the caller's first words. Never perform installation,
     * record history, run a fake turn, or evict a different model for speculative work.
     * A prepared handle still has to pass the normal generation and memory guards.
     */
    suspend fun prepareForCall() = kotlinx.coroutines.withContext(LocalInferenceRuntime.dispatcher) {
        if (!voiceCall || !direct || LocalInferenceRuntime.isLoaded || LocalInferenceRuntime.isGenerating ||
            !store.modelFileFor(spec).isFile) return@withContext
        val started = android.os.SystemClock.elapsedRealtime()
        LocalInferenceRuntimeProfile.requirePackage(context.packageName)
        if (!com.example.meowmba.core.prepared.OfflineQwen4Model.modelLock.tryLock()) return@withContext
        try {
            if (com.example.meowmba.core.prepared.Qwen4Conversation.resident()) return@withContext
            requireMemory(resident = false)
            LocalInferenceRuntime.models.withModelSuspending(
                key = runtimeKeyFor(spec),
                create = {
                    val bundle = store.verified(spec) ?: throw IllegalStateException("Local bundle needs installation")
                    currentCoroutineContext().ensureActive()
                    requireMemory(resident = false)
                    Engine(spec).apply {
                        initialize(bundle.modelFile.path, textProfile().threads)
                        preparedForCall = true
                    }
                },
                onlyIfEmpty = true,
            ) {
                System.err.println("MeowCall preparedMs=${android.os.SystemClock.elapsedRealtime() - started}")
            }
        } finally { com.example.meowmba.core.prepared.OfflineQwen4Model.modelLock.unlock() }
    }

    fun stream(prompt: String): Flow<ModelResponse> = flow {
        currentCoroutineContext().ensureActive()
        LocalAiPressureEvents.dismissCapability("text")
        val request = generations.incrementAndGet()
        val observation = runCatching {
            currentCoroutineContext()[LocalChatTurnObserver]?.takeIf {
                LocalInferenceRuntimeProfile.diagnosticsProfile && context.packageName == QA_PACKAGE
            }?.openRequest(request)
        }.getOrNull()
        val recovery = RecoveryRequest(observation)
        try {
        requests[request] = checkNotNull(currentCoroutineContext()[Job])
        if (previewOnly) {
            // Drafts may use only a warm local engine and never retry by evicting
            // other resources. A rejected draft must leave chat history untouched.
            check(voiceCall && direct && independentQuestion(prompt))
            emitAll(attempt(prompt, recovery))
            return@flow
        }
        emitAll(LocalMemoryRecovery.stream(
            primary = { attempt(prompt, recovery) },
            isPublishedOutput = { response -> when (response) {
                is ModelResponse.Partial -> response.text.isNotEmpty()
                is ModelResponse.Progress -> false
                else -> true
            } },
            notice = { ModelResponse.Progress(it.message) },
            release = { LocalInferenceRuntime.releaseForMemoryRecovery(recovery.engine, recovery.initialTicket, recovery.voiceTicket) },
            admission = { requireMemory(resident = false, recovery = recovery) },
            canReplay = { recovery.canReplay },
        )) } catch (error: Throwable) {
            runCatching { observation?.fail(error.javaClass.name, error is CancellationException) }
            throw error
        } finally {
            requests.remove(request)
            runCatching { observation?.close() }
        }
    }

    private fun attempt(prompt: String, recovery: RecoveryRequest): Flow<ModelResponse> = flow {
        recovery.engine = null
        recovery.initialTicket = LocalInferenceRuntime.models.releaseTicket()
        recovery.voiceTicket = com.example.meowmba.core.audio.LocalVoiceRuntime.memoryTicket()
        recovery.canReplay = recovery.history != null
        runCatching { recovery.observation?.beginAttempt() }
        lastMetrics = null // A cold refusal must not inherit an earlier turn.
        LocalInferenceRuntimeProfile.requirePackage(context.packageName)
        if (prompt.isBlank()) {
            emit(ModelResponse.Error("Enter a message for local chat.")); return@flow
        }
        // Refuse explicitly rather than quietly dropping part of the question.
        if (prompt.length > BasicChatPolicy.INPUT_CHARS || prompt.toByteArray(Charsets.UTF_8).size > inputUtf8BytesFor(spec)) {
            emit(ModelResponse.Error("This local chat has a short context. Shorten the message and retry.")); return@flow
        }
        val key = runtimeKeyFor(spec)
        LocalInferenceRuntime.models.withModelSuspending(
            key = key,
            canReuse = { engine: Engine -> (engine.ready || (voiceCall && engine.preparedForCall)) && !engine.failed },
            create = {
                if (previewOnly) throw IllegalStateException("Voice draft requires a loaded engine")
                recovery.initialTicket = LocalInferenceRuntime.models.releaseTicket()
                recovery.canReplay = true // No ready cached context survived cold creation.
                requireMemory(resident = false, recovery = recovery)
                val preparingAt = android.os.SystemClock.elapsedRealtime()
                // The pool has already closed the previous runtime and holds
                // its lease across all validation, extraction and native open.
                // install() verifies the existing copy under its own lock before
                // opening assets. Avoid a second full scan on repair.
                val bundle = coroutineScope {
                    // The asset copy alone can exceed the reply deadline. Only
                    // signal actual bytes written and emit from the collector
                    // context, never the store's IO callback.
                    val updates = Channel<Int>(Channel.CONFLATED)
                    val install = async {
                        try {
                            var lastStep = 0
                            val source = Lfm3BundleSources.bundledAssets(context, spec, assetDirectory(spec))
                            store.install(spec, source) { copy ->
                                val step = (copy.completedBytes * 20 / copy.totalBytes.coerceAtLeast(1L)).toInt()
                                if (step > lastStep) {
                                    lastStep = step
                                    updates.trySend(step * 5)
                                }
                            }
                        } finally {
                            updates.close()
                        }
                    }
                    for (percent in updates) {
                        emit(ModelResponse.Progress(if (percent == 100) "Verifying local model…"
                            else "Preparing local model… $percent%"))
                    }
                    install.await()
                }
                currentCoroutineContext().ensureActive()
                // First install can take most of the no-progress deadline. A
                // verified bundle and an opened engine are real milestones,
                // not periodic heartbeats that could hide a hung native call.
                emit(ModelResponse.Progress("Local model verified. Loading it now…"))
                requireMemory(resident = false, recovery = recovery)
                Engine(spec).apply {
                    recovery.engine = this
                    preparationMs = android.os.SystemClock.elapsedRealtime() - preparingAt
                    initialize(bundle.modelFile.path, textProfile().threads)
                }
            },
        ) { engine ->
            recovery.engine = engine
            if (!engine.ready) emit(ModelResponse.Progress("Local model loaded. Reading your message…"))
            recovery.initialTicket = LocalInferenceRuntime.models.releaseTicket()
            if (recovery.history == null && engine.ready) recovery.canReplay = false
            val retainedTurn = if (previewOnly) null else retainedHistory.begin(spec.fingerprint, conversationScope, historyUtf8BytesFor(spec))
            val currentHistory = retainedTurn?.messages.orEmpty()
            val retained = recovery.history ?: currentHistory.also { recovery.history = it }
            // Include just the previous exchange in the call prompt. Keep the full chat window for
            // later typing and for a possible low-memory retry.
            val history = if (prior != null) {
                val limit = historyUtf8BytesFor(spec)
                ChatContinuity.messages(prior, if (voiceCall) minOf(512, limit) else limit)
            } else if (voiceCall && independentQuestion(prompt)) emptyList<Pair<String, String>>()
            else if (voiceCall) retained.takeLast(2).takeIf { pair ->
                pair.sumOf { it.second.toByteArray(Charsets.UTF_8).size } <= 512
            }.orEmpty() else retained
            // Count the exact bounded messages supplied to this request while
            // holding the model lease. Other providers can begin between turns;
            // earlier output lengths are not evidence of retained input context.
            val historyInputMessageCount = history.size
            val historyInputUtf8Bytes = history.sumOf { it.second.toByteArray(Charsets.UTF_8).size }
            recovery.canReplay = true
            // This engine's weights are now allocated. Do not demand the cold
            // budget twice. An earlier initialized-only lease is rejected by
            // canReuse and closed before the next cold admission above.
            requireMemory(resident = true)
            // Capture the response's bound once before begin. Cooling later
            // must not increase its output budget; a warm transition is paced.
            val outputTokens = textProfile().outputTokens.let { if (voiceCall) minOf(it, 96) else it }
            if (voiceCall) System.err.println("MeowCall prepared=${engine.preparedForCall} warm=${engine.ready} prepareMs=${engine.preparationMs} historyBytes=$historyInputUtf8Bytes")
            val generation = generations.incrementAndGet()
            // A failed turn must not inherit a previous turn's successful metrics.
            lastMetrics = null
            val messages = JSONArray().put(message("system",
                if (voiceCall) BasicChatPolicy.CALL_INSTRUCTION else BasicChatPolicy.SYSTEM_INSTRUCTION))
            // Reclaiming the native engine must not silently change the same
            // retry's bounded prompt. Restore only its already-held ephemeral
            // context; no database or another conversation is read.
            if (retainedTurn != null && currentHistory.isEmpty() && retained.isNotEmpty()) {
                check(retainedHistory.restoreIfEmpty(retainedTurn, retained)) { "Stale local conversation recovery" }
            }
            history.forEach { (role, text) -> messages.put(message(role, text)) }
            messages.put(message("user", prompt))
            val active = ActiveTurn(checkNotNull(currentCoroutineContext()[Job]), engine.handle, generation)
            activeTurn.set(active)
            var filter: Lfm3PublicText? = null
            var generationSnapshot: JSONObject? = null
            fun captureMetrics(phase: String): JSONObject {
                val native = runCatching { JSONObject(Lfm3Native.diagnostics(engine.handle)) }.getOrNull()
                val matches = native?.optLong("generation_id", -1L) == generation
                // If begin did not publish this generation, omit all native
                // counters/finish reasons rather than relabel old metrics.
                val report = (if (matches) checkNotNull(native) else JSONObject())
                    .put("managed_generation_id", generation)
                    .put("managed_bundle_id", spec.id)
                    .put("cold_admission_sample", recovery.coldAdmission ?: JSONObject.NULL)
                    .put("diagnostics_generation_matches", matches)
                    .put("metrics_phase", phase)
                    .put("private_channel_open", filter?.privateChannelOpen ?: JSONObject.NULL)
                    .put("filter_private_open", filter?.privateChannelOpen ?: JSONObject.NULL)
                    .put("filter_stopped", filter?.stopped ?: JSONObject.NULL)
                    .put("public_text_chars", filter?.text?.length ?: 0)
                    .put("public_utf8_bytes", filter?.text?.toByteArray(Charsets.UTF_8)?.size ?: 0)
                    .put("requested_output_tokens", outputTokens)
                    .put("history_input_message_count", historyInputMessageCount)
                    .put("history_input_utf8_bytes", historyInputUtf8Bytes)
                    .put("history_limit_utf8_bytes", historyUtf8BytesFor(spec))
                    .put("bundle_preparation_ms", engine.preparationMs)
                generationSnapshot = report
                lastMetrics = report.toString()
                return report
            }
            try {
                Lfm3GenerationGuard(
                    readSafety = { requireMemory(resident = true) },
                    cancelNative = { Lfm3Native.cancel(engine.handle, generation) },
                ).protect { guard ->
                    guard.nativeCall {
                        nativeCall(engine, generation) { Lfm3Native.begin(engine.handle, messages.toString(), outputTokens, generation) }
                    }
                    guard.ensureSafe()
                    val diagnostic = JSONObject(Lfm3Native.diagnostics(engine.handle))
                    val expectsPrivatePrefix = !small && !direct
                    check(diagnostic.optBoolean("reasoning_prefix_open", !expectsPrivatePrefix) == expectsPrivatePrefix) {
                        "The local model did not use its verified thinking policy"
                    }
                    // Direct LFM can close a missing opening tag after a complete-looking
                    // sentence, including on typed follow-ups. Validate the public portion
                    // before sending any part of that generation to chat, speech or storage.
                    val publicText = Lfm3PublicText(reasoningPrefixOpen = expectsPrivatePrefix, bufferDirectCall = direct)
                    filter = publicText
                    val utf8 = Lfm3Utf8()
                    while (!publicText.stopped) {
                        currentCoroutineContext().ensureActive()
                        val pacing = Lfm3TextThermalPolicy.decodeDelayMillis(thermalStatus())
                            ?: throw BasicChatUnavailable(BasicChatUnavailable.Reason.TEMPERATURE,
                                "Local text is paused at severe or unknown thermal status. Let the phone cool.")
                        if (pacing > 0) delay(pacing)
                        currentCoroutineContext().ensureActive()
                        guard.ensureSafe()
                        val piece = guard.nativeCall {
                            nativeCall(engine, generation) { Lfm3Native.next(engine.handle, generation) }
                        }
                        guard.ensureSafe()
                        if (piece == null) break
                        val delta = publicText.append(utf8.append(piece))
                        if (delta.isNotEmpty()) emit(ModelResponse.Partial(delta))
                    }
                    // Preserve the true native finish before validation or
                    // cancellation can replace it with a generic cancel state.
                    val metrics = captureMetrics("native_stream_ended")
                    if (publicText.stopped) Lfm3Native.cancel(engine.handle, generation)
                    utf8.finish()
                    val answer = Lfm3CompletionPolicy.requirePublicAnswer(
                        text = publicText.finish(),
                        finishReason = metrics.optString("finish_reason", "unknown"),
                        privateChannelOpen = publicText.privateChannelOpen,
                        filterStopped = publicText.stopped,
                    )
                    // No monitor survives into final delivery/history or the next
                    // lease. Native cancellation has already acknowledged above.
                    guard.finish()
                    currentCoroutineContext().ensureActive()
                    engine.ready = true
                    readyResident.set(engine)
                    if (retainedTurn != null) check(retainedHistory.complete(retainedTurn, prompt, answer)) { "Stale local conversation completion" }
                    LocalAiPressureEvents.dismissOwner(memoryNoticeOwner)
                    recovery.observation?.let { observation -> runCatching {
                        // This local terminal snapshot survives another request's
                        // global reset during guard.finish(). Still under our lease.
                        observation.complete(generation, metrics.toString(),
                            LocalInferenceRuntime.models.releaseTicket(engine))
                    } }
                    if (direct) emit(ModelResponse.Partial(answer))
                    emit(ModelResponse.Complete(answer))
                }
            } catch (error: Throwable) {
                // This is still under the native lease, before error cancel or
                // close. Keep an already captured terminal finish unchanged.
                engine.failed = true
                readyResident.compareAndSet(engine, null)
                runCatching {
                    val metrics = generationSnapshot ?: captureMetrics("generation_failed")
                    metrics.put("managed_failure_type", error.javaClass.name)
                    if (error is Lfm3NoPublicAnswer) metrics.put("no_public_answer_reason", error.reason.name)
                    val terminalJson = metrics.toString()
                    lastMetrics = terminalJson
                    recovery.observation?.recordNativeFailure(generation, terminalJson,
                        LocalInferenceRuntime.models.releaseTicket(engine))
                }
                runCatching { Lfm3Native.cancel(engine.handle, generation) }
                runCatching { LocalInferenceRuntime.requestReleaseOwned(engine, recovery.initialTicket) }
                throw error
            } finally {
                activeTurn.compareAndSet(active, null)
                if (generationSnapshot == null) runCatching { captureMetrics("generation_finally") }
            }
        }
    }.flowOn(LocalInferenceRuntime.dispatcher).catch { error ->
        when (error) {
            // Preserve the typed allocation failure for acknowledged recovery.
            // It can occur during preparation/open as well as generation.
            is OutOfMemoryError -> throw error
            is LinkageError -> emit(ModelResponse.Error("The local LFM3 runtime could not load. Check this app installation."))
            else -> {
                runCatching { LocalInferenceRuntime.requestReleaseOwned(recovery.engine, recovery.initialTicket) }
                throw error
            }
        }
    }

    private fun requireMemory(resident: Boolean, recovery: RecoveryRequest? = null) {
        val memory = ActivityManager.MemoryInfo()
        checkNotNull(context.getSystemService(ActivityManager::class.java)).getMemoryInfo(memory)
        val required = if (resident) BasicChatPolicy.RESIDENT_FREE_BYTES else if (small) BuildConfig.LOCAL_SMALL_CHAT_COLD_FREE_BYTES else LocalInferenceRuntimeProfile.coldFreeBytes
        if (!resident) recovery?.coldAdmission = JSONObject()
            .put("sample_elapsed_ms", android.os.SystemClock.elapsedRealtime())
            .put("total_bytes", memory.totalMem).put("available_bytes", memory.availMem)
            .put("threshold_bytes", memory.threshold).put("low_memory", memory.lowMemory)
            .put("required_bytes", required).put("bundle_id", spec.id)
            .put("sample_context", "fresh actual cold check; model creation checks hold native lease")
        if (memory.lowMemory || memory.totalMem < 3L * 1024 * 1024 * 1024 || memory.availMem <= memory.threshold || memory.availMem < required) {
            LocalAiPressureEvents.record(spec.label, memory.availMem, required, "text", memoryNoticeOwner)
            throw BasicChatUnavailable(BasicChatUnavailable.Reason.MEMORY,
                "${spec.label} needs more available RAM. Android reports ${memory.availMem / MIB} MiB; ${required / MIB} MiB is required. Unload the current AI or retry later.")
        }
        // Query Android directly: a cached global governor may not yet be
        // initialized for a standalone Basic provider, service or QA process.
        if (Lfm3TextThermalPolicy.shouldPause(thermalStatus())) {
            throw BasicChatUnavailable(BasicChatUnavailable.Reason.TEMPERATURE, "Let the phone cool before using local chat.")
        }
    }

    private fun thermalStatus(): Int =
        checkNotNull(context.getSystemService(PowerManager::class.java)).currentThermalStatus

    private fun textProfile(): Lfm3TextThermalPolicy.Profile =
        textProfileFor(spec, thermalStatus())
            ?: throw BasicChatUnavailable(BasicChatUnavailable.Reason.TEMPERATURE,
                "Local text is paused at severe or unknown thermal status. Let the phone cool.")

    private class Engine(val spec: Lfm3BundleSpec) : AutoCloseable {
        var preparedForCall = false
        var ready = false
        var failed = false
        var preparationMs = 0L
        var handle = 0L
            private set
        fun initialize(path: String, threads: Int) {
            check(handle == 0L)
            // All wrapper fields exist before JNI publishes an owned handle.
            handle = when (spec.id) {
                Lfm3BundleRegistry.SMALL_TEXT.id, Lfm3BundleRegistry.QA_COMPACT_TEXT.id ->
                    Lfm3Native.openTextProfile(path, spec.id, contextTokensFor(spec), minOf(2, threads))
                Lfm3BundleRegistry.DIRECT_TEXT.id ->
                    Lfm3Native.openTextProfile(path, spec.id, contextTokensFor(spec), threads)
                else -> Lfm3Native.open(path, contextTokensFor(spec), threads)
            }
        }
        override fun close() {
            ready = false
            readyResident.compareAndSet(this, null)
            if (handle != 0L) { Lfm3Native.close(handle); handle = 0L }
        }
    }

    /** Cancellation signals abort from the cancelling thread while synchronous
     * JNI runs on meow-llm. The caller cannot return the pool lease until that
     * blocking call has returned and acknowledged cancellation. */
    private suspend fun <T> nativeCall(engine: Engine, generation: Long, call: () -> T): T =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { runCatching { Lfm3Native.cancel(engine.handle, generation) } }
            if (continuation.isActive) try { continuation.resume(call()) }
            catch (error: Throwable) { if (continuation.isActive) continuation.resumeWithException(error) }
        }

    companion object {
        // Short, self-contained factual questions do not need an unrelated prior
        // answer re-tokenized. Keep context for every conversational reference.
        private val factualStart = Regex("""(?i)^(?:why (?:is|are|does|do)|what (?:is|are|causes)|how (?:do|does)|where (?:is|are)|who (?:is|was))\s+""")
        private val reference = Regex("""(?i)\b(?:it|its|this|that|these|those|there|they|them|their|he|him|his|she|her|we|you|your|our|me|my|i|other|same|previous|first|second|last|earlier|again|also|instead|one|ones|such|then|more|else|above)\b""")
        internal fun independentQuestion(prompt: String): Boolean {
            val q = prompt.trim().replace(Regex("""\s+"""), " ")
            if (!factualStart.containsMatchIn(q) || q.length > 140) return false
            val rest = q.replaceFirst(factualStart, "")
            // Weather questions use an impersonal "it". Do not generalize that
            // exception to follow-ups like "why does it do that?"
            if (rest.matches(Regex("""(?i)it (?:rain|snow|hail|thunder|freeze|drizzle|get dark)[?.! ,]*"""))) return true
            return !reference.containsMatchIn(rest) && rest.trimEnd('?', '.', '!').length >= 3
        }

        const val QA_PACKAGE = "com.example.meowmba.test229fix"
        val CONTEXT_TOKENS = contextTokensFor(Lfm3BundleRegistry.TEXT)
        val OUTPUT_TOKENS = if (BuildConfig.QA_COMPACT_LFM_CHAT) 128 else Lfm3ReviewerMemoryProfile.configured.outputTokens
        val THREADS = if (BuildConfig.QA_COMPACT_LFM_CHAT) 2 else Lfm3ReviewerMemoryProfile.configured.maxCpuThreads
        private const val MIB = 1024L * 1024
        private val generations = AtomicLong()
        @Volatile var lastMetrics: String? = null
            private set
        private val requests = ConcurrentHashMap<Long, Job>()
        private class ActiveTurn(val job: Job, val handle: Long, val generation: Long)
        private val activeTurn = AtomicReference<ActiveTurn?>()
        private val readyResident = AtomicReference<Engine?>()
        // Weight/context destruction frees native memory, not this tiny bounded
        // managed history. Reload reconstructs the exact local conversation.
        private val retainedHistory = Lfm3RetainedHistory()
        // Only the foreground owner may commit a matching, finalized preview.
        fun acceptCallDraft(scope: String, prompt: String, answer: String) {
            val spec = Lfm3BundleRegistry.TEXT
            synchronized(retainedHistory) {
                val turn = retainedHistory.begin(spec.fingerprint, scope, historyUtf8BytesFor(spec))
                check(retainedHistory.complete(turn, prompt, answer))
            }
        }
        fun readyBundleId(): String? = readyResident.get()?.takeIf {
            it.ready && !it.failed && it.handle != 0L && LocalInferenceRuntime.models.isLoaded(runtimeKeyFor(it.spec))
        }?.spec?.id
        fun cancelActive() {
            requests.values.forEach { it.cancel(CancellationException("Local model unload requested")) }
            val active = activeTurn.get() ?: return
            active.job.cancel(CancellationException("Local model unload requested"))
            runCatching { Lfm3Native.cancel(active.handle, active.generation) }
        }
        // Keep a cooler-created CPU2 engine instead of reopening it merely to
        // raise threads. Existing CPU4 engines at MODERATE use a shorter turn
        // and paced decode; never mutate a live engine from the monitor.
        val runtimeKey get() = runtimeKeyFor(Lfm3BundleRegistry.TEXT)
        fun runtimeKeyFor(spec: Lfm3BundleSpec) = "llama:${spec.fingerprint}:ctx${contextTokensFor(spec)}:" + when (spec.id) {
            Lfm3BundleRegistry.QA_COMPACT_TEXT.id -> "qad-compact-cpu2-128-batch32-v1"
            Lfm3BundleRegistry.SMALL_TEXT.id -> "small-cpu2-128-v1"
            Lfm3BundleRegistry.PRODUCTION_TEXT.id -> Lfm3ReviewerMemoryProfile.configured.runtimeKey
            else -> "adaptive-cpu-v1"
        }
        internal fun contextTokensFor(spec: Lfm3BundleSpec) = when (spec.id) {
            Lfm3BundleRegistry.QA_COMPACT_TEXT.id -> 1024
            Lfm3BundleRegistry.PRODUCTION_TEXT.id -> Lfm3ReviewerMemoryProfile.configured.contextTokens
            else -> 2048
        }
        internal fun inputUtf8BytesFor(spec: Lfm3BundleSpec) = when (spec.id) {
            Lfm3BundleRegistry.QA_COMPACT_TEXT.id -> 512
            Lfm3BundleRegistry.SMALL_TEXT.id -> 1024
            Lfm3BundleRegistry.PRODUCTION_TEXT.id -> Lfm3ReviewerMemoryProfile.configured.inputUtf8Bytes
            else -> 1400
        }
        internal fun historyUtf8BytesFor(spec: Lfm3BundleSpec) = when (spec.id) {
            Lfm3BundleRegistry.QA_COMPACT_TEXT.id, Lfm3BundleRegistry.SMALL_TEXT.id -> 512
            Lfm3BundleRegistry.PRODUCTION_TEXT.id -> Lfm3ReviewerMemoryProfile.configured.historyUtf8Bytes
            else -> 1800
        }
        internal fun textProfileFor(spec: Lfm3BundleSpec, status: Int): Lfm3TextThermalPolicy.Profile? =
            Lfm3TextThermalPolicy.coldProfile(status)?.let {
                when (spec.id) {
                    Lfm3BundleRegistry.QA_COMPACT_TEXT.id, Lfm3BundleRegistry.SMALL_TEXT.id ->
                        Lfm3TextThermalPolicy.Profile(threads = minOf(2, it.threads), outputTokens = minOf(128, it.outputTokens))
                    Lfm3BundleRegistry.PRODUCTION_TEXT.id -> Lfm3ReviewerMemoryProfile.configured.cap(it)
                    else -> it
                }
            }
        fun assetDirectory(spec: Lfm3BundleSpec) = if (spec.id == Lfm3BundleRegistry.SMALL_TEXT.id) "lfm3/small-text" else "lfm3/text"
        // Reproducible model weights must not inflate user/Android backups.
        fun store(context: Context) = Lfm3BundleStore(File((context.applicationContext ?: context).noBackupFilesDir, "lfm3_bundles"))
        fun modelFile(context: Context) = store(context).modelFileFor(Lfm3BundleRegistry.TEXT)
        fun packaged(context: Context) = Lfm3BundleSources.hasBundledAssets(context, Lfm3BundleRegistry.TEXT, "lfm3/text")
        fun smallPackaged(context: Context) = BuildConfig.LOCAL_SMALL_CHAT &&
            Lfm3BundleSources.hasBundledAssets(context, Lfm3BundleRegistry.SMALL_TEXT, "lfm3/small-text")
        private fun message(role: String, content: String) = JSONObject().put("role", role).put("content", content)
    }
}
