package com.example.meowmba.core.audio

import java.util.Locale

/**
 * Decides only whether a non-echo partial can pause playback. It never treats a
 * draft as a final utterance, invokes a tool, or persists/logs transcript content.
 * A candidate temporarily retains at most 256 normalized characters.
 * The caller owns engine/generation/state fencing and subsequent final capture.
 *
 * Ordinary speech must retain a meaningful prefix for [stableMs]. An explicit
 * wake/Stop candidate keeps the existing immediate response, after echo checks.
 * Only one interruption is emitted until the owning watch calls [reset].
 */
class BargeInPartialPolicy(
    val stableMs: Long = DEFAULT_STABLE_MS,
    private val minimumNovelChars: Int = 8,
) {
    init {
        require(stableMs in 150..2_000)
        require(minimumNovelChars in 8..MAX_CANDIDATE_CHARS)
    }

    enum class Reason { BLANK, TOO_SHORT, TOO_LONG, ECHO, CANDIDATE, STABLE, EXPLICIT, ALREADY_TRIGGERED }
    data class Decision(val trigger: Boolean, val reason: Reason, val normalizedChars: Int)

    private var candidate: String? = null
    private var candidateSinceMs: Long = 0
    private var triggered = false

    @Synchronized
    fun observe(partial: String, echo: Boolean, nowMs: Long, explicit: Boolean = false): Decision {
        if (triggered) return Decision(false, Reason.ALREADY_TRIGGERED, 0)
        if (partial.length > MAX_INPUT_CHARS) return reject(Reason.TOO_LONG, MAX_CANDIDATE_CHARS + 1)
        val normalized = partial.lowercase(Locale.ROOT).replace(NON_WORD, " ").trim()
        if (normalized.isEmpty()) return reject(Reason.BLANK, 0)
        if (normalized.length > MAX_CANDIDATE_CHARS) return reject(Reason.TOO_LONG, normalized.length)
        if (echo) return reject(Reason.ECHO, normalized.length)
        if (explicit) {
            if (normalized.length < 3) return reject(Reason.TOO_SHORT, normalized.length)
            triggered = true
            candidate = null
            return Decision(true, Reason.EXPLICIT, normalized.length)
        }
        val words = normalized.split(' ').filter { word -> word.any { it.isLetter() } }
        if (normalized.length < minimumNovelChars || words.size < 2) {
            return reject(Reason.TOO_SHORT, normalized.length)
        }
        val previous = candidate
        val keepsPrefix = previous != null && (normalized == previous || normalized.startsWith("$previous "))
        if (!keepsPrefix || nowMs < candidateSinceMs) {
            candidateSinceMs = nowMs
        }
        candidate = normalized
        if (keepsPrefix && nowMs >= candidateSinceMs && nowMs - candidateSinceMs >= stableMs) {
            triggered = true
            candidate = null
            return Decision(true, Reason.STABLE, normalized.length)
        }
        return Decision(false, Reason.CANDIDATE, normalized.length)
    }

    /** Retire candidates when the owning watch stops, changes engine or transfers. */
    @Synchronized
    fun reset() {
        candidate = null
        candidateSinceMs = 0
        triggered = false
    }

    /** A genuine final already owns endpoint stability. Apply the same selected
     * phrase length/noise/echo limits, without delaying or executing a draft. */
    fun acceptsFinal(text: String, echo: Boolean, explicit: Boolean = false): Boolean {
        if (echo || text.length > MAX_INPUT_CHARS) return false
        val normalized = text.lowercase(Locale.ROOT).replace(NON_WORD, " ").trim()
        if (normalized.isEmpty() || normalized.length > MAX_CANDIDATE_CHARS) return false
        if (explicit) return normalized.length >= 3
        return normalized.length >= minimumNovelChars &&
            normalized.split(' ').count { word -> word.any { it.isLetter() } } >= 2
    }

    private fun reject(reason: Reason, chars: Int): Decision {
        candidate = null
        candidateSinceMs = 0
        return Decision(false, reason, chars)
    }

    companion object {
        /** Settings sensitivity changes phrase evidence, not microphone gain,
         * platform VAD, audio routing or any thermal/memory protection. */
        fun forSensitivity(sensitivity: SpokenInterruptionSensitivity): BargeInPartialPolicy =
            BargeInPartialPolicy(sensitivity.stableMs, sensitivity.minimumNovelChars)

        const val DEFAULT_STABLE_MS = 180L
        private const val MAX_CANDIDATE_CHARS = 256
        private const val MAX_INPUT_CHARS = 1_024
        private val NON_WORD = Regex("[^\\p{L}\\p{N}']+")
    }
}
