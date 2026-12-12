package com.example.meowmba.core.audio

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One-shot, demand-driven cleanup of an idle native cache. No RAM polling or GC.
 * A use includes queued preparation: trimming never interrupts its owner. The
 * native cache must recheck [ticket] under its own lock before releasing it. */
internal class IdleResourceRelease(
    private val scope: CoroutineScope,
    private val ticket: () -> Any?,
    private val release: suspend (Any?) -> Unit,
    private val foregroundDelayMs: Long = 30_000,
    private val backgroundDelayMs: Long = 5_000,
) : AutoCloseable {
    init { require(foregroundDelayMs > 0 && backgroundDelayMs in 0..foregroundDelayMs) }
    private val lock = Any()
    private val uses = mutableSetOf<Long>()
    private var sequence = 0L
    private var foreground = true
    private var trimPending = false
    private var closed = false
    private var timer: Job? = null

    fun beginUse(): Long = synchronized(lock) {
        check(!closed)
        timer?.cancel(); timer = null
        // An earlier pressure hint cannot release a later request's cache.
        trimPending = false
        (++sequence).also { uses.add(it) }
    }

    fun endUse(token: Long) = synchronized(lock) {
        if (!uses.remove(token) || closed || uses.isNotEmpty()) return@synchronized
        scheduleLocked(if (trimPending) 0 else idleDelay())
        trimPending = false
    }

    fun setAppVisible(visible: Boolean) = synchronized(lock) {
        if (closed || foreground == visible) return@synchronized
        foreground = visible
        if (uses.isEmpty()) scheduleLocked(idleDelay())
    }

    fun requestTrimRelease() = synchronized(lock) {
        if (closed) return@synchronized
        trimPending = true
        if (uses.isEmpty()) {
            scheduleLocked(0)
            trimPending = false
        }
    }

    private fun idleDelay() = if (foreground) foregroundDelayMs else backgroundDelayMs

    private fun scheduleLocked(waitMs: Long) {
        timer?.cancel(); timer = null
        val captured = ticket() ?: return
        val expected = sequence
        timer = scope.launch {
            delay(waitMs)
            val allowed = synchronized(lock) { !closed && uses.isEmpty() && sequence == expected }
            // A new use can begin after this check. The resource's ticket and
            // native lock are the final authority; no live pointer is freed.
            if (allowed) runCatching { release(captured) }
        }
    }

    override fun close() = synchronized(lock) {
        if (!closed) { closed = true; timer?.cancel(); timer = null }
    }
}
