package com.example.meowmba

import com.example.meowmba.core.agent.HardwareModelPolicy as P
import com.example.meowmba.core.agent.MemoryPressurePromptPolicy
import org.junit.Assert.*
import org.junit.Test

class HardwareModelPolicyTest {
    private val mib = 1024L * 1024
    private fun memory(total: Long = 12 * P.GIB, available: Long = 5 * P.GIB,
                       low: Boolean = false, threshold: Long = 200 * mib) = P.Memory(total, available, low, threshold)
    private fun candidate(id: String, budgetMiB: Long, family: P.Family = P.Family.SMALL,
                          capabilities: Set<P.Capability> = setOf(P.Capability.VISION),
                          validation: P.Validation = P.Validation.VALIDATED) = P.Candidate(
        id, id, family, capabilities, budgetMiB * mib, validation = validation,
        validationEvidence = if (validation == P.Validation.VALIDATED) "synthetic-reviewed-profile-$id" else null,
    )
    private val small = candidate("small-vision", 1200)
    private val lfm = candidate("lfm-vision", 4096, P.Family.LFM)

    @Test fun totalTierUsesConservativeBinaryBoundaryIncludingDecimalFourGB() {
        assertEquals(P.Tier.UNKNOWN, P.tier(0))
        assertEquals(P.Tier.SMALL, P.tier(4_000_000_000))
        assertEquals(P.Tier.SMALL, P.tier(4 * P.GIB - 1))
        assertEquals(P.Tier.SMALL, P.tier(4 * P.GIB))
        assertEquals(P.Tier.LFM_ELIGIBLE, P.tier(4 * P.GIB + 1))
    }

    @Test fun smallTierChoosesSmallestValidatedCapableBudgetRegardlessOfInputOrder() {
        val untested = candidate("tiny-untested", 100, validation = P.Validation.UNVALIDATED)
        val smallerTextOnly = candidate("text-only", 200, capabilities = setOf(P.Capability.TEXT))
        val bigger = candidate("other-small-vision", 1800)
        val recommendation = P.recommend(memory(4 * P.GIB, 3 * P.GIB), P.Capability.VISION,
            listOf(lfm, bigger, untested, smallerTextOnly, small))
        assertEquals("small-vision", recommendation.recommended?.id)
        assertEquals(P.RecommendationReason.SMALL_DEVICE_RECOMMENDATION, recommendation.reason)
        assertNull(recommendation.selectedId)
    }

    @Test fun smallTierDoesNotAutoOfferLfmEvenWhenArtificialBudgetWouldFit() {
        val smallLfm = candidate("lfm", 100, P.Family.LFM)
        val result = P.recommend(memory(4 * P.GIB, 2 * P.GIB), P.Capability.VISION, listOf(smallLfm))
        assertNull(result.recommended)
        assertEquals(P.RecommendationReason.NO_MODEL_FITS, result.reason)
    }

    @Test fun largeTierOffersLfmOnlyWhenDynamicAvailableFits() {
        val result = P.recommend(memory(), P.Capability.VISION, listOf(small, lfm))
        assertEquals("lfm-vision", result.recommended?.id)
        assertEquals(P.RecommendationReason.LFM_RECOMMENDATION, result.reason)
    }

    @Test fun largePhysicalRamWithReviewerPressureSuggestsSmallWithoutSelectingIt() {
        val result = P.recommend(memory(12 * P.GIB, 2281 * mib), P.Capability.VISION, listOf(lfm, small))
        assertEquals(P.Tier.LFM_ELIGIBLE, result.tier)
        assertEquals(P.RecommendationReason.SMALL_FALLBACK_RECOMMENDATION, result.reason)
        assertEquals(small, result.recommended)
        assertNull(result.selectedId)
    }

    @Test fun evenSmallestValidatedModelCanRemainUnavailable() {
        val result = P.recommend(memory(3 * P.GIB, 1100 * mib), P.Capability.VISION, listOf(small))
        assertNull(result.recommended)
        assertEquals(P.RecommendationReason.NO_MODEL_FITS, result.reason)
    }

    @Test fun explicitLfmChoiceIsRetainedWhenMemoryBlocksIt() {
        val result = P.recommend(memory(12 * P.GIB, 2886 * mib), P.Capability.VISION,
            listOf(small, lfm), explicitId = lfm.id)
        assertEquals(lfm.id, result.selectedId)
        assertNull(result.recommended)
        assertEquals(P.RecommendationReason.EXPLICIT_BLOCKED, result.reason)
        assertEquals(P.AdmissionReason.AVAILABLE_TOO_LOW, result.explicitAdmission?.reason)
        assertEquals(listOf(small), result.alternatives)
    }

    @Test fun explicitSmallChoiceOnLargePhoneDoesNotGetOverriddenByFittingLfm() {
        val result = P.recommend(memory(), P.Capability.VISION, listOf(lfm, small), small.id)
        assertEquals(small.id, result.selectedId)
        assertEquals(small, result.recommended)
        assertEquals(P.RecommendationReason.EXPLICIT_READY, result.reason)
    }

    @Test fun missingOrDuplicateExplicitIdsArePreservedButNeverAdmitted() {
        for (candidates in listOf(listOf(small), listOf(small, small.copy(coldAvailableBytes = 1)))) {
            val id = if (candidates.size == 1) "removed-id" else small.id
            val result = P.recommend(memory(), P.Capability.VISION, candidates, id)
            assertEquals(id, result.selectedId)
            assertNull(result.recommended)
            assertEquals(P.RecommendationReason.EXPLICIT_UNAVAILABLE, result.reason)
        }
    }

    @Test fun downloadedOrUnvalidatedSmallVisionIsNotAutomaticallyAvailable() {
        val untested = small.copy(validation = P.Validation.UNVALIDATED, coldAvailableBytes = 1)
        assertEquals(P.AdmissionReason.UNVALIDATED, P.admission(memory(), P.Capability.VISION, untested).reason)
        val result = P.recommend(memory(), P.Capability.VISION, listOf(untested))
        assertEquals(P.RecommendationReason.NO_VALIDATED_CAPABILITY, result.reason)
        assertNull(result.recommended)
    }

    @Test fun validationRequiresEvidenceAndPositiveCompleteBudget() {
        assertEquals(P.AdmissionReason.UNVALIDATED,
            P.admission(memory(), P.Capability.VISION, small.copy(validationEvidence = "")).reason)
        for (budget in listOf(null, 0L, -1L)) assertEquals(P.AdmissionReason.INVALID_PROFILE,
            P.admission(memory(), P.Capability.VISION, small.copy(coldAvailableBytes = budget)).reason)
    }

    @Test fun lowMemoryAndOsThresholdOverrideAvailableBytesAndCapabilityIsChecked() {
        assertEquals(P.AdmissionReason.SYSTEM_PRESSURE,
            P.admission(memory(low = true), P.Capability.VISION, small).reason)
        assertEquals(P.AdmissionReason.SYSTEM_PRESSURE,
            P.admission(memory(available = 1200 * mib, threshold = 1200 * mib), P.Capability.VISION, small).reason)
        assertEquals(P.AdmissionReason.UNSUPPORTED_CAPABILITY,
            P.admission(memory(), P.Capability.AUDIO_INPUT, small).reason)
    }

    @Test fun availableBoundaryIsInclusiveButInvalidSnapshotsFailClosed() {
        assertTrue(P.admission(memory(available = 1200 * mib), P.Capability.VISION, small).allowed)
        assertFalse(P.admission(memory(available = 1200 * mib - 1), P.Capability.VISION, small).allowed)
        for (sample in listOf(memory(total = 0), memory(available = -1), memory(total = P.GIB, available = 2 * P.GIB),
            memory(threshold = -1))) assertEquals(P.AdmissionReason.INVALID_MEMORY,
            P.admission(sample, P.Capability.VISION, small).reason)
    }

    @Test fun reviewedMinimumTotalIsIndependentOfAvailableAndInitialTier() {
        val model = small.copy(minTotalBytes = 6 * P.GIB)
        assertEquals(P.AdmissionReason.TOTAL_TOO_SMALL,
            P.admission(memory(4 * P.GIB, 3 * P.GIB), P.Capability.VISION, model).reason)
    }

    private fun prompts() = MemoryPressurePromptPolicy(persistentForMillis = 15, cooldownMillis = 100,
        dismissalMillis = 200, minimumSamples = 3, maximumSampleGapMillis = 10)

    @Test fun pressureNeedsPersistentRequestedMemoryBlockAndAtLeastThreeForegroundSamples() {
        val policy = prompts()
        assertNull(policy.observe(0, true, true))
        assertNull(policy.observe(10, true, true))
        val prompt = policy.observe(15, true, true)
        assertEquals(15L, prompt?.blockedForMillis)
        assertEquals(3, prompt?.consecutiveSamples)
    }

    @Test fun cachedOrHighUsedRamWithoutBlockedRequestedAiNeverPrompts() {
        val policy = prompts()
        for (time in 0L..100L step 5) assertNull(policy.observe(time, true, false))
    }

    @Test fun backgroundAndSamplingGapsDoNotCountAsPersistentObservation() {
        val policy = prompts()
        policy.observe(0, true, true); policy.observe(10, true, true)
        assertNull(policy.observe(15, false, true))
        assertNull(policy.observe(20, true, true))
        assertNull(policy.observe(25, true, true))
        assertNull(policy.observe(50, true, true))
        assertNull(policy.observe(60, true, true))
        assertNotNull(policy.observe(65, true, true))
    }

    @Test fun continuousPressureEpisodeCannotRepeatedlyNagAfterCooldown() {
        val policy = prompts()
        policy.observe(0, true, true); policy.observe(10, true, true)
        assertNotNull(policy.observe(15, true, true))
        for (time in 20L..500L step 5) assertNull(policy.observe(time, true, true))
    }

    @Test fun cooldownSurvivesEndOfEpisodeAndNewRequests() {
        val policy = prompts()
        policy.observe(0, true, true); policy.observe(10, true, true); policy.observe(15, true, true)
        policy.observe(20, true, false)
        for (time in 25L..110L step 5) assertNull(policy.observe(time, true, true))
        assertNotNull(policy.observe(115, true, true))
    }

    @Test fun dismissSuppressesNewEpisodeUntilItsCooldownExpires() {
        val policy = prompts()
        policy.observe(0, true, true); policy.observe(10, true, true); policy.observe(15, true, true)
        policy.dismiss(16); policy.observe(20, true, false)
        for (time in 25L..215L step 5) assertNull(policy.observe(time, true, true))
        assertNotNull(policy.observe(220, true, true))
    }

    @Test fun monotonicClockAnomalyFailsClosedAndDoesNotExpireSuppression() {
        val policy = prompts()
        policy.observe(100, true, true); policy.observe(110, true, true); policy.observe(115, true, true)
        assertNull(policy.observe(50, true, true))
        for (time in 55L..145L step 5) assertNull(policy.observe(time, true, true))
        assertNotNull(policy.observe(150, true, true))
    }
}
