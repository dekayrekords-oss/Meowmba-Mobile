package com.example.meowmba

import com.example.meowmba.ui.companion.CompanionRobotSettings
import com.example.meowmba.ui.companion.CompanionState
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class CompanionRobotSettingsTest {
    @Test fun changingTransportStopsBeforeWritingTheNewConfiguration() {
        val state = MutableStateFlow(CompanionState(robotBodyEnabled = true, robotUseBluetooth = false))
        val stoppedWith = mutableListOf<Boolean>()
        val settings = CompanionRobotSettings(state, null) { enabled ->
            assertFalse(enabled)
            stoppedWith += state.value.robotUseBluetooth
            state.value = state.value.copy(robotBodyEnabled = false)
        }
        settings.setRobotUseBluetooth(true)
        assertEquals(listOf(false), stoppedWith)
        assertTrue(state.value.robotUseBluetooth)
        assertFalse(state.value.robotBodyEnabled)
    }

    @Test fun editingAnInactiveRobotNeverEnablesMotion() {
        val state = MutableStateFlow(CompanionState(robotBodyEnabled = false))
        val settings = CompanionRobotSettings(state, null) { error("Editing cannot enable motion") }
        settings.setRobotHost("robot.local")
        settings.setRobotPort("8080")
        settings.setRobotBtAddress("saved-device")
        assertFalse(state.value.robotBodyEnabled)
        assertEquals("robot.local", state.value.robotHost)
        assertEquals("8080", state.value.robotPort)
    }
}
