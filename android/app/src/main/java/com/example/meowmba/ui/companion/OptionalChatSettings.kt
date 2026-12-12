package com.example.meowmba.ui.companion

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.meowmba.core.config.PublicBuildPolicy
import com.example.meowmba.core.security.SecureStorageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** User-entered credentials only; selecting a provider never turns on tool integrations. */
@Composable
internal fun OptionalChatSettings(storage: SecureStorageManager?, onSaved: () -> Unit, onSelected: (String) -> Unit) {
    if (!PublicBuildPolicy.optionalChatEnabled || storage == null) return
    var provider by remember { mutableStateOf("openrouter") }
    var key by remember { mutableStateOf("") } // Never save secrets in instance state.
    var model by remember(provider) { mutableStateOf((if (storage.hasChatConsent(provider)) storage.getModelName(provider) else null) ?: if (provider == "openrouter") "openrouter/free" else "") }
    var endpoint by remember(provider) { mutableStateOf(storage.getEndpoint(provider) ?: when (provider) {
        "openrouter" -> "https://openrouter.ai/api/v1"
        "openai" -> "https://api.openai.com/v1"
        "anthropic" -> "https://api.anthropic.com/v1"
        else -> ""
    }) }
    var consent by remember(provider) { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val uri = LocalUriHandler.current
    Text("Optional cloud chat", style = MaterialTheme.typography.titleLarge)
    Text("Keep offline chat, download a stronger local model, or configure several cloud providers. Only the selected AI answers your chat.")
    Text("OpenRouter's free router requires an OpenRouter account and API key. Availability and rate limits apply. Other providers and model IDs may charge your account.")
    if (provider == "openrouter") {
        Text("1. Create an OpenRouter account and API key. 2. Paste the key below. 3. Keep openrouter/free for free models. 4. Read the consent, then Save & use. 5. Open Chat and send a short message.")
        TextButton(onClick = { runCatching { uri.openUri("https://openrouter.ai/settings/keys") } }) { Text("Open OpenRouter key setup") }
    }
    Box {
        OutlinedButton(onClick = { menu = true }) { Text(PublicBuildPolicy.chatLabels.getValue(provider)) }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            PublicBuildPolicy.chatLabels.forEach { (id, label) ->
                DropdownMenuItem(text = { Text(label) }, onClick = { provider = id; key = ""; message = null; menu = false })
            }
        }
    }
    OutlinedTextField(value = key, onValueChange = { key = it }, label = { Text("API key") }, visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false), singleLine = true, modifier = Modifier.fillMaxWidth())
    OutlinedTextField(value = model, onValueChange = { model = it }, label = { Text("Model ID") }, keyboardOptions = KeyboardOptions(autoCorrectEnabled = false), singleLine = true, modifier = Modifier.fillMaxWidth())
    if (provider == "custom") OutlinedTextField(value = endpoint, onValueChange = { endpoint = it }, label = { Text("HTTPS OpenAI-compatible base URL") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false), singleLine = true, modifier = Modifier.fillMaxWidth())
    Row {
        Checkbox(checked = consent, onCheckedChange = { consent = it })
        Text("I choose to send chat messages and their included context to this provider. My key stays encrypted on this phone; the provider's privacy terms and possible charges apply.", modifier = Modifier.padding(top = 10.dp))
    }
    Button(enabled = consent && key.isNotBlank() && model.isNotBlank() && !busy, onClick = {
        // Freeze exactly the provider/key/terms the user approved before dispatching IO.
        val chosenProvider = provider
        val chosenKey = key
        val chosenModel = model
        val chosenEndpoint = endpoint
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { storage.configureOptionalChat(chosenProvider, chosenKey, chosenModel, chosenEndpoint) } }
            busy = false
            result.fold(onSuccess = { key = ""; consent = false; onSaved(); message = "Saved and selected. Send a short message in Chat to check access. No paid fallback is enabled." },
                onFailure = { message = it.message ?: "Could not save this provider." })
        }
    }) { Text(if (busy) "Saving…" else "Save & use this AI") }
    PublicBuildPolicy.chatLabels.forEach { (id, label) ->
        if (storage.hasChatConsent(id)) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { onSelected(label) }) { Text("Use ${label.substringBefore(" (")}") }
            TextButton(onClick = { storage.disableOptionalChat(id); onSaved(); message = "${label.substringBefore(" (")} disabled. Choose offline chat anytime." }) { Text("Disable") }
        }
    }
    message?.let { Text(it) }
    CloudBudgetAndRoutingCard(storage, onSaved)
}
