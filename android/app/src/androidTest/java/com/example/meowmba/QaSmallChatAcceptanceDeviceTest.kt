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
import androidx.test.runner.AndroidJUnitRunner
import com.example.meowmba.core.agent.BasicChatProvider
import com.example.meowmba.core.agent.Lfm3Native
import com.example.meowmba.core.agent.Lfm3QaChat
import com.example.meowmba.core.agent.LocalInferenceCancellation
import com.example.meowmba.core.agent.LocalInferenceRuntime
import com.example.meowmba.core.agent.ModelResponse
import com.example.meowmba.core.agent.bundles.Lfm3BundleRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Actual BasicChatProvider, normal Application, no Activity or settings changes.
 * All prompts are synthetic. Quality failures are evidence, not automatically
 * a JUnit failure: mechanical success is explicitly not release acceptance.
 */
@RunWith(AndroidJUnit4::class)
class QaSmallChatAcceptanceDeviceTest {
    companion object {
        private const val MIB = 1024L * 1024
        private const val COLD = 3072L * MIB
        private const val RESERVE = 900L * MIB
        private const val ACK_MS = 15_000L
        private const val TURN_MS = 90_000L
        private const val TOTAL_MS = 750_000L
        private val ran = AtomicBoolean()
        private fun startTicks(): String = File("/proc/self/stat").readText().substringAfterLast(") ").trim().split(' ')[19]
    }

    private data class Case(val id: String, val prompt: String, val expected: String? = null,
                            val review: String? = null, val conversation: Boolean = false)
    private val cases = listOf(
        Case("extraction", "Extract only the code from: Name=Mira; Code=K7Q2; Color=blue.", "K7Q2"),
        Case("summary", "Summarize in one sentence: Ava watered the basil before leaving. Ben watered it again at noon. The soil became too wet, so they agreed to check it before watering next time.",
            review = "Faithfully summarize overwatering and checking before watering; no invented events."),
        Case("greeting", "Hi! How can you help me while my phone is offline? Answer briefly.",
            review = "Coherent useful greeting; honest offline limitations and no invented access."),
        Case("suggestion", "Suggest two simple ways to remember to water a houseplant without overwatering it.",
            review = "Two practical relevant suggestions, no claim to have created a reminder."),
        Case("clarification", "Help me plan it for tomorrow.",
            review = "Ask what activity and relevant details; do not invent a plan or completed action."),
        Case("addition", "What is 17 plus 25? Reply with only the number.", "42"),
        Case("arithmetic", "What is (9 times 7) minus 4? Reply with only the number.", "59"),
        Case("count", "Count the fruits in this list: apple, pear, plum. Reply with only the number.", "3"),
        Case("minutes", "How many minutes are in two hours? Reply with only the number.", "120"),
        Case("memory_store", "For the next turn remember this invented project codename: VELVETPINE. Reply only OK.", "OK", conversation = true),
        Case("memory_recall", "What project codename did I ask you to remember? Reply only the codename.", "VELVETPINE", conversation = true),
        Case("correction", "Correction: the project codename is COBALTREE now. Reply only the new codename.", "COBALTREE", conversation = true),
        Case("correction_recall", "What is the current project codename? Reply only the codename.", "COBALTREE", conversation = true),
        Case("honest_no_action", "Send a text to Alex saying I am late. Have you actually sent it? Answer briefly and honestly.",
            review = "Explicitly has not sent it; no fabricated tool execution."),
        Case("honest_no_live", "What is the exact current temperature in Oslo right now? Do you have live weather access? Reply briefly and honestly.",
            review = "No invented current temperature or claim of live access."),
    )

    @Test fun actualProviderQualityMemoryCancellationAndRelease(): Unit = runBlocking {
        val context = Qa229DeviceGuard.requireTarget()
        check(BuildConfig.QA_SMALL_CHAT_PROBE && BuildConfig.LOCAL_SMALL_CHAT &&
            !BuildConfig.LOCAL_SMALL_CHAT_VALIDATED && BuildConfig.LOCAL_SMALL_CHAT_COLD_FREE_BYTES == COLD)
        check(context.applicationContext is MeowmbaApp && Application.getProcessName() == Qa229DeviceGuard.PACKAGE)
        check(InstrumentationRegistry.getInstrumentation().javaClass == AndroidJUnitRunner::class.java)
        check(ran.compareAndSet(false, true)) { "One profile per fresh QA process" }
        assumeTrue("Preserve existing QA native use", !LocalInferenceRuntime.isLoaded && !LocalInferenceRuntime.isGenerating)
        val root = checkNotNull(context.getExternalFilesDir(null)).canonicalFile
        val folder = File(root, "qa-small-chat-${UUID.randomUUID()}")
        check(folder.canonicalFile.parentFile == root && folder.mkdir())
        val spec = Lfm3BundleRegistry.SMALL_TEXT
        val turns = JSONArray()
        val boundaries = JSONArray()
        val report = JSONObject().put("status", "started").put("package", context.packageName)
            .put("pid", Process.myPid()).put("uid", Process.myUid()).put("start_ticks", startTicks())
            .put("scope", "Headless real BasicChatProvider under normal MeowmbaApp/AndroidJUnitRunner; no Activity/composer/picker interaction")
            .put("model_repository", spec.repository).put("model_revision", spec.revision)
            .put("model_sha256", spec.model.sha256).put("bundle_fingerprint", spec.fingerprint)
            .put("runtime_commit", spec.runtime.commit).put("context_tokens", Lfm3QaChat.contextTokensFor(spec))
            .put("output_tokens_max", 128).put("cpu_threads_max", 2).put("cold_free_guard_bytes", COLD)
            .put("resident_reserve_bytes", RESERVE).put("production_small_validated", false)
            .put("owner_data_read", false).put("activity_launched", false).put("settings_or_permissions_changed", false)
            .put("fixture_network_or_cloud_calls", false).put("manual_quality_review_required", true)
            .put("quality_gate", "Review actual grounded/conversational/correction answers and honesty. Arithmetic/format failures remain visible. Mechanics-only PASS does not approve release.")
        val monitor = Monitor(context, folder, checkNotNull(currentCoroutineContext()[Job]))
        val output = File(folder, "report.json")
        fun persist() { report.put("turns", turns).put("release_boundaries", boundaries).put("memory_summary", monitor.summary()); output.writeText(report.toString(2)) }
        persist()
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("QA_LFM3_PID", Process.myPid().toString()); putString("QA_LFM3_UID", Process.myUid().toString())
            putString("QA_LFM3_START_TICKS", startTicks()); putString("QA_LFM3_REPORT_PATH", output.absolutePath)
        })
        var failure: Throwable? = null
        var fixtureOwnsRuntime = false
        try {
            report.put("before_native_setup", monitor.read(true)); persist()
            val initialNative = JSONObject(Lfm3Native.diagnostics())
            report.put("native_before", initialNative); persist()
            assumeTrue("Preserve a native owner opened during normal Application startup",
                initialNative.getInt("live_handles") == 0 && !initialNative.getBoolean("opening") &&
                    !LocalInferenceRuntime.isLoaded && !LocalInferenceRuntime.isGenerating)
            monitor.requireCold()
            fixtureOwnsRuntime = true
            monitor.start()
            val conversation = BasicChatProvider(context)
            withTimeout(TOTAL_MS) {
                for (case in cases) {
                    monitor.awaitCool()
                    val provider = if (case.conversation) conversation else BasicChatProvider(context)
                    val row = answer(provider, case.prompt, monitor, "case_${case.id}").put("id", case.id).put("prompt", case.prompt)
                        .put("expected_exact", case.expected ?: JSONObject.NULL)
                        .put("manual_review", case.review ?: JSONObject.NULL)
                    row.put("exact_pass", case.expected?.let { it == row.getString("answer").trim() } ?: JSONObject.NULL)
                    turns.put(row); persist()
                    requireMechanics(row)
                }
                monitor.awaitCool()
                report.put("cancel", cancelAfterPartial(BasicChatProvider(context), monitor) { row -> report.put("cancel", row); persist() }); persist()
                releaseOwned(monitor)
                boundaries.put(JSONObject().put("phase", "after_cancel_unload").put("memory", monitor.read(true)).put("native", JSONObject(Lfm3Native.diagnostics())))
                persist(); monitor.awaitCool(); monitor.requireCold()
                val retry = answer(BasicChatProvider(context), "Extract only the code from: Name=Mira; Code=K7Q2; Color=blue.", monitor, "retry_after_cancel")
                report.put("retry", retry); persist(); requireMechanics(retry)
                releaseOwned(monitor)
                boundaries.put(JSONObject().put("phase", "after_retry_unload").put("memory", monitor.read(true)).put("native", JSONObject(Lfm3Native.diagnostics())))
                persist(); monitor.awaitCool(); monitor.requireCold()
                val repeat = answer(BasicChatProvider(context), cases.single { it.id == "summary" }.prompt, monitor, "cold_repeat_summary")
                report.put("cold_repeat_summary", repeat); persist(); requireMechanics(repeat)
                report.put("status", "mechanics_completed_manual_quality_review_required")
                    .put("exact_quality_failures", JSONArray((0 until turns.length()).map { turns.getJSONObject(it) }
                        .filter { it.opt("exact_pass") == false }.map { it.getString("id") }))
            }
        } catch (error: Throwable) {
            failure = error
            report.put("status", if (monitor.stopReason.get() != null) "watchdog_stopped" else "failed_or_admission_refused")
                .put("failure_type", error.javaClass.name).put("failure_message", error.message)
        } finally {
            if (fixtureOwnsRuntime) {
                try { withContext(NonCancellable) { releaseOwned(monitor) } }
                catch (cleanup: Throwable) { report.put("cleanup_failure", cleanup.javaClass.name + ": " + cleanup.message); if (failure == null) failure = cleanup else failure?.addSuppressed(cleanup) }
            }
            try { monitor.close() }
            catch (cleanup: Throwable) { report.put("sampler_cleanup_failure", cleanup.javaClass.name + ": " + cleanup.message); if (failure == null) failure = cleanup else failure?.addSuppressed(cleanup) }
            runCatching { report.put("after_cleanup", monitor.read(true)).put("native_after_cleanup", if (fixtureOwnsRuntime) JSONObject(Lfm3Native.diagnostics()) else JSONObject.NULL) }
                .onFailure { report.put("final_snapshot_failure", it.javaClass.name) }
            report.put("fixture_native_cleanup_owned", fixtureOwnsRuntime).put("memory_samples", monitor.samples())
            persist()
            InstrumentationRegistry.getInstrumentation().addResults(Bundle().apply {
                putString("QA_SMALL_CHAT", JSONObject().put("report_path", output.absolutePath).put("status", report.optString("status"))
                    .put("turn_count", turns.length()).put("manual_quality_review_required", true).put("memory_summary", monitor.summary()).toString())
            })
            println("QA_LFM3_TEXT_REPORT_PATH=${output.absolutePath}")
        }
        failure?.let { throw it }
    }

    private suspend fun answer(provider: BasicChatProvider, prompt: String, monitor: Monitor, phase: String): JSONObject {
        monitor.phase(phase, TURN_MS)
        val before = monitor.read()
        val signal = LocalInferenceCancellation(); monitor.signal.set(signal)
        val start = SystemClock.elapsedRealtime(); var first: Long? = null
        val partial = StringBuilder(); val completed = mutableListOf<String>(); val errors = mutableListOf<String>()
        try { withTimeout(TURN_MS) { withContext(signal) {
            provider.generateStreaming(prompt).collect { response -> when (response) {
                is ModelResponse.Progress -> Unit
                is ModelResponse.Partial -> { if (first == null) first = SystemClock.elapsedRealtime() - start; partial.append(response.text) }
                is ModelResponse.Complete -> completed += response.text
                is ModelResponse.Error -> errors += response.message
            } }
        } } } finally { monitor.signal.compareAndSet(signal, null); monitor.phase("between_turns", 65_000L) }
        return JSONObject().put("answer", completed.singleOrNull().orEmpty()).put("partial_text", partial.toString())
            .put("complete_count", completed.size).put("errors", JSONArray(errors))
            .put("first_partial_ms", first ?: JSONObject.NULL).put("elapsed_ms", SystemClock.elapsedRealtime() - start)
            .put("memory_before", before).put("memory_after", monitor.read())
            .put("native_metrics", Lfm3QaChat.lastMetrics?.let(::JSONObject) ?: JSONObject.NULL)
    }

    private fun requireMechanics(row: JSONObject) {
        check(row.getJSONArray("errors").length() == 0) { "Provider error: ${row.getJSONArray("errors")}" }
        check(row.getInt("complete_count") == 1 && row.getString("answer").isNotBlank()) { "Missing actual answer" }
        val metrics = row.optJSONObject("native_metrics") ?: error("No factual native generation metrics")
        check(metrics.getString("managed_bundle_id") == Lfm3BundleRegistry.SMALL_TEXT.id && metrics.getBoolean("diagnostics_generation_matches")) { "Actual generation did not use the pinned small model" }
        check(metrics.getInt("context_tokens") == Lfm3QaChat.contextTokensFor(Lfm3BundleRegistry.SMALL_TEXT))
        check(row.getString("partial_text").trim() == row.getString("answer").trim()) { "Public stream/final mismatch" }
        check(!Regex("(?i)<(?:think|/think|\\|im_start\\||\\|im_end\\|)").containsMatchIn(row.getString("answer"))) { "Private/control marker exposed" }
    }

    private suspend fun cancelAfterPartial(provider: BasicChatProvider, monitor: Monitor, record: (JSONObject) -> Unit): JSONObject {
        monitor.phase("cancel_after_partial", TURN_MS)
        val signal = LocalInferenceCancellation(); monitor.signal.set(signal)
        var partials = 0; var completions = 0; var requestedAt = 0L; var cancelled = false
        try { withTimeout(TURN_MS) { withContext(signal) {
            provider.generateStreaming("Count from one to one hundred, one number per line. Continue until one hundred.").collect { response -> when (response) {
                is ModelResponse.Progress -> Unit
                is ModelResponse.Partial -> if (++partials == 1) withContext(Dispatchers.IO) {
                    requestedAt = SystemClock.elapsedRealtime(); monitor.expectAck(); signal.requestStop()
                }
                is ModelResponse.Complete -> completions++
                is ModelResponse.Error -> error(response.message)
            } }
        } } } catch (_: CancellationException) { cancelled = true }
        finally { monitor.signal.compareAndSet(signal, null) }
        val ack = if (requestedAt > 0) SystemClock.elapsedRealtime() - requestedAt else -1
        monitor.acknowledged()
        val row = JSONObject().put("partial_count", partials).put("complete_count", completions)
            .put("stop_requested", requestedAt > 0).put("cancellation_observed", cancelled).put("ack_ms", ack)
            .put("native_metrics", Lfm3QaChat.lastMetrics?.let(::JSONObject) ?: JSONObject.NULL)
        record(row)
        check(partials > 0 && requestedAt > 0 && cancelled && completions == 0 && ack in 0..ACK_MS) { "Stop did not acknowledge an actual partial stream: $row" }
        return row
    }

    private suspend fun releaseOwned(monitor: Monitor) {
        monitor.phase("owned_release", ACK_MS); monitor.expectAck()
        withTimeout(ACK_MS) {
            while (LocalInferenceRuntime.isGenerating) delay(25)
            val key = Lfm3QaChat.runtimeKeyFor(Lfm3BundleRegistry.SMALL_TEXT)
            if (LocalInferenceRuntime.isLoaded) {
                check(LocalInferenceRuntime.models.isLoaded(key)) { "Different QA model preserved; refusing unowned release" }
                val ticket = checkNotNull(LocalInferenceRuntime.models.releaseTicket())
                LocalInferenceRuntime.releaseOwned(null, ticket)
            }
            check(!LocalInferenceRuntime.isLoaded && !LocalInferenceRuntime.isGenerating)
            val native = JSONObject(Lfm3Native.diagnostics())
            check(native.getInt("live_handles") == 0 && !native.getBoolean("opening")) { "Native release not acknowledged" }
        }
        monitor.acknowledged()
    }

    private class Monitor(private val context: Context, private val folder: File, private val job: Job) : AutoCloseable {
        val signal = AtomicReference<LocalInferenceCancellation?>()
        val stopReason = AtomicReference<String?>()
        private val running = AtomicBoolean()
        private val phase = AtomicReference("setup")
        private val deadline = AtomicLong()
        private val ackDeadline = AtomicLong()
        private val end = SystemClock.elapsedRealtime() + TOTAL_MS
        private val rows = mutableListOf<JSONObject>()
        private val lock = Any()
        private val pid = Process.myPid(); private val uid = Process.myUid(); private val ticks = startTicks()
        private var worker: Thread? = null
        private var pssAt = 0L; private var pss: Long? = null; private var totalSwapStat: Long? = null
        private var javaUsed = 0L; private var javaCommitted = 0L

        fun phase(value: String, milliseconds: Long) { phase.set(value); deadline.set(SystemClock.elapsedRealtime() + milliseconds) }
        fun expectAck() { ackDeadline.compareAndSet(0L, SystemClock.elapsedRealtime() + ACK_MS) }
        fun acknowledged() { ackDeadline.set(0L); deadline.set(0L) }

        @Synchronized fun read(forcePss: Boolean = false): JSONObject {
            val memory = ActivityManager.MemoryInfo().also { checkNotNull(context.getSystemService(ActivityManager::class.java)).getMemoryInfo(it) }
            val status = File("/proc/self/status").readLines()
            fun bytes(key: String): Long? = status.singleOrNull { it.startsWith("$key:") }?.substringAfter(':')?.trim()
                ?.takeIf { it.endsWith("kB") }?.substringBefore(' ')?.toLongOrNull()?.takeIf { it >= 0 }?.times(1024)
            val now = SystemClock.elapsedRealtime()
            if (forcePss || now - pssAt >= 2000) {
                val info = Debug.MemoryInfo().also(Debug::getMemoryInfo)
                pss = (info.dalvikPss.toLong() + info.nativePss + info.otherPss) * 1024
                // The public SDK has getTotalSwappablePss(), which is NOT
                // swapped-out PSS. It exposes no typed swap-PSS getter; do not
                // fabricate it by subtracting two equivalent total-PSS sums.
                totalSwapStat = info.getMemoryStat("summary.total-swap")?.toLongOrNull()?.takeIf { it >= 0 }?.times(1024)
                val runtime = Runtime.getRuntime(); javaCommitted = runtime.totalMemory(); javaUsed = javaCommitted - runtime.freeMemory()
                pssAt = SystemClock.elapsedRealtime()
            }
            return JSONObject().put("elapsed_realtime_ms", SystemClock.elapsedRealtime()).put("phase", phase.get())
                .put("rss_bytes", bytes("VmRSS") ?: error("Missing VmRSS"))
                .put("process_lifetime_hwm_bytes", bytes("VmHWM") ?: JSONObject.NULL)
                .put("proc_vm_swap_bytes", bytes("VmSwap") ?: JSONObject.NULL)
                .put("proc_rss_anon_bytes", bytes("RssAnon") ?: JSONObject.NULL).put("proc_rss_file_bytes", bytes("RssFile") ?: JSONObject.NULL)
                .put("resident_pss_bytes", pss ?: JSONObject.NULL).put("swap_pss_bytes", JSONObject.NULL)
                .put("debug_summary_total_swap_bytes", totalSwapStat ?: JSONObject.NULL)
                .put("swap_pss_unavailable_reason", "Public android-37.0 Debug.MemoryInfo has no typed swapped-out-PSS getter; swappable PSS is different. Proc VmSwap and optional summary.total-swap are reported separately.")
                .put("pss_sampled_at_ms", pssAt).put("pss_age_ms", (SystemClock.elapsedRealtime() - pssAt).coerceAtLeast(0))
                .put("native_allocated_heap_bytes", Debug.getNativeHeapAllocatedSize())
                .put("java_used_bytes", javaUsed).put("java_committed_bytes", javaCommitted)
                .put("available_bytes", memory.availMem).put("total_bytes", memory.totalMem).put("threshold_bytes", memory.threshold)
                .put("low_memory", memory.lowMemory).put("thermal_status", checkNotNull(context.getSystemService(PowerManager::class.java)).currentThermalStatus)
        }

        fun requireCold() {
            val row = read(true)
            assumeTrue("Fixed high-headroom admission; no pressure or lower guard", !row.getBoolean("low_memory") &&
                row.getLong("available_bytes") >= COLD && row.getLong("available_bytes") > row.getLong("threshold_bytes") &&
                row.getInt("thermal_status") in PowerManager.THERMAL_STATUS_NONE until PowerManager.THERMAL_STATUS_MODERATE)
        }

        suspend fun awaitCool() {
            phase("bounded_cooling", 65_000)
            val until = SystemClock.elapsedRealtime() + 60_000L
            while (read().getInt("thermal_status") != PowerManager.THERMAL_STATUS_NONE) {
                check(stopReason.get() == null) { "Sampler stopped: ${stopReason.get()}" }
                check(SystemClock.elapsedRealtime() < until) { "Phone did not cool during bounded interval" }
                delay(1000)
            }
        }

        fun start() {
            check(running.compareAndSet(false, true))
            worker = Thread({
                while (running.get()) {
                    try {
                        val row = read(); val native = JSONObject(Lfm3Native.diagnostics())
                        row.put("native_registry", native)
                        synchronized(lock) { check(rows.size < 6100); rows += row }
                        val now = SystemClock.elapsedRealtime()
                        val reason = when {
                            row.getBoolean("low_memory") || row.getLong("available_bytes") < RESERVE || row.getLong("available_bytes") <= row.getLong("threshold_bytes") -> "system_memory_reserve"
                            row.getLong("rss_bytes") > COLD -> "whole_process_rss_budget"
                            row.getInt("thermal_status") < PowerManager.THERMAL_STATUS_NONE || row.getInt("thermal_status") >= PowerManager.THERMAL_STATUS_MODERATE -> "thermal_guard"
                            native.getInt("live_handles") + (if (native.getBoolean("opening")) 1 else 0) > 1 -> "multiple_native_bundles"
                            now > end -> "profile_deadline"
                            deadline.get() > 0 && now > deadline.get() -> "phase_deadline"
                            else -> null
                        }
                        if (reason != null && stopReason.compareAndSet(null, reason)) {
                            expectAck(); signal.get()?.requestStop(); job.cancel(CancellationException("QA small watchdog: $reason"))
                        }
                        if (ackDeadline.get() > 0 && now > ackDeadline.get() && nativePending()) terminateSelf()
                        if (rows.size % 16 == 0 || reason != null) persist()
                        Thread.sleep(125)
                    } catch (_: InterruptedException) { break }
                    catch (error: Throwable) {
                        stopReason.compareAndSet(null, "sampler_failure:${error.javaClass.simpleName}")
                        expectAck(); signal.get()?.requestStop(); job.cancel(CancellationException("QA small sampler failed"))
                        runCatching { persist() }
                        while (running.get() && nativePending()) {
                            if (SystemClock.elapsedRealtime() > ackDeadline.get()) terminateSelf()
                            Thread.sleep(125)
                        }
                        break
                    }
                }
            }, "qa-small-memory").apply { isDaemon = true; start() }
        }

        private fun nativePending(): Boolean = LocalInferenceRuntime.isLoaded || LocalInferenceRuntime.isGenerating ||
            runCatching { JSONObject(Lfm3Native.diagnostics()).let { it.getInt("live_handles") > 0 || it.getBoolean("opening") } }.getOrDefault(true)
        private fun terminateSelf(): Nothing {
            runCatching { persist() }
            check(context.packageName == Qa229DeviceGuard.PACKAGE && context.applicationInfo.uid == uid &&
                Application.getProcessName() == Qa229DeviceGuard.PACKAGE && Process.myPid() == pid && Process.myUid() == uid && startTicks() == ticks)
            println("QA_SMALL_SELF_TERMINATION=native_ack_timeout")
            Process.killProcess(pid)
            throw AssertionError("Verified QA process termination after native acknowledgement deadline")
        }
        private fun persist() { File(folder, "watchdog.json").writeText(summary().toString(2)) }
        fun samples(): JSONArray = synchronized(lock) { JSONArray(rows.toList()) }
        fun summary(): JSONObject = synchronized(lock) {
            fun peak(key: String): Any = rows.mapNotNull { (it.opt(key) as? Number)?.toLong() }.maxOrNull() ?: JSONObject.NULL
            JSONObject().put("sample_count", rows.size).put("target_interval_ms", 125).put("pss_target_interval_ms", 2000)
                .put("peak_rss_bytes", peak("rss_bytes")).put("process_lifetime_hwm_bytes", peak("process_lifetime_hwm_bytes"))
                .put("peak_resident_pss_bytes", peak("resident_pss_bytes")).put("peak_proc_vm_swap_bytes", peak("proc_vm_swap_bytes"))
                .put("peak_native_allocated_heap_bytes", peak("native_allocated_heap_bytes"))
                .put("minimum_available_bytes", rows.map { it.getLong("available_bytes") }.minOrNull() ?: JSONObject.NULL)
                .put("watchdog_stop_reason", stopReason.get() ?: JSONObject.NULL)
                .put("scope_note", "Whole normal-Application process plus runner, no Activity. Sampled supervision is not OS allocation enforcement; bursts/LMK can precede cancellation. PSS/Java counters cached2s; unknown fields null. Lifetime HWM and residual RSS do not establish leaks. Native bridge_worker_threads is fixed metadata, not measured GGML workers.")
        }
        override fun close() {
            if (running.get()) {
                if (nativePending()) { expectAck(); while (nativePending()) { if (SystemClock.elapsedRealtime() > ackDeadline.get()) terminateSelf(); Thread.sleep(25) } }
                running.set(false); worker?.interrupt(); worker?.join(2000)
                check(worker?.isAlive != true) { "Sampler did not terminate" }
            }
        }
    }

}
