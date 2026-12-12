package com.example.meowmba.ui.companion

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Download jobs share the ViewModel lifetime without changing recognition or microphone selection. */
internal class CompanionVoiceDownloads(
    private val scope: CoroutineScope,
    private val context: () -> Context?,
    private val state: MutableStateFlow<CompanionState>,
    private val refreshAsrBackendState: () -> Unit,
    private val attachAsrEngine: () -> Unit,
    private val attachFinalTranscriptRefiner: () -> Unit,
) {
    private var whisperDownloadJob: Job? = null
    private var whistleDownloadJob: Job? = null

    fun downloadWhisperModel() {
        val ctx = context() ?: return
        if (whisperDownloadJob?.isActive == true) return
        whisperDownloadJob = scope.launch {
            state.value = state.value.copy(voicePackReady = false, voicePackLabel = "Getting Whisper…", voicePackProgress = 0f)
            val store = com.example.meowmba.core.audio.VoiceModelStore(ctx)
            val result = runCatching {
                store.ensureAsr { fraction, label ->
                    state.value = state.value.copy(voicePackLabel = label, voicePackProgress = fraction)
                }.getOrThrow()
                store.ensureWhisper { fraction, label ->
                    state.value = state.value.copy(voicePackLabel = label, voicePackProgress = fraction)
                }.getOrThrow()
            }
            if (result.exceptionOrNull() is kotlinx.coroutines.CancellationException) throw result.exceptionOrNull()!!
            state.value = state.value.copy(
                voicePackReady = result.isSuccess,
                voicePackLabel = result.fold({ "Whisper ready" }, { com.example.meowmba.core.audio.VoicePackIssue.label(it) }),
                voicePackProgress = null,
            )
            refreshAsrBackendState()
            attachAsrEngine()
            attachFinalTranscriptRefiner()
        }
    }

    /** Repairs the included weights without a download. Selection and microphone consent are unchanged. */
    fun downloadWhistleModel() {
        val ctx = context() ?: return
        if (whistleDownloadJob?.isActive == true) return
        whistleDownloadJob = scope.launch {
            state.update { it.copy(whistleProgress = 0f, whistleMessage = "Preparing included Whistle…") }
            try {
                val result = com.example.meowmba.core.audio.WhistleModelStore(ctx).ensureBundled { fraction, label ->
                    state.update { it.copy(whistleProgress = fraction, whistleMessage = label) }
                }
                state.update { it.copy(whistleMessage = result.fold(
                    { "Whistle ready · offline" },
                    { "Included Whistle could not be prepared. Try repair again or update Meow." },
                )) }
                refreshAsrBackendState()
                attachFinalTranscriptRefiner()
            } finally {
                state.update { it.copy(whistleProgress = null) }
            }
        }
    }

}
