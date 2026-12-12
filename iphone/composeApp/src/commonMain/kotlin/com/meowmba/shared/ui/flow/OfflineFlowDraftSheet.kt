package com.meowmba.shared.ui.flow

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.meowmba.shared.core.flow.OfflineFlowDraftDriver
import com.meowmba.shared.core.flow.OfflineFlowDrafts

@Composable
internal fun OfflineFlowDraftSheet(source: String, driver: OfflineFlowDraftDriver, onClose: () -> Unit) {
    var installed by remember { mutableStateOf(driver.isInstalled()) }
    var hasDownload by remember { mutableStateOf(driver.hasDownloadedFiles()) }
    var work by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableFloatStateOf(0f) }
    var stopping by remember { mutableStateOf(false) }
    var removeConfirmation by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    DisposableEffect(driver) {
        onDispose { if (work != null) driver.cancel() }
    }

    fun finished() {
        installed = driver.isInstalled()
        hasDownload = driver.hasDownloadedFiles()
        work = null
        stopping = false
    }

    val failed: (String) -> Unit = { error -> message = error; finished() }

    Column(
        Modifier.fillMaxWidth().heightIn(max = 620.dp).verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Offline reply draft", style = MaterialTheme.typography.titleLarge)
        Text("Flow note", style = MaterialTheme.typography.labelLarge)
        SelectionContainer { Text(source) }
        if (!installed) Text("Download Qwen 4 once over Wi-Fi. It uses 32.9 GB of storage.")
        message?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
        work?.let { label ->
            Text(if (stopping) "Stopping…" else label)
            if (label == "Downloading and verifying model") {
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                Text("${(progress * 100).toInt()}%")
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            TextButton(onClick = { stopping = true; driver.cancel() }, enabled = !stopping && label != "Removing model") {
                Text("Stop")
            }
        }
        draft?.let { answer ->
            Text("Draft to review", style = MaterialTheme.typography.labelLarge)
            SelectionContainer { Text(answer) }
            TextButton(onClick = { clipboard.setText(AnnotatedString(answer)); message = "Draft copied." }) {
                Text("Copy draft")
            }
        }
        if (work == null) {
            Button(onClick = {
                message = null
                if (installed) {
                    draft = null
                    work = "Drafting on this iPhone"
                    driver.generate(OfflineFlowDrafts.prompt(source), { raw ->
                        val checked = OfflineFlowDrafts.validate(source, raw)
                        if (checked != null) draft = checked
                        else message = "Qwen returned details that could not be checked against your note. Try again or write the reply yourself."
                        finished()
                    }, failed)
                } else {
                    work = "Downloading and verifying model"
                    progress = 0f
                    driver.install({ progress = it }, { finished() }, failed)
                }
            }) { Text(if (installed) "Draft on this iPhone" else "Download Qwen 4") }
            if (hasDownload) {
                TextButton(onClick = { removeConfirmation = true }) { Text("Remove Qwen 4") }
            }
        }
        TextButton(onClick = onClose) { Text("Close") }
    }
    if (removeConfirmation) {
        AlertDialog(
            onDismissRequest = { removeConfirmation = false },
            title = { Text("Remove the Qwen 4 download?") },
            text = { Text("Download it again to make Qwen 4 drafts on this iPhone.") },
            confirmButton = {
                TextButton(onClick = {
                    removeConfirmation = false
                    work = "Removing model"
                    message = null
                    driver.remove({ finished() }, failed)
                }) { Text("Remove download") }
            },
            dismissButton = { TextButton(onClick = { removeConfirmation = false }) { Text("Keep model") } },
        )
    }
}
