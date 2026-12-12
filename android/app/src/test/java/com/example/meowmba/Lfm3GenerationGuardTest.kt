package com.example.meowmba

import com.example.meowmba.core.agent.BasicChatUnavailable
import com.example.meowmba.core.agent.Lfm3GenerationGuard
import com.example.meowmba.core.agent.LocalInferenceCancellation
import com.example.meowmba.core.agent.withLocalInferenceCancellation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class Lfm3GenerationGuardTest {
    /** A suspended coroutineScope can add a recovered copy even when product
     * code rethrows the exact failure. Accept only that documented shape, not
     * a generic wrapper: every copy retains class/message, a coroutine-boundary
     * frame and a cause chain ending at the same original object. */
    private fun assertSameFailureThroughCoroutineRecovery(expected: Throwable, actual: Throwable) {
        var cursor = actual
        val seen = java.util.IdentityHashMap<Throwable, Boolean>()
        while (cursor !== expected) {
            assertTrue("Recovered failure cause chain contains a cycle", seen.put(cursor, true) == null)
            assertFalse("Original failure was replaced with safety admission", cursor is BasicChatUnavailable)
            assertEquals("Recovery changed the failure class", expected.javaClass, cursor.javaClass)
            assertEquals("Recovery changed the failure message", expected.message, cursor.message)
            assertTrue("Unexpected exception wrapper instead of coroutine recovery",
                cursor.stackTrace.any { it.className == "_COROUTINE._BOUNDARY" })
            cursor = cursor.cause ?: throw AssertionError("Recovered failure lost the original instance")
        }
        assertSame(expected, cursor)
    }

    @Test fun safetySamplingAbortsBlockingNativeWorkBeforeReturningItsReason(): Unit = runBlocking {
        val jni = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val sampler = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val nativeEntered = AtomicBoolean()
        val abort = CountDownLatch(1)
        val aborts = AtomicInteger()
        val acknowledged = AtomicBoolean()
        val unsafe = BasicChatUnavailable(BasicChatUnavailable.Reason.MEMORY, "reserve exhausted")
        try {
            val guard = Lfm3GenerationGuard(
                readSafety = { if (nativeEntered.get()) throw unsafe },
                cancelNative = { aborts.incrementAndGet(); abort.countDown() },
                dispatcher = sampler,
                intervalMs = 5,
            )
            try {
                withTimeout(3_000) { withContext(jni) {
                    guard.protect { safety ->
                        safety.nativeCall {
                            nativeEntered.set(true)
                            check(abort.await(2, TimeUnit.SECONDS)) { "Sampler could not run while JNI blocked" }
                            acknowledged.set(true)
                            throw CancellationException("LFM3 generation was cancelled")
                        }
                    }
                } }
                fail("Unsafe generation was accepted")
            } catch (error: BasicChatUnavailable) { assertSame(unsafe, error) }
            assertTrue(acknowledged.get())
            assertEquals(1, aborts.get())
        } finally { jni.close(); sampler.close() }
    }

    @Test fun healthyCompletionLeavesNoPollingOrLateAbort(): Unit = runTest {
        var reads = 0
        var aborts = 0
        val guard = Lfm3GenerationGuard({ reads++ }, { aborts++ }, StandardTestDispatcher(testScheduler))
        assertEquals("answer", guard.protect { delay(1_250); "answer" })
        assertEquals(3, reads)
        advanceTimeBy(10_000); runCurrent()
        assertEquals(3, reads)
        assertEquals(0, aborts)
    }

    @Test fun finalDeliveryRunsAfterMonitorAcknowledgement(): Unit = runTest {
        var unsafe = false
        var reads = 0
        var aborts = 0
        val guard = Lfm3GenerationGuard(
            { reads++; check(!unsafe) { "must not sample during final delivery" } },
            { aborts++ }, StandardTestDispatcher(testScheduler),
        )
        guard.protect {
            delay(600)
            it.finish()
            unsafe = true
            delay(2_000) // Simulated suspended collector/history delivery.
        }
        assertEquals(2, reads)
        assertEquals(0, aborts)
    }

    @Test fun anUnsafeInitialSampleNeverStartsNativeGeneration(): Unit = runTest {
        val reason = BasicChatUnavailable(BasicChatUnavailable.Reason.TEMPERATURE, "cool first")
        var started = false
        var aborts = 0
        val guard = Lfm3GenerationGuard({ throw reason }, { aborts++ }, StandardTestDispatcher(testScheduler))
        try { guard.protect { started = true }; fail("Unsafe generation started") }
        catch (error: BasicChatUnavailable) { assertSame(reason, error) }
        advanceTimeBy(10_000); runCurrent()
        assertFalse(started)
        assertEquals(1, aborts)
    }

    @Test fun unrelatedNativeFailureKeepsItsIdentityAndStopsTheMonitor(): Unit = runTest {
        var reads = 0
        var aborts = 0
        val failure = IllegalStateException("native decode failed")
        val guard = Lfm3GenerationGuard({ reads++ }, { aborts++ }, StandardTestDispatcher(testScheduler))
        try { guard.protect { it.nativeCall { delay(10); throw failure } }; fail("Native failure swallowed") }
        catch (error: IllegalStateException) { assertSameFailureThroughCoroutineRecovery(failure, error) }
        advanceTimeBy(10_000); runCurrent()
        assertEquals(1, reads)
        assertEquals(0, aborts)
    }

    @Test fun aDownstreamFailureIsNotReclassifiedWhenSafetyTrips(): Unit = runTest {
        val detected = CompletableDeferred<Unit>()
        val failure = IllegalArgumentException("collector persistence failed")
        var reads = 0
        val unsafe = BasicChatUnavailable(BasicChatUnavailable.Reason.MEMORY, "reserve exhausted")
        val guard = Lfm3GenerationGuard(
            { if (++reads > 1) throw unsafe }, { detected.complete(Unit) }, StandardTestDispatcher(testScheduler),
        )
        try {
            guard.protect { detected.await(); throw failure } // Simulated emit/collector failure, outside JNI wrapper.
            fail("Downstream failure swallowed")
        } catch (error: IllegalArgumentException) { assertSameFailureThroughCoroutineRecovery(failure, error) }
        advanceTimeBy(10_000); runCurrent()
        assertEquals(2, reads)
    }

    @Test fun actualErrorsAreNotMaskedByASimultaneousSafetyReason(): Unit = runTest {
        for (failure in listOf(OutOfMemoryError("native allocation"), UnsatisfiedLinkError("runtime linkage"), AssertionError("native invariant"))) {
            val detected = CompletableDeferred<Unit>()
            var reads = 0
            val unsafe = BasicChatUnavailable(BasicChatUnavailable.Reason.MEMORY, "reserve exhausted")
            val guard = Lfm3GenerationGuard(
                { if (++reads > 1) throw unsafe }, { detected.complete(Unit) }, StandardTestDispatcher(testScheduler),
            )
            try {
                guard.protect { safety -> safety.nativeCall { detected.await(); throw failure } }
                fail("Actual Error swallowed")
            } catch (error: Error) { assertSameFailureThroughCoroutineRecovery(failure, error) }
            advanceTimeBy(10_000); runCurrent()
            assertEquals(2, reads)
        }
    }

    @Test fun anExplicitCancellationExceptionIsNotRenamedAsSafetyAdmission(): Unit = runTest {
        val detected = CompletableDeferred<Unit>()
        var reads = 0
        val stop = CancellationException("Explicit Stop")
        val unsafe = BasicChatUnavailable(BasicChatUnavailable.Reason.TEMPERATURE, "cool first")
        val guard = Lfm3GenerationGuard(
            { if (++reads > 1) throw unsafe }, { detected.complete(Unit) }, StandardTestDispatcher(testScheduler),
        )
        try {
            guard.protect { safety -> safety.nativeCall { detected.await(); throw stop } }
            fail("Explicit cancellation swallowed")
        } catch (error: CancellationException) { assertSameFailureThroughCoroutineRecovery(stop, error) }
        advanceTimeBy(10_000); runCurrent()
        assertEquals(2, reads)
    }

    @Test fun explicitStopKeepsCancellationSemanticsWhenSafetyChangesAtTheSameTime(): Unit = runTest {
        val signal = LocalInferenceCancellation()
        val waiting = CompletableDeferred<Unit>()
        var reads = 0
        var aborts = 0
        var stopped = false
        var parentSurvived = false
        val unsafe = BasicChatUnavailable(BasicChatUnavailable.Reason.MEMORY, "reserve exhausted")
        val response = launch(signal) {
            try {
                withLocalInferenceCancellation {
                    Lfm3GenerationGuard(
                        { if (++reads > 1) throw unsafe },
                        { aborts++; signal.requestStop() }, StandardTestDispatcher(testScheduler),
                    ).protect { waiting.complete(Unit); delay(10_000) }
                }
            } catch (_: CancellationException) { stopped = true }
            currentCoroutineContext().ensureActive()
            parentSurvived = true
        }
        runCurrent(); waiting.await()
        advanceTimeBy(500); runCurrent(); response.join()
        assertTrue(stopped)
        assertTrue(parentSurvived)
        assertFalse(response.isCancelled)
        assertEquals(1, aborts)
        advanceTimeBy(10_000); runCurrent()
        assertEquals(2, reads)
    }
}
