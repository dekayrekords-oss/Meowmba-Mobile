package com.example.meowmba.core.agent

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** QA-only observation, explicitly installed in one collected stream's context.
 * Contains terminal counters, never prompts/answers. The callback must be short
 * and nonblocking; throwing from it never changes model delivery or cleanup.
 */
internal class LocalChatTurnObserver(
    private val onTerminal: (Terminal) -> Unit,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<LocalChatTurnObserver>

    enum class Outcome { COMPLETED, FAILED, CANCELLED }

    /** metricsJson is already serialized under the producer's native lease.
     * releaseTicket is an opaque identity, not permission to close a newer owner.
     * COMPLETED is observed before public Complete; callers still verify delivery.
     */
    data class Terminal(
        val requestId: Long,
        val managedGenerationId: Long?,
        val metricsJson: String?,
        val releaseTicket: Any?,
        val outcome: Outcome,
        val failureType: String?,
    )

    /** Per collection, even when the same context element is reused for turns. */
    fun openRequest(requestId: Long): Request = Request(requestId, onTerminal)

    class Request internal constructor(
        private val requestId: Long,
        callback: (Terminal) -> Unit,
    ) {
        private data class NativeFailure(val generation: Long, val json: String, val ticket: Any?)
        private val lock = Any()
        private var callback: ((Terminal) -> Unit)? = callback
        private var nativeFailure: NativeFailure? = null
        private var delivered = false
        private var closed = false

        fun beginAttempt() = synchronized(lock) {
            if (!closed && !delivered) nativeFailure = null
        }

        /** A recoverable failed attempt must not consume the final-turn callback. */
        fun recordNativeFailure(generation: Long, metricsJson: String, releaseTicket: Any?) = synchronized(lock) {
            if (!closed && !delivered) nativeFailure = NativeFailure(generation, metricsJson, releaseTicket)
        }

        fun complete(generation: Long, metricsJson: String, releaseTicket: Any?) {
            deliver(Terminal(requestId, generation, metricsJson, releaseTicket, Outcome.COMPLETED, null))
        }

        fun fail(failureType: String, cancelled: Boolean) {
            val captured = synchronized(lock) { nativeFailure }
            deliver(Terminal(requestId, captured?.generation, captured?.json, captured?.ticket,
                if (cancelled) Outcome.CANCELLED else Outcome.FAILED, failureType))
        }

        private fun deliver(terminal: Terminal) {
            val listener = synchronized(lock) {
                if (closed || delivered) return
                delivered = true
                nativeFailure = null
                callback
            }
            // A diagnostic consumer cannot throw into history commit, output
            // delivery, cancellation or native lease release.
            try { listener?.invoke(terminal) } catch (_: Throwable) { }
        }

        /** Synchronous callbacks have returned before normal collection closes. */
        fun close() = synchronized(lock) {
            closed = true
            nativeFailure = null
            callback = null
        }
    }
}
