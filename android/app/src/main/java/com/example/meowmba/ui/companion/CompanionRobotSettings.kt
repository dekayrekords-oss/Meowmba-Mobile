package com.example.meowmba.ui.companion

import com.example.meowmba.core.security.SecureStorageManager
import kotlinx.coroutines.flow.MutableStateFlow

/** Configuration changes retain the physical-control consent and transport-stop boundary. */
internal class CompanionRobotSettings(
    private val state: MutableStateFlow<CompanionState>,
    private val storage: SecureStorageManager?,
    private val setBody: (Boolean) -> Unit,
) {
    fun setRobotHost(host: String) {
        storage?.savePreference("robot_host", host)
        state.value = state.value.copy(robotHost = host)
    }

    fun setRobotPort(port: String) {
        storage?.savePreference("robot_port", port)
        state.value = state.value.copy(robotPort = port)
    }

    fun setRobotUseBluetooth(useBt: Boolean) {
        // Switching transports is configuration, not permission to reconnect.
        if (state.value.robotBodyEnabled) setBody(false)
        storage?.saveBooleanPreference("robot_use_bluetooth", useBt)
        state.value = state.value.copy(robotUseBluetooth = useBt)
    }

    fun setRobotBtAddress(address: String) {
        if (address != state.value.robotBtAddress && state.value.robotBodyEnabled) setBody(false)
        storage?.savePreference("robot_bt_address", address)
        state.value = state.value.copy(robotBtAddress = address)
    }

}
