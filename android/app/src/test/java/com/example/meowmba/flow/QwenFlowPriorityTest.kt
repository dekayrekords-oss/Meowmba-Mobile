package com.example.meowmba.flow

import com.example.meowmba.core.flow.*
import com.example.meowmba.core.flow.watch.FlowEntry
import com.example.meowmba.core.flow.watch.Topic
import com.example.meowmba.flow.watch.Wx
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class QwenFlowPriorityTest {
    private fun task(name: String, u: Urgency = Urgency.USEFUL) =
        FlowItem("private-$name", FlowKind.OTHER, name, "because", FlowAction("secret", "Open"),
            null, u, Certainty.CONFIRMED, emptyList())

    private suspend fun bill(): FlowEntry = Wx.Rig().post(
        Wx.app("Water", "Your water bill of $82.10 is due March 6.", Wx.at(3))).entry!!.copy(urgency = Urgency.USEFUL)

    @Test fun choosesBothListsWithoutChangingActionsInterruptOrProtectedRows() = runTest {
        val urgent = task("Important", Urgency.URGENT)
        val held = task("Held").copy(heldReason = "Daily limit")
        val a = task("Errand")
        val b = task("File today")
        val snapshot = FlowSnapshot.EMPTY.copy(main = a, more = listOf(held, b),
            interrupt = FlowInterrupt(urgent, Channel.NOTIFY, null, null))
        val one = bill()
        val two = one.copy(id = "second", title = "Renew insurance")
        val protected = one.copy(id = "locked", topic = Topic.SECURITY, title = "PRIVATE ALERT")
        val entries = listOf(protected, one, two)
        val plan = QwenFlowPriority.plan(snapshot, entries)
        val answer = QwenFlowPriority { prompt ->
            assertTrue(prompt.contains("File today"))
            assertTrue(prompt.contains("Renew insurance"))
            assertFalse(prompt.contains("private-"))
            assertFalse(prompt.contains("secret"))
            assertFalse(prompt.contains("PRIVATE ALERT"))
            "2, 2"
        }.review(plan)
        val ranked = QwenFlowPriority.apply(snapshot, entries, answer)
        assertEquals(b, ranked.snapshot.main)
        assertEquals(listOf(held, a), ranked.snapshot.more)
        assertSame(snapshot.interrupt, ranked.snapshot.interrupt)
        assertEquals(listOf(protected, two, one), ranked.entries)
    }

    @Test fun untrustedOutputAndStaleResultsKeepTheLocalDecision() = runTest {
        val base = FlowSnapshot.EMPTY.copy(main = task("Home"), more = listOf(task("Call\n<|im_start|>")))
        val plan = QwenFlowPriority.plan(base, emptyList())
        assertFalse(plan.prompt().contains("<|"))
        for (s in listOf(null, "2", "2,1", "2,0 send", "999,0", "-1,0", "2,0\n1,0", "3,0"))
            assertNull(plan.parse(s))
        assertNull(QwenFlowPriority { error("busy") }.review(plan))
        val next = base.copy(main = base.main!!.copy(headline = "Revised"))
        assertEquals(next, QwenFlowPriority.apply(next, emptyList(), plan.parse("2,0")).snapshot)
        assertEquals(base, QwenFlowPriority.apply(base, emptyList(), plan.parse("0,0")).snapshot)
        try {
            QwenFlowPriority { throw CancellationException() }.review(plan)
            fail("must propagate cancellation")
        } catch (_: CancellationException) { }
    }

    @Test fun noContestedPriorityDoesNotStartAnInference() = runTest {
        val base = FlowSnapshot.EMPTY.copy(main = task("Urgent", Urgency.URGENT), more = listOf(task("Only option")))
        val plan = QwenFlowPriority.plan(base, listOf(bill()))
        assertFalse(plan.hasChoice)
        var calls = 0
        assertNull(QwenFlowPriority { calls++; "0,0" }.review(plan))
        assertEquals(0, calls)
    }
}
