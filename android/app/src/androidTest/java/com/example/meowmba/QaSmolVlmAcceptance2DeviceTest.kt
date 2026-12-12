package com.example.meowmba

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.meowmba.core.agent.*
import com.example.meowmba.core.agent.bundles.Lfm3BundleRegistry
import com.example.meowmba.core.agent.bundles.Lfm3BundleSources
import com.example.meowmba.ui.companion.Lfm3MediaUiInputs
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.collect
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream

/** Explicit preparation only. Uses the same pinned store/source as the QA UI;
 * never activates/selects/deletes a model, reads imports or creates a receipt. */
@RunWith(AndroidJUnit4::class)
class QaSmolVlmProvisionDeviceTest {
    @Test fun installPinnedSmolVisionBundleOnly(): Unit = runBlocking {
        val context = SmolAcceptanceFixture.context()
        val spec = Lfm3BundleRegistry.SMOL_VISION
        val before = JSONObject(Lfm3Native.diagnostics())
        check(!LocalInferenceRuntime.isGenerating && before.getInt("live_handles") == 0 && !before.getBoolean("opening")) {
            "BLOCKED: another QA native operation is present; leave it untouched"
        }
        var downloaded = false
        var lastProgress = -16L * 1024 * 1024
        SmolAcceptanceFixture.emit("provision_start", JSONObject().put("bundle", spec.id)
            .put("revision", spec.revision).put("fingerprint", spec.fingerprint).put("total_bytes", spec.totalBytes))
        try {
            withTimeout(360_000) {
                LocalInferenceRuntime.withReleasedBundleFiles {
                    val store = Lfm3QaChat.store(context)
                    store.verified(spec) ?: store.install(spec,
                        Lfm3BundleSources.pinnedHttpWithPackagedNotices(context, spec)) { progress ->
                        downloaded = true
                        if (progress.completedBytes - lastProgress >= 16L * 1024 * 1024 || progress.completedBytes == progress.totalBytes) {
                            lastProgress = progress.completedBytes
                            SmolAcceptanceFixture.emit("provision_progress", JSONObject()
                                .put("completed_bytes", progress.completedBytes).put("total_bytes", progress.totalBytes))
                        }
                    }
                    checkNotNull(store.verified(spec)) { "Complete bundle verification did not acknowledge success" }
                }
            }
            val after = JSONObject(Lfm3Native.diagnostics())
            check(after.getInt("live_handles") == 0 && !after.getBoolean("opening"))
            SmolAcceptanceFixture.emit("provision_complete", JSONObject().put("bundle", spec.id)
                .put("download_pipeline_used", downloaded).put("file_count", spec.files.size)
                .put("complete_verified", true).put("activation_or_selection_changed", false)
                .put("automatic_validation_changed", false).put("other_models_deleted", false))
        } catch (failure: Throwable) {
            SmolAcceptanceFixture.emit("provision_failed", JSONObject().put("type", failure.javaClass.name)
                .put("message", failure.message?.take(350) ?: "No message"))
            throw failure
        }
    }
}

/** Synthetic API/component acceptance in the plain QA Application. No user
 * media/history, preference/permission mutation, downloads or cloud inference.
 * JUnit success covers lifecycle and contrasting color checks, not broad vision
 * quality. Shape omission is explicitly reported as partial rather than hidden.
 */
@RunWith(AndroidJUnit4::class)
class QaSmolVlmAcceptance2DeviceTest {
    @Test fun contrastingPixelsBoundedDecodeCancelUnloadAndRetry(): Unit = runBlocking {
        val context = SmolAcceptanceFixture.context()
        val spec = Lfm3BundleRegistry.SMOL_VISION
        val media = Lfm3MediaQa(context)
        val rows = JSONArray()
        val recorder = SmolMemoryRecorder(context)
        val report = JSONObject().put("bundle", spec.id).put("revision", spec.revision)
            .put("profile", Lfm3MediaProfiles.cacheKey(spec)).put("pid", Process.myPid())
            .put("scope", "QA API plus Android decode components; not normal picker/URI UI acceptance")
            .put("automatic_validation_changed", false).put("model_or_settings_selection_changed", false)
        var failure: Throwable? = null
        var cleanupFailure: Throwable? = null
        try {
            recorder.phase("initial")
            requireAdmission(context, false)
            checkNotNull(Lfm3QaChat.store(context).verified(spec)) { "BLOCKED: complete verified SmolVLM fixture is not installed" }
            val native = JSONObject(Lfm3Native.diagnostics())
            check(native.getBoolean("cpu_requirements_met")) { "BLOCKED: this CPU does not meet the pinned native profile" }
            check(!LocalInferenceRuntime.isGenerating && native.getInt("live_handles") == 0 && !native.getBoolean("opening")) {
                "BLOCKED: another QA native operation is present; leave it untouched"
            }
            report.put("native_before", native)
            recorder.start()
            withTimeout(420_000) {
                val red = boundedLargeRedPng(report)
                recorder.phase("after_large_decode")
                val blue = blueSquare()
                suspend fun caption(label: String, rgb: ByteArray, prompt: String, resident: Boolean): String {
                    requireAdmission(context, resident)
                    recorder.phase(label)
                    var answer: Lfm3MediaQa.Event.CompletedText? = null
                    val start = SystemClock.elapsedRealtime()
                    withTimeout(90_000) {
                        media.caption(spec.id, rgb, 256, 256, prompt, true).collect { event ->
                            if (event is Lfm3MediaQa.Event.CompletedText) answer = event
                        }
                    }
                    val complete = checkNotNull(answer) { "No completed synthetic caption" }
                    val row = JSONObject().put("case", label).put("answer", complete.text)
                        .put("complete", complete.metrics.complete).put("finish_reason", complete.metrics.finishReason)
                        .put("wall_ms", SystemClock.elapsedRealtime() - start)
                        .put("open_ms", complete.metrics.openMillis).put("prefill_ms", complete.metrics.prefillMillis)
                        .put("decode_ms", complete.metrics.decodeMillis)
                    Lfm3MediaQa.lastMetrics?.let { row.put("native_metrics", JSONObject(it)) }
                    rows.put(row); SmolAcceptanceFixture.emit("caption", row)
                    check(complete.metrics.complete) { "Synthetic caption stopped at a budget/filter limit" }
                    return complete.text
                }
                val redAnswer = caption("large_red_center", red, "What color is the center of the image? Answer briefly.", false)
                val redCorrect = Regex("\\bred\\b", RegexOption.IGNORE_CASE).containsMatchIn(redAnswer)
                val blueAnswer = caption("blue_square", blue, "Describe the color and shape in the center.", true)
                val blueCorrect = Regex("\\bblue\\b", RegexOption.IGNORE_CASE).containsMatchIn(blueAnswer)
                val squareCorrect = Regex("\\bsquare\\b", RegexOption.IGNORE_CASE).containsMatchIn(blueAnswer)
                report.put("red_color_correct", redCorrect).put("blue_color_correct", blueCorrect)
                    .put("blue_shape_correct", squareCorrect)
                    .put("quality_status", if (redCorrect && blueCorrect && squareCorrect) "three_requested_details_correct" else if (redCorrect && blueCorrect) "partial_shape_omitted" else "color_check_failed")
                requireAdmission(context, true)
                recorder.phase("cancel_after_partial")
                val firstPartial = CompletableDeferred<Unit>()
                var completionAfterStop = false
                var partialCount = 0
                val job = launch {
                    media.caption(spec.id, blue, 256, 256, "Describe the visible image in one short paragraph.", true).buffer(0).collect { event ->
                        when (event) {
                            is Lfm3MediaQa.Event.PartialText -> { partialCount++; firstPartial.complete(Unit); awaitCancellation() }
                            is Lfm3MediaQa.Event.CompletedText -> completionAfterStop = true
                            else -> Unit
                        }
                    }
                }
                try {
                    withTimeout(90_000) { firstPartial.await() }
                    val cancellationBefore = JSONObject(Lfm3Native.diagnostics()).getLong("cancel_requests")
                    val start = SystemClock.elapsedRealtime()
                    media.cancelOwned(); job.cancel()
                    withTimeout(15_000) { job.join(); media.unloadOwned() }
                    val cancellationAfter = JSONObject(Lfm3Native.diagnostics())
                    report.put("cancel_ack_ms", SystemClock.elapsedRealtime() - start)
                        .put("partial_count_before_stop", partialCount).put("completion_after_stop", completionAfterStop)
                        .put("native_cancel_request_advanced", cancellationAfter.getLong("cancel_requests") > cancellationBefore)
                        .put("native_after_cancel_unload", cancellationAfter)
                    Lfm3MediaQa.lastMetrics?.let { report.put("cancel_native_metrics", JSONObject(it)) }
                    check(partialCount > 0 && !completionAfterStop)
                } finally {
                    job.cancel()
                    withContext(NonCancellable) { withTimeout(15_000) { job.join() } }
                }
                recorder.phase("cycle1_after_unload")
                val afterFirst = JSONObject(Lfm3Native.diagnostics())
                check(afterFirst.getInt("live_handles") == 0 && !afterFirst.getBoolean("opening"))
                report.put("cycle1_release", afterFirst)
                val retry = caption("red_after_acknowledged_reload", red, "What color is the center? Answer briefly.", false)
                val retryCorrect = Regex("\\bred\\b", RegexOption.IGNORE_CASE).containsMatchIn(retry)
                report.put("retry_color_correct", retryCorrect)
                media.unloadOwned()
                recorder.phase("cycle2_after_unload")
                val afterSecond = JSONObject(Lfm3Native.diagnostics())
                report.put("cycle2_release", afterSecond)
                check(afterSecond.getInt("live_handles") == 0 && !afterSecond.getBoolean("opening"))
                check(afterSecond.getLong("opened") - native.getLong("opened") ==
                    afterSecond.getLong("closed") - native.getLong("closed")) { "Native open/close deltas differ after acknowledged release" }
                assertTrue("Contrasting synthetic colors did not both match real pixels", redCorrect && blueCorrect && retryCorrect)
            }
        } catch (error: Throwable) {
            failure = error
            report.put("failure_type", error.javaClass.name).put("failure_message", error.message?.take(500) ?: "No message")
            throw error
        } finally {
            withContext(NonCancellable) {
                try { media.cancelOwned(); media.unloadOwned() }
                catch (error: Throwable) { cleanupFailure = error; report.put("cleanup_failure", error.javaClass.name) }
                try { recorder.phase("final_after_cleanup"); recorder.close() }
                catch (error: Throwable) { cleanupFailure = cleanupFailure ?: error; report.put("sampler_cleanup_failure", error.javaClass.name) }
                report.put("captions", rows).put("memory", recorder.summary())
                    .put("status", if (failure == null && cleanupFailure == null) "completed_lifecycle_and_color_contracts" else "failed_or_blocked")
                    .put("broad_photo_quality_validated", false).put("leak_proven_or_ruled_out", false)
                SmolAcceptanceFixture.emit("final", report)
            }
            cleanupFailure?.let { error -> if (failure != null) failure!!.addSuppressed(error) else throw error }
        }
        assertFalse(LocalInferenceRuntime.isGenerating)
    }

    private fun requireAdmission(context: Context, resident: Boolean) {
        val spec = Lfm3BundleRegistry.SMOL_VISION
        val info = ActivityManager.MemoryInfo()
        checkNotNull(context.getSystemService(ActivityManager::class.java)).getMemoryInfo(info)
        val thermal = checkNotNull(context.getSystemService(PowerManager::class.java)).currentThermalStatus
        val required = if (resident) Lfm3MediaMemoryPolicy.ONGOING_RESERVE_BYTES else Lfm3MediaMemoryPolicy.coldFreeBytes(spec)
        SmolAcceptanceFixture.emit("admission", JSONObject().put("resident", resident).put("available_bytes", info.availMem)
            .put("required_bytes", required).put("total_bytes", info.totalMem).put("low_memory", info.lowMemory).put("thermal_status", thermal))
        check(thermal < PowerManager.THERMAL_STATUS_MODERATE) { "BLOCKED: media thermal gate; no retry or forced cooling" }
        check(Lfm3MediaMemoryPolicy.allows(spec, info.totalMem, info.availMem, info.lowMemory, resident)) {
            "BLOCKED: Smol admission ${info.availMem / 1048576} MiB available, ${required / 1048576} MiB required; no forced pressure or guard change"
        }
    }

    /** 12.6MP compressed fixture generated row-by-row, without allocating a
     * full-resolution bitmap. Exercises shared bounds and actual Android decode,
     * not the private URI picker adapter or a personal/gallery image. */
    private fun boundedLargeRedPng(report: JSONObject): ByteArray {
        val compressed = ByteArrayOutputStream()
        DeflaterOutputStream(compressed).use { z ->
            val row = ByteArray(1 + 4096 * 3) { if (it > 0 && (it - 1) % 3 == 0) 255.toByte() else 0 }
            repeat(3072) { z.write(row) }
        }
        val png = ByteArrayOutputStream()
        DataOutputStream(png).use { out ->
            out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a))
            fun chunk(name: String, bytes: ByteArray) {
                val type = name.toByteArray(Charsets.US_ASCII)
                out.writeInt(bytes.size); out.write(type); out.write(bytes)
                val crc = CRC32(); crc.update(type); crc.update(bytes); out.writeInt(crc.value.toInt())
            }
            val header = ByteArrayOutputStream()
            DataOutputStream(header).use { it.writeInt(4096); it.writeInt(3072); it.write(byteArrayOf(8, 2, 0, 0, 0)) }
            chunk("IHDR", header.toByteArray()); chunk("IDAT", compressed.toByteArray()); chunk("IEND", byteArrayOf())
        }
        val bytes = png.toByteArray(); Lfm3MediaUiInputs.requireStillImage(bytes)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        assertEquals(4096, bounds.outWidth); assertEquals(3072, bounds.outHeight)
        val sample = Lfm3MediaUiInputs.imageSample(bounds.outWidth, bounds.outHeight)
        val decoded = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
            inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888; inScaled = false
        }))
        var scaled: Bitmap? = null
        try {
            check(decoded.width <= 768 && decoded.height <= 768 && decoded.allocationByteCount <= Lfm3MediaUiInputs.MAX_DECODED_BYTES)
            report.put("large_decode", JSONObject().put("compressed_bytes", bytes.size).put("header_width", bounds.outWidth)
                .put("header_height", bounds.outHeight).put("sample", sample).put("decoded_width", decoded.width)
                .put("decoded_height", decoded.height).put("decoded_allocation_bytes", decoded.allocationByteCount)
                .put("full_resolution_bitmap_allocated", false).put("normal_uri_ui_tested", false))
            scaled = Bitmap.createScaledBitmap(decoded, 256, 192, true)
            val pixels = IntArray(256 * 192); scaled.getPixels(pixels, 0, 256, 0, 0, 256, 192)
            val rgb = ByteArray(pixels.size * 3)
            pixels.forEachIndexed { i, p -> rgb[i * 3] = (p ushr 16).toByte(); rgb[i * 3 + 1] = (p ushr 8).toByte(); rgb[i * 3 + 2] = p.toByte() }
            return Lfm3MediaUiInputs.squareRgb(rgb, 256, 192)
        } finally { if (scaled !== decoded) scaled?.recycle(); decoded.recycle() }
    }

    private fun blueSquare() = ByteArray(256 * 256 * 3) { index ->
        val pixel = index / 3; val inside = pixel % 256 in 64..191 && pixel / 256 in 64..191
        if (!inside || index % 3 == 2) 255.toByte() else 0
    }
}

private object SmolAcceptanceFixture {
    fun context(): Context = Qa229DeviceGuard.requireTarget().also {
        check(it.applicationContext.javaClass == Application::class.java) { "BLOCKED: use the explicit AuditAcceptanceRunner plain Application" }
    }
    fun emit(event: String, data: JSONObject) {
        data.put("event", event).put("elapsed_ms", SystemClock.elapsedRealtime())
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("QA_SMOL2_JSON", data.toString()) })
    }
}

/** Own PID only. PSS can be cached/slow and sampling can miss bursts; no OS cap
 * or leak inference. Phase boundaries expose release trends over two cycles. */
private class SmolMemoryRecorder(private val context: Context) : AutoCloseable {
    private val lock = Any()
    private val running = AtomicBoolean(false)
    private var thread: Thread? = null
    private val phases = JSONArray()
    private var count = 0
    private var peakRss = 0L
    private var peakHwm = 0L
    private var peakPss = 0L
    private var minimumAvailable = Long.MAX_VALUE
    private var pssAt = -2000L
    private var pss = 0L
    private var samplerFailure: String? = null
    fun start() {
        check(running.compareAndSet(false, true))
        thread = Thread({
            try { while (running.get()) { synchronized(lock) { read() }; Thread.sleep(250) } }
            catch (_: InterruptedException) { }
            catch (error: Throwable) { samplerFailure = error.javaClass.name }
        }, "qa-smol-own-memory").apply { isDaemon = true; start() }
    }
    fun phase(name: String) = synchronized(lock) {
        val row = read().put("phase", name); phases.put(row); SmolAcceptanceFixture.emit("memory_phase", row)
    }
    private fun read(): JSONObject {
        check(count < 3000) { "Bounded memory sampler reached its limit" }; count++
        val now = SystemClock.elapsedRealtime()
        val fields = File("/proc/self/status").useLines { lines -> lines.filter { it.startsWith("VmRSS:") || it.startsWith("VmHWM:") }
            .associate { val parts = it.trim().split(Regex("\\s+")); parts[0] to parts[1].toLong() * 1024 } }
        if (now - pssAt >= 2000) { pss = Debug.getPss() * 1024; pssAt = now }
        val info = ActivityManager.MemoryInfo(); checkNotNull(context.getSystemService(ActivityManager::class.java)).getMemoryInfo(info)
        val rss = checkNotNull(fields["VmRSS:"]); val hwm = checkNotNull(fields["VmHWM:"])
        peakRss = maxOf(peakRss, rss); peakHwm = maxOf(peakHwm, hwm); peakPss = maxOf(peakPss, pss)
        minimumAvailable = minOf(minimumAvailable, info.availMem)
        return JSONObject().put("rss_bytes", rss).put("hwm_bytes", hwm).put("pss_bytes", pss).put("pss_age_ms", now - pssAt)
            .put("native_heap_bytes", Debug.getNativeHeapAllocatedSize())
            .put("managed_heap_used_bytes", Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory())
            .put("available_bytes", info.availMem).put("threshold_bytes", info.threshold).put("low_memory", info.lowMemory)
            .put("thermal_status", checkNotNull(context.getSystemService(PowerManager::class.java)).currentThermalStatus)
    }
    fun summary(): JSONObject = synchronized(lock) { JSONObject().put("sample_count", count).put("target_interval_ms", 250)
        .put("pss_target_interval_ms", 2000).put("peak_rss_bytes", peakRss).put("process_hwm_bytes", peakHwm)
        .put("peak_sampled_pss_bytes", peakPss).put("minimum_available_bytes", if (minimumAvailable == Long.MAX_VALUE) JSONObject.NULL else minimumAvailable)
        .put("phase_boundaries", phases).put("sampler_failure", samplerFailure ?: JSONObject.NULL)
        .put("measurement_limit", "Own process including runner; PSS may cache, peaks may be missed, allocator high-water is not a leak proof") }
    override fun close() { running.set(false); thread?.interrupt(); thread?.join(5000); check(thread?.isAlive != true) { "Memory sampler did not stop" } }
}
