package com.example.meowmba.core.agent.runtime

import com.example.meowmba.core.agent.tools.ToolRegistry

/**
 * The small action surface available while the public Basic chat provider is
 * selected.  Keeping this gate separate from [AgentRouter] prevents a chat
 * provider from accidentally gaining the full agent/tool surface.
 */
object PublicCommandRouter {
    sealed class Decision {
        data class Action(val intent: AgentRouter.AgentIntent) : Decision()
        data class Unavailable(val explanation: String) : Decision()
        data object Conversation : Decision()
    }

    private val allowedTools = setOf(
        "phone.launch_app",
        "phone.list_apps",
        "phone.open_url",
        "phone.open_settings",
        "phone.media_control",
    )

    fun allows(intent: AgentRouter.AgentIntent): Boolean = intent.toolId in allowedTools

    fun actionRegistry(full: ToolRegistry): ToolRegistry = ToolRegistry().also { filtered ->
        allowedTools.mapNotNull(full::byId).forEach(filtered::register)
    }

    fun mayUseActionModel(text: String): Boolean {
        val candidate = AgentRouter.stripAddress(text).trim().lowercase()
            .replace(Regex("\\s+"), " ")
            .replace(Regex("^[, ]*(?:please|can you|could you|would you)\\s+"), "")
        if (candidate.isBlank() || candidate.contains("?") ||
            Regex("\\b(?:it|that|this|there|same)\\b").containsMatchIn(candidate)) return false
        if (Regex("\\b(?:and|then|after|before|while|also)\\b|[,;]").containsMatchIn(candidate)) return false
        if (Regex("\\b(?:what|why|how|where|whether|can do)\\b").containsMatchIn(candidate)) return false
        return Regex("^(?:open|launch|start|pause|resume|play|stop|skip|next|previous|mute|unmute)(?:\\s|$)").containsMatchIn(candidate) ||
            Regex("^(?:list|show) (?:the )?(?:installed )?(?:apps|applications|settings)$").matches(candidate)
    }

    fun route(text: String): Decision {
        val intent = AgentRouter.route(text) ?: return Decision.Conversation
        if (allows(intent)) return Decision.Action(intent)
        if (intent.toolId == "phone.run_goal" || intent.toolId.startsWith("computer.") ||
            intent.toolId.startsWith("desktop.") || intent.toolId.startsWith("logic.")) {
            return Decision.Unavailable(
                "I can open an app, but this Play version cannot tap or search inside other apps for you."
            )
        }
        return Decision.Conversation
    }
}
