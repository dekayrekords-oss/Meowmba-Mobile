package com.example.meowmba.core.audio

import java.util.Locale

/** Phrase stability/length controls, not an audio level or microphone gain. */
enum class SpokenInterruptionSensitivity(
    val storageKey: String,
    val stableMs: Long,
    val minimumNovelChars: Int,
) {
    LOW("low", 600L, 16),
    BALANCED("balanced", 350L, 12),
    HIGH("high", 180L, 8);

    companion object {
        fun fromStored(raw: String?): SpokenInterruptionSensitivity =
            entries.firstOrNull { it.storageKey == raw?.trim()?.lowercase(Locale.ROOT) } ?: BALANCED
    }
}
