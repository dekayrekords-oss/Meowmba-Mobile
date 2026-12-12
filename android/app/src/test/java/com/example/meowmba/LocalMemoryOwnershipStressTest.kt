package com.example.meowmba

import com.example.meowmba.core.agent.LocalNativeModelPool
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

/** Bounded synthetic ownership stress, not an Android memory benchmark.
 * Deferred acknowledgements model native work that cannot release its lease
 * merely because its calling coroutine was cancelled. No timing sleeps. */
class LocalMemoryOwnershipStressTest {
    private class Inventory {
        var live = 0
        var maximumLive = 0
        val resources = mutableListOf<Resource>()
        fun open(): Resource {
            check(live == 0) { "A second resource allocated before close acknowledged" }
            live++
            maximumLive = maxOf(maximumLive, live)
            return Resource(this).also { resources += it }
        }
    }

    private class Resource(private val inventory: Inventory) : AutoCloseable {
        var closeAllowed = true
        var closeAttempts = 0
        var closes = 0
        override fun close() {
            closeAttempts++
            check(closeAllowed) { "Synthetic native close failure" }
            check(closes == 0) { "Resource closed twice" }
            closes++
            inventory.live--
        }
    }

    @Test fun oneHundredLoadTurnCancelSwitchUnloadCyclesLeaveNoHandles() = runBlocking {
        val pool = LocalNativeModelPool()
        val inventory = Inventory()
        var completedTurns = 0
        var cancelledCompletions = 0
        repeat(100) { cycle ->
            val textKey = "text-$cycle"
            pool.withModel(textKey, inventory::open) { completedTurns++ }
            val textTicket = checkNotNull(pool.releaseTicket())
            val entered = CompletableDeferred<Unit>()
            val nativeAcknowledged = CompletableDeferred<Unit>()
            val text = launch(start = CoroutineStart.UNDISPATCHED) {
                pool.withModel(textKey, inventory::open) {
                    entered.complete(Unit)
                    withContext(NonCancellable) { nativeAcknowledged.await() }
                    currentCoroutineContext().ensureActive()
                    cancelledCompletions++
                }
            }
            entered.await()
            text.cancel()
            val media = async(start = CoroutineStart.UNDISPATCHED) {
                pool.withModel("media-$cycle", inventory::open) { completedTurns++ }
            }
            assertFalse(media.isCompleted)
            assertEquals(1, inventory.live)
            nativeAcknowledged.complete(Unit)
            text.join()
            media.await()
            // Recovery captured for the previous model cannot unload its successor.
            assertFalse(pool.releaseTicketWhenIdle(textTicket))
            assertTrue(pool.isLoaded("media-$cycle"))
            assertTrue(pool.releaseTicketWhenIdle(checkNotNull(pool.releaseTicket())))
            assertFalse(pool.isLoaded())
            assertNull(pool.releaseTicket())
            assertEquals(0, inventory.live)
        }
        assertEquals(200, completedTurns)
        assertEquals(0, cancelledCompletions)
        assertEquals(200, inventory.resources.size)
        assertEquals(1, inventory.maximumLive)
        assertTrue(inventory.resources.all { it.closes == 1 && it.closeAttempts == 1 })
    }

    @Test fun queuedStaleTicketDoesNotCloseTheNewerEngine() = runBlocking {
        val pool = LocalNativeModelPool()
        val inventory = Inventory()
        val entered = CompletableDeferred<Unit>()
        val returnFromNative = CompletableDeferred<Unit>()
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            pool.withModel("same-model", inventory::open) {
                entered.complete(Unit)
                returnFromNative.await()
            }
        }
        entered.await()
        val staleTicket = checkNotNull(pool.releaseTicket())
        // Replace even with the same model key: key-based cleanup would wrongly
        // close this newer allocation. UNDISTPATCHED queues replacement before
        // stale cleanup while the old native call still holds ownership.
        val replacement = async(start = CoroutineStart.UNDISPATCHED) {
            pool.withModel("same-model", inventory::open, canReuse = { false }) { }
        }
        val staleRelease = async(start = CoroutineStart.UNDISPATCHED) {
            pool.releaseTicketWhenIdle(staleTicket)
        }
        assertFalse(replacement.isCompleted)
        assertFalse(staleRelease.isCompleted)
        returnFromNative.complete(Unit)
        first.join()
        replacement.await()
        assertFalse(staleRelease.await())
        assertTrue(pool.isLoaded("same-model"))
        assertEquals(1, inventory.live)
        assertEquals(1, inventory.resources.first().closes)
        assertEquals(0, inventory.resources.last().closes)
        assertTrue(pool.releaseWhenIdle())
        assertEquals(0, inventory.live)
    }

    @Test fun completedTurnTicketCannotCloseLaterUseOfTheSameNativeEngine() = runBlocking {
        val pool = LocalNativeModelPool()
        val inventory = Inventory()
        lateinit var original: Resource
        pool.withModel("same-model", create = { inventory.open().also { original = it } }) { }
        val completedTurnTicket = checkNotNull(pool.releaseTicket())
        pool.withModel("same-model", inventory::open) { reused -> assertSame(original, reused) }
        val latestTurnTicket = checkNotNull(pool.releaseTicket())
        assertNotSame(completedTurnTicket, latestTurnTicket)
        assertEquals(1, inventory.resources.size)
        assertFalse(pool.releaseTicketWhenIdle(completedTurnTicket))
        assertTrue(pool.isLoaded("same-model"))
        assertEquals(0, original.closes)
        assertTrue(pool.releaseTicketWhenIdle(latestTurnTicket))
        assertEquals(1, original.closes)
        assertEquals(0, inventory.live)
    }

    @Test fun delayedCleanupWaitsForActiveReuseAcknowledgementThenSkipsStaleTurn() = runBlocking {
        val pool = LocalNativeModelPool()
        val inventory = Inventory()
        lateinit var original: Resource
        pool.withModel("same-model", create = { inventory.open().also { original = it } }) { }
        val previousTurnTicket = checkNotNull(pool.releaseTicket())
        val entered = CompletableDeferred<Unit>()
        val nativeAcknowledged = CompletableDeferred<Unit>()
        val laterTurn = launch(start = CoroutineStart.UNDISPATCHED) {
            pool.withModel("same-model", inventory::open) { reused ->
                assertSame(original, reused)
                entered.complete(Unit)
                nativeAcknowledged.await()
            }
        }
        entered.await()
        val currentTurnTicket = checkNotNull(pool.releaseTicket())
        assertNotSame(previousTurnTicket, currentTurnTicket)
        val delayedCleanup = async(start = CoroutineStart.UNDISPATCHED) {
            pool.releaseTicketWhenIdle(previousTurnTicket)
        }
        assertFalse(delayedCleanup.isCompleted)
        assertEquals(1, inventory.resources.size)
        assertEquals(0, original.closes)
        nativeAcknowledged.complete(Unit)
        laterTurn.join()
        assertFalse(delayedCleanup.await())
        assertTrue(pool.isLoaded("same-model"))
        assertEquals(0, original.closes)
        assertTrue(pool.releaseTicketWhenIdle(currentTurnTicket))
        assertEquals(1, original.closes)
        assertEquals(0, inventory.live)
    }

    @Test fun ticketCapturedDuringCancelledSuspendingCreationWaitsForOwnership() = runBlocking {
        val pool = LocalNativeModelPool()
        val inventory = Inventory()
        val creating = CompletableDeferred<Unit>()
        val allocationAcknowledged = CompletableDeferred<Unit>()
        var generated = false
        val creator = launch(start = CoroutineStart.UNDISPATCHED) {
            pool.withModelSuspending("opening", create = {
                creating.complete(Unit)
                withContext(NonCancellable) { allocationAcknowledged.await() }
                inventory.open()
            }) { generated = true }
        }
        creating.await()
        assertFalse(pool.isLoaded())
        val openingTicket = checkNotNull(pool.releaseTicket())
        creator.cancel()
        val recovery = async(start = CoroutineStart.UNDISPATCHED) {
            pool.releaseTicketWhenIdle(openingTicket)
        }
        assertFalse(recovery.isCompleted)
        assertEquals(0, inventory.resources.size)
        allocationAcknowledged.complete(Unit)
        creator.join()
        assertTrue(recovery.await())
        assertFalse(generated)
        assertEquals(1, inventory.resources.size)
        assertEquals(1, inventory.resources.single().closes)
        assertEquals(0, inventory.live)
        assertNull(pool.releaseTicket())
    }

    @Test fun failedCloseRetainsExactOwnershipAndBlocksReplacement() = runBlocking {
        val pool = LocalNativeModelPool()
        val inventory = Inventory()
        lateinit var failed: Resource
        pool.withModel("old", create = { inventory.open().also { failed = it } }) { }
        failed.closeAllowed = false
        val ticket = checkNotNull(pool.releaseTicket())
        val releaseFailure = runCatching { pool.releaseResourceWhenIdle(failed) }.exceptionOrNull()
        assertEquals("Synthetic native close failure", releaseFailure?.message)
        assertSame(ticket, pool.releaseTicket())
        var replacementAllocations = 0
        val replacementFailure = runCatching {
            pool.withModel("new", create = { replacementAllocations++; inventory.open() }) { }
        }.exceptionOrNull()
        assertEquals("Synthetic native close failure", replacementFailure?.message)
        assertEquals(0, replacementAllocations)
        assertSame(ticket, pool.releaseTicket())
        assertTrue(pool.isLoaded("old"))
        assertEquals(1, inventory.live)
        failed.closeAllowed = true
        assertTrue(pool.releaseTicketWhenIdle(ticket))
        assertEquals(1, failed.closes)
        assertEquals(0, inventory.live)
        assertNull(pool.releaseTicket())
    }

    @Test fun resourceRecoveryAcknowledgesOldNativeWorkBeforeNextAllocation() = runBlocking {
        val pool = LocalNativeModelPool()
        val events = mutableListOf<String>()
        val entered = CompletableDeferred<Unit>()
        val nativeAcknowledged = CompletableDeferred<Unit>()
        val resource = AutoCloseable { events += "old.close" }
        val turn = launch(start = CoroutineStart.UNDISPATCHED) {
            pool.withModel("old", create = { resource }) {
                entered.complete(Unit)
                withContext(NonCancellable) { nativeAcknowledged.await() }
                events += "old.native-ack"
                currentCoroutineContext().ensureActive()
            }
        }
        entered.await()
        turn.cancel()
        val recovery = async(start = CoroutineStart.UNDISPATCHED) {
            pool.releaseResourceWhenIdle(resource)
        }
        val next = async(start = CoroutineStart.UNDISPATCHED) {
            pool.withModel("next", create = {
                assertEquals(listOf("old.native-ack", "old.close"), events)
                events += "next.open"
                AutoCloseable { events += "next.close" }
            }) { }
        }
        assertFalse(recovery.isCompleted)
        assertFalse(next.isCompleted)
        assertTrue(events.isEmpty())
        nativeAcknowledged.complete(Unit)
        turn.join()
        assertTrue(recovery.await())
        next.await()
        // Repeating an old resource recovery must not close the new engine.
        assertFalse(pool.releaseResourceWhenIdle(resource))
        assertTrue(pool.isLoaded("next"))
        assertTrue(pool.releaseWhenIdle())
        assertEquals(listOf("old.native-ack", "old.close", "next.open", "next.close"), events)
    }
}
