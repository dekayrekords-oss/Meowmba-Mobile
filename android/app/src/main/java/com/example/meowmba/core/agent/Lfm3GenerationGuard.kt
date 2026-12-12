package com.example.meowmba.core.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Polling must not share the single JNI dispatcher: prefill can block that
 * thread. This one-turn child only signals native cancellation; the caller
 * keeps its engine lease until JNI returns and this child has acknowledged.
 * The cancel callback must fence this exact generation, including before begin.
 * Sampling is a cooperative safeguard, not an OS allocation or thermal cap. */
internal class Lfm3GenerationGuard(
    private val readSafety: () -> Unit,
    private val cancelNative: () -> Unit,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val intervalMs: Long = 500,
) {
    private val used = AtomicBoolean()
    private val failure = AtomicReference<Throwable?>()
    private var monitor: Job? = null

    init { require(intervalMs > 0) }

    suspend fun <T> protect(block: suspend (Lfm3GenerationGuard) -> T): T = coroutineScope {
        currentCoroutineContext().ensureActive()
        check(used.compareAndSet(false, true)) { "A generation guard cannot be reused" }
        poll()
        currentCoroutineContext().ensureActive()
        ensureSafe()
        monitor = launch(dispatcher) {
            while (isActive) {
                delay(intervalMs)
                poll()
                if (failure.get() != null) return@launch
            }
        }
        try {
            val result = block(this@Lfm3GenerationGuard)
            finish()
            result
        } finally {
            // Do not translate block/collector exceptions. Flow must preserve
            // a downstream failure even when a safety sample races that emit.
            withContext(NonCancellable) { monitor?.cancelAndJoin() }
        }
    }

    fun ensureSafe() { failure.get()?.let { throw it } }

    /** Wrap only JNI work, never an emit or collector/history callback. The
     * pinned bridge has three fixed abort messages; other exceptions and all
     * Errors keep their identity instead of being mislabeled as admission. */
    suspend fun <T> nativeCall(block: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        ensureSafe()
        try {
            val result = block()
            currentCoroutineContext().ensureActive()
            ensureSafe()
            return result
        } catch (error: Throwable) {
            if (error is Error) throw error
            // Explicit Stop cancels this turn's Job. It takes priority over a
            // simultaneous watchdog reason, including a JNI abort exception.
            currentCoroutineContext().ensureActive()
            if (error is CancellationException && error.message in NATIVE_ABORT_MESSAGES) {
                failure.get()?.let { throw it }
            }
            throw error
        }
    }

    /** Call before committing history or publishing Complete. Once joined,
     * no late sample can cancel this or a later generation during UI delivery. */
    suspend fun finish() {
        withContext(NonCancellable) { monitor?.cancelAndJoin() }
        currentCoroutineContext().ensureActive()
        ensureSafe()
    }

    private fun poll() {
        try { readSafety() }
        catch (error: Throwable) {
            if (failure.compareAndSet(null, error)) runCatching(cancelNative)
        }
    }

    private companion object {
        val NATIVE_ABORT_MESSAGES = setOf(
            "LFM3 generation was cancelled",
            "LFM3 generation was cancelled before begin",
            "LFM3 generation was cancelled during begin",
        )
    }
}
