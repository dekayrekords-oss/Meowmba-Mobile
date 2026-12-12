package com.example.meowmba.core.config

import com.example.meowmba.BuildConfig
import com.example.meowmba.core.agent.BasicChatPolicy
import com.example.meowmba.core.agent.tools.ToolDefinition
import com.example.meowmba.core.agent.tools.ToolEnvironment

/** All public users have the same compiled boundary, including restored installations.
 * Stored credentials alone cannot enable public adapters. Optional chat requires a new explicit opt-in; automation remains blocked. */
object PublicBuildPolicy {
    const val UNAVAILABLE = "This connection is unavailable in the Play edition. Use the included offline chat and local features."
    val integrationsEnabled: Boolean get() = BuildConfig.EXTERNAL_INTEGRATIONS_ENABLED
    val optionalChatEnabled: Boolean get() = BuildConfig.OPTIONAL_CLOUD_CHAT_ENABLED
    val chatLabels = mapOf("openrouter" to "OpenRouter (Cloud)", "openai" to "OpenAI (Cloud)",
        "anthropic" to "Claude (Cloud)", "custom" to "Custom API (Cloud)")
    fun chatProvider(label: String?): String? = chatLabels.entries.firstOrNull { it.value == label }?.key
    fun allowsChatEndpoint(provider: String, endpoint: String): Boolean {
        if (provider !in chatLabels || !optionalChatEnabled) return false
        val uri = runCatching { java.net.URI(endpoint.trim()) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false
        if (uri.scheme != "https" || uri.userInfo != null || uri.fragment != null || uri.query != null || uri.port !in setOf(-1, 443)) return false
        return when (provider) {
            "openrouter" -> host == "openrouter.ai" && uri.path.trimEnd('/') in setOf("/api", "/api/v1")
            "openai" -> host == "api.openai.com" && uri.path.trimEnd('/') in setOf("", "/v1")
            "anthropic" -> host == "api.anthropic.com" && uri.path.trimEnd('/') in setOf("", "/v1")
            else -> host.contains('.') && host != "localhost" && !host.endsWith(".local") &&
                !host.matches(Regex("[0-9.]+")) && !host.contains(':')
        }
    }
    fun optionalChatConfigured(provider: String?, consent: Boolean, key: String?, model: String?, endpoint: String?): Boolean =
        provider != null && consent && !key.isNullOrBlank() && !model.isNullOrBlank() &&
            endpoint != null && allowsChatEndpoint(provider, endpoint)

    fun requireChatProvider(name: String, endpoint: String, key: String?) {
        if (integrationsEnabled) return
        val id = mapOf("OpenRouter" to "openrouter", "OpenAI" to "openai", "Claude" to "anthropic", "Custom API" to "custom")[name]
        check(id != null && allowsChatEndpoint(id, endpoint) && !key.isNullOrBlank()) { UNAVAILABLE }
    }

    fun requireIntegrations() { check(integrationsEnabled) { UNAVAILABLE } }

    private val restrictedPrefixes = listOf("desktop.", "logic.", "blender.", "ssh.", "server.",
        "opencode.", "external.", "live.", "glasses.", "spotify.", "home.", "mcp.")
    private val publicNetworkTools = setOf("web.search", "web.fetch", "weather.get", "nav.find_places", "github.repos", "media.generate_image")
    fun allowsTool(definition: ToolDefinition, integrations: Boolean = integrationsEnabled): Boolean = integrations ||
        (restrictedPrefixes.none(definition.id::startsWith) && definition.id !in setOf("media.generate_audio", "media.generate_video") &&
            (definition.environments.none { it in setOf(ToolEnvironment.DESKTOP, ToolEnvironment.SERVER, ToolEnvironment.CLOUD) } || definition.id in publicNetworkTools))

    fun modelSelection(value: String?, chatConsent: Boolean = false): String = if (integrationsEnabled || (optionalChatEnabled && chatConsent && chatProvider(value) != null) || value == "On-device (Local)" || value == BasicChatPolicy.LABEL)
        value ?: BasicChatPolicy.LABEL else BasicChatPolicy.LABEL

    private val remotePreferences = setOf("hermes_agent_url", "image_server_url", "music_server_url", "video_server_url", "mem0_server_url",
        "malecns_server_selection_v1", "opencode_computer_session", "agentic_model_base_url", "agentic_model_api_key_ref")
    fun preference(key: String, value: String?, chatConsent: Boolean = false): String? {
        if (integrationsEnabled) return value
        return when {
            key == "selected_model" -> modelSelection(value, chatConsent)
            key == "default_brain" -> "local"
            key == "asr_backend" && value in setOf("openai_cloud", "gemini_cloud") -> com.example.meowmba.core.audio.AsrBackend.DEFAULT.id
            key == "neural_substrate" && value == "MALECNS_REMOTE" -> "RATE"
            key in remotePreferences -> null
            else -> value
        }
    }
}
