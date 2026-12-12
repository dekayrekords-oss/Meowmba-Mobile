package com.example.meowmba.ui.companion

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.example.meowmba.core.integration.IntegrationController
import com.example.meowmba.core.live.LiveState
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun IntegrationPanel(controller: IntegrationController, onStartDuplex: () -> Unit) {
    if (!com.example.meowmba.core.config.PublicBuildPolicy.integrationsEnabled) { Text(com.example.meowmba.core.config.PublicBuildPolicy.UNAVAILABLE); return }
    val status by controller.status.collectAsState()
    val grants by controller.grants.collectAsState()
    val receipts by controller.receipts.collectAsState(initial = emptyList())
    val scope = rememberCoroutineScope()
    var expanded by remember { mutableStateOf(false) }
    var evidenceUrl by remember { mutableStateOf(controller.evidenceHost().endpoint) }
    var evidenceToken by remember { mutableStateOf(controller.evidenceHost().token) }
    var evidenceCert by remember { mutableStateOf(controller.evidenceHost().certSha256) }
    var liveUrl by remember { mutableStateOf(controller.liveEndpoint()) }
    var liveToken by remember { mutableStateOf(controller.liveToken()) }
    var liveCert by remember { mutableStateOf(controller.liveCertSha256()) }
    var url by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf("web") }
    var saveConfirmation by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    fun run(action: suspend () -> Unit) {
        if (busy) return
        scope.launch { busy = true; try { action() } catch (e: Exception) { controller.fail(e) } finally { busy = false } }
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Live voice & research", style = MaterialTheme.typography.titleMedium)
            Text("Duplex: ${status.live.name.lowercase()} · Research: ${status.evidence}")
            TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Hide controls" else "Open controls") }
            if (expanded) {
                Text("Choose your trusted host. Research sends the public URL; duplex streams microphone audio to the selected destination while the app is visible.", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(evidenceUrl, { evidenceUrl = it }, label = { Text("Evidence host HTTPS URL") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(evidenceToken, { evidenceToken = it }, label = { Text("Evidence access token") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(evidenceCert, { evidenceCert = it }, label = { Text("Private-host certificate fingerprint (SHA-256, optional)") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(liveUrl, { liveUrl = it }, label = { Text("Duplex host WSS URL") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(liveToken, { liveToken = it }, label = { Text("Duplex access token") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(liveCert, { liveCert = it }, label = { Text("Private-host certificate fingerprint (SHA-256, optional)") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                Text("Leave blank for standard platform TLS validation. Set the exact leaf certificate SHA-256 for a private self-signed host.", style = MaterialTheme.typography.bodySmall)
                Button(onClick = { run { controller.saveHosts(evidenceUrl, evidenceToken, liveUrl, liveToken, evidenceCert, liveCert) } }, enabled = !busy) { Text("Save hosts") }
                OutlinedButton(onClick = { run { controller.testEvidence() } }, enabled = !busy) { Text("Test research connection") }
                OutlinedButton(onClick = { run { controller.allowResearch() } }, enabled = !busy) { Text("Allow public reads for 30 minutes") }
                OutlinedTextField(url, { url = it }, label = { Text("Public HTTPS source URL") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                FlowRow { listOf("web", "github", "rss", "youtube_transcript").forEach { value ->
                    FilterChip(selected = value == kind, onClick = { kind = value }, label = { Text(if (value == "youtube_transcript") "Video captions" else value) }, modifier = Modifier.padding(end = 6.dp))
                } }
                Button(onClick = { run { controller.read(kind, url) } }, enabled = !busy) { Text("Read source") }
                status.result?.let { result ->
                    Text("Source: ${result.url}", style = MaterialTheme.typography.bodySmall)
                    Text("Retrieved ${java.time.Instant.ofEpochMilli(result.retrievedAt)}${if (result.truncated) " · truncated" else ""}", style = MaterialTheme.typography.bodySmall)
                    Text(result.text.take(4000))
                    OutlinedButton(onClick = { saveConfirmation = true }, enabled = !busy) { Text("Save cited result to memory…") }
                }
                HorizontalDivider()
                OutlinedButton(onClick = { run { controller.allowLive() } }, enabled = !busy) { Text("Allow microphone streaming for 30 minutes") }
                if (status.live !in setOf(LiveState.ACTIVE, LiveState.CONNECTING, LiveState.MUTED)) {
                    Button(onClick = onStartDuplex, enabled = !busy) { Text("Start duplex voice") }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { run { controller.muteLive(status.live != LiveState.MUTED) } }) { Text(if (status.live == LiveState.MUTED) "Unmute mic" else "Mute mic") }
                        OutlinedButton(onClick = { run { controller.interruptLive() } }) { Text("Interrupt") }
                    }
                    Button(onClick = { controller.cancelLiveNow(); scope.launch { controller.stopLive() } }) { Text("Stop duplex") }
                }
                if (status.transcript.isNotBlank()) Text(status.transcript)
                OutlinedButton(onClick = { controller.cancelLiveNow(); scope.launch { try { controller.revokeAll() } catch (e: Exception) { controller.fail(e) } } }) { Text("Revoke research & microphone access") }
                Text("${grants.count { (it.expiresAt ?: 0) > System.currentTimeMillis() }} current grants · ${receipts.size} recent receipts", style = MaterialTheme.typography.bodySmall)
                receipts.take(3).forEach { Text("${it.toolId}: ${it.state.name.lowercase()}", style = MaterialTheme.typography.bodySmall) }
                HorizontalDivider()
                OutlinedButton(onClick = { run { controller.allowSimulation() } }, enabled = !busy) { Text("Allow agent simulation for 30 minutes") }
                OutlinedButton(onClick = controller::simulate) { Text("Test robot simulation") }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = controller::simulationFault) { Text("Test link loss") }
                    TextButton(onClick = controller::restartSimulation) { Text("Restart simulation") }
                }
                Text("${status.simulation.reason} · forward=${status.simulation.forward}, turn=${status.simulation.turn}")
                Text("Physical robot control is unavailable until its stop protocol is validated.", style = MaterialTheme.typography.bodySmall)
            }
            if (status.message.isNotBlank()) Text(status.message, style = MaterialTheme.typography.bodySmall)
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
    if (saveConfirmation) AlertDialog(onDismissRequest = { saveConfirmation = false },
        title = { Text("Save cited evidence?") },
        text = { Text("Save up to 20,000 characters from this source as cited project evidence for seven days. It will not replace your personal facts.\n${status.result?.url.orEmpty()}") },
        confirmButton = { TextButton(onClick = { saveConfirmation = false; run { controller.saveResult() } }) { Text("Save") } },
        dismissButton = { TextButton(onClick = { saveConfirmation = false }) { Text("Cancel") } })
}
