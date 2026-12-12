package com.example.meowmba.core.agent

/** Local recommendations only: this object never changes an existing selection,
 * loads a model, contacts a provider or attempts to free another process's RAM.
 *
 * Android reports physical bytes. The conservative small tier includes exactly
 * 4 GiB (4 * 1024^3 bytes), not decimal 4 GB. Thus a device sold as "4 GB" is
 * also in the small tier. Total RAM chooses a recommendation tier; a fresh
 * available-memory/low-memory sample remains authoritative before every load.
 * Candidate budgets must already include their reviewed safety reserve. File
 * bytes, parameter counts and a successful download are not memory validation. */
internal object HardwareModelPolicy {
    const val GIB = 1024L * 1024 * 1024
    const val SMALL_DEVICE_MAX_TOTAL_BYTES = 4L * GIB

    enum class Tier { UNKNOWN, SMALL, LFM_ELIGIBLE }
    enum class Capability { TEXT, VISION, AUDIO_INPUT, AUDIO_OUTPUT }
    enum class Family { SMALL, LFM }
    enum class Validation { UNVALIDATED, VALIDATED }

    data class Memory(
        val totalBytes: Long,
        val availableBytes: Long,
        val lowMemory: Boolean,
        val thresholdBytes: Long = 0,
    ) {
        val valid: Boolean get() = totalBytes > 0 && availableBytes in 0..totalBytes && thresholdBytes >= 0
    }

    data class Candidate(
        val id: String,
        val label: String,
        val family: Family,
        val capabilities: Set<Capability>,
        /** Complete reviewed cold requirement, including the OS/app reserve. */
        val coldAvailableBytes: Long?,
        val minTotalBytes: Long = 0,
        val validation: Validation = Validation.UNVALIDATED,
        /** Stable test/profile receipt reference; never the user's input. */
        val validationEvidence: String? = null,
    )

    enum class AdmissionReason {
        READY, INVALID_MEMORY, UNSUPPORTED_CAPABILITY, UNVALIDATED,
        INVALID_PROFILE, TOTAL_TOO_SMALL, SYSTEM_PRESSURE, AVAILABLE_TOO_LOW,
    }

    data class Admission(
        val reason: AdmissionReason,
        val requiredAvailableBytes: Long?,
    ) {
        val allowed: Boolean get() = reason == AdmissionReason.READY
        val blockedByMemory: Boolean get() = reason == AdmissionReason.TOTAL_TOO_SMALL ||
            reason == AdmissionReason.SYSTEM_PRESSURE || reason == AdmissionReason.AVAILABLE_TOO_LOW
    }

    enum class RecommendationReason {
        EXPLICIT_READY, EXPLICIT_BLOCKED, EXPLICIT_UNAVAILABLE,
        SMALL_DEVICE_RECOMMENDATION, LFM_RECOMMENDATION, SMALL_FALLBACK_RECOMMENDATION,
        UNKNOWN_DEVICE, NO_VALIDATED_CAPABILITY, SYSTEM_PRESSURE, NO_MODEL_FITS,
    }

    data class Recommendation(
        val tier: Tier,
        /** An explicit ID is retained even when missing, unvalidated or blocked. */
        val selectedId: String?,
        /** A suggestion, never authority to replace the active/explicit model. */
        val recommended: Candidate?,
        val reason: RecommendationReason,
        val explicitAdmission: Admission? = null,
        val alternatives: List<Candidate> = emptyList(),
    )

    fun tier(totalBytes: Long): Tier = when {
        totalBytes <= 0 -> Tier.UNKNOWN
        totalBytes <= SMALL_DEVICE_MAX_TOTAL_BYTES -> Tier.SMALL
        else -> Tier.LFM_ELIGIBLE
    }

    fun admission(memory: Memory, capability: Capability, candidate: Candidate): Admission {
        val required = candidate.coldAvailableBytes
        val reason = when {
            !memory.valid -> AdmissionReason.INVALID_MEMORY
            capability !in candidate.capabilities -> AdmissionReason.UNSUPPORTED_CAPABILITY
            candidate.validation != Validation.VALIDATED || candidate.validationEvidence.isNullOrBlank() ->
                AdmissionReason.UNVALIDATED
            candidate.id.isBlank() || candidate.label.isBlank() || required == null || required <= 0 ||
                candidate.minTotalBytes < 0 -> AdmissionReason.INVALID_PROFILE
            memory.totalBytes < candidate.minTotalBytes -> AdmissionReason.TOTAL_TOO_SMALL
            memory.lowMemory || memory.availableBytes <= memory.thresholdBytes -> AdmissionReason.SYSTEM_PRESSURE
            memory.availableBytes < required -> AdmissionReason.AVAILABLE_TOO_LOW
            else -> AdmissionReason.READY
        }
        return Admission(reason, required)
    }

    /** Smallest means the lowest reviewed cold-memory requirement for the
     * requested capability, not the smallest advertised parameter/file size.
     * A large phone with insufficient available RAM may receive a small-model
     * suggestion, while the caller still asks before replacing a selection. */
    fun recommend(
        memory: Memory,
        capability: Capability,
        candidates: List<Candidate>,
        explicitId: String? = null,
    ): Recommendation {
        val tier = tier(memory.totalBytes)
        // Ambiguous duplicate IDs are not eligible for either admission choice.
        val unique = candidates.groupBy { it.id }.values.filter { it.size == 1 }.map { it.single() }
        val fitting = unique.filter { admission(memory, capability, it).allowed }
            .sortedWith(compareBy<Candidate> { checkNotNull(it.coldAvailableBytes) }.thenBy { it.id })
        val preferred = when (tier) {
            Tier.UNKNOWN -> null
            Tier.SMALL -> fitting.firstOrNull { it.family == Family.SMALL }
            Tier.LFM_ELIGIBLE -> fitting.firstOrNull { it.family == Family.LFM } ?: fitting.firstOrNull { it.family == Family.SMALL }
        }
        if (explicitId != null) {
            val selected = unique.singleOrNull { it.id == explicitId }
                ?: return Recommendation(tier, explicitId, null, RecommendationReason.EXPLICIT_UNAVAILABLE,
                    alternatives = fitting)
            val admission = admission(memory, capability, selected)
            return Recommendation(tier, explicitId, selected.takeIf { admission.allowed },
                if (admission.allowed) RecommendationReason.EXPLICIT_READY else RecommendationReason.EXPLICIT_BLOCKED,
                admission, fitting.filter { it.id != explicitId })
        }
        val reason = when {
            tier == Tier.UNKNOWN || !memory.valid -> RecommendationReason.UNKNOWN_DEVICE
            unique.none { capability in it.capabilities && it.validation == Validation.VALIDATED &&
                !it.validationEvidence.isNullOrBlank() } -> RecommendationReason.NO_VALIDATED_CAPABILITY
            memory.lowMemory || memory.availableBytes <= memory.thresholdBytes -> RecommendationReason.SYSTEM_PRESSURE
            preferred == null -> RecommendationReason.NO_MODEL_FITS
            tier == Tier.SMALL -> RecommendationReason.SMALL_DEVICE_RECOMMENDATION
            preferred.family == Family.LFM -> RecommendationReason.LFM_RECOMMENDATION
            else -> RecommendationReason.SMALL_FALLBACK_RECOMMENDATION
        }
        return Recommendation(tier, null, preferred, reason, alternatives = fitting)
    }
}

/** Foreground-only, monotonic pressure-prompt debounce. The caller supplies a
 * fresh requested-AI memory refusal, not merely a high "used RAM" percentage:
 * Android can use otherwise idle RAM for reclaimable caches. This policy has
 * no timer, observer, notification, Settings action or cleanup side effect.
 * A continuous blocked episode yields at most one prompt, even after cooldown.
 * Background/gapped sampling must establish a new continuous observation window. */
internal class MemoryPressurePromptPolicy(
    private val persistentForMillis: Long = 15_000,
    private val cooldownMillis: Long = 10 * 60_000,
    private val dismissalMillis: Long = 30 * 60_000,
    private val minimumSamples: Int = 3,
    private val maximumSampleGapMillis: Long = 10_000,
) {
    init {
        require(persistentForMillis >= 0 && cooldownMillis >= 0 && dismissalMillis >= 0)
        require(minimumSamples >= 2 && maximumSampleGapMillis > 0)
    }

    data class Prompt(val atMillis: Long, val blockedForMillis: Long, val consecutiveSamples: Int)

    private var blockedSince: Long? = null
    private var lastSample: Long? = null
    private var sampleCount = 0
    private var lastPrompt: Long? = null
    private var dismissedUntil: Long? = null
    private var shownThisEpisode = false

    fun observe(nowMillis: Long, foreground: Boolean, requestedAiBlockedByMemory: Boolean): Prompt? {
        if (nowMillis < 0) { resetEpisode(); return null }
        val previous = lastSample
        if (previous != null && nowMillis < previous) {
            // A clock/reset anomaly cannot expire suppression or cause a prompt.
            if (lastPrompt != null) lastPrompt = nowMillis
            if (dismissedUntil != null) dismissedUntil = saturatedAdd(nowMillis, dismissalMillis)
            resetEpisode(); lastSample = nowMillis
            return null
        }
        if (!foreground || !requestedAiBlockedByMemory) {
            resetEpisode(); lastSample = nowMillis
            return null
        }
        if (previous != null && nowMillis - previous > maximumSampleGapMillis) resetEpisode()
        lastSample = nowMillis
        if (blockedSince == null) blockedSince = nowMillis
        sampleCount = if (sampleCount < Int.MAX_VALUE) sampleCount + 1 else sampleCount
        val elapsed = nowMillis - checkNotNull(blockedSince)
        if (shownThisEpisode || sampleCount < minimumSamples || elapsed < persistentForMillis) return null
        if (dismissedUntil?.let { nowMillis < it } == true) return null
        if (lastPrompt?.let { nowMillis - it < cooldownMillis } == true) return null
        shownThisEpisode = true
        lastPrompt = nowMillis
        return Prompt(nowMillis, elapsed, sampleCount)
    }

    fun dismiss(nowMillis: Long) {
        if (nowMillis < 0) return
        dismissedUntil = saturatedAdd(nowMillis, dismissalMillis)
        shownThisEpisode = true
    }

    private fun resetEpisode() {
        blockedSince = null
        sampleCount = 0
        shownThisEpisode = false
    }

    private fun saturatedAdd(value: Long, amount: Long): Long =
        if (amount > Long.MAX_VALUE - value) Long.MAX_VALUE else value + amount
}
