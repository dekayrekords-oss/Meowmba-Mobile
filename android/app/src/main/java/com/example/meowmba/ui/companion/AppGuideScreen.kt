package com.example.meowmba.ui.companion

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.meowmba.core.agent.AppGuide

@Composable
internal fun AppGuideScreen(topic: AppGuide.Topic, stage: Int, onAction: (String) -> Unit, onNext: () -> Unit, onPause: () -> Unit, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    val step = AppGuide.content(topic)
    key(topic) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background, contentColor = MaterialTheme.colorScheme.onBackground) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()
                .verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text("Guide", style = MaterialTheme.typography.labelLarge)
                Text(step.title, style = MaterialTheme.typography.headlineMedium)
                Text(step.message, style = MaterialTheme.typography.bodyLarge)
                step.actions.forEach { action ->
                    OutlinedButton(onClick = { onAction(action) }, modifier = Modifier.fillMaxWidth()) {
                        Text(if (action.startsWith("Use ") || action.startsWith("Download ")) action else "Open $action")
                    }
                }
                if (stage < AppGuide.sequence.size && AppGuide.sequence[stage] == topic) {
                    Text("Setup ${stage + 1} of ${AppGuide.sequence.size}. You can configure several AI options, skip a step, and return later.")
                    Button(onClick = onNext, modifier = Modifier.fillMaxWidth()) {
                        Text(if (stage == AppGuide.sequence.lastIndex) "Finish introduction" else "Continue / skip this step")
                    }
                }
                TextButton(onClick = onPause) { Text("Pause setup hints") }
                TextButton(onClick = onClose) { Text("Back to app") }
            }
        }
    }
}
