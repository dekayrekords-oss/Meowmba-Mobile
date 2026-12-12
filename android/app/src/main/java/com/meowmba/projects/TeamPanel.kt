package com.meowmba.projects

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** A project owns its team. Only the brief and this run's model outputs are shared. */
@Composable
fun TeamPanel(
    coordinator: TeamCoordinator,
    id: String,
    title: String,
    initialBrief: String = "",
    extraServices: @Composable (() -> Unit)? = null
) {
    val book by coordinator.book.collectAsState()
    val active by coordinator.active.collectAsState()
    val error by coordinator.error.collectAsState()
    val unsaved by coordinator.unsaved.collectAsState()
    val saved = book.projects.firstOrNull { it.id == id }
    var draft by remember(id) { mutableStateOf<ProjectTeam?>(null) }
    // Read storage and model metadata on entry or a state transition, never once per typed character.
    val routes = remember(coordinator, id, draft != null, active, book, error) { coordinator.routes() }
    val device = routes.firstOrNull { it.local && it.unavailable == null } ?: routes.first { it.id == "device" }
    val team = saved ?: coordinator.newDraft(id, title, initialBrief, routes)
    val activity by coordinator.activity.collectAsState()
    val scene = activity?.takeIf { it.projectId == id }
    var watching by remember(id, scene?.projectId) { mutableStateOf(false) }
    if (watching && scene != null) {
        ProjectDeskWindow(scene) { watching = false }
    }
    var review by remember(id) { mutableStateOf<List<TeamRoute>?>(null) }
    var expanded by remember(id) { mutableStateOf(false) }
    val running = active == id
    val remote = team.members.mapNotNull { m -> routes.find { it.id == m.service && !it.local } }.distinct()
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Project team", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                TextButton(enabled = !running && !unsaved, onClick = { draft = team; coordinator.clearError() }) { Text("Edit team") }
            }
            Text(team.members.first().name + " delegates the brief, gathers each response and writes one final answer.",
                style = MaterialTheme.typography.bodyMedium)
            team.members.forEachIndexed { i, member ->
                val route = routes.find { it.id == member.service }
                val status = when {
                    running && team.turn == i -> "Working"
                    i == 0 -> "Lead"
                    team.answers.size > i -> "Returned"
                    running -> "Waiting"
                    else -> "Helper " + i
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(member.name, style = MaterialTheme.typography.titleSmall)
                        Text((route?.label ?: "Unavailable") + " · " + member.model,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    Text(status, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                }
            }
            if (team.brief.isNotBlank()) Text(team.brief, style = MaterialTheme.typography.bodyMedium)
            Text(when {
                team.members.any { m -> routes.none { it.id == m.service } } -> "Service missing. Review team setup."
                remote.isEmpty() -> "On this device only"
                else -> "Uses " + remote.joinToString { it.label }
            },
                color = MaterialTheme.colorScheme.secondary, style = MaterialTheme.typography.labelMedium)
            if (running || team.answers.isNotEmpty()) {
                LinearProgressIndicator(progress = { team.answers.size.toFloat() / (team.members.size + 1) }, modifier = Modifier.fillMaxWidth())
                Text(if (running) team.stage else team.phase, style = MaterialTheme.typography.titleSmall)
            }
            if (team.issue.isNotBlank()) Text(team.issue, color = MaterialTheme.colorScheme.error)
            if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            if (active != null && !running) Text("Another project team is running. Finish or stop it before starting this one.")
            if (team.finished) {
                Text("Final answer", style = MaterialTheme.typography.titleMedium)
                SelectionContainer { Text(team.answers.last()) }
            }
            if (team.answers.isNotEmpty()) {
                TextButton(onClick = { expanded = !expanded }) {
                    Text(if (expanded) "Hide individual steps" else "Review individual steps")
                }
                if (expanded) team.answers.forEachIndexed { i, text ->
                    if (i < team.members.size) {
                        Text(team.label(i), style = MaterialTheme.typography.titleSmall)
                        SelectionContainer { Text(text) }
                    }
                }
            }
            if (scene != null) Button(onClick = { watching = true }, modifier = Modifier.fillMaxWidth()) {
                Text("Watch on Desk")
            }
            if (unsaved) {
                Text("A team checkpoint is only in memory. Free some storage, then save before leaving the app.",
                    color = MaterialTheme.colorScheme.error)
                Button(onClick = { coordinator.retrySave() }, modifier = Modifier.fillMaxWidth()) { Text("Retry saving") }
            } else if (running) OutlinedButton(onClick = { coordinator.stop(id) }, modifier = Modifier.fillMaxWidth()) {
                Text("Stop team")
            } else if (team.finished || team.brief.isBlank()) {
                Button(onClick = { draft = team; coordinator.clearError() }, modifier = Modifier.fillMaxWidth()) {
                    Text(if (team.finished) "Edit brief for a new run" else "Set up delegation")
                }
            } else Button(enabled = active == null, modifier = Modifier.fillMaxWidth(), onClick = {
                if (coordinator.save(team)) {
                    val options = coordinator.routes()
                    val destinations = options.filter { r -> !r.local && team.members.any { it.service == r.id } }
                    if (destinations.isEmpty()) coordinator.start(id) else review = destinations
                }
            }) { Text(if (team.phase == "Paused") "Resume unfinished step" else "Delegate work") }
            if (!running) extraServices?.invoke()
        }
    }
    review?.let { approved ->
        AlertDialog(onDismissRequest = { review = null }, title = { Text("Send project text?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("The project brief, assignments and helper answers may leave this phone. Your services may charge for calls. No files or chat history are attached.")
                    team.members.forEach { m ->
                        approved.find { it.id == m.service }?.let {
                            Text(m.name + " · " + it.label + " · " + m.model)
                        }
                    }
                    Text("One call per helper and two lead calls for a full run. Retrying an interrupted call can incur another charge.")
                }
            },
            confirmButton = { Button(onClick = { review = null; coordinator.start(id, approved) }) { Text("Allow this run") } },
            dismissButton = { TextButton(onClick = { review = null }) { Text("Cancel") } })
    }
    draft?.let { edit ->
        val valid = runCatching { edit.validate() }.isSuccess && edit.members.all { it.model.isNotBlank() }
        AlertDialog(onDismissRequest = { draft = null }, title = { Text("Set up your team") },
            text = {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Choose a service and model for each agent. The team shares this brief, assignments and reports. Local never switches to a remote service.")
                    OutlinedTextField(edit.brief, { draft = edit.copy(brief = it.take(1600)) },
                        label = { Text("What should the team do?") }, minLines = 3, maxLines = 6, modifier = Modifier.fillMaxWidth())
                    edit.members.forEachIndexed { i, m ->
                        fun update(next: Teammate) {
                            draft = edit.copy(members = edit.members.toMutableList().also { it[i] = next })
                        }
                        HorizontalDivider()
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(if (i == 0) "Lead model" else "Helper " + i, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                            if (i > 0 && edit.members.size > 2) TextButton(onClick = {
                                draft = edit.copy(members = edit.members.filterIndexed { j, _ -> i != j })
                            }) { Text("Remove") }
                        }
                        OutlinedTextField(m.name, { update(m.copy(name = it.take(30))) }, singleLine = true,
                            label = { Text("Agent name") }, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(m.role, { update(m.copy(role = it.take(180))) },
                            label = { Text("Responsibility") }, modifier = Modifier.fillMaxWidth())
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            routes.forEach { service ->
                                FilterChip(selected = m.service == service.id, onClick = { update(service.select(m)) },
                                    label = { Text(service.label) })
                            }
                        }
                        val route = routes.find { it.id == m.service }
                        if (route?.editable == true) OutlinedTextField(m.model, { update(m.copy(model = it.trim().take(128))) },
                            singleLine = true, label = { Text("Model ID") }, modifier = Modifier.fillMaxWidth())
                        else Text(m.model, style = MaterialTheme.typography.bodyMedium)
                        if (route == null || route.unavailable != null || (!route.editable && m.model != route.defaultModel)) {
                            Text(route?.unavailable ?: "Service or model changed. Choose it again.", color = MaterialTheme.colorScheme.error)
                        }
                    }
                    if (edit.members.size < 5) OutlinedButton(onClick = {
                        val name = (1..6).map { "Helper " + it }.first { candidate -> edit.members.none { it.name == candidate } }
                        draft = edit.copy(members = edit.members + device.select(Teammate(name, "Review the proposed solution")))
                    }) { Text("Add helper") }
                    Text("Manage local models in AI & models. " + (if (extraServices != null) "Connect providers in Project services." else "Connect providers in model settings.") + " One team member runs at a time.")
                    if (!valid) Text("Use distinct names and fill in each responsibility and model.", color = MaterialTheme.colorScheme.error)
                    if (team.answers.isNotEmpty() && edit != team) Text("Saving changes replaces the current run and its results.", color = MaterialTheme.colorScheme.error)
                    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = { Button(enabled = valid, onClick = { if (coordinator.save(edit)) draft = null }) { Text("Save team") } },
            dismissButton = { TextButton(onClick = { draft = null }) { Text("Cancel") } })
    }
}
