package com.example.meowmba.core.agent

import com.example.meowmba.core.database.MessageEntity
import com.example.meowmba.core.database.MessageRole
import java.util.Locale

/** Select prior exchanges before routing the current request. No model owns the transcript.
 * Regular chats use conversation 0. A project owns a separate, stable conversation id. */
internal object ChatContinuity {
    private val words = Regex("""[\p{L}\p{N}]{3,}""")
    private val filler = setOf("the", "you", "your", "what", "that", "was", "are", "did", "said", "about",
        "our", "with", "for", "can", "this", "from", "and", "how", "please", "tell", "when", "which",
        "remind", "answer", "again", "previous", "last", "earlier", "chat", "remember", "qwen", "use")
    private val references = Regex("""(?i)\b(my|our|me|your|you|previous|last|before|said|mentioned|earlier|remember|again|above|same|first|second|third|other|more|that|those|its|these|them|continue|repeat)\b""")

    private val repeat = Regex(
        """(?i)^(?:please )?(?:(?:can|could|would) you )?(?:(?:repeat|read back|say) (?:that|it|what you (?:just )?said|(?:your |the )?(?:immediately )?(?:last |previous )?(?:reply|answer|response|message))|what did you just say|what was your (?:last|previous) (?:answer|message|reply|response))(?: again| verbatim| exactly| word for word)?(?: please)?[.?!]*$"""
    )

    fun asksToRepeat(query: String): Boolean = repeat.matches(query.trim().replace(Regex("""\s+"""), " "))

    // Older app versions stored provider notices and interrupted drafts as assistant
    // rows. Keep them visible in the transcript, but never replay them as answers.
    private val providerFailure = Regex("""^[^\n]{1,160} couldn't answer: """)
    internal fun usableAnswer(text: String): Boolean = text.isNotBlank() &&
        !providerFailure.containsMatchIn(text) &&
        !text.startsWith("The local AI model could not load. Open Your AI setup") &&
        !text.startsWith("AI chat is paused because") &&
        text != "That took too long — please try again." &&
        !text.contains("\n\n[Response interrupted: ") &&
        !text.endsWith("\n\n[Response interrupted.]") &&
        !text.endsWith("\n\n[Response ended before completion.]")

    fun lastAnswer(rows: List<MessageEntity>, chat: Long, before: Long?): String? =
        rows.lastOrNull { it.conversationId == chat && it.role == MessageRole.ASSISTANT &&
            (before == null || it.id < before) && usableAnswer(it.content) }?.content

    /** A selector may use the whole scoped history, but inference only sees the best few pairs.
     * Keep the preceding exchange last even when it does not match the new question by keyword. */
    fun select(rows: List<MessageEntity>, conversation: Long, before: Long?, query: String,
               voice: Boolean = false): List<Pair<String, String>> {
        val terms = words.findAll(query.lowercase(Locale.ROOT)).map { it.value }.filterNot { it in filler }.take(16).toSet()
        val candidates = ArrayList<Pair<Long, Pair<String, String>>>()
        var user: MessageEntity? = null
        for (row in rows) {
            if (row.conversationId != conversation || (before != null && row.id >= before) || row.content.isBlank()) continue
            when (row.role) {
                MessageRole.USER -> user = row
                MessageRole.ASSISTANT -> {
                    val asked = user ?: continue
                    if (!usableAnswer(row.content)) continue
                    // A call can append a second, more detailed answer to the same request.
                    if (candidates.lastOrNull()?.first == asked.id) candidates.removeAt(candidates.lastIndex)
                    candidates.add(asked.id to (asked.content to row.content))
                }
                else -> user = null
            }
        }
        val latest = candidates.lastOrNull() ?: return emptyList()
        fun matches(item: Pair<Long, Pair<String, String>>): Int {
            if (terms.isEmpty()) return 0
            val (q, a) = item.second
            return terms.fold(0) { score, word -> score + (if (q.contains(word, true)) 2 else 0) + (if (a.contains(word, true)) 1 else 0) }
        }
        val minimum = if (terms.size >= 5) 3 else 1
        val latestScore = matches(latest)
        val older = candidates.asReversed().drop(1).asSequence().map { it to matches(it) }
            .filter { it.second >= minimum && it.second > latestScore }
            .sortedByDescending { it.second }.take(2).map { it.first }.toList()
        val standalone = Lfm3QaChat.independentQuestion(query) ||
            (!voice && query.startsWith("use qwen", ignoreCase = true) && terms.size >= 5)
        if (standalone && !references.containsMatchIn(query) && older.isEmpty() && latestScore < minimum)
            return emptyList()
        // Do not prefill unrelated messages just because the native context has room.
        val recent = if (Regex("""(?i)\b(?:conversations|exchanges|messages|answers|our chats|recap|summarize our)\b""")
            .containsMatchIn(query)) candidates.takeLast(5).asReversed() else emptyList()
        val ordered = (listOf(latest) + older + recent).distinctBy { it.first }
        return ordered.take(6).asReversed().map { (_, pair) ->
            bounded(pair.first, 768) to bounded(pair.second, 2400)
        }
    }

    /** Keep both ends of long replies. A single oversized turn used to evict itself entirely. */
    internal fun bounded(value: String, bytes: Int): String {
        val text = value.replace("<|", "‹|").trim()
        if (text.toByteArray().size <= bytes) return text
        val marker = " … "
        val room = (bytes - marker.toByteArray().size).coerceAtLeast(0)
        fun edge(front: Boolean, limit: Int): String {
            var pos = if (front) 0 else text.length
            var used = 0
            while (pos in (if (front) 0 until text.length else 1..text.length)) {
                val cp = if (front) text.codePointAt(pos) else text.codePointBefore(pos)
                used += when { cp < 128 -> 1; cp < 2048 -> 2; cp < 65536 -> 3; else -> 4 }
                if (used > limit) break
                pos += Character.charCount(cp) * (if (front) 1 else -1)
            }
            return if (front) text.substring(0, pos) else text.substring(pos)
        }
        return edge(true, room * 3 / 5) + marker + edge(false, room - room * 3 / 5)
    }

    fun messages(exchanges: List<Pair<String, String>>, bytes: Int): List<Pair<String, String>> {
        var left = bytes
        val out = mutableListOf<Pair<String, String>>()
        for ((question, answer) in exchanges.asReversed()) {
            if (left < 96 || out.size == 4) break
            // Reserve some room for a relevant older exchange on a follow-up.
            val available = if (out.isEmpty() && exchanges.size > 1) left * 3 / 4 else left
            val q = bounded(question, available / 3)
            val a = bounded(answer, available - q.toByteArray().size)
            out.add(0, "assistant" to a)
            out.add(0, "user" to q)
            left -= q.toByteArray().size + a.toByteArray().size
        }
        return out
    }
}
