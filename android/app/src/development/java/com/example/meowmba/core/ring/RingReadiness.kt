package com.example.meowmba.core.ring

data class RingReadiness(val status: String, val detail: String, val canDispatch: Boolean)

fun ringReadiness(state: RingState, serviceConnected: Boolean = state.accessibility,
    inputConfirmed: Boolean = state.inputDevice.isNotBlank()): RingReadiness = when {
    !state.controlsConsent -> RingReadiness("Consent needed", "Enable ring controls to use gestures", false)
    !serviceConnected -> RingReadiness("Service off", "Enable Ring controls in Accessibility settings", false)
    !state.connected -> RingReadiness("Disconnected", "Connect the ring and its paired Bluetooth input", false)
    state.profile == RingProfile.SR16 && state.sr16.hidMode != 3 -> RingReadiness("Input mode not ready", "Refresh SR16 settings to confirm scroll and click input", false)
    !inputConfirmed -> RingReadiness("Input not confirmed", "Use the physical ring in Gesture tester", false)
    state.testing -> RingReadiness("Testing", "Gestures confirm inputs; app actions are disabled", false)
    state.paused -> RingReadiness("Paused", "Resume controls after changing a mode or mapping", false)
    state.sleeping -> RingReadiness("Asleep", "Double tap to wake; the wake gesture is consumed", false)
    state.verifiedGestures.isEmpty() -> RingReadiness("Gestures not confirmed", "Confirm each mapped gesture in the tester", false)
    else -> RingReadiness("Ready", "Confirmed gestures can act in allowed apps on the unlocked phone", true)
}
