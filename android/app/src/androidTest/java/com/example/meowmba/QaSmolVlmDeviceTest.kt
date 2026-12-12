package com.example.meowmba

import android.app.ActivityManager
import android.os.PowerManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.meowmba.core.agent.*
import com.example.meowmba.core.agent.bundles.Lfm3BundleRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Coordinated QA-only acceptance. Never reads media/history, changes a
 * permission, downloads a model or marks the candidate automatically validated.
 * Missing fixtures/admission are explicit failures, not JUnit assumption passes. */
@RunWith(AndroidJUnit4::class)
class QaSmolVlmDeviceTest {
    @Test fun syntheticPixelsCancelRetryAndAcknowledgedUnload() = runBlocking {
        val context = Qa229DeviceGuard.requireTarget()
        val spec = Lfm3BundleRegistry.SMOL_VISION
        checkNotNull(Lfm3QaChat.store(context).verified(spec)) { "BLOCKED: complete verified SmolVLM fixture is not installed" }
        val power = checkNotNull(context.getSystemService(PowerManager::class.java))
        check(power.currentThermalStatus < PowerManager.THERMAL_STATUS_MODERATE) { "BLOCKED: phone must cool before media acceptance" }
        val info = ActivityManager.MemoryInfo()
        checkNotNull(context.getSystemService(ActivityManager::class.java)).getMemoryInfo(info)
        check(Lfm3MediaMemoryPolicy.allows(spec, info.totalMem, info.availMem, info.lowMemory, false)) {
            "BLOCKED: SmolVLM cold admission ${info.availMem / 1048576} MiB available"
        }
        val rgb = ByteArray(256 * 256 * 3) { if (it % 3 == 0) 255.toByte() else 0 }
        val media = Lfm3MediaQa(context)
        var firstAnswer: String? = null
        var retryAnswer: String? = null
        var partials = 0
        var cancelledCompletion = false
        try {
            withTimeout(120_000) {
                media.caption(spec.id, rgb, 256, 256, "What is the main color? Answer briefly.", true).collect { event ->
                    if (event is Lfm3MediaQa.Event.CompletedText) {
                        assertTrue("Caption hit a budget/filter limit", event.metrics.complete)
                        firstAnswer = event.text
                    }
                }
            }
            assertTrue("Synthetic color response was not red", firstAnswer?.lowercase()?.contains("red") == true)
            val started = CompletableDeferred<Unit>()
            val cancellation = launch {
                media.caption(spec.id, rgb, 256, 256, "Describe the image in a paragraph.", true).collect { event ->
                    when (event) {
                        is Lfm3MediaQa.Event.PartialText -> { partials++; started.complete(Unit); awaitCancellation() }
                        is Lfm3MediaQa.Event.CompletedText -> cancelledCompletion = true
                        else -> Unit
                    }
                }
            }
            withTimeout(120_000) { started.await() }
            media.cancelOwned(); cancellation.cancel()
            withTimeout(15_000) { cancellation.join(); media.unloadOwned() }
            assertTrue(partials > 0); assertFalse(cancelledCompletion)
            // A fresh call rechecks RAM/temperature and reopens only after
            // acknowledged release; no old partial enters this retry.
            withTimeout(120_000) {
                media.caption(spec.id, rgb, 256, 256, "Name the main color briefly.", true).collect { event ->
                    if (event is Lfm3MediaQa.Event.CompletedText) {
                        assertTrue(event.metrics.complete); retryAnswer = event.text
                    }
                }
            }
            assertTrue(retryAnswer?.lowercase()?.contains("red") == true)
        } finally {
            withContext(NonCancellable) { media.cancelOwned(); media.unloadOwned() }
        }
        assertFalse(LocalInferenceRuntime.isGenerating)
    }
}
