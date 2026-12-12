package com.example.meowmba.flow.watch

import androidx.room.Room
import com.example.meowmba.core.database.MeowmbaDatabase
import com.example.meowmba.core.flow.FlowComments
import com.example.meowmba.core.flow.FlowKind
import com.example.meowmba.core.flow.Intention
import com.example.meowmba.core.flow.IntentionStatus
import com.example.meowmba.core.flow.db.FlowEntityMapper
import com.example.meowmba.core.flow.watch.EntryKind
import com.example.meowmba.core.flow.watch.FlowWatchCenter
import com.example.meowmba.core.flow.watch.KeepInMind
import com.example.meowmba.core.flow.watch.RoomKeepStores
import com.example.meowmba.core.flow.watch.WatchEngine
import com.example.meowmba.core.flow.watch.WatchStatus
import com.example.meowmba.core.flow.watch.db.FlowWatchDatabase
import com.example.meowmba.core.flow.watch.db.RoomWatchStore
import com.example.meowmba.core.flow.watch.groundedCopy
import com.example.meowmba.core.memory.LocalHashEmbedder
import com.example.meowmba.core.memory.MemoryRepository
import com.example.meowmba.core.memory.RecallEngine
import com.example.meowmba.core.northstar.NorthStar
import com.example.meowmba.ui.flow.FlowDetails
import kotlinx.coroutines.runBlocking
import org.junit.After
import com.example.meowmba.core.flow.watch.appNotice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Real Room, on real files: what survives the process going away. Each "restart" closes the
 * database object and opens a new one over the same file, as a new process would.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FlowWatchRoomTest {
    private val app = RuntimeEnvironment.getApplication()
    private val opened = ArrayList<androidx.room.RoomDatabase>()

    private fun watchDb(name: String = "watch_test") =
        Room.databaseBuilder(app, FlowWatchDatabase::class.java, name).allowMainThreadQueries().build().also(opened::add)
    private fun mainDb(name: String = "main_test") =
        Room.databaseBuilder(app, MeowmbaDatabase::class.java, name).allowMainThreadQueries().build().also(opened::add)

    @After fun close() {
        opened.forEach { runCatching { it.close() } }
        listOf("watch_test", "main_test").forEach { app.deleteDatabase(it) }
    }

    private fun engine(store: RoomWatchStore) = WatchEngine(store, Wx.zone, Wx.open)
    private suspend fun WatchEngine.post(p: com.example.meowmba.core.flow.sources.FlowNotificationHub.Posted, now: Long = p.at) =
        Wx.evidence.from(p, now).let { r -> onEvidence(r, now, WatchEngine.TRIGGER_EVENT, Wx.evidence.important(p, r)) }

    // 1 and 9: the entry is on disk before anything draws it, and it is the same entry after a restart.
    @Test fun scopedMuteAndNotificationKindSurviveDatabaseReopen() = runBlocking {
        val first = watchDb()
        val db = RoomWatchStore(first)
        val event = Wx.mail("Northside Water", "Your water bill of $82.10 is due March 6.", Wx.at(3))
        val saved = engine(db).post(event).entry!!
        val rule = db.entry(saved.id)!!.appNotice()!!
        assertEquals("Stop money updates from Gmail", rule.action)
        engine(db).muteApp(rule, Wx.at(3, 12))
        first.close()
        val restored = engine(RoomWatchStore(watchDb()))
        val next = event.copy(text = "Your payment of $82.10 was declined.", at = Wx.at(4))
        assertTrue(restored.blocksPreparation(Wx.evidence.from(next, next.at)))
        assertEquals("muted-by-user", restored.post(next).decision.reason)
        restored.restoreApp(rule.key)
        assertFalse(restored.blocksPreparation(Wx.evidence.from(next, next.at)))
        assertTrue(restored.post(next).decision.reason != "muted-by-user")
    }

    @Test fun entrySavedInTheBackgroundIsThereAfterTheProcessIsRecreated() = runBlocking {
        val first = watchDb()
        val notice = "Your water bill of $82.10 was issued March 1 at 8 am and is due March 6 at 5 pm."
        val saved = engine(RoomWatchStore(first)).post(Wx.app("Northside Water", notice, Wx.at(3))).entry!!
        first.close()

        val store = RoomWatchStore(watchDb())
        val reread = store.entry(saved.id)!!
        assertEquals(saved, reread)
        assertEquals("Northside Water: $82.10 due Fri Mar 6 at 5:00 PM", reread.title)
        // The opened details are built from this saved record alone.
        val page = FlowDetails.forEntry(FlowWatchCenter.Bundle(reread, store.watch(reread.watchId!!), emptyList()), Wx.at(4), Wx.zone)!!
        assertEquals(listOf("What changed", "Not verified", "Dates", "Next step", "Follow-up"),
            page.sections.map { it.heading })
        assertEquals(listOf("Deadline: Fri Mar 6 at 5:00 PM"), page.sections.single { it.heading == "Dates" }.lines)
        assertEquals(notice, page.sources.single().quote)
    }

    @Test fun aSavedNoticeWithAnUnsupportedLegacyDateReasonOpensWithItsSource() = runBlocking {
        val first = watchDb()
        val store = RoomWatchStore(first)
        val notice = "Your water bill of $82.10 is ready."
        val entry = engine(store).post(Wx.app("Northside Water", notice, Wx.at(3))).entry!!
        val oldReason = "It has a date attached."
        val legacy = entry.copy(summary = oldReason, detail = entry.detail.copy(whyItMatters = oldReason))
        store.putEntry(legacy)
        first.close()

        val reopened = RoomWatchStore(watchDb())
        val display = reopened.entry(entry.id)!!.groundedCopy()
        val page = FlowDetails.forEntry(FlowWatchCenter.Bundle(display, null, emptyList()), Wx.at(4), Wx.zone)!!
        assertEquals("From a notification posted by Northside Water.", page.summary)
        assertEquals(notice, page.sources.single().quote)
        assertFalse(page.sections.any { it.heading == "Dates" || it.heading == "Why it matters" })
        assertEquals(legacy, reopened.entry(entry.id))
    }

    // 2 and "resume pending work after a restart": the promised follow-up is data, not a timer in memory.
    @Test fun pendingFollowUpSurvivesARestartAndStillFires() = runBlocking {
        val first = watchDb()
        engine(RoomWatchStore(first)).post(Wx.app("Northside Water", "Your water bill of $82.10 is due March 6.", Wx.at(3)))
        first.close()

        val store = RoomWatchStore(watchDb())
        assertEquals(Wx.at(5, 17), store.watches().single().nextCheckAt)
        val followUp = engine(store).onDue(Wx.at(5, 17), "scheduled", checked = true).single()
        assertEquals(EntryKind.FOLLOW_UP, followUp.entry?.kind)
        assertEquals(2, store.entries().size)
        // Stop survives a restart too.
        engine(store).stop(store.watches().single().id, Wx.at(5, 18))
        opened.last().close()
        assertEquals(WatchStatus.STOPPED, RoomWatchStore(watchDb()).watches().single().status)
    }

    // 6 in real storage: the unique key refuses a second copy and a failed decision leaves nothing behind.
    @Test fun storageItselfRefusesDuplicatesAndHalfWrittenDecisions() = runBlocking {
        val store = RoomWatchStore(watchDb())
        val e = engine(store)
        val notice = Wx.app("Northside Water", "Your water bill of $82.10 is due March 6.", Wx.at(3))
        val entry = e.post(notice).entry!!
        assertFalse(store.insertEntryIfAbsent(entry.copy(id = "another-id")))
        assertEquals("duplicate-evidence", e.post(notice).decision.reason)
        assertEquals(1, store.entries().size)

        val failed = runCatching {
            store.transaction {
                store.putWatch(store.watches().single().copy(id = "w-half", matterKey = "half"))
                error("crash before the entry was written")
            }
        }
        assertTrue(failed.isFailure)
        assertNull(store.watch("w-half"))
    }

    // 11: one Flow entry and one retrievable memory, in one transaction, surviving a reopen.
    @Test fun keepInMindWritesBothRecordsAtomicallyAndBothSurviveReopening() = runBlocking {
        val main = mainDb()
        val watch = watchDb()
        val store = RoomWatchStore(watch)
        val keep = KeepInMind(RoomKeepStores { main }, store, engine(store))
        val result = keep.save("The spare key is under the blue planter", Wx.at(3), "op1")
        keep.save("The spare key is under the blue planter", Wx.at(3), "op1")
        assertTrue(result.savedBoth)
        main.close(); watch.close()

        val reopened = mainDb()
        val intention = reopened.flowDao().findIntention("keep-op1")!!.let(FlowEntityMapper::fromEntity)
        assertEquals("The spare key is under the blue planter", intention.text)
        assertEquals(1, reopened.flowDao().openIntentions().size)
        val memories = reopened.memoryDao().withTag("keep:op1", 10)
        assertEquals(1, memories.size)
        assertEquals("The spare key is under the blue planter", memories.single().content)
        assertEquals(result.memoryId, reopened.memoryDao().idForTag("keep:op1"))
        // Retrievable the way a later conversation retrieves it.
        val repo = MemoryRepository(reopened.messageDao(), reopened.memoryDao())
        val recalled = RecallEngine.rank(LocalHashEmbedder().getEmbedding("where is the spare key"), "where is the spare key", repo.getRecentMemories())
        assertEquals("The spare key is under the blue planter", recalled.first().memory.content)
        // A tag that only looks similar does not match.
        assertNull(reopened.memoryDao().idForTag("keep:op"))
    }

    @Test fun failureBetweenTheWritesRollsBackBothAndRecoveryCompletesThePair() = runBlocking {
        val main = mainDb()
        val store = RoomWatchStore(watchDb())
        var failOnce = true
        val real = RoomKeepStores { main }
        val flaky = object : KeepInMind.KeepStores by real {
            override suspend fun putMemory(text: String, opId: String, intentionId: String): Long {
                if (failOnce) { failOnce = false; error("simulated failure after the Flow row, before the memory row") }
                return real.putMemory(text, opId, intentionId)
            }
        }
        val keep = KeepInMind(flaky, store, engine(store))
        assertTrue(runCatching { keep.save("Let me know if the Riverside venue posts new dates", Wx.at(3), "op2") }.isFailure)
        // One transaction: the Flow row that was written first is gone again, so there is no orphan.
        assertNull(main.flowDao().findIntention("keep-op2"))
        assertNull(main.memoryDao().idForTag("keep:op2"))
        assertEquals(KeepInMind.OpState.PENDING, keep.operation("op2")?.state)

        // After a restart nothing but the journal remembers the request; recovery finishes it.
        assertEquals(1, KeepInMind(real, store, engine(store)).repair())
        assertNotNull(main.flowDao().findIntention("keep-op2"))
        assertEquals(1, main.memoryDao().withTag("keep:op2", 10).size)
        assertEquals(1, main.flowDao().openIntentions().size)
        assertEquals(WatchStatus.ACTIVE, store.watch("w-keep-op2")?.status)
        assertEquals(KeepInMind.OpState.DONE, keep.operation("op2")?.state)
    }

    // 12: a goal and an intention saved before this change are untouched by it, across restarts.
    @Test fun goalsAndItemsSavedBeforeThisChangeSurviveAndStillOpen() = runBlocking {
        val before = mainDb()
        // Rows exactly as an earlier build wrote them: no keep facts, a comment, a snooze.
        val legacy = Intention("cap-1a2b3c4d", "Fix the porch light", FlowKind.ERRAND, "said Sun 19:14: 'the porch light is out again'",
            createdAt = Wx.at(1), facts = mapOf("signals" to "need", FlowComments.TEXT to "Needs the tall ladder", FlowComments.AT to Wx.at(2).toString()),
            status = IntentionStatus.SNOOZED, snoozedUntil = Wx.at(20))
        before.flowDao().upsert(FlowEntityMapper.toEntity(legacy, Wx.at(1)))
        before.northStarDao().save(NorthStar("star-1", "Open the pottery studio", "A place of my own to teach", "This year", "[]", Wx.at(1), Wx.at(1)))
        before.close()

        // The new code runs against that data: a Keep in mind save, a watch, a background decision.
        val main = mainDb()
        val watch = watchDb()
        val store = RoomWatchStore(watch)
        val e = engine(store)
        KeepInMind(RoomKeepStores { main }, store, e).save("Keep an eye on the kiln delivery", Wx.at(3), "op3")
        e.post(Wx.app("Northside Water", "Your water bill of $82.10 is due March 6.", Wx.at(3)))
        main.northStarDao().save(NorthStar("star-2", "Run a spring show", "", "Spring", "[]", Wx.at(3), Wx.at(3)))
        main.close(); watch.close()

        val after = mainDb()
        val same = after.flowDao().findIntention("cap-1a2b3c4d")!!.let(FlowEntityMapper::fromEntity)
        assertEquals(legacy, same)
        assertEquals(listOf("star-1", "star-2"), after.northStarDao().stars().map { it.id })
        assertEquals("A place of my own to teach", after.northStarDao().star("star-1")!!.why)
        // The old item opens its details with what was stored for it.
        val page = FlowDetails.forIntention(same, null, null, Wx.at(4), Wx.zone)
        assertEquals("Fix the porch light", page.title)
        assertEquals(listOf("Why it's here", "Dates", "Your comment", "Status"), page.sections.map { it.heading })
        assertTrue(page.sections.first { it.heading == "Your comment" }.lines.single() == "Needs the tall ladder")
    }

    @Test fun pausedWatchResumesAcrossRestartWithoutLosingSavedContext() = runBlocking {
        val first = watchDb()
        val firstEngine = engine(RoomWatchStore(first))
        firstEngine.post(Wx.app("Northside Water", "Your water bill of $82.10 is due March 12.", Wx.at(3)))
        val id = RoomWatchStore(first).watches().single().id
        firstEngine.stop(id, Wx.at(3, 12))
        first.close()

        val reopened = RoomWatchStore(watchDb())
        assertEquals(WatchStatus.STOPPED, reopened.watch(id)?.status)
        val resumed = engine(reopened).resume(id, Wx.at(4))!!
        assertEquals(WatchStatus.ACTIVE, resumed.watch?.status)
        assertEquals(8210L, resumed.watch?.amountCents)
        assertEquals(Wx.at(11, 17), resumed.watch?.nextCheckAt)
        opened.last().close()

        val afterResume = RoomWatchStore(watchDb()).watch(id)!!
        assertEquals(WatchStatus.ACTIVE, afterResume.status)
        assertEquals(Wx.at(11, 17), afterResume.nextCheckAt)
    }
}
