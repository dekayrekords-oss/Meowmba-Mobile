package com.example.meowmba.core.audio

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import java.util.IdentityHashMap

/** Native owners reserve bookkeeping before allocating a model. Failed final
 * cleanup remains process-owned, rather than depending on a retired Activity
 * or a native finalizer. Capacity refuses another audio allocation; it never
 * evicts a live or failed owner. There is no timer or automatic retry loop. */
internal class NativeAudioCleanupRegistry(
    private val maximumOwners: Int = 16,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private class Entry(val owner: Any, val close: suspend () -> Unit) {
        var terminal = false
        var task: Deferred<Unit>? = null
    }
    private val lock = Any()
    private val owners = IdentityHashMap<Any, Entry>()
    private val cleanup = CoroutineScope(SupervisorJob() + dispatcher)

    init { require(maximumOwners > 0) }

    internal fun reserve(owner: Any, close: suspend () -> Unit): Boolean = synchronized(lock) {
        if (owners.containsKey(owner)) return@synchronized true
        if (owners.size >= maximumOwners) return@synchronized false
        owners[owner] = Entry(owner, close)
        true
    }

    internal fun request(owner: Any): Deferred<Unit> {
        val task = synchronized(lock) {
            val entry = owners[owner] ?: return@synchronized CompletableDeferred(Unit)
            entry.terminal = true
            entry.task?.let { old ->
                if (!old.isCompleted || !old.isCancelled) return@synchronized old
            }
            // Store the lazy job before starting it. Failure keeps the entry,
            // close closure and native owner. Start outside the registry lock.
            cleanup.async(start = CoroutineStart.LAZY) {
                entry.close()
                synchronized(lock) { if (owners[owner] === entry) owners.remove(owner) }
            }.also { entry.task = it }
        }
        task.start()
        return task
    }

    /** Explicit one-pass recovery of terminal failures only. Active recording
     * or synthesis is never selected merely because memory is low. */
    suspend fun retryFailedOnce(): Boolean {
        val pending = synchronized(lock) {
            owners.values.filter { it.terminal && (it.task == null || it.task?.isCancelled == true) }
                .map { it.owner }
        }
        var complete = true
        for (owner in pending) try { request(owner).await() }
        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Throwable) { complete = false }
        return complete
    }

    internal val ownerCount: Int get() = synchronized(lock) { owners.size }
    internal val failedCount: Int get() = synchronized(lock) {
        owners.values.count { it.terminal && (it.task == null || it.task?.isCancelled == true) }
    }

    /** Capture-only acknowledgement does not retire an active cached model.
     * Its engine coalesces requests and retains failed mic leases/handles. */
    internal fun captureAcknowledgement(action: suspend () -> Unit): Deferred<Unit> =
        cleanup.async(start = CoroutineStart.LAZY) { action() }

    companion object { internal val shared = NativeAudioCleanupRegistry() }
}

/** Engine-private terminal gate; registration happens before any native
 * allocation. A synchronous request only queues cleanup, while await confirms
 * the close action completed. The engine's action must await its worker lock
 * and clear native fields only after successful close. */
internal class NativeAudioCleanupOwner(
    private val registry: NativeAudioCleanupRegistry = NativeAudioCleanupRegistry.shared,
    private val close: suspend () -> Unit,
) {
    private val lock = Any()
    private var terminal = false
    private var reserved = false
    private var task: Deferred<Unit>? = null

    fun beforeNativeAllocation() = synchronized(lock) {
        check(!terminal) { "This audio engine has been released" }
        check(registry.reserve(this, close)) { "Earlier audio cleanup must finish before another native audio model can load" }
        reserved = true
    }

    val hasNativeReservation: Boolean get() = synchronized(lock) { reserved }

    fun request(): Deferred<Unit> = synchronized(lock) {
        terminal = true
        task?.let { old -> if (!old.isCompleted || !old.isCancelled) return@synchronized old }
        registry.request(this).also { task = it }
    }

    suspend fun await() {
        // Awaiting an already failed attempt is not a second release request.
        val current = synchronized(lock) { task } ?: request()
        current.await()
    }
}

/** A failed stream close remains owned by the recognizer. A subsequent decode
 * must finish that close before creating another stream; model teardown uses
 * the same owner. Callers serialize model decode/release outside this helper. */
internal class NativeAudioStreamOwner<S : Any>(private val release: (S) -> Unit) {
    private var stream: S? = null

    @Synchronized fun adopt(create: () -> S): S {
        releasePending()
        return create().also { stream = it }
    }

    @Synchronized fun releasePending() {
        val owned = stream ?: return
        release(owned)
        stream = null
    }

    @Synchronized fun <T> use(create: () -> S, block: (S) -> T): T {
        val owned = adopt(create)
        var failure: Throwable? = null
        return try { block(owned) }
        catch (error: Throwable) { failure = error; throw error }
        finally {
            try { releasePending() }
            catch (cleanup: Throwable) {
                val primary = failure
                if (primary == null) throw cleanup
                runCatching { primary.addSuppressed(cleanup) }
            }
        }
    }
}
