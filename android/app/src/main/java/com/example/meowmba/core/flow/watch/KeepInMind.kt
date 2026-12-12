package com.example.meowmba.core.flow.watch

import com.example.meowmba.core.flow.FlowKind
import com.example.meowmba.core.flow.FlowPolicy
import com.example.meowmba.core.flow.Intention
import com.example.meowmba.core.flow.IntentionCapture
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * "Keep in mind": one intent, saved once, in two places.
 *
 * - A Flow entry (an [Intention] the user can tap to open).
 * - A durable memory, retrievable in later conversations.
 *
 * Both carry the same operation id ([KeepOp.opId]): the entry as its id `keep-<op>` and fact
 * `keep_op`, the memory as tag `keep:<op>`. In the app both live in the main database, so they are
 * written in one transaction. The operation is journalled first and cleared last, so a crash at
 * any point, a retry or a double tap ends with exactly one of each; [repair] finishes what a
 * crash interrupted.
 */
class KeepInMind(
    private val stores: KeepStores,
    private val journal: WatchStore,
    private val engine: WatchEngine,
    private val capture: IntentionCapture = IntentionCapture(null),
) {
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable enum class OpState { PENDING, DONE, FLOW_ONLY }

    @Serializable data class KeepOp(val opId: String, val text: String, val at: Long, val ongoing: Boolean,
        val state: OpState = OpState.PENDING)

    data class Result(val opId: String, val intentionId: String, val memoryId: Long?, val ongoing: Boolean, val watchId: String?) {
        val savedBoth: Boolean get() = memoryId != null
    }

    /** The two stores "Keep in mind" writes to. One transaction when both can take part in it. */
    interface KeepStores {
        suspend fun <T> atomically(block: suspend () -> T): T
        suspend fun findIntention(id: String): Intention?
        suspend fun putIntention(intention: Intention)
        suspend fun memoryForOp(opId: String): Long?
        suspend fun putMemory(text: String, opId: String, intentionId: String): Long
    }

    /**
     * @param opId stable for one press of the button; a second call with the same id changes nothing.
     * @param memoryAllowed false when the user paused memory saving. The Flow entry is still kept,
     *   the result says the memory was not written, and nothing writes it later behind their back.
     */
    suspend fun save(text: String, now: Long, opId: String, memoryAllowed: Boolean = true): Result {
        val wording = text.trim().take(1000)
        require(wording.isNotEmpty()) { "Nothing to keep in mind" }
        val key = KEY + opId
        val op = journal.kvGet(key)?.let { runCatching { json.decodeFromString(KeepOp.serializer(), it) }.getOrNull() }
            ?: KeepOp(opId, wording, now, isOngoing(wording)).also { journal.kvPut(key, json.encodeToString(KeepOp.serializer(), it)) }
        return complete(op, memoryAllowed)
    }

    private suspend fun complete(op: KeepOp, memoryAllowed: Boolean): Result {
        val intention = intentionFor(op)
        val memoryId = stores.atomically {
            if (stores.findIntention(intention.id) == null) stores.putIntention(intention)
            stores.memoryForOp(op.opId) ?: if (memoryAllowed) stores.putMemory(op.text, op.opId, intention.id) else null
        }
        val watch = engine.watchExplicit(op.text, op.at, op.opId, intention.id, op.ongoing)
        journal.kvPut(KEY + op.opId, json.encodeToString(KeepOp.serializer(),
            op.copy(state = if (memoryId != null) OpState.DONE else OpState.FLOW_ONLY)))
        return Result(op.opId, intention.id, memoryId, op.ongoing, watch.id.takeIf { op.ongoing })
    }

    /** Finish every operation a crash or a failed write left half done. Safe to call at any time. */
    suspend fun repair(memoryAllowed: Boolean = true): Int {
        val pending = journal.kvPrefix(KEY).values.mapNotNull { runCatching { json.decodeFromString(KeepOp.serializer(), it) }.getOrNull() }
            .filter { it.state == OpState.PENDING }
        pending.forEach { runCatching { complete(it, memoryAllowed) } }
        return pending.size
    }

    /** The user asks for the memory after all (it was skipped while memory saving was paused). */
    suspend fun addMemory(opId: String): Result? {
        val op = journal.kvGet(KEY + opId)?.let { runCatching { json.decodeFromString(KeepOp.serializer(), it) }.getOrNull() } ?: return null
        return complete(op, memoryAllowed = true)
    }

    suspend fun operation(opId: String): KeepOp? =
        journal.kvGet(KEY + opId)?.let { runCatching { json.decodeFromString(KeepOp.serializer(), it) }.getOrNull() }

    /** Same text every time for one operation, so a repeat writes the same row. */
    internal suspend fun intentionFor(op: KeepOp): Intention {
        val typed = capture.capture(op.text, op.at)
        val base = typed ?: Intention("", op.text, FlowKind.OTHER, "asked me to keep this in mind", op.at,
            facts = mapOf(FlowPolicy.FACT_SIGNALS to "need"))
        return base.copy(id = intentionId(op.opId), createdAt = op.at, facts = base.facts + mapOf(
            FACT_OP to op.opId, FACT_MODE to if (op.ongoing) MODE_WATCH else MODE_NOTE,
            // The exact words, even when the title is a shortened selection of them.
            FACT_TEXT to op.text))
    }

    companion object {
        const val KEY = "keepop:"
        const val FACT_OP = "keep_op"
        const val FACT_MODE = "keep_mode"
        const val FACT_TEXT = "keep_text"
        const val MODE_WATCH = "watch"
        const val MODE_NOTE = "note"
        fun intentionId(opId: String) = "keep-$opId"
        fun memoryTag(opId: String) = "keep:$opId"
        fun flowTag(intentionId: String) = "flow:$intentionId"

        private val ONGOING = Regex("(?i)\\b((watch|monitor|track)\\s+(out\\s+)?(for|over|the|my|our|this|that|if|whether|when|how|any|an?)\\b|" +
            "keep (an eye|track|tabs on|checking|working on|following|me posted|me updated|me in the loop)|" +
            "wait(?:ing)? (?:for|on)|still waiting|check back|follow (?:this|along)|ongoing|" +
            "(let me know|tell me|alert me|notify me|ping me|warn me|heads[- ]?up|remind me) (if|when|once|about|before|as soon as)|" +
            "as soon as|when (?:it|they|she|he) (?:arrives?|ships?|replies?|answers?|posts?|opens?|drops?|updates?|changes?|is ready|comes? in|goes? live)|" +
            "check (on|for|whether|if|back)|any (updates?|changes?|news)|follow up|don't let me forget to follow up|stay on top of|look out for|until (it|they|she|he))\\b")

        /**
         * A one-time thing to remember versus a standing request to watch for changes. Both are
         * saved to Flow and memory; only the second is monitored.
         */
        fun isOngoing(text: String): Boolean = ONGOING.containsMatchIn(text)
    }
}
