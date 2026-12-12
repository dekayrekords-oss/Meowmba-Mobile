package com.example.meowmba.core.agent

/** Ephemeral resident context cannot cross a visible conversation boundary.
 * Called only under the native model lease; no database or owner history read. */
internal class Lfm3ConversationWindow(private val maximumHistoryBytes: Int = 1800) {
    init { require(maximumHistoryBytes in 256..1800) }
    private var scope: String? = null
    private val turns = mutableListOf<Pair<String, String>>()
    fun messagesFor(conversation: String): List<Pair<String, String>> {
        if (scope != conversation) { turns.clear(); scope = conversation }
        return turns.toList()
    }
    fun complete(conversation: String, prompt: String, answer: String) {
        check(scope == conversation) { "Stale local conversation completion" }
        turns += "user" to prompt
        turns += "assistant" to answer
        while (turns.size > 4 || turns.sumOf { it.second.toByteArray(Charsets.UTF_8).size } > maximumHistoryBytes) {
            turns.removeAt(0); turns.removeAt(0)
        }
    }
    fun clear() { turns.clear(); scope = null }
}
