package com.example.meowmba.core.coding

import android.content.Context
import android.util.Log
import com.example.meowmba.core.prepared.OfflineQwen4Model
import com.example.meowmba.core.prepared.Qwen4Session
import com.meow.projects.runtime.WorkspaceRuntime
import java.io.File
import java.util.concurrent.TimeUnit

internal object WorkspaceEntryPoint {
    private const val PREFILL = "\n<|meow_prefill|>\n"

    fun start(context: Context): String? {
        val app = context.applicationContext
        return WorkspaceRuntime.start(app) { prompt, profile, draft -> generate(app, prompt, profile, draft) }
    }

    private val LONG_DRAFT_PROFILES = setOf("web-create", "write", "web-create-long", "write-long")
    // Long drafts keep Qwen loaded. A continued part resumes the same answer mid-character (engine
    // continue_answer); an engine without it is not used for sessions (Qwen4Session.supported).
    private val SESSION_PROFILES = LONG_DRAFT_PROFILES
    private const val ASSISTANT = "<|im_start|>assistant\n<think></think>"
    private const val TIMING_TAG = "MeowQaDraftTiming"
    private val ENGINE_TIMING = Regex(
        "(?m)^(?:generation: \\d+ tokens, [\\d.]+ s/token \\([\\d.]+ tok/s\\)|" +
            "prefill: \\d+ tokens, [\\d.]+ s \\([\\d.]+ tok/s\\) \\| model load [\\d.]+ s \\| TTFT [\\d.]+ s)$",
    )

    /**
     * A draft part through the loaded session, in the engine's one-shot output shape so the harness
     * reads it the same way. Null when the session does not hold this draft: the one-shot path runs.
     */
    private fun sessionDraft(
        context: Context, request: String, partial: String?, tokens: Int, ceiling: Int, seconds: Long,
        draft: WorkspaceRuntime.DraftTask,
    ): String? {
        val attach = { process: Process -> draft.attach(process) }
        try {
            val reply = if (partial == null) {
                Qwen4Session.start(context, request, tokens, ceiling, seconds, attach)
            } else {
                val written = Qwen4Session.writtenFor(request) ?: return null
                // The harness may have cut the last unfinished line from what it saved; the session
                // still holds it. Returning the whole text keeps the two in step.
                if (!written.startsWith(partial.trim()) && !written.trimStart().startsWith(partial.trim())) {
                    Qwen4Session.close()
                    return null
                }
                Qwen4Session.continueJob(request, tokens, seconds, attach).let {
                    Qwen4Session.Reply(written + it.text, it.tokens, it.tokensPerSecond, it.promptTokens, it.promptSeconds)
                }
            }
            val perToken = if (reply.tokensPerSecond > 0) 1 / reply.tokensPerSecond else 0.0
            Log.i(TIMING_TAG, "session continued=${partial != null} prompt_tokens=${reply.promptTokens} " +
                "prefill_seconds=${reply.promptSeconds} output_tokens=${reply.tokens} tok_s=${reply.tokensPerSecond}")
            return "$ASSISTANT${reply.text}\n" +
                "generation: ${reply.tokens} tokens, ${String.format(java.util.Locale.US, "%.3f", perToken)} s/token (${String.format(java.util.Locale.US, "%.3f", reply.tokensPerSecond)} tok/s)\n" +
                "prefill: ${reply.promptTokens} tokens, TTFT ${String.format(java.util.Locale.US, "%.3f", reply.promptSeconds)} s\n"
        } finally {
            draft.detach()
        }
    }

    /** Waits, up to 15 minutes, while Android reports severe heat or worse. */
    private fun coolDown(context: Context, draft: WorkspaceRuntime.DraftTask) {
        val power = context.getSystemService(android.os.PowerManager::class.java) ?: return
        val until = System.nanoTime() + TimeUnit.MINUTES.toNanos(15)
        while (!draft.isStopped && System.nanoTime() < until && tooHot(power.currentThermalStatus)) {
            Thread.sleep(10_000)
        }
    }

    internal fun tooHot(status: Int): Boolean = status >= android.os.PowerManager.THERMAL_STATUS_SEVERE

    private fun generate(context: Context, prompt: String, profile: String, draft: WorkspaceRuntime.DraftTask): String {
        if (draft.isStopped) return ""
        val lock = OfflineQwen4Model.modelLock
        val busy = "Qwen is working on another draft or app. Try again in a moment."
        check(lock.tryLock()) { busy }
        try {
            val runtime = checkNotNull(OfflineQwen4Model.runtime(context)) { "This build cannot run Qwen 4." }
            val model = checkNotNull(OfflineQwen4Model.installedModel(context)) {
                "Import Qwen 4 in Settings before asking it to build an app."
            }
            val native = profile in setOf("native", "native-create", "native-repair")
            val compactSetting = profile in setOf("web-timer", "web-movement", "web-appearance", "web-render")
            val tokens = when (profile) {
                "short" -> "256"
                "web-timer", "web-movement", "web-appearance", "web-render" -> "12"
                "web-edit" -> "384"
                "web-feature" -> "640"
                "native-repair" -> "512"
                "native", "native-create" -> "1536"
                // Long drafts are written in parts. creation.py continues an unfinished part, so no part needs to be huge.
                "web-create", "write" -> "1280"
                // A continuation reads everything written so far first, so longer parts mean fewer rereads.
                "web-create-long", "write-long" -> "2560"
                "web-fix" -> "700"
                else -> "1000"
            }
            val floor = when {
                compactSetting -> 512
                native || profile in setOf("web-create", "write", "web-create-long", "write-long", "web-fix") -> 4096
                else -> 3072
            }
            // The Fold's first native draft used less scratch memory with this batch width.
            val microBatch = if (profile == "native-create") 256 else null
            // creation.py puts the text to continue after this marker. Requests are sanitised before it is added.
            val parts = prompt.split(PREFILL, limit = 2)
            val formatted = "<|im_start|>user\n${parts[0]}<|im_end|>\n<|im_start|>assistant\n<think></think>" +
                parts.getOrElse(1) { "" }
            // As much context as the job needs, up to what this phone's memory allows.
            val reading = OfflineQwen4Model.promptTokens(formatted)
            val ceiling = OfflineQwen4Model.contextCeiling(context)
            val contextSize = checkNotNull(OfflineQwen4Model.contextFor(reading, tokens.toInt(), floor, ceiling)) {
                "This is more than Qwen 4 can hold in memory on this phone. Try a smaller piece of it."
            }
            val limitSeconds = OfflineQwen4Model.limitSeconds(reading, tokens.toInt())
            // Long jobs heat the Fold to critical, which slows every word and once got the app killed
            // (build 284). A part waits for the phone to cool before it starts.
            if (profile in LONG_DRAFT_PROFILES) coolDown(context, draft)
            if (draft.isStopped) return ""
            if (profile in SESSION_PROFILES && Qwen4Session.supported(context)) {
                // Long drafts keep Qwen loaded between parts and continue in the same conversation,
                // so a part does not reload the model or read the whole draft again.
                sessionDraft(context, parts[0], parts.getOrNull(1), tokens.toInt(), ceiling, limitSeconds, draft)
                    ?.let { return it }
            }
            val engine = listOf(
                runtime.absolutePath,
                "-m", model.absolutePath, "-c", contextSize.toString(), "--no-think", "-n", tokens, "-p", formatted,
            ) + OfflineQwen4Model.runtimeOptions(context, microBatch)
            val output = File.createTempFile("project-generation-", ".txt", context.cacheDir)
            try {
                val process = ProcessBuilder(OfflineQwen4Model.runtimeCommand(context, engine))
                    .redirectOutput(output).redirectError(File("/dev/null")).start()
                try {
                    draft.attach(process)
                    process.outputStream.close()
                    check(process.waitFor(limitSeconds, TimeUnit.SECONDS)) {
                        "Qwen reached its time limit. Try a smaller app or edit."
                    }
                    check(process.exitValue() != 75) { busy }
                    check(process.exitValue() == 0 && output.length() <= 524_288) {
                        "Qwen stopped during generation. Try a smaller app or edit."
                    }
                    val result = output.readText()
                    if (profile in setOf("web-create", "write", "web-create-long", "write-long", "web-fix")) {
                        val timings = ENGINE_TIMING.findAll(result).map { it.value }.toList().takeLast(2)
                        if (timings.size == 2) Log.i(TIMING_TAG, "one-shot profile=$profile ${timings.joinToString(" | ")}")
                    }
                    return result
                } finally {
                    if (process.isAlive) process.destroyForcibly()
                    draft.detach()
                }
            } finally {
                output.delete()
            }
        } finally {
            lock.unlock()
        }
    }
}
