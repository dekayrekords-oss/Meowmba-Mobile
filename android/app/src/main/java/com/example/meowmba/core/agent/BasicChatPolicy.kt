package com.example.meowmba.core.agent

import com.example.meowmba.BuildConfig

/** Public built-in chat policy. Backend identity is distinct from QA diagnostics. */
object BasicChatPolicy {
    val LOCAL_LFM_CHAT: Boolean get() = LocalInferenceRuntimeProfile.enabled
    val QA_LFM3_CHAT = BuildConfig.QA_LFM3_CHAT.also {
        check(!it || BuildConfig.APPLICATION_ID == "com.example.meowmba.test229fix")
    }
    val QA_COMPACT_LFM_CHAT = BuildConfig.QA_COMPACT_LFM_CHAT.also {
        check(!it || (QA_LFM3_CHAT && LOCAL_LFM_CHAT && BuildConfig.APPLICATION_ID == "com.example.meowmba.test229fix"))
    }
    val QA_SMOL_CHAT = BuildConfig.QA_SMOL_CHAT.also {
        check(!it || BuildConfig.APPLICATION_ID == "com.example.meowmba.test229fix")
    }
    val OUTPUT_TOKENS = if (BuildConfig.QA_SMALL_CHAT_PROBE || QA_COMPACT_LFM_CHAT) 128 else if (LOCAL_LFM_CHAT) 192 else 128
    const val INPUT_CHARS = 1800
    // Byte limits bound user input, not the rendered native conversation.
    // The native tokenizer separately checks template, bounded history and
    // output against the actual context before generation.
    val CONTEXT_TOKENS = if (QA_COMPACT_LFM_CHAT || QA_SMOL_CHAT) 1024 else Lfm3ReviewerMemoryProfile.configured.contextTokens
    val INPUT_UTF8_BYTES = if (BuildConfig.QA_SMALL_CHAT_PROBE) 1024 else if (QA_COMPACT_LFM_CHAT) 512 else if (QA_SMOL_CHAT) 376 else Lfm3ReviewerMemoryProfile.configured.inputUtf8Bytes
    val INSTRUCTION_TEMPLATE_RESERVE = if (QA_COMPACT_LFM_CHAT) 384 else if (Lfm3ReviewerMemoryProfile.configured.mode == Lfm3ReviewerMemoryProfile.Mode.FIT) 384 else if (LOCAL_LFM_CHAT) 456 else 520
    const val LABEL = "Basic offline chat"
    val MODEL_NAME = when {
        BuildConfig.QA_QWEN4_LFM3_CHAT -> "LFM3-1.7B Q4_K_M (thinking off)"
        BuildConfig.QA_SMALL_CHAT_PROBE -> "Qwen2.5-0.5B Instruct Q4_K_M (QA acceptance only)"
        QA_COMPACT_LFM_CHAT -> "LFM3-1.7B QAD Q4_0 compact (QA chat measurement)"
        Lfm3ReviewerMemoryProfile.configured.mode == Lfm3ReviewerMemoryProfile.Mode.FIT -> "LFM3-1.7B Q4_K_M (QA reviewer fit measurement)"
        Lfm3ReviewerMemoryProfile.configured.mode == Lfm3ReviewerMemoryProfile.Mode.BASELINE -> "LFM3-1.7B Q4_K_M (QA reviewer baseline measurement)"
        LOCAL_LFM_CHAT -> "LFM3-1.7B Q4_K_M (built-in local chat)"
        QA_SMOL_CHAT -> "SmolLM2-135M (QA derived basic chat)"
        else -> "Qwen3-0.6B (built-in basic chat)"
    }
    // Keep Qwen's existing key. Do not share a native engine across profiles.
    val RUNTIME_KEY_SUFFIX = if (BuildConfig.QA_SMALL_CHAT_PROBE) ":basic-qwen25-small-acceptance-cpu2-128-ctx2048" else if (QA_COMPACT_LFM_CHAT) ":basic-lfm3-qad-cpu2-128-ctx1024-batch32" else if (QA_SMOL_CHAT) ":basic-smol135-cpu2-128-ctx1024" else when (Lfm3ReviewerMemoryProfile.configured.mode) {
        Lfm3ReviewerMemoryProfile.Mode.FIT -> ":basic-lfm3-reviewer-fit-cpu2-192-ctx1024-batch32-compact-swa"
        Lfm3ReviewerMemoryProfile.Mode.BASELINE -> ":basic-lfm3-reviewer-baseline-cpu4-192-ctx2048-batch64"
        Lfm3ReviewerMemoryProfile.Mode.OFF -> ":basic-cpu-128-ctx2048"
    }
    const val LIMITS = "Short offline chat, with separate app-opening, settings and media commands. No live lookup or automatic taps inside other apps."
    // Production Qwen: measured additional CPU allocation ~1.8 GiB, plus
    // 900 MiB ongoing headroom and a margin. QA Smol requires its own reviewed
    // cold budget; artifact size alone is not an admission measurement.
    val COLD_FREE_BYTES = if (LOCAL_LFM_CHAT) LocalInferenceRuntimeProfile.coldFreeBytes else if (QA_SMOL_CHAT) BuildConfig.QA_SMOL_COLD_FREE_BYTES.also {
        check(it > 900L * 1024 * 1024) { "Measured Smol cold-memory budget is missing" }
    } else 2816L * 1024 * 1024
    const val RESIDENT_FREE_BYTES = 900L * 1024 * 1024
    // A resident engine has already allocated its weights. Requiring its cold-load
    // budget again would reject the next turn because of our own allocation.
    fun allowMemory(totalBytes: Long, availableBytes: Long, lowMemory: Boolean, resident: Boolean = false) =
        !lowMemory && totalBytes >= 3L * 1024 * 1024 * 1024 &&
            availableBytes >= if (resident) RESIDENT_FREE_BYTES else COLD_FREE_BYTES
    enum class Control { NONE, STOP, MIC_OFF, CAMERA_OFF }
    fun control(text: String): Control = when (text.lowercase().replace(Regex("[^a-z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()) {
        "stop", "cancel", "abort", "quit", "never mind", "nevermind", "stop listening" -> Control.STOP
        "mic off", "microphone off", "turn off the microphone", "turn off microphone", "disable microphone", "mute microphone" -> Control.MIC_OFF
        "camera off", "turn off the camera", "turn off camera", "disable camera" -> Control.CAMERA_OFF
        else -> Control.NONE
    }
    fun preserveSelection(selected: String?, defaultBrain: String?, localConfigured: Boolean): Boolean =
        !selected.isNullOrBlank() || (!defaultBrain.isNullOrBlank() && defaultBrain != "auto") || localConfigured
    /** Preserve whole code points; normalize isolated UTF-16 surrogates to U+FFFD. */
    fun boundedText(text: String): String {
        val result = StringBuilder()
        var offset = 0
        var bytes = 0
        while (offset < text.length && result.length < INPUT_CHARS) {
            val first = text[offset]
            val pair = Character.isHighSurrogate(first) && offset + 1 < text.length && Character.isLowSurrogate(text[offset + 1])
            val codePoint = if (pair) Character.toCodePoint(first, text[offset + 1])
                else if (Character.isSurrogate(first)) 0xFFFD else first.code
            val utf8Bytes = when { codePoint <= 0x7F -> 1; codePoint <= 0x7FF -> 2; codePoint <= 0xFFFF -> 3; else -> 4 }
            val chars = Character.charCount(codePoint)
            if (bytes + utf8Bytes > INPUT_UTF8_BYTES || result.length + chars > INPUT_CHARS) break
            result.appendCodePoint(codePoint)
            bytes += utf8Bytes
            offset += if (pair) 2 else 1
        }
        return result.toString()
    }
    private const val QWEN_SYSTEM_INSTRUCTION = "You are Meow, an offline assistant. Reply briefly. Features: Flow, avatars, backgrounds, Connections, files and privacy. For setup use Ask Meow. No account; AI downloads and keys are optional. Meow can open apps, websites, Settings and control media through a separate action router. You cannot execute tools or tap inside other apps. Never invent action results or live data."
    const val CALL_INSTRUCTION = "Give one accurate 5-8 word answer. Stop at the first period."
    val SYSTEM_INSTRUCTION = if (QA_SMOL_CHAT || LOCAL_LFM_CHAT) {
        "You are Meow, an offline assistant. Answer the user's question directly, briefly and accurately. Give the answer first. You cannot execute tools, control apps or access live information. Never invent action results or current facts."
    } else QWEN_SYSTEM_INSTRUCTION
    // Keep the user's question in the user role. Mixing the policy into that
    // content caused the small model to echo questions in physical-device QA.
    fun prompt(text: String) = boundedText(text) + if (QA_SMOL_CHAT || LOCAL_LFM_CHAT) "" else "\n/no_think"
}
