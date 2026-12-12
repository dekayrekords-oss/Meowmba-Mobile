package com.example.meowmba.ui.companion

/** Persisted route keys survive display-label changes; unknown keys never execute an action. */
internal object CompanionToolRoutes {
    val keys = setOf("Settings", "Flow", "Desk", "Show avatar", "Computer", "LLM", "Brain",
        "Privacy", "Memory", "Vending", "Files", "Auto", "Weather", "Background", "Avatar",
        "Agents", "Projects", "Tools", "Notes", "Robot", "Cozmo", "Chat", "Apps", "Browser")

    fun canonical(key: String): String? = when (key) {
        "Hardware" -> "LLM"
        "NAV" -> "Auto"
        "LOOI" -> "Robot"
        else -> key.takeIf(keys::contains)
    }
}
