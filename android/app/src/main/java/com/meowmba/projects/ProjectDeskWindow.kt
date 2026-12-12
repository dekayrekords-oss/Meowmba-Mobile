package com.meowmba.projects

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.meowmba.ui.desk.*
import com.example.meowmba.core.thermal.ThermalGovernor
import java.util.Calendar
import kotlinx.coroutines.delay

/** A temporary visit to Desk. Leaving the window changes neither the saved home nor the run. */
@Composable
internal fun ProjectDeskWindow(team: TeamActivity, close: () -> Unit) {
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        fun minuteOfDay() = Calendar.getInstance().let { it.get(Calendar.HOUR_OF_DAY) * 60 + it.get(Calendar.MINUTE) }
        var minute by remember { mutableIntStateOf(minuteOfDay()) }
        LaunchedEffect(Unit) { while (true) { delay(30_000); minute = minuteOfDay() } }
        val night = minute / 60 !in 6..18
        val desk = DeskState(clockHour = minute / 60, clockMinute = minute % 60, night = night,
            weatherLine = null, projectTitle = team.title, tallyDone = team.completed,
            tallyTotal = team.names.size + 2, projectStatus = team.stage, pinnedNote = emptyList(),
            monitorLines = emptyList(), sticky = listOf("Done", team.completed.toString() + " / " + (team.names.size + 2)),
            trayCount = 0, jarNote = null, lampOn = night).withTeam(team)
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = close) { Text("Back to project") }
                    Text(team.title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                DeskHabitat(desk, Modifier.fillMaxWidth().weight(1f), teamActivity = team,
                    thermalStatus = ThermalGovernor.currentStatus(), fpsTarget = 15, wanderEveryMs = 0L,
                    onTap = { if (it == DeskObject.PROJECT) close() },
                    activity = if (team.done) DeskCatActivity.IDLE else DeskCatActivity.THINKING)
                Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(team.stage, style = MaterialTheme.typography.titleSmall, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                    LinearProgressIndicator(progress = { team.completed.toFloat() / (team.names.size + 2) },
                        modifier = Modifier.fillMaxWidth())
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                        team.names.forEachIndexed { index, name ->
                            val state = when {
                                team.completed > index + 1 -> "done"
                                team.completed == index + 1 -> "working"
                                else -> "waiting"
                            }
                            Text((index + 1).toString() + " · " + name + " · " + state,
                                style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
    }
}
