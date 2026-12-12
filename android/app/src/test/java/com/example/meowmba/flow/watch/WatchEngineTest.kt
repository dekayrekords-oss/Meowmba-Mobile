package com.example.meowmba.flow.watch

import com.example.meowmba.core.flow.Certainty
import com.example.meowmba.core.flow.FlowSettings
import com.example.meowmba.core.flow.Urgency
import com.example.meowmba.core.flow.watch.DecisionCategory
import com.example.meowmba.core.flow.watch.EntryKind
import com.example.meowmba.core.flow.watch.EntryStatus
import com.example.meowmba.core.flow.watch.FlowNotifyGate
import com.example.meowmba.core.flow.watch.FlowWatchCenter
import com.example.meowmba.core.flow.watch.FollowUps
import com.example.meowmba.core.flow.watch.Interest
import com.example.meowmba.core.flow.watch.MatterState
import com.example.meowmba.core.flow.watch.Topic
import com.example.meowmba.core.flow.watch.WatchEngine
import com.example.meowmba.core.flow.watch.WatchOrigin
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
 * The proactive Flow decision process, end to end at the engine: evidence in, a durable entry
 * and an explicit decision out. Numbered tests match the verification list in docs/FLOW_WATCH.md.
 * No UI exists in any of these, which is the point of 1: nothing here needs Flow to be open.
 */
class WatchEngineTest {

    // 1. A source event discovers a meaningful change, saves an entry and decides delivery by the user's settings.
    @Test fun sourceEventSavesAnEntryAndNotifiesWithinTheUsersLimits() = runTest {
        val rig = Wx.Rig()
        val out = rig.post(Wx.app("Northside Water", "Your water bill of $82.10 is due March 6.", Wx.at(3), title = "Bill ready"))
        assertEquals(DecisionCategory.CREATE_UPDATE, out.decision.category)
        val saved = rig.entries().single()
        assertEquals("Northside Water: $82.10 due Fri Mar 6", saved.title)
        assertTrue(saved.summary, saved.summary.contains("in 3 days") && saved.summary.contains("haven't verified"))
        // Worth it (3 days out) meets the default "Worth it" level, so it is delivered and counted once.
        assertTrue(saved.notify)
        assertEquals(1, rig.ledger.load().countToday)
        // The entry is durable state, readable with no screen involved.
        assertEquals(saved.id, rig.store.entry(saved.id)?.id)
    }

    @Test fun aFacebookPostWithAPriceOrABillIsNotSavedAsMoney() = runTest {
        val rig = Wx.Rig()
        val fb = "com.facebook.katana"
        val posts = listOf(
            Wx.app("Facebook", "Couch for sale, $50. Payment due at pick up, by March 6.", Wx.at(3), title = "Dana Reyes posted in Garage Sale Finds", pkg = fb),
            Wx.app("Facebook", "My water bill was $300 and the payment failed twice!", Wx.at(3, 10), title = "Bill Hart", pkg = fb),
            Wx.app("Facebook", "Jo commented on your post: the invoice is past due, $82.10 by March 6", Wx.at(3, 11), title = "Facebook", pkg = fb),
        )
        for (p in posts) {
            val r = rig.record(p)
            assertEquals(Topic.OTHER, r.claims.topic)
            assertEquals("not-relevant", rig.post(p).decision.reason)
        }
        assertTrue(rig.entries().isEmpty())
        // The app's own billing notice is still the user's money.
        val own = Wx.app("Facebook", "Your ad payment failed. $40.00 is past due.", Wx.at(3, 12), pkg = fb)
        assertEquals(Topic.MONEY, rig.record(own).claims.topic)
        rig.post(own)
        assertEquals(1, rig.entries().size)
    }

    @Test fun flowAlreadyOnScreenSavesTheEntryWithoutASecondAlert() = runTest {
        val rig = Wx.Rig(flowOnScreen = true)
        rig.post(Wx.app("Northside Water", "Your water bill of $82.10 is due March 6.", Wx.at(3)))
        val saved = rig.entries().single()
        assertFalse(saved.notify)
        assertEquals(FlowNotifyGate.ON_SCREEN, saved.heldReason)
        assertEquals(0, rig.ledger.load().countToday)
    }

    // 2. An approaching deadline becomes important with no new message.
    @Test fun storedDeadlineProducesTimelyFollowUpsWithNoNewMessage() = runTest {
        val rig = Wx.Rig(gate = Wx.open)
        rig.post(Wx.app("Northside Water", "Your water bill of $82.10 is due March 6.", Wx.at(3)))
        assertEquals(Wx.at(5, 17), rig.watch().nextCheckAt)
        assertTrue(rig.due(Wx.at(5, 16, 59)).isEmpty())

        val dayBefore = rig.due(Wx.at(5, 17)).single()
        assertEquals(EntryKind.FOLLOW_UP, dayBefore.entry?.kind)
        assertEquals("Northside Water: $82.10 due tomorrow", dayBefore.entry?.title)
        assertEquals(Wx.at(6, 9), rig.watch().nextCheckAt)

        val dayOf = rig.due(Wx.at(6, 9)).single()
        assertEquals("Northside Water: $82.10 due today, no confirmation yet", dayOf.entry?.title)
        assertEquals(Urgency.URGENT, dayOf.entry?.urgency)
        assertTrue(dayOf.entry!!.summary.contains("found no confirmation"))

        val after = rig.due(Wx.at(7, 10)).single()
        assertEquals(DecisionCategory.REQUEST_CLARIFICATION, after.decision.category)
        assertEquals(EntryKind.QUESTION, after.entry?.kind)
        // It asked once. Nothing further is promised, and nothing further fires.
        assertNull(rig.watch().nextCheckAt)
        assertTrue(rig.due(Wx.at(9, 10)).isEmpty())
        assertEquals(4, rig.entries().size)
        // Four saved entries for one matter draw as one row, the latest; the rest are linked from its details.
        assertEquals(listOf(after.entry!!.id), FlowWatchCenter.visible(rig.entries(), rig.store.watches(), Wx.at(9, 10)).map { it.id })
    }

    // 3. A signal with part of the picture: report the verified part, name what is open, go look for the rest.
    @Test fun anotherPartysReportIsShownAsUnconfirmedAndTheOwnerIsChecked() = runTest {
        val rig = Wx.Rig(gate = Wx.open)
        rig.post(Wx.app("Harbor Insurance", "Your premium payment is due March 9: $303.16 by AutoPay.", Wx.at(3)))
        val bank = rig.post(Wx.app("Cedar Bank", "Your payment to Harbor Insurance for $303.16 was returned.", Wx.at(4)))

        val entry = bank.entry!!
        assertTrue(entry.title, entry.title.startsWith("Cedar Bank reports:"))
        assertEquals(Certainty.UNKNOWN, entry.certainty)
        assertTrue(entry.detail.verified.single().contains("Cedar Bank issued this"))
        assertTrue(entry.detail.unverified.first(), entry.detail.unverified.first().contains("Harbor Insurance has not confirmed this"))
        assertTrue(entry.detail.nextStep!!.contains("Check Harbor Insurance itself"))
        // The insurer's own status is untouched by a third party's word.
        val watch = rig.watch()
        assertEquals(MatterState.SCHEDULED, watch.state)
        assertEquals(1, rig.store.watches().size)
        assertEquals(FollowUps.CONFIRM_CHECK, watch.followUpStage)
        assertEquals(Wx.at(4) + 6 * FollowUps.HOUR, watch.nextCheckAt)

        // The look for the insurer's own word finds nothing new: stay quiet, go back to waiting on the date.
        val check = rig.due(Wx.at(4, 15)).single()
        assertEquals(DecisionCategory.NO_ACTION, check.decision.category)
        assertEquals(Wx.at(8, 17), rig.watch().nextCheckAt)

        // The owner's direct record settles it.
        val done = rig.post(Wx.app("Harbor Insurance", "Payment received. Thank you for your payment of $303.16.", Wx.at(5)))
        assertEquals(DecisionCategory.RESOLVE_WATCH, done.decision.category)
        assertEquals(WatchStatus.RESOLVED, rig.watch().status)
    }

    // 4a. Look-alike records stay separate when nothing proves they are the same thing.
    @Test fun matchingAmountAloneDoesNotMergeTwoMatters() = runTest {
        val rig = Wx.Rig(gate = Wx.open)
        rig.post(Wx.app("Harbor Insurance", "Your premium payment is due March 9: $303.16 by AutoPay.", Wx.at(3)))
        val bank = rig.post(Wx.app("Cedar Bank", "A $303.16 payment was returned for insufficient funds.", Wx.at(4)))

        assertEquals(2, rig.store.watches().size)
        assertEquals(DecisionCategory.REQUEST_CLARIFICATION, bank.decision.category)
        val entry = bank.entry!!
        assertEquals("Cedar Bank: $303.16 payment didn't go through", entry.title)
        assertEquals(Certainty.UNKNOWN, entry.certainty)
        assertEquals("Is this the same thing as Harbor Insurance?", entry.detail.question)
        assertTrue(entry.summary.contains("can't confirm they're the same"))
        val insurer = rig.store.watches().first { it.entityName == "Harbor Insurance" }
        assertEquals(MatterState.SCHEDULED, insurer.state)
        assertEquals(insurer.id, rig.store.watches().first { it.entityName == "Cedar Bank" }.possibleSameAs)
    }

    // 4b. Two sources about the same event produce one update.
    @Test fun twoSourcesReportingTheSameFactMakeOneUpdate() = runTest {
        val rig = Wx.Rig(gate = Wx.open)
        rig.post(Wx.app("Northside Water", "Your water bill of $82.10 is due March 6.", Wx.at(3)))
        val second = rig.post(Wx.mail("Northside Water Billing", "Your bill of $82.10 is due March 6. View your statement.", Wx.at(3, 9, 20)))

        assertEquals(DecisionCategory.REVISE_UPDATE, second.decision.category)
        val only = rig.entries().single()
        assertEquals(2, only.detail.sources.size)
        assertTrue(only.detail.verified.last().contains("reported the same"))
        assertEquals(1, rig.store.watches().size)
        assertEquals(2, rig.watch().sources.size)
    }

    // 5. A later authoritative record corrects an earlier date, says what changed and points at the earlier update.
    @Test fun laterRecordCorrectsTheDateAndLinksTheEarlierUpdate() = runTest {
        val rig = Wx.Rig(gate = Wx.open)
        val first = rig.post(Wx.app("Northside Water", "Your water bill of $82.10 is due March 12.", Wx.at(3))).entry!!
        val fix = rig.post(Wx.app("Northside Water", "Updated notice: your water bill of $82.10 is now due March 6.", Wx.at(4)))

        val correction = fix.entry!!
        assertEquals(EntryKind.CORRECTION, correction.kind)
        assertEquals("Northside Water: now due Fri Mar 6, earlier than Thu Mar 12", correction.title)
        assertEquals(first.id, correction.supersedesId)
        assertTrue(correction.summary.contains("replaces the Thu Mar 12 date"))
        assertTrue(correction.detail.priorState!!.contains("due Thu Mar 12"))
        assertTrue(correction.detail.whatChanged.contains("from Thu Mar 12 to Fri Mar 6"))
        assertTrue(correction.detail.dates.any { it.label == "Earlier date, replaced" })
        // Only the current word on the matter is drawn in the feed; the earlier one is reachable from it.
        val shown = FlowWatchCenter.visible(rig.entries(), rig.store.watches(), Wx.at(4))
        assertEquals(listOf(correction.id), shown.map { it.id })
        // Follow-ups move with the date.
        assertEquals(Wx.at(5, 17), rig.watch().nextCheckAt)

        // An older record that arrives late cannot put the old date back.
        val late = rig.post(Wx.app("Northside Water", "Reminder: water bill due March 12.", Wx.at(2)), now = Wx.at(4, 12))
        assertEquals("older-than-current-state", late.decision.reason)
        assertEquals(2, rig.entries().size)
    }

    @Test fun twoCredibleSourcesWithDifferentDatesAreShownAndTheSaferOneIsUsed() = runTest {
        val rig = Wx.Rig(gate = Wx.open)
        rig.engine.watchExplicit("Keep an eye on the spring showcase load-in", Wx.at(2), "op9", "keep-op9", ongoing = true)
        rig.post(Wx.app("Riverside Hall", "Spring showcase load-in must be finished by March 20.", Wx.at(3)))
        val calendar = com.example.meowmba.core.flow.watch.CalendarEvidence.from(77L, "Spring showcase load-in", Wx.at(19, 10), Wx.at(4))
        val out = rig.engine.onEvidence(calendar, Wx.at(4), WatchEngine.TRIGGER_POLL, important = false)

        val entry = out.entry!!
        assertEquals("sources-disagree", out.decision.reason)
        assertEquals(EntryKind.UPDATE, entry.kind)
        assertTrue(entry.title, entry.title.endsWith("two dates given, planning around Thu Mar 19 at 10:00 AM"))
        assertTrue(entry.summary, entry.summary.contains("Your calendar says Thu Mar 19 and Riverside Hall says Fri Mar 20"))
        assertTrue(entry.detail.unverified.any { it.startsWith("Which date is right.") })
        assertTrue(entry.detail.nextStep!!.startsWith("Confirm the real date"))
        assertEquals(listOf("Planning date (the earlier of two)", "Other date given"), entry.detail.dates.take(2).map { it.label })
        // The conservative date drives the follow-ups, and the later one is not forgotten.
        val watch = rig.store.watch("w-keep-op9")!!
        assertEquals(Wx.at(19, 10), watch.deadlineAt)
        assertEquals(Wx.at(20, 23, 59), watch.conflictingDeadlineAt)
        // Hearing the same disagreement again is not news.
        val again = com.example.meowmba.core.flow.watch.CalendarEvidence.from(77L, "Spring showcase load-in", Wx.at(19, 10), Wx.at(5))
        assertEquals(DecisionCategory.NO_ACTION, rig.engine.onEvidence(again, Wx.at(5), WatchEngine.TRIGGER_POLL, false).decision.category)
        assertEquals(2, rig.entries().size)
    }

    // 6. Repeats, retries and overlapping runs publish once; a real change still gets through.
    @Test fun repeatedEvidenceRetriesAndOverlapPublishOnce() = runTest {
        val rig = Wx.Rig(gate = Wx.open)
        val notice = Wx.app("Northside Water", "Your water bill of $82.10 is due March 6.", Wx.at(3))

        // A crash part-way through the first decision leaves nothing half-written...
        rig.store.failAfterWrites = 1
        assertTrue(runCatching { rig.post(notice) }.isFailure)
        assertTrue(rig.entries().isEmpty() && rig.store.watches().isEmpty())
        // ...so the retry does the whole thing once.
        rig.post(notice)
        // The same notice re-posted, seen again by a sweep, and reworded with nothing new.
        assertEquals("duplicate-evidence", rig.post(notice.copy(at = Wx.at(3, 10))).decision.reason)
        rig.post(notice, trigger = WatchEngine.TRIGGER_POLL)
        assertEquals("no-meaningful-change",
            rig.post(Wx.app("Northside Water", "Friendly reminder! Your $82.10 water bill is due on March 6.", Wx.at(3, 11))).decision.reason)
        assertEquals(1, rig.entries().size)

        // Two runs at once on a brand-new record.
        val late = Wx.app("Northside Water", "Your payment of $82.10 was declined.", Wx.at(4))
        listOf(async { rig.post(late) }, async { rig.post(late) }).awaitAll()
        val all = rig.entries()
        assertEquals(2, all.size)
        // The failure is a real change of state, so it does appear, once.
        assertEquals(1, all.count { it.title == "Northside Water: $82.10 payment didn't go through" })
        assertEquals(MatterState.FAILED, rig.watch().state)
    }

    // 7. Unresolved items are looked at again when useful, resolve on a verified outcome, and stop when told to.
    @Test fun pendingMatterIsRecheckedThenResolvedByAVerifiedOutcome() = runTest {
        val rig = Wx.Rig(gate = Wx.open)
        rig.post(Wx.app("Maple Clinic", "Your refund request is pending. Expect it in 3-5 business days.", Wx.at(3)))
        val watch = rig.watch()
        assertEquals(MatterState.PENDING, watch.state)
        assertEquals("Whether it has finished.", watch.openQuestion)
        // Five business days from Tuesday the 3rd is Tuesday the 10th, 5 pm; the look is six hours later.
        assertEquals(Wx.at(10, 23), watch.nextCheckAt)

        val recheck = rig.due(Wx.at(10, 23)).single()
        assertEquals("Maple Clinic: still pending, nothing new yet", recheck.entry?.title)
        assertEquals(Urgency.USEFUL, recheck.entry?.urgency)
        assertNull(rig.watch().nextCheckAt)

        val done = rig.post(Wx.app("Maple Clinic", "Good news: your refund was issued today.", Wx.at(11)))
        assertEquals(DecisionCategory.RESOLVE_WATCH, done.decision.category)
        assertEquals(EntryKind.RESOLUTION, done.entry?.kind)
        assertEquals(WatchStatus.RESOLVED, rig.watch().status)
        assertNull(rig.watch().openQuestion)
    }

    @Test fun oneStopRequestEndsMonitoringAndPendingFollowUps() = runTest {
        val rig = Wx.Rig(gate = Wx.open)
        rig.post(Wx.app("Northside Water", "Your water bill of $82.10 is due March 6.", Wx.at(3)))
        rig.engine.stop(rig.watch().id, Wx.at(3, 12))

        assertEquals(WatchStatus.STOPPED, rig.watch().status)
        assertNull(rig.watch().nextCheckAt)
        // Neither the clock nor a new notice brings it back.
        assertTrue(rig.due(Wx.at(5, 17)).isEmpty())
        val later = rig.post(Wx.app("Northside Water", "Final notice: $82.10 is now past due. Service may be interrupted.", Wx.at(7)))
        assertEquals(DecisionCategory.NO_ACTION, later.decision.category)
        assertEquals("stopped-by-user", later.decision.reason)
        assertEquals(1, rig.entries().size)
        assertTrue(FlowWatchCenter.visible(rig.entries(), rig.store.watches(), Wx.at(7)).isEmpty())
    }

    // The user can switch off a whole type of update, or one sender, from an entry's details.
    @Test fun stoppingATypeSilencesThatTypeFromEverySenderAndNothingElse() = runTest {
        val rig = Wx.Rig(gate = Wx.open)
        rig.post(Wx.app("Northside Water", "Your water bill of $82.10 is due March 6.", Wx.at(3)))
        rig.post(Wx.app("Pinemail", "Security alert: new sign-in from a Linux device.", Wx.at(3, 10)))
        rig.engine.watchExplicit("Let me know if the Riverside venue posts new dates", Wx.at(2), "op1", "keep-op1", ongoing = true)
        assertEquals(2, FlowWatchCenter.visible(rig.entries(), rig.store.watches(), Wx.at(3, 11)).size)

        rig.engine.muteTopic(com.example.meowmba.core.flow.watch.Topic.MONEY, Wx.at(3, 12))
        assertEquals(listOf("Money"), rig.engine.mutes().map { it.label })
        // What was already being watched of that type stops, follow-ups included, and leaves the feed.
        val water = rig.store.watches().first { it.entityName == "Northside Water" }
        assertEquals(WatchStatus.STOPPED, water.status)
        assertNull(water.nextCheckAt)
        assertTrue(rig.due(Wx.at(5, 17)).isEmpty())
        assertEquals(listOf("Pinemail"), FlowWatchCenter.visible(rig.entries(), rig.store.watches(), Wx.at(3, 13)).map { it.title.substringBefore(':') })

        // No money update gets through, from the same sender or a new one, and nothing about them is stored.
        val before = rig.entries().size
        assertEquals("muted-by-user", rig.post(Wx.app("Northside Water", "Final notice: $82.10 is now past due.", Wx.at(4))).decision.reason)
        assertEquals("muted-by-user", rig.post(Wx.app("Harbor Insurance", "Your premium payment is due March 9: $303.16 by AutoPay.", Wx.at(4))).decision.reason)
        assertEquals(before, rig.entries().size)
        assertTrue(rig.store.watches().none { it.entityName == "Harbor Insurance" })
        // Other types are untouched, and so is something the user asked for by name, even when it is about money.
        assertEquals(DecisionCategory.CREATE_UPDATE, rig.post(Wx.app("Pinemail", "Security alert: an app was granted access to your account.", Wx.at(4, 11))).decision.category)
        val asked = rig.post(Wx.app("Riverside Hall", "New dates posted for the Riverside venue. Tickets are $20.00, payment due March 9.", Wx.at(4, 12)))
        assertEquals("You asked me to keep this in mind.", asked.entry?.detail?.whyItMatters)

        // "Bring them back" restores the type and what it had stopped, with its follow-up.
        assertEquals(1, rig.engine.unmuteAll(Wx.at(4, 13)))
        assertTrue(rig.engine.mutes().isEmpty())
        val back = rig.store.watches().first { it.entityName == "Northside Water" }
        assertEquals(WatchStatus.ACTIVE, back.status)
        assertEquals(Wx.at(5, 17), back.nextCheckAt)
        assertEquals(DecisionCategory.CREATE_UPDATE, rig.post(Wx.app("Harbor Insurance", "Your premium payment is due March 9: $303.16 by AutoPay.", Wx.at(5))).decision.category)
    }

    @Test fun stoppingOneSenderLeavesTheRestOfThatTypeAlone() = runTest {
        val rig = Wx.Rig(gate = Wx.open)
        rig.post(Wx.app("Northside Water", "Your water bill of $82.10 is due March 6.", Wx.at(3)))
        rig.post(Wx.app("Harbor Insurance", "Your premium payment is due March 9: $303.16 by AutoPay.", Wx.at(3, 10)))
        val water = rig.store.watches().first { it.entityName == "Northside Water" }
        rig.engine.muteSender(water.entityKey, water.entityName, Wx.at(3, 12))

        assertEquals(listOf("Northside Water"), rig.engine.mutes().map { it.label })
        assertEquals("muted-by-user", rig.post(Wx.app("Northside Water", "Your payment of $82.10 was declined.", Wx.at(4))).decision.reason)
        // Another kind of notice from the same sender is stopped too: the choice was the sender.
        assertEquals("muted-by-user", rig.post(Wx.app("Northside Water", "Security alert: new sign-in to your account.", Wx.at(4, 1))).decision.reason)
        // Everyone else carries on.
        val other = rig.post(Wx.app("Harbor Insurance", "Your payment of $303.16 was declined.", Wx.at(4, 2)))
        assertEquals(DecisionCategory.CREATE_UPDATE, other.decision.category)
        assertEquals(listOf("Harbor Insurance"), FlowWatchCenter.visible(rig.entries(), rig.store.watches(), Wx.at(4, 3)).map { it.title.substringBefore(':') })
        // The record of the choice holds no source text.
        assertTrue(rig.store.decisions().any { it.reason == "muted-by-user" && it.evidenceKeys.isEmpty() })
    }

    @Test fun usersWordResolvesWithoutClaimingASourceVerifiedIt() = runTest {
        val rig = Wx.Rig(gate = Wx.open)
        rig.post(Wx.app("Northside Water", "Your water bill of $82.10 is due March 6.", Wx.at(3)))
        rig.engine.resolvedByUser(rig.watch().id, Wx.at(4))
        assertEquals(WatchStatus.RESOLVED, rig.watch().status)
        assertTrue(rig.watch().stateSummary.endsWith("you said it's handled"))
        // A due date is a notice, not a schedule, and the user's word does not turn it into a completion.
        assertEquals(MatterState.NOTICE, rig.watch().state)
        assertTrue(rig.due(Wx.at(6, 9)).isEmpty())
    }

    // 8. A source goes away: keep what was last verified, dated; say so once; pick up again when it returns.
    @Test fun lostSourceKeepsLastVerifiedStateAndRecovers() = runTest {
        val rig = Wx.Rig(gate = Wx.open)
        rig.post(Wx.app("Northside Water", "Your water bill of $82.10 is due March 6.", Wx.at(3)))

        val lost = rig.engine.sourceLost("notification", "notifications", "Turn notification access back on.", Wx.at(4), "scheduled")
        val notice = lost.entry!!
        assertEquals(EntryKind.SOURCE_STATUS, notice.kind)
        assertTrue(notice.detail.verified.single(), notice.detail.verified.single().contains("last verified Tue Mar 3 at 9:00 AM"))
        assertNotNull(rig.watch().staleSince)
        // Told once, not on every run while it stays lost.
        rig.store.kvPut("source.notification.lostAt", Wx.at(4).toString())
        rig.engine.sourceLost("notification", "notifications", "Turn notification access back on.", Wx.at(4), "scheduled")
        assertEquals("source-still-lost", rig.engine.sourceLost("notification", "notifications", "fix", Wx.at(4, 10), "scheduled").decision.reason)

        // A follow-up that comes due while blind says it could not check, and still keeps the date.
        val blind = rig.due(Wx.at(5, 17), checked = false).single().entry!!
        assertTrue(blind.summary.contains("couldn't check my sources"))
        assertEquals(Certainty.UNKNOWN, blind.certainty)
        assertEquals(MatterState.NOTICE, rig.watch().state)
        assertTrue(blind.detail.unverified.first().contains("could not be read"))

        rig.engine.sourceRecovered("notification", Wx.at(5, 18), "scheduled")
        assertNull(rig.watch().staleSince)
        assertEquals(EntryStatus.DISMISSED, rig.store.entry(notice.id)?.status)
        // And evidence flows again.
        val back = rig.post(Wx.app("Northside Water", "Payment received. Thank you for your payment of $82.10.", Wx.at(5, 19)))
        assertEquals(DecisionCategory.RESOLVE_WATCH, back.decision.category)
    }

    // ---- what earns a place in Flow ----------------------------------------------------------------

    @Test fun passingNoticeStaysQuietButAConnectionToAGoalSurfaces() = runTest {
        val rig = Wx.Rig(gate = Wx.open)
        val idle = rig.post(Wx.app("Clay Guild", "Pottery studio grants are open for applications this month.", Wx.at(3)))
        assertEquals("not-relevant", idle.decision.reason)
        // Dropped means dropped: no evidence text is kept, and nothing is logged about it.
        assertTrue(rig.entries().isEmpty() && rig.store.watches().isEmpty() && rig.store.decisions().isEmpty())

        rig.interests = listOf(Interest("Open the pottery studio", "Open the pottery studio by summer"))
        val linked = rig.post(Wx.app("Clay Guild", "Pottery studio grants are open for applications this week.", Wx.at(4)))
        val entry = linked.entry!!
        assertEquals(DecisionCategory.CREATE_UPDATE, linked.decision.category)
        assertTrue(entry.detail.whyItMatters!!.contains("Open the pottery studio"))
        assertEquals(Urgency.USEFUL, entry.urgency)
    }

    @Test fun adsAndMessagesFromPeopleNeverBecomeUpdates() = runTest {
        val rig = Wx.Rig(gate = Wx.open)
        assertEquals("not-relevant", rig.post(Wx.app("ShopMart", "40% off everything, sale ends March 6. Pay $20 less today!", Wx.at(3))).decision.reason)
        assertEquals("not-relevant", rig.post(Wx.app("Messages", "Your payment is due March 6, call me", Wx.at(3), title = "Sam", category = "msg")).decision.reason)
        assertTrue(rig.entries().isEmpty())
    }

    @Test fun explicitWatchCatchesWhatTheGeneralRulesWouldIgnore() = runTest {
        val rig = Wx.Rig(gate = Wx.open)
        val watch = rig.engine.watchExplicit("Let me know if the Riverside venue posts new dates", Wx.at(2), "op1", "keep-op1", ongoing = true)
        assertEquals(listOf("riverside", "venue", "posts", "dates"), watch.keywords)

        val out = rig.post(Wx.app("Riverside Hall", "New dates posted for the spring series.", Wx.at(3)))
        val entry = out.entry!!
        assertEquals("Riverside Hall: New dates posted for the spring series", entry.title)
        assertEquals("You asked me to keep this in mind.", entry.summary)
        assertEquals(Urgency.WORTH_IT, entry.urgency)
        assertEquals(watch.id, entry.watchId)
        // The same request never creates a second watch.
        rig.engine.watchExplicit("Let me know if the Riverside venue posts new dates", Wx.at(2), "op1", "keep-op1", ongoing = true)
        assertEquals(1, rig.store.watches().size)
    }

    @Test fun oneTimeNoteIsRememberedButNotMonitored() = runTest {
        val rig = Wx.Rig(gate = Wx.open)
        val note = rig.engine.watchExplicit("The spare key is under the blue planter", Wx.at(2), "op2", "keep-op2", ongoing = false)
        assertEquals(WatchStatus.RESOLVED, note.status)
        assertTrue(note.keywords.isEmpty())
        assertEquals("not-relevant", rig.post(Wx.app("Garden Shop", "Blue planter back in stock, spare key rings too.", Wx.at(3))).decision.reason)
    }

    // ---- urgency, certainty and notification are separate judgements -------------------------------

    @Test fun urgentButUnverifiedIsDeliveredWithItsUncertaintyStated() = runTest {
        val rig = Wx.Rig()
        val out = rig.post(Wx.app("Northside Water", "Notice: service will be disconnected unless $82.10 is paid by March 4.", Wx.at(3)))
        val entry = out.entry!!
        assertEquals(Urgency.URGENT, entry.urgency)
        assertTrue(entry.notify)
        assertTrue(entry.summary.contains("haven't verified"))
        assertTrue(entry.detail.unverified.contains("Whether a payment has already posted."))
    }

    @Test fun confirmedButLowPriorityGoesIntoFlowWithoutInterrupting() = runTest {
        val rig = Wx.Rig()
        // A receipt for something nobody was watching is not news.
        assertEquals("not-relevant", rig.post(Wx.app("Corner Cafe", "Thank you for your payment of $6.20.", Wx.at(3))).decision.reason)
        rig.post(Wx.app("City Library", "Your library fine of $4.50 is due March 20.", Wx.at(3)))
        val out = rig.post(Wx.app("City Library", "Thank you for your payment of $4.50. Your fine has been paid.", Wx.at(4)))
        val entry = out.entry!!
        assertEquals(EntryKind.RESOLUTION, entry.kind)
        assertEquals(Certainty.CONFIRMED, entry.certainty)
        assertEquals(Urgency.USEFUL, entry.urgency)
        assertFalse(entry.notify)
        assertTrue(entry.heldReason!!.startsWith("Held: this is \"Useful\""))
        assertEquals(2, rig.entries().size)
    }

    @Test fun updateNotificationsObeyTheExistingFlowLimits() = runTest {
        val rig = Wx.Rig(FlowSettings(maxPerDay = 2, minGapMinutes = 60))
        suspend fun urgent(name: String, at: Long) =
            rig.post(Wx.app(name, "Your payment of $20.00 is due March 4 to avoid a late fee.", at)).entry!!
        assertTrue(urgent("Alder Gym", Wx.at(3, 9)).notify)
        assertTrue(urgent("Birch Storage", Wx.at(3, 9, 30)).heldReason!!.contains("less than an hour"))
        assertTrue(urgent("Cypress Parking", Wx.at(3, 11)).notify)
        assertTrue(urgent("Dogwood Internet", Wx.at(3, 13)).heldReason!!.contains("2 of your 2"))
        // Held is not lost: all four are saved.
        assertEquals(4, rig.entries().size)

        rig.settings = FlowSettings(notifyOtherApps = false)
        assertTrue(urgent("Elm Pharmacy", Wx.at(4, 9)).heldReason!!.contains("switched off"))
    }

    @Test fun snoozedMatterStaysQuietUntilSomethingMoreUrgentHappens() = runTest {
        val rig = Wx.Rig(gate = Wx.open)
        rig.post(Wx.app("Northside Water", "Your water bill of $82.10 is due March 12.", Wx.at(3)))
        rig.engine.snooze(rig.watch().id, until = Wx.at(8), now = Wx.at(3, 10))
        assertTrue(FlowWatchCenter.visible(rig.entries(), rig.store.watches(), Wx.at(3, 11)).isEmpty())

        val same = rig.post(Wx.app("Northside Water", "Your water bill is now $91.40, due March 12.", Wx.at(4))).entry!!
        assertEquals("Held: you asked for this later.", same.heldReason)
        // An escalation breaks through the snooze.
        val worse = rig.post(Wx.app("Northside Water", "Your payment of $91.40 was declined. Pay by March 5 to avoid a shut-off.", Wx.at(4, 12))).entry!!
        assertEquals(Urgency.URGENT, worse.urgency)
        assertTrue(worse.notify)
        assertEquals(listOf(worse.id), FlowWatchCenter.visible(rig.entries(), rig.store.watches(), Wx.at(4, 13)).map { it.id })
        // After the snooze the matter is visible again, as one row: its newest entry.
        assertEquals(listOf(worse.id), FlowWatchCenter.visible(rig.entries(), rig.store.watches(), Wx.at(8, 10)).map { it.id })
    }

    @Test fun backlogFoundByASweepIsSavedWithoutRingingAgain() = runTest {
        val rig = Wx.Rig(gate = Wx.open)
        val p = Wx.app("Northside Water", "Your water bill of $82.10 is due March 6.", Wx.at(3))
        val r = rig.record(p, Wx.at(3, 15))
        val out = rig.engine.onEvidence(r, Wx.at(3, 15), WatchEngine.TRIGGER_POLL, important = true, announce = false)
        assertFalse(out.entry!!.notify)
        assertTrue(out.entry!!.heldReason!!.contains("already in your notifications"))
    }

    // ---- continuity ------------------------------------------------------------------------------------

    @Test fun separateEventsFromOneIssuerAreSeparateUpdates() = runTest {
        val rig = Wx.Rig(gate = Wx.open)
        rig.post(Wx.app("Pinemail", "Security alert: new sign-in from a Linux device.", Wx.at(3, 19, 41)))
        // A second report of the same moment joins it; the next day's alert is its own thing.
        val same = rig.post(Wx.app("Pinemail", "Security alert: new sign-in to your account was detected.", Wx.at(3, 19, 45)))
        assertEquals("no-meaningful-change", same.decision.reason)
        val next = rig.post(Wx.app("Pinemail", "Security alert: an app was granted access to your account.", Wx.at(4, 11, 38)))
        assertEquals(DecisionCategory.CREATE_UPDATE, next.decision.category)
        assertEquals(2, rig.entries().size)
        assertTrue(rig.entries().all { it.summary.startsWith("If this was you, no action is needed.") })
        assertTrue(rig.entries().all { it.detail.unverified.contains("Who did it. The notice doesn't say.") })
    }

    @Test fun differentPlansWithOneIssuerAreKeptApart() = runTest {
        val rig = Wx.Rig(gate = Wx.open)
        rig.post(Wx.app("Paylater", "Your Lumina payment of $29.93 was missed.", Wx.at(3)))
        rig.post(Wx.app("Paylater", "Your Bookhouse payment of $67.82 is scheduled for AutoPay; payment due March 9.", Wx.at(3, 9, 5)))
        val watches = rig.store.watches()
        assertEquals(2, watches.size)
        assertEquals(setOf(MatterState.FAILED, MatterState.SCHEDULED), watches.map { it.state }.toSet())
        assertEquals(2, rig.entries().size)
    }

    @Test fun oneAppCarryingNoticesFromDifferentSendersKeepsThemApart() = runTest {
        val rig = Wx.Rig(gate = Wx.open)
        // A carrier app this build has never heard of: the titles are names, so they are who is speaking.
        rig.post(Wx.app("Postbox", "Your water bill of $82.10 is due March 6.", Wx.at(3), title = "Northside Water"))
        rig.post(Wx.app("Postbox", "Your premium payment is due March 9: $303.16 by AutoPay.", Wx.at(3, 9, 5), title = "Harbor Insurance"))
        val watches = rig.store.watches()
        assertEquals(setOf("Northside Water", "Harbor Insurance"), watches.map { it.entityName }.toSet())
        assertEquals(listOf("Harbor Insurance: $303.16 due Mon Mar 9", "Northside Water: $82.10 due Fri Mar 6"), rig.entries().map { it.title })
        assertEquals("Northside Water, in Postbox", rig.entries().last().detail.sources.single().label)
        // A subject-line title is not a sender: the app stays the issuer.
        val subject = rig.record(Wx.app("Northside Water", "Your bill is ready.", Wx.at(4), title = "Payment Due"))
        assertEquals("Northside Water", subject.entityName)
        assertTrue(subject.text.startsWith("Payment Due. "))
    }

    @Test fun resolvedMatterReopensOnlyForARealNewState() = runTest {
        val rig = Wx.Rig(gate = Wx.open)
        rig.post(Wx.app("Northside Water", "Your water bill of $82.10 is due March 6.", Wx.at(3)))
        rig.post(Wx.app("Northside Water", "Payment received. Thank you for your payment of $82.10.", Wx.at(4)))
        assertEquals(WatchStatus.RESOLVED, rig.watch().status)
        val next = rig.post(Wx.app("Northside Water", "Your water bill of $77.25 is due April 6.", Wx.at(28)))
        assertEquals(WatchStatus.ACTIVE, rig.watch().status)
        assertEquals(EntryKind.UPDATE, next.entry?.kind)
        assertTrue(next.entry!!.detail.priorState!!.contains("completed"))
    }

    @Test fun everyPassEndsInAnExplicitDecisionThatCarriesNoSourceText() = runTest {
        val rig = Wx.Rig(gate = Wx.open)
        rig.post(Wx.app("Northside Water", "Your water bill of $82.10 is due March 6.", Wx.at(3)))
        rig.post(Wx.app("Northside Water", "Your water bill of $82.10 is due March 6.", Wx.at(3)))
        rig.post(Wx.app("Northside Water", "Payment received. Thank you for your payment of $82.10.", Wx.at(4)))
        val log = rig.store.decisions()
        assertEquals(listOf(DecisionCategory.CREATE_UPDATE, DecisionCategory.NO_ACTION, DecisionCategory.RESOLVE_WATCH), log.map { it.category })
        assertEquals(listOf("new-matter", "duplicate-evidence", "verified-outcome"), log.map { it.reason })
        // The debug record is safe to read aloud: ids, categories and times only.
        val dumped = log.joinToString { it.toString() }
        listOf("Northside", "Water", "82.10", "bill", "payment").forEach { assertFalse(it, dumped.contains(it, ignoreCase = true)) }
        assertTrue(log.first().evidenceKeys.single().startsWith("n-"))
        assertTrue(log.first().keepWatching && !log.last().keepWatching)
    }

    @Test fun inferredAndExplicitOriginsAreRecorded() = runTest {
        val rig = Wx.Rig(gate = Wx.open)
        rig.post(Wx.app("Northside Water", "Your water bill of $82.10 is due March 6.", Wx.at(3)))
        assertEquals(WatchOrigin.INFERRED, rig.watch().origin)
        assertEquals("It is about money you may need to pay.", rig.watch().reason)
    }

    @Test fun giveawayAndCashbackEmailsNeverBecomeBillingPrompts() = runTest {
        val rig = Wx.Rig(gate = Wx.open)
        assertEquals("not-relevant", rig.post(Wx.mail("Acme Rewards", "We're giving you $25! Claim by March 6 before it expires.", Wx.at(3))).decision.reason)
        assertEquals("not-relevant", rig.post(Wx.mail("CardPerks", "Here's $50 cashback credit toward your bill — expires Friday.", Wx.at(3, 10))).decision.reason)
        assertEquals("not-relevant", rig.post(Wx.mail("MetroBank", "Giving you $100 bonus cash when you deposit $500 by March 9.", Wx.at(3, 11))).decision.reason)
        assertTrue(rig.entries().isEmpty() && rig.store.watches().isEmpty())
    }

    @Test fun genuineIncomingPayoutNeverPromptsToPayABill() = runTest {
        val rig = Wx.Rig(gate = Wx.open)
        val out = rig.post(Wx.app("PayrollCo", "Your direct deposit payout of $450.00 is scheduled for March 9.", Wx.at(3)))
        assertEquals(DecisionCategory.CREATE_UPDATE, out.decision.category)
        val entry = out.entry!!
        assertFalse(entry.title, entry.title.contains("due", ignoreCase = true))
        assertFalse(entry.summary, entry.summary.contains("already paid", ignoreCase = true))
        assertFalse(entry.detail.nextStep.orEmpty(), entry.detail.nextStep.orEmpty().contains("pay or ask", ignoreCase = true))
        assertEquals(com.example.meowmba.core.flow.watch.MoneyDirection.INCOMING, rig.watch().moneyDirection)
    }

    @Test fun hackathonPrizeMoneyIsIncomingNotABill() = runTest {
        val rig = Wx.Rig(gate = Wx.open)
        val out = rig.post(Wx.mail("Devpost", "Congratulations! Your team won the $5,000 prize. The prize payment of $5,000 " +
            "will be sent after you submit your tax form by March 9.", Wx.at(3)))
        assertEquals(DecisionCategory.CREATE_UPDATE, out.decision.category)
        val w = rig.watch()
        assertEquals(com.example.meowmba.core.flow.watch.MoneyDirection.INCOMING, w.moneyDirection)
        assertEquals("It is about money coming to you.", w.reason)
        val entry = out.entry!!
        assertFalse(entry.title, entry.title.contains("due", ignoreCase = true))
        assertFalse(entry.summary, entry.summary.contains("already paid", ignoreCase = true))
        assertFalse(entry.detail.nextStep.orEmpty(), entry.detail.nextStep.orEmpty().contains("pay or ask", ignoreCase = true))
        assertTrue(entry.detail.unverified.none { it.contains("payment has already posted") })
    }

    @Test fun aPrizeInvoiceIsMoneyComingInNotABill() = runTest {
        val rig = Wx.Rig(gate = Wx.open)
        rig.post(Wx.app("HackBoard", "Thanks for submitting your invoice for the $1,500.00 hackathon prize. Payment is scheduled for March 12.", Wx.at(3)))
        assertEquals(com.example.meowmba.core.flow.watch.MoneyDirection.INCOMING, rig.watch().moneyDirection)
        assertTrue(rig.entries().none { it.title.contains("due", ignoreCase = true) })
    }

    @Test fun pausingAndResumingWatchKeepsSavedContextIntact() = runTest {
        val rig = Wx.Rig(gate = Wx.open)
        rig.post(Wx.app("Northside Water", "Your water bill of $82.10 is due March 12.", Wx.at(3)))
        val id = rig.watch().id
        rig.engine.stop(id, Wx.at(3, 12))
        assertEquals(WatchStatus.STOPPED, rig.watch().status)
        assertNull(rig.watch().nextCheckAt)

        val resumed = rig.engine.resume(id, Wx.at(4))!!
        assertEquals(DecisionCategory.SCHEDULE_FOLLOW_UP, resumed.decision.category)
        assertEquals("resumed-by-user", resumed.decision.reason)
        val w = rig.watch()
        assertEquals(WatchStatus.ACTIVE, w.status)
        assertEquals(8210L, w.amountCents)
        assertEquals(Wx.at(12, 23, 59), w.deadlineAt)
        assertEquals(Wx.at(11, 17), w.nextCheckAt)
        // Follow-ups still fire on schedule after resuming.
        val follow = rig.due(Wx.at(11, 17)).single()
        assertEquals("Northside Water: $82.10 due tomorrow", follow.entry?.title)
    }
}
