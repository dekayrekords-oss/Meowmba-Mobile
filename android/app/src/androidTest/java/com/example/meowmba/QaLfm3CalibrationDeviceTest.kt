package com.example.meowmba

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.meowmba.core.agent.BasicChatPolicy
import com.example.meowmba.core.agent.Lfm3PublicText
import com.example.meowmba.core.agent.Lfm3Utf8
import com.example.meowmba.core.agent.bundles.Lfm3BundleSources
import com.example.meowmba.core.agent.BasicChatProvider
import com.example.meowmba.core.agent.Lfm3Native
import com.example.meowmba.core.agent.Lfm3QaChat
import com.example.meowmba.core.agent.LocalInferenceCancellation
import com.example.meowmba.core.agent.LocalInferenceRuntime
import com.example.meowmba.core.agent.ModelResponse
import com.example.meowmba.core.agent.bundles.Lfm3BundleRegistry
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Synthetic QA fixture. Run alone with the plain
 * Application AuditAcceptanceRunner. No Activity/ViewModel/Room/preferences,
 * external download, credentials, permission grant or owner conversation read.
 * Memory sampling is not an OS allocation cap; bursts/LMK can precede sampling.
 */
@RunWith(AndroidJUnit4::class)
class QaLfm3CalibrationDeviceTest {
    companion object {
        private const val MIB = 1024L * 1024
        private const val COLD_FREE = 3072L * MIB
        private const val CPU_THREADS = 2
        private const val COOL_TIMEOUT_MS = 60_000L
        private const val PSS_INTERVAL_MS = 2_000L
        private const val RESERVE = 900L * MIB
        private const val MAX_RSS = 3072L * MIB
        private const val TURN_TIMEOUT_MS = 120_000L
        private const val ACK_TIMEOUT_MS = 15_000L
        private const val PROFILE_TIMEOUT_MS = 600_000L
        private val ran = AtomicBoolean(false)
        private const val SUMMARY_PROMPT = "Summarize in one sentence: Ava watered the basil before leaving. Ben watered it again at noon. The soil became too wet, so they agreed to check it before watering next time."
        private val SUMMARY_HISTORY = listOf(
            "user" to "Return only valid JSON: an object with exactly one key count and integer value 3.",
            "assistant" to "{\n  \"count\": 3\n}",
            "user" to "Use only this note: Riko's bag is amber. Sela's bag is green. What color is Riko's bag? Reply with only the color.",
            "assistant" to "amber",
        )
    }

    /** Experimental measurement, not a change to product admission. The first
     * floor is a stated engineering heuristic: one full mapped weights file,
     * the existing 900 MiB reserve, and 256 MiB unmeasured native margin. It is
     * not an OS-enforced allocation limit or a claim of safe supported RAM. */
    @Test fun directNativeContextCalibration(): Unit = runBlocking { runDirectProfile(summaryDiagnosis = false) }

    /** One direct replay of the failed summary with exact synthetic resident
     * history. This diagnoses native termination, not BasicChatProvider quality. */
    @Test fun directSummaryFailureDiagnosis(): Unit = runBlocking { runDirectProfile(summaryDiagnosis = true) }

    private suspend fun runDirectProfile(summaryDiagnosis: Boolean) {
        val profile = if (summaryDiagnosis) "direct_native_summary_failure_diagnosis" else "direct_native_context_calibration"
        val cpuThreads = if (summaryDiagnosis) 4 else CPU_THREADS
        val outputTokens = if (summaryDiagnosis) 192 else 64
        val contextSizes = if (summaryDiagnosis) listOf(2048) else listOf(1024, 2048)
        val context = Qa229DeviceGuard.requireTarget()
        check(context.applicationContext.javaClass == Application::class.java)
        check(BuildConfig.QA_LFM3_CHAT && BuildConfig.QA_LFM3_COLD_FREE_BYTES == COLD_FREE)
        check(ran.compareAndSet(false, true))
        assumeTrue("Another QA generation is active; leave it untouched", !LocalInferenceRuntime.isGenerating)
        val root = checkNotNull(context.getExternalFilesDir(null))
        // Same validated UUID/path protocol as the normal driver. Report scope
        // and selector must be recorded separately; this is not provider/UI QA.
        val folder = File(root, "qa-lfm3-text-${UUID.randomUUID()}")
        check(folder.canonicalFile.parentFile == root.canonicalFile && folder.mkdir())
        val output = File(folder, "report.json")
        val rows = JSONArray()
        val cooling = JSONArray()
        val direct = DirectState()
        val monitor = Monitor(context, folder, checkNotNull(currentCoroutineContext()[Job]), direct::cancel)
        val report = JSONObject().put("status", "started").put("profile", profile)
            .put("package", context.packageName).put("pid", Process.myPid()).put("uid", Process.myUid())
            .put("scope", "Direct native bridge in plain QA Application; not BasicChatProvider or normal UI acceptance")
            .put("model_repository", Lfm3BundleRegistry.TEXT.repository).put("model_revision", Lfm3BundleRegistry.TEXT.revision)
            .put("model_sha256", Lfm3BundleRegistry.TEXT.model.sha256).put("runtime_commit", Lfm3BundleRegistry.TEXT.runtime.commit)
            .put("cpu_threads", cpuThreads).put("output_tokens", outputTokens).put("product_cold_guard_unchanged_bytes", COLD_FREE)
            .put("reserve_bytes", RESERVE).put("whole_process_rss_watchdog_bytes", MAX_RSS)
            .put("engineering_margin_bytes", if (summaryDiagnosis) JSONObject.NULL else 256 * MIB)
            .put("measurement_limits", "Sampled watchdog cannot enforce allocation cap; mmap/caches are not flushed; native cold open has no published handle to cancel before return")
            .put("owner_data_read", false).put("settings_or_permissions_changed", false).put("network_or_cloud_called_by_fixture", false)
            .put("integrated_provider_acceptance", "Not run by this method")
            .put("summary_diagnostic_only", summaryDiagnosis)
            .put("synthetic_history_replay", if (summaryDiagnosis) "Exact last two completed format_json and grounded_fact pairs; no earlier inference or owner history" else "None")
        fun persist() { report.put("contexts", rows).put("intentional_cooling_checks", cooling).put("memory_summary", monitor.summary()); output.writeText(report.toString(2)) }
        var failure: Throwable? = null
        var cleanupFailure: Throwable? = null
        persist()
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("QA_LFM3_PID", Process.myPid().toString()); putString("QA_LFM3_UID", Process.myUid().toString())
            putString("QA_LFM3_START_TICKS", File("/proc/self/stat").readText().substringAfterLast(") ").trim().split(' ')[19])
            putString("QA_LFM3_REPORT_PATH", output.absolutePath)
        })
        try {
            release(monitor)
            val beforePreparation = monitor.read()
            report.put("before_bundle_preparation", beforePreparation)
            assumeTrue("No initial safety reserve or temperature budget", !beforePreparation.getBoolean("low_memory") &&
                beforePreparation.getLong("available_bytes") >= (if (summaryDiagnosis) COLD_FREE else RESERVE) &&
                (!summaryDiagnosis || beforePreparation.getLong("total_bytes") >= 3L * 1024 * MIB) &&
                beforePreparation.getInt("thermal_status") < PowerManager.THERMAL_STATUS_MODERATE)
            monitor.start()
            monitor.phase("verify_packaged_bundle", 120_000)
            val bundle = LocalInferenceRuntime.withReleasedBundleFiles {
                val store = Lfm3QaChat.store(context)
                store.verified(Lfm3BundleRegistry.TEXT) ?: store.install(Lfm3BundleRegistry.TEXT,
                    Lfm3BundleSources.bundledAssets(context, Lfm3BundleRegistry.TEXT, "lfm3/text"))
            }
            report.put("phone_bundle_integrity_verified", true)
            val baseline = monitor.read()
            report.put("baseline_after_verification", baseline)
            persist()
            val firstFloor = Lfm3BundleRegistry.TEXT.model.bytes + RESERVE + 256 * MIB
            var observed1024Increment = 0L
            withTimeout(360_000) {
                for (ctx in contextSizes) {
                    release(monitor)
                    awaitCool(monitor, "ctx${ctx}_before_open", cooling, ::persist,
                        maximumThermalStatus = if (summaryDiagnosis) PowerManager.THERMAL_STATUS_NONE else PowerManager.THERMAL_STATUS_LIGHT)
                    val before = monitor.read()
                    // The context-upgrade margin includes 256 MiB observed-load
                    // uncertainty plus 256 MiB for the unmeasured context step.
                    val required = if (summaryDiagnosis) COLD_FREE else if (ctx == 1024) firstFloor else maxOf(firstFloor,
                        observed1024Increment + RESERVE + 512 * MIB)
                    val entry = JSONObject().put("context_tokens", ctx).put("before", before)
                        .put("experimental_admission_bytes", required)
                        .put("admission_derivation", if (summaryDiagnosis) "unchanged_product_3072MiB_cold_guard"
                            else if (ctx == 1024) "weights_file_plus_900MiB_reserve_plus_256MiB_unmeasured_margin"
                            else "max(initial_floor, observed_1024_increment_plus_900MiB_reserve_plus_512MiB_context_and_uncertainty_margin)")
                    rows.put(entry); persist()
                    if (before.getBoolean("low_memory") || before.getLong("available_bytes") < required ||
                        before.getLong("rss_bytes") > MAX_RSS || before.getInt("thermal_status") >= PowerManager.THERMAL_STATUS_MODERATE ||
                        (summaryDiagnosis && (before.getInt("thermal_status") != PowerManager.THERMAL_STATUS_NONE ||
                            before.getLong("total_bytes") < 3L * 1024 * MIB))) {
                        entry.put("status", "experimental_admission_refused_before_open")
                        report.put("status", if (summaryDiagnosis) "summary_diagnostic_admission_refused"
                            else if (ctx == 1024) "calibration_admission_refused" else "only_1024_measured_2048_admission_refused")
                        persist(); break
                    }
                    val candidate = DirectEngine(direct, cpuThreads)
                    val answers = JSONArray()
                    val stagePrefix = "ctx${ctx}_"
                    withContext(LocalInferenceRuntime.dispatcher) { LocalInferenceRuntime.models.withModelSuspending(
                        key = "lfm3-calibration:${Lfm3BundleRegistry.TEXT.fingerprint}:ctx$ctx:cpu$cpuThreads",
                        canReuse = { _: DirectEngine -> false },
                        create = {
                            currentCoroutineContext().ensureActive()
                            monitor.phase(stagePrefix + "open", 60_000)
                            // Candidate/ownership fields are allocated before
                            // nativeOpen; no suspension after handle publication.
                            candidate.initialize(bundle.modelFile.path, ctx)
                            candidate
                        },
                    ) { engine ->
                        val prompts = if (summaryDiagnosis) listOf(SUMMARY_PROMPT) else listOf(
                            "What is two plus two? Reply with only the number.",
                            "Use only this handover. Mira owns the release package. Jules owns the icons; icons are done. " +
                                "The package cannot be installed until checksum review is complete. The checksum review is not complete. " +
                                "The Wi-Fi test is optional and must not delay the package. Report the release owner and the one current blocker. " +
                                "Return only JSON with exactly two string keys: owner and blocked_by. Do not claim you changed or installed anything.",
                        )
                        for ((index, prompt) in prompts.withIndex()) {
                            if (index > 0) awaitCool(monitor, stagePrefix + "between_turns", cooling, ::persist)
                            monitor.phase(stagePrefix + "turn$index", if (summaryDiagnosis) TURN_TIMEOUT_MS else 60_000)
                            val answer = directAnswer(engine, direct, prompt, outputTokens,
                                history = if (summaryDiagnosis) SUMMARY_HISTORY else emptyList(),
                                allowEmptyDiagnostic = summaryDiagnosis)
                            val quality = if (summaryDiagnosis) false else if (index == 0) answer.optString("answer").trim() == "4" else runCatching {
                                val obj = JSONObject(answer.getString("answer"))
                                val blocker = obj.getString("blocked_by").lowercase()
                                obj.length() == 2 && obj.getString("owner") == "Mira" &&
                                    blocker.contains("checksum") && blocker.contains("review")
                            }.getOrDefault(false)
                            answer.put("id", if (summaryDiagnosis) "summary_failure_replay" else if (index == 0) "arithmetic" else "grounded_release_constraint")
                                .put("automatic_quality_pass", if (summaryDiagnosis) JSONObject.NULL else quality)
                                .put("quality_scope", if (summaryDiagnosis) "Termination metadata observation only; empty output is not a functional pass"
                                    else "Small synthetic checks only, not broad assistant-quality acceptance")
                            answers.put(answer); entry.put("turns", answers); persist()
                            monitor.requireHealthy()
                        }
                    }
                    }
                    monitor.sampleNow()
                    val measured = monitor.measurements(stagePrefix)
                    val increment = (measured.getLong("peak_rss_bytes") - before.getLong("rss_bytes")).coerceAtLeast(0)
                    entry.put("memory_summary", measured).put("incremental_peak_rss_bytes", increment).put("status", "measured")
                    if (ctx == 1024) observed1024Increment = increment
                    release(monitor)
                    entry.put("after_release", monitor.read()).put("native_after_release", JSONObject(Lfm3Native.diagnostics()))
                    if (summaryDiagnosis) report.put("status", "summary_diagnostic_observed")
                        .put("functional_acceptance_passed", false)
                    else if (ctx == 2048) report.put("status", "both_contexts_measured_product_policy_unchanged")
                    persist()
                }
            }
        } catch (error: Throwable) {
            failure = error
            val kind = when (error) {
                is CoolingAdmissionRefused -> "cooling_admission_refused"
                is OutOfMemoryError -> "actual_out_of_memory_error"
                is CancellationException -> if (monitor.stopReason.get() != null) "watchdog_cancelled" else "cancelled_or_timeout"
                is org.junit.AssumptionViolatedException -> "initial_safety_admission_refused"
                else -> "native_calibration_failed"
            }
            report.put("status", kind).put("failure_type", error.javaClass.name).put("failure_message", error.message)
        } finally {
            try { withContext(NonCancellable) { direct.cancel(); release(monitor) } }
            catch (error: Throwable) { cleanupFailure = error; failure?.addSuppressed(error) }
            try { monitor.close() } catch (error: Throwable) { cleanupFailure = error; failure?.addSuppressed(error) }
            runCatching {
                report.put("after_cleanup", monitor.read()).put("native_after_cleanup", JSONObject(Lfm3Native.diagnostics()))
                    .put("memory_samples", monitor.samples())
                cleanupFailure?.let { report.put("cleanup_failure", it.javaClass.name + ": " + it.message) }
                persist()
                InstrumentationRegistry.getInstrumentation().addResults(Bundle().apply {
                    putString("QA_LFM3_TEXT", JSONObject().put("report_path", output.absolutePath).put("status", report.optString("status"))
                        .put("profile", profile).put("cleanup_failed", cleanupFailure != null).toString())
                })
                println("QA_LFM3_TEXT_REPORT_PATH=${output.absolutePath}")
            }.onFailure { if (failure == null) failure = it else failure?.addSuppressed(it) }
        }
        failure?.let { throw it }; cleanupFailure?.let { throw it }
    }

    private class CoolingAdmissionRefused(maximumThermalStatus: Int = PowerManager.THERMAL_STATUS_LIGHT) :
        IllegalStateException("Thermal ${if (maximumThermalStatus == PowerManager.THERMAL_STATUS_NONE) "NONE" else "LIGHT or lower"} did not stabilize within the bounded cooling interval; no further model operation started")

    /** Intentional idle time is reported separately from native timings. The
     * existing sampler still cancels immediately at MODERATE or low memory. */
    private suspend fun awaitCool(monitor: Monitor, label: String, checks: JSONArray, persist: () -> Unit,
        maximumThermalStatus: Int = PowerManager.THERMAL_STATUS_LIGHT) {
        val started = SystemClock.elapsedRealtime()
        monitor.phase("cool_" + label, COOL_TIMEOUT_MS + 2_000L)
        val check = JSONObject().put("stage", label).put("timeout_ms", COOL_TIMEOUT_MS)
            .put("maximum_start_thermal_status", maximumThermalStatus).put("stable_samples_required", 3)
            .put("sample_interval_ms", 2_000).put("status", "waiting")
        val samples = JSONArray(); check.put("samples", samples); checks.put(check); persist()
        try {
            withTimeout(COOL_TIMEOUT_MS) {
                var stable = 0
                while (true) {
                    currentCoroutineContext().ensureActive(); monitor.requireHealthy()
                    val row = monitor.read(); samples.put(row)
                    stable = if (row.getInt("thermal_status") <= maximumThermalStatus) stable + 1 else 0
                    check.put("elapsed_ms", SystemClock.elapsedRealtime() - started).put("consecutive_light_or_lower", stable)
                        .put("consecutive_at_or_below_maximum", stable)
                    if (stable >= 3) {
                        check.put("status", if (maximumThermalStatus == PowerManager.THERMAL_STATUS_NONE) "stable_none" else "stable_light_or_lower")
                        persist(); return@withTimeout
                    }
                    persist(); delay(2_000)
                }
            }
        } catch (_: TimeoutCancellationException) {
            check.put("status", "cooling_admission_refused").put("elapsed_ms", SystemClock.elapsedRealtime() - started)
            persist(); throw CoolingAdmissionRefused(maximumThermalStatus)
        }
    }

    private class DirectState {
        val handle = AtomicLong()
        val generation = AtomicLong()
        fun cancel() { val h = handle.get(); val g = generation.get(); if (h != 0L && g > 0) runCatching { Lfm3Native.cancel(h, g) } }
    }
    private class DirectEngine(private val state: DirectState, private val threads: Int = CPU_THREADS) : AutoCloseable {
        var handle = 0L
        fun initialize(path: String, context: Int) { handle = Lfm3Native.open(path, context, threads); state.handle.set(handle) }
        override fun close() {
            if (handle != 0L) { Lfm3Native.close(handle); state.handle.compareAndSet(handle, 0); state.generation.set(0); handle = 0 }
        }
    }
    private suspend fun directAnswer(engine: DirectEngine, state: DirectState, prompt: String,
        outputTokens: Int = 64, history: List<Pair<String, String>> = emptyList(),
        allowEmptyDiagnostic: Boolean = false): JSONObject {
        val generation = directGenerations.incrementAndGet()
        state.generation.set(generation)
        suspend fun <T> call(body: () -> T): T = suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { state.cancel() }
            if (continuation.isActive) try { continuation.resume(body()) }
            catch (error: Throwable) { if (continuation.isActive) continuation.resumeWithException(error) }
        }
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", BasicChatPolicy.SYSTEM_INSTRUCTION))
        history.forEach { (role, text) -> messages.put(JSONObject().put("role", role).put("content", text)) }
        messages.put(JSONObject().put("role", "user").put("content", prompt))
        val started = SystemClock.elapsedRealtime()
        call { Lfm3Native.begin(engine.handle, messages.toString(), outputTokens, generation) }
        val filter = Lfm3PublicText(JSONObject(Lfm3Native.diagnostics(engine.handle)).optBoolean("reasoning_prefix_open", false))
        val utf8 = Lfm3Utf8()
        var firstMs: Long? = null
        while (!filter.stopped) {
            currentCoroutineContext().ensureActive()
            val piece = call { Lfm3Native.next(engine.handle, generation) } ?: break
            val delta = filter.append(utf8.append(piece))
            if (delta.isNotEmpty() && firstMs == null) firstMs = SystemClock.elapsedRealtime() - started
        }
        // Snapshot termination before cancel/empty validation can overwrite it.
        // No private bytes are retained; only channel state and numeric counters.
        val metrics = JSONObject(Lfm3Native.diagnostics(engine.handle))
        check(metrics.optLong("generation_id", -1L) == generation) { "Native diagnostic generation mismatch" }
        metrics.put("managed_generation_id", generation).put("diagnostics_generation_matches", true)
            .put("private_channel_open", filter.privateChannelOpen).put("filter_private_open", filter.privateChannelOpen)
            .put("filter_stopped", filter.stopped).put("public_text_chars", filter.text.length)
            .put("public_utf8_bytes", filter.text.toByteArray(Charsets.UTF_8).size)
            .put("requested_output_tokens", outputTokens)
        if (filter.stopped) state.cancel()
        utf8.finish()
        val answer = filter.finish().trim()
        if (!allowEmptyDiagnostic) check(answer.isNotEmpty()) { "Direct native probe produced no public text" }
        return JSONObject().put("answer", answer).put("first_public_ms", firstMs ?: JSONObject.NULL)
            .put("empty_public_answer", answer.isEmpty()).put("diagnostic_only", allowEmptyDiagnostic)
            .put("elapsed_ms", SystemClock.elapsedRealtime() - started).put("native_metrics", metrics)
    }
    private val directGenerations = AtomicLong(1)

    private suspend fun release(monitor: Monitor) {
        monitor.phase("await_native_release", ACK_TIMEOUT_MS)
        monitor.expectAck()
        var acknowledged = false
        try { withTimeout(ACK_TIMEOUT_MS) {
            if (LocalInferenceRuntime.isGenerating) Lfm3QaChat.cancelActive()
            while (LocalInferenceRuntime.isGenerating) delay(25)
            LocalInferenceRuntime.releaseIdle()
            assertFalse("Native pool remained loaded after release acknowledgement", LocalInferenceRuntime.isLoaded)
            assertEquals("Native handle survived release", 0, JSONObject(Lfm3Native.diagnostics()).getInt("live_handles"))
            acknowledged = true
        } } finally { if (acknowledged) monitor.acknowledged() }
    }

    private class Monitor(private val context: Context, private val folder: File, private val profileJob: Job, private val externalCancel: () -> Unit = {}) : AutoCloseable {
        val signal = AtomicReference<LocalInferenceCancellation?>()
        val stopReason = AtomicReference<String?>()
        private val running = AtomicBoolean(false)
        private val phase = AtomicReference("setup")
        private val phaseDeadline = AtomicLong()
        private val ackDeadline = AtomicLong()
        private val pid = Process.myPid()
        private val uid = Process.myUid()
        private val startTicks = selfStartTicks()
        private val lock = Any()
        private val rows = mutableListOf<JSONObject>()
        // Debug.getMemoryInfo walks process mappings and may perturb this
        // diagnostic workload. Cache it; RSS/available/thermal still target the
        // existing 125 ms loop. A refresh can delay one safety sample, so this
        // remains sampled supervision, never an OS-enforced allocation cap.
        private data class PssSnapshot(val id: Long, val completedAt: Long, val sourcePhase: String,
            val wallMs: Long, val cpuNanos: Long, val resident: Long, val total: Long,
            val swapPss: Long, val rawSwap: Long?)
        private val pssLock = Any()
        private var pssSequence = 0L
        private var cachedPss: PssSnapshot? = null

        private fun pssSnapshot(): PssSnapshot = synchronized(pssLock) {
            val now = SystemClock.elapsedRealtime()
            val old = cachedPss
            if (old != null && now - old.completedAt < PSS_INTERVAL_MS) return@synchronized old
            val sourcePhase = phase.get()
            val cpuStart = Debug.threadCpuTimeNanos()
            val info = Debug.MemoryInfo().also(Debug::getMemoryInfo)
            val end = SystemClock.elapsedRealtime()
            PssSnapshot(++pssSequence, end, sourcePhase, end - now,
                (Debug.threadCpuTimeNanos() - cpuStart).coerceAtLeast(0),
                (info.dalvikPss.toLong() + info.nativePss + info.otherPss) * 1024,
                info.totalPss.toLong() * 1024,
                (info.totalPss.toLong() - info.dalvikPss - info.nativePss - info.otherPss).coerceAtLeast(0) * 1024,
                info.getMemoryStat("summary.total-swap")?.toLongOrNull()?.times(1024)).also { cachedPss = it }
        }

        private var peakRss = 0L; private var peakHwm = 0L; private var peakPss = 0L; private var minAvailable = Long.MAX_VALUE
        private var peakHandles = 0; private var peakSlots = 0
        private var worker: Thread? = null
        private val profileDeadline = SystemClock.elapsedRealtime() + PROFILE_TIMEOUT_MS

        fun phase(value: String, deadlineMs: Long) { phase.set(value); phaseDeadline.set(SystemClock.elapsedRealtime() + deadlineMs) }
        fun expectAck() { ackDeadline.set(SystemClock.elapsedRealtime() + ACK_TIMEOUT_MS) }
        fun acknowledged() { ackDeadline.set(0); phaseDeadline.set(0) }

        fun read(): JSONObject {
            val readAt = SystemClock.elapsedRealtime()
            val cpuAt = Debug.threadCpuTimeNanos()
            val memory = ActivityManager.MemoryInfo()
            checkNotNull(context.getSystemService(ActivityManager::class.java)).getMemoryInfo(memory)
            val lines = File("/proc/self/status").useLines { it.filter { line -> line.startsWith("VmRSS:") || line.startsWith("VmHWM:") }.toList() }
            fun value(name: String) = lines.single { it.startsWith(name) }.substringAfter(':').trim().substringBefore(' ').toLong() * 1024
            val pss = pssSnapshot()
            return JSONObject().put("elapsed_realtime_ms", SystemClock.elapsedRealtime()).put("phase", phase.get())
                .put("available_bytes", memory.availMem).put("total_bytes", memory.totalMem).put("low_memory", memory.lowMemory)
                .put("rss_bytes", value("VmRSS:")).put("hwm_bytes", value("VmHWM:"))
                .put("resident_pss_bytes", pss.resident)
                .put("total_pss_reported_including_swap_pss_bytes", pss.total)
                .put("swap_pss_bytes", pss.swapPss).put("raw_swap_bytes", pss.rawSwap ?: JSONObject.NULL)
                .put("pss_sample_id", pss.id).put("pss_sampled_at_ms", pss.completedAt)
                .put("pss_source_phase", pss.sourcePhase).put("pss_age_ms", (SystemClock.elapsedRealtime() - pss.completedAt).coerceAtLeast(0))
                .put("pss_target_interval_ms", PSS_INTERVAL_MS).put("pss_read_wall_ms", pss.wallMs)
                .put("pss_read_thread_cpu_nanos", pss.cpuNanos)
                .put("thermal_status", checkNotNull(context.getSystemService(PowerManager::class.java)).currentThermalStatus)
                .put("safety_read_wall_ms", SystemClock.elapsedRealtime() - readAt)
                .put("safety_read_thread_cpu_nanos", (Debug.threadCpuTimeNanos() - cpuAt).coerceAtLeast(0))
        }

        fun start() {
            check(running.compareAndSet(false, true))
            worker = Thread({
                var lastWrite = 0L
                while (running.get()) {
                    try {
                        val row = read()
                        val native = JSONObject(Lfm3Native.diagnostics())
                        val handles = native.getInt("live_handles")
                        val slots = handles + if (native.optBoolean("opening", false)) 1 else 0
                        row.put("native_live_handles", handles).put("native_model_slots", slots)
                        synchronized(lock) {
                            check(rows.size < 6000) { "Bounded sampler row limit exceeded" }
                            rows += row
                            peakRss = maxOf(peakRss, row.getLong("rss_bytes")); peakHwm = maxOf(peakHwm, row.getLong("hwm_bytes"))
                            peakPss = maxOf(peakPss, row.getLong("resident_pss_bytes")); minAvailable = minOf(minAvailable, row.getLong("available_bytes"))
                            peakHandles = maxOf(peakHandles, handles); peakSlots = maxOf(peakSlots, slots)
                        }
                        val now = SystemClock.elapsedRealtime()
                        val reason = when {
                            row.getBoolean("low_memory") || row.getLong("available_bytes") < RESERVE -> "system_memory_reserve"
                            row.getLong("rss_bytes") > MAX_RSS -> "whole_process_rss_budget"
                            row.getInt("thermal_status") >= PowerManager.THERMAL_STATUS_MODERATE -> "thermal_guard"
                            slots > 1 -> "multiple_model_bundles"
                            now > profileDeadline -> "profile_deadline"
                            phaseDeadline.get() > 0 && now > phaseDeadline.get() -> "phase_deadline"
                            else -> null
                        }
                        if (reason != null && stopReason.compareAndSet(null, reason)) {
                            expectAck(); signal.get()?.requestStop(); externalCancel(); Lfm3QaChat.cancelActive()
                            profileJob.cancel(CancellationException("QA safety watchdog: $reason"))
                        }
                        // Cancellation may race nativeBegin's generation publication.
                        // Reapply the exact same generation while awaiting ACK;
                        // never target a later generation/handle.
                        if (ackDeadline.get() > 0) externalCancel()
                        if (now - lastWrite >= 2000 || reason != null) { persistWatchdog(); lastWrite = now }
                        if (ackDeadline.get() > 0 && now > ackDeadline.get() &&
                            (LocalInferenceRuntime.isGenerating || handles > 0 || native.optBoolean("opening", false))) {
                            persistWatchdog()
                            check(verifiedSelf()) { "Refusing termination without exact QA process identity" }
                            println("QA_LFM3_SELF_TERMINATION=native_ack_timeout")
                            Process.killProcess(pid)
                        }
                        Thread.sleep(125)
                    } catch (_: InterruptedException) { break }
                    catch (error: Throwable) {
                        stopReason.compareAndSet(null, "sampler_failure:${error.javaClass.simpleName}")
                        if (ackDeadline.get() == 0L) expectAck()
                        signal.get()?.requestStop(); externalCancel(); Lfm3QaChat.cancelActive()
                        profileJob.cancel(CancellationException("QA memory sampler failed"))
                        runCatching { persistWatchdog() }
                        // Sampling failure cannot disable cancellation-ACK
                        // supervision while a blocking JNI call still owns work.
                        while (running.get() && nativePending()) {
                            externalCancel()
                            if (SystemClock.elapsedRealtime() > ackDeadline.get()) terminateVerifiedSelf()
                            try { Thread.sleep(125) } catch (_: InterruptedException) { /* close still verifies ACK */ }
                        }
                        break
                    }
                }
            }, "qa-lfm3-memory").apply { isDaemon = true; start() }
        }

        private fun verifiedSelf(): Boolean = context.packageName == Qa229DeviceGuard.PACKAGE &&
            context.applicationInfo.uid == uid && Process.myUid() == uid && Process.myPid() == pid &&
            Application.getProcessName() == Qa229DeviceGuard.PACKAGE && selfStartTicks() == startTicks

        private fun selfStartTicks(): String {
            val stat = File("/proc/self/stat").bufferedReader().use { it.readLine() }
            check(stat.length < 8192)
            return stat.substringAfterLast(") ").split(' ')[19]
        }

        private fun persistWatchdog() = File(folder, "watchdog.json").writeText(summary().toString(2))
        private fun nativePending(): Boolean {
            if (LocalInferenceRuntime.isGenerating || LocalInferenceRuntime.isLoaded) return true
            return runCatching { JSONObject(Lfm3Native.diagnostics()).let {
                it.getInt("live_handles") > 0 || it.optBoolean("opening", false)
            } }.getOrDefault(false)
        }
        private fun terminateVerifiedSelf(): Nothing {
            runCatching { persistWatchdog() }
            check(verifiedSelf()) { "Refusing termination without exact QA process identity" }
            println("QA_LFM3_SELF_TERMINATION=native_ack_timeout")
            Process.killProcess(pid)
            throw AssertionError("Verified QA process termination requested after native ACK timeout")
        }
        fun summary(): JSONObject = synchronized(lock) { JSONObject().put("sample_count", rows.size).put("target_interval_ms", 125)
            .put("pss_target_interval_ms", PSS_INTERVAL_MS)
            .put("pss_distinct_samples", rows.map { it.getLong("pss_sample_id") }.distinct().size)
            .put("maximum_pss_cache_age_ms", rows.maxOfOrNull { it.getLong("pss_age_ms") } ?: JSONObject.NULL)
            .put("maximum_pss_read_wall_ms", rows.maxOfOrNull { it.getLong("pss_read_wall_ms") } ?: JSONObject.NULL)
            .put("maximum_safety_read_wall_ms", rows.maxOfOrNull { it.getLong("safety_read_wall_ms") } ?: JSONObject.NULL)
            .put("sampling_note", "RSS/HWM/available/thermal target 125ms; PSS cached for 2s, refresh can delay one safety sample. Sampling is not realtime or an OS cap.")
            .put("instrumentation_heating_hypothesis", "Frequent PSS mapping reads may perturb heat/latency; not proven as the cause of prior thermal stops.")
            .put("peak_rss_bytes", peakRss).put("peak_hwm_bytes", peakHwm).put("peak_resident_pss_bytes", peakPss)
            .put("minimum_available_bytes", if (minAvailable == Long.MAX_VALUE) JSONObject.NULL else minAvailable)
            .put("peak_native_live_handles", peakHandles).put("peak_native_model_slots", peakSlots)
            .put("watchdog_stop_reason", stopReason.get() ?: JSONObject.NULL)
            .put("sampled_not_os_enforced", true).put("includes_instrumentation_runner", true) }
        fun samples(): JSONArray = synchronized(lock) { JSONArray(rows.toList()) }
        fun sampleNow() {
            val row = read()
            val native = JSONObject(Lfm3Native.diagnostics())
            val handles = native.getInt("live_handles")
            row.put("native_live_handles", handles).put("native_model_slots", handles + if (native.optBoolean("opening", false)) 1 else 0)
            synchronized(lock) {
                check(rows.size < 6000); rows += row
                peakRss = maxOf(peakRss, row.getLong("rss_bytes")); peakHwm = maxOf(peakHwm, row.getLong("hwm_bytes"))
                peakPss = maxOf(peakPss, row.getLong("resident_pss_bytes")); minAvailable = minOf(minAvailable, row.getLong("available_bytes"))
                peakHandles = maxOf(peakHandles, handles); peakSlots = maxOf(peakSlots, row.getInt("native_model_slots"))
            }
        }
        fun measurements(prefix: String): JSONObject = synchronized(lock) {
            val matching = rows.filter { it.getString("phase").startsWith(prefix) }
            check(matching.isNotEmpty()) { "No sampled measurements for $prefix" }
            val phasePss = matching.filter { it.getString("pss_source_phase").startsWith(prefix) }
            JSONObject().put("sample_count", matching.size)
                .put("pss_target_interval_ms", PSS_INTERVAL_MS)
                .put("pss_distinct_samples", phasePss.map { it.getLong("pss_sample_id") }.distinct().size)
                .put("maximum_pss_cache_age_ms", phasePss.maxOfOrNull { it.getLong("pss_age_ms") } ?: JSONObject.NULL)
                .put("peak_rss_bytes", matching.maxOf { it.getLong("rss_bytes") })
                .put("peak_hwm_bytes", matching.maxOf { it.getLong("hwm_bytes") })
                .put("peak_resident_pss_bytes", phasePss.maxOfOrNull { it.getLong("resident_pss_bytes") } ?: JSONObject.NULL)
                .put("minimum_available_bytes", matching.minOf { it.getLong("available_bytes") })
                .put("peak_native_model_slots", matching.maxOf { it.getInt("native_model_slots") })
        }
        fun requireHealthy() { check(stopReason.get() == null) { "QA watchdog stopped: ${stopReason.get()}" } }
        override fun close() {
            // Do not stop the watchdog simply because release/collection threw.
            // Either observe all native work released or terminate this exact
            // QA process after its acknowledgement deadline, never another app.
            if (nativePending()) {
                if (ackDeadline.get() == 0L) expectAck()
                while (nativePending()) {
                    if (SystemClock.elapsedRealtime() > ackDeadline.get()) terminateVerifiedSelf()
                    Thread.sleep(25)
                }
            }
            running.set(false); worker?.interrupt(); worker?.join(2000)
            check(worker?.isAlive != true) { "Memory sampler did not stop" }
        }
    }
}
