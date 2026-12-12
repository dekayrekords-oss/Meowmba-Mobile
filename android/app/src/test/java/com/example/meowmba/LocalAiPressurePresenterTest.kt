package com.example.meowmba

import com.example.meowmba.core.agent.*
import org.junit.Assert.*
import org.junit.Test

class LocalAiPressurePresenterTest {
    private val memory = LocalSystemRam(8_000, 2_000, false, 100)
    private val block = LocalAiPressureEvents.Block(1, "Vision", 2_000, 4_000, "vision", 0)
    private fun presenter() = LocalAiPressurePresenter(MemoryPressurePromptPolicy(
        persistentForMillis = 10, minimumSamples = 2, maximumSampleGapMillis = 100,
        cooldownMillis = 0, dismissalMillis = 1000))
    private fun show(p: LocalAiPressurePresenter) {
        assertNull(p.sample(0, 0, true, true, memory, block))
        assertEquals(block, p.sample(10, 10_000_000, true, true, memory, block))
    }
    @Test fun recoveryAndBackgroundClearAnAlreadyVisiblePrompt() {
        val p = presenter(); show(p)
        assertNull(p.sample(20, 20_000_000, true, true, memory.copy(availableBytes = 5_000), block))
        assertNull(p.sample(30, 30_000_000, true, true, memory, block))
        assertEquals(block, p.sample(40, 40_000_000, true, true, memory, block))
        assertNull(p.sample(50, 50_000_000, false, true, memory, block))
    }
    @Test fun expiredUnknownAndSupersededRequestsCannotRemainDisplayed() {
        val p = presenter(); show(p)
        assertNull(p.sample(20, 20_000_000, true, true, null, block))
        val q = presenter(); show(q)
        assertNull(q.sample(20, 121_000_000_000, true, true, memory, block))
        val s = presenter(); show(s)
        assertNull(s.sample(20, 20_000_000, true, true, memory,
            block.copy(id = 2, label = "Text", capability = "text")))
    }

    @Test fun equivalentFreshRefusalRefreshesVisibleWarningEvenWhenProviderOwnerChanges() {
        val p = presenter()
        val first = block.copy(owner = Any())
        assertNull(p.sample(0, 0, true, true, memory, first))
        assertEquals(first, p.sample(10, 10_000_000, true, true, memory, first))
        val fresh = block.copy(id = 2, label = "Vision request", availableBytes = 1_500,
            atNanos = 20_000_000, owner = Any())
        assertEquals(fresh, p.sample(20, 20_000_000, true, true,
            memory.copy(availableBytes = 1_500), fresh))
        assertEquals(2L, p.dismiss(21))
    }

    @Test fun absentRequestInvalidBudgetAndUnknownOrInvalidEstimateDoNotTriggerWarning() {
        val p = presenter()
        for (time in listOf(0L, 10L, 20L)) {
            assertNull(p.sample(time, time * 1_000_000, true, true, memory.copy(lowMemory = true), null))
            assertNull(p.sample(time, time * 1_000_000, true, true, memory, block.copy(requiredBytes = 0)))
            assertNull(p.sample(time, time * 1_000_000, true, true, null, block))
            assertNull(p.sample(time, time * 1_000_000, true, true, memory.copy(availableBytes = -1), block))
        }
    }

    @Test fun dismissalSuppressesFreshRetryRefusalsUntilSuppressionExpiresAfterRecovery() {
        val p = LocalAiPressurePresenter(MemoryPressurePromptPolicy(persistentForMillis = 10,
            minimumSamples = 2, maximumSampleGapMillis = 100, cooldownMillis = 0, dismissalMillis = 200))
        show(p)
        assertEquals(1L, p.dismiss(11))
        val retry = block.copy(id = 2, atNanos = 20_000_000, owner = Any())
        assertNull(p.sample(20, 20_000_000, true, true, memory, retry))
        assertNull(p.sample(30, 30_000_000, true, true, memory.copy(availableBytes = 5_000), retry))
        for (time in listOf(40L, 50L, 100L, 200L)) {
            assertNull(p.sample(time, time * 1_000_000, true, true, memory, retry))
        }
        assertEquals(retry, p.sample(211, 211_000_000, true, true, memory, retry))
    }

    @Test fun recoveryThenExplicitRetryStillHonorsPromptCooldown() {
        val p = LocalAiPressurePresenter(MemoryPressurePromptPolicy(persistentForMillis = 10,
            minimumSamples = 2, maximumSampleGapMillis = 100, cooldownMillis = 100, dismissalMillis = 0))
        show(p)
        assertNull(p.sample(20, 20_000_000, true, true, memory.copy(availableBytes = 5_000), block))
        val retry = block.copy(id = 2, atNanos = 30_000_000, owner = Any())
        for (time in listOf(30L, 40L, 70L, 100L)) {
            assertNull(p.sample(time, time * 1_000_000, true, true, memory, retry))
        }
        assertEquals(retry, p.sample(110, 110_000_000, true, true, memory, retry))
    }
    @Test fun acknowledgingInitialSpecsDoesNotMuteFuturePressureAndStaleOwnerCannotClearNewOwner() {
        val p = presenter()
        assertNull(p.sample(0, 0, true, false, memory, block))
        assertNull(p.dismiss(1))
        assertNull(p.sample(10, 10_000_000, true, true, memory, block))
        assertEquals(block, p.sample(20, 20_000_000, true, true, memory, block))
        val old = Any(); val fresh = Any()
        LocalAiPressureEvents.record("Vision", 2_000, 4_000, "vision", old)
        LocalAiPressureEvents.record("Vision", 2_000, 4_000, "vision", fresh)
        val id = checkNotNull(LocalAiPressureEvents.latest.value).id
        LocalAiPressureEvents.dismissOwner(old)
        assertEquals(id, checkNotNull(LocalAiPressureEvents.latest.value).id)
        LocalAiPressureEvents.dismissOwner(fresh)
        assertNull(LocalAiPressureEvents.latest.value)
    }
}
