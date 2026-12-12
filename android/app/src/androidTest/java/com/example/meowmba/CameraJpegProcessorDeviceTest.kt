package com.example.meowmba

import android.app.ActivityManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.os.Debug
import android.os.PowerManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.meowmba.core.vision.CameraJpegPolicy
import com.example.meowmba.core.vision.CameraJpegProcessor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Component acceptance with host-generated JPEG fixtures. This never opens a
 * camera/picker, reads personal images, changes a permission, loads a model or
 * alters the current conversation. CameraX callback behavior is not covered. */
@RunWith(AndroidJUnit4::class)
class CameraJpegProcessorDeviceTest {
    @Test fun quadrantPixelsAtEveryCameraRotation(): Unit = runBlocking {
        requireSafePhone()
        val input = fixture("quadrants-320x240.jpg")
        val expectations = mapOf(
            0 to listOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW),
            90 to listOf(Color.BLUE, Color.RED, Color.YELLOW, Color.GREEN),
            180 to listOf(Color.YELLOW, Color.BLUE, Color.GREEN, Color.RED),
            270 to listOf(Color.GREEN, Color.YELLOW, Color.RED, Color.BLUE),
        )
        for ((rotation, colors) in expectations) {
            val output = CameraJpegProcessor.process(input, rotation, 128)
            val decoded = decodeOutput(output)
            try {
                val expected = if (rotation == 90 || rotation == 270) 96 to 128 else 128 to 96
                assertEquals(expected.first, decoded.width)
                assertEquals(expected.second, decoded.height)
                assertQuadrants(decoded, colors)
                emit("rotation_pass", JSONObject().put("rotation", rotation)
                    .put("width", decoded.width).put("height", decoded.height))
            } finally { decoded.recycle() }
        }
    }

    @Test fun twelveAndFortyEightMegapixelJpegsDecodeWithinBoundedProfile(): Unit = runBlocking {
        requireSafePhone()
        // These compressed assets were created on the host. The phone never
        // allocates a full4032x3024 or8000x6000 source Bitmap to make the fixture.
        for ((file, width, height) in listOf(
            Triple("quadrants-4032x3024.jpg", 4032, 3024),
            Triple("quadrants-8000x6000.jpg", 8000, 6000),
        )) {
            requireSafePhone()
            val input = fixture(file)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(input, 0, input.size, bounds)
            assertEquals(width, bounds.outWidth); assertEquals(height, bounds.outHeight)
            val plan = CameraJpegPolicy.plan(width, height, 896, 90)
            val samples = OwnMemorySamples()
            val output = try { CameraJpegProcessor.process(input, 90, 896) }
                finally { samples.close() }
            val decoded = decodeOutput(output)
            try {
                assertEquals(672, decoded.width); assertEquals(896, decoded.height)
                assertQuadrants(decoded, listOf(Color.BLUE, Color.RED, Color.YELLOW, Color.GREEN))
                emit("large_jpeg_pass", samples.report().put("source_width", width).put("source_height", height)
                    .put("source_compressed_bytes", input.size).put("decode_sample", plan.sample)
                    .put("decoded_side_limit", plan.decodeSideLimit)
                    .put("output_width", decoded.width).put("output_height", decoded.height)
                    .put("output_compressed_bytes", output.size)
                    .put("actual_full_source_bitmap_created_on_phone", false))
            } finally { decoded.recycle() }
        }
    }

    @Test fun malformedJpegAndInvalidDimensionsFailWithoutReturningInput(): Unit = runBlocking {
        requireSafePhone()
        for (bytes in listOf(byteArrayOf(), byteArrayOf(1, 2, 3), byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte()))) {
            expectInvalid { CameraJpegProcessor.process(bytes, 0, 896) }
        }
        val input = fixture("quadrants-320x240.jpg")
        expectInvalid { CameraJpegProcessor.process(input, 0, 0) }
        expectInvalid { CameraJpegProcessor.process(input, 0, 2049) }
        expectInvalid { CameraJpegProcessor.process(input, 45, 896) }
        emit("invalid_inputs_pass", JSONObject().put("silent_full_size_fallback", false))
    }

    @Test fun preCancelledTransformReturnsNoJpegAndIndependentRetryWorks(): Unit = runBlocking {
        requireSafePhone()
        val input = fixture("quadrants-320x240.jpg")
        var output: ByteArray? = null
        var cancellationCaught = false
        val request = launch(start = CoroutineStart.UNDISPATCHED) {
            currentCoroutineContext().cancel(CancellationException("Synthetic pre-cancel"))
            try { output = CameraJpegProcessor.process(input, 90, 128) }
            catch (_: CancellationException) { cancellationCaught = true }
        }
        request.join()
        assertTrue(cancellationCaught); assertNull(output)
        val retry = decodeOutput(CameraJpegProcessor.process(input, 0, 128))
        try { assertQuadrants(retry, listOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW)) }
        finally { retry.recycle() }
        emit("pre_cancel_and_retry_pass", JSONObject()
            .put("scope", "Pre-cancelled request and independent retry; not in-flight bitmap cleanup or CameraX callback proof"))
    }

    private fun requireSafePhone() {
        val context = Qa229DeviceGuard.requireTarget()
        val info = ActivityManager.MemoryInfo()
        checkNotNull(context.getSystemService(ActivityManager::class.java)).getMemoryInfo(info)
        check(!info.lowMemory && info.availMem > info.threshold && info.availMem >= 1028L * MIB) {
            "BLOCKED: camera component test requires900MiB reserve plus128MiB headroom"
        }
        check(checkNotNull(context.getSystemService(PowerManager::class.java)).currentThermalStatus < PowerManager.THERMAL_STATUS_MODERATE) {
            "BLOCKED: phone must cool before synthetic JPEG acceptance"
        }
    }

    private fun fixture(name: String): ByteArray =
        InstrumentationRegistry.getInstrumentation().context.assets.open("camera-jpeg-synthetic/$name").use { it.readBytes() }
            .also { require(it.size in 1..CameraJpegPolicy.MAX_COMPRESSED_BYTES) }

    private fun decodeOutput(bytes: ByteArray): Bitmap {
        assertTrue(bytes.size >= 2 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte())
        return checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
    }

    private fun assertQuadrants(bitmap: Bitmap, expected: List<Int>) {
        val actual = listOf(
            bitmap.getPixel(bitmap.width / 4, bitmap.height / 4),
            bitmap.getPixel(bitmap.width * 3 / 4, bitmap.height / 4),
            bitmap.getPixel(bitmap.width / 4, bitmap.height * 3 / 4),
            bitmap.getPixel(bitmap.width * 3 / 4, bitmap.height * 3 / 4),
        )
        actual.zip(expected).forEachIndexed { index, (got, want) ->
            assertTrue("Quadrant$index color differs: ${Integer.toHexString(got)} vs${Integer.toHexString(want)}",
                kotlin.math.abs(Color.red(got) - Color.red(want)) <= 48 &&
                    kotlin.math.abs(Color.green(got) - Color.green(want)) <= 48 &&
                    kotlin.math.abs(Color.blue(got) - Color.blue(want)) <= 48)
        }
    }

    private suspend fun expectInvalid(action: suspend () -> Unit) {
        try { action(); fail("Expected invalid synthetic JPEG request") }
        catch (_: IllegalArgumentException) { }
        catch (_: IllegalStateException) { }
    }

    private fun emit(event: String, report: JSONObject) {
        report.put("event", event).put("personal_media_read", false).put("permissions_changed", false)
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("QA_CAMERA_EVENT", report.toString()) })
    }

    /** Own-process counters only. No other app processes, heap objects or image
     * contents are read. Sampling is diagnostic, never an allocation ceiling. */
    private class OwnMemorySamples : AutoCloseable {
        private val running = AtomicBoolean(true)
        private val rss = AtomicLong(Long.MIN_VALUE)
        private val allocated = AtomicLong(Long.MIN_VALUE)
        private val count = AtomicLong()
        private val knownRss = AtomicLong()
        private val unknownRss = AtomicLong()
        private val knownNative = AtomicLong()
        private val unknownNative = AtomicLong()
        private val procReadFailures = AtomicLong()
        private val samplerFailures = AtomicLong()
        private val lastFailure = AtomicReference<String?>(null)
        private var postCodec: JSONObject? = null
        private val baseline = sample("before_codec")
        private val worker = Thread({
            try {
                while (running.get() && count.get() < 1500) {
                    sample("codec_sample")
                    try { Thread.sleep(50) } catch (_: InterruptedException) { break }
                }
            } catch (failure: Exception) {
                samplerFailures.incrementAndGet()
                lastFailure.set(failure.javaClass.simpleName)
            }
        }, "qa-camera-owned-memory").apply { isDaemon = true; start() }

        private fun sample(phase: String): JSONObject {
            val status = try {
                File("/proc/self/status").useLines { lines ->
                    lines.filter { line -> line.startsWith("VmRSS:") || line.startsWith("VmHWM:") || line.startsWith("VmSwap:") }
                        .associate { line -> line.substringBefore(':') to line.substringAfter(':').trim()
                            .substringBefore(' ').toLongOrNull()?.times(1024) }
                }
            } catch (failure: Exception) {
                procReadFailures.incrementAndGet(); lastFailure.set(failure.javaClass.simpleName)
                emptyMap()
            }
            val currentRss = status["VmRSS"]
            if (currentRss != null) { rss.accumulateAndGet(currentRss, ::maxOf); knownRss.incrementAndGet() }
            else unknownRss.incrementAndGet()
            val native = try { Debug.getNativeHeapAllocatedSize() }
                catch (failure: Exception) { lastFailure.set(failure.javaClass.simpleName); null }
            if (native != null) { allocated.accumulateAndGet(native, ::maxOf); knownNative.incrementAndGet() }
            else unknownNative.incrementAndGet()
            count.incrementAndGet()
            return JSONObject().put("phase", phase)
                .put("whole_process_rss_bytes", currentRss ?: JSONObject.NULL)
                .put("process_lifetime_kernel_hwm_bytes", status["VmHWM"] ?: JSONObject.NULL)
                .put("own_process_vm_swap_bytes", status["VmSwap"] ?: JSONObject.NULL)
                .put("native_allocated_bytes", native ?: JSONObject.NULL)
        }

        override fun close() {
            running.set(false); worker.interrupt(); worker.join(2000)
            check(!worker.isAlive) { "Camera diagnostic sampler did not stop" }
            postCodec = sample("after_codec")
        }

        fun report() = JSONObject().put("memory_sample_count", count.get()).put("target_interval_ms", 50)
            .put("sampled_whole_process_rss_peak_bytes", if (knownRss.get() > 0) rss.get() else JSONObject.NULL)
            .put("sampled_native_allocated_peak_bytes", if (knownNative.get() > 0) allocated.get() else JSONObject.NULL)
            .put("rss_known_sample_count", knownRss.get()).put("rss_unknown_sample_count", unknownRss.get())
            .put("native_known_sample_count", knownNative.get()).put("native_unknown_sample_count", unknownNative.get())
            .put("proc_read_failure_count", procReadFailures.get()).put("sampler_failure_count", samplerFailures.get())
            .put("last_measurement_failure_class", lastFailure.get() ?: JSONObject.NULL)
            .put("before_codec", baseline).put("after_codec", postCodec ?: JSONObject.NULL)
            .put("memory_measurements_available", knownRss.get() > 0 && knownNative.get() > 0)
            .put("measurement_status", when {
                knownRss.get() == 0L || knownNative.get() == 0L -> "unavailable"
                unknownRss.get() > 0 || unknownNative.get() > 0 || samplerFailures.get() > 0 -> "partial"
                else -> "known_sampled_counters"
            })
            .put("kernel_hwm_note", "Raw process lifetime HWM at boundaries; not a fresh per-image peak or subtracted delta")
            .put("memory_scope", "Whole QA process component test; sampled counters, no model allocation/combined model acceptance")
    }

    companion object { private const val MIB = 1024L * 1024 }
}
