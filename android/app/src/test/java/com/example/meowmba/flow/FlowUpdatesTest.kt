package com.example.meowmba.flow

import com.example.meowmba.core.flow.sources.DeliveryNotices
import com.example.meowmba.core.flow.sources.FlowNotificationHub.Posted
import com.example.meowmba.core.flow.sources.FlowUpdates
import com.example.meowmba.core.flow.sources.FlowUpdates.Reason
import com.example.meowmba.core.flow.sources.UsageSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FlowUpdatesTest {
    private val now = 1_000_000_000L
    private fun posted(key: String, text: String, category: String? = null, app: String = "Bank", sender: String = key,
        pkg: String = "com.$key", at: Long = now - 60_000, delivery: DeliveryNotices.Delivery? = null) =
        Posted(pkg, app, category, sender, key, at, text = text, delivery = delivery)

    @Test fun wordingDecidesTheReason() {
        assertEquals(Reason.SECURITY, FlowUpdates.reasonFor(null, "New sign-in to your account from Chrome on Windows"))
        assertEquals(Reason.MONEY, FlowUpdates.reasonFor(null, "Your payment is due on Friday"))
        assertEquals(Reason.MONEY, FlowUpdates.reasonFor(null, "Your subscription renews tomorrow for $15.99"))
        assertEquals(Reason.TRAVEL, FlowUpdates.reasonFor(null, "Your flight to Denver is now boarding"))
        assertEquals(Reason.HEALTH, FlowUpdates.reasonFor(null, "Your prescription is ready for pickup"))
        assertEquals(Reason.TIME, FlowUpdates.reasonFor(null, "Library book due tomorrow"))
        assertEquals(Reason.TIME, FlowUpdates.reasonFor("reminder", "Take out the bins"))
    }

    @Test fun otherPeoplesPostsAreNotTheUsersMoney() {
        val fb = "com.facebook.katana"
        // Facebook posts carry no category, so only the app and the wording can tell.
        assertNull(FlowUpdates.reasonFor(null, "Dana Reyes posted in Garage Sale Finds: Couch for sale, $50, pick up by Friday", fb))
        assertNull(FlowUpdates.reasonFor(null, "Bill Hart: my electric bill is past due and the payment failed, the refund never came", fb, "Bill Hart", "Facebook"))
        assertNull(FlowUpdates.reasonFor(null, "Marco shared a post: My subscription renews tomorrow and the flight got cancelled", fb))
        assertTrue(FlowUpdates.isSocialChatter(fb, "Priya added 3 new photos"))
        // The same wording in an app Meow has no list entry for.
        assertNull(FlowUpdates.reasonFor(null, "Sam commented on your post: just pay the invoice already", "com.some.forum"))
        assertTrue(FlowUpdates.isSocialChatter(null, "Lee mentioned you in a comment about the bill"))
        // A social app talking about the user's own account still counts, and so does a security alert.
        assertEquals(Reason.MONEY, FlowUpdates.reasonFor(null, "Facebook Your ad payment failed. Update your card to keep your ads running.", fb, "Facebook", "Facebook"))
        assertEquals(Reason.MONEY, FlowUpdates.reasonFor(null, "Your payout of $120.00 was charged back", fb))
        assertEquals(Reason.SECURITY, FlowUpdates.reasonFor(null, "New login to your account from Chrome on Windows", fb))
        // A bank that says a payment posted is not a social post.
        assertEquals(Reason.MONEY, FlowUpdates.reasonFor(null, "A payment posted to your account. Your statement is ready.", "com.bank"))
        assertTrue(!FlowUpdates.isSocialChatter("com.bank", "Your refund posted on March 3"))
    }

    @Test fun adsAndBackgroundNoiseAreNeverShown() {
        assertNull(FlowUpdates.reasonFor(null, "40% off everything, this weekend only. Pay your bill and save"))
        assertNull(FlowUpdates.reasonFor(null, "We're giving you $25! Claim your bonus credit before Friday"))
        assertNull(FlowUpdates.reasonFor(null, "Here is a $15 credit toward your next bill — redeem now"))
        assertNull(FlowUpdates.reasonFor(null, "Giving you $50 cashback when you pay your next bill"))
        assertTrue(FlowUpdates.isNoise(null, "We're giving you $25 to spend on your next order"))
        assertNull(FlowUpdates.reasonFor("promo", "Your payment is due"))
        assertNull(FlowUpdates.reasonFor("progress", "Downloading invoice.pdf"))
        assertNull(FlowUpdates.reasonFor(null, "New episode of your favourite show"))
        assertNull(FlowUpdates.reasonFor(null, "  "))
        // A security alert survives a noisy category.
        assertEquals(Reason.SECURITY, FlowUpdates.reasonFor("sys", "Security alert: suspicious activity on your account"))
        // Genuine incoming refund notices remain eligible.
        assertEquals(Reason.MONEY, FlowUpdates.reasonFor(null, "Your refund request is pending. Expect it in 3-5 business days."))
        assertEquals(Reason.MONEY, FlowUpdates.reasonFor(null, "Good news: your refund of $42.50 was issued today."))
    }

    @Test fun loosePhrasingIsNotAnAccountSecurityAlert() {
        assertNull(FlowUpdates.reasonFor(null, "Codex update: that timing looks suspicious"))
        assertNull(FlowUpdates.reasonFor(null, "New device announcements and buying tips"))
        assertEquals(Reason.SECURITY, FlowUpdates.reasonFor(null, "A new device is signed in to your account"))
        assertEquals(Reason.SECURITY, FlowUpdates.reasonFor(null, "Unusual activity on your account"))
    }

    @Test fun picksImportantOnesInOrderAndCountsTheRest() {
        val result = FlowUpdates.pick(listOf(
            posted("game", "Your energy is full!"),
            posted("bill", "Payment due tomorrow: $82.10", app = "Power Co"),
            posted("login", "New sign-in attempt blocked", app = "Mail"),
            posted("news", "Top stories this morning"),
            posted("own", "Payment due", pkg = "com.example.meowmba"),
            posted("otherMeow", "Copied Flow update. Payment due", pkg = "com.meow.meowmba"),
        ), now, ownPackage = "com.example.meowmba")
        assertEquals(listOf("login", "bill"), result.updates.map { it.notificationKey })
        assertEquals(2, result.others)
        assertTrue(result.updates.first().why.contains("Mail"))
    }

    @Test fun leavesPeoplePackagesOldAndDismissedOnesOut() {
        val delivery = DeliveryNotices.Delivery(DeliveryNotices.Stage.PROBLEM, "UPS", null, null)
        val result = FlowUpdates.pick(listOf(
            posted("text", "Your payment is due, call me", category = "msg"),
            posted("parcel", "Delivery attempt failed, payment due", delivery = delivery),
            posted("stale", "Payment due", at = now - FlowUpdates.MAX_AGE_MS - 1),
            posted("gone", "Payment due"),
            posted("kept", "Card declined at Corner Shop"),
        ), now, "self", dismissed = setOf("gone"))
        assertEquals(listOf("kept"), result.updates.map { it.notificationKey })
        assertEquals(4, result.others)
    }

    @Test fun oneRowPerAppAndSenderAndTheLimitHolds() {
        val repeats = (1..4).map { posted("r$it", "Payment failed, attempt $it", app = "Gym", sender = "Gym", at = now - it * 1000L) }
        assertEquals(listOf("r1"), FlowUpdates.pick(repeats, now, "self").updates.map { it.notificationKey })
        val many = (1..9).map { posted("m$it", "Payment due $it", app = "App$it") }
        assertEquals(5, FlowUpdates.pick(many, now, "self").updates.size)
        assertEquals(4, FlowUpdates.pick(many, now, "self").others)
    }

    @Test fun habitsNeedRepeatedOpens() {
        assertEquals(listOf("maps", "music"),
            UsageSource.rankOpened(mapOf("music" to 9, "maps" to 30, "once" to 1, "twice" to 2), limit = 5))
        assertEquals(listOf("maps"), UsageSource.rankOpened(mapOf("music" to 9, "maps" to 30), limit = 1))
    }
}
