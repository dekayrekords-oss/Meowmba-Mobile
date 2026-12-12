package com.example.meowmba.ui.companion

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.example.meowmba.core.ring.*
import kotlin.math.roundToInt

private data class Sr16NotificationConsentRequest(
    val enableForwarding: Boolean = false,
    val includeContent: Boolean = false,
    val openSettings: Boolean = false,
)

@Composable
internal fun Sr16RingSettings(state: RingState, driver: AndroidSmartRing) {
    val ring = state.sr16
    val enabled = state.connected && !ring.busy
    var displayExpanded by rememberSaveable { mutableStateOf(false) }
    var healthExpanded by rememberSaveable { mutableStateOf(false) }
    var historyExpanded by rememberSaveable { mutableStateOf(false) }
    var apps by remember { mutableStateOf<List<Pair<String, String>>?>(null) }
    var notificationDisclosure by remember(driver) { mutableStateOf<Sr16NotificationConsentRequest?>(null) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, driver) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event -> if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) driver.refreshNotificationAccess() }
        lifecycle.addObserver(observer); onDispose { lifecycle.removeObserver(observer) }
    }
    Text("SR16 features", style = MaterialTheme.typography.titleMedium)
    if (ring.firmware.isNotEmpty()) Text("Firmware ${ring.firmware} · ${state.sensors[RingSensor.BATTERY]?.value ?: "—"}")
    Text(ring.status, style = MaterialTheme.typography.bodySmall)
    if (ring.capabilities == null) Text("Supported features will appear after the ring responds.", style = MaterialTheme.typography.bodySmall)
    OutlinedButton(onClick = driver::refreshSr16, enabled = enabled) { Text("Refresh ring settings") }
    if (ring.capabilities?.music == true && ring.capabilities.input) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Media controls", Modifier.weight(1f))
            Switch(checked = ring.mediaEnabled, onCheckedChange = driver::setSr16MediaEnabled, enabled = enabled)
        }
        Text("Control the active media app, even while the R08 mouse sleeps. Actions depend on what the ring reports.", style = MaterialTheme.typography.bodySmall)
    }
    OutlinedButton(onClick = { displayExpanded = !displayExpanded }, modifier = Modifier.fillMaxWidth()) { Text(if (displayExpanded) "Hide LED & notifications" else "LED & notifications") }
    if (displayExpanded) {
        Text("Time", style = MaterialTheme.typography.titleSmall)
        Text("Set the ring’s clock to this phone’s local time. The ring controls when it shows the clock.", style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = driver::syncSr16Time, enabled = enabled && ring.firmware.isNotEmpty()) { Text("Sync ring time") }
        if (ring.ledEnabled != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("LED display", Modifier.weight(1f)); Switch(checked = ring.ledEnabled == true,
                    onCheckedChange = { driver.setSr16Brightness(it, ring.brightness) }, enabled = enabled)
            }
            var brightness by remember(ring.brightness) { mutableFloatStateOf(ring.brightness.toFloat()) }
            Text("Brightness: ${brightness.roundToInt()} of 3")
            Slider(value = brightness, onValueChange = { brightness = it }, onValueChangeFinished = { driver.setSr16Brightness(ring.ledEnabled == true, brightness.roundToInt()) },
                enabled = enabled, valueRange = 1f..3f, steps = 1, modifier = Modifier.semantics { contentDescription = "Ring LED brightness" })
        }
        if (ring.capabilities?.notifications == true) {
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            Text("Custom text", style = MaterialTheme.typography.titleSmall)
            OutlinedTextField(value = ring.customText, onValueChange = driver::setSr16CustomText,
                label = { Text("Text for ring") }, modifier = Modifier.fillMaxWidth(),
                supportingText = { Text("Sent as an LED notification, up to ${ring.notificationTextBytes} UTF-8 bytes. Longer text is shortened. The ring decides which characters and how much text it can display.") })
            if (enabled && ring.notificationTextBytes == 0) Text("Text display is unavailable on this connection. Reconnect the ring.")
            Button(onClick = driver::sendSr16Text, enabled = enabled && ring.notificationTextBytes > 0 && ring.customText.isNotBlank()) { Text("Send text to ring") }
            Text("Phone notifications", style = MaterialTheme.typography.titleSmall)
            Text("Choose apps to forward. Message content is hidden by default, and forwarding pauses while the phone is locked. Notification text stays out of Meowmba’s logs and chat.", style = MaterialTheme.typography.bodySmall)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Forward selected apps", Modifier.weight(1f)); Switch(checked = ring.notificationConsent && ring.notificationsEnabled,
                    onCheckedChange = { forward ->
                        if (forward) notificationDisclosure = Sr16NotificationConsentRequest(enableForwarding = true, includeContent = ring.notificationContent)
                        else driver.setRingNotifications(false, ring.notificationPackages, ring.notificationContent)
                    }, modifier = Modifier.semantics { contentDescription = "Forward selected apps" })
            }
            Text(if (ring.notificationAccess) "Android notification access granted" else "Android notification access is off")
            if (!ring.notificationConsent) Text("Review the SR16 notification disclosure before granting access or forwarding.", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = {
                if (ring.notificationConsent) driver.openNotificationAccess()
                else notificationDisclosure = Sr16NotificationConsentRequest(includeContent = ring.notificationContent, openSettings = true)
            }) { Text("Notification access settings") }
            if (ring.notificationConsent) OutlinedButton(onClick = { driver.setNotificationConsent(false) }) { Text("Withdraw notification consent") }
            OutlinedButton(onClick = { apps = driver.allowedAppChoices() }) { Text("Choose notification apps (${ringAllowedPackages(ring.notificationPackages).size})") }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Include message text", Modifier.weight(1f)); Switch(checked = ring.notificationConsent && ring.notificationContent,
                    onCheckedChange = { content ->
                        if (content) notificationDisclosure = Sr16NotificationConsentRequest(includeContent = true)
                        else driver.setRingNotifications(ring.notificationsEnabled, ring.notificationPackages, false)
                    }, modifier = Modifier.semantics { contentDescription = "Include message text" })
            }
            if (ring.notificationsEnabled && ringAllowedPackages(ring.notificationPackages).isEmpty()) Text("Select at least one app to forward notifications.", style = MaterialTheme.typography.bodySmall)
        }
    }
    OutlinedButton(onClick = { healthExpanded = !healthExpanded }, modifier = Modifier.fillMaxWidth()) { Text(if (healthExpanded) "Hide automatic measurements" else "Automatic measurements") }
    if (healthExpanded) {
        Text("Schedules run on the ring. Changes are confirmed by reading its settings back. These are wellness readings; stress and HRV are estimates.", style = MaterialTheme.typography.bodySmall)
        if (ring.schedules.isEmpty()) Text("No measurement schedules received yet. Connect and refresh the ring.")
        Sr16Measure.entries.forEach { metric -> ring.schedules[metric]?.let { confirmed ->
            Sr16ScheduleCard(metric, confirmed, enabled) { driver.setSr16Schedule(metric, it) }
        } }
        Text("Use Sensor readings & tests below for a measurement now. Raw optical and motion streams and firmware updates are not available. Stored activity and sleep records are below.", style = MaterialTheme.typography.bodySmall)
    }
    OutlinedButton(onClick = { historyExpanded = !historyExpanded }, modifier = Modifier.fillMaxWidth()) { Text(if (historyExpanded) "Hide activity & health records" else "Activity & health records") }
    if (historyExpanded) {
        Text("Read records stored on the ring. The latest 512 samples per type stay in this session and are excluded from diagnostics. Ring clock timestamps are shown as local time.", style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = driver::readSr16History, enabled = enabled && ring.capabilities != null) { Text("Read stored records") }
        Sr16HistoryKind.entries.filter { ring.capabilities?.let(it::supported) == true }.forEach { kind ->
            Text(kind.label, style = MaterialTheme.typography.titleSmall)
            val records = ring.history[kind].orEmpty()
            if (records.isEmpty()) Text(if (kind in ring.historyReceived) "Ring returned no stored records" else "Not read yet", style = MaterialTheme.typography.bodySmall)
            records.take(8).forEach { sample -> Text("${sample.localTime.format(java.time.format.DateTimeFormatter.ofPattern("MMM d HH:mm"))} · ${sample.value}", style = MaterialTheme.typography.bodySmall) }
            if (records.size > 8) Text("${records.size} samples received · showing latest 8", style = MaterialTheme.typography.bodySmall)
        }
    }
    if (apps != null) AlertDialog(onDismissRequest = { apps = null }, title = { Text("Notifications on ring") }, text = {
        Column {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { driver.setRingNotifications(ring.notificationsEnabled, apps.orEmpty().map { it.first }.sorted().joinToString(", "), ring.notificationContent) }) { Text("Select all") }
            TextButton(onClick = { driver.setRingNotifications(ring.notificationsEnabled, "", ring.notificationContent) }) { Text("Clear selection") }
        }
        LazyColumn { items(apps.orEmpty()) { (packageName, name) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                val selected = ringAllowedPackages(ring.notificationPackages)
                Checkbox(checked = packageName in selected, onCheckedChange = { checked ->
                    driver.setRingNotifications(ring.notificationsEnabled, (if (checked) selected + packageName else selected - packageName).sorted().joinToString(", "), ring.notificationContent)
                })
                Text(name, Modifier.weight(1f))
            }
        } }
        }
    }, confirmButton = { TextButton(onClick = { apps = null }) { Text("Done") } })
    notificationDisclosure?.let { request ->
        AlertDialog(onDismissRequest = { notificationDisclosure = null },
            title = { Text("Notifications on your SR16 ring") },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Meow uses Android notification access to read the app package and app name for notifications from the apps you select. If you include message text, it also reads the notification title and message. It sends the selected notification data over Bluetooth only to your paired SR16 ring so the ring can display it.")
                Spacer(Modifier.height(12.dp))
                Text(if (request.includeContent) "Message text will be included. Titles and messages may contain private information visible on your ring."
                    else "Message text will stay hidden. The ring receives the app identity and a generic new-notification notice.")
                Spacer(Modifier.height(12.dp))
                Text("Forwarding works only for selected apps while your phone is unlocked. Notification data is processed locally and sent to your ring; Meow does not add it to chat or diagnostic logs or send it to AI providers. You can decline, turn forwarding or message text off, withdraw consent here, or revoke Meow's notification access in Android Settings.")
            } },
            confirmButton = { TextButton(onClick = {
                driver.setNotificationConsent(true, request.includeContent)
                if (request.enableForwarding) driver.setRingNotifications(true, ring.notificationPackages, request.includeContent)
                if (request.openSettings) driver.openNotificationAccess()
                notificationDisclosure = null
            }) { Text("Agree and continue") } },
            dismissButton = { TextButton(onClick = { notificationDisclosure = null }) { Text("Not now") } })
    }
    HorizontalDivider(Modifier.padding(vertical = 12.dp))
}

private fun minuteText(minutes: Int) = "%02d:%02d".format(java.util.Locale.US, minutes / 60, minutes % 60)
private fun parseTime(text: String): Int? {
    val match = Regex("([0-9]{1,2}):([0-9]{2})").matchEntire(text.trim()) ?: return null
    val hour = match.groupValues[1].toInt(); val minute = match.groupValues[2].toInt()
    return if (hour in 0..23 && minute in 0..59) hour * 60 + minute else null
}
@Composable
private fun Sr16ScheduleCard(metric: Sr16Measure, confirmed: Sr16Schedule, enabled: Boolean, save: (Sr16Schedule) -> Unit) {
    var on by remember(metric, confirmed) { mutableStateOf(confirmed.enabled) }
    var start by remember(metric, confirmed) { mutableStateOf(minuteText(confirmed.startMinutes)) }
    var end by remember(metric, confirmed) { mutableStateOf(minuteText(confirmed.endMinutes)) }
    var interval by remember(metric, confirmed) { mutableFloatStateOf(confirmed.intervalMinutes.toFloat()) }
    val draft = Sr16Schedule(on, parseTime(start) ?: -1, parseTime(end) ?: -1, interval.roundToInt())
    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(metric.label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                Switch(checked = on, onCheckedChange = { on = it }, enabled = enabled)
            }
            Text("Every ${interval.roundToInt()} minutes")
            Slider(value = interval.coerceIn(10f, 240f), onValueChange = { interval = it }, enabled = enabled,
                valueRange = 10f..240f, steps = 22, modifier = Modifier.semantics { contentDescription = "${metric.label} measurement interval" })
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = start, onValueChange = { start = it.take(5) }, enabled = enabled,
                    label = { Text("From HH:mm") }, singleLine = true, isError = parseTime(start) == null, modifier = Modifier.weight(1f))
                OutlinedTextField(value = end, onValueChange = { end = it.take(5) }, enabled = enabled,
                    label = { Text("Until HH:mm") }, singleLine = true, isError = parseTime(end) == null, modifier = Modifier.weight(1f))
            }
            Button(onClick = { save(draft) }, enabled = enabled && draft.valid() && draft != confirmed) { Text("Save ${metric.label.lowercase()} schedule") }
        }
    }
}
