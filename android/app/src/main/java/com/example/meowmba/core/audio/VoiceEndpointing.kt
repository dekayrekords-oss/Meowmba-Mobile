package com.example.meowmba.core.audio

/**
 * Lightweight semantic endpointing for conversational speech.
 *
 * Android's recognizer has already observed a short acoustic pause when it emits a
 * final result. Waiting a fixed additional 2.5 seconds makes every reply feel slow;
 * immediately submitting that result cuts people off after "can you...". This policy
 * adds a short semantic hold: complete-looking turns land quickly, while fillers and
 * trailing connectors get enough time for the speaker to continue.
 */
object VoiceEndpointing {
    // Finalized question-shaped turns can be handed to the model after a short
    // pause. The recognizer already requires an acoustic endpoint, so this is
    // only the semantic debounce before dispatching the reply.
    const val COMPLETE_TURN_MS = 600L
    const val DEFAULT_TURN_MS = 1_000L
    const val SHORT_TURN_MS = 1_200L
    const val INCOMPLETE_TURN_MS = 2_300L
    internal const val FAST_ACOUSTIC_MS = 500L
    internal const val PATIENT_ACOUSTIC_MS = 1_600L
    private val shortAnswers = setOf("yes", "yeah", "yep", "no", "nope", "okay", "ok",
        "thanks", "thank you", "stop", "cancel", "hang up", "end call", "go ahead")
    private val unfinished = Regex("""\b(?:can|could|will|would|should) (?:you|i|we)(?: please)?$|\b(?:i want|i need|please tell me|tell me about|what is|how do i)$""")
    private val spaces = Regex("\\s+")

    // The streaming decoder sees unpunctuated previews. They can change the length
    // of the acoustic pause, but only a finalized result is ever submitted.
    internal fun acousticPauseMs(text: String): Long {
        val words = text.trim().lowercase().trimEnd('.', '?', '!')
        if (words.isEmpty() || text.trimEnd().endsWith("...") || unfinished.containsMatchIn(words))
            return PATIENT_ACOUSTIC_MS
        if (words in shortAnswers) return FAST_ACOUSTIC_MS
        return when (silenceAfter(text)) {
            COMPLETE_TURN_MS -> FAST_ACOUSTIC_MS
            DEFAULT_TURN_MS -> DEFAULT_TURN_MS
            else -> PATIENT_ACOUSTIC_MS
        }
    }

    internal fun readyForFinalPass(text: String, stable: String): Boolean {
        val words = text.trim().lowercase().split(spaces)
        return stable.isNotBlank() && stable.trim().equals(text.trim(), ignoreCase = true) &&
            words.size >= 4 && words.first() in questionOpeners && acousticPauseMs(text) == FAST_ACOUSTIC_MS
    }

    private val incompleteEndings = setOf(
        "a", "an", "and", "because", "but", "for", "from", "if", "in", "of",
        "or", "so", "than", "that", "the", "then", "to", "uh", "um", "with",
    )

    private val questionOpeners = setOf(
        "are", "can", "could", "did", "do", "does", "how", "is", "should",
        "what", "when", "where", "which", "who", "why", "will", "would",
    )

    fun silenceAfter(text: String): Long {
        val normalized = text.trim().lowercase()
        if (normalized.isEmpty()) return DEFAULT_TURN_MS
        val words = normalized.split(spaces)
        val last = words.last().trimEnd('.', ',', '?', '!')

        return when {
            last in incompleteEndings || normalized.endsWith("...") ||
                unfinished.containsMatchIn(normalized.trimEnd('.', '?', '!')) -> INCOMPLETE_TURN_MS
            normalized.endsWith('?') || normalized.endsWith('!') -> COMPLETE_TURN_MS
            words.first() in questionOpeners && words.size >= 3 -> COMPLETE_TURN_MS
            words.size <= 2 -> SHORT_TURN_MS
            else -> DEFAULT_TURN_MS
        }
    }
}
