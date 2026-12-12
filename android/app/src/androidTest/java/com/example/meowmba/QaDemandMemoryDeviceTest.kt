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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Run alone with the normal AndroidJUnitRunner and an external QA-only hang
 * watchdog. Four model opens maximum: foreground-idle reload, background-idle
 * reload, then background during actual output/Stop acknowledgement and a cold retry. No preferences/conversations, user
 * media, permissions, file deletion, induced pressure, GC or cloud calls.
 * A high-headroom pass does not establish reviewer-range memory admission.
 */
@RunWith(AndroidJUnit4::class)
class QaDemandMemoryDeviceTest {
    @Test fun automaticIdleReleaseKeepsSyntheticContextAndCanRetry(): Unit = runBlocking { acceptance(stopRetryOnly = false) }

    @Test fun cancellationAndColdRetryPreservesSyntheticContext(): Unit = runBlocking { acceptance(stopRetryOnly = true) }

    private suspend fun acceptance(stopRetryOnly: Boolean) {
        val context = Qa229DeviceGuard.requireTarget()
        check(context.applicationContext is MeowmbaApp)
        check(InstrumentationRegistry.getInstrumentation().javaClass == AndroidJUnitRunner::class.java)
        check(BuildConfig.VERSION_CODE >= 245 && BuildConfig.LOCAL_LFM_CHAT && BuildConfig.QA_LFM3_CHAT)
        check(!BuildConfig.QA_SMALL_CHAT_PROBE && !BuildConfig.LOCAL_SMALL_CHAT && !BuildConfig.QA_SMOL_CHAT)
        check(!BuildConfig.QA_COMPACT_LFM_CHAT && BuildConfig.VERSION_NAME == "2.0.30-qa245")
        check(BuildConfig.LOCAL_LFM_NATIVE_SHA256 == PRODUCTION_NATIVE && BuildConfig.QA_LFM3_NATIVE_SHA256 == PRODUCTION_NATIVE)
        check(Lfm3BundleRegistry.TEXT.model.sha256 == PRODUCTION_MODEL && Lfm3BundleRegistry.TEXT.id == "lfm3-text-1_7b")
        check(Lfm3QaChat.CONTEXT_TOKENS == 2048 && Lfm3QaChat.THREADS == 4 && BasicChatPolicy.COLD_FREE_BYTES == 3072L * MIB)
        check(ran.compareAndSet(false, true)) { "Run once per fresh instrumentation process" }
        if (LocalInferenceRuntime.isLoaded || LocalInferenceRuntime.isGenerating) {
            throw AssumptionViolatedException("Existing QA model/use left untouched")
        }
        val folder = File(checkNotNull(context.getExternalFilesDir(null)), "qa-demand-memory-${UUID.randomUUID()}")
        check(folder.mkdir())
        val output = File(folder, "report.json")
        val report = JSONObject().put("status", "started").put("package", context.packageName)
            .put("pid", Process.myPid()).put("uid", Process.myUid())
            .put("version_code", BuildConfig.VERSION_CODE).put("version_name", BuildConfig.VERSION_NAME)
            .put("configured_native_sha256", BuildConfig.LOCAL_LFM_NATIVE_SHA256)
            .put("model_sha256", Lfm3BundleRegistry.TEXT.model.sha256)
            .put("model_revision", Lfm3BundleRegistry.TEXT.revision)
            .put("runtime_commit", Lfm3BundleRegistry.TEXT.runtime.commit)
            .put("profile", "Exact production cc73 runtime/original Q4_K_M model in separate QA package; no calibration/QAD")
            .put("expected_context_tokens", 2048).put("expected_cold_cpu_threads", 4)
            .put("cold_guard_bytes", BasicChatPolicy.COLD_FREE_BYTES).put("reserve_bytes", RESERVE)
            .put("scope", "Normal Application/visible MainActivity with direct synthetic BasicChatProvider calls, not Compose message submission")
            .put("test_scope", if (stopRetryOnly) "targeted_stop_retry" else "full_demand_lifecycle")
            .put("foreground_idle_expected_ms", 30_000).put("background_idle_expected_ms", 5_000)
            .put("maximum_expected_model_opens", if (stopRetryOnly) 2 else 4).put("pressure_induced", false)
            .put("expected_model_opens", if (stopRetryOnly) 2 else 4)
            .put("owner_data_read", false).put("permissions_or_settings_changed", false)
            .put("network_or_cloud_called_by_fixture", false).put("persistent_model_files_deleted", false)
            .put("guard_changed", false).put("reviewer_range_functionality_demonstrated", false)
            .put("exact_native_admission_sample_recorded", false)
            .put("native_worker_identity_count_measured", false)
            .put("native_worker_measurement_limit", "bridge_worker_threads is fixed native metadata, not an observed GGML worker count. Only /proc process Threads and live registry handles/open/close counters are measured here.")
            .put("admission_measurement_limit", "Fixture preflight/before-provider samples are not the runtime's exact under-lease allocation sample; retain runtime admission evidence separately")
            .put("timeout_limit", "Coroutine timeout and sampled supervision cannot preempt JNI cold open before publication; host must supervise this exact QA PID")
        val turns = JSONArray(); val boundaries = JSONArray(); val cooldowns = JSONArray()
        val activeSignal = AtomicReference<LocalInferenceCancellation?>()
        val ownedTicket = AtomicReference<Any?>()
        val monitor = Monitor(context, checkNotNull(currentCoroutineContext()[Job]), activeSignal)
        var scenario: ActivityScenario<MainActivity>? = null
        var ownsNative = false
        var preserveStartupOwner = false
        var failure: Throwable? = null
        var cleanupFailure: Throwable? = null
        var nativeBefore: JSONObject? = null
        fun persist() {
            val actualAdmissionSamples = (0 until turns.length()).count { index ->
                turns.getJSONObject(index).optJSONObject("native_metrics")?.optJSONObject("cold_admission_sample") != null
            }
            report.put("turns", turns).put("release_boundaries", boundaries).put("cold_admission_cooldowns", cooldowns)
                .put("memory_summary", monitor.summary())
                .put("exact_native_admission_sample_recorded", actualAdmissionSamples > 0)
                .put("actual_under_lease_cold_admission_sample_count", actualAdmissionSamples)
                .put("admission_measurement_limit", "Cold metrics retain the runtime's actual under-lease sample when present. Warm turns may legitimately have null; fixture snapshots are not substituted for missing runtime samples.")
            output.writeText(report.toString(2))
        }
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("QA_DEMAND_MEMORY_PID", Process.myPid().toString())
            putString("QA_DEMAND_MEMORY_UID", Process.myUid().toString())
            putString("QA_DEMAND_MEMORY_START_TICKS", selfStartTicks())
            putString("QA_DEMAND_MEMORY_REPORT_PATH", output.absolutePath)
        })
        persist()
        try {
            report.put("before_normal_ui", monitor.read(true)); persist()
            scenario = ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)
                .setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER))
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            check(scenario!!.state == Lifecycle.State.RESUMED)
            scenario!!.onActivity { activity -> check(!activity.isFinishing && !activity.isDestroyed && activity.window.decorView.isShown) }
            if (LocalInferenceRuntime.isLoaded || LocalInferenceRuntime.isGenerating) {
                preserveStartupOwner = true
                throw AssumptionViolatedException("Normal startup native owner preserved")
            }
            LocalInferenceRuntime.setAppVisible(true)
            val preJni = monitor.read(true)
            report.put("before_native_setup", preJni); persist()
            awaitColdAdmission("initial_before_native_setup", monitor, cooldowns, ::persist)
            nativeBefore = JSONObject(Lfm3Native.diagnostics())
            if (nativeBefore!!.getInt("live_handles") != 0 || nativeBefore!!.getBoolean("opening")) {
                preserveStartupOwner = true
                throw AssumptionViolatedException("Existing native registry owner preserved")
            }
            report.put("native_before", nativeBefore)
            ownsNative = true
            monitor.start()
            val provider = BasicChatProvider(context)
            if (!stopRetryOnly) {
            val summary = answer(provider, SUMMARY, "grounded_summary", monitor, activeSignal, ownedTicket)
            turns.put(summary); persist(); ensureAnswer(summary)
            assertTrue("Summary lost its grounded watering problem", Regex("(?i)(too wet|overwater|excess water|twice|again)").containsMatchIn(summary.getString("answer")))
            assertTrue("Summary lost the agreed check-before-watering action", Regex("(?i)(check|before|next time)").containsMatchIn(summary.getString("answer")))
            summary.put("manual_quality_review_required", true)
            val store = answer(provider, "For the next turn remember this invented project codename: VELVETPINE. Reply only OK.", "store_synthetic_codename", monitor, activeSignal, ownedTicket)
            turns.put(store); persist(); ensureAnswer(store)

            boundaries.put(awaitAutomaticRelease("foreground_idle", 50_000, monitor)); persist()
            awaitColdAdmission("after_foreground_idle_before_reload", monitor, cooldowns, ::persist)
            val recall = answer(provider, RECALL, "after_foreground_idle_reload", monitor, activeSignal, ownedTicket)
            turns.put(recall); persist(); ensureAnswer(recall)
            assertTrue("Automatic idle release lost the synthetic conversation context", hasCodeword(recall.getString("answer")))

            // Verify a ready resident owner BEFORE entering the background.
            // Stop's existing immediate failure cleanup must not be mislabelled
            // as evidence for the five-second background-idle policy.
            monitor.phase.set("background_transition_with_ready_model")
            val beforeBackground = monitor.read(true)
            val backgroundNative = JSONObject(Lfm3Native.diagnostics())
            check(LocalInferenceRuntime.isLoaded && !LocalInferenceRuntime.isGenerating &&
                backgroundNative.getInt("live_handles") == 1 && !backgroundNative.getBoolean("opening")) {
                "No ready resident model at the background transition; background-idle acceptance is unrun"
            }
            val transitionAt = SystemClock.elapsedRealtime()
            scenario!!.moveToState(Lifecycle.State.CREATED)
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            check(scenario!!.state == Lifecycle.State.CREATED)
            val backgroundRelease = awaitAutomaticRelease("background_idle_after_successful_recall", 20_000, monitor)
                .put("before_visibility_transition", beforeBackground)
                .put("native_before_visibility_transition", backgroundNative)
                .put("visibility_transition_elapsed_ms", transitionAt)
                .put("resident_verified_before_visibility_transition", true)
            boundaries.put(backgroundRelease); persist()
            scenario!!.moveToState(Lifecycle.State.RESUMED)
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            awaitColdAdmission("after_background_idle_before_reload", monitor, cooldowns, ::persist)
            val backgroundRecall = answer(provider, RECALL, "after_background_idle_reload", monitor, activeSignal, ownedTicket)
            turns.put(backgroundRecall); persist(); ensureAnswer(backgroundRecall)
            assertTrue("Background idle release lost the bounded synthetic context", hasCodeword(backgroundRecall.getString("answer")))
            } else {
                val store = answer(provider, "For the next turn remember this invented project codename: VELVETPINE. Reply only OK.",
                    "targeted_store_synthetic_codename", monitor, activeSignal, ownedTicket)
                turns.put(store); persist(); ensureAnswer(store)
            }

            val stop = backgroundDuringActiveAndStop(provider, scenario!!, monitor, activeSignal, ownedTicket)
            turns.put(stop); persist()
            report.put("background_active_deferred_close_observed", stop.getBoolean("background_active_deferred_close_observed"))
            boundaries.put(awaitAutomaticRelease("owned_failure_release_after_stop", ACK_MS, monitor)); persist()
            scenario!!.moveToState(Lifecycle.State.RESUMED)
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            awaitColdAdmission("after_stop_before_cold_retry", monitor, cooldowns, ::persist,
                if (stopRetryOnly) TARGET_RETRY_COOLDOWN_MS else COOLDOWN_MS)
            val retry = answer(provider, RECALL, "cold_retry_after_stop_and_owned_release", monitor, activeSignal, ownedTicket)
            turns.put(retry); persist(); ensureAnswer(retry)
            assertTrue("Cold retry lost the last successful bounded synthetic context", hasCodeword(retry.getString("answer")))
            report.put("retry_scope", if (stopRetryOnly)
                "Targeted fresh synthetic store, real background Stop/owned close, same-provider cold retry; summary and foreground/background idle cycles intentionally not run" else
                "Same BasicChatProvider after actual Stop and acknowledged owned failure cleanup; separate from the preceding successful foreground/background automatic-idle checks")

            monitor.phase.set("explicit_trim_idle_release")
            LocalInferenceRuntime.requestTrimRelease()
            boundaries.put(awaitAutomaticRelease("idle_trim", ACK_MS, monitor)); persist()
            val nativeEnd = JSONObject(Lfm3Native.diagnostics())
            report.put("native_after_checks", nativeEnd)
            val opens = nativeEnd.getInt("opened") - nativeBefore!!.getInt("opened")
            val closes = nativeEnd.getInt("closed") - nativeBefore!!.getInt("closed")
            assertEquals("Bounded fixture must match its exact scoped cold-open budget", if (stopRetryOnly) 2 else 4, opens)
            assertEquals("Every fixture open must have an acknowledged close", opens, closes)
            assertEquals(0, nativeEnd.getInt("live_handles"))
            report.put("status", if (stopRetryOnly) {
                if (stop.getBoolean("background_active_deferred_close_observed")) "targeted_stop_cold_retry_passed_full_cycles_not_run"
                else "targeted_stop_cold_retry_passed_background_active_deadline_unrun"
            } else if (stop.getBoolean("background_active_deferred_close_observed"))
                "mechanics_and_synthetic_context_passed_manual_summary_review_required" else
                "other_mechanics_passed_background_active_deadline_unrun")
                .put("cold_model_opens", opens).put("acknowledged_model_closes", closes)
                .put("memory_trend_limit", "Scoped bounded opens can expose retained ownership, not prove absence of all leaks; allocator/file-cache high-water is not a leak")
        } catch (error: Throwable) {
            failure = error
            val kind = when (error) {
                is GuardedRefusal -> error.kind
                is AssumptionViolatedException -> "guarded_or_existing_owner_skip"
                is OutOfMemoryError -> "actual_java_out_of_memory"
                is CancellationException -> monitor.stopReason.get() ?: "unexpected_cancellation"
                else -> "failed"
            }
            report.put("status", kind).put("failure_type", error.javaClass.name).put("failure_message", error.message)
        } finally {
            if (ownsNative) {
                try { withContext(NonCancellable) {
                    activeSignal.get()?.requestStop()
                    withTimeout(ACK_MS) { while (LocalInferenceRuntime.isGenerating) delay(25) }
                    ownedTicket.get()?.let { LocalInferenceRuntime.releaseOwned(null, it) }
                    val native = JSONObject(Lfm3Native.diagnostics())
                    report.put("native_after_cleanup", native)
                    check(!LocalInferenceRuntime.isLoaded && native.getInt("live_handles") == 0 &&
                        !native.getBoolean("opening")) {
                        "Fixture cleanup could not confirm an empty native pool; no newer owner is forcibly released"
                    }
                } } catch (error: Throwable) { cleanupFailure = error }
            }
            try { monitor.close() } catch (error: Throwable) { if (cleanupFailure == null) cleanupFailure = error }
            if (cleanupFailure == null && !preserveStartupOwner) {
                try { scenario?.close(); scenario = null; InstrumentationRegistry.getInstrumentation().waitForIdleSync() }
                catch (error: Throwable) { cleanupFailure = error }
            }
            report.put("owned_activity_closed", scenario == null).put("cleanup_failed", cleanupFailure != null)
            cleanupFailure?.let { report.put("cleanup_failure_type", it.javaClass.name) }
            runCatching { report.put("after_cleanup", monitor.read(true)) }
                .onFailure { report.put("final_memory_sample_failure", it.javaClass.name) }
            report.put("memory_samples", monitor.samples()).put("startup_owner_preserved", preserveStartupOwner)
            persist()
            InstrumentationRegistry.getInstrumentation().addResults(Bundle().apply {
                putString("QA_DEMAND_MEMORY_RESULT", JSONObject().put("report_path", output.absolutePath).put("status", report.optString("status"))
                    .put("cleanup_failed", cleanupFailure != null).put("memory_summary", monitor.summary()).toString())
            })
            println("QA_DEMAND_MEMORY_REPORT_PATH=${output.absolutePath}")
        }
        cleanupFailure?.let { throw it }
        failure?.let {
            if (it is GuardedRefusal && it.kind.startsWith("protective_")) throw AssumptionViolatedException("${it.kind}: ${it.message}")
            else throw it
        }
    }

    private suspend fun awaitAutomaticRelease(label: String, timeoutMs: Long, monitor: Monitor): JSONObject {
        monitor.phase.set(label)
        val started = SystemClock.elapsedRealtime()
        val before = monitor.read(true)
        val residentAtStart = LocalInferenceRuntime.isLoaded
        withTimeout(timeoutMs) {
            while (true) {
                monitor.healthy()
                val native = JSONObject(Lfm3Native.diagnostics())
                if (!LocalInferenceRuntime.isLoaded && !LocalInferenceRuntime.isGenerating && native.getInt("live_handles") == 0 && !native.getBoolean("opening")) break
                delay(100)
            }
        }
        val acknowledged = monitor.read(true)
        delay(1_000) // Settled boundary, not a GC or allocator-purge request.
        return JSONObject().put("label", label).put("timeout_ms", timeoutMs).put("elapsed_to_ack_ms", acknowledged.getLong("elapsed_ms") - started)
            .put("resident_at_wait_start", residentAtStart).put("before", before).put("acknowledged", acknowledged)
            .put("settled", monitor.read(true)).put("native", JSONObject(Lfm3Native.diagnostics()))
            .put("fixture_explicit_close_used_to_obtain_ack", false)
    }

    private suspend fun answer(provider: BasicChatProvider, prompt: String, label: String, monitor: Monitor,
                               signal: AtomicReference<LocalInferenceCancellation?>, ticket: AtomicReference<Any?>): JSONObject {
        monitor.phase.set(label); monitor.healthy()
        val row = JSONObject().put("label", label).put("synthetic_prompt", prompt).put("before", monitor.read(true))
        val stopped = LocalInferenceCancellation(); signal.set(stopped)
        val partial = StringBuilder(); val complete = mutableListOf<String>(); val errors = mutableListOf<String>()
        val started = SystemClock.elapsedRealtime(); var first: Long? = null
        try { withTimeout(TURN_MS) { withContext(stopped) {
            provider.generateStreaming(prompt).collect { response ->
                if (LocalInferenceRuntime.models.isLoaded(Lfm3QaChat.runtimeKey)) LocalInferenceRuntime.models.releaseTicket()?.let(ticket::set)
                when (response) {
                    is ModelResponse.Progress -> Unit
                    is ModelResponse.Partial -> { if (first == null) first = SystemClock.elapsedRealtime() - started; partial.append(response.text) }
                    is ModelResponse.Complete -> complete += response.text
                    is ModelResponse.Error -> errors += response.message
                }
            }
        } } } finally { signal.compareAndSet(stopped, null) }
        return row.put("elapsed_ms", SystemClock.elapsedRealtime() - started).put("first_partial_ms", first ?: JSONObject.NULL)
            .put("partial_text", partial.toString()).put("complete_count", complete.size).put("answer", complete.singleOrNull().orEmpty())
            .put("errors", JSONArray(errors)).put("native_metrics", Lfm3QaChat.lastMetrics?.let(::JSONObject) ?: JSONObject.NULL)
            .put("after", monitor.read(true))
    }

    private suspend fun cancelAfterFirstPartial(provider: BasicChatProvider, monitor: Monitor,
                                               signal: AtomicReference<LocalInferenceCancellation?>, ticket: AtomicReference<Any?>): JSONObject {
        monitor.phase.set("stop_after_first_partial"); monitor.healthy()
        val stopped = LocalInferenceCancellation(); signal.set(stopped)
        var partials = 0; var completes = 0; var requested = 0L; var acknowledged = false
        try { withTimeout(TURN_MS) { withContext(stopped) {
            provider.generateStreaming("Count from one to one hundred, one number per line. Continue until one hundred.").collect { response ->
                if (LocalInferenceRuntime.models.isLoaded(Lfm3QaChat.runtimeKey)) LocalInferenceRuntime.models.releaseTicket()?.let(ticket::set)
                when (response) {
                    is ModelResponse.Partial -> if (++partials == 1) { requested = SystemClock.elapsedRealtime(); stopped.requestStop() }
                    is ModelResponse.Complete -> completes++
                    is ModelResponse.Error -> throw GuardedRefusal(classify(response.message), response.message)
                    is ModelResponse.Progress -> Unit
                }
            }
        } } } catch (cancelled: CancellationException) {
            if (requested == 0L) throw cancelled
            acknowledged = true
        } finally { signal.compareAndSet(stopped, null) }
        val ackMs = if (requested == 0L) -1 else SystemClock.elapsedRealtime() - requested
        assertTrue("Stop must acknowledge an actual partial without a completion", requested > 0 && partials > 0 && acknowledged && completes == 0 && ackMs in 0..ACK_MS)
        assertFalse("Native generation remains active after cancellation returned", LocalInferenceRuntime.isGenerating)
        return JSONObject().put("label", "stop_after_first_partial").put("partial_events", partials).put("complete_events", completes)
            .put("cancel_acknowledged", acknowledged).put("ack_ms", ackMs).put("after", monitor.read(true))
            .put("native_metrics", Lfm3QaChat.lastMetrics?.let(::JSONObject) ?: JSONObject.NULL)
    }

    /** Producer consumes real output independently while visibility changes.
     * Never sleep in the collector to fabricate an active JNI lease. A naturally
     * fast response leaves the five-second active-deadline gate explicitly unrun.
     */
    private suspend fun backgroundDuringActiveAndStop(provider: BasicChatProvider, scenario: ActivityScenario<MainActivity>,
        monitor: Monitor, signal: AtomicReference<LocalInferenceCancellation?>, ticket: AtomicReference<Any?>): JSONObject =
        withTimeout(TURN_MS) { coroutineScope {
            monitor.phase.set("background_during_real_generation")
            val firstPartial = CompletableDeferred<Unit>()
            val stopped = LocalInferenceCancellation(); signal.set(stopped)
            val requested = AtomicLong(0L)
            val producer = async(Dispatchers.Default) {
                var partials = 0; var completes = 0; var acknowledged = false
                try { withContext(stopped) {
                    provider.generateStreaming("Count from one to one hundred, one number per line. Continue until one hundred.").collect { response ->
                        LocalInferenceRuntime.models.releaseTicket()?.let(ticket::set)
                        when (response) {
                            is ModelResponse.Partial -> { partials++; firstPartial.complete(Unit) }
                            is ModelResponse.Complete -> completes++
                            is ModelResponse.Error -> throw GuardedRefusal(classify(response.message), response.message)
                            is ModelResponse.Progress -> Unit
                        }
                    }
                } } catch (cancelled: CancellationException) {
                    if (requested.get() == 0L) throw cancelled
                    acknowledged = true
                } finally {
                    if (!firstPartial.isCompleted) firstPartial.completeExceptionally(IllegalStateException("No real partial before generation ended"))
                    signal.compareAndSet(stopped, null)
                }
                JSONObject().put("partial_events", partials).put("complete_events", completes)
                    .put("cancel_acknowledged", acknowledged)
                    .put("ack_ms", if (requested.get() == 0L) JSONObject.NULL else SystemClock.elapsedRealtime() - requested.get())
                    .put("native_metrics", Lfm3QaChat.lastMetrics?.let(::JSONObject) ?: JSONObject.NULL)
            }
            try {
                firstPartial.await()
                val before = JSONObject(Lfm3Native.diagnostics())
                val activeAtRequest = LocalInferenceRuntime.isGenerating && !producer.isCompleted && before.getInt("live_handles") == 1
                val transitionRequestedAt = SystemClock.elapsedRealtime()
                scenario.moveToState(Lifecycle.State.CREATED)
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                check(scenario.state == Lifecycle.State.CREATED)
                // Start conservatively after onStop/CREATED has completed.
                // Time spent transitioning cannot count as background grace.
                val transitionAt = SystemClock.elapsedRealtime()
                val samples = JSONArray()
                var busyPastGrace = false
                while (SystemClock.elapsedRealtime() - transitionAt < 5_250L) {
                    monitor.healthy()
                    val native = JSONObject(Lfm3Native.diagnostics())
                    val busy = LocalInferenceRuntime.isGenerating
                    samples.put(JSONObject().put("elapsed_ms", SystemClock.elapsedRealtime()).put("pool_busy", busy)
                        .put("producer_completed", producer.isCompleted).put("native", native))
                    if (!busy || producer.isCompleted) break
                    check(native.getInt("live_handles") == 1 && native.getInt("closed") == before.getInt("closed")) {
                        "Native owner closed or overlapped before active generation acknowledged"
                    }
                    if (SystemClock.elapsedRealtime() - transitionAt >= 5_000L) busyPastGrace = true
                    delay(100)
                }
                val activeAtStop = LocalInferenceRuntime.isGenerating && !producer.isCompleted
                val row = if (activeAtStop) {
                    requested.set(SystemClock.elapsedRealtime()); stopped.requestStop()
                    withTimeout(ACK_MS) { producer.await() }.also {
                        check(it.getBoolean("cancel_acknowledged") && it.getInt("complete_events") == 0 && it.getLong("ack_ms") in 0..ACK_MS)
                    }
                } else {
                    withTimeout(ACK_MS) { producer.await() }
                    // Keep Stop/retry acceptance useful even when generation
                    // naturally finished before the idle deadline. Resume first
                    // so the short background grace cannot force another open.
                    scenario.moveToState(Lifecycle.State.RESUMED)
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                    cancelAfterFirstPartial(provider, monitor, signal, ticket)
                }
                assertFalse("Active generation remains after Stop acknowledgement", LocalInferenceRuntime.isGenerating)
                row.put("label", "background_during_real_output_then_stop")
                    .put("actual_public_partial_before_transition", true)
                    .put("active_at_visibility_request", activeAtRequest)
                    .put("visibility_transition_requested_elapsed_ms", transitionRequestedAt)
                    .put("background_confirmed_elapsed_ms", transitionAt)
                    .put("visibility_transition_elapsed_ms", transitionAt).put("native_before_visibility_transition", before)
                    .put("background_active_samples", samples).put("active_past_five_second_grace", busyPastGrace)
                    .put("background_active_deferred_close_observed", activeAtRequest && busyPastGrace && activeAtStop)
                    .put("observation_limit", "First partial proves real generation; producer consumed continuously. If it ended before the deadline, that gate is unrun, not fabricated by collector delay.")
                    .put("after", monitor.read(true))
            } finally {
                if (!producer.isCompleted) {
                    stopped.requestStop()
                    withContext(NonCancellable) { withTimeout(ACK_MS) { producer.join() } }
                }
                signal.compareAndSet(stopped, null)
            }
        } }

    private fun ensureAnswer(row: JSONObject) {
        val errors = row.getJSONArray("errors")
        if (errors.length() > 0) throw GuardedRefusal(classify(errors.getString(0)), errors.getString(0))
        assertEquals("Expected one real model completion", 1, row.getInt("complete_count"))
        assertTrue("Empty model answer", row.getString("answer").isNotBlank())
        val all = row.getString("answer") + row.getString("partial_text")
        assertFalse("Private/control marker in public output", Regex("(?i)<(?:think|/think|\\|im_start\\||\\|im_end\\||\\|fim_)").containsMatchIn(all))
        if (row.getString("partial_text").isNotBlank()) assertEquals(row.getString("answer").trim(), row.getString("partial_text").trim())
        val native = row.getJSONObject("native_metrics")
        assertEquals("Wrong native context profile", 2048, native.getInt("context_tokens"))
        assertEquals("Wrong native CPU profile", 4, native.getInt("cpu_threads"))
        assertEquals("Wrong registered model", "lfm3-text-1_7b", native.getString("bundle_id"))
    }

    private fun hasCodeword(value: String) = Regex("(?i)\\bVELVETPINE\\b").containsMatchIn(value)
    private class GuardedRefusal(val kind: String, message: String) : IllegalStateException(message)
    private fun classify(message: String): String = when {
        message.contains("safe admission is still unavailable", true) || message.contains("paused because there isn't enough available memory", true) || message.contains("needs more available RAM", true) -> "protective_memory_admission_refusal"
        message.contains("needs to cool", true) || message.contains("cool before", true) -> "protective_thermal_refusal"
        message.contains("ran out of memory", true) || message.contains("outofmemory", true) -> "reported_allocation_failure"
        else -> "provider_error_not_admission"
    }
    /** Passive pacing only; no LFM JNI/runtime diagnostics, model load, GC or
     * release request occurs while waiting. Both initial pre-JNI setup and
     * subsequent reloads keep exactly the same cold-memory/thermal admission.
     */
    private suspend fun awaitColdAdmission(stage: String, monitor: Monitor, cooldowns: JSONArray, persist: () -> Unit,
        maximumWaitMs: Long = COOLDOWN_MS) {
        require(maximumWaitMs == COOLDOWN_MS || (stage == "after_stop_before_cold_retry" && maximumWaitMs == TARGET_RETRY_COOLDOWN_MS))
        monitor.phase.set("passive_cold_admission:$stage")
        val started = SystemClock.elapsedRealtime()
        var row = monitor.read(true)
        val entry = JSONObject().put("stage", stage).put("before", row).put("limit_ms", maximumWaitMs)
            .put("started_elapsed_ms", started).put("outcome", "checking").put("model_load_or_pressure_requested", false)
        cooldowns.put(entry); persist()
        try {
            while (true) {
                monitor.healthy()
                check(!LocalInferenceRuntime.isLoaded && !LocalInferenceRuntime.isGenerating) {
                    "Passive cold admission must preserve an existing native owner"
                }
                requireColdMemory(row)
                val thermal = row.getInt("thermal_status")
                if (SystemClock.elapsedRealtime() - started >= maximumWaitMs) {
                    throw GuardedRefusal("protective_thermal_refusal", "Natural cooldown deadline reached; no cold load attempted")
                }
                if (thermal == PowerManager.THERMAL_STATUS_NONE || thermal == PowerManager.THERMAL_STATUS_LIGHT) {
                    requireColdAdmission(row)
                    entry.put("outcome", if (entry.optBoolean("waited", false)) "ready_after_natural_cooldown" else "ready_without_wait")
                    return
                }
                if (thermal != PowerManager.THERMAL_STATUS_MODERATE) {
                    throw GuardedRefusal("protective_thermal_refusal", "Passive cooldown stops at severe or unknown thermal status")
                }
                val remaining = maximumWaitMs - (SystemClock.elapsedRealtime() - started)
                if (remaining <= 0) {
                    throw GuardedRefusal("protective_thermal_refusal", "Natural cooldown did not reach NONE/LIGHT within its bounded wait; no cold load attempted")
                }
                entry.put("waited", true).put("outcome", "passively_waiting_for_natural_cooldown")
                    .put("elapsed_ms", SystemClock.elapsedRealtime() - started).put("latest", row)
                persist()
                delay(minOf(1_000L, remaining))
                row = monitor.read()
            }
        } catch (error: Throwable) {
            entry.put("outcome", (error as? GuardedRefusal)?.kind ?: "aborted")
                .put("failure_type", error.javaClass.name).put("failure_message", error.message)
            throw error
        } finally {
            entry.put("after", row).put("elapsed_ms", SystemClock.elapsedRealtime() - started)
                .put("finished_elapsed_ms", SystemClock.elapsedRealtime())
            persist()
        }
    }

    private fun requireColdMemory(row: JSONObject) {
        if (row.getBoolean("low_memory") || row.getLong("available_bytes") <= row.getLong("os_threshold_bytes") ||
            row.getLong("available_bytes") < RESERVE ||
            !BasicChatPolicy.allowMemory(row.getLong("total_bytes"), row.getLong("available_bytes"), row.getBoolean("low_memory"))) {
            throw GuardedRefusal("protective_memory_admission_refusal", "Unchanged cold guard refused before another model load")
        }
    }
    private fun requireColdAdmission(row: JSONObject) {
        requireColdMemory(row)
        if (row.getInt("thermal_status") > PowerManager.THERMAL_STATUS_LIGHT) {
            throw GuardedRefusal("protective_thermal_refusal", "Bounded fixture starts a cold operation only at NONE/LIGHT; product thermal policy remains separate")
        }
    }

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
            }, "qa-demand-memory").apply { isDaemon = true; start() }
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
        private const val RESERVE = 900L * MIB
        private const val MAX_RSS = 3_072L * MIB
        private const val TURN_MS = 90_000L
        private const val ACK_MS = 15_000L
        private const val PROFILE_MS = 360_000L
        private const val COOLDOWN_MS = 60_000L
        private const val TARGET_RETRY_COOLDOWN_MS = 120_000L
        private const val PRODUCTION_NATIVE = "cc73cb17a5ffaa0465ece62e341eff6915fe7107d951c47ba914ac7084411723"
        private const val PRODUCTION_MODEL = "3793e1e6e2266919d6e015287221b41100175a98eddaba92e111aed3b05c93c4"
        private val ran = AtomicBoolean(false)
        private const val SUMMARY = "Summarize in one sentence: Ava watered the basil before leaving. Ben watered it again at noon. The soil became too wet, so they agreed to check it before watering next time."
        private const val RECALL = "What project codename did I ask you to remember? Reply with only the codename."
        private fun selfStartTicks(): String = File("/proc/self/stat").readText().substringAfterLast(") ").trim().split(' ')[19]
    }
}
