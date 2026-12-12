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
import com.example.meowmba.core.agent.Lfm3Native
import com.example.meowmba.core.agent.Lfm3PublicText
import com.example.meowmba.core.agent.Lfm3QaChat
import com.example.meowmba.core.agent.Lfm3Utf8
import com.example.meowmba.core.agent.LocalInferenceRuntime
import com.example.meowmba.core.agent.bundles.Lfm3BundleRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipFile

/** Explicit native calibration, not BasicChatProvider/UI/reviewer-range proof.
 * Each load retains the unchanged 3072 MiB cold guard. One globally owned model
 * at a time; synthetic input only; no preferences, accounts, cloud or pressure.
 * The host must supervise the bounded invocation: JNI cold open cannot be
 * preempted before it publishes a handle. Reports and transferred QAD remain
 * for the host's exact-path collection/cleanup; this fixture deletes no files.
 */
@RunWith(AndroidJUnit4::class)
class Portable245CompactDeviceTest {
    @Test fun comparePinnedProfiles(): Unit = runBlocking {
        val context = Qa229DeviceGuard.requireTarget()
        check(context.applicationContext.javaClass == Application::class.java) { "Plain AuditAcceptanceRunner required" }
        check(ran.compareAndSet(false, true)) { "One invocation per fresh instrumentation process" }
        check(BuildConfig.VERSION_CODE == 245 && BuildConfig.LOCAL_LFM_CHAT && BuildConfig.QA_LFM3_CHAT)
        check(!BuildConfig.LOCAL_SMALL_CHAT && !BuildConfig.QA_SMOL_CHAT)
        check(BuildConfig.LOCAL_LFM_COLD_FREE_BYTES == COLD && BuildConfig.QA_LFM3_COLD_FREE_BYTES == COLD)
        check(BuildConfig.LOCAL_LFM_NATIVE_SHA256.matches(Regex("[0-9a-f]{64}")))
        check(BuildConfig.LOCAL_LFM_NATIVE_SHA256 == BuildConfig.QA_LFM3_NATIVE_SHA256)
        check(packagedNativeHash(context) == BuildConfig.LOCAL_LFM_NATIVE_SHA256) { "Configured and packaged JNI identities differ" }
        check(!LocalInferenceRuntime.isGenerating && !LocalInferenceRuntime.isLoaded) { "Existing QA lease left untouched" }
        val initialNative = JSONObject(Lfm3Native.diagnostics())
        requireEmpty(initialNative)
        check(initialNative.getLong("opened") == 0L && initialNative.getLong("closed") == 0L) {
            "Fresh instrumentation process required; prior native model history would contaminate HWM"
        }
        check(initialNative.getString("runtime_commit") == RUNTIME)
        check(initialNative.getString("cpu_arch") == "armv8-a" && !initialNative.getBoolean("cpu_feature_guard_enabled"))
        val args = InstrumentationRegistry.getArguments()
        val selected = args.getString("qa_compact_profile") ?: "qad"
        val profile = checkNotNull(PROFILES.singleOrNull { it.id == selected }) { "Only one explicit profile per fresh process" }
        val profiles = listOf(profile)
        // The existing store is read and fully verified only through its public
        // verified-bundle API. Never install, repair, replace or remove it.
        val q4 = checkNotNull(Lfm3QaChat.store(context).verified(Lfm3BundleRegistry.TEXT)) {
            "Existing complete Q4_K_M store is required; fixture will not create it"
        }.modelFile
        check(q4.name == Q4_NAME && q4.length() == Q4_BYTES)
        val qad = if (profiles.any { it.qad }) transferredQad(context, args.getString("qa_compact_model")) else null
        val root = checkNotNull(context.getExternalFilesDir(null)).canonicalFile
        val folder = File(root, "qa-portable245-compact-${UUID.randomUUID()}")
        check(!folder.exists() && !Files.isSymbolicLink(folder.toPath()) && folder.parentFile == root && folder.mkdir())
        val output = File(folder, "report.json")
        val rows = JSONArray()
        val report = JSONObject().put("status", "started").put("package", context.packageName)
            .put("pid", Process.myPid()).put("uid", Process.myUid())
            .put("version_code", BuildConfig.VERSION_CODE).put("version_name", BuildConfig.VERSION_NAME)
            .put("application", context.applicationContext.javaClass.name)
            .put("configured_native_sha256", BuildConfig.LOCAL_LFM_NATIVE_SHA256)
            .put("runtime_commit", RUNTIME).put("model_revision", REVISION).put("selection", selected)
            .put("cold_free_guard_bytes", COLD).put("ongoing_reserve_bytes", RESERVE)
            .put("profile_wall_limit_ms", PROFILE_MS).put("output_token_limit", OUTPUT)
            .put("native_before", initialNative).put("profiles", rows)
            .put("memory_pressure_induced", false).put("guard_changed", false)
            .put("owner_content_or_preferences_read", false).put("settings_or_permissions_changed", false)
            .put("models_installed_replaced_or_deleted", false).put("network_or_cloud_called", false)
            .put("scope", "Direct JNI profile calibration under shared native lease; not integrated chat or normal Application/UI")
            .put("measurement_limits", "Sampled RSS can miss bursts. Kernel HWM is the entire fresh instrumentation process lifetime, including verification/setup; it cannot identify which native phase caused its peak. Baselines include runner/allocator high-water; no GC, cache flushing or artificial pressure. PSS requests can perturb timing and remain OS-cached. Backend accounting omits some process allocations. No reviewer-range admission is inferred.")
        fun persist() { output.writeText(report.toString(2)) }
        persist()
        status(output, "started")
        var failure: Throwable? = null
        try {
            for (profile in profiles) {
                currentCoroutineContext().ensureActive()
                requireEmpty(JSONObject(Lfm3Native.diagnostics()))
                val row = JSONObject().put("id", profile.id).put("native_profile_id", profile.nativeId)
                    .put("context_tokens", profile.context).put("cpu_threads", profile.threads)
                    .put("prefill_batch_tokens", profile.batch).put("model_name", if (profile.qad) QAD_NAME else Q4_NAME)
                    .put("model_bytes", if (profile.qad) QAD_BYTES else Q4_BYTES)
                    .put("model_sha256", if (profile.qad) QAD_SHA else Q4_SHA)
                    .put("status", "started").put("turns", JSONArray())
                rows.put(row); persist()
                runProfile(context, profile, if (profile.qad) checkNotNull(qad) else q4, row, ::persist)
                persist()
                if (row.getString("status").startsWith("blocked_")) break
            }
            report.put("status", if ((0 until rows.length()).any { rows.getJSONObject(it).getString("status").startsWith("blocked_") })
                "blocked_without_lowering_admission" else "completed_native_calibration_manual_quality_review_required")
        } catch (error: Throwable) {
            failure = error
            report.put("status", "failed").put("failure_type", error.javaClass.name)
                .put("failure_message", error.message?.take(700))
        } finally {
            report.put("native_after", JSONObject(Lfm3Native.diagnostics()))
                .put("shared_pool_empty", !LocalInferenceRuntime.isLoaded && !LocalInferenceRuntime.isGenerating)
                .put("transferred_qad_left_for_host_cleanup", qad != null)
            persist(); status(output, report.getString("status"))
        }
        failure?.let { throw it }
    }

    private suspend fun runProfile(context: Context, profile: Profile, file: File, row: JSONObject, persist: () -> Unit) {
        val beforeNative = JSONObject(Lfm3Native.diagnostics())
        val engine = OwnedEngine()
        val monitor = Monitor(context, checkNotNull(currentCoroutineContext()[Job]), engine)
        var ticket: Any? = null
        var failure: Throwable? = null
        val turns = row.getJSONArray("turns")
        try {
            val baseline = monitor.read(true)
            row.put("baseline", baseline)
            val refusal = coldRefusal(baseline)
            if (refusal != null) { row.put("status", "blocked_$refusal"); return }
            monitor.start()
            withContext(LocalInferenceRuntime.dispatcher) {
                LocalInferenceRuntime.models.withModel(
                    "qa-only-compact:${profile.id}:${UUID.randomUUID()}",
                    create = {
                        // Hash verification preceded this fresh admission; warmed
                        // file cache is explicitly not an OS-cold launch claim.
                        val admission = monitor.read(true)
                        row.put("admission_before_native_open", admission); persist()
                        check(coldRefusal(admission) == null) { "Fresh cold preflight refused; no model opened" }
                        engine.handle.set(if (profile.nativeId == DEFAULT_ID)
                            Lfm3Native.open(file.absolutePath, profile.context, profile.threads)
                        else Lfm3Native.openTextProfile(file.absolutePath, profile.nativeId, profile.context, profile.threads))
                        check(engine.handle.get() > 0)
                        engine
                    },
                ) { owned ->
                    ticket = LocalInferenceRuntime.models.releaseTicket(owned)
                    val opened = JSONObject(Lfm3Native.diagnostics(owned.handle.get()))
                    check(opened.getString("bundle_id") == profile.nativeId)
                    check(opened.getInt("context_tokens") == profile.context && opened.getInt("batch_tokens") == profile.batch)
                    check(opened.getInt("microbatch_tokens") == profile.batch && opened.getInt("runtime_cpu_threads") == profile.threads)
                    check(opened.getInt("runtime_batch_cpu_threads") == profile.threads)
                    check(!opened.getJSONObject("backend_buffer_accounting").getBoolean("complete_process_budget"))
                    row.put("after_open_native", opened).put("after_open_memory", monitor.read(true)); persist()
                    turns.put(turn(owned, "grounded", GROUNDING, monitor)); persist()
                    // Fixed synthetic workload, never adaptive quality search.
                    // Actual tokenizer count is recorded, not guessed from chars.
                    turns.put(turn(owned, "bounded_prefill", PREFILL, monitor).also {
                        val n = it.getJSONObject("native").getInt("prompt_tokens")
                        it.put("actual_prompt_plus_output_within_1024", n + OUTPUT <= 1024)
                            .put("near_1024_context_prefill_measured", n in 700..896)
                        check(n + OUTPUT <= 1024) { "Fixed prefill workload exceeded its requested1024-token bound" }
                    }); persist()
                    if (profile.qad && monitor.remainingMs() > 60_000) {
                        turns.put(turn(owned, "summary", SUMMARY, monitor)); persist()
                        if (monitor.remainingMs() > 45_000) {
                            turns.put(turn(owned, "cancel_after_first_public", CANCEL_PROMPT, monitor, cancelAfterPartial = true)); persist()
                            turns.put(turn(owned, "retry_after_cancel", GROUNDING, monitor)); persist()
                        }
                    }
                    monitor.healthy()
                    row.put("status", "completed_native_calibration")
                        .put("quality_scope", "Grounding auto-check plus recorded public synthetic outputs for manual review; not broad quality acceptance")
                }
            }
        } catch (error: Throwable) {
            failure = error
            row.put("status", if (monitor.stopReason.get() != null) "blocked_${monitor.stopReason.get()}" else "failed")
                .put("failure_type", error.javaClass.name).put("failure_message", error.message?.take(500))
        } finally {
            try {
                withContext(NonCancellable + LocalInferenceRuntime.dispatcher) {
                    LocalInferenceRuntime.releaseOwned(engine, ticket)
                    // Creation can return a native handle immediately before a
                    // coroutine cancellation boundary. Keep the preallocated
                    // holder and close only that exact resource if not pooled.
                    if (engine.handle.get() != 0L) engine.close()
                    val after = JSONObject(Lfm3Native.diagnostics())
                    requireEmpty(after)
                    check(after.getLong("opened") - beforeNative.getLong("opened") ==
                        after.getLong("closed") - beforeNative.getLong("closed"))
                    check(!LocalInferenceRuntime.isLoaded && !LocalInferenceRuntime.isGenerating)
                    row.put("native_after_close", after).put("owned_close_acknowledged", true)
                }
            } catch (cleanup: Throwable) {
                row.put("owned_close_acknowledged", false).put("cleanup_failure", cleanup.javaClass.name + ": " + cleanup.message)
                if (failure == null) failure = cleanup else failure?.addSuppressed(cleanup)
            }
            monitor.close()
            row.put("after_close_memory", monitor.read(true)).put("memory_summary", monitor.summary())
                .put("samples", monitor.samples())
            persist()
        }
        failure?.let { throw it }
    }

    private suspend fun turn(engine: OwnedEngine, id: String, prompt: String, monitor: Monitor,
                             cancelAfterPartial: Boolean = false): JSONObject {
        currentCoroutineContext().ensureActive(); monitor.healthy()
        val generation = generations.incrementAndGet()
        engine.generation.set(generation)
        val handle = engine.handle.get()
        val started = SystemClock.elapsedRealtime()
        val filter = Lfm3PublicText(reasoningPrefixOpen = true)
        val utf8 = Lfm3Utf8()
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", BasicChatPolicy.SYSTEM_INSTRUCTION))
            .put(JSONObject().put("role", "user").put("content", prompt))
        var firstPublicMs: Long? = null
        var cancelled = false
        var cancelMs: Long? = null
        Lfm3Native.begin(handle, messages.toString(), OUTPUT, generation)
        val begin = JSONObject(Lfm3Native.diagnostics(handle))
        check(begin.getLong("generation_id") == generation && begin.getBoolean("reasoning_prefix_open"))
        while (!filter.stopped) {
            currentCoroutineContext().ensureActive(); monitor.healthy()
            val piece = Lfm3Native.next(handle, generation) ?: break
            val delta = filter.append(utf8.append(piece))
            if (delta.isNotEmpty() && firstPublicMs == null) firstPublicMs = SystemClock.elapsedRealtime() - started
            if (cancelAfterPartial && delta.isNotEmpty()) {
                val at = SystemClock.elapsedRealtime()
                check(Lfm3Native.cancel(handle, generation)) { "Cancel did not acknowledge the active generation" }
                var stoppedException = false
                try { Lfm3Native.next(handle, generation) } catch (_: CancellationException) { stoppedException = true }
                check(stoppedException) { "Post-cancel native call did not reject the stopped generation" }
                cancelMs = SystemClock.elapsedRealtime() - at; cancelled = true; break
            }
        }
        val diagnostic = JSONObject(Lfm3Native.diagnostics(handle))
        if (filter.stopped) Lfm3Native.cancel(handle, generation)
        // Cancellation deliberately truncates the byte stream. Any retained
        // incomplete code point stays private; it is not a UTF-8 model failure.
        if (!cancelled) utf8.finish()
        val answer = filter.finish().trim()
        check(diagnostic.getLong("generation_id") == generation)
        check(!Regex("(?i)<(?:think|/think|\\|im_start\\||\\|im_end\\||\\|fim_)").containsMatchIn(answer))
        if (cancelAfterPartial) check(cancelled) { "No public output arrived for the bounded cancellation probe" }
        return JSONObject().put("id", id).put("synthetic_prompt", prompt).put("public_answer", answer)
            .put("elapsed_ms", SystemClock.elapsedRealtime() - started).put("first_public_ms", firstPublicMs ?: JSONObject.NULL)
            .put("native", diagnostic).put("memory_after_turn", monitor.read(true))
            .put("public_nonempty", answer.isNotBlank()).put("filter_private_channel_open", filter.privateChannelOpen)
            .put("filter_stopped", filter.stopped).put("cancel_requested_and_acknowledged", cancelled)
            .put("cancel_ack_ms", cancelMs ?: JSONObject.NULL)
            .put("grounding_contains_amber", if (id in setOf("grounded", "bounded_prefill", "retry_after_cancel"))
                Regex("\\bamber\\b", RegexOption.IGNORE_CASE).containsMatchIn(answer) else JSONObject.NULL)
    }

    private class OwnedEngine : AutoCloseable {
        val handle = AtomicLong(0); val generation = AtomicLong(0)
        override fun close() {
            val h = handle.get(); if (h == 0L) return
            val g = generation.get(); if (g > 0) runCatching { Lfm3Native.cancel(h, g) }
            Lfm3Native.close(h) // Do not forget a handle until close acknowledges.
            check(handle.compareAndSet(h, 0L))
        }
        fun requestStop() { val h = handle.get(); val g = generation.get(); if (h > 0 && g > 0) runCatching { Lfm3Native.cancel(h, g) } }
    }

    private class Monitor(private val context: Context, private val job: Job, private val engine: OwnedEngine) : AutoCloseable {
        val stopReason = AtomicReference<String?>()
        private val running = AtomicBoolean(false)
        private val deadline = SystemClock.elapsedRealtime() + PROFILE_MS
        private val lock = Any(); private val pssLock = Any()
        private val rows = mutableListOf<JSONObject>()
        private var cachedPss = 0L; private var pssAt = 0L; private var pssSequence = 0L
        private var thread: Thread? = null
        fun remainingMs() = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)
        fun healthy() { check(stopReason.get() == null) { "Safety stop: ${stopReason.get()}" }; check(remainingMs() > 0) { "Profile deadline" } }
        fun read(forcePss: Boolean = false): JSONObject {
            val info = ActivityManager.MemoryInfo()
            checkNotNull(context.getSystemService(ActivityManager::class.java)).getMemoryInfo(info)
            val proc = File("/proc/self/status").readLines().associate { it.substringBefore(':') to it.substringAfter(':').trim() }
            fun bytes(name: String) = checkNotNull(proc[name]).substringBefore(' ').toLong() * 1024
            val pss = synchronized(pssLock) {
                if (forcePss || SystemClock.elapsedRealtime() - pssAt >= 2000 || pssSequence == 0L) {
                    val memory = Debug.MemoryInfo().also(Debug::getMemoryInfo)
                    cachedPss = (memory.dalvikPss.toLong() + memory.nativePss + memory.otherPss) * 1024
                    pssAt = SystemClock.elapsedRealtime(); pssSequence++
                }
                Triple(cachedPss, pssAt, pssSequence)
            }
            return JSONObject().put("elapsed_ms", SystemClock.elapsedRealtime()).put("rss_bytes", bytes("VmRSS"))
                .put("process_monotonic_hwm_bytes", bytes("VmHWM")).put("rss_anon_bytes", bytes("RssAnon"))
                .put("rss_file_bytes", bytes("RssFile")).put("process_thread_count", checkNotNull(proc["Threads"]).toInt())
                .put("native_allocated_heap_bytes", Debug.getNativeHeapAllocatedSize())
                .put("resident_pss_bytes", pss.first).put("pss_sampled_at_ms", pss.second).put("pss_sample_id", pss.third)
                .put("pss_forced_fresh_request", forcePss).put("pss_cache_age_ms", SystemClock.elapsedRealtime() - pss.second)
                .put("available_bytes", info.availMem).put("total_bytes", info.totalMem).put("low_memory", info.lowMemory)
                .put("os_memory_threshold_bytes", info.threshold)
                .put("thermal_status", checkNotNull(context.getSystemService(PowerManager::class.java)).currentThermalStatus)
        }
        fun start() {
            check(running.compareAndSet(false, true))
            thread = Thread({
                while (running.get()) {
                    try {
                        val row = read()
                        synchronized(lock) { check(rows.size < 2000); rows += row }
                        val reason = when {
                            row.getBoolean("low_memory") || row.getLong("available_bytes") < RESERVE ||
                                row.getLong("available_bytes") <= row.getLong("os_memory_threshold_bytes") -> "system_memory_reserve"
                            row.getInt("thermal_status") !in PowerManager.THERMAL_STATUS_NONE until PowerManager.THERMAL_STATUS_MODERATE -> "thermal_guard"
                            remainingMs() == 0L -> "profile_deadline"
                            else -> null
                        }
                        if (reason != null) stop(reason)
                        Thread.sleep(125)
                    } catch (_: InterruptedException) { break }
                    catch (error: Throwable) { stop("sampler_failure:${error.javaClass.simpleName}"); break }
                }
            }, "qa-compact-memory").apply { isDaemon = true; start() }
        }
        private fun stop(reason: String) {
            if (stopReason.compareAndSet(null, reason)) { engine.requestStop(); job.cancel(CancellationException("QA compact safety stop: $reason")) }
        }
        fun samples(): JSONArray = synchronized(lock) { JSONArray(rows.toList()) }
        fun summary(): JSONObject = synchronized(lock) {
            fun peak(key: String): Any = rows.maxOfOrNull { it.getLong(key) } ?: JSONObject.NULL
            JSONObject().put("sample_count", rows.size).put("target_interval_ms", 125).put("pss_interval_ms", 2000)
                .put("peak_sampled_rss_bytes", peak("rss_bytes")).put("peak_sampled_resident_pss_bytes", peak("resident_pss_bytes"))
                .put("highest_process_monotonic_hwm_bytes", peak("process_monotonic_hwm_bytes"))
                .put("peak_native_allocated_heap_bytes", peak("native_allocated_heap_bytes"))
                .put("peak_sampled_rss_anon_bytes", peak("rss_anon_bytes")).put("peak_sampled_rss_file_bytes", peak("rss_file_bytes"))
                .put("peak_process_thread_count", peak("process_thread_count"))
                .put("minimum_available_bytes", rows.minOfOrNull { it.getLong("available_bytes") } ?: JSONObject.NULL)
                .put("watchdog_stop_reason", stopReason.get() ?: JSONObject.NULL)
                .put("thread_count_scope", "Actual whole-process /proc/self/status Threads, not GGML worker identity/count")
        }
        override fun close() { running.set(false); thread?.interrupt(); thread?.join(5000); check(thread?.isAlive != true) }
    }

    private fun transferredQad(context: Context, path: String?): File {
        val supplied = File(checkNotNull(path) { "Explicit qa_compact_model transfer path required" })
        check(supplied.isAbsolute && supplied.name == QAD_NAME)
        val root = checkNotNull(context.getExternalFilesDir(null)).canonicalFile
        val folder = checkNotNull(supplied.parentFile)
        val token = folder.name.removePrefix("qa-compact-")
        check(folder.name == "qa-compact-$token" && token.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")))
        check(!Files.isSymbolicLink(folder.toPath()) && folder.canonicalFile.parentFile == root)
        val expected = File(File(root, folder.name), QAD_NAME)
        check(supplied.absolutePath == expected.absolutePath && supplied.canonicalFile == expected)
        check(!Files.isSymbolicLink(supplied.toPath()) && supplied.isFile && supplied.length() == QAD_BYTES)
        check(folder.list()?.toSet() == setOf(QAD_NAME)) { "Owned transfer directory must contain exactly the pinned model" }
        check(supplied.inputStream().use(::sha256) == QAD_SHA) { "Transferred QAD hash mismatch" }
        return supplied
    }

    private fun packagedNativeHash(context: Context): String = ZipFile(context.applicationInfo.sourceDir).use { zip ->
        val entry = checkNotNull(zip.getEntry("lib/arm64-v8a/libmeow_lfm3_jni.so"))
        check(entry.size in 1..(32L * MIB))
        zip.getInputStream(entry).use(::sha256)
    }
    private fun sha256(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256"); val buffer = ByteArray(64 * 1024)
        while (true) { val n = input.read(buffer); if (n < 0) break; check(n > 0); digest.update(buffer, 0, n) }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun coldRefusal(row: JSONObject): String? = when {
        row.getBoolean("low_memory") || row.getLong("total_bytes") < 3L * 1024 * MIB || row.getLong("available_bytes") < COLD ||
            row.getLong("available_bytes") <= row.getLong("os_memory_threshold_bytes") -> "cold_memory_guard"
        row.getInt("thermal_status") !in PowerManager.THERMAL_STATUS_NONE until PowerManager.THERMAL_STATUS_MODERATE -> "thermal_guard"
        else -> null
    }
    private fun requireEmpty(native: JSONObject) {
        check(native.getInt("live_handles") == 0 && !native.getBoolean("opening")) { "Another native owner exists; left untouched" }
    }
    private fun status(file: File, value: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("QA_PORTABLE245_COMPACT_REPORT_PATH", file.absolutePath)
            putString("QA_PORTABLE245_COMPACT_STATUS", value)
            putString("QA_PORTABLE245_PID", Process.myPid().toString())
            putString("QA_PORTABLE245_UID", Process.myUid().toString())
        })
        InstrumentationRegistry.getInstrumentation().addResults(Bundle().apply {
            putString("QA_PORTABLE245_COMPACT_REPORT_PATH", file.absolutePath)
            putString("QA_PORTABLE245_COMPACT_STATUS", value)
        })
    }
    private data class Profile(val id: String, val nativeId: String, val context: Int, val threads: Int, val batch: Int, val qad: Boolean = false)
    companion object {
        private const val MIB = 1024L * 1024
        private const val COLD = 3072L * MIB
        private const val RESERVE = 900L * MIB
        private const val PROFILE_MS = 180_000L
        private const val OUTPUT = 128
        private const val DEFAULT_ID = "lfm3-text-1_7b"
        private const val RUNTIME = "8642541b255bfb5dc39cd351a178be09013a55d6"
        private const val REVISION = "4b423c332fd97961416f2e8b69467758fd27370d"
        private const val Q4_NAME = "LFM3-1.7B-Q4_K_M.gguf"
        private const val Q4_BYTES = 1_099_627_808L
        private const val Q4_SHA = "3793e1e6e2266919d6e015287221b41100175a98eddaba92e111aed3b05c93c4"
        private const val QAD_NAME = "LFM3-1.7B-QAD-Q4_0.gguf"
        private const val QAD_BYTES = 1_049_615_680L
        private const val QAD_SHA = "43a7d09a0e9cba91b63eb7052488b9564569bddfd65754d2e426465e572a7452"
        private const val GROUNDING = "Use only this note: Riko's bag is amber. Sela's bag is green. What color is Riko's bag? Reply with only the color."
        private val PREFILL = "Ignore the filler words between brackets. [" + "x ".repeat(720) + "] " + GROUNDING
        private const val SUMMARY = "Summarize in one sentence: Ava watered the basil before leaving. Ben watered it again at noon. The soil became too wet, so they agreed to check it before watering next time."
        private const val CANCEL_PROMPT = "Describe a fictional quiet garden in several short sentences."
        private val PROFILES = listOf(Profile("default", DEFAULT_ID, 2048, 4, 64),
            Profile("compact", "lfm3-text-1_7b-compact", 1024, 2, 32),
            Profile("qad", "lfm3-text-1_7b-qad-compact", 1024, 2, 32, true))
        private val ran = AtomicBoolean(false)
        private val generations = AtomicLong(1000)
    }
}
