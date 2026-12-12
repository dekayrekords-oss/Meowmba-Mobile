package com.example.meowmba

import com.example.meowmba.core.audio.IdleNativeResource
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Fake pointers and injected errors only. These tests do not initialize
 * Kokoro/JNI/audio, exhaust the heap or measure Android resident memory. */
class IdleNativeResourceTest {
    private class Handle(val id: Int) { var closed = false }

    private fun await(latch: CountDownLatch) {
        assertTrue("Worker did not acknowledge its barrier", latch.await(5, TimeUnit.SECONDS))
    }

    @Test fun lazyCacheHasOneResourceAndEveryUseGetsANewTicket() {
        var opens = 0
        var closes = 0
        val cache = IdleNativeResource<Handle> { check(!it.closed); it.closed = true; closes++ }
        assertFalse(cache.isLoaded)
        assertNull(cache.memoryTicket())
        val first = cache.withResource({ Handle(++opens) }) { it }
        val firstTicket = checkNotNull(cache.memoryTicket())
        val second = cache.withResource({ Handle(++opens) }) { it }
        val secondTicket = checkNotNull(cache.memoryTicket())
        assertSame(first, second)
        assertNotSame(firstTicket, secondTicket)
        assertEquals(1, opens)
        assertFalse(cache.tryUnloadIdle(null))
        assertFalse(cache.tryUnloadIdle(firstTicket))
        assertEquals(0, closes)
        assertTrue(cache.tryUnloadIdle(secondTicket))
        assertFalse(cache.isLoaded)
        assertNull(cache.memoryTicket())
        assertEquals(1, closes)
    }

    @Test fun ticketAndIdleAttemptDoNotWaitForActiveNativeUse() {
        val entered = CountDownLatch(1)
        val acknowledge = CountDownLatch(1)
        val closes = AtomicInteger()
        val cache = IdleNativeResource<Handle> { it.closed = true; closes.incrementAndGet() }
        val worker = Executors.newSingleThreadExecutor { Thread(it, "voice-use-fixture").apply { isDaemon = true } }
        val observer = Executors.newSingleThreadExecutor { Thread(it, "voice-idle-fixture").apply { isDaemon = true } }
        try {
            val use = worker.submit<Unit> {
                cache.withResource({ Handle(1) }) { handle ->
                    entered.countDown()
                    await(acknowledge)
                    assertFalse(handle.closed)
                }
            }
            await(entered)
            val ticket = observer.submit<Any?> { cache.memoryTicket() }.get(5, TimeUnit.SECONDS)
            assertNotNull(ticket)
            val released = observer.submit<Boolean> { cache.tryUnloadIdle(ticket) }.get(5, TimeUnit.SECONDS)
            assertFalse(released)
            assertEquals(0, closes.get())
            acknowledge.countDown()
            use.get(5, TimeUnit.SECONDS)
            assertTrue(cache.tryUnloadIdle(ticket))
            assertEquals(1, closes.get())
        } finally {
            acknowledge.countDown()
            worker.shutdownNow(); observer.shutdownNow()
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
            assertTrue(observer.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun explicitUnloadWaitsForUseAcknowledgementBeforeClosing() {
        val entered = CountDownLatch(1)
        val acknowledge = CountDownLatch(1)
        val closeRequested = CountDownLatch(1)
        val nativeAcknowledged = AtomicBoolean()
        val closed = AtomicBoolean()
        val cache = IdleNativeResource<Handle> {
            check(nativeAcknowledged.get()) { "Freed before native use acknowledged" }
            it.closed = true
            closed.set(true)
        }
        val worker = Executors.newSingleThreadExecutor { Thread(it, "voice-ack-fixture").apply { isDaemon = true } }
        val closer = Executors.newSingleThreadExecutor { Thread(it, "voice-close-fixture").apply { isDaemon = true } }
        try {
            val use = worker.submit<Unit> {
                cache.withResource({ Handle(1) }) {
                    entered.countDown(); await(acknowledge); nativeAcknowledged.set(true)
                }
            }
            await(entered)
            val close = closer.submit<Boolean> { closeRequested.countDown(); cache.unload() }
            await(closeRequested)
            assertFalse(closed.get())
            acknowledge.countDown()
            use.get(5, TimeUnit.SECONDS)
            assertTrue(close.get(5, TimeUnit.SECONDS))
            assertTrue(closed.get())
            assertFalse(cache.isLoaded)
        } finally {
            acknowledge.countDown()
            worker.shutdownNow(); closer.shutdownNow()
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
            assertTrue(closer.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun reentrantCallbackCannotUnloadOrAllocateAnotherResource() {
        var opens = 0
        var closes = 0
        val cache = IdleNativeResource<Handle> { it.closed = true; closes++ }
        cache.withResource({ Handle(++opens) }) { handle ->
            assertFalse(cache.tryUnloadIdle(cache.memoryTicket()))
            assertFalse(cache.unloadOwned(cache.memoryTicket()))
            assertThrows(IllegalStateException::class.java) { cache.unload() }
            assertThrows(IllegalStateException::class.java) {
                cache.withResource({ Handle(++opens) }) { fail("Reentrant use reached native work") }
            }
            assertFalse(handle.closed)
        }
        assertEquals(1, opens)
        assertEquals(0, closes)
        assertTrue(cache.tryUnloadIdle(cache.memoryTicket()))
        assertEquals(1, closes)
    }

    @Test fun ownedUnloadWaitsForUseAcknowledgementBeforeClosing() {
        val entered = CountDownLatch(1)
        val acknowledge = CountDownLatch(1)
        val closeRequested = CountDownLatch(1)
        val nativeAcknowledged = AtomicBoolean()
        val closed = AtomicBoolean()
        val cache = IdleNativeResource<Handle> {
            check(nativeAcknowledged.get()) { "Freed before native use acknowledged" }
            it.closed = true
            closed.set(true)
        }
        val worker = Executors.newSingleThreadExecutor { Thread(it, "voice-owned-use-fixture").apply { isDaemon = true } }
        val closer = Executors.newSingleThreadExecutor { Thread(it, "voice-owned-close-fixture").apply { isDaemon = true } }
        try {
            val use = worker.submit<Unit> {
                cache.withResource({ Handle(1) }) {
                    entered.countDown(); await(acknowledge); nativeAcknowledged.set(true)
                }
            }
            await(entered)
            val ticket = checkNotNull(cache.memoryTicket())
            val close = closer.submit<Boolean> { closeRequested.countDown(); cache.unloadOwned(ticket) }
            await(closeRequested)
            assertFalse(closed.get())
            assertFalse(close.isDone)
            acknowledge.countDown()
            use.get(5, TimeUnit.SECONDS)
            assertTrue(close.get(5, TimeUnit.SECONDS))
            assertTrue(closed.get())
            assertFalse(cache.isLoaded)
        } finally {
            acknowledge.countDown()
            worker.shutdownNow(); closer.shutdownNow()
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
            assertTrue(closer.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun delayedOldSystemCleanupCannotUnloadNewerUse() {
        val newerEntered = CountDownLatch(1)
        val acknowledge = CountDownLatch(1)
        val closeRequested = CountDownLatch(1)
        val closes = AtomicInteger()
        val cache = IdleNativeResource<Handle> { it.closed = true; closes.incrementAndGet() }
        val handle = cache.withResource({ Handle(1) }) { it }
        val oldSelectionTicket = checkNotNull(cache.memoryTicket())
        val worker = Executors.newSingleThreadExecutor { Thread(it, "voice-newer-use-fixture").apply { isDaemon = true } }
        val closer = Executors.newSingleThreadExecutor { Thread(it, "voice-stale-close-fixture").apply { isDaemon = true } }
        try {
            val newerUse = worker.submit<Unit> {
                cache.withResource({ error("Duplicate graph allocation") }) {
                    newerEntered.countDown(); await(acknowledge); assertFalse(it.closed)
                }
            }
            await(newerEntered)
            val newerTicket = checkNotNull(cache.memoryTicket())
            assertNotSame(oldSelectionTicket, newerTicket)
            val close = closer.submit<Boolean> {
                closeRequested.countDown()
                cache.unloadOwned(oldSelectionTicket)
            }
            await(closeRequested)
            assertFalse(handle.closed)
            acknowledge.countDown()
            newerUse.get(5, TimeUnit.SECONDS)
            assertFalse(close.get(5, TimeUnit.SECONDS))
            assertFalse(handle.closed)
            assertEquals(0, closes.get())
            assertTrue(cache.isLoaded)
            assertFalse(cache.unloadOwned(null))
            assertTrue(cache.unloadOwned(newerTicket))
            assertTrue(handle.closed)
            assertEquals(1, closes.get())
        } finally {
            acknowledge.countDown()
            worker.shutdownNow(); closer.shutdownNow()
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
            assertTrue(closer.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun failedReleaseRetainsPointerAndBlocksReplacementUntilAcknowledged() {
        var opens = 0
        var active = 0
        var peak = 0
        var closes = 0
        var closeAttempts = 0
        var allowClose = false
        val failure = IllegalStateException("Injected native close did not acknowledge")
        val cache = IdleNativeResource<Handle> {
            closeAttempts++
            if (!allowClose) throw failure
            check(!it.closed)
            it.closed = true; active--; closes++
        }
        fun create() = Handle(++opens).also { active++; peak = maxOf(peak, active) }
        val first = cache.withResource(::create) { it }
        val ticket = cache.memoryTicket()
        assertSame(failure, assertThrows(IllegalStateException::class.java) { cache.unloadOwned(ticket) })
        assertTrue(cache.isLoaded)
        assertFalse(first.closed)
        assertSame(ticket, cache.memoryTicket())
        assertSame(failure, assertThrows(IllegalStateException::class.java) {
            cache.withResource(::create) { fail("Quarantined pointer was reused") }
        })
        assertEquals(1, opens)
        assertEquals(1, active)
        assertEquals(2, closeAttempts)
        allowClose = true
        val second = cache.withResource(::create) { it }
        assertNotSame(first, second)
        assertTrue(first.closed)
        assertEquals(2, opens)
        assertEquals(1, active)
        assertEquals(1, peak)
        assertTrue(cache.tryUnloadIdle(cache.memoryTicket()))
        assertEquals(0, active)
        assertEquals(2, closes)
    }

    @Test fun failureInsideUseKeepsFailedUseIdentityAndOwnedPointer() {
        var opens = 0
        var closes = 0
        val cache = IdleNativeResource<Handle> { check(!it.closed); it.closed = true; closes++ }
        val handle = cache.withResource({ Handle(++opens) }) { it }
        val oldTicket = cache.memoryTicket()
        val failure = OutOfMemoryError("Injected voice allocation failure, not heap exhaustion")
        assertSame(failure, assertThrows(OutOfMemoryError::class.java) {
            cache.withResource({ Handle(++opens) }) { throw failure }
        })
        val failedTicket = cache.memoryTicket()
        assertNotSame(oldTicket, failedTicket)
        assertFalse(cache.tryUnloadIdle(oldTicket))
        assertFalse(handle.closed)
        assertEquals(1, opens)
        assertTrue(cache.tryUnloadIdle(failedTicket))
        assertTrue(handle.closed)
        assertEquals(1, closes)
    }

    @Test fun creatorFailureDoesNotInventAnOwnedPointerOrReleaseIt() {
        var closes = 0
        val cache = IdleNativeResource<Handle> { closes++ }
        val failure = OutOfMemoryError("Injected creator failure before publication")
        assertSame(failure, assertThrows(OutOfMemoryError::class.java) {
            cache.withResource({ throw failure }) { fail("Failed creation was published") }
        })
        assertFalse(cache.isLoaded)
        assertNull(cache.memoryTicket())
        assertFalse(cache.tryUnloadIdle(null))
        assertFalse(cache.unload())
        assertEquals(0, closes)
    }

    @Test fun releaseCallbackCannotReenterUseAndCannotDropItsPointerOnFailure() {
        lateinit var cache: IdleNativeResource<Handle>
        var openAttempts = 0
        var rejectClose = true
        cache = IdleNativeResource {
            assertFalse(cache.tryUnloadIdle(cache.memoryTicket()))
            assertFalse(cache.unloadOwned(cache.memoryTicket()))
            if (rejectClose) cache.withResource({ Handle(++openAttempts) }) { }
            it.closed = true
        }
        val handle = cache.withResource({ Handle(++openAttempts) }) { it }
        assertThrows(IllegalStateException::class.java) { cache.unload() }
        assertTrue(cache.isLoaded)
        assertFalse(handle.closed)
        assertEquals(1, openAttempts)
        rejectClose = false
        assertTrue(cache.unload())
        assertTrue(handle.closed)
        assertFalse(cache.isLoaded)
    }

    @Test fun repeatedUsesAndReleasesNeverAccumulateFakeNativeOwners() {
        var opens = 0
        var closes = 0
        var active = 0
        var peak = 0
        val cache = IdleNativeResource<Handle> {
            check(!it.closed); it.closed = true; closes++; active--
        }
        repeat(100) {
            cache.withResource({ Handle(++opens).also { active++; peak = maxOf(peak, active) } }) { }
            val firstTicket = cache.memoryTicket()
            cache.withResource({ error("Duplicate graph allocation") }) { }
            assertFalse(cache.tryUnloadIdle(firstTicket))
            assertTrue(cache.tryUnloadIdle(cache.memoryTicket()))
            assertEquals(0, active)
        }
        assertEquals(100, opens)
        assertEquals(opens, closes)
        assertEquals(1, peak)
        assertFalse(cache.isLoaded)
    }
}
