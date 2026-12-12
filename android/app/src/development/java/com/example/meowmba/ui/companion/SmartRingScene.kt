package com.example.meowmba.ui.companion

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import com.example.meowmba.core.ring.*

@Composable
internal fun SmartRingScene(onBack: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val mouse = remember(context) { AndroidSmartRing.get(context) }
    val display = remember(context) { AndroidSmartRing.getDisplay(context) }
    val mouseState by mouse.state.collectAsState()
    val displayState by display.state.collectAsState()
    var profile by rememberSaveable { mutableStateOf(RingProfile.R08) }
    val driver = if (profile == RingProfile.R08) mouse else display
    LaunchedEffect(mouse, display) { mouse.restoreConnection(); display.restoreConnection() }
    var disclosure by remember { mutableStateOf(false) }
    var testerExpanded by rememberSaveable { mutableStateOf(false) }
    var appAccessExpanded by rememberSaveable { mutableStateOf(false) }
    RingSettingsPage("Smart Ring", onBack) {
        RingRolePicker(profile, mouseState.connected, displayState.connected) { profile = it }
        val state by driver.state.collectAsState()
        var connectionExpanded by rememberSaveable(profile) { mutableStateOf(!state.connected) }
        LaunchedEffect(state.profile, state.connected) {
            if (state.profile == RingProfile.R08 && state.connected && !state.controlsConsent && com.example.meowmba.BuildConfig.RING_CONTROLS_ENABLED) disclosure = true
        }
        DisposableEffect(driver) { onDispose { driver.setTesting(false); driver.stopSensorTest() } }
        Text(if (state.profile == RingProfile.SR16) "SR16 · LED ring" else "R08 / QRing", style = MaterialTheme.typography.titleMedium)
        Text(state.status)
        if (state.profile == RingProfile.R08) {
            val readiness = com.example.meowmba.core.ring.ringReadiness(state)
            Text("${readiness.status}: ${readiness.detail}")
        }
        if (state.selectedName.isNotEmpty()) Text("Selected: ${state.selectedName}")
        OutlinedButton(onClick = { connectionExpanded = !connectionExpanded }, modifier = Modifier.fillMaxWidth()) {
            Text(if (connectionExpanded) "Hide connection options" else if (state.connected) "Connection options" else "Connect ring")
        }
        if (connectionExpanded) {
        Text("Disconnect in RWfit or QRing, keep the ring awake and nearby, then scan and select it. Accept Android's pairing prompt.", style = MaterialTheme.typography.bodySmall)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = driver::scan, enabled = !state.scanning, modifier = Modifier.fillMaxWidth()) { Text(if (state.scanning) "Scanning…" else "Scan / reconnect") }
            OutlinedButton(onClick = driver::disconnect, modifier = Modifier.fillMaxWidth()) { Text("Disconnect") }
        }
        state.devices.forEach { device ->
            OutlinedButton(onClick = { driver.connect(device.address) }, modifier = Modifier.fillMaxWidth()) {
                Text("${device.name} · ${device.address}")
            }
        }
        OutlinedButton(onClick = driver::openBluetooth) { Text("Bluetooth settings") }
        }
        if (state.profile == RingProfile.SR16) {
            Text("LED notifications, time, sensors and media. The R08 handles mouse controls independently.", style = MaterialTheme.typography.bodySmall)
            state.sr16.rightHand?.let { right -> RingToggle("Ring worn on right hand", right, driver::setSr16WearingHand, enabled = state.connected && !state.sr16.busy) }
            Sr16RingSettings(state, driver)
            OutlinedButton(onClick = { testerExpanded = !testerExpanded }, modifier = Modifier.fillMaxWidth()) {
                Text(if (testerExpanded) "Hide sensor readings" else "Sensor readings & tests")
            }
            if (testerExpanded) RingTestPanel(state, driver::testSensor, driver::stopSensorTest, driver::clearTestResults, showInput = false)
            return@RingSettingsPage
        }
        if (!com.example.meowmba.BuildConfig.RING_CONTROLS_ENABLED) {
            Text("Cross-app ring controls and the gesture tester are unavailable in this edition. Bluetooth connection and on-demand sensor readings stay on this phone.")
            RingTestPanel(state, driver::testSensor, driver::stopSensorTest, driver::clearTestResults, showInput = false)
            return@RingSettingsPage
        }
        HorizontalDivider(Modifier.padding(vertical = 12.dp))
        Text(if (state.accessibility) "Accessibility service connected" else "Accessibility service is off")
        if (!state.controlsConsent) Text("Review and enable Accessibility to control other apps.", style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { if (state.controlsConsent) driver.openAccessibility() else disclosure = true }) { Text("Open Accessibility settings") }
        if (state.controlsConsent) OutlinedButton(onClick = { driver.setControlsConsent(false) }) { Text("Withdraw ring controls consent") }
        RingToggle("Pause ring controls", state.paused, driver::setPaused, enabled = state.controlsConsent)
        RingModeSettings(state, driver)
        OutlinedButton(onClick = { driver.setMode(RingMode.NAVIGATION) }) { Text("Use scroll & click controls") }
        RingToggle("Show click target", state.showTarget, driver::setShowTarget)
        OutlinedButton(onClick = driver::centerTarget) { Text("Center click target") }
        RingToggle("Reverse scroll direction", state.reverse, driver::setReverse)
        Text("How far each scroll moves", style = MaterialTheme.typography.titleSmall)
        Text("${(state.distance * 100).roundToInt()}% of the scroll area · Shorter ← → Farther", style = MaterialTheme.typography.bodySmall)
        Slider(value = state.distance, onValueChange = driver::setDistance,
            valueRange = RING_SCROLL_DISTANCE_MIN..RING_SCROLL_DISTANCE_MAX,
            modifier = Modifier.semantics { contentDescription = "How far each scroll moves" })
        Text("Applies to Scroll up/down gestures. Actual movement may vary by app.", style = MaterialTheme.typography.bodySmall)
        Text("Pausing stops Meow's remapped actions. The ring's native Android media keys may still operate outside Meow.", style = MaterialTheme.typography.bodySmall)
        HorizontalDivider(Modifier.padding(vertical = 12.dp))
        Text("Sleep mode", style = MaterialTheme.typography.titleMedium)
        RingToggle("Sleep after inactivity", state.sleepEnabled, driver::setSleepEnabled)
        Text(if (state.sleeping) "Ring controls asleep · double tap to wake" else if (ringSleepEligible(state)) "Ring controls awake" else "Sleep timer inactive")
        Text("Sleep after: ${state.sleepAfterSeconds} seconds")
        Slider(value = state.sleepAfterSeconds.toFloat(), enabled = state.sleepEnabled,
            onValueChange = { driver.setSleepAfterSeconds((it / 5).roundToInt().coerceAtLeast(1) * 5) },
            valueRange = 5f..300f, steps = 58, modifier = Modifier.semantics { contentDescription = "Idle sleep timeout" })
        Text("Sleep hides the cursor and ignores ring actions until a double tap. Ring input or dragging the cursor restarts the timer. The wake tap does not click or go Back.", style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = if (state.sleeping) driver::wakeControls else driver::sleepNow,
            enabled = ringSleepEligible(state)) { Text(if (state.sleeping) "Wake controls" else "Sleep now") }
        HorizontalDivider(Modifier.padding(vertical = 12.dp))
        OutlinedButton(onClick = {
            val next = !testerExpanded
            if (!next && state.testing) driver.setTesting(false)
            testerExpanded = next
        }, modifier = Modifier.fillMaxWidth()) {
            Text(if (testerExpanded) "Hide gesture tester & sensors" else "Test gestures & ring sensors")
        }
        if (testerExpanded) {
            RingToggle("Gesture tester (consume inputs without actions)", state.testing, driver::setTesting, enabled = state.controlsConsent)
            Text("While enabled, ring gestures are recorded for verification and do not trigger actions. Turn it off when finished.", style = MaterialTheme.typography.bodySmall)
            RingTestPanel(state, driver::testSensor, driver::stopSensorTest, driver::clearTestResults)
            Text("Confirm Next, Previous and tap events here before unpausing the R08 mouse controls.", style = MaterialTheme.typography.bodySmall)
            if (state.inputDevice.isNotEmpty()) Text("Verified input device: ${state.inputDevice}")
            Text("Verified gestures: ${state.verifiedGestures.joinToString().ifEmpty { "none yet" }}", style = MaterialTheme.typography.bodySmall)
            Text("Clicks and other actions require their gesture to be confirmed. Cursor movement can also combine verified taps and swipes.", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = driver::resetVerification) { Text("Reset gesture verification") }
        }
        OutlinedButton(onClick = { appAccessExpanded = !appAccessExpanded }, modifier = Modifier.fillMaxWidth()) {
            Text(if (appAccessExpanded) "Hide app access & diagnostics" else "App access & diagnostics")
        }
        if (!appAccessExpanded) Text("Choose which foreground apps can receive ring actions.", style = MaterialTheme.typography.bodySmall)
        if (appAccessExpanded) {
        Text("Allowed foreground apps", style = MaterialTheme.typography.titleMedium)
        RingToggle("Allow all apps", state.allApps, driver::setAllApps)
        Text(if (state.allApps) "Ring controls can act in any foreground app while the phone is unlocked."
            else "Ring controls are limited to the apps selected below.", style = MaterialTheme.typography.bodySmall)
        var choices by remember { mutableStateOf<List<Pair<String, String>>?>(null) }
        OutlinedButton(onClick = { choices = driver.allowedAppChoices() }) { Text("Choose allowed apps") }
        choices?.let { apps ->
            AlertDialog(onDismissRequest = { choices = null }, title = { Text("Allowed apps") },
                text = {
                    LazyColumn(Modifier.heightIn(max = 400.dp)) {
                        items(apps, key = { it.first }) { (packageName, name) ->
                            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                Checkbox(checked = packageName in ringAllowedPackages(state.allowlist), onCheckedChange = { enabled ->
                                    val allowed = ringAllowedPackages(state.allowlist)
                                    driver.setAllowlist((if (enabled) allowed + packageName else allowed - packageName).sorted().joinToString(", "))
                                })
                                Text(name, modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }, confirmButton = { TextButton(onClick = { choices = null }) { Text("Done") } })
        }
        OutlinedTextField(value = state.allowlist, onValueChange = driver::setAllowlist,
            label = { Text("Allowed app package IDs") }, modifier = Modifier.fillMaxWidth(),
            supportingText = { Text("Choose apps above, or enter package IDs separated by commas or new lines. Empty disables actions when Allow all apps is off.") })
        HorizontalDivider(Modifier.padding(vertical = 12.dp))
        Text("Live gesture log", style = MaterialTheme.typography.titleMedium)
        if (state.events.isEmpty()) Text("No input yet. Enable the tester and swipe or tap your ring.")
        state.events.take(12).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
        OutlinedButton(onClick = driver::exportDiagnostics) { Text("Share diagnostic log") }
        Text("Diagnostics include Meowmba's connection and input events. They are not a firmware backup or QRing traffic capture. Firmware flashing is not included.", style = MaterialTheme.typography.bodySmall)
        }
    }
    if (disclosure) AlertDialog(onDismissRequest = { disclosure = false },
        title = { Text("Enable ring controls") },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            Text("Meow uses Android's AccessibilityService API to receive your ring's key events and access the active app's package, window bounds and control structure, including photo-shutter labels. Your configured gestures can scroll, move/click the target, navigate, control media/volume, open a chosen app or camera, take a photo in a compatible camera, or submit a saved Meow request in allowed apps.")
            Spacer(Modifier.height(12.dp))
            Text("The ring service processes app controls locally. It does not record screen contents or send screen contents or raw ring input to AI providers. Local diagnostic logs contain connection status, device names, timestamps, ring key names and active app package IDs. They exclude screen text, sensor readings, notification content and saved requests. Logs leave the phone only when you share them with a destination you choose. If you choose Ask Meow, your saved request is submitted like a typed chat message and may go to your selected AI provider. Normal task permissions and approvals still apply. Requests are stored privately on this phone; avoid saving secrets. Actions require verified ring gestures and an unlocked phone. Controls start paused. You choose allowed apps; Allow all apps is optional.")
            Spacer(Modifier.height(12.dp))
            Text("You can decline, pause controls, withdraw consent here or turn off Meowmba Ring Controls in Android Accessibility settings.")
        } },
        confirmButton = { TextButton(onClick = { mouse.setControlsConsent(true); disclosure = false; mouse.openAccessibility() }) { Text("Agree and continue") } },
        dismissButton = { TextButton(onClick = { disclosure = false }) { Text("Not now") } })
}
@Composable
internal fun RingRolePicker(profile: RingProfile, mouseConnected: Boolean, displayConnected: Boolean, select: (RingProfile) -> Unit) {
    Text("Two rings, separate jobs", style = MaterialTheme.typography.titleMedium)
    Text("Both connections stay active when you switch settings.", style = MaterialTheme.typography.bodySmall)
    RingProfile.entries.forEach { role ->
        val connected = if (role == RingProfile.R08) mouseConnected else displayConnected
        val label = if (role == RingProfile.R08) "R08 · mouse controls" else "SR16 · notifications & sensors"
        OutlinedButton(onClick = { select(role) }, modifier = Modifier.fillMaxWidth()) {
            Text("${if (profile == role) "✓ " else ""}$label · ${if (connected) "Connected" else "Disconnected"}")
        }
    }
    HorizontalDivider(Modifier.padding(vertical = 8.dp))
}

@Composable
private fun RingToggle(label: String, value: Boolean, change: (Boolean) -> Unit, enabled: Boolean = true) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, modifier = Modifier.weight(1f).padding(top = 12.dp))
        Switch(checked = value, onCheckedChange = change, enabled = enabled, modifier = Modifier.semantics { contentDescription = label })
    }
}

@Composable
private fun RingSettingsPage(title: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    androidx.activity.compose.BackHandler(onBack = onBack)
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                TextButton(onClick = onBack) { Text("Back") }
                Text(title, style = MaterialTheme.typography.headlineSmall)
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(20.dp), content = content)
        }
    }
}
