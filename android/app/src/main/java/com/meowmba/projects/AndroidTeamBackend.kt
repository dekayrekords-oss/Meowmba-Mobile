package com.meowmba.projects

import android.util.AtomicFile
import com.example.meowmba.core.agent.LiteRtProvider
import com.example.meowmba.core.agent.MediaPipeProvider
import com.example.meowmba.core.agent.ModelResponse
import com.example.meowmba.core.agent.ProviderModels
import com.example.meowmba.core.agent.RemoteModelProvider
import com.example.meowmba.core.config.PublicBuildPolicy
import com.example.meowmba.core.prepared.OfflineQwen4Model
import com.example.meowmba.core.prepared.Qwen4Chat
import com.example.meowmba.core.security.SecureStorageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URI
import java.util.UUID

internal class AndroidTeamBackend(
    private val storage: SecureStorageManager?,
    private val localPath: () -> String,
    private val localBusy: () -> Boolean,
    private val onUsage: (Long, Long) -> Unit,
    private val overBudget: () -> Boolean
) : TeamBackend {
    private val context get() = checkNotNull(storage).context.applicationContext
    private fun file() = AtomicFile(File(context.noBackupFilesDir, "meow-project-teams-v1.json"))
    override fun load(): String? {
        val f = file()
        return try { f.readFully().decodeToString() }
        catch (e: java.io.FileNotFoundException) { if (f.baseFile.exists()) throw e else null }
    }
    override fun store(data: String) {
        val f = file()
        val output = f.startWrite()
        try {
            output.write(data.encodeToByteArray())
            f.finishWrite(output)
        } catch (e: Exception) { f.failWrite(output); throw e }
        // AtomicFile may log a rename failure without throwing. Never advance
        // a team on a stale disk checkpoint.
        check(f.readFully().decodeToString() == data)
    }

    private fun endpoint(id: String, s: SecureStorageManager): String {
        val value = s.getEndpoint(id).orEmpty()
        return if (id == "openrouter") value.ifBlank { "https://openrouter.ai/api" }
            else ProviderModels.base(id, value)
    }
    private val services = mapOf("openrouter" to "OpenRouter", "openai" to "OpenAI",
        "anthropic" to "Claude", "opencode" to "OpenCode Zen", "custom" to "Custom API")
    private fun qwenReady() = storage != null && Qwen4Chat.enabled(context) &&
        OfflineQwen4Model.isSupported(context) && OfflineQwen4Model.isInstalled(context)
    override fun routes(): List<TeamRoute> = buildList {
        val qwen = qwenReady()
        val local = localPath().takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile && it.length() > 0 }
        add(TeamRoute("device", "On device", local?.name ?: "Installed model", true,
            unavailable = if (local == null) "Select a verified local model in AI & models." else null))
        if (qwen) add(TeamRoute("qwen4", "Local Qwen 4", "Qwen 4", true))
        val s = storage ?: return@buildList
        services.forEach { (id, name) ->
            val key = s.getApiKey(id)?.takeIf { it.isNotBlank() } ?: return@forEach
            val base = runCatching { endpoint(id, s) }.getOrNull() ?: return@forEach
            val uri = runCatching { URI(base) }.getOrNull() ?: return@forEach
            if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.userInfo != null ||
                uri.query != null || uri.fragment != null) return@forEach
            val model = s.getModelName(id).orEmpty().ifBlank {
                when (id) { "openai" -> "gpt-4o-mini"; "opencode" -> "big-pickle"; else -> "" }
            }
            if (!PublicBuildPolicy.integrationsEnabled &&
                !PublicBuildPolicy.optionalChatConfigured(id, s.hasChatConsent(id), key, model, base)) return@forEach
            add(TeamRoute(id, name + " · " + uri.authority, model, false))
        }
    }

    override suspend fun ask(member: Teammate, prompt: String): String {
        val route = routes().singleOrNull { it.id == member.service } ?: throw TeamProblem("Service unavailable. Review this agent.")
        route.unavailable?.let { throw TeamProblem(it) }
        if (route.local && localBusy()) throw TeamProblem("Local AI is in use. Resume after chat or voice finishes.")
        val response = when (val id = member.service) {
            "qwen4" -> {
                if (!qwenReady() || member.model != "Qwen 4") throw TeamProblem("Check your local Qwen 4 installation.")
                Qwen4Chat.stream(context, "team-" + UUID.randomUUID(), prompt, Qwen4Chat.Depth.HARD).last()
            }
            "device" -> {
                val path = localPath()
                if (path.isBlank() || File(path).name != member.model || !File(path).isFile)
                    throw TeamProblem("The selected local model changed. Select it again.")
                // Use the existing runtime's admission/lease controls. Never route a local request through OmniRoute.
                if (path.endsWith(".litertlm", true)) LiteRtProvider(context, path).generate(prompt)
                else MediaPipeProvider(context, path).generate(prompt)
            }
            else -> {
                val s = checkNotNull(storage)
                val name = services[id] ?: throw TeamProblem("Unknown service.")
                val key = s.getApiKey(id)?.takeIf { it.isNotBlank() } ?: throw TeamProblem("Reconnect " + name + ".")
                val base = endpoint(id, s)
                if (!PublicBuildPolicy.integrationsEnabled &&
                    !PublicBuildPolicy.optionalChatConfigured(id, s.hasChatConsent(id), key, member.model, base))
                    throw TeamProblem("Enable this provider in model settings first.")
                if (overBudget()) throw TeamProblem("Your cloud budget has been reached.")
                val style = if (id == "anthropic" || (id == "custom" && s.getPreference("custom_api_format") == "anthropic"))
                    RemoteModelProvider.ApiStyle.ANTHROPIC else RemoteModelProvider.ApiStyle.OPENAI_COMPATIBLE
                RemoteModelProvider(name, base, key, member.model, style, onUsage = onUsage,
                    budgetExceeded = overBudget).use { it.generate(prompt) }
            }
        }
        return (response as? ModelResponse.Complete)?.text
            ?: throw TeamProblem("No complete reply from " + route.label + ". Check its setup, model and availability.")
    }
}
