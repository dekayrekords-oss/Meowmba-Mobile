package com.example.meowmba

import android.Manifest
import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.meowmba.core.agent.BasicChatPolicy
import com.example.meowmba.core.agent.LocalInferenceRuntime
import com.example.meowmba.core.config.PublicBuildPolicy
import com.example.meowmba.core.security.SecureStorageManager
import com.example.meowmba.core.setup.SetupWiring
import com.example.meowmba.core.thermal.ThermalGovernor
import com.example.meowmba.ui.companion.CompanionViewModel
import com.example.meowmba.ui.companion.InteractionState
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Run the fresh-default method before other QA UI tests. Never clears app data. */
@RunWith(AndroidJUnit4::class)
class QaFirstLaunchDeviceTest {
    @Test fun freshDefaultChatShowsAdmissionRefusalOrRealAnswer(): Unit = runBlocking {
        val context = Qa229DeviceGuard.requireTarget()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val storage = SecureStorageManager(context)
        // Public getters deliberately map a missing selected_model to Basic
        // and hide unconsented keys. Check logical key presence without ever
        // printing decrypted values, then verify the resolved public default.
        val storedKeys = storage.portableValues().keys
        assertFalse("QA selected_model is already stored; fresh-state test must run first", "pref_selected_model" in storedKeys)
        assertTrue("QA contains a configured endpoint or API key", storedKeys.none {
            it.startsWith("api_key_") || it.startsWith("endpoint_")
        })
        assertEquals(BasicChatPolicy.LABEL, storage.getPreference("selected_model"))
        PublicBuildPolicy.chatLabels.keys.forEach { provider ->
            assertFalse("QA optional chat consent is already configured", storage.hasChatConsent(provider))
            assertTrue("QA cloud credentials are configured", storage.getApiKey(provider).isNullOrBlank())
        }
        assertFalse("Another QA generation is active", LocalInferenceRuntime.isGenerating)
        LocalInferenceRuntime.releaseIdle()
        assertFalse("The fresh-default probe requires a cold QA runtime", LocalInferenceRuntime.isLoaded)
        val report = JSONObject().put("package", context.packageName)
            .put("scope", "Synthetic ViewModel turn; admission samples are snapshots, not overridden guards")
            .put("raw_selected_model_absent", true).put("api_key_and_endpoint_keys_absent", true)
            .put("before_view_model", admission(context)).put("status", "started")
        val store = ViewModelStore()
        lateinit var vm: CompanionViewModel
        val started = SystemClock.elapsedRealtime()
        try {
            instrumentation.runOnMainSync {
                vm = ViewModelProvider(store, object : ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST")
                    override fun <T : ViewModel> create(modelClass: Class<T>): T =
                        CompanionViewModel(secureStorage = storage) as T
                })[CompanionViewModel::class.java]
                assertTrue(vm.uiState.value.loadedModels.basicChatSelected)
                assertTrue(vm.uiState.value.loadedModels.basicChatPackaged)
                report.put("before_submit", admission(context))
                vm.onUserTextSubmitted("What is the capital of France? Reply in one short sentence.")
            }
            val terminal = withTimeout(120_000) {
                vm.uiState.first { state ->
                    state.errorMessage != null ||
                        (state.interactionState != InteractionState.THINKING && !state.liveAssistantReply.isNullOrBlank())
                }
            }
            assertTrue("Default chat switched provider", terminal.loadedModels.basicChatSelected)
            assertTrue("Bundled Basic assets are unavailable", terminal.loadedModels.basicChatPackaged)
            val error = terminal.errorMessage
            if (error != null) {
                assertEquals(InteractionState.OFFLINE, terminal.interactionState)
                assertTrue("Unexpected default-chat error: $error", error.contains("AI chat is paused because"))
                assertTrue("Refusal claimed a generated AI answer: $error", error.contains("No AI answer was generated"))
                assertTrue("Refusal lacks a concrete admission reason: $error",
                    error.contains("available memory") || error.contains("cool down"))
                assertEquals("UI must retain its explicit error flag", error, terminal.liveAssistantReply)
                // A refusal after a leased admission recheck may queue release.
                // Await that safe cleanup; never close a running native handle.
                withTimeout(10_000) {
                    while (LocalInferenceRuntime.isLoaded || LocalInferenceRuntime.isGenerating) {
                        LocalInferenceRuntime.releaseIdle()
                        delay(25)
                    }
                }
                report.put("status", "admission_refusal_displayed")
                    .put("terminal_kind", "view_model_error").put("error", error)
                    .put("native_engine_resident_after_refusal_cleanup", LocalInferenceRuntime.isLoaded)
                    .put("generative_chat_usable", false)
            } else {
                val answer = terminal.liveAssistantReply.orEmpty()
                assertTrue("The default native turn did not answer the synthetic probe: $answer",
                    answer.contains("Paris", ignoreCase = true))
                report.put("status", "actual_native_answer_displayed")
                    .put("terminal_kind", "view_model_answer").put("answer", answer)
                    .put("generative_chat_usable_at_this_sample", true)
            }
            PublicBuildPolicy.chatLabels.keys.forEach { assertFalse(storage.hasChatConsent(it)) }
            assertTrue(storage.portableValues().keys.none { it.startsWith("api_key_") || it.startsWith("endpoint_") })
            report.put("after_terminal", admission(context)).put("elapsed_ms", SystemClock.elapsedRealtime() - started)
        } catch (error: Throwable) {
            report.put("status", "failed").put("failure_type", error.javaClass.name).put("failure_message", error.message)
            throw error
        } finally {
            instrumentation.runOnMainSync { store.clear() }
            withContext(NonCancellable) { LocalInferenceRuntime.releaseIdle() }
            report.put("native_engine_resident_after_cleanup", LocalInferenceRuntime.isLoaded)
            println("QA_FIRST_DEFAULT_CHAT=" + report.toString())
        }
        Unit
    }

    @Test fun mainActivityRendersFirstFrameWithoutPermissionGrants() {
        val context = Qa229DeviceGuard.requireTarget()
        val power = checkNotNull(context.getSystemService(PowerManager::class.java))
        val keyguard = checkNotNull(context.getSystemService(KeyguardManager::class.java))
        assumeTrue("Owner must unlock the phone for QA Activity rendering", power.isInteractive && !keyguard.isKeyguardLocked)
        assertFalse("Onboarding already completed; this is not a first-launch UI check", SetupWiring.isOnboardingDone(context))
        val before = permissions(context)
        val firstFrame = CountDownLatch(1)
        var root: View? = null
        val listener = ViewTreeObserver.OnDrawListener { firstFrame.countDown() }
        val started = SystemClock.elapsedRealtime()
        val intent = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN)
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            try {
                scenario.onActivity { activity ->
                    assertEquals(Qa229DeviceGuard.PACKAGE, activity.packageName)
                    val content = checkNotNull(activity.findViewById<ViewGroup>(android.R.id.content)) {
                        "MainActivity has no content root"
                    }
                    assertTrue("MainActivity has no attached content", content.childCount > 0)
                    root = content
                    content.viewTreeObserver.addOnDrawListener(listener)
                    content.invalidate()
                }
                assertTrue("QA Activity did not draw a content frame", firstFrame.await(15, TimeUnit.SECONDS))
                assertEquals(Lifecycle.State.RESUMED, scenario.state)
                scenario.onActivity {
                    assertTrue("QA content is not shown", root?.isShown == true)
                    assertTrue("QA content has no measured bounds", (root?.width ?: 0) > 0 && (root?.height ?: 0) > 0)
                }
                assertEquals("Launching QA changed sensitive permission grants", before, permissions(context))
                println("QA_FIRST_ACTIVITY=" + JSONObject().put("package", context.packageName)
                    .put("status", "resumed_visible_content_frame_drawn")
                    .put("elapsed_ms", SystemClock.elapsedRealtime() - started)
                    .put("permission_grants_changed", false)
                    .put("scope", "First Activity content only; onboarding not completed and no permission dialog interaction"))
            } finally {
                scenario.onActivity { root?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnDrawListener(listener) }
            }
        }
    }

    private fun admission(context: Context): JSONObject {
        val info = ActivityManager.MemoryInfo()
        checkNotNull(context.getSystemService(ActivityManager::class.java)).getMemoryInfo(info)
        val thermal = ThermalGovernor.currentStatus()
        return JSONObject().put("available_bytes", info.availMem).put("total_bytes", info.totalMem)
            .put("android_low_memory", info.lowMemory).put("thermal_status", thermal)
            .put("cold_memory_allowed", BasicChatPolicy.allowMemory(info.totalMem, info.availMem, info.lowMemory, false))
            .put("cold_guard_bytes", BasicChatPolicy.COLD_FREE_BYTES)
            .put("thermal_allowed", thermal < PowerManager.THERMAL_STATUS_MODERATE)
    }

    private fun permissions(context: Context): Map<String, Int> = listOf(
        Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA, Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.READ_CONTACTS, Manifest.permission.READ_CALENDAR, Manifest.permission.POST_NOTIFICATIONS,
    ).associateWith(context::checkSelfPermission)
}
