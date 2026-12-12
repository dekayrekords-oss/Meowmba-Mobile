package com.example.meowmba

/** Android UI_HIDDEN (20) is visibility, not a severity ordinal. Foreground
 * pressure (5/10/15) and background pressure (40/60/80) request owned idle
 * release; unknown values do not bypass native ownership. Modern Android may
 * omit these callbacks, so demand-driven expiry works independently of them. */
internal object OwnedMemoryTrimPolicy {
    fun shouldRelease(level: Int): Boolean = when (level) {
        5, 10, 15, 40, 60, 80 -> true
        else -> false
    }
}
