package com.example.meowmba

import com.example.meowmba.core.agent.LocalOfflineTextPolicy as Policy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking

/** Numeric selection fixtures only. The 1792 MiB example is NOT evidence that
 * a small model is Android-validated, or that reviewer-RAM hardware was tested.
 */
class LocalOfflineTextPolicyTest {
    private val mib = 1024L * 1024
    private val reviewedExampleBudget = 1792L * mib
    private fun memory(availableMiB: Long, totalMiB: Long = 8192) =
        Policy.Memory(totalMiB * mib, availableMiB * mib, 256 * mib, false)
    private fun choose(
        sample: Policy.Memory? = memory(2281),
        primary: Long = Policy.DEFAULT_PRIMARY_COLD_BYTES,
        small: Long = reviewedExampleBudget,
        packaged: Boolean = true,
        validated: Boolean = true,
        ready: Policy.Choice? = null,
    ) = Policy.choose(sample, primary, small, packaged, validated, ready)
    private fun required(
        primary: Long = Policy.DEFAULT_PRIMARY_COLD_BYTES,
        small: Long = reviewedExampleBudget,
        packaged: Boolean = true,
        validated: Boolean = true,
        ready: Policy.Choice? = null,
    ) = Policy.requiredAvailableBytes(primary, small, packaged, validated, ready)

    @Test fun reviewerRangeChoosesOnlyAnExplicitlyValidatedPackagedSmallProfile() {
        for (available in listOf(2281L, 2485L)) assertEquals(Policy.Choice.SMALL, choose(memory(available)))
    }

    @Test fun unvalidatedSmallProfileIsVetoedEvenWhenItsNumericBudgetFits() {
        assertEquals(Policy.Choice.REFUSE, choose(validated = false))
        assertEquals(Policy.Choice.REFUSE, choose(packaged = false))
        assertEquals(Policy.Choice.REFUSE, choose(memory(4096), validated = false, ready = Policy.Choice.SMALL))
        assertEquals(Policy.Choice.REFUSE, choose(memory(4096), packaged = false, ready = Policy.Choice.SMALL))
    }

    @Test fun coldPrimaryUsesItsFullUnchangedBudgetAtTheBoundary() {
        assertEquals(Policy.Choice.SMALL, choose(memory(3071)))
        assertEquals(Policy.Choice.LFM, choose(memory(3072)))
        assertEquals(Policy.Choice.LFM, choose(memory(4096), packaged = false, validated = false))
    }

    @Test fun smallColdBudgetBoundaryIsIndependentOfPrimaryAdmission() {
        assertEquals(Policy.Choice.REFUSE, choose(memory(1791)))
        assertEquals(Policy.Choice.SMALL, choose(memory(1792)))
        assertEquals(Policy.Choice.REFUSE, choose(memory(2281), small = 2560 * mib))
    }

    @Test fun readyResidentDoesNotPayItsOwnColdAllocationAgain() {
        assertEquals(Policy.Choice.LFM, choose(memory(900), ready = Policy.Choice.LFM))
        assertEquals(Policy.Choice.SMALL, choose(memory(900), ready = Policy.Choice.SMALL))
        assertEquals(Policy.Choice.REFUSE, choose(memory(899), ready = Policy.Choice.LFM))
        assertEquals(Policy.Choice.REFUSE, choose(memory(899), ready = Policy.Choice.SMALL))
    }

    @Test fun merelyInitializedEngineMustBeRepresentedAsNoReadyResident() {
        // The policy has no isLoaded shortcut: the caller passes null until
        // Engine.ready, so an initialized-only 1024 MiB request remains cold.
        assertEquals(Policy.Choice.REFUSE, choose(memory(1024), ready = null))
        assertEquals(Policy.Choice.LFM, choose(memory(1024), ready = Policy.Choice.LFM))
    }

    @Test fun availableRamChangesDoNotAutomaticallyUpgradeReadySmallEngine() {
        for (available in listOf(900L, 1792L, 3072L, 4096L)) {
            assertEquals(Policy.Choice.SMALL, choose(memory(available), ready = Policy.Choice.SMALL))
        }
    }

    @Test fun bothColdAndResidentProfilesKeepTheThreeGiBTotalFloor() {
        assertEquals(Policy.Choice.REFUSE, choose(memory(2500, totalMiB = 3071)))
        assertEquals(Policy.Choice.SMALL, choose(memory(2500, totalMiB = 3072)))
        assertEquals(Policy.Choice.REFUSE, choose(memory(1024, totalMiB = 3071), ready = Policy.Choice.LFM))
        assertEquals(Policy.Choice.REFUSE, choose(memory(1024, totalMiB = 3071), ready = Policy.Choice.SMALL))
    }

    @Test fun androidLowMemoryAndThresholdAreAuthoritativeForEveryProfile() {
        val low = memory(4096).copy(lowMemory = true)
        val equalThreshold = memory(3072).copy(thresholdBytes = 3072 * mib)
        val overThreshold = memory(3072).copy(thresholdBytes = 3072 * mib + 1)
        for (sample in listOf(low, equalThreshold, overThreshold)) {
            assertEquals(Policy.Choice.REFUSE, choose(sample))
            assertEquals(Policy.Choice.REFUSE, choose(sample, ready = Policy.Choice.LFM))
            assertEquals(Policy.Choice.REFUSE, choose(sample, ready = Policy.Choice.SMALL))
        }
        assertEquals(Policy.Choice.LFM, choose(memory(3072).copy(thresholdBytes = 3072 * mib - 1)))
    }

    @Test fun unknownNegativeOrIncoherentSamplesFailClosed() {
        val valid = memory(4096)
        for (sample in listOf(null, valid.copy(totalBytes = -1), valid.copy(availableBytes = -1),
            valid.copy(thresholdBytes = -1), valid.copy(availableBytes = valid.totalBytes + 1))) {
            assertEquals(Policy.Choice.REFUSE, choose(sample))
            assertEquals(Policy.Choice.REFUSE, choose(sample, ready = Policy.Choice.LFM))
        }
    }

    @Test fun invalidColdBudgetsCannotRemoveTheReserveOrCauseAnUnconfiguredFallback() {
        for (budget in listOf(-1L, 0L, Policy.RESIDENT_RESERVE_BYTES - 1, Policy.RESIDENT_RESERVE_BYTES)) {
            assertEquals(Policy.Choice.REFUSE, choose(primary = budget))
            assertEquals(Policy.Choice.REFUSE, choose(small = budget))
        }
    }

    @Test fun invalidResidentMarkerCannotTriggerAnAutomaticProfileChange() {
        assertEquals(Policy.Choice.REFUSE, choose(memory(4096), ready = Policy.Choice.REFUSE))
    }

    @Test fun refusalHeadroomUsesTheMinimumEligibleColdProfile() {
        assertEquals(reviewedExampleBudget, required())
        assertEquals(Policy.DEFAULT_PRIMARY_COLD_BYTES, required(packaged = false))
        assertEquals(Policy.DEFAULT_PRIMARY_COLD_BYTES, required(validated = false))
        assertEquals(Policy.DEFAULT_PRIMARY_COLD_BYTES, required(small = 4096 * mib))
    }

    @Test fun readyResidentRefusalReportsItsReserveRatherThanItsColdWeights() {
        assertEquals(Policy.RESIDENT_RESERVE_BYTES, required(ready = Policy.Choice.LFM))
        assertEquals(Policy.RESIDENT_RESERVE_BYTES, required(ready = Policy.Choice.SMALL))
        // Merely initialized engines pass null; their headroom remains cold.
        assertEquals(reviewedExampleBudget, required(ready = null))
    }

    @Test fun unvalidatedOrInvalidResidentHasNoMisleadingMemoryRequirement() {
        assertNull(required(ready = Policy.Choice.SMALL, validated = false))
        assertNull(required(ready = Policy.Choice.SMALL, packaged = false))
        assertNull(required(ready = Policy.Choice.REFUSE))
    }

    @Test fun invalidColdNumbersCannotBePublishedAsRequiredHeadroom() {
        for (budget in listOf(-1L, 0L, Policy.RESIDENT_RESERVE_BYTES - 1, Policy.RESIDENT_RESERVE_BYTES)) {
            assertNull(required(primary = budget))
            assertEquals(Policy.DEFAULT_PRIMARY_COLD_BYTES, required(small = budget))
        }
    }

    @Test fun oneAcknowledgedRecoveryCanMakeFreshColdAdmissionFit() = runBlocking {
        var reads = 0
        var readyReads = 0
        var cleanups = 0
        val first = memory(1791)
        val second = memory(2281)
        val result = Policy.chooseWithIdleRecovery(
            sample = { if (reads++ == 0) first else second },
            ready = { readyReads++; null }, smallColdBytes = reviewedExampleBudget,
            smallPackaged = true, smallAndroidValidated = true,
            releaseIdleOwned = { cleanups++ },
        )
        assertEquals(Policy.Choice.SMALL, result.choice)
        assertEquals(second, result.memory)
        assertNull(result.readyResident)
        assertTrue(result.recoveryAttempted)
        assertEquals(2, reads)
        assertEquals(2, readyReads)
        assertEquals(1, cleanups)
    }

    @Test fun continuedRefusalDoesNotLoopCleanupOrSampling() = runBlocking {
        var reads = 0
        var cleanups = 0
        val result = Policy.chooseWithIdleRecovery(
            sample = { reads++; memory(1791) }, ready = { null },
            smallColdBytes = reviewedExampleBudget, smallPackaged = true, smallAndroidValidated = true,
            releaseIdleOwned = { cleanups++ },
        )
        assertEquals(Policy.Choice.REFUSE, result.choice)
        assertTrue(result.recoveryAttempted)
        assertEquals(2, reads)
        assertEquals(1, cleanups)
    }

    @Test fun fittingInitialChoiceDoesNotTouchIdleResources() = runBlocking {
        for (resident in listOf(null, Policy.Choice.SMALL)) {
            var reads = 0
            var cleanups = 0
            val result = Policy.chooseWithIdleRecovery(
                sample = { reads++; memory(4096) }, ready = { resident },
                smallColdBytes = reviewedExampleBudget, smallPackaged = true, smallAndroidValidated = true,
                releaseIdleOwned = { cleanups++ },
            )
            assertEquals(resident ?: Policy.Choice.LFM, result.choice)
            assertFalse(result.recoveryAttempted)
            assertEquals(1, reads)
            assertEquals(0, cleanups)
        }
    }

    @Test fun failedOrCancelledCleanupPropagatesWithoutResampling() {
        for (failure in listOf(IllegalStateException("fixture close failed"), CancellationException("fixture stop"))) {
            var reads = 0
            var cleanups = 0
            var caught: Throwable? = null
            try {
                runBlocking {
                    Policy.chooseWithIdleRecovery(
                        sample = { reads++; memory(1791) }, ready = { null },
                        smallColdBytes = reviewedExampleBudget, smallPackaged = true, smallAndroidValidated = true,
                        releaseIdleOwned = { cleanups++; throw failure },
                    )
                }
                fail("Expected original cleanup failure")
            } catch (error: Throwable) { caught = error }
            assertSame(failure, caught)
            assertEquals(1, reads)
            assertEquals(1, cleanups)
        }
    }

    @Test fun callerCancellationDuringNormallyReturningCleanupPreventsResampling() {
        var reads = 0
        var cleanups = 0
        var cancelled = false
        try {
            runBlocking {
                Policy.chooseWithIdleRecovery(
                    sample = { reads++; memory(1791) }, ready = { null },
                    smallColdBytes = reviewedExampleBudget, smallPackaged = true, smallAndroidValidated = true,
                    releaseIdleOwned = { cleanups++; currentCoroutineContext().cancel() },
                )
            }
        } catch (_: CancellationException) { cancelled = true }
        assertTrue(cancelled)
        assertEquals(1, reads)
        assertEquals(1, cleanups)
    }

    @Test fun cancelledEntryNeverSamplesOrCleansUp() {
        var reads = 0
        var cleanups = 0
        var cancelled = false
        try {
            runBlocking {
                currentCoroutineContext().cancel()
                Policy.chooseWithIdleRecovery(
                    sample = { reads++; memory(1791) }, ready = { null },
                    smallColdBytes = reviewedExampleBudget, smallPackaged = true, smallAndroidValidated = true,
                    releaseIdleOwned = { cleanups++ },
                )
            }
        } catch (_: CancellationException) { cancelled = true }
        assertTrue(cancelled)
        assertEquals(0, reads)
        assertEquals(0, cleanups)
    }

    @Test fun freshDecisionAfterFencedCleanupCanPreserveANewerReadyUse() = runBlocking {
        var resident: Policy.Choice? = null
        var reads = 0
        var cleanups = 0
        val result = Policy.chooseWithIdleRecovery(
            sample = { reads++; memory(1024) }, ready = { resident },
            smallColdBytes = reviewedExampleBudget, smallPackaged = true, smallAndroidValidated = true,
            // The injected owner-fenced callback owns release. A newer ready
            // use may exist when it returns; the helper must read it again.
            releaseIdleOwned = { cleanups++; resident = Policy.Choice.LFM },
        )
        assertEquals(Policy.Choice.LFM, result.choice)
        assertEquals(Policy.Choice.LFM, result.readyResident)
        assertTrue(result.recoveryAttempted)
        assertEquals(2, reads)
        assertEquals(1, cleanups)
    }
}
