package com.example.meowmba.core.agent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

class LocalChatTurnObserverTest {
    @Test fun concurrentRequestResetCannotReplaceOwnedTerminalSnapshotOrTicket() = runBlocking {
        val seen = mutableListOf<LocalChatTurnObserver.Terminal>()
        val observer = LocalChatTurnObserver { seen += it }
        val lease = Mutex()
        val terminalReady = CompletableDeferred<Unit>()
        val otherClearedGlobal = CompletableDeferred<Unit>()
        val firstTicket = Any()
        val otherTicket = Any()
        var latestOwner: Any? = null
        var globalMetrics: String? = null
        val first = launch {
            withContext(observer) {
                val request = coroutineContext[LocalChatTurnObserver]!!.openRequest(1)
                try {
                    lease.withLock {
                        latestOwner = firstTicket
                        val ownTerminal = "{\"managed_generation_id\":2}"
                        globalMetrics = ownTerminal
                        terminalReady.complete(Unit)
                        otherClearedGlobal.await() // Same window as suspendable guard.finish.
                        assertNull(globalMetrics)
                        request.complete(2, ownTerminal, firstTicket)
                    }
                } finally { request.close() }
            }
        }
        val other = launch {
            terminalReady.await()
            globalMetrics = null // Another attempt starts before acquiring the lease.
            otherClearedGlobal.complete(Unit)
            withContext(observer) {
                val request = coroutineContext[LocalChatTurnObserver]!!.openRequest(3)
                try {
                    lease.withLock {
                        latestOwner = otherTicket
                        globalMetrics = "{\"managed_generation_id\":4}"
                        request.complete(4, globalMetrics!!, otherTicket)
                    }
                } finally { request.close() }
            }
        }
        joinAll(first, other)
        assertEquals(listOf(1L, 3L), seen.map { it.requestId })
        assertEquals("{\"managed_generation_id\":2}", seen[0].metricsJson)
        assertSame(firstTicket, seen[0].releaseTicket)
        assertSame(otherTicket, latestOwner)
        assertSame(otherTicket, seen[1].releaseTicket)
        assertEquals("{\"managed_generation_id\":4}", globalMetrics)
    }

    @Test fun successfulNativeTerminalPublishesOnceBeforePublicDelivery() {
        val order = mutableListOf<String>()
        val observer = LocalChatTurnObserver { order += "native-terminal" }
        val request = observer.openRequest(1)
        request.complete(2, "{}", Any())
        order += "public-complete"
        request.fail("ignored.late.failure", false)
        request.complete(2, "ignored", Any())
        request.close()
        assertEquals(listOf("native-terminal", "public-complete"), order)
    }

    @Test fun finalFailureUsesCapturedOldTicketWithoutReadingANewerOwner() {
        val seen = mutableListOf<LocalChatTurnObserver.Terminal>()
        val request = LocalChatTurnObserver { seen += it }.openRequest(7)
        val own = Any()
        request.recordNativeFailure(8, "{\"generation\":8}", own)
        val newerOwner = Any()
        request.fail("java.lang.IllegalStateException", false)
        request.close()
        val terminal = seen.single()
        assertEquals(LocalChatTurnObserver.Outcome.FAILED, terminal.outcome)
        assertEquals(7L, terminal.requestId)
        assertEquals(8L, terminal.managedGenerationId)
        assertSame(own, terminal.releaseTicket)
        assertNotSame(newerOwner, terminal.releaseTicket)
        assertEquals("java.lang.IllegalStateException", terminal.failureType)
    }

    @Test fun retryClearsEarlierFailureAndDoesNotConsumeSuccessfulTurnCallback() {
        val seen = mutableListOf<LocalChatTurnObserver.Terminal>()
        val request = LocalChatTurnObserver { seen += it }.openRequest(1)
        request.beginAttempt()
        request.recordNativeFailure(2, "old-attempt", Any())
        assertTrue(seen.isEmpty())
        request.beginAttempt()
        val currentTicket = Any()
        request.complete(4, "successful-attempt", currentTicket)
        request.close()
        assertEquals(LocalChatTurnObserver.Outcome.COMPLETED, seen.single().outcome)
        assertEquals(4L, seen.single().managedGenerationId)
        assertEquals("successful-attempt", seen.single().metricsJson)
        assertSame(currentTicket, seen.single().releaseTicket)
    }

    @Test fun finalPreNativeFailureCannotInheritAnEarlierAttemptsSnapshot() {
        val seen = mutableListOf<LocalChatTurnObserver.Terminal>()
        val request = LocalChatTurnObserver { seen += it }.openRequest(1)
        request.recordNativeFailure(2, "earlier", Any())
        request.beginAttempt()
        request.fail("fresh.admission.refusal", false)
        request.close()
        assertNull(seen.single().managedGenerationId)
        assertNull(seen.single().metricsJson)
        assertNull(seen.single().releaseTicket)
        assertEquals(LocalChatTurnObserver.Outcome.FAILED, seen.single().outcome)
    }

    @Test fun observerExceptionsIncludingCancellationCannotAbortProductDelivery() {
        listOf<Throwable>(IllegalStateException("observer"), AssertionError("observer"),
            CancellationException("observer"), OutOfMemoryError("synthetic observer")).forEach { error ->
            var calls = 0
            var publicDelivered = false
            val request = LocalChatTurnObserver { calls++; throw error }.openRequest(1)
            request.complete(2, "{}", Any())
            publicDelivered = true
            request.fail("ignored", false)
            request.close()
            assertTrue(publicDelivered)
            assertEquals(1, calls)
        }
    }

    @Test fun cancelledTurnIsExplicitAndClosePreventsLaterPublications() {
        val seen = mutableListOf<LocalChatTurnObserver.Terminal>()
        val observer = LocalChatTurnObserver { seen += it }
        val first = observer.openRequest(1)
        first.recordNativeFailure(2, "cancelled-own-generation", Any())
        first.fail("kotlinx.coroutines.CancellationException", true)
        first.close()
        val cancelledBeforeNative = observer.openRequest(3)
        cancelledBeforeNative.close()
        cancelledBeforeNative.fail("cancelled-after-close", true)
        cancelledBeforeNative.complete(4, "must-not-publish", Any())
        assertEquals(1, seen.size)
        assertEquals(LocalChatTurnObserver.Outcome.CANCELLED, seen.single().outcome)
        assertEquals(2L, seen.single().managedGenerationId)
    }

    @Test fun concurrentSuccessAndFailureDeliverAtMostOneTerminal() {
        val calls = AtomicInteger()
        val event = AtomicReference<LocalChatTurnObserver.Terminal>()
        val request = LocalChatTurnObserver { calls.incrementAndGet(); event.set(it) }.openRequest(1)
        request.recordNativeFailure(2, "failure", Any())
        val begin = CountDownLatch(1)
        val success = Thread { begin.await(); request.complete(2, "success", Any()) }
        val failure = Thread { begin.await(); request.fail("synthetic.failure", false) }
        success.start(); failure.start(); begin.countDown()
        success.join(2000); failure.join(2000)
        assertFalse(success.isAlive); assertFalse(failure.isAlive)
        request.close()
        assertEquals(1, calls.get())
        assertEquals(1L, event.get().requestId)
    }

    @Test fun callbackRunsOutsideStateLockAndNormalCollectionCanCloseAfterIt() {
        var closedFromOtherThread = false
        var closer: Thread? = null
        lateinit var request: LocalChatTurnObserver.Request
        request = LocalChatTurnObserver {
            val closed = CountDownLatch(1)
            closer = Thread { request.close(); closed.countDown() }.also { it.start() }
            closedFromOtherThread = closed.await(1, TimeUnit.SECONDS)
        }.openRequest(1)
        request.complete(2, "{}", Any())
        closer!!.join(2000)
        assertTrue(closedFromOtherThread)
        assertFalse(closer!!.isAlive)
        request.complete(4, "closed", Any())
    }
}
