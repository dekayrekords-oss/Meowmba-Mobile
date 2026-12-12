package com.meowmba.projects

import com.meowmba.shared.agent.*
import com.meowmba.shared.bridge.DesktopBridge
import com.meowmba.shared.core.DefaultTextStorage
import com.meowmba.shared.core.flow.OfflineFlowDrafts
import com.meowmba.shared.settings.*
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal val projectServices = ProviderPresets.ALL.filter { it.label in setOf("OpenAI", "OpenRouter", "Anthropic") }
internal fun keyName(label: String) = "project-team-v1-" + label.lowercase()

internal class PhoneTeamBackend(
    private val configured: () -> ProviderConfig,
    private val localBusy: () -> Boolean,
) : TeamBackend {
    private val file = "project-teams-v1.json"
    override fun load() = DefaultTextStorage.readText(file)
    override fun store(data: String) = DefaultTextStorage.writeTextAtomic(file, data)
    private fun savedRemote() = configured().takeIf {
        it.kind != ProviderKind.ON_DEVICE && it.isConfigured && it.baseUrl.startsWith("https://") &&
            it.host.isNotBlank() && it.baseUrl.none { c -> c in "@#?" || c.isWhitespace() }
    }

    override fun routes() = buildList {
        add(TeamRoute("device", "On iPhone", OnDeviceModel.NAME, true,
            unavailable = if (OnDeviceModel.driver?.isInstalled() == true) null else "Install this model in AI & models."))
        if (OfflineFlowDrafts.driver?.isInstalled() == true) add(TeamRoute("qwen4", "Local Qwen 4", "Qwen 4", true))
        savedRemote()?.let { add(TeamRoute("configured", "Configured · " + it.host, it.model, false)) }
        for (preset in projectServices) {
            add(TeamRoute(preset.label, preset.label, preset.modelHint, false,
                unavailable = if (DesktopBridge.secrets?.readSecret(keyName(preset.label)).isNullOrBlank())
                    "Connect " + preset.label + " in Project services first." else null))
        }
    }

    override suspend fun ask(member: Teammate, prompt: String): String {
        val route = routes().singleOrNull { it.id == member.service }
            ?: throw TeamProblem("The selected service changed. Review this team's models.")
        if (route.local && localBusy()) throw TeamProblem("Finish the current chat or call, then resume this step.")
        if (member.service == "qwen4") {
            val driver = OfflineFlowDrafts.driver?.takeIf { it.isInstalled() }
                ?: throw TeamProblem("Install Qwen 4 in local model settings first.")
            return suspendCancellableCoroutine { reply ->
                driver.generate(prompt,
                    { if (reply.isActive) reply.resume(it) },
                    { if (reply.isActive) reply.resumeWithException(TeamProblem("Local Qwen 4 is busy or unavailable.")) })
                // The native driver is shared with Flow. Do not cancel a different consumer's job.
            }
        }
        val provider = when (val id = member.service) {
            "device" -> {
                if (member.model != OnDeviceModel.NAME || OnDeviceModel.driver?.isInstalled() != true)
                    throw TeamProblem("Install and select this iPhone model in AI & models.")
                OnDeviceProvider()
            }
            "configured" -> AssistantEngine.providerFor((savedRemote()
                ?: throw TeamProblem("Review the configured HTTPS service.")).copy(model = member.model))
            else -> {
                val preset = projectServices.singleOrNull { it.label == id }
                    ?: throw TeamProblem("This service is unavailable.")
                val key = DesktopBridge.secrets?.readSecret(keyName(id))?.takeIf { it.isNotBlank() }
                    ?: throw TeamProblem("Add the " + id + " key in Project services first.")
                AssistantEngine.providerFor(ProviderConfig(kind = preset.kind, baseUrl = preset.baseUrl,
                    apiKey = key, model = member.model))
            }
        }
        try {
            return (provider.generate(prompt) as? ModelResponse.Complete)?.text
                ?: throw TeamProblem("No complete reply from " + route.label + ". Check model and availability.")
        } finally {
            (provider as? RemoteModelProvider)?.close()
        }
    }
}
