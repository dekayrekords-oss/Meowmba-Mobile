package com.meowmba.projects

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.meowmba.shared.bridge.DesktopBridge

@Composable
internal fun ProjectsScene(teams: TeamCoordinator, back: () -> Unit) {
    val book by teams.book.collectAsState()
    val error by teams.error.collectAsState()
    val active by teams.active.collectAsState()
    var chosen by remember { mutableStateOf(teams.activity.value?.projectId) }
    var title by remember { mutableStateOf("") }
    var deleting by remember { mutableStateOf(false) }
    val selected = book.projects.firstOrNull { it.id == chosen }
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { if (selected != null) chosen = null else back() }) { Text("Back") }
                Text(selected?.title ?: "Projects", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            }
            key(selected?.id) {
                LazyColumn(Modifier.fillMaxSize().imePadding(), verticalArrangement = Arrangement.spacedBy(14.dp),
                    contentPadding = PaddingValues(vertical = 12.dp)) {
                    if (selected == null) {
                        item {
                            Text("Create a project and give each Meow agent its own job and model.")
                            OutlinedTextField(title, { title = it.take(100) }, singleLine = true,
                                label = { Text("Project name") }, modifier = Modifier.fillMaxWidth())
                            Button(enabled = title.isNotBlank(), onClick = {
                                teams.create(title)?.let { chosen = it; title = "" }
                            }, modifier = Modifier.fillMaxWidth()) { Text("New project") }
                            if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
                        }
                        items(book.projects, key = { it.id }) { project ->
                            OutlinedCard(onClick = { chosen = project.id }, modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(16.dp)) {
                                    Text(project.title, style = MaterialTheme.typography.titleMedium)
                                    Text(project.phase + " · " + project.members.size + " agents")
                                }
                            }
                        }
                    } else {
                        item { TeamPanel(teams, selected.id, selected.title) { ServiceSettings(active != null) } }
                        item { TextButton(enabled = active != selected.id, onClick = { deleting = true }) { Text("Delete project") } }
                    }
                }
            }
        }
    }
    if (deleting && selected != null) AlertDialog(onDismissRequest = { deleting = false },
        title = { Text("Delete this project?") },
        text = { Text("This removes its brief, team and saved answers from this iPhone.") },
        confirmButton = { TextButton(onClick = {
            deleting = false
            if (teams.remove(selected.id)) chosen = null
        }) { Text("Delete") } },
        dismissButton = { TextButton(onClick = { deleting = false }) { Text("Cancel") } })
}

@Composable
private fun ServiceSettings(busy: Boolean) {
    var open by remember { mutableStateOf(false) }
    var label by remember { mutableStateOf(projectServices.first().label) }
    var key by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    TextButton(enabled = !busy, onClick = { open = true }) { Text("Project services") }
    fun close() { key = ""; note = ""; open = false }
    if (open) AlertDialog(onDismissRequest = { close() }, title = { Text("Project services") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("These keys are shared across projects on this iPhone and kept in Keychain. Chat settings stay separate.")
                projectServices.forEach { p ->
                    FilterChip(selected = p.label == label, onClick = { label = p.label; key = ""; note = "" },
                        label = { Text(p.label) })
                }
                val vault = DesktopBridge.secrets
                val connected = remember(label, note) { !vault?.readSecret(keyName(label)).isNullOrBlank() }
                Text(if (connected) "Key saved" else "No project key saved")
                OutlinedTextField(key, { key = it.trim() }, label = { Text("API key") },
                    singleLine = true, visualTransformation = PasswordVisualTransformation())
                if (connected) TextButton(onClick = {
                    vault?.deleteSecret(keyName(label))
                    key = ""
                    note = if (vault?.readSecret(keyName(label)) == null) "Key removed" else "Could not remove key"
                }) { Text("Remove saved key") }
                Text(note)
            }
        },
        confirmButton = { Button(enabled = key.isNotBlank() && !busy, onClick = {
            val vault = DesktopBridge.secrets
            vault?.writeSecret(keyName(label), key)
            note = if (vault?.readSecret(keyName(label)) == key) "Saved in Keychain" else "Keychain unavailable"
            key = ""
        }) { Text("Save key") } },
        dismissButton = { TextButton(onClick = { close() }) { Text("Done") } })
}
