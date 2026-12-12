package com.example.meowmba.core.agent

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/** Admission or an active safety pause is recoverable without a cloud request. */
internal class BasicChatUnavailable(val reason: Reason, detail: String) : IllegalStateException(detail) {
    enum class Reason { MEMORY, TEMPERATURE }
}

/** Local app help remains available on phones that cannot safely admit the bundled AI. */
internal object BasicChatRecovery {
    fun explanation(reason: BasicChatUnavailable.Reason): String {
        val condition = when (reason) {
            BasicChatUnavailable.Reason.MEMORY -> "there isn't enough available memory"
            BasicChatUnavailable.Reason.TEMPERATURE -> "the phone needs to cool down"
        }
        // Spoken aloud after a voice turn, so it stays short and plain (2026-12-09 Fold test).
        val fix = when (reason) {
            BasicChatUnavailable.Reason.MEMORY -> "Close a couple of apps and ask me again."
            BasicChatUnavailable.Reason.TEMPERATURE -> "Give it a minute and ask me again."
        }
        return "AI chat is paused because $condition, so I didn't answer. $fix " +
            "\"Open Settings\" and \"How do I use Flow?\" still work."
    }

    fun stream(onUnavailable: () -> Unit = {}, primary: () -> Flow<ModelResponse>): Flow<ModelResponse> = flow {
        emitAll(primary())
    }.catch { error ->
        // Only an explicit safety refusal becomes app help. Native failures,
        // cancellation and downstream persistence/UI exceptions keep their semantics.
        if (error is BasicChatUnavailable) {
            onUnavailable()
            emit(ModelResponse.Error(explanation(error.reason)))
        }
        else throw error
    }
}
