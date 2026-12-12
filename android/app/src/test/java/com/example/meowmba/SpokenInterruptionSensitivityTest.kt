package com.example.meowmba

import com.example.meowmba.core.audio.SpokenInterruptionSensitivity
import com.example.meowmba.ui.companion.CompanionState
import com.example.meowmba.ui.companion.SpeechMode
import org.junit.Assert.*
import org.junit.Test

class SpokenInterruptionSensitivityTest {
    @Test fun storedChoicesRoundTripAndMissingOrUnknownValuesUseBalanced() {
        for (value in SpokenInterruptionSensitivity.entries) {
            assertEquals(value, SpokenInterruptionSensitivity.fromStored(value.storageKey))
        }
        for (raw in listOf(null, "", "loud", "999")) {
            assertEquals(SpokenInterruptionSensitivity.BALANCED, SpokenInterruptionSensitivity.fromStored(raw))
        }
        assertEquals(SpokenInterruptionSensitivity.HIGH, SpokenInterruptionSensitivity.fromStored(" HIGH "))
    }

    @Test fun defaultIsOffAndNestedSensitivityCopyPreservesOtherFeatureState() {
        val state = CompanionState()
        assertFalse(state.bargeInEnabled)
        assertEquals(SpokenInterruptionSensitivity.BALANCED, state.features.interruptionSensitivity)
        val original = state.features.copy(speechMode = SpeechMode.ALWAYS, deskReplyText = "Synthetic reply")
        val changed = original.copy(interruptionSensitivity = SpokenInterruptionSensitivity.LOW)
        assertEquals(SpeechMode.ALWAYS, changed.speechMode)
        assertEquals("Synthetic reply", changed.deskReplyText)
        assertEquals(SpokenInterruptionSensitivity.LOW, changed.interruptionSensitivity)
    }
}
