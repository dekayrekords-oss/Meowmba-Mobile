package com.example.meowmba

import android.app.ActivityManager
import android.content.Context
import android.os.Debug
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.meowmba.core.agent.BasicChatPolicy
import com.example.meowmba.core.agent.BasicChatProvider
import com.example.meowmba.core.agent.BundledChatAssets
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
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
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Select exactly ONE method per instrumentation invocation, so VmHWM belongs to
 * that context profile's fresh process. No owner package, global memory pressure,
 * cloud provider, permission grant or production admission override is used.
 *
 * These measurements include the Android test runner and other target-process
 * overhead. A sampled PSS peak is not a guaranteed native allocation peak. The
 * OS/file cache is not reset; "cold" means no resident chat engine in this process.
 */
@RunWith(AndroidJUnit4::class)
class QaChatMemoryDeviceTest {
    companion object {
        private val profileHasRun = AtomicBoolean(false)
        private const val SAMPLE_MS = 250L
    }

    @Before fun requireDedicatedQaTarget() {
        Qa229DeviceGuard.requireTarget()
    }

    @Test fun cpuContext2048() = runBlocking { profile(contextTokens = 2048, inputBytes = 1400) }

    @Test fun cpuContext1024() = runBlocking { profile(contextTokens = 1024, inputBytes = 376) }

    private suspend fun profile(contextTokens: Int, inputBytes: Int) {
        val context = Qa229DeviceGuard.requireTarget()
        check(profileHasRun.compareAndSet(false, true)) {
            "Run each context method in a separate instrumentation invocation; do not compare a reused process's VmHWM."
        }
        check(inputBytes + BasicChatPolicy.INSTRUCTION_TEMPLATE_RESERVE + BasicChatPolicy.OUTPUT_TOKENS == contextTokens)
        val started = SystemClock.elapsedRealtime()
        val report = JSONObject()
            .put("package", context.packageName)
            .put("process_id", android.os.Process.myPid())
            .put("process_start_elapsed_realtime_ms", android.os.Process.getStartElapsedRealtime())
            .put("profile_context_tokens", contextTokens)
            .put("input_utf8_budget", inputBytes)
            .put("output_tokens", BasicChatPolicy.OUTPUT_TOKENS)
            .put("backend", "CPU")
            .put("model_file_bytes", BasicChatProvider.SPEC.byteCount)
            .put("model_sha256", BasicChatProvider.SPEC.sha256)
            .put("runtime", "LiteRT-LM 0.16.1")
            .put("sample_interval_ms", SAMPLE_MS)
            .put("scope", "Whole QA/test process; sampled PSS peak, kernel process-lifetime VmHWM; OS/file cache not reset")
            .put("production_guard_changed", false)
            .put("pressure_induced", false)
            .put("status", "started")
        val stages = JSONArray()
        val sampler = MemorySampler(context)
        sampler.start()
        try {
            assertFalse("Another QA chat generation is active", LocalInferenceRuntime.isGenerating)
            LocalInferenceRuntime.releaseIdle()
            assertFalse("An idle QA chat engine could not be released", LocalInferenceRuntime.isLoaded)
            checkAdmission(sampler.read(), resident = false, report = report, stages = stages, phase = "before_assets")
            val path = BundledChatAssets.prepare(context, BasicChatProvider.SPEC)
            check(path.length() == BasicChatProvider.SPEC.byteCount)
            checkAdmission(sampler.read(), resident = false, report = report, stages = stages, phase = "before_engine")
            val key = "qa-memory-cpu:$contextTokens:${path.absolutePath}"
            val nativeCache = File(context.cacheDir, "qa-qwen-memory-$contextTokens-$started").apply { mkdirs() }
            check(nativeCache.isDirectory)
            report.put("native_cache_directory", nativeCache.absolutePath)
                .put("native_cache_created_for_this_invocation", true)
            withTimeout(240_000) {
                withContext(LocalInferenceRuntime.dispatcher) {
                    LocalInferenceRuntime.models.withModel(key, {
                        // Recheck after the shared lease, as production does. JNI
                        // initialize itself is synchronous and not interruptible.
                        checkAdmission(sampler.read(), resident = false, report = report, stages = stages, phase = "leased_cold_admission")
                        val engine = Engine(EngineConfig(modelPath = path.absolutePath, backend = Backend.CPU(),
                            cacheDir = nativeCache.absolutePath, maxNumTokens = contextTokens))
                        val initializeAt = SystemClock.elapsedRealtime()
                        try {
                            engine.initialize()
                            report.put("engine_initialize_elapsed_ms", SystemClock.elapsedRealtime() - initializeAt)
                            QaLoadedEngine(engine)
                        } catch (error: Throwable) {
                            if (engine.isInitialized()) runCatching { engine.close() }
                            throw error
                        }
                    }) { loaded ->
                        checkAdmission(sampler.read(), resident = true, report = report, stages = stages, phase = "after_initialize")
                        val turns = JSONArray()
                        val questions = listOf("What is the capital of France? Reply in one short sentence.",
                            "What is two plus two? Reply briefly.")
                        for ((index, question) in questions.withIndex()) {
                            check(question.toByteArray(Charsets.UTF_8).size <= inputBytes)
                            checkAdmission(sampler.read(), resident = true, report = report, stages = stages, phase = "before_turn_$index")
                            val turnAt = SystemClock.elapsedRealtime()
                            val answer = reply(loaded.engine, question + "\n/no_think", sampler)
                            turns.put(JSONObject().put("question", question).put("answer", answer)
                                .put("elapsed_ms_including_test_overhead", SystemClock.elapsedRealtime() - turnAt))
                            report.put("turns", turns)
                            assertTrue("Native CPU answer was empty", answer.isNotBlank())
                            if (index == 0) assertTrue("Capital answer probe failed: $answer", answer.contains("Paris", ignoreCase = true))
                            else assertTrue("Arithmetic answer probe failed: $answer", answer.contains("4") || answer.contains("four", ignoreCase = true))
                            stages.put(sampler.read().json("after_turn_$index"))
                        }
                    }
                }
            }
            report.put("status", "reply_checks_passed")
        } catch (error: Throwable) {
            if (!report.optString("status").startsWith("skipped")) {
                report.put("status", "failed").put("failure_type", error.javaClass.name)
                    .put("failure_message", error.message ?: "")
            }
            throw error
        } finally {
            // Await lease-safe close. Native callback cancellation acknowledges
            // completion before the engine can be destroyed; never fake a stop.
            try {
                withContext(NonCancellable) {
                    LocalInferenceRuntime.releaseIdle()
                    report.put("engine_resident_after_release", LocalInferenceRuntime.isLoaded)
                    stages.put(sampler.read().json("after_engine_release"))
                }
            } finally {
                sampler.close()
                report.put("stages", stages).put("memory_summary", sampler.summary())
                    .put("profile_elapsed_ms", SystemClock.elapsedRealtime() - started)
                    .put("jni_timeout_limit", "Timeout cannot interrupt synchronous JNI initialization; cancellation waits for native acknowledgement")
                val folder = File(context.getExternalFilesDir(null) ?: context.filesDir, "qa-memory").apply { mkdirs() }
                val destination = File(folder, "context-$contextTokens-${System.currentTimeMillis()}.json")
                try {
                    destination.writeText(report.toString(2))
                    println("QA_CHAT_MEMORY_REPORT_PATH=" + destination.absolutePath)
                } catch (error: Exception) {
                    report.put("report_write_error", error.javaClass.name + ": " + error.message)
                    throw error
                } finally {
                    // Keep evidence in instrumentation stdout even when Android
                    // cannot persist the separate QA process's report file.
                    println("QA_CHAT_MEMORY_REPORT=" + report.toString())
                }
            }
        }
    }

    private fun checkAdmission(sample: MemorySample, resident: Boolean, report: JSONObject, stages: JSONArray, phase: String) {
        stages.put(sample.json(phase))
        if (!sample.allowed(resident)) {
            report.put("status", "skipped_admission").put("admission_phase", phase)
            assumeTrue("QA profile not run: preserved ${if (resident) "resident" else "cold"} memory/thermal guard refused at ${sample.availableBytes / 1048576} MiB", false)
        }
    }

    private suspend fun reply(engine: Engine, prompt: String, sampler: MemorySampler): String = coroutineScope {
        val generation = async {
            val config = ConversationConfig(systemInstruction = Contents.of(BasicChatPolicy.SYSTEM_INSTRUCTION),
                samplerConfig = SamplerConfig(topK = 40, topP = 0.95, temperature = 0.2),
                automaticToolCalling = false, maxOutputToken = BasicChatPolicy.OUTPUT_TOKENS,
                thinkingConfig = ThinkingConfig(enableThinking = false))
            NativeTextGeneration.stream {
                val conversation = engine.createConversation(config)
                object : NativeTextSession {
                    override fun start(callback: NativeTextCallback) {
                        conversation.sendMessageAsync(prompt, object : MessageCallback {
                            override fun onMessage(message: Message) = callback.partial(message.contents.contents
                                .filterIsInstance<Content.Text>().joinToString("") { it.text })
                            override fun onDone() = callback.complete()
                            override fun onError(throwable: Throwable) = callback.error(throwable)
                        })
                    }
                    override fun cancel() = conversation.cancelProcess()
                    override fun close() = conversation.close()
                }
            }.toList().also { results ->
                val errors = results.filterIsInstance<ModelResponse.Error>()
                check(errors.isEmpty()) { "Native CPU reply errors: $errors" }
            }.filterIsInstance<ModelResponse.Complete>().lastOrNull()?.text.orEmpty()
        }
        val pressureWatch = launch(Dispatchers.Default) {
            while (generation.isActive) {
                if (!sampler.read().allowed(resident = true)) {
                    generation.cancel(CancellationException("QA generation cancelled by preserved resident memory/thermal guard"))
                    break
                }
                delay(SAMPLE_MS)
            }
        }
        try { withTimeout(120_000) { generation.await() } }
        finally { pressureWatch.cancelAndJoin() }
    }

    private class QaLoadedEngine(val engine: Engine) : AutoCloseable {
        override fun close() = engine.close()
    }

    private data class MemorySample(val elapsedMs: Long, val totalBytes: Long, val availableBytes: Long,
        val lowMemory: Boolean, val thermalStatus: Int, val pssKiB: Int, val rssKiB: Long?, val hwmKiB: Long?) {
        fun allowed(resident: Boolean) = BasicChatPolicy.allowMemory(totalBytes, availableBytes, lowMemory, resident) &&
            thermalStatus < PowerManager.THERMAL_STATUS_MODERATE
        fun json(phase: String) = JSONObject().put("phase", phase).put("elapsed_realtime_ms", elapsedMs)
            .put("system_total_bytes", totalBytes).put("system_available_bytes", availableBytes)
            .put("android_low_memory", lowMemory).put("thermal_status", thermalStatus).put("process_pss_KiB", pssKiB)
            .put("process_rss_KiB", rssKiB ?: JSONObject.NULL).put("process_lifetime_hwm_KiB", hwmKiB ?: JSONObject.NULL)
    }

    private class MemorySampler(private val context: Context) : AutoCloseable {
        private val active = AtomicBoolean(false)
        private var thread: Thread? = null
        private var count = 0
        private var peakPss = 0
        private var peakRss = 0L
        private var minAvailable = Long.MAX_VALUE
        private var lowMemorySeen = false
        private var samplingError: String? = null

        @Synchronized fun read(): MemorySample {
            val system = ActivityManager.MemoryInfo()
            checkNotNull(context.getSystemService(ActivityManager::class.java)).getMemoryInfo(system)
            val process = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
            val status = File("/proc/self/status").readLines()
            fun kib(name: String) = status.firstOrNull { it.startsWith(name + ":") }
                ?.substringAfter(':')?.trim()?.substringBefore(' ')?.toLongOrNull()
            val sample = MemorySample(SystemClock.elapsedRealtime(), system.totalMem, system.availMem, system.lowMemory,
                checkNotNull(context.getSystemService(PowerManager::class.java)).currentThermalStatus, process.totalPss, kib("VmRSS"), kib("VmHWM"))
            count++
            peakPss = maxOf(peakPss, sample.pssKiB)
            peakRss = maxOf(peakRss, sample.rssKiB ?: 0L)
            minAvailable = minOf(minAvailable, sample.availableBytes)
            lowMemorySeen = lowMemorySeen || sample.lowMemory
            return sample
        }

        fun start() {
            check(active.compareAndSet(false, true))
            thread = Thread({
                while (active.get()) {
                    try { read(); Thread.sleep(SAMPLE_MS) }
                    catch (_: InterruptedException) { break }
                    catch (error: Exception) { synchronized(this) { samplingError = error.javaClass.name + ": " + error.message }; break }
                }
            }, "qa-memory-sampler").apply { isDaemon = true; start() }
        }

        @Synchronized fun summary() = JSONObject().put("samples", count).put("sampled_process_pss_peak_KiB", peakPss)
            .put("sampled_process_rss_peak_KiB", peakRss).put("minimum_sampled_available_bytes", if (count == 0) JSONObject.NULL else minAvailable)
            .put("android_low_memory_observed", lowMemorySeen).put("sampling_error", samplingError ?: JSONObject.NULL)

        override fun close() {
            active.set(false)
            thread?.interrupt()
            thread?.join(2000)
            check(thread?.isAlive != true) { "QA memory sampler did not stop" }
        }
    }
}
