package com.example.meowmba

import com.example.meowmba.core.audio.SpeechSessionOwnership
import com.example.meowmba.core.audio.VoiceSessionGate
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Synthetic callback/state ownership only. No platform recognizer, microphone,
 * Android permission or real speech is created by these tests. */
class SpeechSessionOwnershipTest {
    @Test fun olderQueuedRequestCannotReplaceANewerInlineMainRequest() {
        val owners = SpeechSessionOwnership()
        val a = owners.newOwner(SpeechSessionOwnership.Group())
        val b = owners.newOwner(SpeechSessionOwnership.Group())
        val olderQueued = owners.requestStart(a)
        val newerInline = owners.requestStart(b)
        val current = checkNotNull(owners.start(b, {}, {}, newerInline))
        assertNull(owners.start(a, { fail("Older queued start") }, {}, olderQueued))
        assertTrue(owners.isCurrent(current)); assertEquals(2, owners.retainedCallbackCount)
    }

    @Test fun cancelledUnclaimedRequestDoesNotDisableTheCurrentStartOrTimeout() {
        val owners = SpeechSessionOwnership()
        val a = owners.newOwner(SpeechSessionOwnership.Group())
        val b = owners.newOwner(SpeechSessionOwnership.Group())
        val older = owners.requestStart(a)
        val ticket = checkNotNull(owners.start(a, {}, {}, older))
        val newer = owners.requestStart(b)
        assertFalse(owners.isLatestRequest(older)); assertTrue(owners.isLatestRequest(newer))
        owners.detach(b)
        assertNull(owners.start(b, {}, {}, newer))
        // Main's open/timeout fence is claimed ownership/generation, not an
        // unclaimed request that may be retired before reaching the queue.
        assertTrue(owners.isCurrentGeneration(ticket.generation))
        assertEquals(2, owners.retainedCallbackCount)
        assertNotNull(owners.takeError())
    }

    @Test fun retiredOwnerRequestCannotInvalidateTheActiveOwnersPendingStart() {
        val owners = SpeechSessionOwnership()
        val a = owners.newOwner(SpeechSessionOwnership.Group())
        val b = owners.newOwner(SpeechSessionOwnership.Group())
        owners.detach(a)
        val request = owners.requestStart(b)
        assertEquals(0L, owners.requestStart(a))
        assertTrue(owners.isLatestRequest(request))
        assertNotNull(owners.start(b, {}, {}, request))
    }

    @Test fun oldFacadeCannotStopSwapOrDetachNewerConsumer() {
        val owners = SpeechSessionOwnership()
        val groupA = SpeechSessionOwnership.Group()
        val a = owners.newOwner(groupA)
        val b = owners.newOwner(SpeechSessionOwnership.Group())
        val delivered = mutableListOf<String>()
        owners.start(a, { delivered += "A:$it" }, {})
        owners.setListening(true); owners.setPartial("old synthetic partial")
        val next = checkNotNull(owners.start(b, { delivered += "B:$it" }, {}))
        assertFalse(a.isListening.value); assertEquals("", a.partialResults.value)
        assertEquals(0L, owners.stopped(a))
        assertFalse(owners.swap(a, { fail("Stale callback installed") }, {}))
        assertFalse(owners.detach(a))
        assertFalse(owners.detachGroup(groupA))
        assertTrue(owners.isCurrent(next))
        owners.takeResult()?.invoke("result")
        assertEquals(listOf("B:result"), delivered)
        assertEquals(0, owners.retainedCallbackCount)
    }

    @Test fun unusedFacadeDestroyCannotTouchActiveConsumer() {
        val owners = SpeechSessionOwnership()
        val unused = SpeechSessionOwnership.Group()
        val active = owners.newOwner(SpeechSessionOwnership.Group())
        val ticket = checkNotNull(owners.start(active, {}, {}))
        owners.setListening(true)
        assertFalse(owners.detachGroup(unused))
        assertTrue(owners.isCurrent(ticket)); assertTrue(active.isListening.value)
        assertEquals(2, owners.retainedCallbackCount)
    }

    @Test fun parentFacadeRetiresItsCurrentChildWithoutKeepingCallbackClosures() {
        val owners = SpeechSessionOwnership()
        val group = SpeechSessionOwnership.Group()
        val root = owners.newOwner(group)
        val child = owners.newOwner(group)
        val ticket = checkNotNull(owners.start(child, { fail("Retired result") }, { fail("Retired error") }))
        owners.setListening(true); owners.setPartial("synthetic")
        assertTrue(owners.detachGroup(group))
        assertTrue(root.isRetired); assertTrue(child.isRetired)
        assertFalse(owners.isCurrent(ticket)); assertFalse(child.isListening.value)
        assertEquals("", child.partialResults.value)
        assertNull(owners.takeResult()); assertNull(owners.takeError())
        assertEquals(0, owners.retainedCallbackCount)
        assertNull(owners.start(root, {}, {}))
        assertNull(owners.start(owners.newOwner(group), {}, {}))
    }

    @Test fun childDestroyDoesNotRetireTheParentGroup() {
        val owners = SpeechSessionOwnership()
        val group = SpeechSessionOwnership.Group()
        val child = owners.newOwner(group)
        owners.start(child, {}, {})
        assertTrue(owners.detach(child))
        assertNull(owners.start(child, {}, {}))
        val root = owners.newOwner(group)
        assertNotNull(owners.start(root, {}, {}))
        assertFalse(root.isRetired)
    }

    @Test fun sameOwnerSwapKeepsTheCurrentStartTicketAndOnlyReplacesCallbacks() {
        val owners = SpeechSessionOwnership()
        val a = owners.newOwner(SpeechSessionOwnership.Group())
        val delivered = mutableListOf<String>()
        val ticket = checkNotNull(owners.start(a, { delivered += "old" }, {}))
        owners.setListening(true)
        assertTrue(owners.swap(a, { delivered += it }, {}))
        assertTrue(owners.isCurrent(ticket)); assertTrue(a.isListening.value)
        owners.takeResult()?.invoke("new")
        assertEquals(listOf("new"), delivered)
    }

    @Test fun stopInvalidatesDelayedWorkButPreservesRequestedFinalResult() {
        val owners = SpeechSessionOwnership()
        val a = owners.newOwner(SpeechSessionOwnership.Group())
        var result: String? = null
        val ticket = checkNotNull(owners.start(a, { result = it }, {}))
        owners.setListening(true)
        val stopped = owners.stopped(a)
        assertFalse(owners.isCurrent(ticket)); assertTrue(owners.isCurrent(a, stopped))
        assertFalse(a.isListening.value)
        owners.takeResult()?.invoke("final after stop")
        assertEquals("final after stop", result)
        assertEquals(0, owners.retainedCallbackCount)
    }

    @Test fun terminalResultDropsCapturedCallbacksBeforeReentrantStart() {
        val owners = SpeechSessionOwnership()
        val a = owners.newOwner(SpeechSessionOwnership.Group())
        val b = owners.newOwner(SpeechSessionOwnership.Group())
        var delivered = ""
        var next: SpeechSessionOwnership.Ticket? = null
        owners.start(a, {
            assertEquals(0, owners.retainedCallbackCount)
            next = owners.start(b, { text -> delivered = text }, {})
        }, {})
        owners.takeResult()?.invoke("first")
        assertTrue(owners.isCurrent(checkNotNull(next)))
        assertEquals(2, owners.retainedCallbackCount)
        owners.takeResult()?.invoke("second")
        assertEquals("second", delivered)
    }

    @Test fun terminalErrorAlsoDropsClosuresBeforeCallingTheConsumer() {
        val owners = SpeechSessionOwnership()
        val a = owners.newOwner(SpeechSessionOwnership.Group())
        var calls = 0
        owners.start(a, { fail("Wrong callback") }, {
            assertEquals(0, owners.retainedCallbackCount)
            calls++
        })
        owners.takeError()?.invoke(7)
        assertEquals(1, calls); assertNull(owners.takeError())
    }

    @Test fun delayedStartAndTimeoutCannotActOnANewerOwner() {
        val owners = SpeechSessionOwnership()
        val a = owners.newOwner(SpeechSessionOwnership.Group())
        val b = owners.newOwner(SpeechSessionOwnership.Group())
        val gate = VoiceSessionGate(readyTimeoutMs = 50)
        val old = checkNotNull(owners.start(a, {}, {}))
        gate.onStart(0)
        val latest = checkNotNull(owners.start(b, {}, {}))
        gate.onYield(); gate.onStart(25)
        var staleEffects = 0
        if (owners.isCurrent(old)) {
            staleEffects++ // Same gate used by the platform; old timer must not query it.
            gate.readyTimedOut(100)
        }
        assertEquals(0, staleEffects); assertTrue(owners.isCurrent(latest))
        assertTrue(gate.acceptReady())
        assertTrue(gate.isListening)
    }

    @Test fun delayedWorkFromEarlierStartOfSameOwnerIsAlsoInvalid() {
        val owners = SpeechSessionOwnership()
        val a = owners.newOwner(SpeechSessionOwnership.Group())
        val old = checkNotNull(owners.start(a, {}, {}))
        val next = checkNotNull(owners.start(a, {}, {}))
        assertFalse(owners.isCurrent(old)); assertTrue(owners.isCurrent(next))
        owners.takeError()
        assertFalse(owners.isCurrent(next))
    }

    @Test fun wakeAndInteractiveViewsDoNotExposeEachOthersPartials() {
        val owners = SpeechSessionOwnership()
        val group = SpeechSessionOwnership.Group()
        val wake = owners.newOwner(group)
        val interactive = owners.newOwner(group)
        owners.start(wake, {}, {}); owners.setListening(true); owners.setPartial("wake")
        owners.start(interactive, {}, {}); owners.setListening(true); owners.setPartial("interactive")
        assertFalse(wake.isListening.value); assertEquals("", wake.partialResults.value)
        assertTrue(interactive.isListening.value); assertEquals("interactive", interactive.partialResults.value)
        assertFalse(owners.detach(wake))
        assertTrue(interactive.isListening.value)
    }

    @Test fun retiredOwnerCannotResurrectOrReplaceActiveCallbacks() {
        val owners = SpeechSessionOwnership()
        val old = owners.newOwner(SpeechSessionOwnership.Group())
        owners.start(old, {}, {}); owners.detach(old)
        val current = owners.newOwner(SpeechSessionOwnership.Group())
        val ticket = checkNotNull(owners.start(current, {}, {}))
        assertNull(owners.start(old, { fail("Resurrected") }, {}))
        assertFalse(owners.swap(old, {}, {})); assertTrue(owners.isCurrent(ticket))
    }

    @Test fun repeatedHandoffsRetainAtMostOneCallbackPair() {
        val owners = SpeechSessionOwnership()
        var calls = 0
        repeat(200) {
            val group = SpeechSessionOwnership.Group()
            val owner = owners.newOwner(group)
            val ticket = checkNotNull(owners.start(owner, { calls++ }, {}))
            assertTrue(owners.isCurrent(ticket)); assertEquals(2, owners.retainedCallbackCount)
            if (it % 2 == 0) owners.takeResult()?.invoke("fixture") else owners.detachGroup(group)
            assertEquals(0, owners.retainedCallbackCount); assertFalse(owners.hasCurrent)
        }
        assertEquals(100, calls)
    }

    @Test fun reentrantStateCollectorCanSupersedeAnOlderStart() = runBlocking {
        val owners = SpeechSessionOwnership()
        val a = owners.newOwner(SpeechSessionOwnership.Group())
        val b = owners.newOwner(SpeechSessionOwnership.Group())
        owners.start(a, {}, {}); owners.setListening(true)
        var armed = false
        var latest: SpeechSessionOwnership.Ticket? = null
        val collector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            a.isListening.collect { listening ->
                if (armed && !listening) { armed = false; latest = owners.start(b, {}, {}) }
            }
        }
        armed = true
        val superseded = checkNotNull(owners.start(a, {}, {}))
        assertNotNull(latest); assertFalse(owners.isCurrent(superseded))
        assertTrue(owners.isCurrent(checkNotNull(latest)))
        collector.cancelAndJoin()
    }

    @Test fun reentrantStateCollectorCanSupersedeAStopWithoutLosingNewOwner() = runBlocking {
        val owners = SpeechSessionOwnership()
        val a = owners.newOwner(SpeechSessionOwnership.Group())
        val b = owners.newOwner(SpeechSessionOwnership.Group())
        owners.start(a, {}, {}); owners.setListening(true)
        var armed = false
        var next: SpeechSessionOwnership.Ticket? = null
        val collector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            a.isListening.collect { listening ->
                if (armed && !listening) { armed = false; next = owners.start(b, {}, {}) }
            }
        }
        armed = true
        val stopped = owners.stopped(a)
        assertNotNull(next); assertFalse(owners.isCurrent(a, stopped))
        assertTrue(owners.isCurrent(checkNotNull(next)))
        collector.cancelAndJoin()
    }

    @Test fun teardownNotificationCannotEraseAReentrantNewFacade() = runBlocking {
        val owners = SpeechSessionOwnership()
        val group = SpeechSessionOwnership.Group()
        val a = owners.newOwner(group)
        val b = owners.newOwner(SpeechSessionOwnership.Group())
        owners.start(a, {}, {}); owners.setListening(true)
        var armed = false
        var next: SpeechSessionOwnership.Ticket? = null
        val collector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            a.isListening.collect { listening ->
                if (armed && !listening) { armed = false; next = owners.start(b, {}, {}) }
            }
        }
        armed = true
        assertTrue(owners.detachGroup(group))
        assertTrue(owners.hasCurrent) // The old teardown must skip global effects now.
        assertTrue(owners.isCurrent(checkNotNull(next)))
        assertEquals(2, owners.retainedCallbackCount)
        collector.cancelAndJoin()
    }

    @Test fun terminalNotificationCanRetireItsFacadeBeforeResultDelivery() = runBlocking {
        val owners = SpeechSessionOwnership()
        val group = SpeechSessionOwnership.Group()
        val owner = owners.newOwner(group)
        owners.start(owner, { fail("Result after final facade teardown") }, {})
        owners.setListening(true)
        var armed = false
        val collector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            owner.isListening.collect { listening ->
                if (armed && !listening) { armed = false; owners.detachGroup(group) }
            }
        }
        armed = true
        assertNull(owners.takeResult())
        assertTrue(owner.isRetired); assertEquals(0, owners.retainedCallbackCount)
        collector.cancelAndJoin()
    }

    @Test fun terminalNotificationCanRetireItsFacadeBeforeErrorDelivery() = runBlocking {
        val owners = SpeechSessionOwnership()
        val group = SpeechSessionOwnership.Group()
        val owner = owners.newOwner(group)
        owners.start(owner, {}, { fail("Error after final facade teardown") })
        owners.setListening(true)
        var armed = false
        val collector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            owner.isListening.collect { listening ->
                if (armed && !listening) { armed = false; owners.detachGroup(group) }
            }
        }
        armed = true
        assertNull(owners.takeError())
        assertTrue(owner.isRetired); assertEquals(0, owners.retainedCallbackCount)
        collector.cancelAndJoin()
    }
}
