package com.example.meowmba.core.audio

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnitRunner
import com.example.meowmba.BuildConfig
import com.example.meowmba.Qa229DeviceGuard
import org.json.JSONObject
import org.junit.AssumptionViolatedException
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** One synthetic utterance after memory comparisons; no recording or preference changes. */
@RunWith(AndroidJUnit4::class)
class QaPlatformSpeechDemandDeviceTest {
    @Test fun lazyPlatformSpeechHasRealCallbacks() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = Qa229DeviceGuard.requireTarget()
        check(instrumentation.javaClass == AndroidJUnitRunner::class.java)
        val profile = BuildConfig.QA_REVIEWER_PROFILE
        check(profile == "baseline" || profile == "fit")
        check(BuildConfig.LOCAL_LFM_CHAT && BuildConfig.QA_LFM3_CHAT)
        check(BuildConfig.VERSION_CODE == 245 &&
            BuildConfig.VERSION_NAME == "2.0.30-qa245-budget-" + profile + "1")
        val folder = File(checkNotNull(context.getExternalFilesDir(null)),
            "qa-platform-speech-" + UUID.randomUUID())
        check(folder.mkdir())
        val output = File(folder, "report.json")
        val report = JSONObject().put("status", "started").put("package", context.packageName)
            .put("pid", Process.myPid()).put("uid", Process.myUid())
            .put("version_name", BuildConfig.VERSION_NAME).put("version_code", BuildConfig.VERSION_CODE)
            .put("reviewer_profile", profile).put("synthetic_fixture", "offline_speech_check_v1")
            .put("owner_data_read", false).put("recording_requested", false)
            .put("downloads_or_network_called_by_fixture", false)
            .put("preferences_permissions_or_settings_changed", false)
            .put("acoustic_playback_quality_measured", false)
        output.writeText(report.toString(2))
        instrumentation.sendStatus(2, Bundle().apply {
            putString("QA_PLATFORM_SPEECH_REPORT_PATH", output.absolutePath)
        })
        val created = AtomicInteger()
        val initStatus = AtomicInteger(Int.MIN_VALUE)
        val offlineEnglishVoices = AtomicInteger(-1)
        val started = AtomicInteger()
        val firstOutput = AtomicInteger()
        val finished = AtomicInteger()
        val platform = AtomicReference<TextToSpeech?>(null)
        val done = CountDownLatch(1)
        val main = Handler(Looper.getMainLooper())
        val began = SystemClock.elapsedRealtime()
        val manager = TextToSpeechManager(context.applicationContext, { application, initialized ->
            check(Looper.myLooper() == Looper.getMainLooper())
            created.incrementAndGet()
            TextToSpeech(application, TextToSpeech.OnInitListener { status ->
                main.post {
                    initStatus.set(status)
                    if (status == TextToSpeech.SUCCESS) offlineEnglishVoices.set(runCatching {
                        platform.get()?.voices?.count {
                            !it.isNetworkConnectionRequired && it.locale.language == "en"
                        } ?: -1
                    }.getOrDefault(-1))
                    initialized(status)
                }
            }).also { platform.set(it) }
        }, { false })
        var failure: Throwable? = null
        try {
            check(created.get() == 0 && !manager.isSpeaking())
            report.put("construction_deferred_before_actual_speech", true)
            manager.onSpeechStarted = { started.incrementAndGet() }
            manager.onSpeechFinished = { finished.incrementAndGet(); done.countDown() }
            manager.speak("Offline speech check.") { firstOutput.incrementAndGet() }
            val completed = done.await(30, TimeUnit.SECONDS)
            val voice = runCatching { platform.get()?.voice }.getOrNull()
            val offlineSelected = voice != null && !voice.isNetworkConnectionRequired &&
                voice.locale.language == "en"
            report.put("elapsed_ms", SystemClock.elapsedRealtime() - began)
                .put("platform_constructions", created.get()).put("initialization_status", initStatus.get())
                .put("offline_english_voice_count", offlineEnglishVoices.get())
                .put("offline_english_voice_selected", offlineSelected)
                .put("actual_start_callbacks", started.get()).put("first_output_callbacks", firstOutput.get())
                .put("finished_callbacks", finished.get())
            when {
                !completed -> {
                    report.put("status", "uncertain_timeout_no_completion")
                    throw AssertionError("Own platform speech did not finish within 30 seconds")
                }
                initStatus.get() != TextToSpeech.SUCCESS -> {
                    report.put("status", "blocked_platform_initialization_unavailable")
                    throw AssumptionViolatedException("Platform speech initialization unavailable")
                }
                offlineEnglishVoices.get() == 0 -> {
                    report.put("status", "blocked_no_offline_english_voice")
                    throw AssumptionViolatedException("No existing offline English voice; no download requested")
                }
                created.get() != 1 || started.get() != 1 || firstOutput.get() != 1 ||
                    finished.get() != 1 || !offlineSelected -> {
                    report.put("status", "uncertain_real_start_or_offline_voice_not_verified")
                    throw AssertionError("Real speech callbacks/offline selection not verified")
                }
                else -> report.put("status", "passed_real_callbacks_not_acoustic_quality")
            }
        } catch (error: Throwable) {
            failure = error
            if (report.optString("status") == "started") report.put("status", "failed_or_uncertain")
            report.put("failure_type", error.javaClass.name)
        } finally {
            var cleanupFailure: Throwable? = null
            listOf<() -> Unit>(manager::stop, manager::shutdown, instrumentation::waitForIdleSync).forEach { cleanup ->
                runCatching(cleanup).onFailure { if (cleanupFailure == null) cleanupFailure = it }
            }
            if (cleanupFailure == null) report.put("own_manager_shutdown_returned_and_main_queue_drained", true)
            else {
                report.put("own_manager_cleanup_uncertain", true).put("status", "uncertain_own_manager_cleanup")
                if (failure == null) failure = cleanupFailure
            }
            output.writeText(report.toString(2))
            instrumentation.addResults(Bundle().apply {
                putString("QA_PLATFORM_SPEECH_RESULT", report.toString())
            })
            println("QA_PLATFORM_SPEECH_REPORT_PATH=" + output.absolutePath)
        }
        failure?.let { throw it }
    }
}
