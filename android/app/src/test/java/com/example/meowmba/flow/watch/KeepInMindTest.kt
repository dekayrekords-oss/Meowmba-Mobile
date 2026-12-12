package com.example.meowmba.flow.watch

import com.example.meowmba.core.flow.Intention
import com.example.meowmba.core.flow.watch.KeepInMind
import com.example.meowmba.core.flow.watch.WatchStatus
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "Keep in mind" saves one intent to Flow and to memory under one operation id. These use two
 * independent in-memory stores with no shared transaction, the harder case: a failure can land
 * between the writes. (FlowWatchRoomTest covers the real database, where one transaction holds both.)
 */
class KeepInMindTest {
    /** Two separate stores; [failBeforeMemory] simulates the process dying between the two writes. */
    private class TwoStores : KeepInMind.KeepStores {
        val intentions = LinkedHashMap<String, Intention>()
        val memories = ArrayList<Triple<Long, String, List<String>>>()
        var failBeforeMemory = false
        var intentionWrites = 0
        override suspend fun <T> atomically(block: suspend () -> T): T = block()
        override suspend fun findIntention(id: String) = intentions[id]
        override suspend fun putIntention(intention: Intention) { intentionWrites++; intentions[intention.id] = intention }
        override suspend fun memoryForOp(opId: String) = memories.firstOrNull { KeepInMind.memoryTag(opId) in it.third }?.first
        override suspend fun putMemory(text: String, opId: String, intentionId: String): Long {
            if (failBeforeMemory) { failBeforeMemory = false; throw IllegalStateException("process died between writes") }
            val id = memories.size + 1L
            memories += Triple(id, text, listOf("explicit", "keep", KeepInMind.memoryTag(opId), KeepInMind.flowTag(intentionId)))
            return id
        }
    }

    private fun rig() = Wx.Rig(gate = Wx.open).let { Triple(it, TwoStores(), it.store) }

    @Test fun oneSaveMakesOneFlowEntryAndOneMemoryThatShareAnId() = runTest {
        val (rig, stores, journal) = rig()
        val keep = KeepInMind(stores, journal, rig.engine)
        val result = keep.save("The spare key is under the blue planter", Wx.at(3), "op1")

        assertTrue(result.savedBoth)
        val intention = stores.intentions.values.single()
        assertEquals("keep-op1", intention.id)
        assertEquals("op1", intention.facts[KeepInMind.FACT_OP])
        // The wording is kept exactly as typed, in both places.
        assertEquals("The spare key is under the blue planter", intention.facts[KeepInMind.FACT_TEXT])
        val memory = stores.memories.single()
        assertEquals("The spare key is under the blue planter", memory.second)
        assertTrue("keep:op1" in memory.third && "flow:keep-op1" in memory.third)
        assertEquals(KeepInMind.OpState.DONE, keep.operation("op1")?.state)
    }

    @Test fun doubleTapAndRetryNeverDuplicateEitherRecord() = runTest {
        val (rig, stores, journal) = rig()
        val keep = KeepInMind(stores, journal, rig.engine)
        listOf(async { keep.save("Watch for the Riverside venue posting new dates", Wx.at(3), "op2") },
            async { keep.save("Watch for the Riverside venue posting new dates", Wx.at(3), "op2") }).awaitAll()
        keep.save("Watch for the Riverside venue posting new dates", Wx.at(3, 10), "op2")

        assertEquals(1, stores.intentions.size)
        assertEquals(1, stores.memories.size)
        assertEquals(1, rig.store.watches().size)
    }

    @Test fun failureBetweenTheTwoWritesIsCompletedByRetryWithoutDuplicates() = runTest {
        val (rig, stores, journal) = rig()
        val keep = KeepInMind(stores, journal, rig.engine)
        stores.failBeforeMemory = true
        assertTrue(runCatching { keep.save("Watch for the Riverside venue posting new dates", Wx.at(3), "op3") }.isFailure)
        // Half done: Flow has it, memory does not, and the operation is still marked pending.
        assertEquals(1, stores.intentions.size)
        assertTrue(stores.memories.isEmpty())
        assertEquals(KeepInMind.OpState.PENDING, keep.operation("op3")?.state)

        // The user taps again (same composer, same id).
        val retry = keep.save("Watch for the Riverside venue posting new dates", Wx.at(3, 9, 1), "op3")
        assertTrue(retry.savedBoth)
        assertEquals(1, stores.intentions.size)
        assertEquals(1, stores.intentionWrites)
        assertEquals(1, stores.memories.size)
        assertEquals(KeepInMind.OpState.DONE, keep.operation("op3")?.state)
    }

    @Test fun recoveryAfterRestartFinishesAnInterruptedSaveOnItsOwn() = runTest {
        val (rig, stores, journal) = rig()
        stores.failBeforeMemory = true
        runCatching { KeepInMind(stores, journal, rig.engine).save("Remind me to renew the parking permit", Wx.at(3), "op4") }
        // A new process: a fresh object over the same stores, no user action.
        val afterRestart = KeepInMind(stores, journal, rig.engine)
        assertEquals(1, afterRestart.repair())
        assertEquals(1, stores.intentions.size)
        assertEquals(1, stores.memories.size)
        assertEquals(0, afterRestart.repair())
    }

    @Test fun onGoingRequestIsMonitoredAndAOneTimeNoteIsNot() = runTest {
        val (rig, stores, journal) = rig()
        val keep = KeepInMind(stores, journal, rig.engine)
        val watching = keep.save("Let me know if the Riverside venue posts new dates", Wx.at(3), "op5")
        val note = keep.save("The spare key is under the blue planter", Wx.at(3), "op6")

        assertTrue(watching.ongoing); assertNotNull(watching.watchId)
        assertFalse(note.ongoing); assertNull(note.watchId)
        val watches = rig.store.watches().associateBy { it.opId }
        assertEquals(WatchStatus.ACTIVE, watches["op5"]?.status)
        assertEquals(listOf("riverside", "venue", "posts", "dates"), watches["op5"]?.keywords)
        assertEquals(WatchStatus.RESOLVED, watches["op6"]?.status)
        assertEquals(KeepInMind.MODE_WATCH, stores.intentions["keep-op5"]?.facts?.get(KeepInMind.FACT_MODE))
        assertEquals(KeepInMind.MODE_NOTE, stores.intentions["keep-op6"]?.facts?.get(KeepInMind.FACT_MODE))
        // Both kinds go to Flow and to memory.
        assertEquals(2, stores.intentions.size); assertEquals(2, stores.memories.size)

        // The watch then drives a real update from a later source event.
        val update = rig.post(Wx.app("Riverside Hall", "New dates posted for the spring series.", Wx.at(4)))
        assertEquals(watching.watchId, update.entry?.watchId)
    }

    @Test fun pausedMemoryKeepsFlowOnlyAndSaysSoUntilTheUserAsks() = runTest {
        val (rig, stores, journal) = rig()
        val keep = KeepInMind(stores, journal, rig.engine)
        val result = keep.save("The spare key is under the blue planter", Wx.at(3), "op7", memoryAllowed = false)
        assertFalse(result.savedBoth)
        assertEquals(1, stores.intentions.size)
        assertTrue(stores.memories.isEmpty())
        assertEquals(KeepInMind.OpState.FLOW_ONLY, keep.operation("op7")?.state)
        // Nothing writes the memory behind the user's back.
        assertEquals(0, keep.repair())
        assertTrue(stores.memories.isEmpty())
        // They ask for it: same id, one memory.
        assertTrue(keep.addMemory("op7")!!.savedBoth)
        assertEquals(1, stores.memories.size)
    }

    @Test fun typedPhrasingStillBecomesATypedFlowItem() = runTest {
        val (rig, stores, journal) = rig()
        KeepInMind(stores, journal, rig.engine).save("Remind me to call Dana about the lease", Wx.at(3), "op8")
        val intention = stores.intentions.values.single()
        assertEquals("Call Dana about the lease", intention.text)
        assertEquals("Remind me to call Dana about the lease", intention.facts[KeepInMind.FACT_TEXT])
        assertEquals("Remind me to call Dana about the lease", stores.memories.single().second)
    }

    @Test fun wordingDecidesOngoingOrOneTime() {
        listOf("Keep an eye on my garden project", "Let me know when the permit is approved", "Watch for a reply from the landlord",
            "Tell me if the price drops", "Any updates on the grant application", "Track the passport renewal",
            "Waiting on the permit decision", "Remind me when the refund arrives", "Keep tabs on the kiln shipment").forEach {
            assertTrue(it, KeepInMind.isOngoing(it))
        }
        listOf("The spare key is under the blue planter", "Dana's birthday is in June", "Remind me to check my packing list",
            "I prefer window seats").forEach { assertFalse(it, KeepInMind.isOngoing(it)) }
    }
}
