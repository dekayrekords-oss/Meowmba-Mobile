package com.example.meowmba.ui.companion

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.meowmba.core.agent.ModelCatalog
import com.example.meowmba.core.config.PublicBuildPolicy
import com.example.meowmba.core.security.SecureStorageManager
import com.example.meowmba.ui.theme.Button
import com.example.meowmba.ui.theme.ModalBottomSheet
import com.example.meowmba.ui.theme.OutlinedButton

/** User-requested guidance, never an inferred confidence warning or AI reply. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BasicChatUpgradeGuide(
    storage: SecureStorageManager?,
    onOpenLocalModels: () -> Unit,
    onProviderSettingsSaved: () -> Unit,
    onModelSelected: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    // Reopening starts with choices. Keys and consent are owned by the existing
    // OptionalChatSettings form and are never placed in saved instance state.
    var openRouterSetup by remember { mutableStateOf(false) }
    val cloudAvailable = PublicBuildPolicy.optionalChatEnabled && storage != null
    val example = remember {
        ModelCatalog.options.firstOrNull { it.id == "qwen-1.5b" && it.runtime.canActivate }
    }
    BackHandler(openRouterSetup) { openRouterSetup = false }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        modifier = Modifier.testTag("basic_chat_upgrade_guide"),
    ) {
        Column(
            Modifier.fillMaxWidth().heightIn(max = (LocalConfiguration.current.screenHeightDp * .85f).dp)
                .verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(if (openRouterSetup) "OpenRouter setup" else "Get better answers",
                style = MaterialTheme.typography.headlineSmall)
            Text("Your current AI stays selected until you explicitly choose another one.",
                style = MaterialTheme.typography.bodyMedium)
            if (openRouterSetup) {
                TextButton(onClick = { openRouterSetup = false }) { Text("Back to choices") }
                // Reuse the explicit account/key/consent flow directly. The
                // generic development model cards fetch catalogs on entry.
                // This form does not send a request or select cloud on entry.
                OptionalChatSettings(storage, onProviderSettingsSaved, onModelSelected)
            } else {
                Text("The included AI is small and can give incomplete or incorrect answers. For more capable chat, review one of these optional choices.")
                Text("A better local model", style = MaterialTheme.typography.titleMedium)
                Text("After downloading, supported local chat runs on this phone without sending prompts to a cloud provider. Downloading needs internet and free storage.")
                example?.let {
                    Text("Catalog example: ${it.displayName} — ${it.approxSize} download; ${it.minRamGb} GB device RAM recommended.",
                        style = MaterialTheme.typography.bodySmall)
                }
                Text("Catalog RAM recommendations describe total device memory, not a measured free-RAM requirement. Available RAM changes, and a downloaded model may still fail to load. Review each model's format, size and license before installing.",
                    style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = onOpenLocalModels, modifier = Modifier.fillMaxWidth()) {
                    Text("Review local models")
                }
                Text("OpenRouter", style = MaterialTheme.typography.titleMedium)
                Text("Needs internet, an OpenRouter account and your API key. Your chat and included context leave this phone. Availability and rate limits apply; some models may charge your account.")
                OutlinedButton(onClick = { openRouterSetup = true }, enabled = cloudAvailable,
                    modifier = Modifier.fillMaxWidth()) { Text("Set up OpenRouter") }
                if (!cloudAvailable) Text("OpenRouter setup is unavailable in this build.",
                    style = MaterialTheme.typography.bodySmall)
            }
            Button(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text("Keep current AI") }
        }
    }
}
