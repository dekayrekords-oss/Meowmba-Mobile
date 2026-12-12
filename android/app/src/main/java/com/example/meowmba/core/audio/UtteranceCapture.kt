package com.example.meowmba.core.audio

import android.speech.SpeechRecognizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * One spoken *turn*, stitched from however many recognizer sessions it takes.
 *
 * Android's recognizer decides on its own when you have finished talking, and it decides
 * after roughly a second of quiet. Think mid-sentence — "sell my… uh… the Fender" — and it
 * ends the session, hands back half a sentence, and the companion answers the wrong
 * question. The `EXTRA_SPEECH_INPUT_*_SILENCE_LENGTH_MILLIS` hints exist for exactly this
 * and are documented as *not guaranteed*; on this device they are ignored, which is why
 * setting them was not enough.
 *
 * So endpointing is done here instead, over the top of the platform's:
 *
 *  - a session ending is treated as a **pause**, not as the end of the turn: the text is
 *    banked and a new session starts immediately;
 *  - the turn ends only after [silenceToFinishMs] with nothing new heard — measured from
 *    the last partial or result, not from when a session happened to close;
 *  - "nothing heard" errors (NO_MATCH, SPEECH_TIMEOUT) are the *normal* way a pause
 *    reports itself, so they restart rather than fail, as long as the pause is still
 *    short and the turn has not run past [maxUtteranceMs].
 *
 * Real errors (permission, busy, dead recognizer) pass straight through — a broken mic
 * must still look broken.
 */
class UtteranceCapture(
    private val engine: SpeechEngine,
    private val scope: CoroutineScope,
    /** Text already finalized by the session that promoted idle listening into a turn. */
    private val initialText: String = "",
    private val initialAudio: CapturedSpeechAudio? = null,
    /** Quiet needed before the turn is considered over. */
    private val silenceToFinishMs: Long = SILENCE_TO_FINISH_MS,
    /** Semantic override for the post-result hold; always bounded by [silenceToFinishMs]. */
    private val endpointDelayFor: (String) -> Long = { silenceToFinishMs },
    /** Hard cap, so a stuck recognizer cannot listen forever. */
    private val maxUtteranceMs: Long = MAX_UTTERANCE_MS,
    /** How long to wait for the user to start at all before giving up. */
    private val initialSilenceMs: Long = INITIAL_SILENCE_MS,
    /**
     * Ends the turn immediately when the text so far is unambiguously complete.
     *
     * Waiting out the pause is right for a sentence still being formed and wrong for
     * "stop" — being told to stop and then carrying on listening for another two and a
     * half seconds is the one case where patience reads as not obeying.
     */
    private val finishEarlyWhen: (String) -> Boolean = { false },
    /** Injectable clock; tests drive time instead of sleeping through it. */
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
    private val reuseSession: Boolean = false,
) {

    private val segments = mutableListOf<String>()
    private val audioSegments = mutableListOf<CapturedSpeechAudio>()
    private val _live = MutableStateFlow("")

    /** Everything heard so far this turn, including the in-progress partial. */
    val live: StateFlow<String> = _live.asStateFlow()

    private var onFinal: ((String) -> Unit)? = null
    private var onError: ((Int) -> Unit)? = null

    private var startedAt = 0L
    private var lastVoiceAt = 0L
    private var restarts = 0
    private var finished = false
    private var heardFinalEnginePreview = false
    private var heardSpeechAudio = false
    private var finishingInput = false
    private var submitAt: Long? = null
    private var reusePending = false
    private var sessionGeneration = 0L

    private var watchdog: Job? = null
    private var partialJob: Job? = null

    /** True while a turn is being captured. */
    val isCapturing: Boolean get() = !finished && startedAt != 0L

    fun start(onFinal: (String) -> Unit, onError: (Int) -> Unit) {
        this.onFinal = onFinal
        this.onError = onError
        segments.clear()
        audioSegments.clear()
        initialText.trim().takeIf { it.isNotEmpty() }?.let { segments += it }
        initialAudio?.takeIf { it.isUsable }?.let { audioSegments += it }
        _live.value = ""
        startedAt = now()
        lastVoiceAt = startedAt
        restarts = 0
        finished = false
        heardFinalEnginePreview = false
        heardSpeechAudio = false
        finishingInput = false
        submitAt = null
        reusePending = reuseSession

        // Partial words update the pause timer during a platform recognition session.
        partialJob?.cancel()
        partialJob = scope.launch {
            engine.partialResults.collect { partial ->
                if (finished) return@collect
                if (partial.isBlank()) {
                    // Endpointed local recognizers retract unstable previews
                    // and clear them while refining. Don't leave the old words
                    // on screen, and don't mistake that clear for no speech.
                    if (engine.deliversFinalResults) _live.value = segments.joinToString(" ")
                    return@collect
                }
                if (engine.deliversFinalResults) heardFinalEnginePreview = true
                lastVoiceAt = now()
                _live.value = (segments + partial).joinToString(" ")
            }
        }

        watchdog?.cancel()
        watchdog = scope.launch {
            var finalizingAt: Long? = null
            while (isActive && !finished) {
                delay(TICK_MS)
                if (engine.hasActiveSpeechAudio) {
                    heardSpeechAudio = true
                    lastVoiceAt = now()
                }
                val quiet = now() - lastVoiceAt
                val elapsed = now() - startedAt
                if (engine.finalizationPending) {
                    if (finalizingAt == null) finalizingAt = now()
                } else finalizingAt = null
                when {
                    submitAt?.let { now() - it >= MAX_FINALIZATION_MS } == true ||
                        finalizingAt?.let { now() - it >= MAX_FINALIZATION_MS } == true ->
                        fail(SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                    engine.finalizationPending -> Unit
                    // A recorder that accepted submit owns finalization until its
                    // callback or the deadline above. Never execute its draft.
                    finishingInput -> Unit
                    // Said something (final or still sitting in a partial), then
                    // stopped. Partials are the only record AiAi keeps on a hang
                    // — if we wait for a segment here the words are discarded.
                    hasSpeech() && quiet >= watchdogSilence() &&
                        (!engine.deliversFinalResults || segments.isNotEmpty()) -> finish()
                    // Never said anything at all.
                    !hasSpeech() && quiet >= initialSilenceMs ->
                        fail(SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                    elapsed >= maxUtteranceMs -> when {
                        heardSpeechAudio && engine.deliversFinalResults -> finishNow()
                        hasSpeech() -> finish()
                        else -> fail(SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                    }
                }
            }
        }

        listen()
    }

    /** Abandons the turn without delivering anything. */
    fun cancel() {
        if (finished) return
        finished = true
        watchdog?.cancel()
        partialJob?.cancel()
        sessionGeneration++
        runCatching { engine.stopListening() }
    }

    /** A second mic tap means submit recorded speech; cancellation remains separate. */
    fun finishNow() {
        if (finished) return
        if (finishingInput) { cancel(); onError?.invoke(SpeechRecognizer.ERROR_NO_MATCH); return }
        finishingInput = true
        submitAt = now()
        try {
            if (!engine.finishInput()) finish()
        } catch (e: SecurityException) {
            fail(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
        } catch (e: Exception) {
            fail(SpeechRecognizer.ERROR_AUDIO)
        }
    }

    private fun listen() {
        val generation = ++sessionGeneration
        val result: (String) -> Unit = { if (generation == sessionGeneration && !finished) onSessionResult(it) }
        val error: (Int) -> Unit = { if (generation == sessionGeneration && !finished) onSessionError(it) }
        try {
            if (reusePending) {
                reusePending = false
                engine.swapCallbacks(onResult = result, onError = error)
            } else engine.startListening(onResult = result, onError = error)
        } catch (e: SecurityException) {
            fail(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
        } catch (e: Exception) {
            fail(SpeechRecognizer.ERROR_AUDIO)
        }
    }

    private fun onSessionResult(text: String) {
        if (finished) return
        bankAudioSegment()
        val trimmed = text.trim()
        if (trimmed.isEmpty() && engine.continuousCapture && !finishingInput) {
            if (heardSpeechAudio || engine.hasActiveSpeechAudio) fail(SpeechRecognizer.ERROR_NO_MATCH)
            return
        }
        if (finishingInput && trimmed.isEmpty()) {
            fail(SpeechRecognizer.ERROR_NO_MATCH)
            return
        }
        if (trimmed.isNotEmpty() && trimmed != segments.lastOrNull()) {
            segments += trimmed
            lastVoiceAt = now()
            _live.value = segments.joinToString(" ")
        }
        if (engine.deliversFinalResults && segments.isNotEmpty()) {
            finish()
            return
        }
        // Checked on completed sessions only. A partial can say "stop" on its way to
        // "stop by the store", and acting on that would cut the user off — which is the
        // whole problem this class exists to fix.
        if (segments.isNotEmpty() && finishEarlyWhen(segments.joinToString(" "))) {
            finish()
            return
        }
        // A result is the recognizer's opinion that the turn ended. It is only a pause
        // until the quiet has actually lasted long enough, so keep the mic open.
        if (now() - lastVoiceAt >= requiredSilence()) finish() else restart()
    }

    private fun onSessionError(code: Int) {
        if (finished) return
        if (code == SpeechCaptureFeedback.TOO_QUIET) {
            fail(code)
            return
        }
        val heardNothing = code == SpeechRecognizer.ERROR_NO_MATCH ||
            code == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
        if (!heardNothing) {
            // A genuine failure. But the user may already have said something this turn
            // before it hit: AiAi delivers a result and then a late
            // ERROR_SERVER_DISCONNECTED (the restart's destroy racing the service's
            // final callbacks), and failing there throws a complete utterance away.
            // Deliver what was heard — never discard real words for a transport hiccup.
            bankLivePartial()
            if (segments.isNotEmpty()) {
                finish()
                return
            }
            fail(code)
            return
        }
        // AiAi on this device ends a session that HEARD speech with
        // ERROR_NO_MATCH and no final result — the partials are the only
        // record of what was said, and without banking them the whole turn
        // is silently discarded ("voice chat never answers").
        // Do not bump lastVoiceAt here: the partial already stamped the
        // clock when it arrived. Resetting it on every quiet error would
        // keep the turn open forever.
        bankLivePartial()
        val quietAfter = now() - lastVoiceAt
        when {
            // Semantic endpointing (operator): short finished phrases ("to Sam")
            // commit fast; unfinished speech ("send a message to") waits longer.
            // Bounded by silenceToFinishMs so a hang still ends.
            segments.isNotEmpty() && quietAfter >= requiredSilence() -> finish()
            segments.isEmpty() && quietAfter >= initialSilenceMs -> fail(code)
            else -> restart()
        }
    }

    private fun restart() {
        if (finished) return
        if (++restarts > MAX_RESTARTS) {
            if (hasSpeech()) finish() else fail(SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
            return
        }
        // Straight back in: every millisecond here is a millisecond of deafness, and words
        // spoken in the gap are gone for good.
        listen()
    }

    /** True once the microphone or recognizer has picked up speech. */
    fun hasHeardSpeech(): Boolean = hasSpeech()

    fun capturedAudio(): CapturedSpeechAudio? {
        if (audioSegments.isEmpty()) return null
        val rate = audioSegments.first().sampleRate
        val compatible = audioSegments.filter { it.sampleRate == rate && it.pcm16.isNotEmpty() }
        if (compatible.isEmpty()) return null
        val joined = ShortArray(compatible.sumOf { it.pcm16.size })
        var at = 0
        compatible.forEach { segment -> segment.pcm16.copyInto(joined, at); at += segment.pcm16.size }
        return CapturedSpeechAudio(joined, rate)
    }

    /** operator's semantic endpointing: how long the given text still gets to speak. */
    // A restarted platform session can sit silent without another callback.
    // A new partial still deserves the full hang timeout, even after it clears.
    private fun watchdogSilence(): Long =
        if (segments.isNotEmpty() && !engine.deliversFinalResults &&
            engine.partialResults.value.isBlank() && _live.value == segments.joinToString(" "))
            requiredSilence() else silenceToFinishMs

    private fun requiredSilence(): Long = endpointDelayFor(segments.joinToString(" "))
        .coerceIn(250L, silenceToFinishMs)

    private fun hasSpeech(): Boolean =
        segments.isNotEmpty() || _live.value.isNotBlank() || heardFinalEnginePreview ||
            heardSpeechAudio || engine.hasActiveSpeechAudio

    /**
     * Promote the in-progress partial into [segments] so a hang or empty
     * terminal still delivers what the user said. [_live] is already
     * `segments + current partial`, so replacing the bank with it is the
     * full utterance, not a duplicate.
     */
    private fun bankLivePartial(): Boolean {
        if (engine.deliversFinalResults) return segments.isNotEmpty()
        val live = _live.value.trim()
        if (live.isEmpty()) return segments.isNotEmpty()
        val banked = segments.joinToString(" ").trim()
        if (live == banked) return segments.isNotEmpty()
        segments.clear()
        segments += live
        _live.value = live
        return true
    }

    private fun finish() {
        if (finished) return
        finished = true
        watchdog?.cancel()
        partialJob?.cancel()
        sessionGeneration++
        runCatching { engine.stopListening() }
        bankLivePartial()
        bankAudioSegment()
        val text = segments.joinToString(" ").trim()
        if (text.isEmpty()) {
            onError?.invoke(SpeechRecognizer.ERROR_NO_MATCH)
        } else {
            onFinal?.invoke(text)
        }
    }

    private fun bankAudioSegment() {
        val captured = (engine as? SpeechAudioCapture)?.snapshotCapturedAudio()
            ?.takeIf { it.isUsable } ?: return
        val duplicate = audioSegments.lastOrNull()?.let { last ->
            last.sampleRate == captured.sampleRate && last.pcm16.contentEquals(captured.pcm16)
        } == true
        if (!duplicate) audioSegments += captured
    }

    private fun fail(code: Int) {
        if (finished) return
        finished = true
        watchdog?.cancel()
        partialJob?.cancel()
        sessionGeneration++
        runCatching { engine.stopListening() }
        onError?.invoke(code)
    }

    companion object {
        /**
         * Long enough to think mid-sentence, short enough that finishing a sentence does
         * not feel like waiting for a reply. Two and a half seconds is roughly the pause
         * people take before "…um", and well past the ~1s the platform ends on.
         */
        const val SILENCE_TO_FINISH_MS = 2_500L

        /** Nobody speaks one turn for this long; a stuck session must not hold the mic. */
        const val MAX_UTTERANCE_MS = 45_000L

        /** Tapping the mic and saying nothing should give up reasonably quickly. */
        const val INITIAL_SILENCE_MS = 8_000L
        const val MAX_FINALIZATION_MS = 20_000L

        private const val TICK_MS = 200L

        /** Backstop against a recognizer that errors instantly, forever. */
        private const val MAX_RESTARTS = 40
    }
}
