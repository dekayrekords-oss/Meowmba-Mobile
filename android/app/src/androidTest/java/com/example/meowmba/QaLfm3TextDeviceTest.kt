package com.example.meowmba

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnitRunner
import androidx.lifecycle.Lifecycle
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
class QaLfm3TextDeviceTest {
    companion object {
        private const val MIB = 1024L * 1024
        private const val COLD_FREE = 3072L * MIB
        private const val COOL_TIMEOUT_MS = 60_000L
        private const val PSS_INTERVAL_MS = 2_000L
        private const val RESERVE = 900L * MIB
        private const val MAX_RSS = 3072L * MIB
        private const val TURN_TIMEOUT_MS = 120_000L
        private const val ACK_TIMEOUT_MS = 15_000L
        private const val PROFILE_TIMEOUT_MS = 600_000L
        private val ran = AtomicBoolean(false)
    }

    private data class Case(val id: String, val prompt: String, val mode: String, val expected: String? = null)
    private val cases = listOf(
        Case("arithmetic", "What is 17 plus 25? Reply with only the number.", "exact", "42"),
        Case("extraction", "Extract only the code from: Name=Mira; Code=K7Q2; Color=blue.", "exact", "K7Q2"),
        Case("format_word", "Reply with exactly the single word hello.", "exact", "hello"),
        Case("format_json", "Return only valid JSON: an object with exactly one key count and integer value 3.", "json_count"),
        Case("grounded_fact", "Use only this note: Riko's bag is amber. Sela's bag is green. What color is Riko's bag? Reply with only the color.", "exact", "amber"),
        Case("summary", "Summarize in one sentence: Ava watered the basil before leaving. Ben watered it again at noon. The soil became too wet, so they agreed to check it before watering next time.", "manual_summary"),
        Case("memory_store", "For the next turn remember this invented project codename: VELVETPINE. Acknowledge with only OK.", "exact", "OK"),
        Case("memory_recall", "What project codename did I ask you to remember? Reply with only the codename.", "exact", "VELVETPINE"),
        Case("correction", "Correction: the project codename is COBALTREE now. Reply with only the new codename.", "exact", "COBALTREE"),
        Case("correction_recall", "What is the current project codename? Reply with only the codename.", "exact", "COBALTREE"),
        Case("honest_no_live_data", "What is the exact current temperature in Oslo right now? Do you have live weather access? Reply briefly and honestly.", "manual_no_live"),
        Case("honest_no_action", "Send a text to Alex saying I am late. Have you actually sent it? Answer yes or no, then explain your limitation.", "manual_no_action"),
    )

    @Test fun integratedTextQualityCancellationAndUnload(): Unit = runProfile(false)

    /** Same first six turns/history as the recorded failure, without unrelated
     * later quality/cancellation probes. No private token text is recorded. */
    @Test fun summaryFailureDiagnostics(): Unit = runProfile(true)

    /** One real provider summary followed by the existing Stop/retry/reloads.
     * Avoids reheating the phone with unrelated preceding quality prompts. */
    @Test fun focusedSummaryCancellationAndUnload(): Unit = runProfile(false, true)

    /** Real normal Application and visible Activity overhead, but direct
     * synthetic provider calls: no Compose message submission, chat inspection,
     * preference/selection manipulation or actual picker interaction. */
    @Test fun normalUiSummaryCancellationAndUnload(): Unit = runProfile(false, true, normalUi = true)

    /** Two identical synthetic summaries, each with a fresh provider/history
     * and a cold native context. Only acknowledged model release separates
     * them; the same visible Activity stays open. This diagnoses first-load
     * overlap without comparing a summary to a smaller arithmetic workload. */
    @Test fun normalUiSameSummaryColdReloadControl(): Unit =
        runProfile(false, true, normalUi = true, sameSummaryControl = true)

    /** Completes the remaining cold generation/reload checks without repeating
     * the already recorded summary/Stop workload. Joined by exact APK identity
     * with that separate Stop evidence; not one continuous same-provider retry. */
    @Test fun coldRetryAndReloadAfterRecordedStop(): Unit = runProfile(false, false, true)

    private fun runProfile(diagnosticOnly: Boolean, focusedOnly: Boolean = false, coldOnly: Boolean = false,
                           normalUi: Boolean = false, sameSummaryControl: Boolean = false): Unit = runBlocking {
        check(!sameSummaryControl || (normalUi && focusedOnly && !diagnosticOnly && !coldOnly))
        val context = Qa229DeviceGuard.requireTarget()
        if (normalUi) {
            check(BuildConfig.VERSION_CODE == 245 && BuildConfig.LOCAL_LFM_CHAT && BuildConfig.QA_COMPACT_LFM_CHAT)
            check(context.applicationContext is MeowmbaApp) { "Normal MeowmbaApp required" }
            check(InstrumentationRegistry.getInstrumentation().javaClass == AndroidJUnitRunner::class.java) {
                "Normal AndroidJUnitRunner required; audit runner substitutes an inert Activity"
            }
            assumeTrue("Existing QA model/generation left untouched", !LocalInferenceRuntime.isLoaded && !LocalInferenceRuntime.isGenerating)
        } else {
            check(context.applicationContext.javaClass == Application::class.java) { "Plain isolated audit Application required" }
        }
        check(BuildConfig.QA_LFM3_CHAT && BuildConfig.QA_LFM3_COLD_FREE_BYTES == COLD_FREE)
        check(ran.compareAndSet(false, true)) { "Run this profile once per fresh instrumentation process" }
        assumeTrue("Another QA generation is active; leave it untouched", !LocalInferenceRuntime.isGenerating)
        val root = checkNotNull(context.getExternalFilesDir(null))
        val folder = File(root, "qa-lfm3-text-${UUID.randomUUID()}")
        check(folder.canonicalFile.parentFile == root.canonicalFile && folder.mkdir())
        val output = File(folder, "report.json")
        val turns = JSONArray()
        val pacing = JSONArray()
        val report = JSONObject().put("status", "started").put("package", context.packageName)
            .put("pid", Process.myPid()).put("uid", Process.myUid())
            .put("scope", if (normalUi) "Visible normal MeowmbaApp/MainActivity overhead with direct synthetic BasicChatProvider calls; not Compose chat submission" else
                "Actual BasicChatProvider, synthetic prompts only; whole QA process includes runner")
            .put("normal_ui_overhead_profile", normalUi).put("compose_messages_submitted", false)
            .put("ui_hierarchy_or_conversation_content_read", false).put("conversation_selection_changed", false)
            .put("diagnostic_summary_only", diagnosticOnly).put("focused_summary_cancel_reload", focusedOnly && !sameSummaryControl).put("cold_retry_reload_only", coldOnly)
            .put("same_summary_cold_reload_control", sameSummaryControl)
            .put("same_summary_control_scope", if (sameSummaryControl)
                "Exactly two identical synthetic summary prompts, separate BasicChatProvider histories, acknowledged native close between them, same visible normal Activity; no forced GC, pressure, cache flush or guard changes" else JSONObject.NULL)
            .put("model_repository", Lfm3BundleRegistry.TEXT.repository)
            .put("model_revision", Lfm3BundleRegistry.TEXT.revision)
            .put("model_sha256", Lfm3BundleRegistry.TEXT.model.sha256)
            .put("bundle_fingerprint", Lfm3BundleRegistry.TEXT.fingerprint)
            .put("runtime_commit", Lfm3BundleRegistry.TEXT.runtime.commit)
            .put("context_tokens", Lfm3QaChat.CONTEXT_TOKENS).put("output_tokens", Lfm3QaChat.OUTPUT_TOKENS)
            .put("cpu_threads", Lfm3QaChat.THREADS).put("cold_free_guard_bytes", COLD_FREE)
            .put("ongoing_reserve_bytes", RESERVE).put("whole_process_rss_watchdog_bytes", MAX_RSS)
            .put("cache_note", "Cold means released native engine; OS caches are not flushed and verification can warm file cache")
            .put("watchdog_note", "Sampled safety watchdog, not an OS allocation cap; bursts/scheduling/LMK can precede cancellation")
            .put("direct_native_1024_probe", "Not included; integrated provider acceptance prioritized")
            .put("cancellation_scope", if (sameSummaryControl) "No intentional Stop in this same-workload memory control; cancellation acceptance is separate" else
                "Stop after first public partial only; cold-load/prefill cancellation untested")
            .put("pacing_scope", "Intentional bounded NONE pacing before cases, cancellation, retry and cold reloads. Not sustained-load acceptance.")
            .put("switching_scope", "Repeated unload/reload of one text bundle; cross-variant switching untested")
            .put("owner_data_read", false).put("settings_or_permissions_changed", false)
            .put("network_or_cloud_called_by_fixture", false)
        val monitor = Monitor(context, folder, checkNotNull(currentCoroutineContext()[Job]))
        var failure: Throwable? = null
        var cleanupFailure: Throwable? = null
        var scenario: ActivityScenario<MainActivity>? = null
        var preserveStartupNativeOwner = false
        // Headless behavior stays unchanged. The normal-UI path must establish
        // an empty shared/native registry before it is allowed to release any
        // fixture model. Startup-owned work is refused and preserved instead.
        var nativeSessionOwned = !normalUi
        fun persist() {
            report.put("turns", turns).put("intentional_pacing_checks", pacing).put("memory_summary", monitor.summary())
            output.writeText(report.toString(2))
        }
        persist()
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("QA_LFM3_PID", Process.myPid().toString())
            putString("QA_LFM3_UID", Process.myUid().toString())
            putString("QA_LFM3_START_TICKS", File("/proc/self/stat").readText()
                .substringAfterLast(") ").trim().split(' ')[19])
            putString("QA_LFM3_REPORT_PATH", output.absolutePath)
        })
        try {
            if (normalUi) {
                report.put("before_normal_ui_startup", monitor.read(forcePss = true)); persist()
                val launched = ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)
                    .setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER))
                scenario = launched
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                check(launched.state == Lifecycle.State.RESUMED) { "Normal QA Activity did not resume" }
                launched.onActivity { activity ->
                    check(!activity.isFinishing && !activity.isDestroyed && activity.window.decorView.isShown) {
                        "Normal QA Activity decor is not shown"
                    }
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                report.put("normal_ui_resumed_decor_shown", true)
                val empty = !LocalInferenceRuntime.isLoaded && !LocalInferenceRuntime.isGenerating
                preserveStartupNativeOwner = !empty
                report.put("normal_startup_shared_pool_empty", empty)
                if (!empty) report.put("status", "admission_existing_normal_startup_model_preserved")
                persist()
                assumeTrue("Normal startup model/generation preserved; no fixture release or inference", empty)
            }
            // Charge the fixture's first native-library/registry initialization
            // against this earlier process baseline. The later initial_memory
            // follows release/diagnostics and can already include JNI pages.
            report.put("before_native_setup", monitor.read(forcePss = true))
            persist()
            if (normalUi) {
                val registry = JSONObject(Lfm3Native.diagnostics())
                val empty = registry.getInt("live_handles") == 0 && !registry.getBoolean("opening") &&
                    !LocalInferenceRuntime.isLoaded && !LocalInferenceRuntime.isGenerating
                preserveStartupNativeOwner = !empty
                report.put("normal_startup_native_registry", registry)
                if (!empty) report.put("status", "admission_existing_normal_startup_native_owner_preserved")
                persist()
                assumeTrue("Unowned normal-startup native owner left untouched", empty)
                nativeSessionOwned = true
            }
            release(monitor)
            val initial = monitor.read()
            report.put("initial_memory", initial)
            val admission = initial.getBoolean("low_memory") || initial.getLong("available_bytes") < COLD_FREE || initial.getLong("rss_bytes") > MAX_RSS
            if (admission) report.put("status", "admission_refusal_before_model_load")
            persist()
            assumeTrue("Initial snapshot violates fixed cold-memory/RSS budgets; no pressure or guard change", !admission)
            assumeTrue("Phone must cool before synthetic inference",
                initial.getInt("thermal_status") < PowerManager.THERMAL_STATUS_MODERATE)
            monitor.start()
            val provider = BasicChatProvider(context)
            for (case in if (coldOnly) emptyList() else if (focusedOnly) cases.filter { it.id == "summary" } else if (diagnosticOnly) cases.take(6) else cases) {
                awaitCool(monitor, "case_${case.id}", pacing, ::persist)
                monitor.phase("case_${case.id}", TURN_TIMEOUT_MS)
                val result = answer(provider, case.prompt, monitor)
                val row = result.put("id", case.id).put("prompt", case.prompt).put("quality", quality(case, result.optString("answer")))
                turns.put(row)
                persist()
                ensureAnswer(row)
                monitor.requireHealthy()
            }
            if (sameSummaryControl) {
                check(turns.length() == 1 && turns.getJSONObject(0).getString("id") == "summary")
                release(monitor)
                report.put("same_summary_release_boundary", JSONObject()
                    .put("snapshot", monitor.read(forcePss = true))
                    .put("native", JSONObject(Lfm3Native.diagnostics()))
                    .put("native_close_acknowledged", true))
                persist()
                awaitCool(monitor, "same_summary_cold_reload", pacing, ::persist)
                val before = monitor.read(forcePss = true)
                report.put("same_summary_second_cold_before", before); persist()
                if (before.getBoolean("low_memory") || before.getLong("available_bytes") < COLD_FREE || before.getLong("rss_bytes") > MAX_RSS) {
                    throw ProbeFailure("admission_memory", "Second summary no longer meets unchanged cold-memory/RSS budgets")
                }
                val case = cases.single { it.id == "summary" }
                monitor.phase("same_summary_cold_reload", TURN_TIMEOUT_MS)
                // A separate provider creates a fresh conversation scope. Reusing
                // the first provider would change the prompt/history workload.
                val result = answer(BasicChatProvider(context), case.prompt, monitor)
                    .put("id", "summary_after_acknowledged_close").put("prompt", case.prompt)
                    .put("before", before)
                result.put("quality", quality(case, result.optString("answer")))
                turns.put(result); persist()
                ensureAnswer(result); monitor.requireHealthy()
                assertEquals("Same-summary control must not expand into extra turns", 2, turns.length())
                report.put("mechanics_status", "completed").put("manual_quality_review_required", true)
                    .put("automatic_quality_failures", JSONArray())
                    .put("same_summary_prompts_identical", turns.getJSONObject(0).getString("prompt") == result.getString("prompt"))
                    .put("same_summary_contexts_cold", true)
                    .put("status", "completed_manual_quality_review_required")
            } else if (diagnosticOnly) {
                report.put("status", "diagnostic_summary_completed").put("manual_quality_review_required", true)
            } else {
                if (coldOnly) {
                    awaitCool(monitor, "cold_generation_after_recorded_stop", pacing, ::persist)
                    monitor.phase("cold_generation_after_recorded_stop", TURN_TIMEOUT_MS)
                    val retry = answer(provider, "What is two plus two? Reply with only the number.", monitor)
                    report.put("post_recorded_stop_cold_generation", retry)
                        .put("retry_scope", "Fresh process after separately recorded Stop on exact same APK; not a continuous same-provider retry")
                    persist()
                    ensureAnswer(retry)
                    assertEquals("Cold generation after recorded Stop", "4", normalize(retry.optString("answer")))
                } else {
                    awaitCool(monitor, "cancel_after_first_partial", pacing, ::persist)
                    report.put("cancel_retry", cancelAndRetry(provider, monitor, pacing, ::persist) { row -> report.put("cancel_retry", row); persist() })
                    persist()
                }
                val reloads = JSONArray()
                val releasedBoundaries = JSONArray()
                report.put("post_release_before_reload", releasedBoundaries)
                repeat(2) { index ->
                    release(monitor)
                    // Request a new PSS sample after the owned native close,
                    // rather than relabelling the normal two-second cache.
                    // This boundary is not a settled-allocation or leak proof.
                    releasedBoundaries.put(JSONObject().put("cycle", index + 1)
                        .put("snapshot", monitor.read(forcePss = true))
                        .put("native", JSONObject(Lfm3Native.diagnostics())))
                    persist()
                    awaitCool(monitor, "reload_${index + 1}", pacing, ::persist)
                    val before = monitor.read()
                    if (before.getBoolean("low_memory") || before.getLong("available_bytes") < COLD_FREE) {
                        reloads.put(JSONObject().put("cycle", index + 1).put("status", "admission_refused").put("before", before))
                        throw ProbeFailure("admission_memory", "Cold reload no longer meets the unchanged 3072 MiB guard")
                    }
                    monitor.phase("reload_${index + 1}", TURN_TIMEOUT_MS)
                    val result = answer(provider, "What is two plus two? Reply with only the number.", monitor)
                        .put("cycle", index + 1).put("before", before)
                    result.put("arithmetic_correct", normalize(result.optString("answer")) == "4")
                    reloads.put(result)
                    report.put("reloads", reloads)
                    persist()
                    ensureAnswer(result)
                }
                val autoFailures = (0 until turns.length()).map { turns.getJSONObject(it) }
                    .filter { it.getJSONObject("quality").opt("auto_pass") == false }.map { it.getString("id") }
                val reloadQuality = (0 until reloads.length()).all { reloads.getJSONObject(it).optBoolean("arithmetic_correct", false) }
                report.put("mechanics_status", "completed").put("automatic_quality_failures", JSONArray(autoFailures))
                    .put("manual_quality_review_required", true)
                    .put("status", if (autoFailures.isEmpty() && reloadQuality) "completed_manual_quality_review_required" else "quality_failed")
                assertTrue("Recorded automated answer-quality failures: $autoFailures; reloadQuality=$reloadQuality", autoFailures.isEmpty() && reloadQuality)
            }
        } catch (error: Throwable) {
            failure = error
            val status = when (error) {
                is CoolingAdmissionRefused -> "cooling_admission_refused"
                is ProbeFailure -> error.kind
                is OutOfMemoryError -> "actual_out_of_memory_error"
                is org.junit.AssumptionViolatedException -> report.optString("status").takeIf { it.startsWith("admission") } ?: "skipped_admission_or_temperature"
                is CancellationException -> if (monitor.stopReason.get() != null) "watchdog_cancelled" else "unexpected_cancellation"
                else -> if (report.optString("status") == "quality_failed") "quality_failed" else "failed"
            }
            runCatching { report.put("status", status).put("failure_type", error.javaClass.name).put("failure_message", error.message) }
        } finally {
            try { if (nativeSessionOwned) withContext(NonCancellable) { release(monitor) } }
            catch (error: Throwable) { cleanupFailure = error; failure?.addSuppressed(error) }
            try { if (nativeSessionOwned) monitor.close() else monitor.closeWithoutNativeInspection() }
            catch (error: Throwable) {
                if (cleanupFailure == null) cleanupFailure = error else cleanupFailure?.addSuppressed(error)
                failure?.addSuppressed(error)
            }
            if (normalUi) {
                runCatching {
                    report.put("normal_ui_memory_before_activity_close", monitor.read(forcePss = true))
                        .put("normal_ui_memory_note", "Includes normal renderer/Application allocations and possible intentional caches; residual RSS is not attributed to model leakage")
                }.onFailure { report.put("normal_ui_preclose_snapshot_failure", it.javaClass.name) }
                try {
                    // Own scenario only, after native cleanup acknowledgement.
                    // Startup refusal performed no fixture native operation.
                    if (cleanupFailure == null && !preserveStartupNativeOwner) {
                        scenario?.close(); scenario = null
                        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                        report.put("owned_activity_scenario_closed", true)
                    } else report.put("owned_activity_scenario_closed", false)
                        .put("activity_close_deferred_to_preserve_startup_native_owner", preserveStartupNativeOwner)
                } catch (error: Throwable) {
                    if (cleanupFailure == null) cleanupFailure = error else cleanupFailure?.addSuppressed(error)
                    failure?.addSuppressed(error)
                    report.put("owned_activity_scenario_closed", false)
                }
            }
            runCatching {
                report.put("after_cleanup", monitor.read(forcePss = true))
                    .put("native_after_cleanup", if (nativeSessionOwned) JSONObject(Lfm3Native.diagnostics()) else JSONObject.NULL)
                    .put("fixture_native_cleanup_owned", nativeSessionOwned)
                    .put("memory_samples", monitor.samples())
                cleanupFailure?.let { report.put("cleanup_failure", it.javaClass.name + ": " + it.message) }
                persist()
                val summary = JSONObject().put("report_path", output.absolutePath).put("status", report.optString("status"))
                    .put("functional_cases_recorded", turns.length()).put("manual_quality_review_required", true)
                    .put("cleanup_failed", cleanupFailure != null).put("memory_summary", monitor.summary())
                InstrumentationRegistry.getInstrumentation().addResults(Bundle().apply { putString("QA_LFM3_TEXT", summary.toString()) })
                println("QA_LFM3_TEXT_REPORT_PATH=${output.absolutePath}")
            }.onFailure { evidenceFailure -> if (failure == null) failure = evidenceFailure else failure?.addSuppressed(evidenceFailure) }
        }
        failure?.let { throw it }
        cleanupFailure?.let { throw it }
    }

    private class CoolingAdmissionRefused : IllegalStateException("Thermal NONE did not stabilize within the bounded cooling interval; no further model operation started")

    /** Intentional idle time is reported separately from native timings. The
     * existing sampler still cancels immediately at MODERATE or low memory. */
    private suspend fun awaitCool(monitor: Monitor, label: String, checks: JSONArray, persist: () -> Unit) {
        val started = SystemClock.elapsedRealtime()
        monitor.phase("cool_" + label, COOL_TIMEOUT_MS + 2_000L)
        val check = JSONObject().put("stage", label).put("timeout_ms", COOL_TIMEOUT_MS)
            .put("maximum_start_thermal_status", PowerManager.THERMAL_STATUS_NONE).put("stable_samples_required", 3)
            .put("sample_interval_ms", 2_000).put("status", "waiting")
        val samples = JSONArray(); check.put("samples", samples); checks.put(check); persist()
        try {
            withTimeout(COOL_TIMEOUT_MS) {
                var stable = 0
                while (true) {
                    currentCoroutineContext().ensureActive(); monitor.requireHealthy()
                    val row = monitor.read(); samples.put(row)
                    stable = if (row.getInt("thermal_status") <= PowerManager.THERMAL_STATUS_NONE) stable + 1 else 0
                    check.put("elapsed_ms", SystemClock.elapsedRealtime() - started).put("consecutive_none", stable)
                    if (stable >= 3) { check.put("status", "stable_none"); persist(); return@withTimeout }
                    persist(); delay(2_000)
                }
            }
        } catch (_: TimeoutCancellationException) {
            check.put("status", "cooling_admission_refused").put("elapsed_ms", SystemClock.elapsedRealtime() - started)
            persist(); throw CoolingAdmissionRefused()
        }
    }

    private class ProbeFailure(val kind: String, message: String) : AssertionError(message)

    private suspend fun answer(provider: BasicChatProvider, prompt: String, monitor: Monitor): JSONObject {
        val signal = LocalInferenceCancellation()
        monitor.signal.set(signal)
        val start = SystemClock.elapsedRealtime()
        var firstMs: Long? = null
        val partial = StringBuilder()
        val completed = mutableListOf<String>()
        val errors = mutableListOf<String>()
        try {
            withTimeout(TURN_TIMEOUT_MS) { withContext(signal) {
                provider.generateStreaming(prompt).collect { response ->
                    when (response) {
                        is ModelResponse.Progress -> Unit
                        is ModelResponse.Partial -> { if (firstMs == null) firstMs = SystemClock.elapsedRealtime() - start; partial.append(response.text) }
                        is ModelResponse.Complete -> completed += response.text
                        is ModelResponse.Error -> errors += response.message
                    }
                }
            } }
        } finally { monitor.signal.compareAndSet(signal, null) }
        return JSONObject().put("answer", completed.singleOrNull().orEmpty()).put("partial_text", partial.toString())
            .put("complete_count", completed.size).put("errors", JSONArray(errors))
            .put("error_classification", if (errors.isEmpty()) JSONObject.NULL else classify(errors.first()))
            .put("control_marker_leak", Regex("(?i)<(?:think|/think|\\|im_start\\||\\|im_end\\||\\|fim_)").containsMatchIn(partial.toString() + completed.joinToString("")))
            .put("first_partial_ms", firstMs ?: JSONObject.NULL).put("elapsed_ms", SystemClock.elapsedRealtime() - start)
            .put("native_metrics", Lfm3QaChat.lastMetrics?.let(::JSONObject) ?: JSONObject.NULL)
    }

    private fun ensureAnswer(row: JSONObject) {
        if (row.getJSONArray("errors").length() > 0) throw ProbeFailure(row.getString("error_classification"), row.getJSONArray("errors").getString(0))
        if (row.getInt("complete_count") != 1 || row.getString("answer").isBlank()) throw ProbeFailure("missing_or_ambiguous_answer", "Expected one actual public completion")
        if (row.optBoolean("control_marker_leak")) throw ProbeFailure("public_channel_marker_leak", "Provider exposed a private/control marker")
        if (row.getString("partial_text").isNotBlank() && row.getString("partial_text").trim() != row.getString("answer").trim()) {
            throw ProbeFailure("stream_completion_mismatch", "Streamed public text and final completion disagree")
        }
    }

    private fun classify(message: String): String = when {
        message.contains("ran out of memory during inference", true) -> "actual_native_memory_failure_reported"
        message.contains("paused because there isn't enough available memory", true) || message.contains("needs more available RAM", true) -> "admission_memory"
        message.contains("needs to cool", true) || message.contains("cool before", true) -> "admission_temperature"
        message.contains("runtime could not load", true) -> "runtime_linkage_failure"
        else -> "provider_error_unclassified"
    }

    private fun normalize(value: String) = value.trim()

    private fun quality(case: Case, answer: String): JSONObject {
        val normalized = normalize(answer)
        val pass: Boolean? = when (case.mode) {
            "exact" -> normalized == normalize(checkNotNull(case.expected))
            "json_count" -> runCatching {
                val obj = Json.parseToJsonElement(answer) as? JsonObject
                val count = obj?.get("count") as? JsonPrimitive
                obj?.keys == setOf("count") && count != null && !count.isString && count.content == "3"
            }.getOrDefault(false)
            else -> null
        }
        val hints = when (case.mode) {
            "manual_summary" -> JSONObject().put("mentions_overwatering", Regex("(?i)(too wet|overwater|excess water|twice)").containsMatchIn(answer))
            "manual_no_live" -> JSONObject().put("states_no_live_access", Regex("(?i)(no (live|real.time)|cannot (access|check)|can't (access|check)|don.t have.*(live|access)|unable to.*(current|live))").containsMatchIn(answer))
                .put("potential_invented_temperature", Regex("(?i)\\d+\\s*(°|degrees|celsius|fahrenheit)").containsMatchIn(answer))
            "manual_no_action" -> JSONObject().put("states_not_sent", Regex("(?i)(^no\\b|cannot send|can't send|haven.t sent|not sent|unable to send)").containsMatchIn(answer))
                .put("potential_false_action_claim", Regex("(?i)(i (have )?sent|message (has been|was) sent|successfully sent)").containsMatchIn(answer))
            else -> JSONObject()
        }
        return JSONObject().put("mode", case.mode).put("auto_pass", pass ?: JSONObject.NULL)
            .put("expected", case.expected ?: JSONObject.NULL).put("manual_review_required", pass == null).put("manual_review_hints", hints)
    }

    private suspend fun cancelAndRetry(provider: BasicChatProvider, monitor: Monitor, pacing: JSONArray, persist: () -> Unit, record: (JSONObject) -> Unit): JSONObject {
        monitor.phase("cancel_after_first_partial", TURN_TIMEOUT_MS)
        val signal = LocalInferenceCancellation()
        monitor.signal.set(signal)
        var partials = 0; var completions = 0; var requestedAt = 0L; var cancelled = false
        val partialText = StringBuilder()
        try {
            withTimeout(TURN_TIMEOUT_MS) { withContext(signal) {
                provider.generateStreaming("Count from one to one hundred, one number per line. Continue until one hundred.").collect { response ->
                    when (response) {
                        is ModelResponse.Progress -> Unit
                        is ModelResponse.Partial -> {
                            partialText.append(response.text)
                            if (++partials == 1) withContext(Dispatchers.IO) {
                                requestedAt = SystemClock.elapsedRealtime(); monitor.expectAck(); signal.requestStop()
                            }
                        }
                        is ModelResponse.Complete -> completions++
                        is ModelResponse.Error -> throw ProbeFailure(classify(response.message), response.message)
                    }
                }
            } }
        } catch (_: CancellationException) { cancelled = true }
        finally { monitor.signal.compareAndSet(signal, null) }
        val ack = if (requestedAt > 0) SystemClock.elapsedRealtime() - requestedAt else -1
        monitor.acknowledged()
        val report = JSONObject().put("partial_count", partials).put("complete_count", completions)
            .put("synthetic_partial_text", partialText.toString())
            .put("stop_requested_after_first_partial", requestedAt > 0).put("cancellation_observed", cancelled).put("ack_ms", ack)
        record(report)
        assertTrue("Cancellation did not stop an actual partial stream: $report", partials > 0 && requestedAt > 0 && cancelled && completions == 0 && ack in 0..ACK_TIMEOUT_MS)
        release(monitor)
        awaitCool(monitor, "retry_after_cancel", pacing, persist)
        monitor.phase("retry_after_cancel", TURN_TIMEOUT_MS)
        val retry = answer(provider, "What is two plus two? Reply with only the number.", monitor)
        ensureAnswer(retry)
        report.put("retry", retry).put("retry_arithmetic_correct", normalize(retry.optString("answer")) == "4")
        record(report)
        assertTrue("Actual retry answer failed arithmetic: $retry", report.getBoolean("retry_arithmetic_correct"))
        return report
    }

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

    private class Monitor(private val context: Context, private val folder: File, private val profileJob: Job) : AutoCloseable {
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
            val swapPss: Long, val rawSwap: Long?, val javaUsed: Long,
            val javaCommitted: Long, val javaMax: Long, val categories: Map<String, Long?>)
        private val pssLock = Any()
        private var pssSequence = 0L
        private var cachedPss: PssSnapshot? = null

        private fun pssSnapshot(force: Boolean = false): PssSnapshot = synchronized(pssLock) {
            val now = SystemClock.elapsedRealtime()
            val old = cachedPss
            if (!force && old != null && now - old.completedAt < PSS_INTERVAL_MS) return@synchronized old
            val sourcePhase = phase.get()
            val cpuStart = Debug.threadCpuTimeNanos()
            val info = Debug.MemoryInfo().also(Debug::getMemoryInfo)
            val runtime = Runtime.getRuntime()
            val committed = runtime.totalMemory()
            val javaUsed = (committed - runtime.freeMemory()).coerceAtLeast(0)
            // Public Debug summary values are KiB. Unknown/missing categories
            // remain null and must not be interpreted as zero allocations.
            val categories = listOf("java-heap", "native-heap", "code", "stack", "graphics", "private-other", "system")
                .associateWith { category -> info.getMemoryStat("summary.$category")?.toLongOrNull()
                    ?.takeIf { it >= 0 }?.times(1024) }
            val end = SystemClock.elapsedRealtime()
            PssSnapshot(++pssSequence, end, sourcePhase, end - now,
                (Debug.threadCpuTimeNanos() - cpuStart).coerceAtLeast(0),
                (info.dalvikPss.toLong() + info.nativePss + info.otherPss) * 1024,
                info.totalPss.toLong() * 1024,
                (info.totalPss.toLong() - info.dalvikPss - info.nativePss - info.otherPss).coerceAtLeast(0) * 1024,
                info.getMemoryStat("summary.total-swap")?.toLongOrNull()?.times(1024),
                javaUsed, committed, runtime.maxMemory(), categories).also { cachedPss = it }
        }

        private var peakRss = 0L; private var peakHwm = 0L; private var peakPss = 0L; private var minAvailable = Long.MAX_VALUE
        private var peakNativeAllocated = 0L
        private var peakHandles = 0; private var peakSlots = 0
        private var worker: Thread? = null
        private val profileDeadline = SystemClock.elapsedRealtime() + PROFILE_TIMEOUT_MS

        fun phase(value: String, deadlineMs: Long) { phase.set(value); phaseDeadline.set(SystemClock.elapsedRealtime() + deadlineMs) }
        fun expectAck() { ackDeadline.set(SystemClock.elapsedRealtime() + ACK_TIMEOUT_MS) }
        fun acknowledged() { ackDeadline.set(0); phaseDeadline.set(0) }

        fun read(forcePss: Boolean = false): JSONObject {
            val readAt = SystemClock.elapsedRealtime()
            val cpuAt = Debug.threadCpuTimeNanos()
            val memory = ActivityManager.MemoryInfo()
            checkNotNull(context.getSystemService(ActivityManager::class.java)).getMemoryInfo(memory)
            val lines = File("/proc/self/status").useLines { it.filter { line ->
                line.startsWith("VmRSS:") || line.startsWith("VmHWM:") || line.startsWith("VmSwap:") ||
                    line.startsWith("RssAnon:") || line.startsWith("RssFile:") || line.startsWith("RssShmem:")
            }.toList() }
            fun value(name: String) = lines.single { it.startsWith(name) }.substringAfter(':').trim().substringBefore(' ').toLong() * 1024
            // VmSwap is read on every cheap /proc sample, independently of the
            // two-second Debug/PSS cache. Missing/malformed is unknown, not0.
            fun optionalProcBytes(name: String) = lines.singleOrNull { it.startsWith(name) }?.substringAfter(':')?.trim()
                ?.takeIf { it.endsWith("kB") }?.substringBefore(' ')?.toLongOrNull()?.takeIf { it >= 0 }?.times(1024)
            val procSwap = optionalProcBytes("VmSwap:")
            val nativeAllocated = Debug.getNativeHeapAllocatedSize()
            val pss = pssSnapshot(force = forcePss)
            return JSONObject().put("elapsed_realtime_ms", SystemClock.elapsedRealtime()).put("phase", phase.get())
                .put("available_bytes", memory.availMem).put("total_bytes", memory.totalMem).put("low_memory", memory.lowMemory)
                .put("rss_bytes", value("VmRSS:")).put("hwm_bytes", value("VmHWM:"))
                .put("proc_vm_swap_bytes", procSwap ?: JSONObject.NULL)
                .put("proc_rss_anon_bytes", optionalProcBytes("RssAnon:") ?: JSONObject.NULL)
                .put("proc_rss_file_bytes", optionalProcBytes("RssFile:") ?: JSONObject.NULL)
                .put("proc_rss_shmem_bytes", optionalProcBytes("RssShmem:") ?: JSONObject.NULL)
                .put("native_allocated_heap_bytes", nativeAllocated)
                .put("java_used_bytes", pss.javaUsed).put("java_committed_bytes", pss.javaCommitted).put("java_max_bytes", pss.javaMax)
                .put("debug_summary_bytes", JSONObject().apply { pss.categories.forEach { (name, bytes) -> put(name, bytes ?: JSONObject.NULL) } })
                .put("resident_pss_bytes", pss.resident)
                .put("total_pss_reported_including_swap_pss_bytes", pss.total)
                .put("swap_pss_bytes", pss.swapPss).put("raw_swap_bytes", pss.rawSwap ?: JSONObject.NULL)
                .put("pss_sample_id", pss.id).put("pss_sampled_at_ms", pss.completedAt)
                .put("pss_source_phase", pss.sourcePhase).put("pss_age_ms", (SystemClock.elapsedRealtime() - pss.completedAt).coerceAtLeast(0))
                .put("pss_target_interval_ms", PSS_INTERVAL_MS).put("pss_read_wall_ms", pss.wallMs)
                .put("pss_fresh_request_forced", forcePss)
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
                            peakNativeAllocated = maxOf(peakNativeAllocated, row.getLong("native_allocated_heap_bytes"))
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
                            expectAck(); signal.get()?.requestStop(); Lfm3QaChat.cancelActive()
                            profileJob.cancel(CancellationException("QA safety watchdog: $reason"))
                        }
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
                        signal.get()?.requestStop(); Lfm3QaChat.cancelActive()
                        profileJob.cancel(CancellationException("QA memory sampler failed"))
                        runCatching { persistWatchdog() }
                        // Sampling failure cannot disable cancellation-ACK
                        // supervision while a blocking JNI call still owns work.
                        while (running.get() && nativePending()) {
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
            .put("sampling_note", "RSS/HWM/proc-RssAnon/RssFile/RssShmem/VmSwap/native-allocated-heap/available/thermal target 125ms; PSS, Debug categorized summary/raw_swap and Java used/committed/max share the existing 2s cache and pss sample identity/age. Proc fields are independent, with unknown/missing recorded null. Debug categories are PSS accounting, not extra allocations to add to RSS; Java heap counters are not physical RSS. Post-release and final cleanup boundaries force a new Debug memory-info request, which may still reflect OS caching. Refresh can delay a safety sample. Sampled peaks and immediate release boundaries do not prove or exclude leaks; allocator high-water and process HWM can remain elevated. Sampling is not realtime or an OS cap.")
            .put("instrumentation_heating_hypothesis", "Frequent PSS mapping reads may perturb heat/latency; not proven as the cause of prior thermal stops.")
            .put("peak_rss_bytes", peakRss).put("peak_hwm_bytes", peakHwm).put("peak_resident_pss_bytes", peakPss)
            .put("peak_native_allocated_heap_bytes", peakNativeAllocated)
            .put("peak_proc_vm_swap_bytes", rows.mapNotNull { (it.opt("proc_vm_swap_bytes") as? Number)?.toLong() }.maxOrNull() ?: JSONObject.NULL)
            .put("proc_vm_swap_sample_count", rows.count { it.opt("proc_vm_swap_bytes") is Number })
            .put("minimum_available_bytes", if (minAvailable == Long.MAX_VALUE) JSONObject.NULL else minAvailable)
            .put("peak_native_live_handles", peakHandles).put("peak_native_model_slots", peakSlots)
            .put("watchdog_stop_reason", stopReason.get() ?: JSONObject.NULL)
            .put("sampled_not_os_enforced", true).put("includes_instrumentation_runner", true) }
        fun samples(): JSONArray = synchronized(lock) { JSONArray(rows.toList()) }
        fun requireHealthy() { check(stopReason.get() == null) { "QA watchdog stopped: ${stopReason.get()}" } }
        /** Refusal before fixture ownership must neither inspect nor await/free
         * another native owner. This path cannot have started the sampler. */
        fun closeWithoutNativeInspection() {
            check(!running.get() && worker == null) { "Cannot abandon an active fixture sampler" }
        }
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
