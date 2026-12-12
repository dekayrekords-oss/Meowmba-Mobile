package com.example.meowmba.core.audio

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** One lazy native cache with synchronous use acknowledgement.
 *
 * The release callback must return only after native destruction acknowledges.
 * A thrown release keeps the resource rooted and quarantined: no caller can
 * reuse it or allocate a replacement until a later release succeeds. Creation
 * failures before [create] returns remain the creator/SDK's responsibility.
 *
 * Tickets identify a use, not just the cached resource. An old memory recovery
 * cannot unload an idle cache that a newer request has already used. The
 * nonblocking idle path also rejects reentrant callbacks while native use or
 * release is in progress, even though the underlying lock is reentrant. */
internal class IdleNativeResource<T : Any>(private val releaseNative: (T) -> Unit) {
    private val lock = ReentrantLock()
    @Volatile private var cached: T? = null
    @Volatile private var latestUse: Any? = null
    private var inUse = false
    private var releasing = false
    private var releaseFailed = false

    val isLoaded: Boolean get() = cached != null

    /** No lock, JNI call, allocation or wait for an active use. A racing
     * snapshot is safe because identity is rechecked while holding the lock. */
    fun memoryTicket(): Any? = if (cached != null) latestUse else null

    fun <R> withResource(create: () -> T, block: (T) -> R): R = lock.withLock {
        check(!inUse && !releasing) { "Native cache use cannot reenter an active native call" }
        if (releaseFailed) releaseCached()
        val ticket = Any() // Allocate ownership bookkeeping before native create.
        latestUse = ticket
        inUse = true
        try {
            val resource = cached ?: create().also { cached = it }
            block(resource)
        } finally { inUse = false }
    }

    /** Only the captured, currently idle use may be released. Never waits for
     * synthesis, cancels it, changes settings or frees a live native pointer. */
    fun tryUnloadIdle(expectedTicket: Any?): Boolean {
        if (expectedTicket == null || !lock.tryLock()) return false
        return try {
            if (inUse || releasing || latestUse !== expectedTicket) false
            else releaseCached()
        } finally { lock.unlock() }
    }

    /** An explicit, deferred cleanup may wait for native use to acknowledge,
     * but may release only its captured use. Recheck ownership after waiting:
     * a newer use must not be freed by an old system-voice selection task.
     * A call from a native callback is rejected rather than freeing itself. */
    fun unloadOwned(expectedTicket: Any?): Boolean {
        if (expectedTicket == null) return false
        return lock.withLock {
            if (inUse || releasing || latestUse !== expectedTicket) false
            else releaseCached()
        }
    }

    /** Explicit unload waits for another thread's use to acknowledge. Calling
     * it from that use's own callback fails instead of freeing its live pointer. */
    fun unload(): Boolean = lock.withLock {
        check(!inUse && !releasing) { "An active native callback cannot unload its own cache" }
        releaseCached()
    }

    private fun releaseCached(): Boolean {
        check(lock.isHeldByCurrentThread && !inUse && !releasing)
        val resource = cached ?: return false
        releasing = true
        try {
            releaseNative(resource)
            // Publish empty only after release acknowledged. On failure the
            // same pointer stays owned and cannot be passed back to block().
            cached = null
            releaseFailed = false
            return true
        } catch (error: Throwable) {
            releaseFailed = true
            throw error
        } finally { releasing = false }
    }
}
