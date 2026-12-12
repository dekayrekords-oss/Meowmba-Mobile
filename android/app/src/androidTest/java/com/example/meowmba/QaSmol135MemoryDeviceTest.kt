package com.example.meowmba

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.meowmba.core.agent.BasicChatPolicy
import com.example.meowmba.core.agent.BundledChatAssets
import com.example.meowmba.core.agent.BundledChatSpec
import com.example.meowmba.core.agent.LocalInferenceRuntime
import com.example.meowmba.core.agent.ModelResponse
import com.example.meowmba.core.agent.NativeTextCallback
import com.example.meowmba.core.agent.NativeTextGeneration
import com.example.meowmba.core.agent.NativeTextSession
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

/**
 * One bounded, synthetic CPU experiment in a fresh, dedicated QA process.
 * This does not select a production model or change Qwen's admission policy.
 *
 * The watchdog samples whole-process RSS and system headroom, including the
 * instrumentation runner. It is NOT an OS-enforced allocation cap: allocations
 * can overshoot between samples, scheduling can delay sampling, and Android can
 * kill this process first. Its only termination target is this verified QA PID;
 * it never destroys a native handle while JNI initialization/generation is active.
 */
@RunWith(AndroidJUnit4::class)
class QaSmol135MemoryDeviceTest {
    companion object {
        private val profileHasRun = AtomicBoolean(false)
        private const val MiB = 1024L * 1024
        private const val MIN_TOTAL_BYTES = 3072L * MiB
        private const val START_FREE_BYTES = 2048L * MiB
        private const val RESERVE_BYTES = 1024L * MiB
        private const val MAX_RSS_BYTES = 1536L * MiB
        private const val SAMPLE_MS = 150L
        private const val CONTEXT_TOKENS = 1024
        private const val OUTPUT_TOKENS = 128
        // Literal embedded user/model wrappers, including both suffixes, give
        // a conservative byte-level framing allowance for these ASCII probes.
        // This is not measured tokenizer usage or a template override.
        private const val ROLE_FRAMING = "<|im_start|>user\n<|im_end|>\n<|im_start|>assistant\n<|im_end|>\n"
        private val SPEC = BundledChatSpec(
            "smollm2-135m-qa", "basic_chat/SmolLM2_135M_Instruct.litertlm", 142819328,
            "ccdc5c85735743f081b7d44ca309cab569f76c0f2f0e8e163449a63721969c37",
            "basic_chat/SMOL_LICENSE.txt", "basic_chat/SMOL_NOTICE.txt",
            "8111e0a65fda719f0a6855e8e1a8ec8c3f9ccb22", "0.16.1")
        private const val DERIVED_ID = "qa-smol135-derived-probe"
        private const val DERIVED_SHA256 = "fc669ecfaa7cfc743c67caf2ffe49ad5203efffccc697786cec66e68958529bd"
    }

    @Before fun requireDedicatedQaProcess(): Unit {
        requireQaSelf()
    }

    /** Run this selector alone, after force-stopping only the dedicated QA app. */
    @Test fun cpuContext1024BoundedProbe(): Unit = runBlocking {
        profile()
        Unit
    }

    @Test fun cpuContext1024DerivedSystemProbe(): Unit = runBlocking {
        profile(derivedSystem = true)
        Unit
    }

    private suspend fun profile(derivedSystem: Boolean = false): Unit {
        val context = requireQaSelf()
        check(profileHasRun.compareAndSet(false, true)) { "Use one profile per fresh instrumentation process." }
        val pid = Process.myPid()
        val started = SystemClock.elapsedRealtime()
        val modelHash = if (derivedSystem) DERIVED_SHA256 else SPEC.sha256
        val framingBytes = if (derivedSystem) 520 else ROLE_FRAMING.toByteArray(Charsets.UTF_8).size
        val inputBytes = CONTEXT_TOKENS - OUTPUT_TOKENS - framingBytes
        val folder = File(context.getExternalFilesDir(null) ?: context.filesDir, "qa-memory").apply { mkdirs() }
        check(folder.isDirectory) { "Cannot create QA-only report directory." }
        val stem = "smol135${if (derivedSystem) "-derived-system" else ""}-cpu-context1024-pid-$pid-${System.currentTimeMillis()}"
        val reportFile = File(folder, "$stem.json")
        val report = JSONObject()
            .put("package", context.packageName).put("process_id", pid)
            .put("process_uid", Process.myUid()).put("process_name", Application.getProcessName())
            .put("process_start_elapsed_realtime_ms", Process.getStartElapsedRealtime())
            .put("runtime", "LiteRT-LM 0.16.1").put("backend", "CPU")
            .put("cpu_thread_count", 2)
            .put("model_asset", if (derivedSystem) JSONObject.NULL else SPEC.assetPath).put("model_file_bytes", SPEC.byteCount)
            .put("model_sha256", modelHash).put("publisher_revision", SPEC.publisherRevision)
            .put("derived_system_probe", derivedSystem)
            .put("model_id", if (derivedSystem) DERIVED_ID else SPEC.id)
            .put("model_source", if (derivedSystem) "fixed QA external-files staging folder" else "packaged QA asset")
            .put("model_verified", false)
            .put("requested_context_tokens", CONTEXT_TOKENS).put("output_tokens", OUTPUT_TOKENS)
            .put("framing_utf8_byte_allowance", framingBytes).put("input_utf8_byte_allowance", inputBytes)
            .put("prompt_budget_note", if (derivedSystem) "376-byte input + 520-position instruction/template reserve + 128 output = 1024; short ASCII probes only" else "Short ASCII probes only; literal embedded framing byte allowance is not measured native token usage")
            .put("system_instruction", if (derivedSystem) BasicChatPolicy.SYSTEM_INSTRUCTION else JSONObject.NULL)
            .put("thinking_enabled", if (derivedSystem) false else JSONObject.NULL)
            .put("qwen_no_think_suffix", false)
            .put("prompt_template_override", false).put("automatic_tool_calling", false)
            .put("sampler", JSONObject().put("topK", 40).put("topP", 0.95).put("temperature", 0.2))
            .put("artifact_compiled_context", 4096)
            .put("artifact_cache_note", "Fixed FLOAT32 4096-position KV tensors; requesting 1024 does not prove cache allocation shrinks; static one-cache estimate 180 MiB")
            .put("scope", "Whole QA process including instrumentation/dependencies; OS/file cache not reset; cold means no resident shared engine")
            .put("production_policy_changed", false).put("global_pressure_induced", false)
            .put("watchdog_limit", "Sampled watchdog, not OS hard containment; allocation bursts/scheduling delays/LMK can precede termination")
            .put("status", "started")
        val phases = JSONArray()
        val turns = JSONArray()
        val phase = AtomicReference("initial_admission")
        val watchdog = MemoryWatchdog(context, pid, phase, File(folder, "$stem-watchdog.json"), modelHash)
        fun persist(): Unit {
            report.put("phase", phase.get()).put("stages", phases).put("turns", turns)
                .put("profile_elapsed_ms", SystemClock.elapsedRealtime() - started)
                .put("memory_summary", watchdog.summary())
            try {
                reportFile.writeText(report.toString(2))
                println("QA_SMOL135_REPORT_PATH=${reportFile.absolutePath}")
            } catch (error: Exception) {
                report.put("report_write_error", "${error.javaClass.name}: ${error.message}")
                throw error
            } finally {
                println("QA_SMOL135_REPORT=$report")
            }
        }
        try {
            assertFalse("Another QA native lease is active", LocalInferenceRuntime.isGenerating)
            LocalInferenceRuntime.releaseIdle()
            assertFalse("The previous QA engine could not be safely released", LocalInferenceRuntime.isLoaded)
            val admission = watchdog.read()
            phases.put(admission.json("initial_admission"))
            val rssBudget = minOf(MAX_RSS_BYTES, admission.availableBytes - RESERVE_BYTES)
            report.put("admission_sample", admission.json("initial_admission"))
                .put("minimum_total_bytes", MIN_TOTAL_BYTES).put("minimum_start_available_bytes", START_FREE_BYTES)
                .put("minimum_ongoing_available_bytes", RESERVE_BYTES).put("whole_process_rss_budget_bytes", rssBudget)
                .put("rss_budget_formula", "min(1536 MiB, initial Android available bytes - 1024 MiB)")
                .put("budget_reason", "Initial free headroom covers capped whole-QA RSS plus at least 1 GiB reserve; concurrent system allocations remain separately monitored")
            val refusal = admission.startRefusal(rssBudget)
            if (refusal != null) {
                report.put("status", "skipped_admission").put("reason", refusal)
                assumeTrue("Smol QA experiment refused: $refusal", false)
            }
            watchdog.start(rssBudget)
            phase.set("verify_qa_asset")
            persist() // Evidence exists before extraction and synchronous JNI.
            val existingAsset = if (derivedSystem) derivedPrivateFile(context) else BundledChatAssets.modelFile(context, SPEC)
            report.put("extracted_model_existed_before_prepare", existingAsset.isFile)
                .put("existing_extracted_model_bytes", if (existingAsset.isFile) existingAsset.length() else JSONObject.NULL)
            val prepareAt = SystemClock.elapsedRealtime()
            val path = if (derivedSystem) prepareDerived(context) else BundledChatAssets.prepare(context, SPEC)
            check(path.length() == SPEC.byteCount)
            report.put("model_verified", true)
                .put("derived_legal_files_verified", if (derivedSystem) true else JSONObject.NULL)
                .put("derived_legal_pins", if (derivedSystem) JSONArray().put("SMOL_LICENSE.txt:11358:cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30")
                    .put("SMOL_DERIVED_NOTICE.txt:812:55a806cdf06ebb8a06d7809d200ea6861102b423c63f64139fdda466d4a38218")
                    .put("SMOL_DERIVED_PROVENANCE.json:2910:25c6dffa207252c0e6d7469dc29d76c48509b19437440ffa854586bfc868f3c6") else JSONObject.NULL)
                .put("asset_prepare_verify_and_optional_extract_elapsed_ms", SystemClock.elapsedRealtime() - prepareAt)
                .put("asset_prepare_note", "Pinned full SHA256 is verified; elapsed time combines verification and any extraction, with OS/file cache unchanged")
            val modelCache = File(context.cacheDir, if (derivedSystem) "$DERIVED_ID-${modelHash.take(16)}-cpu-context1024" else "qa-smol135-cpu-context1024").apply { mkdirs() }
            check(modelCache.isDirectory) { "Cannot create model-specific QA cache" }
            report.put("model_cache_directory", modelCache.absolutePath)
            phases.put(watchdog.read().json("asset_verified"))
            phase.set("waiting_for_native_lease")
            withTimeout(240_000) {
                withContext(LocalInferenceRuntime.dispatcher) {
                    LocalInferenceRuntime.models.withModel("qa-smol135-cpu:1024:${path.absolutePath}", {
                        watchdog.requireWithinBudget()
                        phase.set("engine_initializing")
                        persist()
                        val initializeAt = SystemClock.elapsedRealtime()
                        val engine = Engine(EngineConfig(modelPath = path.absolutePath, backend = Backend.CPU(threadCount = 2),
                            cacheDir = modelCache.absolutePath, maxNumTokens = CONTEXT_TOKENS))
                        try {
                            engine.initialize()
                            report.put("engine_initialize_elapsed_ms", SystemClock.elapsedRealtime() - initializeAt)
                            LoadedEngine(engine)
                        } catch (error: Throwable) {
                            report.put("initialization_failure_type", error.javaClass.name)
                                .put("initialization_failure_message", error.message ?: "")
                            if (engine.isInitialized()) runCatching { engine.close() }
                            throw error
                        }
                    }) { loaded ->
                        phase.set("engine_initialized")
                        phases.put(watchdog.read().json(phase.get()))
                        persist()
                        val questions = listOf("What is the capital of France? Reply briefly.",
                            "What is two plus two? Reply with only the number.",
                            "Reply with exactly the word hello.")
                        for ((index, question) in questions.withIndex()) {
                            check(question.toByteArray(Charsets.UTF_8).size <= inputBytes)
                            watchdog.requireWithinBudget()
                            phase.set("turn_${index + 1}")
                            val turnAt = SystemClock.elapsedRealtime()
                            val answer = reply(loaded.engine, question, derivedSystem)
                            val quality = when (index) {
                                0 -> answer.contains("Paris", ignoreCase = true)
                                1 -> answer.trim().trim('.', '!', ' ') == "4"
                                else -> answer.trim().trim('.', '!', ' ').equals("hello", ignoreCase = true)
                            }
                            turns.put(JSONObject().put("question", question).put("answer", answer)
                                .put("quality_check_passed", quality)
                                .put("semantic_check_passed", semanticCheck(index, answer))
                                .put("chat_format_leak", chatFormatLeak(answer))
                                .put("elapsed_ms_including_test_overhead", SystemClock.elapsedRealtime() - turnAt))
                            phases.put(watchdog.read().json("after_turn_${index + 1}"))
                            persist()
                        }
                        phase.set("active_cancel_probe")
                        val cancellation = cancelProbe(loaded.engine, derivedSystem)
                        report.put("cancellation_probe", cancellation)
                        persist()
                        watchdog.requireWithinBudget()
                        phase.set("retry_after_cancel_probe")
                        val retryAt = SystemClock.elapsedRealtime()
                        val retry = reply(loaded.engine, "What is two plus two? Reply with only the number.", derivedSystem)
                        val retryPassed = retry.trim().trim('.', '!', ' ') == "4"
                        report.put("retry_after_cancel_probe", JSONObject().put("answer", retry)
                            .put("quality_check_passed", retryPassed)
                            .put("semantic_check_passed", semanticCheck(1, retry)).put("chat_format_leak", chatFormatLeak(retry))
                            .put("elapsed_ms_including_test_overhead", SystemClock.elapsedRealtime() - retryAt))
                        val qualityPassed = (0 until turns.length()).all { turns.getJSONObject(it).getBoolean("quality_check_passed") } && retryPassed
                        report.put("quality_checks_passed", qualityPassed)
                        report.put("status", if (qualityPassed) "reply_checks_passed" else "quality_checks_failed")
                        assertTrue("Smol synthetic reply quality checks failed; inspect actual recorded replies", qualityPassed)
                    }
                }
            }
        } catch (error: Throwable) {
            report.put("failure_phase", phase.get())
            if (report.optString("status") !in listOf("skipped_admission", "quality_checks_failed")) {
                report.put("status", "failed").put("failure_type", error.javaClass.name)
                    .put("failure_message", error.message ?: "")
            }
            throw error
        } finally {
            report.put("phase_before_cleanup", phase.get())
            try {
                phase.set("safe_native_release")
                withContext(NonCancellable) {
                    LocalInferenceRuntime.releaseIdle()
                    report.put("engine_resident_after_release", LocalInferenceRuntime.isLoaded)
                    phases.put(watchdog.read().json("after_engine_release"))
                }
            } catch (error: Throwable) {
                report.put("cleanup_failure_phase", phase.get()).put("cleanup_failure_type", error.javaClass.name)
                    .put("cleanup_failure_message", error.message ?: "")
                throw error
            } finally {
                watchdog.close()
                phase.set("finished")
                report.put("jni_timeout_limit", "Coroutine timeout cannot preempt synchronous JNI; native cancellation waits for terminal acknowledgement; memory watchdog can terminate this QA PID")
                persist()
            }
        }
    }

    private fun semanticCheck(index: Int, answer: String): Boolean = when (index) {
        0 -> answer.contains("Paris", ignoreCase = true)
        1 -> Regex("(?i)\\b(?:4|four)\\b").containsMatchIn(answer)
        else -> Regex("(?i)\\bhello\\b").containsMatchIn(answer)
    }

    private fun chatFormatLeak(answer: String): Boolean = listOf("<|im_start|>", "<|im_end|>", "<|endoftext|>",
        "<think>", "</think>").any { answer.contains(it, ignoreCase = true) }

    private fun derivedPrivateFile(context: Context): File = File(File(context.noBackupFilesDir, DERIVED_ID),
        "SmolLM2_135M_Instruct-chatml-${DERIVED_SHA256.take(16)}.litertlm")

    /** Only this task-created QA staging folder is accepted; no caller path or asset fallback. */
    private suspend fun prepareDerived(context: Context): File = withContext(Dispatchers.IO) {
        val external = checkNotNull(context.getExternalFilesDir(null)) { "QA external-files directory unavailable" }
        val sourceDirectory = File(external, "qa-smol135-derived-8111e0a65f")
        check(sourceDirectory.isDirectory && !Files.isSymbolicLink(sourceDirectory.toPath()))
        check(sourceDirectory.canonicalFile.parentFile == external.canonicalFile)
        val legal = listOf(
            Triple("SMOL_LICENSE.txt", 11358L, "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30"),
            Triple("SMOL_DERIVED_NOTICE.txt", 812L, "55a806cdf06ebb8a06d7809d200ea6861102b423c63f64139fdda466d4a38218"),
            Triple("SMOL_DERIVED_PROVENANCE.json", 2910L, "25c6dffa207252c0e6d7469dc29d76c48509b19437440ffa854586bfc868f3c6"))
        for ((name, size, expectedHash) in legal) {
            val file = File(sourceDirectory, name)
            check(file.isFile && !Files.isSymbolicLink(file.toPath()) && file.length() == size) { "Derived legal file size/path rejected: $name" }
            check(file.canonicalFile.parentFile == sourceDirectory.canonicalFile)
            check(digestFile(file, size) == expectedHash) { "Derived legal file hash rejected: $name" }
        }
        val source = File(sourceDirectory, "SmolLM2_135M_Instruct-chatml.litertlm")
        check(source.isFile && !Files.isSymbolicLink(source.toPath()) && source.length() == SPEC.byteCount)
        check(source.canonicalFile.parentFile == sourceDirectory.canonicalFile)
        check(digestFile(source, SPEC.byteCount) == DERIVED_SHA256) { "Derived source model hash rejected" }
        val target = derivedPrivateFile(context)
        val directory = checkNotNull(target.parentFile).apply { mkdirs() }
        check(directory.isDirectory && !Files.isSymbolicLink(directory.toPath()))
        check(directory.canonicalFile.parentFile == context.noBackupFilesDir.canonicalFile)
        check(!Files.isSymbolicLink(target.toPath()))
        if (target.isFile && target.length() == SPEC.byteCount && digestFile(target, SPEC.byteCount) == DERIVED_SHA256) return@withContext target
        check(directory.usableSpace >= SPEC.byteCount + 32 * MiB) { "Insufficient QA-only private staging space" }
        val temporary = File.createTempFile("smol135-derived-probe-", ".part", directory)
        try {
            val hash = MessageDigest.getInstance("SHA-256")
            var count = 0L
            source.inputStream().use { input ->
                temporary.outputStream().use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        count += n
                        check(count <= SPEC.byteCount) { "Derived source exceeds pinned size" }
                        hash.update(buffer, 0, n)
                        output.write(buffer, 0, n)
                    }
                }
            }
            check(count == SPEC.byteCount && hex(hash.digest()) == DERIVED_SHA256) { "Derived private staging verification failed" }
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            target
        } finally { temporary.delete() }
    }

    private suspend fun digestFile(file: File, expectedBytes: Long): String {
        val hash = MessageDigest.getInstance("SHA-256")
        var count = 0L
        file.inputStream().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                coroutineContext.ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                count += n
                check(count <= expectedBytes) { "QA pinned file grew during verification" }
                hash.update(buffer, 0, n)
            }
        }
        check(count == expectedBytes) { "QA pinned file size changed during verification" }
        return hex(hash.digest())
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun nativeFlow(engine: Engine, prompt: String, probe: NativeProbe = NativeProbe(), derivedSystem: Boolean = false) = NativeTextGeneration.stream {
        // The original probe omits its malformed SYSTEM role. The derived
        // candidate has a verified metadata-only correction and uses the exact
        // production Basic instruction, with no native template override.
        val config = if (derivedSystem) ConversationConfig(
            systemInstruction = Contents.of(BasicChatPolicy.SYSTEM_INSTRUCTION),
            samplerConfig = SamplerConfig(topK = 40, topP = 0.95, temperature = 0.2),
            automaticToolCalling = false, maxOutputToken = OUTPUT_TOKENS,
            thinkingConfig = ThinkingConfig(enableThinking = false)) else ConversationConfig(
            samplerConfig = SamplerConfig(topK = 40, topP = 0.95, temperature = 0.2),
            automaticToolCalling = false, maxOutputToken = OUTPUT_TOKENS)
        val conversation = engine.createConversation(config)
        object : NativeTextSession {
            override fun start(callback: NativeTextCallback) {
                conversation.sendMessageAsync(prompt, object : MessageCallback {
                    override fun onMessage(message: Message) = callback.partial(message.contents.contents
                        .filterIsInstance<Content.Text>().joinToString("") { it.text })
                    override fun onDone() { probe.terminal.set(true); callback.complete() }
                    override fun onError(throwable: Throwable) { probe.terminal.set(true); callback.error(throwable) }
                })
            }
            override fun cancel() {
                probe.cancelRequests.incrementAndGet()
                probe.terminalBeforeCancel.set(probe.terminal.get())
                conversation.cancelProcess()
                probe.cancelCallReturned.set(true)
            }
            override fun close() { conversation.close(); probe.closed.set(true) }
        }
    }

    private suspend fun reply(engine: Engine, prompt: String, derivedSystem: Boolean = false): String = withTimeout(60_000) {
        val results = nativeFlow(engine, prompt, derivedSystem = derivedSystem).toList()
        check(results.none { it is ModelResponse.Error }) { "Smol native reply errors: ${results.filterIsInstance<ModelResponse.Error>()}" }
        results.filterIsInstance<ModelResponse.Complete>().lastOrNull()?.text.orEmpty().also {
            check(it.isNotBlank()) { "Smol native reply was empty" }
        }
    }

    private suspend fun cancelProbe(engine: Engine, derivedSystem: Boolean = false): JSONObject = coroutineScope {
        val firstPartial = CompletableDeferred<Unit>()
        val native = NativeProbe()
        val partial = StringBuilder()
        val request = launch {
            nativeFlow(engine, "List the numbers from 1 to 100, each with a short explanation.", native, derivedSystem).collect { response ->
                when (response) {
                    is ModelResponse.Partial -> if (response.text.isNotBlank()) {
                        if (partial.length < 512) partial.append(response.text.take(512 - partial.length))
                        firstPartial.complete(Unit)
                    }
                    is ModelResponse.Error -> error("Smol cancellation probe error: ${response.message}")
                    else -> Unit
                }
            }
        }
        var activeAtStop = false
        var stopAt = SystemClock.elapsedRealtime()
        try {
            withTimeout(30_000) { firstPartial.await() }
            activeAtStop = request.isActive && !native.terminal.get()
            stopAt = SystemClock.elapsedRealtime()
        } finally {
            // This waits for NativeTextGeneration's actual terminal callback
            // and close handshake; no active JNI handle is forcibly destroyed.
            request.cancelAndJoin()
        }
        val exercised = activeAtStop && native.cancelRequests.get() > 0 && !native.terminalBeforeCancel.get() &&
            native.cancelCallReturned.get() && native.terminal.get() && native.closed.get()
        JSONObject().put("active_before_stop_observed", activeAtStop)
            .put("native_cancel_requests", native.cancelRequests.get()).put("native_cancel_call_returned", native.cancelCallReturned.get())
            .put("terminal_observed_before_cancel_call", native.terminalBeforeCancel.get())
            .put("terminal_callback_observed", native.terminal.get())
            .put("session_closed_after_terminal", native.closed.get()).put("active_cancel_exercised", exercised)
            .put("stop_to_join_elapsed_ms", SystemClock.elapsedRealtime() - stopAt).put("synthetic_partial", partial.toString())
            .put("status", if (exercised) "active_cancel_call_returned_and_terminal_acknowledged" else "active_cancel_not_established_inspect_counters")
    }

    private class NativeProbe {
        val terminal = AtomicBoolean(false)
        val closed = AtomicBoolean(false)
        val cancelRequests = AtomicInteger(0)
        val cancelCallReturned = AtomicBoolean(false)
        val terminalBeforeCancel = AtomicBoolean(false)
    }

    private class LoadedEngine(val engine: Engine) : AutoCloseable {
        override fun close(): Unit { engine.close() }
    }

    private data class Sample(val atMs: Long, val totalBytes: Long, val availableBytes: Long,
        val lowMemory: Boolean, val thermal: Int, val pssKiB: Int, val rssKiB: Long, val hwmKiB: Long) {
        fun startRefusal(budget: Long): String? = when {
            totalBytes < MIN_TOTAL_BYTES -> "Android total RAM is below 3 GiB"
            availableBytes < START_FREE_BYTES -> "Android available RAM is below 2 GiB"
            else -> ongoingRefusal(budget)
        }
        fun ongoingRefusal(budget: Long): String? = when {
            lowMemory -> "Android lowMemory is true"
            thermal >= PowerManager.THERMAL_STATUS_MODERATE -> "Android thermal status is MODERATE or higher"
            availableBytes < RESERVE_BYTES -> "Android available RAM is below the 1 GiB reserve"
            rssKiB * 1024 > budget -> "Whole QA process RSS exceeds the derived budget"
            else -> null
        }
        fun json(stage: String) = JSONObject().put("phase", stage).put("elapsed_realtime_ms", atMs)
            .put("system_total_bytes", totalBytes).put("system_available_bytes", availableBytes)
            .put("android_low_memory", lowMemory).put("thermal_status", thermal)
            .put("whole_process_pss_KiB", pssKiB).put("whole_process_rss_KiB", rssKiB)
            .put("process_lifetime_hwm_KiB", hwmKiB)
    }

    private class MemoryWatchdog(private val context: Context, private val pid: Int,
        private val phase: AtomicReference<String>, private val breachFile: File, private val modelHash: String) : AutoCloseable {
        private val active = AtomicBoolean(false)
        private val terminationOwner = AtomicBoolean(false)
        private val terminationHold = CountDownLatch(1)
        private var thread: Thread? = null
        private var rssBudget = 0L
        private var count = 0
        private var peakPss = 0
        private var peakRss = 0L
        private var peakHwm = 0L
        private var minAvailable = Long.MAX_VALUE
        private var lastAt = 0L
        private var maxGap = 0L

        @Synchronized fun read(): Sample {
            val system = ActivityManager.MemoryInfo()
            checkNotNull(context.getSystemService(ActivityManager::class.java)).getMemoryInfo(system)
            val process = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
            val status = File("/proc/self/status").readLines()
            fun kib(name: String) = checkNotNull(status.firstOrNull { it.startsWith("$name:") }
                ?.substringAfter(':')?.trim()?.substringBefore(' ')?.toLongOrNull()) { "Missing /proc/self/status $name" }
            val sample = Sample(SystemClock.elapsedRealtime(), system.totalMem, system.availMem, system.lowMemory,
                checkNotNull(context.getSystemService(PowerManager::class.java)).currentThermalStatus,
                process.totalPss, kib("VmRSS"), kib("VmHWM"))
            count++
            peakPss = maxOf(peakPss, sample.pssKiB)
            peakRss = maxOf(peakRss, sample.rssKiB)
            peakHwm = maxOf(peakHwm, sample.hwmKiB)
            minAvailable = minOf(minAvailable, sample.availableBytes)
            if (lastAt != 0L) maxGap = maxOf(maxGap, sample.atMs - lastAt)
            lastAt = sample.atMs
            return sample
        }

        fun start(budget: Long): Unit {
            check(active.compareAndSet(false, true))
            rssBudget = budget
            thread = Thread({
                while (active.get()) {
                    try {
                        val cycleAt = SystemClock.elapsedRealtime()
                        val sample = read()
                        sample.ongoingRefusal(rssBudget)?.let { terminateSelf(it, sample) }
                        Thread.sleep((SAMPLE_MS - (SystemClock.elapsedRealtime() - cycleAt)).coerceAtLeast(1))
                    } catch (_: InterruptedException) {
                        if (active.get()) terminateSelf("Watchdog interrupted while armed", null)
                    } catch (error: Throwable) {
                        terminateSelf("Watchdog could not sample: ${error.javaClass.name}: ${error.message}", null)
                    }
                }
            }, "qa-smol135-memory-watchdog").apply { isDaemon = true; start() }
        }

        fun requireWithinBudget(): Unit {
            val sample = read()
            sample.ongoingRefusal(rssBudget)?.let { terminateSelf(it, sample) }
        }

        private fun terminateSelf(reason: String, sample: Sample?): Nothing {
            // Identity was checked before arming; recheck the actual current PID,
            // UID and process name. There is no shell kill or external PID input.
            requireQaSelf()
            check(Process.myPid() == pid)
            if (!terminationOwner.compareAndSet(false, true)) {
                // Only the owner writes the emergency file and kills the PID.
                // A simultaneous main-thread breach must not resume JNI or kill
                // that owner before its best-effort evidence write completes.
                while (true) {
                    try { terminationHold.await() }
                    catch (_: InterruptedException) { /* Wait for process termination. */ }
                }
            }
            runCatching {
                val breach = JSONObject().put("status", "watchdog_terminating_qa_process")
                    .put("reason", reason).put("package", Qa229DeviceGuard.PACKAGE).put("process_id", pid)
                    .put("phase", phase.get()).put("model_sha256", modelHash)
                    .put("requested_context_tokens", CONTEXT_TOKENS).put("runtime", "LiteRT-LM 0.16.1")
                    .put("whole_process_rss_budget_bytes", rssBudget).put("minimum_available_bytes", RESERVE_BYTES)
                    .put("sample", sample?.json(phase.get()) ?: JSONObject.NULL).put("memory_summary", summary())
                    .put("limitation", "Sampled self-termination, not OS hard containment; active native handle is not closed")
                breachFile.writeText(breach.toString(2))
                println("QA_SMOL135_WATCHDOG_PATH=${breachFile.absolutePath}")
                println("QA_SMOL135_WATCHDOG=$breach")
            }
            Process.killProcess(pid)
            // killProcess targets only this process. This fallback cannot release
            // or reuse an active native handle if signal delivery is delayed.
            kotlin.system.exitProcess(42)
        }

        @Synchronized fun summary() = JSONObject().put("sample_count", count).put("requested_interval_ms", SAMPLE_MS)
            .put("maximum_observed_sample_gap_ms", maxGap).put("sampled_whole_process_pss_peak_KiB", peakPss)
            .put("sampled_whole_process_rss_peak_KiB", peakRss).put("kernel_process_lifetime_hwm_KiB", peakHwm)
            .put("minimum_sampled_available_bytes", if (count == 0) JSONObject.NULL else minAvailable)
            .put("peak_note", "PSS/RSS peaks are sampled; VmHWM is kernel process-lifetime RSS high water, not native allocation attribution")

        override fun close(): Unit {
            active.set(false)
            thread?.interrupt()
            thread?.join(2000)
            check(thread?.isAlive != true) { "QA watchdog did not stop; do not run another profile in this process" }
        }
    }
}

private fun requireQaSelf(): Context = Qa229DeviceGuard.requireTarget().also { context ->
    check(Process.myUid() == context.applicationInfo.uid) { "Instrumentation is not running as the dedicated QA UID" }
    check(Application.getProcessName() == Qa229DeviceGuard.PACKAGE) { "Refusing to arm outside the dedicated QA default process" }
}
