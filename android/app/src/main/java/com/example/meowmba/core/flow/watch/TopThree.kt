package com.example.meowmba.core.flow.watch

import com.example.meowmba.core.flow.Urgency
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The morning brief's "top three": the open matters Flow is watching that most need the user today.
 * Rules only, from what Flow already verified; nothing is invented and nothing leaves the phone.
 */
object TopThree {
    data class Item(val line: String, val watchId: String?)

    private const val DAY = 24 * 60 * 60 * 1000L

    /** Open watches, most pressing first: overdue, then due soonest within a week, then by urgency. */
    fun pick(watches: List<Watch>, now: Long, zone: ZoneId = ZoneId.systemDefault(), limit: Int = 3): List<Item> =
        watches.asSequence()
            .filter { it.status == WatchStatus.ACTIVE && !it.state.closes }
            .filter { it.snoozedUntil == null || it.snoozedUntil <= now }
            .sortedWith(
                compareByDescending<Watch> { it.deadlineAt != null && it.deadlineAt < now }
                    .thenBy { w -> w.deadlineAt?.takeIf { it >= now && it - now <= 7 * DAY } ?: Long.MAX_VALUE }
                    .thenByDescending { it.topic == Topic.SECURITY }
                    .thenByDescending { it.urgency.ordinal }
                    .thenByDescending { it.updatedAt }
            )
            .filter { it.urgency.atLeast(Urgency.USEFUL) || it.deadlineAt != null || it.origin == WatchOrigin.EXPLICIT }
            .take(limit)
            .map { Item(line(it, now, zone), it.id) }
            .toList()

    internal fun line(w: Watch, now: Long, zone: ZoneId): String {
        val due = w.deadlineAt?.let { due(it, w.deadlineHasTime, now, zone) }
        val amount = w.amountCents?.let { " (" + money(it) + ")" }.orEmpty()
        val state = w.state.takeIf { it != MatterState.UNKNOWN && it != MatterState.NOTICE }?.label?.let { ", $it" }.orEmpty()
        return w.title.trim().trimEnd('.') + amount + (due?.let { ", $it" } ?: state)
    }

    private fun due(at: Long, hasTime: Boolean, now: Long, zone: ZoneId): String {
        val day = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val time = if (hasTime) " at " + DateTimeFormatter.ofPattern("h:mm a", Locale.US).format(Instant.ofEpochMilli(at).atZone(zone)) else ""
        return when {
            at < now && day.isBefore(today) -> "overdue since " + DateTimeFormatter.ofPattern("EEEE", Locale.US).format(day)
            at < now -> "was due earlier today"
            day == today -> "due today$time"
            day == today.plusDays(1) -> "due tomorrow$time"
            day.isBefore(today.plusDays(7)) -> "due " + DateTimeFormatter.ofPattern("EEEE", Locale.US).format(day) + time
            else -> "due " + DateTimeFormatter.ofPattern("MMMM d", Locale.US).format(day)
        }
    }

    private fun money(cents: Long): String = "$" + "%,d".format(Locale.US, cents / 100) + (cents % 100).let { if (it == 0L) "" else ".%02d".format(it) }

    /** The spoken brief part: "Your top three today: one, ... two, ... three, ...". */
    fun spoken(items: List<String>): String? {
        if (items.isEmpty()) return null
        val words = listOf("First", "Second", "Third")
        val head = if (items.size == 1) "One thing needs you today:" else "Your top ${if (items.size == 2) "two" else "three"} today."
        return head + " " + items.take(3).mapIndexed { i, s -> if (items.size == 1) "$s." else "${words[i]}, $s." }.joinToString(" ")
    }
}

/** Each routine run as its own Flow entry, so the user can see what ran, when, and what it said. */
object RoutineRuns {
    const val KEEP = 20

    fun entry(routineId: Long, name: String, said: String, ok: Boolean, at: Long, next: String?, zone: ZoneId = ZoneId.systemDefault()): FlowEntry {
        val title = if (ok) "$name ran" else "$name could not finish"
        val clean = said.trim().ifBlank { "Nothing to say this time." }
        return FlowEntry(
            id = "routine-$routineId-$at",
            dedupeKey = "routine:$routineId:$at",
            watchId = null,
            matterKey = "routine:$routineId",
            kind = EntryKind.ROUTINE,
            title = title,
            summary = clean.take(200),
            detail = EntryDetail(
                whatChanged = clean,
                dates = listOf(DatedFact("Ran", at)),
                nextStep = next?.let { "Next run: $it." },
                zone = zone.id,
            ),
            urgency = if (ok) Urgency.NOT_NOW else Urgency.USEFUL,
            certainty = com.example.meowmba.core.flow.Certainty.CONFIRMED,
            topic = Topic.OTHER,
            createdAt = at,
            updatedAt = at,
            // A record, not news: it does not count as unread.
            status = if (ok) EntryStatus.SEEN else EntryStatus.NEW,
        )
    }

    /** Older run records beyond [KEEP] are tucked away so the log never crowds out real updates. */
    fun overflow(entries: List<FlowEntry>): List<FlowEntry> = entries
        .filter { it.kind == EntryKind.ROUTINE && it.status != EntryStatus.DISMISSED }
        .sortedByDescending { it.createdAt }
        .drop(KEEP)
}
