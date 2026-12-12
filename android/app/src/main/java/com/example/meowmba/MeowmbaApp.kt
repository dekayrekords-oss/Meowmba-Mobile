package com.example.meowmba

import android.app.Application
import android.webkit.WebView
import com.example.meowmba.core.agentic.AgenticScheduler
import com.example.meowmba.core.thermal.ThermalGovernor

/**
 * Process-wide application entry point.
 *
 * Exists solely so [ThermalGovernor] has somewhere guaranteed to be installed.
 * `WakeWordService`, `ScreenWatchService`, `DownloadService` and
 * `MeowmbaRuntimeService` can all start this process without an activity, so
 * MainActivity.onCreate is not a valid install site — a wake-word start would
 * otherwise run the microphone with a governor that still thinks the device is
 * cold.
 */
class MeowmbaApp : Application() {
    override fun onCreate() {
        super.onCreate()
        if (Application.getProcessName().endsWith(":project_validation")) {
            WebView.setDataDirectorySuffix("project-validation")
            return
        }
        ThermalGovernor.install(this)
        com.example.meowmba.core.setup.WirelessAvatarMonitor(this).install()
        // Periodic agentic ticks when flag ON (no-op / cancelled when OFF).
        runCatching { AgenticScheduler.recover(this) }
        // Proactive Flow: keep its scheduled checks alive and catch up after any process start.
        com.example.meowmba.core.flow.watch.FlowWatchCenter.onProcessStart(this)
    }
}
