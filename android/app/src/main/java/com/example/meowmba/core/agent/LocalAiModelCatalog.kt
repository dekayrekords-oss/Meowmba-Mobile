package com.example.meowmba.core.agent

import com.example.meowmba.core.agent.bundles.Lfm3BundleRegistry
import com.example.meowmba.core.agent.bundles.Lfm3BundleSpec
import com.example.meowmba.core.agent.bundles.Lfm3Capability
import com.example.meowmba.BuildConfig

/** Registry-backed local suggestions, with no install, selection or load side
 * effect. An entry being downloaded, complete or vendor-tested does not supply
 * Android peak/quality evidence. Reviewed profiles are injected explicitly;
 * the default empty map cannot automatically activate any bundle.
 *
 * Each receipt is bound to artifact/runtime/workload pins. Compiled admission
 * floors remain in force even if an injected reviewed budget is smaller. A
 * lower native gate therefore needs a new profile pin and new review, not just
 * a caller-supplied number. The existing manually selected text provider is
 * independent of these onboarding recommendations and is never replaced here. */
internal object LocalAiModelCatalog {
    private const val PROFILE_SCHEMA = "local-ai-catalog-profile-v1"

    data class ProfilePin(
        val schema: String,
        val bundleFingerprint: String,
        val runtimeName: String,
        val runtimeTag: String,
        val runtimeCommit: String,
        val nativeLibrarySha256: String,
        val contextTokens: Int,
        val threads: Int,
        val imageSide: Int,
        val textOutputTokens: Int,
        val speechOutputSteps: Int,
        val cacheKey: String,
        val configuredColdAvailableBytes: Long,
        val configuredMinTotalBytes: Long,
    )

    data class ReviewedProfile(
        val pin: ProfilePin,
        /** Complete reviewed cold budget including OS/app safety reserve. */
        val coldAvailableBytes: Long,
        val minTotalBytes: Long,
        /** Validate operations separately: e.g. TTS success is not ASR proof. */
        val capabilities: Set<HardwareModelPolicy.Capability>,
        val evidenceReceipt: String,
    )

    enum class ValidationIssue {
        MISSING_REVIEW, PROFILE_PIN_MISMATCH, INVALID_RECEIPT, INVALID_BUDGET,
        UNSUPPORTED_REVIEWED_CAPABILITY,
    }

    data class Entry(
        val spec: Lfm3BundleSpec,
        val pin: ProfilePin,
        val candidate: HardwareModelPolicy.Candidate,
        /** Implemented operations, distinct from a vendor's broad capability list. */
        val implementedCapabilities: Set<HardwareModelPolicy.Capability>,
        val validationIssue: ValidationIssue?,
    )

    /** Use the cold text maximum. MODERATE is a bounded CPU2/output128 subset;
     * it must not make a cached CPU4/output192 profile look smaller here. */
    fun profilePin(spec: Lfm3BundleSpec): ProfilePin {
        require(Lfm3BundleRegistry.byId(spec.id)?.fingerprint == spec.fingerprint) {
            "Only a current pinned local bundle can have an admission profile"
        }
        val text = spec.id == Lfm3BundleRegistry.TEXT.id
        val vision = Lfm3Capability.VISION_INPUT in spec.capabilities
        val speech = Lfm3Capability.AUDIO_OUTPUT in spec.capabilities
        return ProfilePin(
            PROFILE_SCHEMA, spec.fingerprint, spec.runtime.name, spec.runtime.tag, spec.runtime.commit,
            LocalInferenceRuntimeProfile.nativeLibrarySha256,
            if (text) Lfm3QaChat.CONTEXT_TOKENS else Lfm3MediaProfiles.contextTokens(spec),
            if (text) Lfm3QaChat.THREADS else Lfm3MediaProfiles.threads(spec),
            if (vision) Lfm3MediaProfiles.imageSide(spec) else 0,
            if (text) Lfm3QaChat.OUTPUT_TOKENS else Lfm3MediaProfiles.textOutputTokens(spec),
            if (speech) Lfm3MediaQa.SPEECH_OUTPUT_STEPS else 0,
            if (text) Lfm3QaChat.runtimeKey else Lfm3MediaProfiles.cacheKey(spec),
            if (text) BasicChatPolicy.COLD_FREE_BYTES else Lfm3MediaMemoryPolicy.coldFreeBytes(spec),
            if (text) 3L * HardwareModelPolicy.GIB else Lfm3MediaMemoryPolicy.minimumTotalBytes(spec),
        )
    }

    fun entries(validatedProfiles: Map<String, ReviewedProfile> = emptyMap()): List<Entry> =
        Lfm3BundleRegistry.all.map { spec ->
            val pin = profilePin(spec)
            val implemented = implementedCapabilities(spec)
            val reviewed = validatedProfiles[spec.id]
            val issue = validationIssue(pin, implemented, reviewed)
            val validated = issue == null
            // A partial modality review cannot mark every vendor capability
            // validated. Unreviewed operations remain visible on Entry but are
            // not in this validated candidate's admitted capability set.
            val candidateCapabilities = if (validated) checkNotNull(reviewed).capabilities.toSet() else implemented
            val candidate = HardwareModelPolicy.Candidate(
                id = spec.id,
                label = spec.label,
                family = if (spec.id == Lfm3BundleRegistry.SMOL_VISION.id)
                    HardwareModelPolicy.Family.SMALL else HardwareModelPolicy.Family.LFM,
                capabilities = candidateCapabilities,
                coldAvailableBytes = if (validated)
                    maxOf(pin.configuredColdAvailableBytes, checkNotNull(reviewed).coldAvailableBytes)
                else pin.configuredColdAvailableBytes,
                minTotalBytes = if (validated) maxOf(pin.configuredMinTotalBytes, checkNotNull(reviewed).minTotalBytes)
                    else pin.configuredMinTotalBytes,
                validation = if (validated) HardwareModelPolicy.Validation.VALIDATED
                    else HardwareModelPolicy.Validation.UNVALIDATED,
                validationEvidence = reviewed?.evidenceReceipt?.takeIf { validated },
            )
            Entry(spec, pin, candidate, implemented, issue)
        }

    fun candidates(validatedProfiles: Map<String, ReviewedProfile> = emptyMap()): List<HardwareModelPolicy.Candidate> =
        entries(validatedProfiles).map { it.candidate }

    fun recommend(
        memory: HardwareModelPolicy.Memory,
        capability: HardwareModelPolicy.Capability,
        explicitId: String? = null,
        validatedProfiles: Map<String, ReviewedProfile> = emptyMap(),
    ): HardwareModelPolicy.Recommendation =
        HardwareModelPolicy.recommend(memory, capability, candidates(validatedProfiles), explicitId)

    enum class SetReason { COMPLETE, NO_CAPABILITIES_REQUESTED, BLOCKED_CAPABILITIES }

    data class CapabilitySetSuggestion(
        val requiredCapabilities: Set<HardwareModelPolicy.Capability>,
        /** Preserved in full, including choices outside the requested set. */
        val explicitSelections: Map<HardwareModelPolicy.Capability, String>,
        val recommendations: Map<HardwareModelPolicy.Capability, HardwareModelPolicy.Recommendation>,
        val blockedCapabilities: Set<HardwareModelPolicy.Capability>,
        val reason: SetReason,
        /** Empty until every requested operation has a fitting reviewed choice. */
        val suggestedSelections: Map<HardwareModelPolicy.Capability, String>,
        /** Stable union, not a command to download or keep all models resident. */
        val bundleIds: Set<String>,
    ) {
        val complete: Boolean get() = reason == SetReason.COMPLETE
    }

    fun suggestSet(
        memory: HardwareModelPolicy.Memory,
        requiredCapabilities: Set<HardwareModelPolicy.Capability>,
        explicitSelections: Map<HardwareModelPolicy.Capability, String> = emptyMap(),
        validatedProfiles: Map<String, ReviewedProfile> = emptyMap(),
    ): CapabilitySetSuggestion {
        val required = requiredCapabilities.sortedBy { it.name }.toSet()
        val choices = candidates(validatedProfiles)
        val recommendations = required.associateWith { capability ->
            HardwareModelPolicy.recommend(memory, capability, choices, explicitSelections[capability])
        }
        val blocked = recommendations.filterValues { it.recommended == null }.keys.toSet()
        val reason = when {
            required.isEmpty() -> SetReason.NO_CAPABILITIES_REQUESTED
            blocked.isNotEmpty() -> SetReason.BLOCKED_CAPABILITIES
            else -> SetReason.COMPLETE
        }
        val suggestions = if (reason == SetReason.COMPLETE) recommendations.mapValues {
            checkNotNull(it.value.recommended).id
        } else emptyMap()
        return CapabilitySetSuggestion(required, explicitSelections.toMap(), recommendations, blocked, reason,
            suggestions, suggestions.values.toSet())
    }

    private fun implementedCapabilities(spec: Lfm3BundleSpec): Set<HardwareModelPolicy.Capability> = buildSet {
        // Vendor TEXT on a media checkpoint describes decoding, not an ordinary
        // BasicChatProvider route. VIDEO/realtime is not exposed by this app.
        if (spec.id == Lfm3BundleRegistry.TEXT.id) add(HardwareModelPolicy.Capability.TEXT)
        if (Lfm3Capability.VISION_INPUT in spec.capabilities) add(HardwareModelPolicy.Capability.VISION)
        if (Lfm3Capability.AUDIO_INPUT in spec.capabilities) add(HardwareModelPolicy.Capability.AUDIO_INPUT)
        if (Lfm3Capability.AUDIO_OUTPUT in spec.capabilities) add(HardwareModelPolicy.Capability.AUDIO_OUTPUT)
    }

    private fun validationIssue(pin: ProfilePin, implemented: Set<HardwareModelPolicy.Capability>,
                                reviewed: ReviewedProfile?): ValidationIssue? = when {
        reviewed == null -> ValidationIssue.MISSING_REVIEW
        reviewed.pin != pin || !pin.nativeLibrarySha256.matches(Regex("[0-9a-f]{64}")) -> ValidationIssue.PROFILE_PIN_MISMATCH
        reviewed.evidenceReceipt.isBlank() || reviewed.evidenceReceipt.length > 4096 ||
            '\u0000' in reviewed.evidenceReceipt -> ValidationIssue.INVALID_RECEIPT
        reviewed.coldAvailableBytes <= 0 || reviewed.minTotalBytes < 0 -> ValidationIssue.INVALID_BUDGET
        reviewed.capabilities.isEmpty() || !implemented.containsAll(reviewed.capabilities) ->
            ValidationIssue.UNSUPPORTED_REVIEWED_CAPABILITY
        else -> null
    }
}
