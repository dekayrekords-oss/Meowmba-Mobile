package com.example.meowmba.core.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job

/** Owns call lifetimes, not provider/native objects. Retirement is nonblocking:
 * every call is cancelled in its own child scope and resource release waits for
 * all child completion, including descendants and NonCancellable native cleanup.
 */
internal class ProviderCallOwnership(
    private val label: String,
    private val release: () -> Unit,
    private val reportFailure: (Throwable) -> Unit = {},
) {
    private val lock = Any()
    private var closed = false
    private var released = false
    private val active = mutableSetOf<Job>()

    fun ensureOpen() {
        synchronized(lock) {
            if (closed) throw CancellationException("$label has been closed")
        }
    }

    suspend fun <T> withCall(block: suspend () -> T): T = coroutineScope {
        // A ScopeCoroutine preserves Flow's emission-context rules and cancels
        // only this call, never its caller's entire ViewModel scope.
        val call = coroutineContext.job
        synchronized(lock) {
            if (closed) throw CancellationException("$label has been closed")
            check(active.add(call)) { "Provider call was already registered" }
        }
        // Registration is outside the lock: an already-completed Job invokes
        // its handler immediately, and resource cleanup must not run under lock.
        call.invokeOnCompletion {
            val releaseNow = synchronized(lock) {
                active.remove(call)
                releaseIfIdleLocked()
            }
            if (releaseNow) releaseSafely()
        }
        coroutineContext.ensureActive()
        ensureOpen()
        block()
    }

    fun close() {
        val calls: List<Job>
        val releaseNow: Boolean
        synchronized(lock) {
            if (closed) return
            closed = true
            calls = active.toList()
            releaseNow = releaseIfIdleLocked()
        }
        calls.forEach { call ->
            runCatching { call.cancel(CancellationException("$label has been closed")) }
                .onFailure(::reportSafely)
        }
        if (releaseNow) releaseSafely()
    }

    private fun releaseIfIdleLocked(): Boolean =
        if (closed && active.isEmpty() && !released) {
            released = true
            true
        } else false

    private fun releaseSafely() { runCatching(release).onFailure(::reportSafely) }
    private fun reportSafely(error: Throwable) { runCatching { reportFailure(error) } }
}
