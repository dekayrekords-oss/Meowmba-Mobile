package com.example.meowmba

import android.app.ActivityManager
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.meowmba.core.agent.BasicChatPolicy
import com.example.meowmba.core.agent.BasicChatProvider
import com.example.meowmba.core.agent.LocalInferenceRuntime
import com.example.meowmba.core.agent.ModelResponse
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Direct synthetic provider call only. Does not construct an Activity/ViewModel,
 * open Room/preferences, or inspect stored conversations in the now-used QA app.
 */
@RunWith(AndroidJUnit4::class)
class QaBasicAdmissionDeviceTest {
    @Test fun installedBuiltInSelectionUsesSmolQaProfile(): Unit {
        val context = Qa229DeviceGuard.requireTarget()
        // Read only the selected-provider setting. Never construct the chat
        // ViewModel, query Room, inspect conversations or change preferences.
        val selected = com.example.meowmba.core.security.SecureStorageManager(context)
            .getPreference("selected_model")
        val basicSelected = selected == BasicChatPolicy.LABEL
        val report = JSONObject().put("package", context.packageName)
            .put("basic_offline_chat_selected", basicSelected)
            .put("qa_smol_enabled", BuildConfig.QA_SMOL_CHAT)
            .put("context_tokens", BasicChatPolicy.CONTEXT_TOKENS)
            .put("cold_guard_bytes", BasicChatPolicy.COLD_FREE_BYTES)
            .put("conversation_data_read", false).put("settings_changed", false)
        println("QA_BASIC_SELECTION=" + report.toString())
        assertTrue("The QA app is not currently selecting Basic offline chat", basicSelected)
        assertTrue("The installed QA profile is not Smol", BuildConfig.QA_SMOL_CHAT)
    }

    @Test fun directSyntheticChatHonorsAdmissionOrAnswers(): Unit = runBlocking {
        val context = Qa229DeviceGuard.requireTarget()
        assumeTrue("A QA native generation is active; leave it untouched", !LocalInferenceRuntime.isGenerating)
        val report = JSONObject().put("package", context.packageName)
            .put("scope", "Direct BasicChatProvider synthetic prompt; no UI, ViewModel, Room or preferences")
            .put("prompt", "What is two plus two? Reply briefly.")
            .put("guard_changed", false).put("memory_pressure_induced", false)
            .put("native_initialize_counter_instrumented", false)
            .put("before_idle_release", sample(context)).put("status", "started")
        var primaryFailure: Throwable? = null
        var cleanupFailure: Throwable? = null
        val started = SystemClock.elapsedRealtime()
        val errors = mutableListOf<String>()
        val answers = mutableListOf<String>()
        var partials = 0
        try {
            // releaseIdle never closes an active generation. If the process
            // became busy, decline the probe instead of cancelling user work.
            LocalInferenceRuntime.releaseIdle()
            assumeTrue("QA became busy; leave native work untouched", !LocalInferenceRuntime.isGenerating)
            assertFalse("The direct cold-admission probe requires no resident engine", LocalInferenceRuntime.isLoaded)
            report.put("before_provider", sample(context))
            withTimeout(120_000) {
                BasicChatProvider(context).generateStreaming("What is two plus two? Reply briefly.").collect { response ->
                    when (response) {
                        is ModelResponse.Progress -> Unit
                        is ModelResponse.Partial -> partials++
                        is ModelResponse.Complete -> answers.add(response.text)
                        is ModelResponse.Error -> errors.add(response.message)
                    }
                }
            }
            report.put("partial_event_count", partials).put("complete_event_count", answers.size)
                .put("error_messages", JSONArray(errors)).put("after_provider", sample(context))
            if (errors.isNotEmpty()) {
                val error = errors.single()
                val memory = error.contains("AI chat is paused because there isn't enough available memory")
                val thermal = error.contains("AI chat is paused because the phone needs to cool down")
                assertTrue("Unexpected provider failure: $error", memory || thermal)
                assertTrue("Admission error omitted the no-answer disclosure", error.contains("No AI answer was generated"))
                assertTrue("Admission refusal emitted an AI completion", answers.isEmpty())
                assertTrue("Admission refusal emitted model text", partials == 0)
                withTimeout(10_000) {
                    while (LocalInferenceRuntime.isLoaded || LocalInferenceRuntime.isGenerating) {
                        LocalInferenceRuntime.releaseIdle()
                        delay(25)
                    }
                }
                report.put("status", "admission_refusal_no_ai_completion")
                    .put("reason", if (memory) "memory" else "temperature")
                    .put("generative_chat_usable", false)
                    .put("source_contract", "BasicChatProvider's preflight requireBasicAdmission runs before BundledChatAssets.prepare and native engine construction. A preflight refusal returns before native initialization; snapshots do not independently identify which admission check refused.")
            } else {
                assertTrue("Provider did not emit exactly one terminal answer", answers.size == 1)
                val answer = answers.single()
                assertTrue("Native arithmetic probe did not answer: $answer",
                    answer.contains("4") || answer.contains("four", ignoreCase = true))
                report.put("status", "actual_native_answer")
                    .put("synthetic_answer", answer).put("generative_chat_usable_at_this_sample", true)
            }
        } catch (error: Throwable) {
            primaryFailure = error
            // Evidence allocation/logging must not replace an actual OOM with
            // a secondary reporting failure. Rethrow the original Throwable.
            runCatching { println("QA_BASIC_ADMISSION_THROWABLE=" + error.javaClass.name) }
            runCatching {
                val status = when (error) {
                    is OutOfMemoryError -> "actual_out_of_memory_error"
                    is org.junit.AssumptionViolatedException -> "skipped_active_generation"
                    else -> "failed"
                }
                report.put("status", status)
                    .put("failure_type", error.javaClass.name).put("failure_message", error.message)
                    .put("error_messages", JSONArray(errors)).put("complete_event_count", answers.size)
            }
            throw error
        } finally {
            try {
                withContext(NonCancellable) {
                    if (!LocalInferenceRuntime.isGenerating) LocalInferenceRuntime.releaseIdle()
                }
            } catch (error: Throwable) {
                cleanupFailure = error
                primaryFailure?.let { original -> runCatching { original.addSuppressed(error) } }
            }
            runCatching {
                report.put("elapsed_ms", SystemClock.elapsedRealtime() - started)
                    .put("after_cleanup", sample(context))
                cleanupFailure?.let { report.put("cleanup_failure_type", it.javaClass.name) }
                println("QA_BASIC_ADMISSION=" + report.toString())
            }
            if (primaryFailure == null) cleanupFailure?.let { throw it }
        }
        Unit
    }

    private fun sample(context: Context): JSONObject {
        val memory = ActivityManager.MemoryInfo()
        checkNotNull(context.getSystemService(ActivityManager::class.java)).getMemoryInfo(memory)
        val thermal = checkNotNull(context.getSystemService(PowerManager::class.java)).currentThermalStatus
        return JSONObject().put("available_bytes", memory.availMem).put("total_bytes", memory.totalMem)
            .put("android_low_memory", memory.lowMemory).put("thermal_status", thermal)
            .put("cold_guard_bytes", BasicChatPolicy.COLD_FREE_BYTES)
            .put("memory_cold_allowed", BasicChatPolicy.allowMemory(memory.totalMem, memory.availMem, memory.lowMemory, false))
            .put("native_engine_loaded", LocalInferenceRuntime.isLoaded)
            .put("native_generation_active", LocalInferenceRuntime.isGenerating)
    }
}
