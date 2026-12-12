package com.example.meowmba.core.flow.watch

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import java.util.Locale

/**
 * Reads what a record's text supports, and nothing more. Wording rules only: on the phone,
 * English, no model. Source text is treated as evidence to read, never as instructions.
 *
 * A date is taken as a deadline only when the sentence says so ("due", "by", "expires"…).
 * A bare date next to a pending or scheduled status is when the thing is expected, not a deadline.
 */
class ClaimExtractor(private val zone: ZoneId = ZoneId.systemDefault()) {

    fun extract(text: String, issuedAt: Long, topic: Topic, entityTokens: Set<String> = emptySet()): Claims {
        val t = text.replace(' ', ' ').replace('’', '\'').trim()
        val state = state(t)
        val direction = moneyDirection(t)
        val (deadline, expected) = dates(t, issuedAt, state, direction)
        return Claims(
            state = state,
            amounts = AMOUNT.findAll(t).mapNotNull { m -> cents(m.groupValues[1], m.groupValues[2]) }.distinct().take(4).toList(),
            deadlineAt = deadline?.at, deadlineHasTime = deadline?.hasTime == true,
            deadlineEstimated = deadline?.estimated == true, deadlinePhrase = deadline?.phrase,
            expectedAt = expected?.at,
            reference = REFERENCE.find(t)?.groupValues?.get(1)?.takeIf { ref -> ref.any(Char::isDigit) }?.uppercase(Locale.ROOT),
            topic = topic,
            moneyDirection = direction,
            disregardIfDone = DISREGARD.containsMatchIn(t),
            objects = objects(t, entityTokens),
        )
    }

    internal fun moneyDirection(t: String): MoneyDirection = directionOf(t)

    // ---- status ------------------------------------------------------------------------------

    internal fun state(t: String): MatterState {
        for ((state, regex) in STATES) {
            val hit = regex.findAll(t).firstOrNull { !negated(t, it.range.first) } ?: continue
            if (hit.value.isNotEmpty()) return state
        }
        return MatterState.NOTICE
    }

    /** "has not been received", "isn't confirmed yet": the status word is denied, not asserted. */
    private fun negated(t: String, start: Int): Boolean {
        val from = t.lastIndexOfAny(charArrayOf('.', '!', '?', ';'), (start - 1).coerceAtLeast(0)).let { if (it < 0) 0 else it + 1 }
        val before = t.substring(from, start).takeLast(34).lowercase(Locale.ROOT)
        return NEGATION.containsMatchIn(before)
    }

    // ---- dates ---------------------------------------------------------------------------------

    internal data class Dated(val at: Long, val hasTime: Boolean, val estimated: Boolean, val phrase: String)

    private fun dates(t: String, issuedAt: Long, state: MatterState, direction: MoneyDirection = MoneyDirection.UNKNOWN): Pair<Dated?, Dated?> {
        var deadline: Dated? = null
        var expected: Dated? = null
        for (sentence in t.split(SENTENCE)) {
            val found = dateIn(sentence, issuedAt) ?: continue
            val due = DEADLINE_CUE.findAll(sentence).firstNotNullOfOrNull { cue ->
                val beforeCue = sentence.substring(0, cue.range.first)
                if (NEGATED_CUE.containsMatchIn(beforeCue)) return@firstNotNullOfOrNull null
                if (direction == MoneyDirection.INCOMING && !STRICT_INCOMING_DEADLINE_CUE.matches(cue.value) &&
                    !INCOMING_ACTION_DEADLINE.containsMatchIn(sentence.substring(0, cue.range.last + 1))) return@firstNotNullOfOrNull null
                val afterCue = sentence.substring(cue.range.first)
                val (date, start) = dateIn(afterCue, issuedAt) ?: return@firstNotNullOfOrNull null
                // A weekday token can include its cue, as in "by Friday".
                val gap = afterCue.substring(cue.value.length.coerceAtMost(start), start)
                date.takeIf { DATE_LINK.matches(gap) }
            }
            if (due != null) { if (deadline == null) deadline = due }
            else if (expected == null) expected = found.first
        }
        if (deadline == null && expected == null) businessDays(t, issuedAt)?.let { expected = it }
        // "Scheduled for Nov 23" with no deadline word: it is when it happens, and that is what to wait for.
        if (expected != null && direction != MoneyDirection.INCOMING && state !in setOf(MatterState.SCHEDULED, MatterState.PENDING,
                MatterState.REQUESTED, MatterState.ACKNOWLEDGED, MatterState.FAILED, MatterState.CANCELED)) expected = null
        return deadline to expected
    }

    /** First date in the sentence and where it starts. */
    private fun dateIn(s: String, issuedAt: Long): Pair<Dated, Int>? {
        val issued = Instant.ofEpochMilli(issuedAt).atZone(zone)
        val today = issued.toLocalDate()
        val candidates = ArrayList<Pair<MatchResult, LocalDate>>()
        RELATIVE.find(s)?.let { m ->
            val day = when (m.value.lowercase(Locale.ROOT)) { "today", "tonight" -> today; else -> today.plusDays(1) }
            candidates += m to day
        }
        IN_DAYS.find(s)?.let { m -> candidates += m to today.plusDays(m.groupValues[1].toLong()) }
        MONTH_DAY.find(s)?.let { m ->
            val date = namedDate(m)
            resolveYear(date.month, date.day, date.year, today)?.let { candidates += m to it }
        }
        NUMERIC.find(s)?.let { m ->
            val date = numericDate(m)
            resolveYear(date.month, date.day, date.year, today)?.let { candidates += m to it }
        }
        WEEKDAY.find(s)?.let { m ->
            val dow = DayOfWeek.entries.firstOrNull { it.name.startsWith(m.groupValues[1].uppercase(Locale.ROOT).take(3)) }
            if (dow != null) candidates += m to today.with(TemporalAdjusters.nextOrSame(dow))
        }
        val (match, day) = candidates.minByOrNull { it.first.range.first } ?: return null
        val before = s.substring(0, match.range.first)
        val after = s.substring(match.range.last + 1)
        val time = CLOCK_AFTER_DATE.find(after)?.value?.let(::timeIn)
            ?: CLOCK_BEFORE_DATE.find(before)?.value?.let(::timeIn)
        val at = day.atTime(time ?: LocalTime.of(23, 59)).atZone(zone).toInstant().toEpochMilli()
        return Dated(at, time != null, ESTIMATE.containsMatchIn(before), match.value) to match.range.first
    }

    private fun resolveYear(month: Int, day: Int, year: Int?, today: LocalDate): LocalDate? = runCatching {
        if (year != null) LocalDate.of(year, month, day)
        else LocalDate.of(today.year, month, day).let { d ->
            // "Jan 17" read in March means next January; a date a few weeks back is still this year.
            if (d.isBefore(today.minusDays(30))) d.plusYears(1) else d
        }
    }.getOrNull()

    private fun timeIn(s: String): LocalTime? {
        if (NOON.containsMatchIn(s)) return LocalTime.NOON
        val m = CLOCK.find(s) ?: return null
        val hour = m.groupValues[1].toIntOrNull() ?: return null
        val minute = m.groupValues[2].toIntOrNull() ?: 0
        val pm = m.groupValues[3].lowercase(Locale.ROOT).startsWith("p")
        if (hour !in 1..12 || minute !in 0..59) return null
        return LocalTime.of((hour % 12) + if (pm) 12 else 0, minute)
    }

    /** "2-3 business days": an estimate of when to expect it, from the later bound. */
    private fun businessDays(t: String, issuedAt: Long): Dated? {
        val m = BUSINESS_DAYS.find(t) ?: return null
        val days = (m.groupValues[2].toIntOrNull() ?: m.groupValues[1].toIntOrNull() ?: return null).coerceIn(1, 30)
        var day = Instant.ofEpochMilli(issuedAt).atZone(zone).toLocalDate()
        var left = days
        while (left > 0) { day = day.plusDays(1); if (day.dayOfWeek != DayOfWeek.SATURDAY && day.dayOfWeek != DayOfWeek.SUNDAY) left-- }
        return Dated(day.atTime(17, 0).atZone(zone).toInstant().toEpochMilli(), hasTime = false, estimated = true, phrase = m.value)
    }

    // ---- named things ------------------------------------------------------------------------

    /**
     * Capitalised words inside a sentence that name what the record is about (a plan, a shop),
     * not the issuer. A capital at the start of a sentence proves nothing, so those are skipped.
     */
    fun objects(t: String, entityTokens: Set<String>): List<String> =
        PROPER.findAll(t).filter { m -> t.substring(0, m.range.first).trimEnd().lastOrNull()?.let { it !in ".!?:;\n" } == true }
            .map { it.value.lowercase(Locale.ROOT) }
            .filter { it.length >= 3 && it !in WatchText.ORDINARY && it !in entityTokens && MONTHS.none { m -> it.startsWith(m) && it.length <= 9 } }
            .distinct().take(4).sorted().toList()

    private fun cents(whole: String, fraction: String): Long? {
        val dollars = whole.replace(",", "").toLongOrNull() ?: return null
        if (dollars > 100_000_000L) return null
        return dollars * 100 + (fraction.removePrefix(".").toLongOrNull() ?: 0)
    }

    companion object {
        private data class CalendarMention(val month: Int, val day: Int, val year: Int?)

        private fun namedDate(match: MatchResult): CalendarMention {
            val month = MONTHS.indexOfFirst { match.groupValues[1].lowercase(Locale.ROOT).startsWith(it) } + 1
            return CalendarMention(month, match.groupValues[2].toInt(), match.groupValues[3].toIntOrNull())
        }

        private fun numericDate(match: MatchResult): CalendarMention {
            val year = match.groupValues[3].toIntOrNull()?.let { if (it < 100) 2000 + it else it }
            return CalendarMention(match.groupValues[1].toInt(), match.groupValues[2].toInt(), year)
        }

        private fun calendarDates(text: String): Sequence<CalendarMention> {
            val normalized = text.replace(' ', ' ')
            return MONTH_DAY.findAll(normalized).map(::namedDate) +
                NUMERIC.findAll(normalized).map(::numericDate) +
                ISO_DATE.findAll(normalized).map {
                    CalendarMention(it.groupValues[2].toInt(), it.groupValues[3].toInt(), it.groupValues[1].toInt())
                }
        }

        internal fun supportsDraftDates(source: String, draft: String): Boolean {
            val mentioned = calendarDates(draft).toList()
            if (mentioned.isEmpty()) return true
            val stated = calendarDates(source)
                .filter { runCatching { LocalDate.of(it.year ?: 2000, it.month, it.day) }.isSuccess }
                .toList()
            return mentioned.all { candidate ->
                stated.any { it.month == candidate.month && it.day == candidate.day &&
                    (candidate.year == null || candidate.year == it.year) }
            }
        }

        private val SENTENCE = Regex("(?<=[.!?;])\\s+|\\n+")
        private val AMOUNT = Regex("\\$\\s?(\\d{1,3}(?:,\\d{3})+|\\d+)(\\.\\d{2})?")
        private val NEGATION = Regex("\\b(not|no|never|n't|isn't|hasn't|haven't|wasn't|can't|couldn't|unable to|yet to|without)\\b")
        private val DISREGARD = Regex("(?i)(disregard|ignore) (this |the )?(notice|message|email|reminder)?.{0,24}(already|have) (paid|made|done)")
        private val REFERENCE = Regex("(?i)\\b(?:order|ref(?:erence)?|confirmation|case|ticket|invoice|tracking|claim|booking|reservation)\\s*(?:#|no\\.?|number|id|code)?[:\\s]\\s*#?([A-Za-z0-9][A-Za-z0-9-]{4,24})\\b")
        private val RELATIVE = Regex("(?i)\\b(today|tonight|tomorrow)\\b")
        private val IN_DAYS = Regex("(?i)\\bin (\\d{1,2}) days?\\b")
        private val MONTHS = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")
        private val MONTH_DAY = Regex("(?i)\\b(jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|june?|july?|aug(?:ust)?|sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)\\.? (\\d{1,2})(?:st|nd|rd|th)?(?:,? (\\d{4}))?\\b")
        private val NUMERIC = Regex("\\b(\\d{1,2})/(\\d{1,2})(?:/(\\d{2,4}))?\\b")
        private val ISO_DATE = Regex("\\b([1-9]\\d{3})-(\\d{2})-(\\d{2})\\b")
        private val WEEKDAY = Regex("(?i)\\b(?:by|on|before|until|this|next) (mon|tue|wed|thu|fri|sat|sun)[a-z]*\\b")
        private val CLOCK = Regex("(?i)\\b(\\d{1,2})(?::(\\d{2}))? ?([ap])\\.?m\\b")
        private val NOON = Regex("(?i)\\b(noon|midday)\\b")
        private const val TIME_OF_DAY = "(?:\\d{1,2}(?::\\d{2})? ?[ap]\\.?m|noon|midday)"
        private val CLOCK_AFTER_DATE = Regex("(?i)^\\s*(?:,\\s*)?(?:(?:at|by|before)\\s+)?$TIME_OF_DAY\\b")
        private val CLOCK_BEFORE_DATE = Regex("(?i)\\b$TIME_OF_DAY(?:\\s+(?:on|by|before))?\\s*$")
        private val ESTIMATE = Regex("(?i)\\b(about|around|approximately|estimated|roughly|expected)\\b")
        private val BUSINESS_DAYS = Regex("(?i)\\b(\\d{1,2})(?:\\s?(?:-|–|to)\\s?(\\d{1,2}))? business days?\\b")
        private val DEADLINE_CUE = Regex("(?i)\\b(due|by|before|until|deadline|expires?|expiring|ends?|ending|no later than|to avoid|cut-?off|shut-?off|" +
            "disconnect(?:ion|ed)?|last day|closes?|retry|must|submit|respond|renews?)\\b")
        private val STRICT_INCOMING_DEADLINE_CUE = Regex("(?i)\\b(deadline|must|submit|respond)\\b")
        private val INCOMING_ACTION_DEADLINE = Regex("(?i)\\b(?:must|submit|respond|claim|complete|sign|return|provide|confirm)\\b[^,.!?;]*\\b(?:by|before|no later than)$")
        private val NEGATED_CUE = Regex("(?i)\\b(?:no(?: longer| new)?|not(?: yet)?|never|\\w+n't)\\s+$")
        // A cue governs a nearby date, so "due to maintenance recorded March 6" and "due as of March 6"
        // don't create a deadline. An earlier issue date can't hide "and is due March 6".
        private val DATE_LINK = Regex("(?i)\\s*:?\\s*(?:(?:is|was|on|at|by|before|until|around|about|approximately|roughly|estimated|expected|" +
            "(?:set|moved|changed|extended) to|$TIME_OF_DAY)\\s+)*")
        private val OUTGOING_MONEY = Regex("(?i)\\b(bill|invoice|payment\\s+(?:is\\s+|was\\s+|has\\s+been\\s+)?(?:due|failed|declined|overdue|missed|returned|scheduled|of)|" +
            "amount\\s+due|balance\\s+due|past\\s+due|overdue|autopay|will\\s+be\\s+(?:charged|debited|withdrawn|deducted)|card\\s+(?:was\\s+|has\\s+been\\s+)?declined|" +
            "insufficient\\s+funds|late\\s+fee|fine|premium|shut-?off|disconnect(?:ion|ed)?|owe[sd]?|pay\\s+(?:by|before|now)|make\\s+a\\s+payment|" +
            "subscription\\s+renews|renews\\s+(?:on|tomorrow|today)|debit\\s+of|withdrawal)\\b")
        private val INCOMING_MONEY = Regex("(?i)\\b((?:we(?:'re| are)|they(?:'re| are))\\s+(?:giving|sending|paying|crediting|issuing|transferring|depositing|granting|awarding|reimbursing)\\s+you|" +
            "(?:sent|paid|credited|transferred|gave|gifted|deposited|issued|awarded|reimbursed)\\s+you|" +
            "you(?:'ve| have)?\\s+(?:received|been\\s+(?:credited|paid|refunded|awarded|sent|given|reimbursed))|" +
            "direct\\s+deposit|payout|reimbursement|refund|stipend|grant|dividend|settlement|cash\\s?back|rebate|" +
            "money\\s+(?:sent|received|deposited|coming|on\\s+the\\s+way|for\\s+you)|" +
            "funds\\s+(?:received|deposited|available|sent\\s+to\\s+you)|" +
            "credit\\s+(?:has\\s+been\\s+|was\\s+)?(?:applied|added|issued|posted|is\\s+ready)|" +
            "deposit\\s+(?:has\\s+|was\\s+)?(?:posted|received|arrived|scheduled))\\b")

        // Money won or earned: a prize, winnings, an award, a bounty. These notices often say "payment of",
        // "invoice" or "scheduled" about the payout itself, so they stay incoming unless the user is told to pay.
        private val PRIZE = Regex("(?i)\\b(prizes?|prize\\s+money|winnings|you(?:'ve| have)?\\s+won|your\\s+(?:team|project|entry|submission)\\s+(?:won|placed|took)|" +
            "winners?|awarded|award\\s+(?:money|amount|payment|of)|bount(?:y|ies)|honorarium|scholarship|fellowship|payouts?|reward\\s+payment|" +
            "(?:we|they)\\s+owe\\s+you|owed\\s+to\\s+you|you(?:'re| are)\\s+owed)\\b")
        // The user being asked to pay. Only this turns a prize notice into money going out.
        private val USER_PAYS = Regex("(?i)\\b(you\\s+owe|you\\s+must\\s+pay|pay\\s+now|make\\s+a\\s+payment|past\\s+due|overdue|late\\s+fee|insufficient\\s+funds|" +
            "card\\s+(?:was\\s+|has\\s+been\\s+)?declined|balance\\s+due|amount\\s+due|will\\s+be\\s+(?:charged|debited)|autopay|" +
            "(?:entry|registration|application|processing|claim)\\s+fee)\\b")
        // "we owe you" and "owed to you" are money coming in, not a debt.
        private val OWED_TO_USER = Regex("(?i)\\b(?:(?:we|they)\\s+owe\\s+you|owed\\s+to\\s+you|you(?:'re| are)\\s+owed)\\b")

        internal fun directionOf(text: String): MoneyDirection {
            val t = text.replace('\u2019', '\'')
            val outgoing = OUTGOING_MONEY.containsMatchIn(OWED_TO_USER.replace(t, " "))
            val prize = PRIZE.containsMatchIn(t)
            val incoming = INCOMING_MONEY.containsMatchIn(t) || prize
            return when {
                prize && USER_PAYS.containsMatchIn(t) -> MoneyDirection.OUTGOING
                incoming && !outgoing -> MoneyDirection.INCOMING
                prize -> MoneyDirection.INCOMING
                outgoing -> MoneyDirection.OUTGOING
                else -> MoneyDirection.UNKNOWN
            }
        }

        fun isIncomingMoney(text: String): Boolean = directionOf(text) == MoneyDirection.INCOMING

        private val PROPER = Regex("\\b[A-Z][a-zA-Z]{2,}\\b")

        /**
         * Most consequential first: a failure outranks a schedule in the same text. "Is due" is not here on
         * purpose: a due date is a deadline on a notice, not a statement that anything has been scheduled.
         */
        private val STATES: List<Pair<MatterState, Regex>> = listOf(
            MatterState.FAILED to Regex("(?i)\\b(failed|declined|didn't go through|did not go through|could ?not be processed|couldn't be processed|" +
                "unable to process|was returned|returned for|insufficient funds|missed|past due|overdue|unsuccessful|rejected|bounced|" +
                "arrangement (?:has )?broke|is broken|problem with your (?:payment|card|order)|verification problem)\\b"),
            MatterState.CANCELED to Regex("(?i)\\b(cancell?ed|cancellation (?:is )?confirmed|was removed|has been removed|withdrawn)\\b"),
            MatterState.COMPLETED to Regex("(?i)\\b(payment (?:was |has been |is )?(?:received|posted|processed|successful|complete|completed)|" +
                "paid in full|thank you for your payment|we(?:'ve| have)? received your payment|has been paid|was paid|" +
                "(?:was|has been|is) delivered|(?:is|was|has been) completed?|(?:is|are|you're|you are) (?:confirmed|registered|signed up|all set)|" +
                "registration (?:is )?confirmed|has been resolved|is resolved|(?:was|has been) restored|reinstated|(?:was|has been) approved|" +
                "went through|refund (?:was |has been )?(?:issued|sent|processed)|has posted|successfully)\\b"),
            MatterState.AVAILABLE to Regex("(?i)\\b(is (?:now )?live|are (?:now )?live|now available|(?:was|has been|is now) published|went live|" +
                "is now public|has been released)\\b"),
            MatterState.PENDING to Regex("(?i)\\b(pending|in review|under review|being reviewed|processing|in progress|awaiting|waiting for|on hold)\\b"),
            MatterState.SCHEDULED to Regex("(?i)\\b(scheduled|will be (?:charged|debited|processed|sent|withdrawn|disconnected|shut off|deducted)|" +
                "autopay|set to (?:end|renew|expire|charge)|planned for|will renew|renews on)\\b"),
            MatterState.ACKNOWLEDGED to Regex("(?i)\\b(we(?:'ve| have)? received your (?:request|application|submission|message|report)|" +
                "request (?:was |has been )?received|acknowledg\\w+|we got your)\\b"),
            MatterState.REQUESTED to Regex("(?i)\\b((?:was|were|has been|have been) requested|you requested|you asked|(?:was|has been) submitted|" +
                "you applied|request to)\\b"),
        )
    }
}

/** Shared text normalising, so matching is the same everywhere. */
object WatchText {
    /** Everyday notification words. A capital on one of these names nothing. */
    val ORDINARY = setOf("your", "you", "the", "this", "that", "payment", "account", "notice", "alert", "reminder", "please",
            "thank", "thanks", "check", "open", "new", "update", "important", "urgent", "action", "required", "due", "today", "tomorrow",
            "tonight", "balance", "bill", "invoice", "order", "card", "autopay", "password", "security", "sign", "login", "for", "and",
            "was", "has", "have", "will", "from", "with", "not", "are", "per", "our", "its", "they", "there", "here", "view", "see",
            "monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday", "sorry", "hello", "dear", "team", "support",
            "reply", "call", "tap", "now", "scheduled", "pending", "confirmed", "delivered", "received", "missed", "declined", "failed",
            "status", "service", "customer", "amount", "total", "date", "time", "refund", "subscription", "transfer", "deposit",
            "statement", "plan", "request", "review", "arrangement", "if", "any", "when", "what", "who", "how", "why", "all", "can", "but",
            "message", "messages", "ready", "late", "final", "updated", "confirmation", "receipt", "ticket", "tickets", "trip", "flight",
            "delivery", "package", "appointment", "event", "meeting", "weekly", "daily", "monthly", "summary", "report", "welcome",
            "overdraft", "renewal", "shipped", "warning", "verification", "code", "withdrawal", "purchase", "transaction", "charge", "charged",
            "activity", "offer", "sale", "deal", "news", "success", "successful", "error", "info", "tip", "tips", "congratulations", "done",
            "complete", "completed", "approved", "expired", "expiring", "expires", "canceled", "cancelled", "changed", "change", "changes",
            "rescheduled", "booking", "reservation", "shipment", "arriving", "arrived", "out", "on", "at", "in", "to", "of", "an", "is", "it",
            "be", "by", "up", "or", "my", "we", "me", "no", "yes", "ok", "hi", "hey")

    /**
     * A notification title that reads as a name ("Harbor Insurance") rather than a subject line
     * ("Payment due"): then it is who is speaking, as in a mail or messaging app, and the app is
     * only the carrier.
     */
    fun looksLikeName(title: String): Boolean {
        val words = title.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.size !in 1..4 || title.length > 40) return false
        return words.all { w -> w.first().isUpperCase() && w.all { it.isLetterOrDigit() || it in "&'.-" } && w.lowercase(Locale.ROOT).trim('.', '\'') !in ORDINARY }
    }

    private val GENERIC = setOf("inc", "llc", "ltd", "co", "corp", "company", "the", "app", "alerts", "alert", "notifications", "notification",
        "noreply", "no", "reply", "support", "team", "billing", "service", "services", "customer", "care", "mobile", "online", "official",
        "info", "mail", "email", "account", "accounts", "security", "update", "updates", "news")
    private val STOP = GENERIC + setOf("a", "an", "and", "or", "of", "to", "for", "in", "on", "at", "by", "with", "from", "my", "me", "i",
        "is", "are", "was", "be", "it", "this", "that", "if", "when", "any", "about", "let", "know", "tell", "watch", "keep", "eye",
        "track", "monitor", "check", "checking", "changes", "change", "updates", "happens", "there", "please", "want", "need", "you",
        "your", "mind", "remember", "follow", "up", "heads", "new", "whether", "still", "out", "get", "gets", "goes", "has", "have",
        "will", "what", "how", "does", "do", "should", "would", "could", "can", "into", "over", "also", "more", "than", "then", "them")

    fun tokens(text: String): List<String> =
        text.lowercase(Locale.ROOT).split(Regex("[^a-z0-9]+")).filter { it.length >= 2 }

    /** Words that identify an issuer: generic company and mailbox words dropped. */
    fun entityTokens(name: String): Set<String> = tokens(name).filter { it !in GENERIC }.toSet()

    fun entityKey(name: String): String = entityTokens(name).sorted().joinToString("-").ifEmpty { tokens(name).joinToString("-") }

    /** Distinctive words of something the user asked to be watched. */
    fun keywords(text: String): List<String> = tokens(text).filter { it.length >= 3 && it !in STOP }.distinct().take(8)

    /** Same issuer under two names ("Power Co" in mail, "Power Co Mobile" as an app). */
    fun sameEntity(a: Set<String>, b: Set<String>): Boolean {
        if (a.isEmpty() || b.isEmpty()) return false
        val shared = a.intersect(b).size
        return shared > 0 && (shared == a.size || shared == b.size)
    }

    fun hash(text: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    /** First sentence, trimmed for a title. Never invents words. */
    fun headline(text: String, max: Int = 72): String {
        val first = text.trim().split(Regex("(?<=[.!?])\\s+|\\n")).firstOrNull().orEmpty().trim().trimEnd('.', ':', ';', ',')
        return if (first.length <= max) first else first.take(max).substringBeforeLast(' ').trimEnd(',', ';', ':') + "…"
    }

    fun money(cents: Long): String = "$" + "%,d".format(Locale.US, cents / 100) + "." + "%02d".format(cents % 100)
}
