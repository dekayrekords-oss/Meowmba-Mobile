package com.example.meowmba.core.agent

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A single cancellable deadline, never a polling or GC loop. Tickets are opaque
 * usage identities: release must wait for native completion and recheck identity.
 * This class retains no engine, Context, prompt, bitmap or downloaded file. */
internal class LocalModelIdleRelease(
    private val scope: CoroutineScope,
    private val currentTicket: () -> Any?,
    private val release: suspend (Any) -> Unit,
    private val foregroundGraceMs: Long = 30_000L,
    private val backgroundGraceMs: Long = 5_000L,
) {
    init { require(foregroundGraceMs > 0 && backgroundGraceMs > 0) }
    private val lock = Any()
    private var visible = true
    private var revision = 0L
    private var pending: Job? = null

    fun onUseStarted() = cancelPending()

    fun onUseCompleted(ticket: Any?) = synchronized(lock) { scheduleLocked(ticket) }

    fun setAppVisible(value: Boolean) = synchronized(lock) {
        if (visible == value) return@synchronized
        visible = value
        // Capture even an opening/active lease. The delayed release waits for
        // acknowledgement; successful completion replaces this with a new grace.
        scheduleLocked(currentTicket())
    }

    fun cancelPending() = synchronized(lock) {
        revision++
        pending?.cancel()
        pending = null
    }

    private fun scheduleLocked(ticket: Any?) {
        revision++
        val expected = revision
        pending?.cancel()
        pending = null
        if (ticket == null) return
        val grace = if (visible) foregroundGraceMs else backgroundGraceMs
        pending = scope.launch {
            delay(grace)
            if (synchronized(lock) { revision == expected }) {
                // A failed close remains pool-owned. There is no retry loop;
                // a later lifecycle/pressure/use event may request cleanup again.
                runCatching { release(ticket) }
            }
        }
    }
}
