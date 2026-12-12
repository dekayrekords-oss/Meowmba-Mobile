package com.example.meowmba.ui.companion

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** One UI-owned model mutation at a time. This helper never owns a native handle or file.
 * Callbacks must be short/non-blocking; the lock orders completion state and UI notifications.
 * Cancel requests do not release ownership until the coroutine's actual cleanup completes.
 */
internal class LocalModelLibraryOperations(
    private val scope: CoroutineScope,
    private val onImportRunning: (Boolean) -> Unit,
    private val onMessage: (String) -> Unit,
) {
    private val lock = Any()
    private var operationJob: Job? = null
    private var modelImportJob: Job? = null

    val isBusy: Boolean get() = synchronized(lock) { operationJob != null }

    fun start(label: String, importing: Boolean = false, block: suspend () -> Unit): Boolean {
        val job = synchronized(lock) {
            if (operationJob != null) {
                message("Another local model operation is still running. Wait for it to finish.")
                return false
            }
            if (scope.coroutineContext[Job]?.isActive == false) {
                message("$label cancelled.")
                return false
            }
            lateinit var created: Job
            created = scope.launch(start = CoroutineStart.LAZY) {
                try { block() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) {
                    synchronized(lock) {
                        if (operationJob === created) message(error.message?.takeIf { it.isNotBlank() } ?: "$label failed.")
                    }
                }
            }
            operationJob = created
            if (importing) {
                modelImportJob = created
                importRunning(true)
            }
            // Register after publishing ownership/flag. A cancelled parent or a
            // reentrant Cancel before start can complete a LAZY job immediately.
            created.invokeOnCompletion { cause ->
                synchronized(lock) {
                    if (operationJob === created) {
                        // Keep the old operation fence through notifications so
                        // an old callback cannot clear a newly admitted operation.
                        if (modelImportJob === created) {
                            modelImportJob = null
                            importRunning(false)
                        }
                        if (cause is CancellationException) message("$label cancelled.")
                        operationJob = null
                    }
                }
            }
            created
        }
        job.start()
        return true
    }

    fun cancelImport(): Boolean = synchronized(lock) {
        val job = modelImportJob?.takeUnless { it.isCompleted } ?: return false
        message("Cancelling model import…")
        job.cancel(CancellationException("Model import cancelled"))
        true
    }

    // UI callback failures must not strand the operation lease or escape a Job
    // completion handler. Actual block failures still reach the message callback.
    private fun importRunning(value: Boolean) { runCatching { onImportRunning(value) } }
    private fun message(value: String) { runCatching { onMessage(value) } }
}
