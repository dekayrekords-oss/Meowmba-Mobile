package com.example.meowmba.core.agent

import android.content.Context
import com.example.meowmba.core.prepared.Qwen4Chat
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.catch

/** Real publisher model; streaming chat only. Agent/worker one-shot planning is refused. */
class BasicChatProvider(private val context: Context) : ModelProvider {
    private val localSession = java.util.UUID.randomUUID().toString()
    internal suspend fun qwenCallAvailable(): Boolean = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        com.example.meowmba.core.prepared.Qwen4Chat.route(context, "Use Qwen 4", true) != null &&
            com.example.meowmba.core.prepared.Qwen4Session.supported(context)
    }

    internal suspend fun previewCall(phrase: String, chat: Long): String? {
        if (!com.example.meowmba.BuildConfig.QA_QWEN4_LFM3_CHAT || !LocalInferenceRuntime.isLoaded ||
            LocalInferenceRuntime.isGenerating || !VoiceCallReplies.canPrepare(VoiceCallReplies.canonical(phrase))) return null
        val status = context.getSystemService(android.os.PowerManager::class.java)?.currentThermalStatus ?: return null
        if (status !in 0..1) return null
        val started = android.os.SystemClock.elapsedRealtime()
        var draft: String? = null
        Lfm3QaChat(context, "$localSession:$chat", voiceCall = true, previewOnly = true)
            .stream(phrase).collect { if (it is ModelResponse.Complete) draft = it.text }
        System.err.println("MeowParallel previewMs=${android.os.SystemClock.elapsedRealtime()-started}")
        return draft
    }

    internal fun quickCall(text: String, chat: Long, preview: kotlinx.coroutines.Deferred<String?>?,
                           prior: List<Pair<String, String>>? = null) = flow<ModelResponse> {
        val prompt = Qwen4Chat.question(text, true)
        // Do not let a stalled speculation consume the entire call deadline.
        val answer = try {
            if (!prior.isNullOrEmpty()) { preview?.cancel(); null }
            else if (preview == null) null else try {
                kotlinx.coroutines.withTimeoutOrNull(2_500L) { preview.await() }
            } finally { if (preview.isActive) preview.cancel() }
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            null
        }
        if (!answer.isNullOrBlank() && !ChatModelSuitability.isClassifierReply(answer)) {
            currentCoroutineContext().ensureActive()
            Lfm3QaChat.acceptCallDraft("$localSession:$chat", prompt, answer)
            System.err.println("MeowParallel previewAccepted=true")
            emit(ModelResponse.Partial(answer))
            emit(ModelResponse.Complete(answer))
        } else {
            emitAll(streaming(prompt, "$localSession:$chat", userMessage = false, voiceCall = true, prior = prior))
        }
    }

    // Start from a checked quick answer. No typed or coding route may use this
    // bounded detail job. The caller cancels it on a new turn or at hang-up.
    internal suspend fun callDetail(text: String, callKey: String, prior: List<Pair<String, String>>? = null): String? = withContext(Dispatchers.IO) {
        if (!qwenCallAvailable()) return@withContext null
        val query = Qwen4Chat.question(text, true)
        if (query.isBlank() || query.length > 600) return@withContext null
        val manager = context.getSystemService(android.app.ActivityManager::class.java) ?: return@withContext null
        val power = context.getSystemService(android.os.PowerManager::class.java) ?: return@withContext null
        val info = android.app.ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        // On Fold, repeated cold Qwen mappings at MODERATE doubled the
        // next spoken turn. Keep the foreground model's thermal budget.
        if (power.currentThermalStatus !in 0..1 || info.lowMemory || info.availMem < info.threshold + 512L * 1024 * 1024)
            return@withContext null
        // The small engine is idle during playback. Reclaim its mapped pages on
        // smaller budgets, but do not unload it on every interruption.
        if (info.availMem < 1900L * 1024 * 1024 && !LocalInferenceRuntime.isGenerating)
            LocalInferenceRuntime.releaseIdle()
        currentCoroutineContext().ensureActive()
        val started = android.os.SystemClock.elapsedRealtime()
        System.err.println("MeowParallel qwenStarted=true")
        var detail: String? = null
        Qwen4Chat.stream(context, "$localSession:voice:$callKey", query, Qwen4Chat.Depth.HARD,
            voiceCall = true, backgroundDetail = true, prior = prior).collect {
            if (it is ModelResponse.Complete) detail = it.text
        }
        System.err.println("MeowParallel qwenDoneMs=${android.os.SystemClock.elapsedRealtime()-started}")
        detail?.let { VoiceCallReplies.completeDetail(it) }
    }

    internal suspend fun prepareForCall() {
        if (BasicChatPolicy.LOCAL_LFM_CHAT && com.example.meowmba.BuildConfig.QA_QWEN4_LFM3_CHAT)
            Lfm3QaChat(context, localSession, voiceCall = true).prepareForCall()
    }
    override val name = BasicChatPolicy.LABEL
    override suspend fun generate(prompt: String): ModelResponse =
        ModelResponse.Error("Basic offline chat cannot plan tools or advanced workflows. Choose a stronger configured AI.")
    override fun generateStreaming(prompt: String): Flow<ModelResponse> = streaming(prompt, localSession)
    fun generateStreamingForConversation(prompt: String, conversationId: Long, voiceCall: Boolean = false,
                                         preferQwen: Boolean = false,
                                         prior: List<Pair<String, String>>? = null): Flow<ModelResponse> =
        streaming(prompt, "$localSession:$conversationId", userMessage = true, voiceCall = voiceCall,
            preferQwen = voiceCall && preferQwen, prior = prior)
    private fun streaming(prompt: String, conversationScope: String, userMessage: Boolean = false,
                          voiceCall: Boolean = false, preferQwen: Boolean = false,
                          prior: List<Pair<String, String>>? = null): Flow<ModelResponse> = BasicChatRecovery.stream(
        onUnavailable = { if (!BasicChatPolicy.LOCAL_LFM_CHAT) LocalInferenceRuntime.requestRelease() }) {
        flow {
            // A hard question or long research goes to Qwen 4 when the user has installed it. Everything else,
            // and any message Qwen 4 cannot take right now, is answered by the included model below.
            val depth = if (userMessage) com.example.meowmba.core.prepared.Qwen4Chat.route(context, if (preferQwen) "Use Qwen 4. $prompt" else prompt, voiceCall) else null
            val cool = depth != null && !Lfm3TextThermalPolicy.shouldPause(
                checkNotNull(context.getSystemService(android.os.PowerManager::class.java)).currentThermalStatus)
            if (depth != null && cool) {
                var answered = false
                try {
                    // The small model's idle memory is the headroom Qwen 4 needs. An active generation is never closed.
                    if (!LocalInferenceRuntime.isGenerating) runCatching { LocalInferenceRuntime.releaseIdle() }
                        .onFailure { if (it is CancellationException) throw it }
                    com.example.meowmba.core.prepared.Qwen4Chat.stream(context, conversationScope, prompt, depth, voiceCall, prior = prior).collect {
                        if (it is ModelResponse.Partial || it is ModelResponse.Complete) answered = true
                        emit(it)
                    }
                    return@flow
                } catch (unavailable: com.example.meowmba.core.prepared.Qwen4Chat.Unavailable) {
                    if (answered) throw unavailable
                    emit(ModelResponse.Progress("Qwen 4 is busy or could not start, so the included model is answering."))
                }
            }
            if (BasicChatPolicy.LOCAL_LFM_CHAT) {
                // Typed chat switches providers. Hybrid calls keep a bounded session while
                // memory permits, with cancellation and fresh admission on every turn.
                if (!voiceCall) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.example.meowmba.core.prepared.Qwen4Conversation.releaseIdle()
                }
                // Claim this explicit local attempt before any protective refusal.
                // Routing combinators must not interpret it as cloud retry permission.
                emit(ModelResponse.Progress("Checking included local chat. No cloud fallback is requested."))
                val thermal = checkNotNull(context.getSystemService(android.os.PowerManager::class.java)).currentThermalStatus
                if (Lfm3TextThermalPolicy.shouldPause(thermal)) {
                    // A pause must not retain our idle model while the phone
                    // cools. Queue the exact old lease; active/newer work stays owned.
                    if (!LocalInferenceRuntime.isGenerating) {
                        LocalInferenceRuntime.models.releaseTicket()?.let {
                            LocalInferenceRuntime.requestReleaseOwned(null, it)
                        }
                    }
                    throw BasicChatUnavailable(BasicChatUnavailable.Reason.TEMPERATURE,
                        "Local text is paused at severe or unknown thermal status.")
                }
                if (com.example.meowmba.BuildConfig.QA_SMALL_CHAT_PROBE) {
                    // Explicit nonshipping acceptance, not a false production
                    // validation claim. The real small implementation retains
                    // its 3072MiB cold check, recovery, reserve and native lease.
                    check(context.packageName == "com.example.meowmba.test229fix" &&
                        LocalInferenceRuntimeProfile.diagnosticsProfile &&
                        com.example.meowmba.BuildConfig.LOCAL_SMALL_CHAT &&
                        !com.example.meowmba.BuildConfig.LOCAL_SMALL_CHAT_VALIDATED)
                    emit(ModelResponse.Progress("QA-only small-model acceptance. Not a validated production fallback; no cloud request."))
                    emitAll(Lfm3QaChat(context, conversationScope,
                        com.example.meowmba.core.agent.bundles.Lfm3BundleRegistry.SMALL_TEXT, voiceCall, prior = prior).stream(prompt))
                    return@flow
                }
                // Capture only our existing idle ownership. A newer native use
                // invalidates the ticket, so this request cannot close it.
                val idleTicket = if (!LocalInferenceRuntime.isGenerating)
                    LocalInferenceRuntime.models.releaseTicket() else null
                val voiceTicket = com.example.meowmba.core.audio.LocalVoiceRuntime.memoryTicket()
                val manager = checkNotNull(context.getSystemService(android.app.ActivityManager::class.java))
                val smallEligible = com.example.meowmba.BuildConfig.LOCAL_SMALL_CHAT_VALIDATED &&
                    Lfm3QaChat.smallPackaged(context)
                val decision = LocalOfflineTextPolicy.chooseWithIdleRecovery(
                    sample = {
                        val info = android.app.ActivityManager.MemoryInfo()
                        manager.getMemoryInfo(info)
                        LocalOfflineTextPolicy.Memory(info.totalMem, info.availMem, info.threshold, info.lowMemory)
                    },
                    ready = { when (Lfm3QaChat.readyBundleId()) {
                        com.example.meowmba.core.agent.bundles.Lfm3BundleRegistry.TEXT.id -> LocalOfflineTextPolicy.Choice.LFM
                        com.example.meowmba.core.agent.bundles.Lfm3BundleRegistry.SMALL_TEXT.id -> LocalOfflineTextPolicy.Choice.SMALL
                        else -> null
                    } },
                    primaryColdBytes = LocalInferenceRuntimeProfile.coldFreeBytes,
                    smallColdBytes = com.example.meowmba.BuildConfig.LOCAL_SMALL_CHAT_COLD_FREE_BYTES,
                    smallPackaged = smallEligible,
                    smallAndroidValidated = com.example.meowmba.BuildConfig.LOCAL_SMALL_CHAT_VALIDATED,
                    releaseIdleOwned = {
                        try {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                                LocalInferenceRuntime.releaseForMemoryRecovery(null, idleTicket, voiceTicket)
                            }
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (cleanup: Throwable) {
                            throw LocalMemoryRecoveryFailed(LocalMemoryFailureKind.ADMISSION, false, false,
                                LocalMemoryRecoveryFailed.StopReason.CLEANUP_FAILED, cleanup, cleanup)
                        }
                        emit(ModelResponse.Progress("The idle local-resource cleanup check finished; checking memory again."))
                    },
                )
                val selection = decision.choice
                val selected = when (selection) {
                    LocalOfflineTextPolicy.Choice.LFM -> com.example.meowmba.core.agent.bundles.Lfm3BundleRegistry.TEXT
                    LocalOfflineTextPolicy.Choice.SMALL -> com.example.meowmba.core.agent.bundles.Lfm3BundleRegistry.SMALL_TEXT
                    LocalOfflineTextPolicy.Choice.REFUSE -> {
                        val memory = decision.memory
                        val required = LocalOfflineTextPolicy.requiredAvailableBytes(
                            LocalInferenceRuntimeProfile.coldFreeBytes,
                            com.example.meowmba.BuildConfig.LOCAL_SMALL_CHAT_COLD_FREE_BYTES,
                            smallEligible, com.example.meowmba.BuildConfig.LOCAL_SMALL_CHAT_VALIDATED,
                            decision.readyResident)
                        if (memory != null && required != null) {
                            val pressure = memory.lowMemory || memory.availableBytes <= memory.thresholdBytes
                            val thresholdFloor = memory.thresholdBytes.coerceIn(0, Long.MAX_VALUE - 1) + 1
                            LocalAiPressureEvents.record(
                                if (pressure) "Built-in local chat (Android memory pressure)" else "Built-in local chat",
                                memory.availableBytes, maxOf(required, thresholdFloor), "text")
                        }
                        throw BasicChatUnavailable(BasicChatUnavailable.Reason.MEMORY,
                            "No validated included local profile fits the fresh Android memory estimate.")
                    }
                }
                emit(ModelResponse.Progress(if (selection == LocalOfflineTextPolicy.Choice.SMALL)
                    "Using the smaller included local model for available memory. Its short conversation context is limited."
                    else "Using included LFM3 locally. No cloud request is needed."))
                emitAll(Lfm3QaChat(context, conversationScope, selected, voiceCall, prior = prior).stream(prompt))
                return@flow
            }
            val provider = LiteRtProvider(context, extractedModelFile(context).path, basicProfile = true)
            // A previous, idle local brain can occupy the very headroom we are
            // about to measure. Never close an active native generation.
            if (!provider.isLoaded) LocalInferenceRuntime.releaseIdle()
            // Refuse before extracting/hashing the selected model on a first launch that
            // cannot load it. The engine also rechecks admission under its lease.
            provider.requireBasicAdmission(resident = provider.isLoaded)
            val path = BundledChatAssets.prepare(context, SPEC)
            emitAll(LiteRtProvider(context, path.path, basicProfile = true).generateStreaming(BasicChatPolicy.prompt(prompt)))
        }
    }.catch { error ->
        // Flow.catch excludes collector failures; do not emit after a downstream
        // persistence/UI exception or swallow cancellation.
        if (error is CancellationException) throw error
        if (error is LocalMemoryRecoveryFailed) {
            // A failed local recovery is still a local attempt. Explicit status
            // prevents routing combinators treating it as a fresh cloud retry.
            emit(ModelResponse.Progress("Local memory recovery stopped. No cloud fallback was requested."))
        }
        if (error is Exception) emit(ModelResponse.Error(failureMessage(error)))
        else throw error
    }
    companion object {
        internal fun failureMessage(error: Exception): String = when (error) {
            is LocalMemoryRecoveryFailed -> checkNotNull(error.message)
            is Lfm3NoPublicAnswer -> Lfm3NoPublicAnswer.RECOVERY_MESSAGE
            is IllegalArgumentException -> if (error.message in CONTEXT_LIMIT_ERRORS)
                "This local conversation exceeds the short context. Start a new conversation or shorten the message and retry. No cloud fallback was used."
                else "Built-in chat could not start. Retry or choose a configured AI."
            else -> "Built-in chat could not start. Retry or choose a configured AI."
        }
        private val CONTEXT_LIMIT_ERRORS = setOf(
            "LFM3 conversation exceeds the bounded context; shorten it and retry",
            "LFM3 conversation plus output exceeds context; shorten it and retry",
        )
        private val QWEN_SPEC = BundledChatSpec("qwen3-basic", "basic_chat/qwen3_0_6b_mixed_int4.litertlm", 497516544,
            "7900eb4e7362d88c58782c6f9999bb7a129e03544aa98b8f338ea0cc5d8c22c1",
            "basic_chat/LICENSE.txt", "basic_chat/NOTICE.txt",
            "a3c5d805ae362dff7f580bc25f2dfb9a5a7eaa76", "0.13.1")
        private val SMOL_QA_SPEC = BundledChatSpec("smollm2-135m-chatml-qa",
            "basic_chat/SmolLM2_135M_Instruct-chatml.litertlm", 142819328,
            "fc669ecfaa7cfc743c67caf2ffe49ad5203efffccc697786cec66e68958529bd",
            "basic_chat/SMOL_DERIVED_LICENSE.txt", "basic_chat/SMOL_DERIVED_NOTICE.txt",
            "8111e0a65fda719f0a6855e8e1a8ec8c3f9ccb22", "0.16.1")
        val SPEC = if (BasicChatPolicy.QA_SMOL_CHAT) SMOL_QA_SPEC else QWEN_SPEC
        val PROVENANCE_ASSET = if (BasicChatPolicy.QA_SMOL_CHAT)
            "basic_chat/SMOL_DERIVED_PROVENANCE.json" else "basic_chat/provenance.json"
        fun extractedModelFile(context: Context) = if (BasicChatPolicy.LOCAL_LFM_CHAT)
            Lfm3QaChat.modelFile(context) else BundledChatAssets.modelFile(context, SPEC)
        fun packaged(context: Context): Boolean = if (BasicChatPolicy.LOCAL_LFM_CHAT) Lfm3QaChat.packaged(context) else runCatching {
            context.assets.open(PROVENANCE_ASSET).use { it.read() >= 0 }
        }.getOrDefault(false)
    }
}
