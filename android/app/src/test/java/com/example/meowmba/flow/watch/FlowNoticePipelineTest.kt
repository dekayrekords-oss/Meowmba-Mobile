package com.example.meowmba.flow.watch

import android.os.Looper
import com.example.meowmba.core.flow.sources.FlowNotificationHub
import com.example.meowmba.core.flow.watch.FlowWatchCenter
import com.example.meowmba.core.flow.watch.appNotice
import com.example.meowmba.core.prepared.PreparedWorkCenter
import com.example.meowmba.core.prepared.Preparers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Exercise the actual listener handoff, including ordered IO, Room, the hub and local draft storage. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FlowNoticePipelineTest {
    @Test fun blockedNoticeNeverReachesHubOrDraftQueueWhileOtherAppDoes() {
        val app = RuntimeEnvironment.getApplication()
        val now = System.currentTimeMillis()
        val blocked = Wx.app("Bank", "Payment failed: please check your card.", now, pkg = "test.one")
        val allowed = blocked.copy(packageName = "test.two", notificationKey = "allowed")
        val p = FlowWatchCenter.parts(app)
        val rule = p.evidence.from(blocked, now).appNotice()!!
        val drafts = PreparedWorkCenter.store(app)
        val blockedId = Preparers.prepare(blocked, now)!!.id
        val allowedId = Preparers.prepare(allowed, now)!!.id
        runBlocking { p.engine.muteApp(rule, now) }
        try {
            FlowWatchCenter.onPosted(app, blocked)
            FlowWatchCenter.onPosted(app, allowed)
            // A removal must not overtake the preceding suspendable Room lookup.
            FlowWatchCenter.onRemoved(FlowNotificationHub.Removed(allowed.packageName, allowed.sender, allowed.notificationKey, now))
            val end = System.nanoTime() + 8_000_000_000L
            while (System.nanoTime() < end) {
                shadowOf(Looper.getMainLooper()).idle()
                if (drafts.items.value.any { it.id == allowedId } &&
                    FlowNotificationHub.activePosted().none { it.notificationKey == allowed.notificationKey }) break
                Thread.sleep(10)
            }
            assertFalse(drafts.items.value.any { it.id == blockedId })
            assertTrue(drafts.items.value.any { it.id == allowedId && it.notice?.packageName == "test.two" })
            assertTrue(FlowNotificationHub.activePosted().none { it.notificationKey in setOf(blocked.notificationKey, allowed.notificationKey) })
        } finally {
            runBlocking { p.engine.restoreApp(rule.key) }
            drafts.clear()
            FlowNotificationHub.reconcileActive(emptySet())
        }
    }
}
