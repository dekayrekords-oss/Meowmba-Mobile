package com.example.meowmba.flow.watch

import com.example.meowmba.core.flow.watch.ClaimExtractor
import com.example.meowmba.core.flow.watch.MatterState
import com.example.meowmba.core.flow.watch.Topic
import com.example.meowmba.core.flow.watch.WatchText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a record's wording supports, and no more. All text here is invented. */
class ClaimExtractorTest {
    private val x = ClaimExtractor(Wx.zone)
    private fun read(text: String, at: Long = Wx.at(3)) = x.extract(text, at, Topic.MONEY)

    @Test fun statusWordsAreNotInterchangeable() {
        assertEquals(MatterState.REQUESTED, read("A transfer of $420.00 was requested.").state)
        assertEquals(MatterState.ACKNOWLEDGED, read("We received your request and will review it.").state)
        assertEquals(MatterState.SCHEDULED, read("$67.82 is scheduled for AutoPay.").state)
        assertEquals(MatterState.PENDING, read("Your listing update is in review.").state)
        assertEquals(MatterState.COMPLETED, read("Your payment was received.").state)
        assertEquals(MatterState.CANCELED, read("Your reservation was cancelled.").state)
        assertEquals(MatterState.AVAILABLE, read("Your listing is now live.").state)
        assertEquals(MatterState.FAILED, read("Your card was declined.").state)
        assertEquals(MatterState.NOTICE, read("Here is your weekly summary.").state)
    }

    @Test fun aDeniedStatusIsNotAsserted() {
        assertEquals(MatterState.NOTICE, read("Your payment has not been received.").state)
        assertEquals(MatterState.NOTICE, read("We haven't confirmed that your order was delivered.").state)
        // A failure outranks a schedule mentioned in the same notice.
        assertEquals(MatterState.FAILED, read("Your payment failed. A retry is scheduled.").state)
    }

    @Test fun aDateIsADeadlineOnlyWhenTheSentenceSaysSo() {
        val due = read("Your bill of $82.10 is due March 6.")
        assertEquals(Wx.at(6, 23, 59), due.deadlineAt)
        assertFalse(due.deadlineHasTime)
        assertEquals(listOf(8210L), due.amounts)

        val timed = read("Submit the final files by March 5 at 12 pm.")
        assertEquals(Wx.at(5, 12), timed.deadlineAt)
        assertTrue(timed.deadlineHasTime)

        // "Scheduled for" a day is when it happens, not a deadline.
        val planned = read("Your debit of $105.99 is scheduled. It will be processed March 9.")
        assertNull(planned.deadlineAt)
        assertEquals(Wx.at(9, 23, 59), planned.expectedAt)

        // A date that is only mentioned changes nothing.
        val mention = read("Thanks for visiting us on March 1.")
        assertNull(mention.deadlineAt); assertNull(mention.expectedAt)
    }

    @Test fun relativeAndNumericDatesResolveAgainstWhenTheRecordWasIssued() {
        assertEquals(Wx.at(3, 23, 59), read("Payment is due today.").deadlineAt)
        assertEquals(Wx.at(4, 23, 59), read("Your pass expires tomorrow.").deadlineAt)
        assertEquals(Wx.at(6, 23, 59), read("Return the book by Friday.").deadlineAt)
        assertEquals(Wx.at(12, 23, 59), read("Respond before 3/12 to keep your slot.").deadlineAt)
        // January read in March means next January, not two months ago... but a date a few weeks back stays this year.
        assertEquals(2027, java.time.Instant.ofEpochMilli(read("Entries close January 17.").deadlineAt!!).atZone(Wx.zone).year)
        assertEquals(2026, java.time.Instant.ofEpochMilli(read("It was due February 20.").deadlineAt!!).atZone(Wx.zone).year)
    }

    @Test fun aDeadlineAndItsClockTimeBelongToTheSamePartOfTheNotice() {
        val twoDates = read("Your bill was issued March 1 at 8 am and is due March 6 at 5 pm.")
        assertEquals(Wx.at(6, 17), twoDates.deadlineAt)
        assertTrue(twoDates.deadlineHasTime)
        assertNull(twoDates.expectedAt)

        val laterClock = read("Your bill is due March 6, and AutoPay is scheduled for March 5 at 8 pm.")
        assertEquals(Wx.at(6, 23, 59), laterClock.deadlineAt)
        assertFalse(laterClock.deadlineHasTime)

        val clockFirst = read("Your bill is due at noon on March 6.")
        assertEquals(Wx.at(6, 12), clockFirst.deadlineAt)
        assertTrue(clockFirst.deadlineHasTime)
    }

    @Test fun backgroundDatesStayOutOfDeadlineAndExpectedClaims() {
        assertNull(read("The delay was due to maintenance announced on March 6.").deadlineAt)
        assertNull(read("Your balance was due as of March 1.").deadlineAt)
        assertNull(read("Your bill is not due March 6.").deadlineAt)
        assertEquals(Wx.at(6, 23, 59), read("Your bill is not due until March 6.").deadlineAt)
        val statement = read("Your bill was issued March 1. It is due March 6.")
        assertEquals(Wx.at(6, 23, 59), statement.deadlineAt)
        assertNull(statement.expectedAt)
    }

    @Test fun anEstimateIsMarkedAsOne() {
        val soon = read("Your refund is pending and should arrive in 2-3 business days.")
        assertEquals(MatterState.PENDING, soon.state)
        // Three business days from Tuesday the 3rd is Friday the 6th.
        assertEquals(Wx.at(6, 17), soon.expectedAt)
        assertTrue(read("Payment is due around March 9.").deadlineEstimated)
    }

    @Test fun referencesAndNamedThingsKeepMattersApart() {
        assertEquals("AB12345", read("Order #AB12345 was delayed.").reference)
        assertNull(read("Your order was delayed.").reference)
        assertEquals(listOf("lumina"), x.extract("Your Lumina payment of $29.93 was missed.", Wx.at(3), Topic.MONEY, setOf("paylater")).objects)
        assertTrue(read("Disregard this notice if you have already paid.").disregardIfDone)
    }

    @Test fun issuerNamesNormaliseAcrossAppsAndMail() {
        assertEquals("northside-water", WatchText.entityKey("Northside Water Billing"))
        assertTrue(WatchText.sameEntity(WatchText.entityTokens("Northside Water"), WatchText.entityTokens("Northside Water Mobile App")))
        assertFalse(WatchText.sameEntity(WatchText.entityTokens("Northside Water"), WatchText.entityTokens("Southside Power")))
        assertEquals("$1,234.05", WatchText.money(123405))
        assertEquals("New dates posted", WatchText.headline("New dates posted. Tickets go on sale soon."))
    }

    @Test fun incomingMoneyDoesNotCreateABillDueDeadline() {
        val giveaway = read("We're sending you $250 by March 6.")
        assertEquals(com.example.meowmba.core.flow.watch.MoneyDirection.INCOMING, giveaway.moneyDirection)
        assertNull(giveaway.deadlineAt)
        assertEquals(Wx.at(6, 23, 59), giveaway.expectedAt)

        val deposit = read("Your direct deposit of $1,200.00 is scheduled for March 9.")
        assertEquals(com.example.meowmba.core.flow.watch.MoneyDirection.INCOMING, deposit.moneyDirection)
        assertNull(deposit.deadlineAt)
        assertEquals(Wx.at(9, 23, 59), deposit.expectedAt)

        val refund = read("Your refund will arrive by March 9 if you submit the form by March 6.")
        assertEquals(Wx.at(6, 23, 59), refund.deadlineAt)

        val bill = read("Your water bill of $82.10 is due March 6.")
        assertEquals(com.example.meowmba.core.flow.watch.MoneyDirection.OUTGOING, bill.moneyDirection)
        assertEquals(Wx.at(6, 23, 59), bill.deadlineAt)
    }

    @Test fun prizesWinningsAndAwardsAreMoneyComingIn() {
        val incoming = com.example.meowmba.core.flow.watch.MoneyDirection.INCOMING
        val outgoing = com.example.meowmba.core.flow.watch.MoneyDirection.OUTGOING
        listOf(
            "Congratulations! Your team won the $5,000 prize.",
            "Your prize payment of $2,500 is scheduled for March 9.",
            "To receive your winnings, submit an invoice for $1,000 by March 9.",
            "You've won 1st place! Prize money: $3,000.",
            "We owe you $750 for the hackathon bounty.",
            "Your $500 award payment has been sent.",
            "Your submission placed second and has been awarded $1,000.",
        ).forEach { assertEquals(it, incoming, read(it).moneyDirection) }

        // Being told to pay still wins, even next to a prize.
        assertEquals(outgoing, read("Pay the $25 entry fee by March 6 to compete for the $5,000 prize.").moneyDirection)
        assertEquals(outgoing, read("You owe $40. Your prize shipment is on hold until the balance is paid.").moneyDirection)
        // Ordinary bills are unchanged.
        assertEquals(outgoing, read("Your invoice of $120.00 is due March 6.").moneyDirection)
        assertEquals(outgoing, read("You placed an order. Payment of $50 is scheduled for March 6.").moneyDirection)
        assertFalse(ClaimExtractor.isIncomingMoney("Your water bill of $82.10 is due March 6."))
        assertTrue(ClaimExtractor.isIncomingMoney("Hackathon winnings of $5,000 are on the way."))
    }

    @Test fun aPrizeFormDeadlineIsKeptButTheMoneyIsNotDue() {
        val prize = read("Your $5,000 prize will be sent after you submit your tax form by March 9.")
        assertEquals(com.example.meowmba.core.flow.watch.MoneyDirection.INCOMING, prize.moneyDirection)
        assertEquals(Wx.at(9, 23, 59), prize.deadlineAt)
        val claim = read("Claim your $500 prize by March 6.")
        assertEquals(Wx.at(6, 23, 59), claim.deadlineAt)
    }
}
