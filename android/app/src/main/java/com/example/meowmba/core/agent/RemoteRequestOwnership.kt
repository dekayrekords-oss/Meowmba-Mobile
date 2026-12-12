package com.example.meowmba.core.agent

import io.ktor.client.request.HttpRequestBuilder
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Ktor's engine call is not a structured child of its awaiting API caller.
 * Capture the request-specific parent before dispatch: Ktor retains it when it
 * clones statements, and parents lifecycle/engine Jobs beneath it. The provider
 * lease must await that Job too, not merely its own cancelled coroutine.
 */
internal class RemoteRequestOwnership(
    private val forbiddenJobs: List<Job>,
    private val reportPending: () -> Unit,
) {
    private val lock = Any()
    private val requests = mutableSetOf<Job>()

    fun capture(builder: HttpRequestBuilder) {
        val request = builder.executionContext
        check(forbiddenJobs.none { it === request }) { "Expected a request-specific execution context" }
        synchronized(lock) { requests.add(request) }
    }

    suspend fun awaitCompletion() = withContext(NonCancellable) {
        val pending = synchronized(lock) { requests.toList() }
        // Cancel every request before waiting, including completed controller
        // attempts. These Jobs belong only to this call, never the global client.
        pending.forEach { it.cancel() }
        for (request in pending) {
            if (withTimeoutOrNull(ACK_DIAGNOSTIC_MS) { request.join(); true } != true) {
                // Quarantine rather than closing the client under live cleanup.
                // close() remains nonblocking; this background lease stays held.
                runCatching(reportPending)
                request.join()
            }
        }
    }

    private companion object { const val ACK_DIAGNOSTIC_MS = 5_000L }
}
