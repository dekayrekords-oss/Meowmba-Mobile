package com.example.meowmba.core.download

import kotlinx.coroutines.CancellationException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** A failed optional download must end its progress state so the same row can retry. */
object ModelDownloadRecovery {
    const val INTERRUPTED = "Download interrupted. Retry the download when online."
    const val CANCELLED = "Download cancelled. You can retry when ready."

    fun failureMessage(error: Throwable): String {
        var cause: Throwable? = error
        repeat(16) {
            when (cause) {
                is CancellationException -> return CANCELLED
                is UnknownHostException -> return "Cannot reach the model server. Check your internet connection or DNS, then Retry. Downloads are optional."
                is ConnectException, is SocketTimeoutException -> return "The model server is unavailable. Check your connection, then Retry. Downloads are optional."
            }
            val next = cause?.cause
            if (next == null || next === cause) return error.message?.takeIf { it.isNotBlank() } ?: INTERRUPTED
            cause = next
        }
        return error.message?.takeIf { it.isNotBlank() } ?: INTERRUPTED
    }

    /** Includes service/process loss: a leftover .part file alone never proves a live transfer. */
    fun interrupted(statusFileName: String, active: Boolean, error: String?, expectedFileName: String): String? =
        when {
            // A denied Cancel dispatch can carry a warning while its writer
            // still owns the transfer. Keep progress and Cancel available.
            statusFileName == expectedFileName && active -> null
            statusFileName == expectedFileName && error != null -> error
            else -> INTERRUPTED
        }
}
