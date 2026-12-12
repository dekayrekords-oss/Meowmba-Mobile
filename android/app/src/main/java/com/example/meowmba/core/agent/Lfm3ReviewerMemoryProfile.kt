package com.example.meowmba.core.agent

import com.example.meowmba.BuildConfig

/** Explicit same-model QA workloads. These are experiment bounds, not measured
 * Android memory requirements or permission to lower cold admission/reserves.
 * Native batch/SWA choices are separately verified in the QA bridge. */
internal object Lfm3ReviewerMemoryProfile {
    private const val QA_PACKAGE = "com.example.meowmba.test229fix"

    enum class Mode { OFF, BASELINE, FIT }

    data class Workload(
        val mode: Mode,
        val contextTokens: Int,
        val maxCpuThreads: Int,
        val inputUtf8Bytes: Int,
        val historyUtf8Bytes: Int,
        val outputTokens: Int,
        val runtimeKey: String,
    ) {
        fun cap(thermal: Lfm3TextThermalPolicy.Profile) = Lfm3TextThermalPolicy.Profile(
            threads = minOf(maxCpuThreads, thermal.threads),
            outputTokens = minOf(outputTokens, thermal.outputTokens),
        )
    }

    private val off = Workload(Mode.OFF, 2048, 4, 1400, 1800, 192, "adaptive-cpu-v1")
    private val baseline = Workload(Mode.BASELINE, 2048, 4, 1400, 1800, 192,
        "qa-reviewer-baseline-cpu4-192-batch64-v1")
    private val fit = Workload(Mode.FIT, 1024, 2, 448, 512, 192,
        "qa-reviewer-fit-cpu2-192-batch32-compact-swa-v1")

    /** Pure resolution lets host tests exercise every build boundary without
     * initializing the configured BuildConfig view or any native resource. */
    fun resolve(mode: String, applicationId: String, backendEnabled: Boolean,
                qaEnabled: Boolean, incompatibleWorkload: Boolean = false): Workload {
        val selected = when (mode) {
            "off" -> off
            "baseline" -> baseline
            "fit" -> fit
            else -> error("Unknown reviewer memory profile")
        }
        if (selected.mode != Mode.OFF) {
            check(applicationId == QA_PACKAGE && backendEnabled && qaEnabled && !incompatibleWorkload) {
                "Reviewer memory calibration requires its dedicated QA package and original-model backend"
            }
        }
        return selected
    }

    val configured: Workload by lazy {
        resolve(BuildConfig.QA_REVIEWER_PROFILE, BuildConfig.APPLICATION_ID,
            BuildConfig.LOCAL_LFM_CHAT, BuildConfig.QA_LFM3_CHAT,
            incompatibleWorkload = BuildConfig.QA_COMPACT_LFM_CHAT ||
                BuildConfig.QA_SMALL_CHAT_PROBE || BuildConfig.QA_SMOL_CHAT)
    }
}
