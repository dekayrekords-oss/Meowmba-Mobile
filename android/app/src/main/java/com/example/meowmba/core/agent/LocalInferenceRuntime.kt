package com.example.meowmba.core.agent

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * One resident conversation engine and one native generation lease across both
 * Android runtimes. Java wrappers may be recreated by routing, setup and jobs;
 * that must not multiply multi-gigabyte engines or overlap native generations.
 * The dispatcher coordinates JNI lifetime only; native inference thread counts
 * and acceleration settings are unchanged.
 */
object LocalInferenceRuntime {
    internal val dispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "meow-llm").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
    }.asCoroutineDispatcher()
    internal val models: LocalNativeModelPool = LocalNativeModelPool(
        onUseStarted = { idleRelease.onUseStarted() },
        onUseCompleted = { ticket -> idleRelease.onUseCompleted(ticket) },
    )
    private val cleanupScope = CoroutineScope(SupervisorJob() + dispatcher)
    private val idleRelease: LocalModelIdleRelease by lazy {
        LocalModelIdleRelease(
            cleanupScope,
            currentTicket = { models.releaseTicket() },
            release = { ticket -> models.releaseTicketWhenIdle(ticket) },
        )
    }
    private val releaseQueued = AtomicBoolean(false)
    private val pendingRelease = AtomicReference<Any?>(null)

    val isLoaded: Boolean get() = models.isLoaded()
    val isGenerating: Boolean get() = models.isBusy
    fun idleMs(nowMs: Long = System.currentTimeMillis()): Long = models.idleMs(nowMs = nowMs)

    /** One delayed release follows completion; this never polls or interrupts inference. */
    fun setAppVisible(visible: Boolean) = idleRelease.setAppVisible(visible)

    /** A pressure event may include active/opening ownership. Its exact ticket
     * waits for native acknowledgement and cannot close a later turn's model. */
    fun requestTrimRelease() {
        idleRelease.cancelPending()
        requestRelease()
    }

    /** Native close stays off Main. Recheck idleness after taking the session lock. */
    suspend fun releaseIdle(minIdleMs: Long = 0): Boolean = withContext(dispatcher) {
        models.releaseIfIdle(minIdleMs = minIdleMs)
    }

    /** Recovery owns only the engine from its failed attempt. Waiting for the
     * shared lease acknowledges native completion before close; a stale request
     * must never dispose a newer request's engine. Null means open never returned. */
    internal suspend fun releaseOwned(resource: AutoCloseable?, initialTicket: Any? = null) = withContext(dispatcher) {
        if (initialTicket != null) models.releaseTicketWhenIdle(initialTicket)
        else if (resource != null) models.releaseResourceWhenIdle(resource)
        Unit
    }

    /** Recovery can reclaim app-owned idle audio in addition to its failed
     * model. Tickets exclude a newer synthesis; active capture is never stopped.
     * Idle speech recognizers go too and reload lazily on the next listen.
     * Failed terminal audio owners remain rooted until close acknowledges. */
    internal suspend fun releaseForMemoryRecovery(resource: AutoCloseable?, initialTicket: Any?, voiceTicket: Any?) {
        releaseOwned(resource, initialTicket)
        withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.example.meowmba.core.audio.LocalVoiceRuntime.tryUnloadIdle(voiceTicket)
            com.example.meowmba.core.audio.AsrMemoryRecovery.shared.unloadIdle()
            check(com.example.meowmba.core.audio.NativeAudioCleanupRegistry.shared.retryFailedOnce()) {
                "Local audio cleanup could not be confirmed. Retry after Stop finishes."
            }
        }
    }

    /** Hold the same native lease across release and a file mutation; no new
     * engine can open the file between an idleness check and unlink. */
    internal suspend fun <T> withModelFilesReleased(block: () -> T): T = withContext(dispatcher) {
        models.withModelFilesReleased(block)
    }

    /** Bundle verification/download may suspend on IO, but promotion must keep
     * the same lease that excludes all native engines until it acknowledges. */
    internal suspend fun <T> withReleasedBundleFiles(block: suspend () -> T): T = withContext(dispatcher) {
        models.withReleasedBundleFiles(block)
    }

    /** Lifecycle cleanup survives ViewModel cancellation and waits for native work to finish. */
    fun requestRelease() {
        val ticket = models.releaseTicket() ?: return
        queueRelease(ticket)
    }

    internal fun requestReleaseOwned(resource: AutoCloseable?, initialTicket: Any? = null) {
        val ticket = initialTicket ?: resource?.let { models.releaseTicket(it) }
        if (ticket != null) queueRelease(ticket)
    }

    private fun queueRelease(ticket: Any) {
        pendingRelease.set(ticket)
        scheduleRelease()
    }

    private fun scheduleRelease() {
        if (!releaseQueued.compareAndSet(false, true)) return
        cleanupScope.launch {
            try {
                pendingRelease.getAndSet(null)?.let { ticket ->
                    runCatching { models.releaseTicketWhenIdle(ticket) }
                }
            } finally {
                releaseQueued.set(false)
                if (pendingRelease.get() != null) scheduleRelease()
            }
        }
    }

    internal fun <T : AutoCloseable> warmUp(key: String, create: () -> T) {
        if (models.isLoaded(key) || models.isBusy) return
        cleanupScope.launch { runCatching { models.withModel(key, create) { } } }
    }
}

/** JVM-testable resource policy; callers keep the lease through native callback completion. */
internal class LocalNativeModelPool(
    private val onUseStarted: () -> Unit = {},
    private val onUseCompleted: (Any?) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()
    @Volatile private var resident: Resident? = null
    @Volatile private var opening: Resident? = null
    @Volatile private var latestUse: Any? = null
    @Volatile private var busy = false
    private class Resident(val key: String, @Volatile var lastCompletedAt: Long) {
        lateinit var resource: AutoCloseable
    }

    val isBusy: Boolean get() = busy
    /** Opaque ownership identity includes an in-flight, unpublished creation. */
    internal fun releaseTicket(): Any? = if (resident != null || opening != null) latestUse else null
    internal fun releaseTicket(resource: AutoCloseable): Any? =
        if (resident?.resource === resource) latestUse else null
    fun isLoaded(key: String? = null): Boolean = resident?.let { key == null || it.key == key } == true
    fun idleMs(key: String? = null, nowMs: Long = clock()): Long {
        val entry = resident?.takeIf { key == null || it.key == key } ?: return Long.MAX_VALUE
        return if (busy) 0 else (nowMs - entry.lastCompletedAt).coerceAtLeast(0)
    }

    suspend fun <T : AutoCloseable, R> withModel(
        key: String,
        create: () -> T,
        canReuse: (T) -> Boolean = { true },
        block: suspend (T) -> R,
    ): R = withModelSuspending(key, { create() }, canReuse, block = block)

    /** Same ownership rules, with suspendable verified-bundle preparation.
     * Closing the old engine precedes both file mutation and cold admission. */
    suspend fun <T : AutoCloseable, R> withModelSuspending(
        key: String,
        create: suspend () -> T,
        canReuse: (T) -> Boolean = { true },
        onlyIfEmpty: Boolean = false,
        block: suspend (T) -> R,
    ): R = withLocalInferenceCancellation {
        currentCoroutineContext()[LocalInferenceCancellation]?.ensureNotStopped()
        mutex.lock()
        try {
            currentCoroutineContext().ensureActive()
            currentCoroutineContext()[LocalInferenceCancellation]?.ensureNotStopped()
            if (onlyIfEmpty && resident != null) throw IllegalStateException("A model is already loaded")
            busy = true
            // Best-effort timer bookkeeping must never change native ownership.
            runCatching { onUseStarted() }
            // A caller may reject an initialized-only engine from an earlier
            // lease. Close it before create rechecks cold admission; otherwise
            // its own allocation would distort that check. Default reuse stays
            // unchanged for MediaPipe and non-Basic callers. Failed close keeps
            // ownership and prevents allocating a second engine.
            val previous = resident
            @Suppress("UNCHECKED_CAST")
            if (previous?.key == key && !canReuse(previous.resource as T)) closeResident()
            if (resident?.key != key) {
                closeResident()
                currentCoroutineContext()[LocalInferenceCancellation]?.ensureNotStopped()
                // Retain a constructed engine even when its caller was cancelled
                // during non-interruptible JNI initialization. Never lose the handle
                // at a withContext return boundary and load a second copy next time.
                // Allocate Java ownership bookkeeping before native creation.
                // A Java OOM after JNI returned must not lose the only handle.
                val candidate = Resident(key, clock())
                latestUse = Any() // allocated before any native creation
                opening = candidate
                try {
                    candidate.resource = create()
                    resident = candidate
                } finally { opening = null }
            } else latestUse = Any() // A later turn can reuse the same engine.
            currentCoroutineContext().ensureActive()
            currentCoroutineContext()[LocalInferenceCancellation]?.ensureNotStopped()
            @Suppress("UNCHECKED_CAST")
            block(checkNotNull(resident).resource as T)
        } finally {
            resident?.lastCompletedAt = clock()
            busy = false
            // Publish completion before unlocking: a newer lease must cancel
            // this timer rather than race an old completion callback after it.
            runCatching { onUseCompleted(releaseTicket()) }
            mutex.unlock()
        }
    }

    /** Does not close an active engine, even when a UI lifecycle call races a job. */
    fun releaseIfIdle(key: String? = null, minIdleMs: Long = 0): Boolean {
        if (!mutex.tryLock()) return false
        return try {
            if (!isLoaded(key) || idleMs(key) < minIdleMs) false else closeResident()
        } finally { mutex.unlock() }
    }

    suspend fun releaseWhenIdle(key: String? = null): Boolean {
        mutex.lock()
        return try { if (isLoaded(key)) closeResident() else false }
        finally { mutex.unlock() }
    }

    internal suspend fun releaseTicketWhenIdle(ticket: Any): Boolean {
        mutex.lock()
        return try { if (latestUse === ticket) closeResident() else false }
        finally { mutex.unlock() }
    }

    internal suspend fun releaseResourceWhenIdle(resource: AutoCloseable): Boolean {
        mutex.lock()
        return try { if (resident?.resource === resource) closeResident() else false }
        finally { mutex.unlock() }
    }

    suspend fun <T> withModelFilesReleased(block: () -> T): T {
        return withReleasedBundleFiles { block() }
    }

    suspend fun <T> withReleasedBundleFiles(block: suspend () -> T): T {
        mutex.lock()
        try {
            currentCoroutineContext().ensureActive()
            closeResident() // Failure retains ownership and never invokes block.
            currentCoroutineContext().ensureActive()
            return block()
        } finally { mutex.unlock() }
    }

    private fun closeResident(): Boolean {
        val entry = resident ?: return false
        // If native destruction fails, retain ownership and propagate the error.
        // Forgetting this handle would let another engine load on top of it.
        entry.resource.close()
        resident = null
        return true
    }
}
