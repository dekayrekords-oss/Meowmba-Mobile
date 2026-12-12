package com.example.meowmba.core.agent

/** Text-only QA workload policy for Android PowerManager thermal status values.
 * These values are throttling severity categories, never degrees Celsius.
 * Android platform throttling remains in charge; this policy does not change
 * device settings. Media workloads use their separately calibrated policy.
 *
 * MODERATE permits a smaller cold text profile. If a response becomes MODERATE
 * after it started, the caller keeps its existing bounded token limit and adds
 * cooperative pacing between JNI calls. It must not mutate/free a live engine
 * from the monitoring thread. SEVERE or an unknown status always pauses text.
 * This provisional policy still requires device thermal/quality validation. */
internal object Lfm3TextThermalPolicy {
    const val STATUS_NONE = 0
    const val STATUS_LIGHT = 1
    const val STATUS_MODERATE = 2
    const val STATUS_SEVERE = 3
    const val STATUS_CRITICAL = 4
    const val STATUS_EMERGENCY = 5
    const val STATUS_SHUTDOWN = 6

    const val MODERATE_DECODE_DELAY_MILLIS = 50L

    data class Profile(val threads: Int, val outputTokens: Int)

    private val normalProfile = Profile(threads = 4, outputTokens = 192)
    private val moderateProfile = Profile(threads = 2, outputTokens = 128)

    /** Choose only before opening a cold engine. A null result must prevent
     * opening/generation; unknown future and malformed statuses fail closed. */
    fun coldProfile(status: Int): Profile? = when (status) {
        STATUS_NONE, STATUS_LIGHT -> normalProfile
        STATUS_MODERATE -> moderateProfile
        else -> null
    }

    fun shouldPause(status: Int): Boolean = status !in STATUS_NONE..STATUS_MODERATE

    /** Null is a hard pause, not zero delay. The caller checks its generation
     * fence and cancellation before and after any cancellable delay, then
     * rechecks safety before the next native call. Pacing is cooperative and
     * cannot interrupt an already-blocking JNI call or replace its watchdog. */
    fun decodeDelayMillis(status: Int): Long? = when (status) {
        STATUS_NONE, STATUS_LIGHT -> 0L
        STATUS_MODERATE -> MODERATE_DECODE_DELAY_MILLIS
        else -> null
    }
}
