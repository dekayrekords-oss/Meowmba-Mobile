package com.example.meowmba

import com.example.meowmba.core.agent.LocalModelIdleRelease
import com.example.meowmba.core.agent.LocalNativeModelPool
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LocalModelIdleReleaseTest {
    private class Resource : AutoCloseable {
        var closeAttempts = 0
        var rejectClose = false
        override fun close() {
            closeAttempts++
            check(!rejectClose) { "Synthetic close failure" }
        }
    }
    private class Harness(scope: CoroutineScope, clock: () -> Long) {
        lateinit var idle: LocalModelIdleRelease
        val pool = LocalNativeModelPool(clock = clock,
            onUseStarted = { idle.onUseStarted() },
            onUseCompleted = { idle.onUseCompleted(it) })
        init {
            idle = LocalModelIdleRelease(scope,
                currentTicket = { pool.releaseTicket() },
                release = { pool.releaseTicketWhenIdle(it) })
        }
    }

    @Test fun completedForegroundTurnReleasesOnceAtThirtySeconds() = runTest {
        val harness = Harness(backgroundScope) { testScheduler.currentTime }
        val model = Resource()
        harness.pool.withModel("text", { model }) { }
        runCurrent()
        advanceTimeBy(29_999); runCurrent()
        assertTrue(harness.pool.isLoaded())
        advanceTimeBy(1); runCurrent()
        assertFalse(harness.pool.isLoaded())
        assertEquals(1, model.closeAttempts)
        advanceTimeBy(120_000); runCurrent()
        assertEquals(1, model.closeAttempts)
    }

    @Test fun backgroundDuringGenerationWaitsForAcknowledgementThenFiveSecondGrace() = runTest {
        val harness = Harness(backgroundScope) { testScheduler.currentTime }
        val model = Resource()
        val acknowledged = CompletableDeferred<Unit>()
        val turn = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            harness.pool.withModel("text", { model }) { acknowledged.await() }
        }
        assertTrue(harness.pool.isBusy)
        harness.idle.setAppVisible(false)
        runCurrent(); advanceTimeBy(5_000); runCurrent()
        assertEquals(0, model.closeAttempts)
        assertFalse(turn.isCompleted)
        acknowledged.complete(Unit); runCurrent()
        assertTrue(turn.isCompleted)
        assertEquals(0, model.closeAttempts)
        advanceTimeBy(4_999); runCurrent()
        assertTrue(harness.pool.isLoaded())
        advanceTimeBy(1); runCurrent()
        assertFalse(harness.pool.isLoaded())
        assertEquals(1, model.closeAttempts)
    }

    @Test fun cancelledOpeningBackgroundLeaseRetainsHandleUntilCreationAcknowledges() = runTest {
        val harness = Harness(backgroundScope) { testScheduler.currentTime }
        val model = Resource()
        val creation = CompletableDeferred<Unit>()
        val opening = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            harness.pool.withModelSuspending("text", create = {
                withContext(NonCancellable) { creation.await() }
                model
            }) { fail("Cancelled creation must not generate") }
        }
        assertNotNull(harness.pool.releaseTicket())
        harness.idle.setAppVisible(false)
        runCurrent(); advanceTimeBy(5_000); runCurrent()
        opening.cancel()
        assertEquals(0, model.closeAttempts)
        creation.complete(Unit); runCurrent()
        assertTrue(opening.isCompleted)
        assertTrue(harness.pool.isLoaded())
        advanceTimeBy(5_000); runCurrent()
        assertFalse(harness.pool.isLoaded())
        assertEquals(1, model.closeAttempts)
    }

    @Test fun newerUseCancelsThePreviousDeadlineEvenWhenItReusesTheSameEngine() = runTest {
        val harness = Harness(backgroundScope) { testScheduler.currentTime }
        val model = Resource()
        harness.pool.withModel("text", { model }) { }
        runCurrent(); advanceTimeBy(20_000); runCurrent()
        harness.pool.withModel("text", { fail("Should reuse"); model }) { }
        runCurrent(); advanceTimeBy(10_001); runCurrent()
        assertTrue(harness.pool.isLoaded())
        assertEquals(0, model.closeAttempts)
        advanceTimeBy(19_999); runCurrent()
        assertFalse(harness.pool.isLoaded())
        assertEquals(1, model.closeAttempts)
    }

    @Test fun backgroundBeforeDemandLoadsNothingAndUsesShortGraceAfterDemand() = runTest {
        val harness = Harness(backgroundScope) { testScheduler.currentTime }
        harness.idle.setAppVisible(false)
        runCurrent(); advanceTimeBy(60_000); runCurrent()
        assertFalse(harness.pool.isLoaded())
        val model = Resource()
        harness.pool.withModel("text", { model }) { }
        runCurrent(); advanceTimeBy(5_000); runCurrent()
        assertFalse(harness.pool.isLoaded())
        assertEquals(1, model.closeAttempts)
    }

    @Test fun failedCloseStaysOwnedAndDoesNotStartARetryLoop() = runTest {
        val harness = Harness(backgroundScope) { testScheduler.currentTime }
        val model = Resource().apply { rejectClose = true }
        harness.pool.withModel("text", { model }) { }
        runCurrent(); advanceTimeBy(30_000); runCurrent()
        assertTrue(harness.pool.isLoaded())
        assertEquals(1, model.closeAttempts)
        advanceTimeBy(120_000); runCurrent()
        assertEquals(1, model.closeAttempts)
        model.rejectClose = false
        harness.idle.setAppVisible(false)
        runCurrent(); advanceTimeBy(5_000); runCurrent()
        assertFalse(harness.pool.isLoaded())
        assertEquals(2, model.closeAttempts)
    }
}
