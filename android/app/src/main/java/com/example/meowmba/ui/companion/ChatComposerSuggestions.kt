package com.example.meowmba.ui.companion

internal object ChatComposerSuggestions {
    private const val DETAILS = "Explain this in more detail."
    private const val EXAMPLE = "Can you give me an example?"
    private const val NEXT = "What should I try next?"
    private const val SUMMARY = "Summarize this in a few bullets."
    private const val COMPARE = "Can you compare the options?"
    private const val CHANGES = "Show me what changed."
    private const val TEST = "Show me how to test it."
    private const val PERFORMANCE = "Check for performance issues."
    private val prompts = listOf(DETAILS, EXAMPLE, NEXT, SUMMARY, COMPARE, CHANGES, TEST, PERFORMANCE)
    private val implementation = Regex("\\b(code|implementation|build|testing|latency|performance)\\b", RegexOption.IGNORE_CASE)
    private val choices = Regex("\\b(options|alternatives|choose|trade-?offs)\\b", RegexOption.IGNORE_CASE)

    fun suggest(draft: String, reply: String?): List<String> {
        val related = reply?.takeIf { it.isNotBlank() }?.let(::followUps).orEmpty()
        if (draft.isBlank()) return related
        val prefix = draft.trimStart()
        if (prefix.length < 3) return emptyList()
        return (related + prompts).distinct()
            .filter { it.length > prefix.length && it.startsWith(prefix, ignoreCase = true) }
            .take(3)
    }

    private fun followUps(reply: String): List<String> {
        val excerpt = reply.take(4000)
        return when {
            "```" in excerpt || implementation.containsMatchIn(excerpt) -> listOf(CHANGES, TEST, PERFORMANCE)
            choices.containsMatchIn(excerpt) -> listOf(COMPARE, NEXT, SUMMARY)
            else -> listOf(DETAILS, EXAMPLE, NEXT)
        }
    }
}
