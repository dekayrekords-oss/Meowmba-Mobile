package com.example.meowmba.core.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext

/** A deliberate admission refusal, distinct from an allocation failure. The
 * values belong to the failed sample, not a later estimate of reclaimed RAM. */
internal class LocalMemoryAdmission(
    val specLabel: String,
    val availableBytes: Long,
    val requiredBytes: Long,
) : IllegalStateException(
    "$specLabel is paused: Android reports ${availableBytes.coerceAtLeast(0) / MIB} MiB available; " +
        "this profile requires ${requiredBytes.coerceAtLeast(0) / MIB} MiB. No cloud fallback was used."
) {
    private companion object { const val MIB = 1024L * 1024 }
}

internal enum class LocalMemoryFailureKind { ADMISSION, ALLOCATION }

/** App-controlled status, never model text or an acknowledgement of an action. */
internal data class RecoveryNotice(val kind: LocalMemoryFailureKind, val stage: Stage) {
    enum class Stage { RELEASED, RETRYING }

    val message: String get() = when (stage) {
        Stage.RELEASED -> when (kind) {
            LocalMemoryFailureKind.ADMISSION ->
                "The local AI memory check paused this request. Local model cleanup finished; checking whether one retry is safe."
            LocalMemoryFailureKind.ALLOCATION ->
                "Local AI ran out of memory. Local model cleanup finished; checking whether one retry is safe."
        }
        Stage.RETRYING -> "Retrying your local request once after cleanup and a new safety check."
    }
}

internal class LocalMemoryRecoveryFailed(
    val kind: LocalMemoryFailureKind,
    val retried: Boolean,
    val afterOutput: Boolean,
    val stopReason: StopReason,
    cause: Throwable,
    val recoveryFailure: Throwable? = null,
) : IllegalStateException(messageFor(kind, stopReason, recoveryFailure), cause) {
    enum class StopReason { AFTER_OUTPUT, UNSAFE_ADMISSION, CLEANUP_FAILED, RETRY_EXHAUSTED, INPUT_CONTEXT_UNAVAILABLE }

    companion object {
        private fun messageFor(kind: LocalMemoryFailureKind, reason: StopReason, failure: Throwable?): String {
            val problem = when (kind) {
                LocalMemoryFailureKind.ADMISSION -> "Local AI was paused by its memory check. "
                LocalMemoryFailureKind.ALLOCATION -> "Local AI ran out of memory while preparing or running the model. "
            }
            return problem + when (reason) {
                StopReason.AFTER_OUTPUT ->
                    "Local model cleanup finished. Output was already delivered, so this request was not restarted. Retry your message when it is safe."
                StopReason.UNSAFE_ADMISSION -> {
                    val detail = when (failure) {
                        is LocalMemoryAdmission -> " ${failure.message}"
                        is BasicChatUnavailable -> if (failure.reason == BasicChatUnavailable.Reason.TEMPERATURE)
                            " Let the phone cool before retrying."
                        else " ${failure.message}"
                        else -> ""
                    }
                    "Local model cleanup finished, but safe admission is still unavailable. No automatic retry was made." + detail
                }
                StopReason.CLEANUP_FAILED ->
                    "Local model release could not be confirmed. Nothing else was loaded. Retry only after local cleanup succeeds."
                StopReason.RETRY_EXHAUSTED ->
                    "Local model cleanup finished after one retry. It still could not finish, so automatic recovery stopped."
                StopReason.INPUT_CONTEXT_UNAVAILABLE ->
                    "Local model cleanup finished, but the request's previous local context could not be preserved. It was not automatically restarted. Please send your message again."
            }
        }
    }
}

/** Recovery is allowed only for an upstream, typed memory failure. [release]
 * must await native cancellation/worker acknowledgement and destruction under
 * the shared lease; scheduling cleanup is not acknowledgement. A failed release
 * must retain ownership and throw. [admission] then samples the real safety
 * policy again; the next [primary] must also recheck it under its model lease.
 * [canReplay] must be false when the original bounded input/context could not
 * be retained. Cleanup still runs, but a changed request is never substituted.
 *
 * Cleanup precedes even status delivery, so an allocating status callback or a
 * cancelled/failed collector cannot prevent release. No GC, other-process kill,
 * threshold change, cloud fallback or retry loop is hidden here. */
internal object LocalMemoryRecovery {
    fun <T> stream(
        primary: () -> Flow<T>,
        isPublishedOutput: (T) -> Boolean,
        notice: (RecoveryNotice) -> T,
        release: suspend () -> Unit,
        admission: suspend () -> Unit,
        canReplay: () -> Boolean = { true },
    ): Flow<T> = flow {
        var publishedOutput = false
        for (attempt in 0..1) {
            var memoryFailure: Throwable? = null
            // Keep both the factory and collection upstream of catch. Flow's
            // exception transparency excludes emit/collector failures below.
            flow { emitAll(primary()) }.catch { error ->
                if (kindOf(error) == null) throw error
                memoryFailure = error
            }.collect { value ->
                if (isPublishedOutput(value)) publishedOutput = true
                emit(value)
            }
            val failure = memoryFailure ?: return@flow
            val kind = checkNotNull(kindOf(failure))
            val retried = attempt == 1

            try {
                // A Stop that races memory failure must still await the owned
                // native release. It must never authorize another allocation.
                withContext(NonCancellable) { release() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (cleanup: Throwable) {
                currentCoroutineContext().ensureActive()
                throw LocalMemoryRecoveryFailed(kind, retried, publishedOutput,
                    LocalMemoryRecoveryFailed.StopReason.CLEANUP_FAILED, failure, cleanup)
            }
            currentCoroutineContext().ensureActive()
            if (publishedOutput) throw LocalMemoryRecoveryFailed(kind, retried, true,
                LocalMemoryRecoveryFailed.StopReason.AFTER_OUTPUT, failure)
            if (retried) throw LocalMemoryRecoveryFailed(kind, true, false,
                LocalMemoryRecoveryFailed.StopReason.RETRY_EXHAUSTED, failure)
            val replayable = canReplay()
            currentCoroutineContext().ensureActive()
            if (!replayable) throw LocalMemoryRecoveryFailed(kind, false, false,
                LocalMemoryRecoveryFailed.StopReason.INPUT_CONTEXT_UNAVAILABLE, failure)

            emit(notice(RecoveryNotice(kind, RecoveryNotice.Stage.RELEASED)))
            currentCoroutineContext().ensureActive()
            try {
                admission()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (unsafe: Throwable) {
                currentCoroutineContext().ensureActive()
                val knownRefusal = kindOf(unsafe) != null ||
                    (unsafe is BasicChatUnavailable && unsafe.reason == BasicChatUnavailable.Reason.TEMPERATURE)
                if (!knownRefusal) throw unsafe
                throw LocalMemoryRecoveryFailed(kind, false, false,
                    LocalMemoryRecoveryFailed.StopReason.UNSAFE_ADMISSION, failure, unsafe)
            }
            currentCoroutineContext().ensureActive()
            emit(notice(RecoveryNotice(kind, RecoveryNotice.Stage.RETRYING)))
            currentCoroutineContext().ensureActive()
        }
    }

    internal fun kindOf(error: Throwable): LocalMemoryFailureKind? = when (error) {
        is OutOfMemoryError -> LocalMemoryFailureKind.ALLOCATION
        is LocalMemoryAdmission -> LocalMemoryFailureKind.ADMISSION
        is BasicChatUnavailable -> if (error.reason == BasicChatUnavailable.Reason.MEMORY)
            LocalMemoryFailureKind.ADMISSION else null
        else -> null
    }
}
