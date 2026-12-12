package com.example.meowmba.flow.watch

import com.example.meowmba.core.flow.watch.*
import com.example.meowmba.core.prepared.PreparedWork
import com.example.meowmba.core.prepared.PreparedWorkStore
import com.example.meowmba.core.prepared.Preparers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class AppNoticeTest {
    @Test fun muteIsScopedAcrossLivePollDraftsFollowUpsAndEngineRestart() = runTest {
        val rig = Wx.Rig()
        val first = Wx.mail("Northside Water", "Your water bill of $82.10 is due March 6.", Wx.at(3))
        val entry = rig.post(first).entry!!
        val notice = entry.appNotice()!!
        assertEquals("Stop money updates from Gmail", notice.action)
        assertEquals(listOf(entry.id), rig.engine.muteApp(notice, Wx.at(3, 11)))
        assertEquals(EntryStatus.DISMISSED, rig.store.entry(entry.id)!!.status)
        assertNull(rig.store.watch(entry.watchId!!)!!.nextCheckAt)
        val engine = WatchEngine(rig.store, Wx.zone, Wx.open)
        val later = Wx.mail("Other Bank", "Your payment of $38.50 was declined.", Wx.at(4))
        val record = rig.record(later)
        assertTrue(engine.blocksPreparation(record))
        for (trigger in listOf(WatchEngine.TRIGGER_EVENT, WatchEngine.TRIGGER_POLL)) {
            val decision = engine.onEvidence(record, Wx.at(4), trigger, true).decision
            assertEquals("muted-by-user", decision.reason)
        }
        assertFalse(rig.store.hasEvidence(record.recordKey))
        assertTrue(engine.onDue(Wx.at(6), WatchEngine.TRIGGER_POLL, true).isEmpty())
        val security = rig.record(Wx.mail("Other Bank", "Security alert: new sign-in to your account.", Wx.at(4, 1)))
        assertFalse(engine.blocksPreparation(security))
        assertNotNull(engine.onEvidence(security, Wx.at(4, 1), WatchEngine.TRIGGER_EVENT, true).entry)
        val other = rig.record(later.copy(packageName = "other.mail", appLabel = "Gmail"))
        assertFalse(engine.blocksPreparation(other))
        assertNotNull(engine.onEvidence(other, Wx.at(4, 2), WatchEngine.TRIGGER_EVENT, true).entry)
        assertTrue(engine.blocksPreparation(record.copy(appLabel = "Renamed mail app")))
        engine.muteApp(other.appNotice()!!, Wx.at(4, 3))
        engine.restoreApp(notice.key)
        assertFalse(engine.blocksPreparation(record))
        assertTrue(engine.blocksPreparation(other))
        assertEquals(1, engine.unmuteAll(Wx.at(4, 4)))
        assertFalse(engine.blocksPreparation(other))
    }

    @Test fun draftsKeepScopeAndMutedDraftCannotBeRewrittenAfterDismissal() = runTest {
        val rig = Wx.Rig()
        val p = Wx.app("MyBank", "Payment failed: please check your card.", Wx.at(3))
        val notice = rig.record(p).appNotice()!!
        val work = Preparers.prepare(p, p.at)!!.copy(notice = notice)
        var saved: String? = null
        val store = PreparedWorkStore({ saved }, { saved = it })
        assertTrue(store.add(work))
        assertTrue(store.add(work.copy(id = "legacy", notice = null)))
        val upgraded = work.copy(id = "upgrade", notice = null, draft = "keep this draft")
        assertTrue(store.add(upgraded))
        assertFalse(store.add(work.copy(id = upgraded.id)))
        assertEquals(upgraded.copy(notice = notice), store.items.value.single { it.id == upgraded.id })
        val reloaded = PreparedWorkStore({ saved }, { saved = it })
        assertEquals(notice, reloaded.items.value.single { it.id == work.id }.notice)
        reloaded.dismissNotice(notice.key)
        reloaded.replaceDraft(work.id, "late", "model")
        assertEquals(work.copy(status = PreparedWork.Status.DISMISSED), reloaded.items.value.single { it.id == work.id })
        assertEquals(PreparedWork.Status.NEW, reloaded.items.value.single { it.id == "legacy" }.status)
    }

    @Test fun senderAndTopicMutesAlsoGatePreparation() = runTest {
        val rig = Wx.Rig()
        val record = rig.record(Wx.app("MyBank", "Payment declined.", Wx.at(3)))
        rig.engine.muteSender(record.entityKey, record.entityName, Wx.at(3))
        assertTrue(rig.engine.blocksPreparation(record))
        rig.engine.unmuteAll(Wx.at(3, 1))
        rig.engine.muteTopic(record.claims.topic, Wx.at(3, 2))
        assertTrue(rig.engine.blocksPreparation(record))
    }

    @Test fun genericNotificationsDoNotMuteEveryCategoryFromThatApp() {
        val p = Wx.mail("Dana", "Can you call me?", Wx.at(3))
        assertEquals(NoticeKind.EMAIL, NoticeKind.classify(Topic.OTHER, p.copy(category = "email")))
        assertEquals(NoticeKind.MESSAGE, NoticeKind.classify(Topic.OTHER, p.copy(category = "msg")))
        assertEquals(NoticeKind.MONEY, NoticeKind.classify(Topic.MONEY, p.copy(category = "email")))
        assertEquals(NoticeKind.SECURITY, NoticeKind.classify(Topic.SECURITY, p.copy(category = "msg")))
    }
}
