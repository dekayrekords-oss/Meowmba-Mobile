package com.example.meowmba

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.meowmba.core.agent.BasicChatProvider
import com.example.meowmba.core.agent.LocalInferenceRuntime
import com.example.meowmba.core.agent.ModelResponse
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** One real cold load and two answers through the normal app, for a host that holds system
 * memory at a chosen level. Reports numbers only; it changes no settings or user data. */
@RunWith(AndroidJUnit4::class)
class QaLowMemoryColdTurnDeviceTest {
    private class Sampler(context: Context) : Thread("qa-lowmem-sampler") {
        private val manager = context.getSystemService(ActivityManager::class.java)
        private val running = AtomicBoolean(true)
        @Volatile var minAvailableMib = Long.MAX_VALUE
        @Volatile var maxRssMib = 0L
        @Volatile var lowMemorySeen = false

        fun availableMib(): Long {
            val info = ActivityManager.MemoryInfo().also { manager.getMemoryInfo(it) }
            lowMemorySeen = lowMemorySeen || info.lowMemory
            return info.availMem / MIB
        }

        override fun run() {
            while (running.get()) {
                minAvailableMib = minOf(minAvailableMib, availableMib())
                maxRssMib = maxOf(maxRssMib, status("VmRSS") / 1024)
                sleep(100)
            }
        }

        fun finish() { running.set(false); join(1_000) }
    }

    private suspend fun turn(provider: BasicChatProvider, prompt: String): JSONObject {
        val row = JSONObject()
        val started = SystemClock.elapsedRealtime()
        var firstText = -1L
        val text = StringBuilder()
        try {
            withTimeout(240_000) {
                provider.generateStreaming(prompt).collect { response ->
                    when (response) {
                        is ModelResponse.Partial -> {
                            if (firstText < 0 && response.text.isNotBlank()) firstText = SystemClock.elapsedRealtime() - started
                            text.append(response.text)
                        }
                        is ModelResponse.Complete -> { row.put("complete", true); text.clear(); text.append(response.text) }
                        is ModelResponse.Error -> row.put("error", response.message)
                        else -> Unit
                    }
                }
            }
        } catch (failure: Throwable) {
            row.put("error", "${failure.javaClass.simpleName}: ${failure.message}".take(300))
        }
        return row.put("first_text_ms", firstText).put("total_ms", SystemClock.elapsedRealtime() - started)
            .put("answer", text.toString().take(400)).put("answer_chars", text.length)
    }

    @Test fun coldTurn(): Unit = runBlocking {
        val context = Qa229DeviceGuard.requireTarget()
        val sampler = Sampler(context)
        val report = JSONObject().put("cold_guard_mib", com.example.meowmba.core.agent.BasicChatPolicy.COLD_FREE_BYTES / MIB)
        report.put("before_launch_available_mib", sampler.availableMib())
        val scenario = runCatching {
            ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)
                .setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER))
        }
        report.put("ui_launched", scenario.isSuccess)
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        Thread.sleep(SETTLE_MS)
        check(!LocalInferenceRuntime.isLoaded && !LocalInferenceRuntime.isGenerating) { "A model was already in use" }
        report.put("admission_available_mib", sampler.availableMib())
            .put("before_rss_mib", status("VmRSS") / 1024).put("before_swap_mib", status("VmSwap") / 1024)
        sampler.isDaemon = true
        sampler.start()
        val provider = BasicChatProvider(context)
        val first = turn(provider, FIRST_PROMPT)
        report.put("first", first).put("after_first_available_mib", sampler.availableMib())
        val second = turn(provider, SECOND_PROMPT)
        report.put("second", second)
        sampler.finish()
        report.put("min_available_mib", sampler.minAvailableMib).put("max_rss_mib", sampler.maxRssMib)
            .put("hwm_mib", status("VmHWM") / 1024).put("low_memory_seen", sampler.lowMemorySeen)
            .put("thermal", context.getSystemService(PowerManager::class.java).currentThermalStatus)
        scenario.getOrNull()?.close()
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("meow_lowmem", report.toString()) })
        assertTrue(report.toString(), first.has("complete") && second.has("complete"))
    }

    private companion object {
        const val MIB = 1024L * 1024
        const val SETTLE_MS = 4_000L
        const val FIRST_PROMPT = "My tomato plant has yellow lower leaves and the soil stays wet for days after I water it. " +
            "I water it every morning. What is probably wrong and what should I do this week? Give three short steps."
        const val SECOND_PROMPT = "Thanks. What is 17 plus 25, and how often should I water that plant instead?"

        fun status(field: String): Long = File("/proc/self/status").readLines().firstOrNull { it.startsWith("$field:") }
            ?.filter { it.isDigit() }?.toLongOrNull() ?: 0L
    }
}
