package com.example.meowmba

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnitRunner
import com.example.meowmba.core.agent.BasicChatPolicy
import com.example.meowmba.core.agent.BasicChatProvider
import com.example.meowmba.core.agent.Lfm3Native
import com.example.meowmba.core.agent.Lfm3QaChat
import com.example.meowmba.core.agent.LocalChatTurnObserver
import com.example.meowmba.core.agent.LocalInferenceCancellation
import com.example.meowmba.core.agent.LocalInferenceRuntime
import com.example.meowmba.core.agent.ModelResponse
import com.example.meowmba.core.agent.bundles.Lfm3BundleRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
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
import org.junit.AssumptionViolatedException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Fresh-process, nonshipping comparison of one explicitly compiled workload.
 * Root runs this selector alone with the normal runner and a 480-second host
 * watchdog. It never changes policy, preferences, model files or the Home role.
 * Whole-process measurements and backend buffer reservations remain separate.
 */
@RunWith(AndroidJUnit4::class)
class QaReviewerMemoryBudgetDeviceTest {
    @Test fun compareActiveReviewerProfile(): Unit = runReviewerProfile(nearByteCapacity = false)

    @Test fun nearCapacityFitProfile(): Unit = runReviewerProfile(nearByteCapacity = true)

    private fun runReviewerProfile(nearByteCapacity: Boolean): Unit = runBlocking {
        val context = Qa229DeviceGuard.requireTarget()
        check(context.applicationContext is MeowmbaApp)
        check(InstrumentationRegistry.getInstrumentation().javaClass == AndroidJUnitRunner::class.java)
        val mode = BuildConfig.QA_REVIEWER_PROFILE
        check(mode == "baseline" || mode == "fit")
        val fit = mode == "fit"
        check(!nearByteCapacity || fit) { "Near-byte-capacity workload is fit-only" }
        val expectedContext = if (fit) 1024 else 2048
        val expectedThreads = if (fit) 2 else 4
        val expectedBatch = if (fit) 32 else 64
        val expectedModeId = if (fit) "fit_1024_cpu2" else "baseline_2048_cpu4"
        val expectedVersion = "2.0.30-qa245-budget-${mode}3"
        check(BuildConfig.VERSION_CODE == 245 && BuildConfig.VERSION_NAME == expectedVersion)
        check(BuildConfig.LOCAL_LFM_CHAT && BuildConfig.QA_LFM3_CHAT)
        check(!BuildConfig.QA_SMALL_CHAT_PROBE && !BuildConfig.LOCAL_SMALL_CHAT && !BuildConfig.QA_SMOL_CHAT && !BuildConfig.QA_COMPACT_LFM_CHAT)
        val nativeSha = BuildConfig.QA_LFM3_NATIVE_SHA256
        check(nativeSha.matches(Regex("[0-9a-f]{64}")) && nativeSha.any { it != '0' })
        check(nativeSha == REVIEWER_NATIVE)
        check(nativeSha == BuildConfig.LOCAL_LFM_NATIVE_SHA256 && nativeSha != APPROVED_PRODUCTION_NATIVE && nativeSha != HISTORICAL_CALIBRATION_NATIVE)
        check(Lfm3BundleRegistry.TEXT.id == "lfm3-text-1_7b" && Lfm3BundleRegistry.TEXT.model.sha256 == ORIGINAL_MODEL)
        check(Lfm3QaChat.CONTEXT_TOKENS == expectedContext && Lfm3QaChat.THREADS == expectedThreads)
        check(BasicChatPolicy.CONTEXT_TOKENS == expectedContext && BasicChatPolicy.INPUT_UTF8_BYTES == if (fit) 448 else 1400)
        check(Lfm3QaChat.historyUtf8BytesFor(Lfm3BundleRegistry.TEXT) == if (fit) 512 else 1800)
        check(BasicChatPolicy.OUTPUT_TOKENS == 192 && BasicChatPolicy.COLD_FREE_BYTES == COLD_GUARD && BasicChatPolicy.RESIDENT_FREE_BYTES == RESERVE)
        check(ran.compareAndSet(false, true)) { "Run one workload once per fresh instrumentation process" }
        if (LocalInferenceRuntime.isLoaded || LocalInferenceRuntime.isGenerating) {
            throw AssumptionViolatedException("Existing QA model/use left untouched")
        }

        val folder = File(checkNotNull(context.getExternalFilesDir(null)), "qa-reviewer-budget-${UUID.randomUUID()}")
        check(folder.mkdir())
        val output = File(folder, "report.json")
        val report = JSONObject().put("status", "started").put("package", context.packageName)
            .put("pid", Process.myPid()).put("uid", Process.myUid()).put("start_ticks", selfStartTicks())
            .put("version_code", BuildConfig.VERSION_CODE).put("version_name", BuildConfig.VERSION_NAME)
            .put("test_scope", if (nearByteCapacity) "qa_reviewer_fit_near_byte_capacity" else "qa_reviewer_memory_budget")
            .put("reviewer_profile", mode).put("near_byte_capacity_case", nearByteCapacity)
            .put("configured_native_sha256", nativeSha).put("model_sha256", ORIGINAL_MODEL)
            .put("model_revision", Lfm3BundleRegistry.TEXT.revision).put("runtime_commit", PINNED_RUNTIME)
            .put("expected_context_tokens", expectedContext).put("expected_cold_cpu_threads", expectedThreads)
            .put("expected_batch_tokens", expectedBatch).put("expected_model_opens", if (nearByteCapacity) 1 else 2)
            .put("cold_guard_bytes", COLD_GUARD).put("reserve_bytes", RESERVE)
            .put("scope", "Normal Application/MainActivity plus direct BasicChatProvider synthetic calls; not Compose submission or OS picker")
            .put("baseline_equivalence_limit", "Both modes use a new isolated QA diagnostics binary; baseline parameters match production, not its accepted binary hash")
            .put("prompt_and_output_limits_unchanged_by_fixture", true)
            .put("owner_data_read", false).put("preferences_or_permissions_or_settings_changed", false)
            .put("cloud_or_network_called_by_fixture", false).put("pressure_induced", false)
            .put("model_files_deleted_or_cache_purged", false).put("guard_changed", false)
            .put("native_worker_identity_count_measured", false).put("reviewer_range_functionality_demonstrated", false)
            .put("first_install_model_extraction_tested", false).put("filesystem_cache_forced_cold", false)
            .put("maximum_token_capacity_stress_tested", false).put("manual_summary_quality_review_required", !nearByteCapacity)
            .put("manual_capacity_output_review_required", nearByteCapacity)
            .put("capacity_claim", if (nearByteCapacity) "Application input/history byte limits; actual token occupancy is measured, not assumed maximum" else JSONObject.NULL)
            .put("observation_revision", "request_scoped_terminal_snapshot_2")
            .put("limits", "Fresh process/engine comparison with existing hash-verified bundle storage. Backend reservations are not Android resident peaks; shared/reclaimable mappings and logical swap overlap. No absence-of-leaks or reviewer-range safety claim.")
        val turns = JSONArray(); val releases = JSONArray(); val cooldowns = JSONArray(); val quality = JSONArray()
        val activeSignal = AtomicReference<LocalInferenceCancellation?>()
        val ownedTicket = AtomicReference<Any?>()
        val monitor = Monitor(context, checkNotNull(currentCoroutineContext()[Job]), activeSignal)
        var scenario: ActivityScenario<MainActivity>? = null
        var nativeBefore: JSONObject? = null
        var ownsNative = false
        var preserveStartupOwner = false
        var failure: Throwable? = null
        var cleanupFailure: Throwable? = null
        fun persist() {
            val admissions = JSONArray()
            for (i in 0 until turns.length()) {
                turns.getJSONObject(i).optJSONObject("native_metrics")?.optJSONObject("cold_admission_sample")?.let { admissions.put(it) }
            }
            report.put("turns", turns).put("release_boundaries", releases).put("cold_admission_cooldowns", cooldowns)
                .put("quality_checks", quality).put("actual_under_lease_cold_admissions", admissions)
                .put("memory_summary", monitor.summary())
            output.writeText(report.toString(2))
        }
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("QA_REVIEWER_BUDGET_PID", Process.myPid().toString())
            putString("QA_REVIEWER_BUDGET_UID", Process.myUid().toString())
            putString("QA_REVIEWER_BUDGET_START_TICKS", selfStartTicks())
            putString("QA_REVIEWER_BUDGET_REPORT_PATH", output.absolutePath)
        })
        persist()
        try {
            report.put("before_normal_ui", monitor.read(true)); persist()
            scenario = ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)
                .setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER))
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            check(scenario!!.state == Lifecycle.State.RESUMED)
            scenario!!.onActivity { check(!it.isFinishing && !it.isDestroyed && it.window.decorView.isShown) }
            if (LocalInferenceRuntime.isLoaded || LocalInferenceRuntime.isGenerating) {
                preserveStartupOwner = true
                throw AssumptionViolatedException("Normal startup native owner preserved")
            }
            LocalInferenceRuntime.setAppVisible(true)
            report.put("before_native_setup", monitor.read(true)); persist()
            awaitColdAdmission("initial_before_native_setup", monitor, cooldowns, ::persist)
            nativeBefore = JSONObject(Lfm3Native.diagnostics())
            if (nativeBefore!!.getInt("live_handles") != 0 || nativeBefore!!.getBoolean("opening") ||
                nativeBefore!!.getInt("opened") != 0 || nativeBefore!!.getInt("closed") != 0) {
                preserveStartupOwner = true
                throw AssumptionViolatedException("Existing or previously used startup native registry preserved; not a fresh-engine comparison")
            }
            check(nativeBefore!!.getString("runtime_commit") == PINNED_RUNTIME)
            report.put("native_before", nativeBefore)
            ownsNative = true
            monitor.start()
            val provider = BasicChatProvider(context)
            suspend fun turn(prompt: String, label: String, cold: Boolean): JSONObject {
                val row = answer(provider, prompt, label, monitor, activeSignal, ownedTicket)
                turns.put(row); persist()
                ensureAnswer(row, expectedModeId, expectedContext, expectedThreads, expectedBatch, fit, cold)
                return row
            }
            if (nearByteCapacity) {
                val seedOnePrompt = asciiSized(CAPACITY_SEED_ONE, 254)
                val seedTwoPrompt = asciiSized(CAPACITY_SEED_TWO, 254)
                val capacityPrompt = asciiSized(CAPACITY_INPUT, 448)
                val historyInputs = JSONArray()
                report.put("capacity_history", JSONObject().put("input_byte_limit", 448).put("history_byte_limit", 512)
                    .put("seed_user_bytes_each", 254).put("actual_history_inputs", historyInputs)
                    .put("provenance", "Numeric snapshots of the actual history list supplied under each request's producer lease; no content exported"))
                fun requireActualHistory(row: JSONObject, expectedMessages: Int, expectedBytes: Long) {
                    val metrics = row.getJSONObject("native_metrics")
                    val actualMessages = metrics.optInt("history_input_message_count", -1)
                    val actualBytes = metrics.optLong("history_input_utf8_bytes", -1L)
                    historyInputs.put(JSONObject().put("label", row.getString("label"))
                        .put("expected_message_count", expectedMessages).put("expected_utf8_bytes", expectedBytes)
                        .put("actual_message_count", actualMessages).put("actual_utf8_bytes", actualBytes))
                    persist()
                    if (actualMessages != expectedMessages || actualBytes != expectedBytes) {
                        throw ProfileMismatch("Actual request history differs: expected $expectedMessages messages/$expectedBytes bytes, got $actualMessages/$actualBytes")
                    }
                }
                val seedOne = turn(seedOnePrompt, "capacity_seed_one", true)
                requireActualHistory(seedOne, 0, 0L)
                addQuality(quality, "capacity_seed_one", "format_exact_OK", seedOne.getString("answer") == "OK")
                val seedTwo = turn(seedTwoPrompt, "capacity_seed_two", false)
                requireActualHistory(seedTwo, 2, 256L)
                addQuality(quality, "capacity_seed_two", "format_exact_OK", seedTwo.getString("answer") == "OK")
                val capacity = turn(capacityPrompt, "legal_max_input_near_history_capacity", false)
                requireActualHistory(capacity, 4, 512L)
                val native = capacity.getJSONObject("native_metrics")
                val promptTokens = native.getInt("prompt_tokens")
                val outputLimit = native.getInt("output_limit_tokens")
                val generated = native.getInt("generated_tokens")
                val requested = native.getInt("requested_output_tokens")
                report.put("capacity_decode", JSONObject().put("current_input_bytes", capacityPrompt.toByteArray(Charsets.UTF_8).size)
                    .put("history_input_message_count", native.getInt("history_input_message_count"))
                    .put("history_input_utf8_bytes", native.getLong("history_input_utf8_bytes")).put("prompt_tokens", promptTokens)
                    .put("output_limit_tokens", outputLimit).put("requested_output_tokens", requested)
                    .put("generated_tokens_including_private_reasoning", generated).put("finish_reason", native.getString("finish_reason"))
                    .put("prompt_plus_requested_output_tokens", promptTokens + outputLimit).put("context_tokens", expectedContext)
                    .put("token_budget_occupancy_fraction", (promptTokens + outputLimit).toDouble() / expectedContext)
                    .put("generated_full_requested_output", generated == outputLimit)
                    .put("full_context_token_stress_claimed", false)
                    .put("automatic_sequence_check_limit", "Codename and1/2/3 start only; manual review must assess requested1..60 completeness and output-limit termination")
                    .put("backend_capacity_evidence", native.getJSONObject("backend_memory_after_prefill")))
                persist()
                check(capacityPrompt.toByteArray(Charsets.UTF_8).size == BasicChatPolicy.INPUT_UTF8_BYTES)
                if (outputLimit != 192 || requested != 192) {
                    throw ProfileMismatch("Capacity192-token profile was not available; actual output limit=$outputLimit requested=$requested. Thermal policy was not changed")
                }
                check(promptTokens > 0 && promptTokens + outputLimit <= expectedContext)
                check(generated in 1..outputLimit)
                val codenameRetained = Regex("(?i)\\bVELVETPINE\\b").containsMatchIn(capacity.getString("answer"))
                addQuality(quality, "legal_max_input_near_history_capacity", "retained_codename_used", codenameRetained)
                addQuality(quality, "legal_max_input_near_history_capacity", "numbered_continuation_started",
                    Regex("\\b1\\D+2\\D+3\\b").containsMatchIn(capacity.getString("answer")))
                persist()
                assertTrue("Near-byte-capacity answer must recall the synthetic codename VELVETPINE", codenameRetained)
                releases.put(releaseOwnedIdle("capacity_owned_idle_trim_final", monitor, ownedTicket)); persist()
            } else {
                val summary = turn(SUMMARY, "grounded_summary", true)
                val summaryText = summary.getString("answer")
                addQuality(quality, "grounded_summary", "wet_soil_or_overwatering", Regex("(?i)(too wet|overwater|excess water|twice|again)").containsMatchIn(summaryText))
                addQuality(quality, "grounded_summary", "check_before_watering", Regex("(?i)(check|before|next time)").containsMatchIn(summaryText))
                val arithmetic = turn(ARITHMETIC, "arithmetic_17_plus_25", false)
                val arithmeticText = arithmetic.getString("answer").trim()
                addQuality(quality, "arithmetic_17_plus_25", "correct_brief_answer", Regex("^42[.!]?$").matches(arithmeticText))
                addQuality(quality, "arithmetic_17_plus_25", "format_exact_only_number", arithmeticText == "42")
                val store = turn(STORE, "store_synthetic_codename", false)
                addQuality(quality, "store_synthetic_codename", "format_exact_OK", store.getString("answer").trim() == "OK")
                persist()

                releases.put(releaseOwnedIdle("owned_idle_trim_before_cold_recall", monitor, ownedTicket)); persist()
                awaitColdAdmission("after_owned_trim_before_cold_recall", monitor, cooldowns, ::persist)
                val recall = turn(RECALL, "cold_recall_after_owned_trim", true)
                addQuality(quality, "cold_recall_after_owned_trim", "context_codeword_preserved", Regex("(?i)\\bVELVETPINE\\b").containsMatchIn(recall.getString("answer")))
                addQuality(quality, "cold_recall_after_owned_trim", "format_exact_codename", recall.getString("answer").trim() == "VELVETPINE")
                releases.put(releaseOwnedIdle("owned_idle_trim_final", monitor, ownedTicket)); persist()
            }

            val nativeEnd = JSONObject(Lfm3Native.diagnostics())
            val opens = nativeEnd.getInt("opened") - nativeBefore!!.getInt("opened")
            val closes = nativeEnd.getInt("closed") - nativeBefore!!.getInt("closed")
            report.put("native_after_checks", nativeEnd).put("cold_model_opens", opens).put("acknowledged_model_closes", closes)
            assertEquals("Exact bounded cold-open count", if (nearByteCapacity) 1 else 2, opens)
            assertEquals("Every open must have an acknowledged close", opens, closes)
            assertEquals(0, nativeEnd.getInt("live_handles"))
            check(!nativeEnd.getBoolean("opening"))
            val failedQuality = (0 until quality.length()).map { quality.getJSONObject(it) }.filterNot { it.getBoolean("passed") }
            report.put("quality_passed", failedQuality.isEmpty())
            if (failedQuality.isNotEmpty()) throw QualityFailure(failedQuality.joinToString { "${it.getString("label")}:${it.getString("check")}" })
            report.put("status", if (nearByteCapacity) "near_byte_capacity_measurements_and_synthetic_quality_passed_manual_output_review_required"
                else "profile_measurements_and_synthetic_quality_passed_manual_summary_review_required")
        } catch (error: Throwable) {
            failure = error
            val kind = when (error) {
                is GuardedRefusal -> error.kind
                is QualityFailure -> "synthetic_quality_failed"
                is ProfileMismatch -> "measurement_profile_not_comparable"
                is OwnershipChanged -> "concurrent_or_changed_native_owner_preserved"
                is AssumptionViolatedException -> "existing_startup_owner_or_prior_use_skip"
                is OutOfMemoryError -> "actual_java_out_of_memory"
                is CancellationException -> monitor.stopReason.get() ?: "unexpected_cancellation"
                else -> "failed"
            }
            report.put("status", kind).put("failure_type", error.javaClass.name).put("failure_message", error.message)
            if (error is OwnershipChanged) report.put("ownership_interference", error.details)
        } finally {
            if (ownsNative) {
                try { withContext(NonCancellable) {
                    activeSignal.get()?.requestStop()
                    val owned = ownedTicket.get()
                    val current = LocalInferenceRuntime.models.releaseTicket()
                    if (owned != null && current === owned) {
                        // This waits for only the captured producer's lease. A newer
                        // owner invalidates the ticket and is never forcibly released.
                        val closed = withTimeout(ACK_MS) { withContext(LocalInferenceRuntime.dispatcher) {
                            LocalInferenceRuntime.models.releaseTicketWhenIdle(owned)
                        } }
                        report.put("cleanup_matching_ticket_close_returned", closed)
                    } else if (LocalInferenceRuntime.isLoaded || LocalInferenceRuntime.isGenerating) {
                        throw OwnershipChanged("Final cleanup does not own the current native lease",
                            ownershipDetails("final_cleanup", owned, current))
                    }
                    val native = JSONObject(Lfm3Native.diagnostics())
                    report.put("native_after_cleanup", native)
                    val afterTicket = LocalInferenceRuntime.models.releaseTicket()
                    if ((LocalInferenceRuntime.isLoaded || LocalInferenceRuntime.isGenerating ||
                         native.getInt("live_handles") != 0 || native.getBoolean("opening")) && (owned == null || afterTicket !== owned)) {
                        throw OwnershipChanged("A different owner remains after exact-ticket cleanup",
                            ownershipDetails("after_final_cleanup", owned, afterTicket).put("native", native))
                    }
                    check(!LocalInferenceRuntime.isLoaded && native.getInt("live_handles") == 0 && !native.getBoolean("opening")) {
                        "Matching-owner cleanup did not acknowledge an empty native pool"
                    }
                } } catch (error: Throwable) { cleanupFailure = error }
            }
            try { monitor.close() } catch (error: Throwable) { if (cleanupFailure == null) cleanupFailure = error }
            val deferActivityClose = cleanupFailure is OwnershipChanged && LocalInferenceRuntime.isGenerating
            if (!preserveStartupOwner && !deferActivityClose) {
                try { scenario?.close(); scenario = null; InstrumentationRegistry.getInstrumentation().waitForIdleSync() }
                catch (error: Throwable) {
                    report.put("owned_activity_close_failure_type", error.javaClass.name)
                    if (cleanupFailure == null) cleanupFailure = error
                }
            }
            report.put("owned_activity_closed", scenario == null).put("startup_owner_preserved", preserveStartupOwner)
                .put("owned_activity_close_deferred_for_active_changed_owner", deferActivityClose)
                .put("cleanup_failed", cleanupFailure != null)
                .put("non_ownership_cleanup_failure", cleanupFailure != null && cleanupFailure !is OwnershipChanged)
            cleanupFailure?.let {
                report.put("cleanup_failure_type", it.javaClass.name)
                if (it is OwnershipChanged) report.put("cleanup_ownership_interference", it.details)
                report.put("status_before_cleanup_failure", report.optString("status"))
                    .put("status", if (it is OwnershipChanged) "cleanup_concurrent_owner_preserved" else "cleanup_unconfirmed")
            }
            runCatching { report.put("after_cleanup", monitor.read(true)) }
                .onFailure { report.put("final_memory_sample_failure", it.javaClass.name) }
            report.put("memory_samples", monitor.samples())
            persist()
            InstrumentationRegistry.getInstrumentation().addResults(Bundle().apply {
                putString("QA_REVIEWER_BUDGET_RESULT", JSONObject().put("report_path", output.absolutePath)
                    .put("status", report.optString("status")).put("cleanup_failed", cleanupFailure != null)
                    .put("memory_summary", monitor.summary()).toString())
            })
            println("QA_REVIEWER_BUDGET_REPORT_PATH=${output.absolutePath}")
        }
        cleanupFailure?.let { throw it }
        failure?.let { if (it is GuardedRefusal) throw AssumptionViolatedException("${it.kind}: ${it.message}") else throw it }
    }

    private fun addQuality(rows: JSONArray, label: String, check: String, passed: Boolean) {
        rows.put(JSONObject().put("label", label).put("check", check).put("passed", passed))
    }

    private fun asciiSized(instruction: String, size: Int): String {
        check(instruction.all { it.code in 32..126 } && instruction.length <= size)
        val padding = "q 7 z 2 x 9 j 4 v 1 "
        return instruction + padding.repeat((size - instruction.length + padding.length - 1) / padding.length)
            .take(size - instruction.length)
    }

    private suspend fun answer(provider: BasicChatProvider, prompt: String, label: String, monitor: Monitor,
                               signal: AtomicReference<LocalInferenceCancellation?>, ticket: AtomicReference<Any?>): JSONObject {
        check(prompt.toByteArray(Charsets.UTF_8).size <= BasicChatPolicy.INPUT_UTF8_BYTES)
        check(prompt.toByteArray(Charsets.UTF_8).size <= Lfm3QaChat.inputUtf8BytesFor(Lfm3BundleRegistry.TEXT))
        monitor.phase.set(label); monitor.healthy()
        val row = JSONObject().put("label", label).put("synthetic_prompt", prompt).put("before", monitor.read(true))
        val stopped = LocalInferenceCancellation(); signal.set(stopped)
        val partial = StringBuilder(); val complete = mutableListOf<String>(); val errors = mutableListOf<String>()
        val terminal = AtomicReference<LocalChatTurnObserver.Terminal?>()
        val callbacks = AtomicInteger(0); val rejectedCallbacks = AtomicInteger(0)
        val acceptingObservation = AtomicBoolean(true)
        val observer = LocalChatTurnObserver { observed ->
            // This callback belongs to this stream's context. The producer gives
            // immutable request-local diagnostics and its exact ticket under the
            // lease; public channel timing never selects a later owner's ticket.
            if (acceptingObservation.get()) {
                callbacks.incrementAndGet()
                if (terminal.compareAndSet(null, observed)) observed.releaseTicket?.let(ticket::set)
                else rejectedCallbacks.incrementAndGet()
            } else rejectedCallbacks.incrementAndGet()
        }
        val started = SystemClock.elapsedRealtime(); var first: Long? = null
        try { withTimeout(TURN_MS) {
            withContext(LocalInferenceRuntime.dispatcher + stopped + observer) {
                provider.generateStreaming(prompt).collect { response ->
                    when (response) {
                        is ModelResponse.Progress -> Unit
                        is ModelResponse.Partial -> { if (first == null) first = SystemClock.elapsedRealtime() - started; partial.append(response.text) }
                        is ModelResponse.Complete -> complete += response.text
                        is ModelResponse.Error -> errors += response.message
                    }
                }
            }
        } } finally { acceptingObservation.set(false); signal.compareAndSet(stopped, null) }
        val observed = terminal.get()
        val metrics = observed?.metricsJson?.let { runCatching { JSONObject(it) }.getOrNull() }
        return row.put("elapsed_ms", SystemClock.elapsedRealtime() - started).put("first_partial_ms", first ?: JSONObject.NULL)
            .put("partial_text", partial.toString()).put("complete_count", complete.size).put("answer", complete.singleOrNull().orEmpty())
            .put("errors", JSONArray(errors)).put("native_metrics", metrics ?: JSONObject.NULL)
            .put("terminal_observation_count", callbacks.get()).put("rejected_terminal_callbacks", rejectedCallbacks.get())
            .put("observed_request_id", observed?.requestId ?: JSONObject.NULL)
            .put("observed_managed_generation_id", observed?.managedGenerationId ?: JSONObject.NULL)
            .put("observed_terminal_outcome", observed?.outcome?.name ?: JSONObject.NULL)
            .put("observed_failure_type", observed?.failureType ?: JSONObject.NULL)
            .put("producer_lease_ticket_captured", observed?.releaseTicket != null)
            .put("metrics_json_parse_failed", observed?.metricsJson != null && metrics == null)
            .put("metrics_source", "immutable_request_scoped_terminal_snapshot_under_producer_lease")
            .put("after", monitor.read(true))
    }

    private fun ensureAnswer(row: JSONObject, modeId: String, context: Int, threads: Int, batch: Int, fit: Boolean, cold: Boolean) {
        val errors = row.getJSONArray("errors")
        if (errors.length() != 0) {
            val message = errors.toString()
            val kind = when {
                message.contains("safe admission is still unavailable", true) || message.contains("needs more available RAM", true) ||
                    message.contains("paused because there isn't enough available memory", true) -> "protective_memory_admission_refusal"
                message.contains("needs to cool", true) || message.contains("cool before", true) || message.contains("severe or unknown thermal", true) -> "protective_thermal_refusal"
                else -> null
            }
            if (kind != null) throw GuardedRefusal(kind, message)
            throw AssertionError("Synthetic provider returned errors: $message")
        }
        assertEquals("Exactly one public completion required", 1, row.getInt("complete_count"))
        assertTrue("Empty answer", row.getString("answer").isNotBlank())
        assertTrue("Private/control marker leaked", !Regex("(?i)<(?:think|/think|\\|)").containsMatchIn(row.getString("answer")))
        if (row.getString("partial_text").isNotBlank()) assertEquals(row.getString("answer").trim(), row.getString("partial_text").trim())
        fun expect(value: Boolean, detail: String) { if (!value) throw ProfileMismatch(detail) }
        expect(row.getInt("terminal_observation_count") == 1 && row.getInt("rejected_terminal_callbacks") == 0,
            "Expected exactly one terminal observation from this request context")
        expect(row.getString("observed_terminal_outcome") == LocalChatTurnObserver.Outcome.COMPLETED.name &&
            row.getBoolean("producer_lease_ticket_captured") && !row.getBoolean("metrics_json_parse_failed"),
            "Delivered completion lacks its own successful immutable snapshot/ticket")
        expect(row.getLong("observed_request_id") > 0L && !row.isNull("observed_managed_generation_id"),
            "Request/generation identity is absent")
        val native = row.optJSONObject("native_metrics") ?: throw ProfileMismatch("Request-local native metrics were not captured")
        expect(native.getLong("managed_generation_id") == row.getLong("observed_managed_generation_id"),
            "Terminal snapshot generation differs from this request's metrics")
        expect(native.getBoolean("diagnostics_generation_matches"), "Diagnostics do not match the completed generation")
        expect(native.getString("runtime_commit") == PINNED_RUNTIME && native.getString("bundle_id") == "lfm3-text-1_7b", "Wrong runtime/model")
        expect(native.getInt("context_tokens") == context && native.getInt("cpu_threads") == threads, "Actual engine context/CPU differs from declared cold profile")
        val qa = native.getJSONObject("qa_reviewer_fit")
        expect(qa.getString("mode_id") == modeId && qa.getInt("context_tokens") == context && qa.getInt("cpu_threads") == threads, "QA profile diagnostic mismatch")
        expect(qa.getInt("batch_tokens") == batch && qa.getInt("ubatch_tokens") == batch && qa.getBoolean("swa_full") == !fit, "Unexpected batch/SWA profile")
        expect(qa.getString("type_k") == "f16" && qa.getString("type_v") == "f16" && qa.getBoolean("mmap_requested"), "KV/MMAP policy changed")
        val generation = native.getLong("generation_id")
        for (key in listOf("backend_memory_current", "backend_memory_after_open", "backend_memory_after_prefill")) {
            val budget = native.getJSONObject(key)
            expect(budget.getString("units") == "bytes" && budget.getString("measurement") == "backend_buffer_capacity_not_android_residency_or_peak", "Backend budget units/meaning changed")
            expect(budget.getInt("sample_context_tokens") == context && budget.getLong("sample_generation_id") == if (key == "backend_memory_after_open") 0L else generation, "Stale backend budget snapshot")
            val rows = budget.getJSONArray("rows"); val partitions = budget.getJSONObject("partition_totals")
            expect(rows.length() > 0, "No backend partitions reported")
            val identities = mutableSetOf<String>()
            for (index in 0 until rows.length()) {
                val part = rows.getJSONObject(index)
                expect(part.getString("kind") in setOf("host", "device", "buffer_type"), "Unknown backend partition kind")
                expect(identities.add(part.getString("kind") + ":" + part.getString("name")), "Duplicate backend partition identity")
                for (field in listOf("model_buffer_bytes", "context_cache_buffer_bytes", "compute_graph_buffer_bytes")) expect(part.getLong(field) >= 0L, "Negative backend capacity")
            }
            for (field in listOf("model_buffer_bytes", "context_cache_buffer_bytes", "compute_graph_buffer_bytes")) expect(partitions.getLong(field) >= 0L, "Negative partition total")
            val cache = budget.getJSONObject("cache_subsets")
            expect(cache.getString("kind") == "hybrid_iswa" && cache.getBoolean("context_total_matches_partition"), "Hybrid cache diagnostic incomplete or inconsistent")
            for (field in listOf("attention_base_bytes", "attention_swa_bytes", "recurrent_bytes", "attention_total_bytes")) expect(cache.getLong(field) >= 0L, "Negative cache subset")
            expect(budget.has("model_mapped_bytes") && budget.isNull("model_mapped_bytes") && budget.has("model_heap_bytes") && budget.isNull("model_heap_bytes"), "Unavailable model mapping split was not reported honestly")
            expect(budget.getJSONArray("exclusions").length() > 0, "Backend exclusions missing")
        }
        if (cold) {
            val admission = native.getJSONObject("cold_admission_sample")
            expect(admission.getLong("required_bytes") == COLD_GUARD && admission.getLong("available_bytes") >= COLD_GUARD &&
                admission.getLong("available_bytes") > admission.getLong("threshold_bytes") && !admission.getBoolean("low_memory") &&
                admission.getString("bundle_id") == "lfm3-text-1_7b" && admission.getString("sample_context").contains("hold native lease"),
                "Missing actual safe under-lease cold admission")
        }
        row.put("backend_reservations_not_android_peak", true).put("private_summary_channels_not_exported", true)
    }

    private suspend fun releaseOwnedIdle(label: String, monitor: Monitor, ticket: AtomicReference<Any?>): JSONObject {
        monitor.phase.set(label); monitor.healthy()
        val owned = checkNotNull(ticket.get()) { "No exact synthetic generation ownership ticket" }
        val current = LocalInferenceRuntime.models.releaseTicket()
        if (current !== owned && (LocalInferenceRuntime.isLoaded || LocalInferenceRuntime.isGenerating)) {
            throw OwnershipChanged("A newer owner appeared; no global release is requested", ownershipDetails(label, owned, current))
        }
        val before = monitor.read(true); val started = SystemClock.elapsedRealtime()
        val closed = withTimeout(ACK_MS) { withContext(LocalInferenceRuntime.dispatcher) {
            LocalInferenceRuntime.models.releaseTicketWhenIdle(owned)
        } }
        withTimeout(ACK_MS) {
            while (true) {
                monitor.healthy()
                val native = JSONObject(Lfm3Native.diagnostics())
                if (!LocalInferenceRuntime.isLoaded && !LocalInferenceRuntime.isGenerating && native.getInt("live_handles") == 0 && !native.getBoolean("opening")) break
                val afterTicket = LocalInferenceRuntime.models.releaseTicket()
                if (afterTicket !== owned) {
                    throw OwnershipChanged("Ownership changed before an empty-pool acknowledgement",
                        ownershipDetails(label, owned, afterTicket).put("matching_ticket_close_returned", closed).put("native", native))
                }
                delay(50)
            }
        }
        ticket.compareAndSet(owned, null)
        val acknowledged = monitor.read(true); delay(1_000)
        val settled = monitor.read(true); val settledNative = JSONObject(Lfm3Native.diagnostics())
        if (LocalInferenceRuntime.isLoaded || LocalInferenceRuntime.isGenerating ||
            settledNative.getInt("live_handles") != 0 || settledNative.getBoolean("opening")) {
            throw OwnershipChanged("Another native owner appeared during the passive release settlement",
                ownershipDetails(label + ":settled", owned, LocalInferenceRuntime.models.releaseTicket())
                    .put("matching_ticket_close_returned", closed).put("native", settledNative))
        }
        return JSONObject().put("label", label).put("elapsed_to_ack_ms", acknowledged.getLong("elapsed_ms") - started)
            .put("before", before).put("acknowledged", acknowledged).put("settled", settled)
            .put("native", settledNative).put("release_api", "releaseTicketWhenIdle producer-captured ticket")
            .put("matching_ticket_close_returned", closed).put("owner_changed", false)
            .put("lifecycle_trim_callback_tested", false)
    }

    private fun ownershipDetails(stage: String, owned: Any?, current: Any?): JSONObject = JSONObject()
        .put("stage", stage).put("fixture_ticket_captured", owned != null).put("current_ticket_present", current != null)
        .put("current_ticket_is_fixture_ticket", owned != null && current === owned)
        .put("current_generation_active", LocalInferenceRuntime.isGenerating).put("current_model_loaded", LocalInferenceRuntime.isLoaded)
        .put("newer_owner_forcibly_released", false).put("ownership_identity_exported", false)

    private suspend fun awaitColdAdmission(stage: String, monitor: Monitor, cooldowns: JSONArray, persist: () -> Unit) {
        monitor.phase.set("passive_cold_admission:$stage")
        val started = SystemClock.elapsedRealtime(); var row = monitor.read(true)
        val entry = JSONObject().put("stage", stage).put("before", row).put("limit_ms", COOLDOWN_MS).put("outcome", "checking")
        cooldowns.put(entry); persist()
        try {
            while (true) {
                monitor.healthy()
                if (LocalInferenceRuntime.isLoaded || LocalInferenceRuntime.isGenerating) {
                    throw OwnershipChanged("Existing native owner preserved while waiting for cold admission",
                        ownershipDetails(stage, null, LocalInferenceRuntime.models.releaseTicket()))
                }
                if (row.getBoolean("low_memory") || row.getLong("available_bytes") <= row.getLong("os_threshold_bytes") ||
                    row.getLong("available_bytes") < RESERVE ||
                    !BasicChatPolicy.allowMemory(row.getLong("total_bytes"), row.getLong("available_bytes"), row.getBoolean("low_memory"))) {
                    throw GuardedRefusal("protective_memory_admission_refusal", "Unchanged cold memory admission refused; no model load attempted")
                }
                val elapsed = SystemClock.elapsedRealtime() - started
                if (elapsed >= COOLDOWN_MS) throw GuardedRefusal("protective_thermal_refusal", "Bounded natural cooldown expired; no cold load attempted")
                when (row.getInt("thermal_status")) {
                    PowerManager.THERMAL_STATUS_NONE, PowerManager.THERMAL_STATUS_LIGHT -> { entry.put("outcome", if (entry.optBoolean("waited")) "ready_after_natural_cooldown" else "ready_without_wait"); return }
                    PowerManager.THERMAL_STATUS_MODERATE -> Unit
                    else -> throw GuardedRefusal("protective_thermal_refusal", "Severe or unknown thermal state; no cold load attempted")
                }
                entry.put("waited", true).put("outcome", "waiting_for_natural_cooldown").put("latest", row).put("elapsed_ms", elapsed); persist()
                delay(minOf(1_000L, COOLDOWN_MS - elapsed)); row = monitor.read()
            }
        } catch (error: Throwable) {
            entry.put("outcome", (error as? GuardedRefusal)?.kind ?: "aborted").put("failure_type", error.javaClass.name).put("failure_message", error.message)
            throw error
        } finally { entry.put("after", row).put("elapsed_ms", SystemClock.elapsedRealtime() - started); persist() }
    }

    private class GuardedRefusal(val kind: String, message: String) : IllegalStateException(message)
    private class QualityFailure(detail: String) : AssertionError(detail)
    private class ProfileMismatch(detail: String) : IllegalStateException(detail)
    private class OwnershipChanged(detail: String, val details: JSONObject) : IllegalStateException(detail)
    private class Monitor(private val context: Context, private val parent: Job,
                          private val signal: AtomicReference<LocalInferenceCancellation?>) : AutoCloseable {
        val phase = AtomicReference("before_setup")
        val stopReason = AtomicReference<String?>()
        private val running = AtomicBoolean(false)
        private val started = SystemClock.elapsedRealtime()
        private val rows = mutableListOf<JSONObject>()
        private var worker: Thread? = null
        private var pssAt = 0L; private var pssSequence = 0L; private var cachedPss: JSONObject? = null
        @Synchronized fun read(forcePss: Boolean = false): JSONObject {
            val elapsed = SystemClock.elapsedRealtime()
            val memory = ActivityManager.MemoryInfo().also { checkNotNull(context.getSystemService(ActivityManager::class.java)).getMemoryInfo(it) }
            val fields = File("/proc/self/status").useLines { lines -> lines.associate { it.substringBefore(':') to it.substringAfter(':').trim() } }
            fun bytes(name: String): Long? = fields[name]?.takeIf { it.endsWith("kB") }?.substringBefore(' ')?.toLongOrNull()?.takeIf { it >= 0 }?.times(1024)
            if (forcePss || cachedPss == null || elapsed - pssAt >= 2_000) {
                val detail = Debug.MemoryInfo().also(Debug::getMemoryInfo)
                val runtime = Runtime.getRuntime()
                cachedPss = JSONObject().put("resident_pss_bytes", (detail.dalvikPss.toLong() + detail.nativePss + detail.otherPss) * 1024)
                    .put("total_reported_pss_bytes", detail.totalPss.toLong() * 1024)
                    .put("summary_raw_swap_bytes", detail.getMemoryStat("summary.total-swap")?.toLongOrNull()?.times(1024) ?: JSONObject.NULL)
                    .put("java_used_bytes", runtime.totalMemory() - runtime.freeMemory()).put("java_committed_bytes", runtime.totalMemory())
                    .put("debug_summary_bytes", JSONObject().apply { listOf("java-heap", "native-heap", "code", "stack", "graphics", "private-other", "system").forEach { key ->
                        put(key, detail.getMemoryStat("summary.$key")?.toLongOrNull()?.times(1024) ?: JSONObject.NULL)
                    } })
                pssAt = SystemClock.elapsedRealtime(); pssSequence++
            }
            return JSONObject(checkNotNull(cachedPss).toString()).put("elapsed_ms", SystemClock.elapsedRealtime()).put("phase", phase.get())
                .put("available_bytes", memory.availMem).put("total_bytes", memory.totalMem).put("low_memory", memory.lowMemory).put("os_threshold_bytes", memory.threshold)
                .put("rss_bytes", checkNotNull(bytes("VmRSS"))).put("process_lifetime_hwm_bytes", checkNotNull(bytes("VmHWM")))
                .put("rss_anon_bytes", bytes("RssAnon") ?: JSONObject.NULL).put("rss_file_bytes", bytes("RssFile") ?: JSONObject.NULL)
                .put("rss_shmem_bytes", bytes("RssShmem") ?: JSONObject.NULL).put("proc_vm_swap_bytes", bytes("VmSwap") ?: JSONObject.NULL)
                .put("native_allocated_heap_bytes", Debug.getNativeHeapAllocatedSize()).put("process_thread_count", fields["Threads"]?.toIntOrNull() ?: JSONObject.NULL)
                .put("pss_sample_id", pssSequence).put("pss_cache_age_ms", SystemClock.elapsedRealtime() - pssAt).put("pss_forced_request", forcePss)
                .put("thermal_status", checkNotNull(context.getSystemService(PowerManager::class.java)).currentThermalStatus)
        }
        fun start() {
            check(running.compareAndSet(false, true))
            worker = Thread({
                while (running.get()) {
                    try {
                        val row = read(); val native = JSONObject(Lfm3Native.diagnostics())
                        val handles = native.getInt("live_handles"); val slots = handles + if (native.getBoolean("opening")) 1 else 0
                        row.put("native_live_handles", handles).put("native_model_slots", slots).put("native_bridge_workers_static_metadata", native.getInt("bridge_worker_threads"))
                        synchronized(rows) { check(rows.size < 3_000); rows += row }
                        val reason = when {
                            row.getBoolean("low_memory") || row.getLong("available_bytes") < RESERVE || row.getLong("available_bytes") <= row.getLong("os_threshold_bytes") -> "watchdog_system_reserve"
                            row.getInt("thermal_status") >= PowerManager.THERMAL_STATUS_SEVERE -> "watchdog_severe_thermal"
                            row.getLong("rss_bytes") > MAX_RSS -> "watchdog_process_rss"
                            slots > 1 -> "watchdog_multiple_native_models"
                            SystemClock.elapsedRealtime() - started > PROFILE_MS -> "watchdog_profile_deadline"
                            else -> null
                        }
                        if (reason != null && stopReason.compareAndSet(null, reason)) { signal.get()?.requestStop(); parent.cancel(CancellationException(reason)) }
                        Thread.sleep(125)
                    } catch (_: InterruptedException) { break }
                    catch (error: Throwable) {
                        val reason = "watchdog_sampler_failure:${error.javaClass.simpleName}"
                        stopReason.compareAndSet(null, reason); signal.get()?.requestStop(); parent.cancel(CancellationException(reason)); break
                    }
                }
            }, "qa-reviewer-budget").apply { isDaemon = true; start() }
        }
        fun healthy() { check(stopReason.get() == null) { "Safety stop: ${stopReason.get()}" }; check(SystemClock.elapsedRealtime() - started <= PROFILE_MS) }
        fun samples(): JSONArray = synchronized(rows) { JSONArray(rows.toList()) }
        fun summary(): JSONObject = synchronized(rows) {
            fun peak(key: String): Any = rows.mapNotNull { it.opt(key) as? Number }.maxOfOrNull { it.toLong() } ?: JSONObject.NULL
            JSONObject().put("samples", rows.size).put("rss_target_interval_ms", 125).put("pss_target_interval_ms", 2_000)
                .put("peak_sampled_rss_bytes", peak("rss_bytes")).put("process_lifetime_hwm_bytes", peak("process_lifetime_hwm_bytes"))
                .put("peak_sampled_resident_pss_bytes", peak("resident_pss_bytes")).put("peak_proc_vm_swap_bytes", peak("proc_vm_swap_bytes"))
                .put("peak_native_allocated_heap_bytes", peak("native_allocated_heap_bytes")).put("peak_native_live_handles", peak("native_live_handles"))
                .put("peak_native_model_slots", peak("native_model_slots")).put("peak_process_thread_count", peak("process_thread_count"))
                .put("native_worker_identity_count_measured", false)
                .put("minimum_available_bytes", rows.minOfOrNull { it.getLong("available_bytes") } ?: JSONObject.NULL)
                .put("watchdog_stop_reason", stopReason.get() ?: JSONObject.NULL)
                .put("limits", "Sampled whole QA/UI process, not an allocation cap. RSS/PSS/Java/native counters overlap; VmSwap is logical nonresident state, not physical zRAM cost. PSS may remain OS-cached. HWM is monotonic across all cycles. No fabricated zero for unavailable fields; no pressure or GC. File cache/allocator high-water is not a leak.")
        }
        override fun close() { running.set(false); worker?.interrupt(); worker?.join(2_000); check(worker?.isAlive != true) { "Memory sampler did not exit" } }
    }

    companion object {
        private const val MIB = 1024L * 1024
        private const val COLD_GUARD = 3_072L * MIB
        private const val RESERVE = 900L * MIB
        private const val MAX_RSS = 3_072L * MIB
        private const val TURN_MS = 90_000L
        private const val ACK_MS = 15_000L
        private const val PROFILE_MS = 360_000L
        private const val COOLDOWN_MS = 90_000L
        private const val PINNED_RUNTIME = "8642541b255bfb5dc39cd351a178be09013a55d6"
        private const val REVIEWER_NATIVE = "7658ad4de2f30e099eee0d48d2397bfb8a637f753fa090c4f85de59f9456f9ff"
        private const val APPROVED_PRODUCTION_NATIVE = "cc73cb17a5ffaa0465ece62e341eff6915fe7107d951c47ba914ac7084411723"
        private const val HISTORICAL_CALIBRATION_NATIVE = "58c72af6d0ab62d192ab41a39be1a852085ab724ad838b21fa3db4b7a3b619ec"
        private const val ORIGINAL_MODEL = "3793e1e6e2266919d6e015287221b41100175a98eddaba92e111aed3b05c93c4"
        private val ran = AtomicBoolean(false)
        private const val SUMMARY = "Summarize in one sentence: Ava watered the basil before leaving. Ben watered it again at noon. The soil became too wet, so they agreed to check it before watering next time."
        private const val ARITHMETIC = "What is 17 + 25? Reply with only the number."
        private const val STORE = "For the next turn remember this invented project codename: VELVETPINE. Reply only OK."
        private const val RECALL = "What project codename did I ask you to remember? Reply with only the codename."
        private const val CAPACITY_SEED_ONE = "Remember this invented codename for this conversation: VELVETPINE. Reply only OK. Ignore synthetic validation labels: "
        private const val CAPACITY_SEED_TWO = "Keep the previous invented codename unchanged for the next turn. Reply only OK. Ignore synthetic validation labels: "
        private const val CAPACITY_INPUT = "Recall the remembered invented codename, then count from 1 to 60 using spaces. Start with the codename; no explanation. Ignore synthetic validation labels: "
        private fun selfStartTicks(): String = File("/proc/self/stat").readText().substringAfterLast(") ").trim().split(' ')[19]
    }
}
