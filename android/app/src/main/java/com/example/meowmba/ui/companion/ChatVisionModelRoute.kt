package com.example.meowmba.ui.companion

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.example.meowmba.core.agent.*
import com.example.meowmba.core.agent.bundles.*
import com.example.meowmba.core.attach.ChatImageHandoff

/** Selection precedes reading the URI. A smaller image model is an explicit
 * local choice until its quality/memory profile is reviewed; never text/cloud. */
@Composable
internal fun ChatVisionModelRoute(ticket: ChatImageHandoff.Ticket, onDismiss: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val prefs = remember(context) { context.getSharedPreferences("local_ai_hardware_v1", Context.MODE_PRIVATE) }
    var chosen by remember(ticket.id) { mutableStateOf((prefs.getString("explicit_vision_bundle", null)
        ?: prefs.getString("automatic_vision_bundle", null))?.let(Lfm3BundleRegistry::byId)) }
    var showModels by remember { mutableStateOf(false) }
    var installationEpoch by remember { mutableStateOf(0) }
    var choosingAgain by remember { mutableStateOf(false) }
    val (sample, _) = rememberLocalRamSnapshot()
    val system = sample?.system
    val memory = system?.let { HardwareModelPolicy.Memory(rememberedHardwareTotal(context, it.totalBytes),
        it.availableBytes, it.lowMemory, it.thresholdBytes) }
    val automatic = memory?.let { LocalAiModelCatalog.recommend(it, HardwareModelPolicy.Capability.VISION).recommended }
    val autoSpec = automatic?.id?.let(Lfm3BundleRegistry::byId)
    val selected = if (choosingAgain) null else chosen ?: autoSpec
    if (showModels) {
        Lfm3BundlesDialog(onUseBasic = null, onDismiss = { showModels = false; installationEpoch++ })
        return
    }
    if (selected != null && Lfm3Capability.VISION_INPUT in selected.capabilities && Lfm3QaChat.store(context).modelFileFor(selected).isFile) {
        Lfm3MediaDialog(selected, initialImage = ticket,
            onChooseAnotherModel = { chosen = null; choosingAgain = true }, onDismiss = onDismiss)
        return
    }
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text("Choose local vision") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("The image has not been sent to a model. Your text AI stays selected.")
            system?.let { Text("Total ${it.totalBytes / 1048576} MiB · available estimate ${it.availableBytes / 1048576} MiB") }
            Text("Automatic selection uses only validated fitting profiles. Smaller candidates remain experimental until image quality and Android peak RAM pass.", style = MaterialTheme.typography.bodySmall)
            listOf(Lfm3BundleRegistry.SMOL_VISION, Lfm3BundleRegistry.VISION, Lfm3BundleRegistry.OMNI).forEach { spec ->
                val present = remember(spec.id, installationEpoch) { Lfm3QaChat.store(context).modelFileFor(spec).isFile }
                OutlinedButton(onClick = {
                    // This is the user's explicit local selection, not an
                    // inference-derived provider switch. Run still needs consent.
                    prefs.edit().putString("explicit_vision_bundle", spec.id).apply(); chosen = spec; choosingAgain = false
                }, enabled = present, modifier = Modifier.fillMaxWidth()) {
                    Text("${spec.label}${if (present) "" else " · install in Models"}")
                }
                Text("${spec.totalBytes / 1048576} MiB files · provisional ${Lfm3MediaMemoryPolicy.coldFreeBytes(spec) / 1048576} MiB available requirement. Not automatic-ready.", style = MaterialTheme.typography.labelSmall)
            }
            Text("File presence is not an integrity verdict. Every complete bundle is verified again before loading. No text-only or cloud fallback receives these pixels.", style = MaterialTheme.typography.bodySmall)
        } },
        confirmButton = { TextButton(onClick = { showModels = true }) { Text("Install or review models") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel image") } })
}
