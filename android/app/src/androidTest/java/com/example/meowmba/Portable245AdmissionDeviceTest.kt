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
import com.example.meowmba.core.agent.BasicChatProvider
import com.example.meowmba.core.agent.Lfm3Native
import com.example.meowmba.core.agent.Lfm3QaChat
import com.example.meowmba.core.agent.LocalAiPressureEvents
import com.example.meowmba.core.agent.LocalInferenceCancellation
import com.example.meowmba.core.agent.LocalInferenceRuntime
import com.example.meowmba.core.agent.ModelResponse
import com.example.meowmba.core.agent.bundles.Lfm3BundleRegistry
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** One real provider call at naturally available RAM. No Activity, preferences,
 * conversations, external model download, permission change or induced pressure.
 * Run alone with AuditAcceptanceRunner; an admission pass is not useful chat.
 */
@RunWith(AndroidJUnit4::class)
class Portable245AdmissionDeviceTest {
    @Test fun naturalMemoryAdmissionOrGroundedAnswer(): Unit = runBlocking {
        val context = Qa229DeviceGuard.requireTarget()
        check(context.applicationContext.javaClass == Application::class.java) {
            "Use AuditAcceptanceRunner's plain Application"
        }
        check(ran.compareAndSet(false, true)) { "Run once per fresh instrumentation process" }
        check(BuildConfig.VERSION_CODE == 245 && BuildConfig.LOCAL_LFM_CHAT && BuildConfig.QA_LFM3_CHAT)
        check(!BuildConfig.QA_SMOL_CHAT && !BuildConfig.LOCAL_SMALL_CHAT)
        check(BuildConfig.LOCAL_LFM_NATIVE_SHA256 == NATIVE_SHA && BuildConfig.QA_LFM3_NATIVE_SHA256 == NATIVE_SHA)
        check(Lfm3BundleRegistry.TEXT.model.sha256 == MODEL_SHA)
        check(!LocalInferenceRuntime.isGenerating && !LocalInferenceRuntime.isLoaded) {
            "Preserve an existing QA native lease; this fixture requires an empty pool"
        }
        check(LocalAiPressureEvents.latest.value == null) { "Preserve an existing QA pressure event" }

        // Loads only the configured library, not a model. Physical APK bytes
        // must also be verified independently by the host artifact receipt.
        val nativeBefore = JSONObject(Lfm3Native.diagnostics())
        check(nativeBefore.getString("runtime_commit") == RUNTIME_COMMIT)
        check(nativeBefore.getString("cpu_arch") == "armv8-a")
        check(!nativeBefore.getBoolean("cpu_feature_guard_enabled") && nativeBefore.getBoolean("cpu_requirements_met"))
        check(nativeBefore.getInt("live_handles") == 0 && !nativeBefore.getBoolean("opening"))

        val root = checkNotNull(context.getExternalFilesDir(null))
        val folder = File(root, "qa-portable245-admission-${UUID.randomUUID()}")
        check(!folder.exists() && !Files.isSymbolicLink(folder.toPath()))
        check(folder.canonicalFile.parentFile == root.canonicalFile && folder.mkdir())
        val output = File(folder, "report.json")
        val progress = JSONArray()
        val errors = mutableListOf<String>()
        val completions = mutableListOf<String>()
        val partial = StringBuilder()
        var partialEvents = 0
        var providerCalls = 0
        var ownedTicket: Any? = null
        var ownedPressureId: Long? = null
        var failure: Throwable? = null
        var cleanupFailure: Throwable? = null
        val previousGeneration = Lfm3QaChat.lastMetrics?.let { JSONObject(it).optLong("managed_generation_id", -1) } ?: -1L
        val report = JSONObject().put("status", "started")
            .put("package", context.packageName).put("pid", Process.myPid()).put("uid", Process.myUid())
            .put("version_code", BuildConfig.VERSION_CODE).put("version_name", BuildConfig.VERSION_NAME)
            .put("application", context.applicationContext.javaClass.name)
            .put("configured_native_sha256", NATIVE_SHA).put("model_sha256", MODEL_SHA)
            .put("model_revision", Lfm3BundleRegistry.TEXT.revision).put("runtime_commit", RUNTIME_COMMIT)
            .put("native_before", nativeBefore).put("synthetic_prompt", PROMPT)
            .put("provider_call_limit", 1).put("fixture_retry_loop", false)
            .put("memory_pressure_induced", false).put("guard_changed", false)
            .put("owner_content_or_preferences_read", false).put("settings_or_permissions_changed", false)
            .put("network_or_cloud_called_by_fixture", false)
            .put("measurement_limits", "Before/after snapshots are not peaks. Fresh Debug memory-info requests may still reflect OS caching and can perturb latency. Initial available RAM is not the later native admission sample.")
            .put("timeout_limit", "Coroutine timeout cannot hard-preempt native cold open before a handle is published; the host must retain its external QA-only hang watchdog.")

        fun persist() {
            report.put("provider_calls", providerCalls).put("progress", progress)
                .put("errors", JSONArray(errors)).put("complete_count", completions.size)
                .put("partial_event_count", partialEvents).put("synthetic_partial_text", partial.toString())
                .put("synthetic_completions", JSONArray(completions))
            output.writeText(report.toString(2))
        }
        fun captureOwnedLease() {
            // This isolated process began with an empty pool. Capture only the
            // matching text lease while collecting our one call; later use
            // changes the opaque ticket and makes release a harmless no-op.
            if (LocalInferenceRuntime.models.isLoaded(Lfm3QaChat.runtimeKey)) {
                ownedTicket = LocalInferenceRuntime.models.releaseTicket()
            }
            LocalAiPressureEvents.latest.value?.takeIf { it.capability == "text" }?.let {
                ownedPressureId = it.id
            }
        }
        persist()
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("QA_PORTABLE245_REPORT_PATH", output.absolutePath)
            putString("QA_PORTABLE245_PID", Process.myPid().toString())
            putString("QA_PORTABLE245_UID", Process.myUid().toString())
        })
        try {
            report.put("before_provider", memory(context))
            val started = SystemClock.elapsedRealtime()
            providerCalls++
            withTimeout(120_000) {
                withContext(LocalInferenceCancellation()) {
                    BasicChatProvider(context).generateStreaming(PROMPT).collect { response ->
                        captureOwnedLease()
                        when (response) {
                            is ModelResponse.Progress -> progress.put(response.message)
                            is ModelResponse.Partial -> { partialEvents++; partial.append(response.text) }
                            is ModelResponse.Complete -> completions += response.text
                            is ModelResponse.Error -> errors += response.message
                        }
                    }
                }
            }
            captureOwnedLease()
            report.put("provider_elapsed_ms", SystemClock.elapsedRealtime() - started)
                .put("after_provider", memory(context))
            val metrics = Lfm3QaChat.lastMetrics?.let(::JSONObject)
            report.put("native_generation_metrics", metrics ?: JSONObject.NULL)
            if (errors.isNotEmpty()) {
                assertEquals("One truthful terminal error is required", 1, errors.size)
                val error = errors.single()
                val simpleMemory = error.startsWith("AI chat is paused because there isn't enough available memory,")
                val simpleThermal = error.startsWith("AI chat is paused because the phone needs to cool down,")
                val recoveredAdmission = error.startsWith("Local AI was paused by its memory check.") &&
                    error.contains("safe admission is still unavailable") && error.contains("No automatic retry was made")
                assertTrue("Unexpected allocation/native/provider failure: $error", simpleMemory || simpleThermal || recoveredAdmission)
                if (simpleMemory || simpleThermal) assertTrue(error.contains("so I didn't answer"))
                assertEquals("A refusal must not produce model partials", 0, partialEvents)
                assertTrue("A refusal must not invent an AI completion", completions.isEmpty())
                report.put("status", "protective_refusal_no_ai_completion")
                    .put("refusal_kind", if (simpleThermal) "temperature" else "memory")
                    .put("generative_chat_usable", false)
                    .put("reviewer_range_functionality_demonstrated", false)
            } else {
                assertEquals("One actual model completion is required", 1, completions.size)
                val answer = completions.single().trim()
                assertTrue("The grounded answer omitted amber", Regex("\\bamber\\b", RegexOption.IGNORE_CASE).containsMatchIn(answer))
                assertFalse("The grounded answer directly assigned the wrong color to Riko",
                    Regex("\\briko(?:['’]s)?(?:\\s+bag)?\\s+(?:is|=|:)\\s+green\\b", RegexOption.IGNORE_CASE).containsMatchIn(answer))
                assertFalse("Private/control marker leaked", Regex("(?i)<(?:think|/think|\\|im_start\\||\\|im_end\\||\\|fim_)").containsMatchIn(answer + partial))
                if (partial.isNotBlank()) assertEquals("Streaming and completion disagree", answer, partial.toString().trim())
                val actual = checkNotNull(metrics) { "Actual native generation metrics are missing" }
                check(actual.getBoolean("diagnostics_generation_matches"))
                check(actual.getLong("managed_generation_id") > 0 && actual.getLong("managed_generation_id") != previousGeneration)
                check(actual.getString("managed_bundle_id") == Lfm3BundleRegistry.TEXT.id)
                check(actual.getString("runtime_commit") == RUNTIME_COMMIT)
                check(actual.getString("finish_reason") == "eog" && actual.getInt("generated_tokens") > 0)
                check(!actual.getBoolean("private_channel_open") && !actual.getBoolean("filter_stopped"))
                report.put("status", "grounded_real_provider_answer")
                    .put("generative_chat_usable", true)
                    .put("quality_scope", "One short grounded extraction; not broad quality or multi-turn acceptance")
                    .put("manual_grounding_review_required", true)
                    .put("reviewer_range_functionality_demonstrated", false)
            }
            assertEquals(1, providerCalls)
            persist()
        } catch (error: Throwable) {
            failure = error
            report.put("status", "failed").put("failure_type", error.javaClass.name)
                .put("failure_message", error.message?.take(700) ?: "No message")
        } finally {
            // No global cancellation/release: a newer use is not ours to close.
            try {
                withContext(NonCancellable) {
                    withTimeout(15_000) {
                        ownedTicket?.let { LocalInferenceRuntime.releaseOwned(null, it) }
                        check(!LocalInferenceRuntime.isGenerating && !LocalInferenceRuntime.isLoaded) {
                            "Native release was not acknowledged; no newer lease was forcibly closed"
                        }
                        val native = JSONObject(Lfm3Native.diagnostics())
                        check(native.getInt("live_handles") == 0 && !native.getBoolean("opening"))
                        check(native.getLong("opened") - nativeBefore.getLong("opened") ==
                            native.getLong("closed") - nativeBefore.getLong("closed"))
                        report.put("native_after_cleanup", native).put("owned_native_release_acknowledged", true)
                        ownedPressureId?.let { LocalAiPressureEvents.dismiss(it) }
                    }
                }
            } catch (error: Throwable) {
                cleanupFailure = error
                report.put("status_before_cleanup_failure", report.optString("status"))
                    .put("status", "cleanup_failed").put("owned_native_release_acknowledged", false)
                    .put("cleanup_failure", error.javaClass.name + ": " + error.message?.take(350))
                failure?.addSuppressed(error)
            }
            runCatching { report.put("after_cleanup", memory(context)); persist() }.onFailure { evidence ->
                if (failure == null) failure = evidence else failure?.addSuppressed(evidence)
            }
            InstrumentationRegistry.getInstrumentation().addResults(Bundle().apply {
                putString("QA_PORTABLE245_REPORT_PATH", output.absolutePath)
                putString("QA_PORTABLE245_STATUS", report.optString("status"))
                putString("QA_PORTABLE245_CLEANUP_ACKNOWLEDGED", (cleanupFailure == null).toString())
            })
            println("QA_PORTABLE245_REPORT_PATH=${output.absolutePath}")
        }
        failure?.let { throw it }
        cleanupFailure?.let { throw it }
    }

    /** Requested afresh at each boundary. No system allocation/pressure cap or
     * instantaneous native admission decision is inferred from these samples. */
    private fun memory(context: Context): JSONObject {
        val started = SystemClock.elapsedRealtime()
        val am = ActivityManager.MemoryInfo()
        checkNotNull(context.getSystemService(ActivityManager::class.java)).getMemoryInfo(am)
        val rows = File("/proc/self/status").useLines { lines -> lines.filter {
            it.startsWith("VmRSS:") || it.startsWith("VmHWM:")
        }.associate { line ->
            val parts = line.trim().split(Regex("\\s+"))
            parts[0].removeSuffix(":") to parts[1].toLong() * 1024
        } }
        val pssStarted = SystemClock.elapsedRealtime()
        val own = Debug.MemoryInfo()
        Debug.getMemoryInfo(own)
        return JSONObject().put("elapsed_realtime_ms", SystemClock.elapsedRealtime())
            .put("total_bytes", am.totalMem).put("available_bytes", am.availMem)
            .put("threshold_bytes", am.threshold).put("low_memory", am.lowMemory)
            .put("thermal_status", checkNotNull(context.getSystemService(PowerManager::class.java)).currentThermalStatus)
            .put("rss_bytes", checkNotNull(rows["VmRSS"])).put("hwm_bytes", checkNotNull(rows["VmHWM"]))
            .put("native_allocated_heap_bytes", Debug.getNativeHeapAllocatedSize())
            .put("managed_used_heap_bytes", Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory())
            .put("fresh_debug_memory_info_requested", true)
            .put("resident_pss_component_sum_bytes", (own.dalvikPss.toLong() + own.nativePss + own.otherPss) * 1024)
            .put("raw_total_pss_bytes", own.totalPss.toLong() * 1024)
            .put("pss_request_wall_ms", SystemClock.elapsedRealtime() - pssStarted)
            .put("snapshot_wall_ms", SystemClock.elapsedRealtime() - started)
    }

    private companion object {
        val ran = AtomicBoolean(false)
        const val NATIVE_SHA = "cc73cb17a5ffaa0465ece62e341eff6915fe7107d951c47ba914ac7084411723"
        const val MODEL_SHA = "3793e1e6e2266919d6e015287221b41100175a98eddaba92e111aed3b05c93c4"
        const val RUNTIME_COMMIT = "8642541b255bfb5dc39cd351a178be09013a55d6"
        const val PROMPT = "Use only this note: Riko's bag is amber. Sela's bag is green. What color is Riko's bag? Answer briefly."
    }
}
