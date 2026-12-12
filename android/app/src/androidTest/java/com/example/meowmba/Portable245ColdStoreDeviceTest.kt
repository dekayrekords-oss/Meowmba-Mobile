package com.example.meowmba

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import android.os.Debug
import android.os.PowerManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.meowmba.core.agent.*
import com.example.meowmba.core.agent.bundles.Lfm3BundleRegistry
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.util.UUID

/** Real assets/provider, empty task-owned model store, real Android memory.
 * Only the storage directory is scoped; no preferences, old stores or chats are
 * read/removed. This is first model preparation, not full app-onboarding proof. */
@RunWith(AndroidJUnit4::class)
class Portable245ColdStoreDeviceTest {
    @Test fun emptyStorePreparesIncludedModelAndAnswers(): Unit = runBlocking {
        val base = Qa229DeviceGuard.requireTarget()
        check(base.applicationContext.javaClass == Application::class.java)
        check(BuildConfig.VERSION_CODE == 245 && BuildConfig.LOCAL_LFM_CHAT && BuildConfig.QA_LFM3_CHAT)
        check(!LocalInferenceRuntime.isLoaded && !LocalInferenceRuntime.isGenerating)
        val spec = Lfm3BundleRegistry.TEXT
        val token = UUID.randomUUID().toString()
        val owned = File(base.cacheDir, "qa-portable245-coldstore-" + token)
        check(!owned.exists() && owned.mkdir() && !Files.isSymbolicLink(owned.toPath()))
        val scoped = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = owned
        }
        val reportDir = File(checkNotNull(base.getExternalFilesDir(null)), "qa-portable245-coldstore-" + token)
        check(!reportDir.exists() && reportDir.mkdir())
        val output = File(reportDir, "report.json")
        val report = JSONObject().put("status", "started").put("package", base.packageName)
            .put("scope", "Empty model-store preparation using real packaged assets and real provider; not full onboarding")
            .put("only_storage_directory_scoped", true).put("memory_or_thermal_faked", false)
            .put("network_source_used", false).put("owner_data_or_preferences_read", false)
            .put("configured_native_sha256", BuildConfig.LOCAL_LFM_NATIVE_SHA256)
            .put("model_sha256", spec.model.sha256).put("model_revision", spec.revision)
        var ownedTicket: Any? = null
        var failure: Throwable? = null
        var cleanup: Throwable? = null
        fun persist() { output.writeText(report.toString(2)) }
        persist()
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("QA_PORTABLE245_REPORT_PATH", output.absolutePath)
            putString("QA_PORTABLE245_PID", android.os.Process.myPid().toString())
        })
        try {
            check(Lfm3QaChat.store(scoped).verified(spec) == null)
            report.put("initial_store_empty", true).put("before_provider", memory(base)); persist()
            val info = ActivityManager.MemoryInfo()
            checkNotNull(base.getSystemService(ActivityManager::class.java)).getMemoryInfo(info)
            val power = checkNotNull(base.getSystemService(PowerManager::class.java))
            val safe = !info.lowMemory && info.availMem >= BuildConfig.LOCAL_LFM_COLD_FREE_BYTES &&
                power.currentThermalStatus == PowerManager.THERMAL_STATUS_NONE
            if (!safe) { report.put("status", "blocked_initial_memory_or_thermal_guard"); persist() }
            assumeTrue("First empty-store probe retains the unchanged cold guard and NORMAL thermal preflight", safe)
            val errors = JSONArray(); val answers = mutableListOf<String>()
            val start = android.os.SystemClock.elapsedRealtime()
            withTimeout(120_000) {
                withContext(LocalInferenceCancellation()) {
                    BasicChatProvider(scoped).generateStreaming(
                        "Use only this note: Nara's parcel is violet. Leo's parcel is orange. What color is Nara's parcel? Answer briefly."
                    ).collect { result ->
                        if (LocalInferenceRuntime.models.isLoaded(Lfm3QaChat.runtimeKey))
                            ownedTicket = LocalInferenceRuntime.models.releaseTicket()
                        when (result) {
                            is ModelResponse.Complete -> answers += result.text
                            is ModelResponse.Error -> errors.put(result.message)
                            else -> Unit
                        }
                    }
                }
            }
            report.put("provider_elapsed_ms", android.os.SystemClock.elapsedRealtime() - start)
                .put("errors", errors).put("answers", JSONArray(answers)).put("after_provider", memory(base))
            val metrics = Lfm3QaChat.lastMetrics?.let(::JSONObject)
            report.put("native_generation_metrics", metrics ?: JSONObject.NULL); persist()
            assertEquals("No fabricated fallback or native failure", 0, errors.length())
            assertEquals(1, answers.size)
            assertTrue("Grounded answer should identify violet", Regex("\\bviolet\\b", RegexOption.IGNORE_CASE).containsMatchIn(answers.single()))
            val bundle = checkNotNull(Lfm3QaChat.store(scoped).verified(spec))
            assertEquals(spec.model.bytes, bundle.modelFile.length())
            check(checkNotNull(metrics).getString("managed_bundle_id") == spec.id)
            check(metrics.getBoolean("diagnostics_generation_matches") && metrics.getString("finish_reason") == "eog")
            report.put("prepared_model_bytes", bundle.modelFile.length()).put("prepared_bundle_verified", true)
                .put("status", "empty_store_offline_preparation_and_grounded_answer")
                .put("reviewer_range_cold_admission_demonstrated", false)
        } catch (error: Throwable) {
            failure = error
            if (!report.optString("status").startsWith("blocked_")) report.put("status", "failed")
            report.put("failure_type", error.javaClass.name).put("failure_message", error.message?.take(500))
        } finally {
            try {
                withContext(NonCancellable) { withTimeout(15_000) {
                    ownedTicket?.let { LocalInferenceRuntime.releaseOwned(null, it) }
                    check(!LocalInferenceRuntime.isLoaded && !LocalInferenceRuntime.isGenerating)
                    val state = JSONObject(Lfm3Native.diagnostics())
                    check(state.getInt("live_handles") == 0 && !state.getBoolean("opening"))
                    report.put("native_after_cleanup", state).put("native_release_acknowledged", true)
                    val paths = Files.walk(owned.toPath()).use { it.iterator().asSequence().toList() }
                    check(paths.all { !Files.isSymbolicLink(it) && it.toFile().canonicalPath.startsWith(owned.canonicalPath) })
                    paths.sortedByDescending { it.nameCount }.forEach { Files.delete(it) }
                    report.put("test_owned_empty_store_removed", !owned.exists())
                } }
            } catch (error: Throwable) {
                cleanup = error; report.put("cleanup_failure", error.javaClass.name + ": " + error.message)
            }
            report.put("after_cleanup", memory(base)); persist()
            InstrumentationRegistry.getInstrumentation().addResults(Bundle().apply {
                putString("QA_PORTABLE245_REPORT_PATH", output.absolutePath)
                putString("QA_PORTABLE245_STATUS", report.optString("status"))
            })
        }
        failure?.let { throw it }; cleanup?.let { throw it }
    }

    private fun memory(context: Context): JSONObject {
        val info = ActivityManager.MemoryInfo()
        checkNotNull(context.getSystemService(ActivityManager::class.java)).getMemoryInfo(info)
        val native = Debug.MemoryInfo().also(Debug::getMemoryInfo)
        val rows = File("/proc/self/status").readLines().filter { it.startsWith("VmRSS:") || it.startsWith("VmHWM:") }
        val result = JSONObject().put("available_bytes", info.availMem).put("low_memory", info.lowMemory)
            .put("thermal_status", checkNotNull(context.getSystemService(PowerManager::class.java)).currentThermalStatus)
            .put("native_allocated_heap_bytes", Debug.getNativeHeapAllocatedSize())
            .put("fresh_resident_pss_component_sum_bytes", (native.dalvikPss.toLong() + native.nativePss + native.otherPss) * 1024)
        rows.forEach { result.put(if (it.startsWith("VmRSS:")) "rss_bytes" else "hwm_bytes", it.substringAfter(':').trim().substringBefore(' ').toLong() * 1024) }
        return result
    }
}
