package com.example.meowmba

import com.example.meowmba.core.agent.BasicChatPolicy
import com.example.meowmba.core.agent.HardwareModelPolicy as P
import com.example.meowmba.core.agent.Lfm3MediaProfiles
import com.example.meowmba.core.agent.Lfm3QaChat
import com.example.meowmba.core.agent.LocalAiModelCatalog as C
import com.example.meowmba.core.agent.bundles.Lfm3BundleRegistry as R
import com.example.meowmba.core.agent.bundles.Lfm3BundleSpec
import org.junit.Assert.*
import org.junit.Test

class LocalAiModelCatalogTest {
    private val mib = 1024L * 1024
    private fun memory(total: Long = 12 * P.GIB, available: Long = 6 * P.GIB) = P.Memory(total, available, false, 200 * mib)
    private fun review(spec: Lfm3BundleSpec, capabilities: Set<P.Capability>) = C.profilePin(spec).let { pin ->
        C.ReviewedProfile(pin, pin.configuredColdAvailableBytes, pin.configuredMinTotalBytes,
            capabilities, "synthetic-review-${spec.id}")
    }
    private fun reviews() = mapOf(
        R.TEXT.id to review(R.TEXT, setOf(P.Capability.TEXT)),
        R.VISION.id to review(R.VISION, setOf(P.Capability.VISION)),
        R.AUDIO.id to review(R.AUDIO, setOf(P.Capability.AUDIO_INPUT, P.Capability.AUDIO_OUTPUT)),
        R.OMNI.id to review(R.OMNI, setOf(P.Capability.VISION, P.Capability.AUDIO_INPUT, P.Capability.AUDIO_OUTPUT)),
        R.SMOL_VISION.id to review(R.SMOL_VISION, setOf(P.Capability.VISION)),
    )

    @Test fun currentRegistryHasNoImplicitlyValidatedAutomaticChoice() {
        assertEquals(R.all.map { it.id }, C.entries().map { it.spec.id })
        assertTrue(C.entries().all { it.validationIssue == C.ValidationIssue.MISSING_REVIEW })
        assertTrue(C.candidates().all { it.validation == P.Validation.UNVALIDATED })
        for (capability in P.Capability.entries) assertNull(C.recommend(memory(), capability).recommended)
        assertNull(C.recommend(memory(4 * P.GIB, 3 * P.GIB), P.Capability.VISION).recommended)
    }

    @Test fun configuredProfilePinsMatchActualWorkloadAndColdBudget() {
        val text = C.profilePin(R.TEXT)
        assertEquals(R.TEXT.fingerprint, text.bundleFingerprint)
        assertEquals(R.TEXT.runtime.commit, text.runtimeCommit)
        assertEquals(Lfm3QaChat.CONTEXT_TOKENS, text.contextTokens)
        assertEquals(Lfm3QaChat.THREADS, text.threads)
        assertEquals(Lfm3QaChat.OUTPUT_TOKENS, text.textOutputTokens)
        assertEquals(Lfm3QaChat.runtimeKey, text.cacheKey)
        assertEquals(BasicChatPolicy.COLD_FREE_BYTES, text.configuredColdAvailableBytes)
        assertEquals(0, text.imageSide)
        val small = C.profilePin(R.SMOL_VISION)
        assertEquals(Lfm3MediaProfiles.contextTokens(R.SMOL_VISION), small.contextTokens)
        assertEquals(Lfm3MediaProfiles.threads(R.SMOL_VISION), small.threads)
        assertEquals(Lfm3MediaProfiles.imageSide(R.SMOL_VISION), small.imageSide)
        assertEquals(Lfm3MediaProfiles.textOutputTokens(R.SMOL_VISION), small.textOutputTokens)
        assertEquals(Lfm3MediaProfiles.cacheKey(R.SMOL_VISION), small.cacheKey)
    }

    @Test fun matchingReviewedProfileCanSupplyCapabilityButCannotPromoteVendorTextOrVideo() {
        val catalog = C.entries(reviews())
        assertTrue(catalog.all { it.validationIssue == null })
        assertEquals(setOf(P.Capability.VISION), catalog.single { it.spec.id == R.SMOL_VISION.id }.candidate.capabilities)
        assertFalse(catalog.single { it.spec.id == R.VISION.id }.candidate.capabilities.contains(P.Capability.TEXT))
        assertEquals(R.TEXT.id, C.recommend(memory(), P.Capability.TEXT, validatedProfiles = reviews()).recommended?.id)
    }

    @Test fun defaultExplicitTextChoiceIsRetainedWithoutChangingOrAutoValidatingIt() {
        val result = C.recommend(memory(), P.Capability.TEXT, explicitId = R.TEXT.id)
        assertEquals(R.TEXT.id, result.selectedId)
        assertNull(result.recommended)
        assertEquals(P.RecommendationReason.EXPLICIT_BLOCKED, result.reason)
        assertEquals(P.AdmissionReason.UNVALIDATED, result.explicitAdmission?.reason)
    }

    @Test fun profileConfigurationAndArtifactOrRuntimeChangesInvalidateReceipt() {
        val original = review(R.SMOL_VISION, setOf(P.Capability.VISION))
        val pin = original.pin
        val changed = listOf(
            pin.copy(schema = pin.schema + "-new"),
            pin.copy(bundleFingerprint = "0".repeat(64)),
            pin.copy(runtimeName = "other-runtime"),
            pin.copy(runtimeTag = "another-tag"),
            pin.copy(runtimeCommit = "0".repeat(40)),
            pin.copy(nativeLibrarySha256 = "0".repeat(64)),
            pin.copy(contextTokens = pin.contextTokens + 1),
            pin.copy(threads = pin.threads + 1),
            pin.copy(imageSide = pin.imageSide + 1),
            pin.copy(textOutputTokens = pin.textOutputTokens + 1),
            pin.copy(speechOutputSteps = pin.speechOutputSteps + 1),
            pin.copy(cacheKey = pin.cacheKey + ":changed"),
            pin.copy(configuredColdAvailableBytes = pin.configuredColdAvailableBytes + 1),
            pin.copy(configuredMinTotalBytes = pin.configuredMinTotalBytes + 1),
        )
        for (changedPin in changed) {
            val entry = C.entries(mapOf(R.SMOL_VISION.id to original.copy(pin = changedPin)))
                .single { it.spec.id == R.SMOL_VISION.id }
            assertEquals(C.ValidationIssue.PROFILE_PIN_MISMATCH, entry.validationIssue)
            assertEquals(P.Validation.UNVALIDATED, entry.candidate.validation)
        }
    }

    @Test fun missingBlankOrInvalidReceiptAndBudgetsFailClosed() {
        val original = review(R.SMOL_VISION, setOf(P.Capability.VISION))
        for (receipt in listOf("", "  ", "bad\u0000receipt", "x".repeat(4097))) {
            val result = C.entries(mapOf(R.SMOL_VISION.id to original.copy(evidenceReceipt = receipt)))
                .single { it.spec.id == R.SMOL_VISION.id }
            assertEquals(C.ValidationIssue.INVALID_RECEIPT, result.validationIssue)
        }
        for (invalid in listOf(original.copy(coldAvailableBytes = 0), original.copy(coldAvailableBytes = -1),
            original.copy(minTotalBytes = -1))) assertEquals(C.ValidationIssue.INVALID_BUDGET,
            C.entries(mapOf(R.SMOL_VISION.id to invalid)).single { it.spec.id == R.SMOL_VISION.id }.validationIssue)
    }

    @Test fun oneValidatedAudioOperationDoesNotPromoteTheOther() {
        val onlySpeech = mapOf(R.AUDIO.id to review(R.AUDIO, setOf(P.Capability.AUDIO_OUTPUT)))
        assertEquals(R.AUDIO.id, C.recommend(memory(), P.Capability.AUDIO_OUTPUT, validatedProfiles = onlySpeech).recommended?.id)
        assertNull(C.recommend(memory(), P.Capability.AUDIO_INPUT, validatedProfiles = onlySpeech).recommended)
        val invalidVisionText = mapOf(R.SMOL_VISION.id to review(R.SMOL_VISION, setOf(P.Capability.TEXT, P.Capability.VISION)))
        assertEquals(C.ValidationIssue.UNSUPPORTED_REVIEWED_CAPABILITY,
            C.entries(invalidVisionText).single { it.spec.id == R.SMOL_VISION.id }.validationIssue)
    }

    @Test fun largePhoneUnderDynamicPressureGetsSmallSuggestionWithoutOverridingExplicitLfm() {
        val ram = memory(12 * P.GIB, 2886 * mib)
        val result = C.recommend(ram, P.Capability.VISION, validatedProfiles = reviews())
        assertEquals(R.SMOL_VISION.id, result.recommended?.id)
        assertEquals(P.RecommendationReason.SMALL_FALLBACK_RECOMMENDATION, result.reason)
        val explicit = C.recommend(ram, P.Capability.VISION, R.VISION.id, reviews())
        assertEquals(R.VISION.id, explicit.selectedId)
        assertNull(explicit.recommended)
        assertEquals(P.AdmissionReason.AVAILABLE_TOO_LOW, explicit.explicitAdmission?.reason)
    }

    @Test fun injectedReviewCannotLowerCompiledAdmissionFloor() {
        val original = review(R.SMOL_VISION, setOf(P.Capability.VISION))
        val fakeLowerBudget = original.copy(coldAvailableBytes = 1, minTotalBytes = 0)
        val candidate = C.candidates(mapOf(R.SMOL_VISION.id to fakeLowerBudget)).single { it.id == R.SMOL_VISION.id }
        assertEquals(original.pin.configuredColdAvailableBytes, candidate.coldAvailableBytes)
        assertEquals(original.pin.configuredMinTotalBytes, candidate.minTotalBytes)
        assertNull(C.recommend(memory(4 * P.GIB, original.pin.configuredColdAvailableBytes - 1),
            P.Capability.VISION, validatedProfiles = mapOf(R.SMOL_VISION.id to fakeLowerBudget)).recommended)
    }

    @Test fun evenSmallModelCanBeBlockedOnSmallOrLargePhone() {
        for (total in listOf(4 * P.GIB, 12 * P.GIB)) {
            val result = C.recommend(memory(total, 2281 * mib), P.Capability.VISION, validatedProfiles = reviews())
            assertNull(result.recommended)
        }
    }

    @Test fun completeCapabilitySetReturnsStableUnionOnlyAfterEveryOperationFits() {
        val requested = P.Capability.entries.reversed().toSet()
        val result = C.suggestSet(memory(), requested, validatedProfiles = reviews())
        assertTrue(result.complete)
        assertEquals(requested, result.requiredCapabilities)
        assertEquals(requested, result.suggestedSelections.keys)
        assertEquals(result.suggestedSelections.values.toSet(), result.bundleIds)
        assertEquals(setOf(R.TEXT.id, R.VISION.id, R.AUDIO.id), result.bundleIds)
        assertEquals(result, C.suggestSet(memory(), requested.reversed().toSet(), validatedProfiles = reviews()))
    }

    @Test fun incompleteOrBlockedSetNeverReturnsPartialActivationIds() {
        val requested = setOf(P.Capability.TEXT, P.Capability.VISION, P.Capability.AUDIO_INPUT)
        for (profiles in listOf(emptyMap(), reviews() - R.TEXT.id, reviews())) {
            val ram = if (profiles.size == reviews().size) memory(12 * P.GIB, 2886 * mib) else memory()
            val result = C.suggestSet(ram, requested, validatedProfiles = profiles)
            assertFalse(result.complete)
            assertTrue(result.suggestedSelections.isEmpty())
            assertTrue(result.bundleIds.isEmpty())
            assertTrue(result.blockedCapabilities.isNotEmpty())
            assertEquals(requested, result.requiredCapabilities)
        }
    }

    @Test fun explicitSelectionsRemainIntactAndUnknownCloudIdsCannotActivateSet() {
        val explicit = mapOf(P.Capability.TEXT to R.TEXT.id, P.Capability.VISION to "openrouter",
            P.Capability.AUDIO_OUTPUT to R.OMNI.id)
        val result = C.suggestSet(memory(), setOf(P.Capability.TEXT, P.Capability.VISION), explicit, reviews())
        assertEquals(explicit, result.explicitSelections)
        assertEquals("openrouter", result.recommendations[P.Capability.VISION]?.selectedId)
        assertEquals(P.RecommendationReason.EXPLICIT_UNAVAILABLE, result.recommendations[P.Capability.VISION]?.reason)
        assertTrue(result.bundleIds.isEmpty())
        assertTrue(result.suggestedSelections.isEmpty())
    }

    @Test fun noRequestedCapabilitiesDoesNotCreateAnAutomaticSet() {
        val result = C.suggestSet(memory(), emptySet(), validatedProfiles = reviews())
        assertFalse(result.complete)
        assertEquals(C.SetReason.NO_CAPABILITIES_REQUESTED, result.reason)
        assertTrue(result.bundleIds.isEmpty())
    }
}
