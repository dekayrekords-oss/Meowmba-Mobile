package com.example.meowmba.core.agent

/** Tiny ephemeral chat context survives native weight release. At most two
 * (profile, conversation) entries retain two exchanges and 1800 UTF-8 bytes
 * each. Other providers cannot clear a retained conversation merely by starting
 * a turn. No model/native handle, Context or database is retained. All mutation
 * is additionally serialized by the native model lease. */
internal class Lfm3RetainedHistory(private val maximumEntries: Int = 2) {
    init { require(maximumEntries in 1..2) }
    internal class Turn internal constructor(
        internal val profile: String,
        internal val conversation: String,
        internal val identity: Any,
        val messages: List<Pair<String, String>>,
    )
    private data class Scope(val profile: String, val conversation: String)
    private class Entry(val limit: Int) {
        val window = Lfm3ConversationWindow(limit)
        var identity: Any = Any()
    }
    private val entries = LinkedHashMap<Scope, Entry>(2, 0.75f, true)
    private var latestTurn: Any? = null

    @Synchronized fun begin(profile: String, conversation: String, maximumBytes: Int): Turn {
        require(profile.isNotEmpty() && profile.length <= 512 && conversation.isNotEmpty() && conversation.length <= 512)
        require(maximumBytes in 256..1800)
        val scope = Scope(profile, conversation)
        val entry = entries[scope]?.takeIf { it.limit == maximumBytes }
            ?: Entry(maximumBytes).also { entries[scope] = it }
        while (entries.size > maximumEntries) {
            val first = entries.entries.iterator()
            first.next().value.window.clear()
            first.remove()
        }
        entry.identity = Any()
        // A later turn still fences every older completion/retry. Its scope
        // does not erase completed messages held by another bounded entry.
        latestTurn = entry.identity
        return Turn(profile, conversation, entry.identity, entry.window.messagesFor(conversation))
    }

    /** Restore only the retry's captured, bounded context and only into an empty
     * matching turn. Never overwrite newer successful context or another scope. */
    @Synchronized fun restoreIfEmpty(turn: Turn, messages: List<Pair<String, String>>): Boolean {
        val entry = owned(turn) ?: return false
        require(messages.size <= 4 && messages.size % 2 == 0)
        require(messages.withIndex().all { (index, row) -> row.first == if (index % 2 == 0) "user" else "assistant" })
        require(messages.sumOf { it.second.toByteArray(Charsets.UTF_8).size } <= entry.limit)
        if (entry.window.messagesFor(turn.conversation).isEmpty()) {
            messages.chunked(2).forEach { entry.window.complete(turn.conversation, it[0].second, it[1].second) }
        }
        return true
    }

    @Synchronized fun complete(turn: Turn, prompt: String, answer: String): Boolean {
        val entry = owned(turn) ?: return false
        entry.window.complete(turn.conversation, prompt, answer)
        return true
    }

    private fun owned(turn: Turn): Entry? {
        // Reject before map access: a stale callback must not refresh LRU order.
        if (latestTurn !== turn.identity) return null
        return entries[Scope(turn.profile, turn.conversation)]?.takeIf { it.identity === turn.identity }
    }
}
