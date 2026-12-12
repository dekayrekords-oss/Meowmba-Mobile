package com.example.meowmba.core.agent

/** The parts of the phone a question is about. Apps are only read when asked for. */
enum class DeviceTopic { MEMORY, STORAGE, POWER, SETTINGS, APPS, DEVICE }

/**
 * Recognises questions about this phone, so they get live readings rather than a guess.
 * Only question-shaped text counts: "set brightness to 50" stays a command, and "what is
 * the volume of a sphere" stays general knowledge.
 */
object DeviceQuestionParser {
    private val OVERVIEW_TOPICS = setOf(DeviceTopic.MEMORY, DeviceTopic.STORAGE, DeviceTopic.POWER, DeviceTopic.DEVICE)
    private val QUESTION = Regex(
        "^(hey \\w+ )?(please )?((can|could|would|will) you )?" +
            "(how|hows|how's|what|whats|what's|which|is|are|am|do|does|check|show|tell|give|read|report|list)\\b",
    )
    private val CREATIVE = Regex("\\b(story|poem|joke|song|essay|write)\\b")
    private val GENERAL_EXPLANATION = Regex(
        "\\bhow (does|do) .+ work\\b|^what is (a |an )?" +
            "(wi ?-?fi|bluetooth|ram|storage|airplane mode|dark mode|do not disturb|dnd)$",
    )
    private val OTHER_HARDWARE = Regex("\\b(ps[345]|playstation|xbox|laptop|desktop|computer|mac|pc|server)\\b")
    private val THIS_PHONE = Regex("\\b(my|this|your|the) (phone|device|hardware)\\b")
    private val OVERVIEW = Regex(
        "\\bhow('?s| is) (my|the|this|your) (phone|device|hardware)\\b|" +
            "\\b(phone|device|system|hardware) (status|health|stats|report)\\b",
    )
    private val EVERYTHING = Regex("\\b(know|tell me) about (my|this|the|your) (phone|device|hardware)\\b")
    private val PATTERNS = mapOf(
        DeviceTopic.MEMORY to Regex(
            "\\bram\\b|\\b(phone|device)('?s)? memory\\b|\\bmemory (left|free|available|usage|use|used)\\b|" +
                "\\b(free|available) memory\\b|\\bhow much memory (is|are|do|does|have|left)\\b",
        ),
        DeviceTopic.STORAGE to Regex("\\b(storage|disk space|free space)\\b|\\bhow much space\\b"),
        DeviceTopic.POWER to Regex(
            "\\b(my|the|your|phone'?s?|device'?s?) battery\\b|\\bhow much battery\\b|" +
                "\\bbattery (level|left|percent|percentage|life|status|temperature)\\b|" +
                "\\b(phone|device|you)( is| are|'?s|'?re)? (charging|plugged in)\\b|\\bam i charging\\b|" +
                "\\b(phone|device)( is|'?s)?( too| very| so)? (hot|overheating)\\b|\\boverheating\\b",
        ),
        DeviceTopic.SETTINGS to Regex(
            "\\b(brightness|ringer|silent mode|do not disturb|dnd|airplane mode|flight mode|dark mode|wi ?-?fi|bluetooth)\\b|" +
                "\\b(my|phone'?s?|device'?s?) (settings|volume|location setting|network|internet)\\b",
        ),
        DeviceTopic.APPS to Regex(
            "\\b(apps?|applications?)\\b.*\\b(open|running|recent|recently|using|used|active)\\b|" +
                "\\bwhat('?s| is) (open|running)\\b|\\bwhat am i using\\b",
        ),
        DeviceTopic.DEVICE to Regex(
            "\\b(android version|phone model|device model|specs|what phone|which phone|what device|which device)\\b|" +
                "\\b(my|this|your) hardware\\b",
        ),
    )

    fun parse(raw: String): Set<DeviceTopic> {
        val text = raw.lowercase().replace(Regex("[^a-z0-9' -]"), " ").replace(Regex("\\s+"), " ").trim()
        if (!QUESTION.containsMatchIn(text) || CREATIVE.containsMatchIn(text)) return emptySet()
        if (GENERAL_EXPLANATION.containsMatchIn(text) ||
            (OTHER_HARDWARE.containsMatchIn(text) && !THIS_PHONE.containsMatchIn(text))) return emptySet()
        if (EVERYTHING.containsMatchIn(text)) return OVERVIEW_TOPICS
        val topics = PATTERNS.filterValues { it.containsMatchIn(text) }.keys.toMutableSet()
        if (OVERVIEW.containsMatchIn(text)) topics += OVERVIEW_TOPICS
        return topics
    }
}
