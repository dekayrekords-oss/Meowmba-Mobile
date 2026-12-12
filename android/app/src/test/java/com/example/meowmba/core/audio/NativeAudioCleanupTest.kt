package com.example.meowmba.core.audio

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test

/** Fault injection only: no JNI, microphone, real OOM pressure or scheduler sleeps. */
@OptIn(ExperimentalCoroutinesApi::class)
class NativeAudioCleanupTest {
    @Test fun allocationFailureAfterStreamCreationStillClosesIt() {
        val stream = Any()
        var closes = 0
        val owner = NativeAudioStreamOwner<Any> { assertSame(stream, it); closes++ }
        val failure = OutOfMemoryError("injected frame allocation failure")
        try {
            owner.use({ stream }) { throw failure }
            fail("Expected injected allocation failure")
        } catch (actual: OutOfMemoryError) { assertSame(failure, actual) }
        assertEquals(1, closes)
        owner.releasePending()
        assertEquals(1, closes)
    }

    @Test fun closeFailurePreservesPrimaryFailureAndPreventsReplacement() {
        val first = Any()
        var failing = true
        var creations = 0
        val closeFailure = IllegalStateException("injected close failure")
        val owner = NativeAudioStreamOwner<Any> {
            assertSame(first, it)
            if (failing) throw closeFailure
        }
        val primary = OutOfMemoryError("injected post-create failure")
        try {
            owner.use({ creations++; first }) { throw primary }
            fail("Expected injected failure")
        } catch (actual: OutOfMemoryError) {
            assertSame(primary, actual)
            assertSame(closeFailure, actual.suppressed.single())
        }
        try {
            owner.adopt { creations++; Any() }
            fail("Must not replace a stream whose close failed")
        } catch (actual: IllegalStateException) { assertSame(closeFailure, actual) }
        assertEquals(1, creations)
        failing = false
        owner.releasePending()
        owner.releasePending() // successful close is not repeated
    }

    @Test fun successfulUseReturnsValueAndClosesExactlyOnce() {
        var closes = 0
        val owner = NativeAudioStreamOwner<Any> { closes++ }
        assertEquals("fixture", owner.use({ Any() }) { "fixture" })
        owner.releasePending()
        assertEquals(1, closes)
    }

    @Test fun registryRetainsFailedOwnerAndExplicitRetryIsOnePass() = runTest {
        val registry = NativeAudioCleanupRegistry(1, StandardTestDispatcher(testScheduler))
        var attempts = 0
        var failing = true
        val first = NativeAudioCleanupOwner(registry) {
            attempts++
            if (failing) error("injected model close failure")
        }
        first.beforeNativeAllocation()
        first.request()
        runCurrent()
        try { first.await(); fail("Close must report its failure") }
        catch (_: IllegalStateException) { }
        assertEquals(1, attempts) // await did not silently issue another request
        assertEquals(1, registry.ownerCount)
        assertEquals(1, registry.failedCount)
        val replacement = NativeAudioCleanupOwner(registry) { }
        try { replacement.beforeNativeAllocation(); fail("Failed owner occupies its slot") }
        catch (_: IllegalStateException) { }
        assertFalse(registry.retryFailedOnce())
        assertEquals(2, attempts)
        failing = false
        assertTrue(registry.retryFailedOnce())
        assertEquals(3, attempts)
        assertEquals(0, registry.ownerCount)
        replacement.beforeNativeAllocation()
        replacement.request().await()
    }

    @Test fun lowMemoryRetryDoesNotRetireActiveNativeOwner() = runTest {
        val registry = NativeAudioCleanupRegistry(1, StandardTestDispatcher(testScheduler))
        var closes = 0
        val owner = NativeAudioCleanupOwner(registry) { closes++ }
        owner.beforeNativeAllocation()
        assertTrue(registry.retryFailedOnce())
        assertEquals(0, closes)
        assertEquals(1, registry.ownerCount)
        owner.request().await()
        assertEquals(1, closes)
        try { owner.beforeNativeAllocation(); fail("A retired engine cannot restart") }
        catch (_: IllegalStateException) { }
    }

    @Test fun cancelledWorkerIsNotAcknowledgedUntilNativeFinallyExits() = runTest {
        val registry = NativeAudioCleanupRegistry(1, StandardTestDispatcher(testScheduler))
        val nativeUse = Mutex()
        val entered = CompletableDeferred<Unit>()
        val finishNative = CompletableDeferred<Unit>()
        var closes = 0
        val owner = NativeAudioCleanupOwner(registry) { nativeUse.withLock { closes++ } }
        owner.beforeNativeAllocation()
        val worker = launch {
            nativeUse.withLock {
                entered.complete(Unit)
                try { CompletableDeferred<Unit>().await() }
                finally { withContext(NonCancellable) { finishNative.await() } }
            }
        }
        entered.await()
        worker.cancel()
        val cleanup = owner.request()
        runCurrent()
        assertFalse(worker.isCompleted)
        assertFalse(cleanup.isCompleted)
        assertEquals(0, closes)
        finishNative.complete(Unit)
        worker.join()
        cleanup.await()
        assertEquals(1, closes)
        assertEquals(0, registry.ownerCount)
    }

    @Test fun callerCancellationDoesNotCancelProcessOwnedCleanup() = runTest {
        val registry = NativeAudioCleanupRegistry(1, StandardTestDispatcher(testScheduler))
        val enteredClose = CompletableDeferred<Unit>()
        val finishClose = CompletableDeferred<Unit>()
        var closes = 0
        val owner = NativeAudioCleanupOwner(registry) {
            enteredClose.complete(Unit)
            finishClose.await()
            closes++
        }
        owner.beforeNativeAllocation()
        val caller = launch { owner.request(); owner.await() }
        enteredClose.await()
        caller.cancel(CancellationException("fixture owner scope ended"))
        caller.join()
        assertEquals(1, registry.ownerCount)
        finishClose.complete(Unit)
        runCurrent()
        assertEquals(1, closes)
        assertEquals(0, registry.ownerCount)
    }

    @Test fun repeatedReleaseSharesOneInFlightCloseAndUnusedWrapperNeedsNoSlot() = runTest {
        val registry = NativeAudioCleanupRegistry(1, StandardTestDispatcher(testScheduler))
        val finishClose = CompletableDeferred<Unit>()
        var closes = 0
        val unused = NativeAudioCleanupOwner(registry) { error("No native allocation exists") }
        unused.request().await()
        assertEquals(0, registry.ownerCount)
        val owner = NativeAudioCleanupOwner(registry) { closes++; finishClose.await() }
        owner.beforeNativeAllocation()
        val first = owner.request()
        assertSame(first, owner.request())
        runCurrent()
        assertEquals(1, closes)
        finishClose.complete(Unit)
        first.await()
        assertSame(first, owner.request())
        assertEquals(1, closes)
    }

    @Test fun captureHandoffTimeoutDoesNotAcknowledgeCloseOrRetireCachedModel() = runTest {
        val registry = NativeAudioCleanupRegistry(1, StandardTestDispatcher(testScheduler))
        val finishNative = CompletableDeferred<Unit>()
        var captureCloses = 0
        var modelCloses = 0
        val owner = NativeAudioCleanupOwner(registry) { modelCloses++ }
        owner.beforeNativeAllocation()
        val acknowledgement = registry.captureAcknowledgement {
            finishNative.await()
            captureCloses++
        }
        acknowledgement.start()
        assertNull(withTimeoutOrNull(1) { acknowledgement.await(); true })
        assertFalse(acknowledgement.isCompleted)
        assertEquals(0, captureCloses)
        assertEquals(0, modelCloses)
        assertEquals(1, registry.ownerCount)
        finishNative.complete(Unit)
        acknowledgement.await()
        assertEquals(1, captureCloses)
        assertEquals(0, modelCloses)
        owner.request().await()
        assertEquals(1, modelCloses)
    }
}
