package com.example.meowmba.core.flow.watch

import com.example.meowmba.core.flow.Certainty
import com.example.meowmba.core.flow.Urgency
import com.example.meowmba.core.flow.sources.FlowUpdates
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Corrects outdated inferences while keeping the original source and saved entry intact. */
internal fun FlowEntry.groundedCopy(): FlowEntry {
    if (kind != EntryKind.UPDATE) return this
    val source = detail.sources.firstOrNull { it.notificationKey != null } ?: return this
    val quote = source.quote ?: return this
    val reason = detail.whyItMatters.orEmpty()
    val circular = reason.startsWith("It connects to something you're working on: “Reply to ") ||
        reason.startsWith("It connects to something you're working on: “Package on its way")
    val unsupportedSecurity = topic == Topic.SECURITY && !FlowUpdates.isSecurityNotice(quote)
    val unsupportedDate = reason == "It has a date attached." &&
        detail.dates.none { it.label in setOf("Deadline", "Expected", "Expected date", "Estimated date", "Other date given") }
    if (!circular && !unsupportedSecurity && !unsupportedDate && !FlowUpdates.isMeowPackage(source.packageName)) return this
    return copy(
        summary = "From a notification posted by ${source.label}.",
        topic = Topic.OTHER,
        urgency = minOf(urgency, Urgency.USEFUL),
        detail = detail.copy(
            whatChanged = "${source.label} posted a notification.",
            whyItMatters = null,
            verified = emptyList(),
            unverified = emptyList(),
            nextStep = null,
            nextStepLink = null,
        ),
    )
}

/**
 * Words for a Flow update. Templated from facts, never generated: lead with what changed, then
 * why it matters, then what to do. A claim is only as strong as the source that made it: a
 * notification proves a notice was issued, not that the thing it describes is still true.
 */
class EntryCopy(private val zone: ZoneId = ZoneId.systemDefault()) {

    fun day(at: Long): LocalDate = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()

    /** "today, Tue Nov 17", "tomorrow, Wed Nov 18", "Thu Nov 26"; with the hour when the source gave one. */
    fun dateText(at: Long, hasTime: Boolean, now: Long): String {
        val d = day(at); val today = day(now)
        val base = when (d) {
            today -> "today, " + DAY.format(d)
            today.plusDays(1) -> "tomorrow, " + DAY.format(d)
            today.minusDays(1) -> "yesterday, " + DAY.format(d)
            else -> DAY.format(d) + if (d.year != today.year) ", ${d.year}" else ""
        }
        return if (hasTime) base + " at " + TIME.format(Instant.ofEpochMilli(at).atZone(zone)) else base
    }

    fun stamp(at: Long): String = STAMP.format(Instant.ofEpochMilli(at).atZone(zone))

    private fun shortDay(at: Long) = DAY.format(day(at))

    data class Change(
        val watch: Watch,
        val before: Watch?,
        val record: EvidenceRecord,
        val kind: EntryKind,
        val direct: Boolean,
        val stateChanged: Boolean,
        val deadlineChanged: Boolean,
        val amountChanged: Boolean,
        /** Another matter that looks alike but could not be shown to be the same. */
        val similar: Watch? = null,
        val reason: String,
    )

    fun title(c: Change, now: Long): String {
        val w = c.watch; val name = w.entityName.ifBlank { w.title }
        val amount = w.amountCents?.let(WatchText::money)
        val was = c.before?.deadlineAt
        return when {
            !c.direct -> "${c.record.entityName} reports: ${WatchText.headline(c.record.text, 56)}"
            c.kind == EntryKind.RESOLUTION -> "$name: ${WatchText.headline(c.record.text, 60)}"
            w.conflictingDeadlineAt != null && w.deadlineAt != null && c.kind == EntryKind.UPDATE && c.before?.deadlineAt != null ->
                "${w.title.take(48)}: two dates given, planning around ${dateText(w.deadlineAt, w.deadlineHasTime, now)}"
            c.kind == EntryKind.CORRECTION && w.deadlineAt != null && was != null ->
                if (w.deadlineAt < was) "$name: now due ${dateText(w.deadlineAt, w.deadlineHasTime, now)}, earlier than ${shortDay(was)}"
                else "$name: date moved to ${dateText(w.deadlineAt, w.deadlineHasTime, now)} (was ${shortDay(was)})"
            w.state == MatterState.FAILED && w.topic == Topic.MONEY ->
                "$name: " + (amount?.let { "$it payment" } ?: "a payment") + " didn't go through"
            // The date is always written out. A notice's own "tomorrow" stops being true the day after it was sent.
            w.deadlineAt != null && amount != null && !w.state.closes && w.moneyDirection != MoneyDirection.INCOMING ->
                "$name: $amount due ${dateText(w.deadlineAt, w.deadlineHasTime, now)}"
            w.deadlineAt != null && (c.stateChanged || c.deadlineChanged) && !w.state.closes ->
                "$name: ${WatchText.headline(c.record.text, 44)} (${dateText(w.deadlineAt, w.deadlineHasTime, now)})"
            c.amountChanged && amount != null -> "$name: amount is now $amount"
            else -> "$name: ${WatchText.headline(c.record.text, 64)}"
        }.take(140)
    }

    /** Why it matters, one or two sentences. */
    fun summary(c: Change, now: Long): String {
        val w = c.watch; val name = w.entityName.ifBlank { w.title }
        val parts = ArrayList<String>()
        val conflict = w.conflictingDeadlineAt?.takeIf { w.deadlineAt != null && c.kind == EntryKind.UPDATE && c.before?.deadlineAt != null }
        when {
            conflict != null -> parts += "${w.deadlineSourceLabel ?: "One source"} says ${shortDay(w.deadlineAt!!)} and " +
                "${w.conflictingSourceLabel ?: "another"} says ${shortDay(conflict)}. I'll use the earlier one to be safe until the real date is confirmed."
            !c.direct -> parts += "$name hasn't confirmed this itself, so its status is unchanged for now."
            c.kind == EntryKind.RESOLUTION -> parts += "That closes what I was watching. Nothing more is needed unless it looks wrong."
            c.kind == EntryKind.CORRECTION && c.before?.deadlineAt != null ->
                parts += "This replaces the ${shortDay(c.before.deadlineAt)} date from the earlier notice."
            w.topic == Topic.SECURITY -> parts += "If this was you, no action is needed. If not, review it with $name."
            w.state == MatterState.FAILED -> parts += "$name says it didn't go through. Check its current status before paying again."
            w.deadlineAt != null -> parts += daysLeft(w.deadlineAt, now)
            w.state == MatterState.PENDING || w.state == MatterState.REQUESTED || w.state == MatterState.ACKNOWLEDGED ->
                parts += "It is ${w.state.label}, not finished."
            w.state == MatterState.SCHEDULED -> parts += "It is scheduled, not confirmed done."
        }
        if (c.direct && c.kind != EntryKind.RESOLUTION && w.deadlineAt != null && w.topic == Topic.MONEY && w.moneyDirection != MoneyDirection.INCOMING)
            parts += "I haven't verified whether it's already paid."
        c.similar?.let { parts += "It looks like ${it.title}, but I can't confirm they're the same." }
        if (parts.isEmpty() || (w.origin != WatchOrigin.INFERRED && parts.size < 2)) parts += c.reason
        return parts.take(2).joinToString(" ")
    }

    private fun daysLeft(deadline: Long, now: Long): String {
        val days = java.time.temporal.ChronoUnit.DAYS.between(day(now), day(deadline))
        return when {
            days < 0 -> "That date has passed."
            days == 0L -> "That is today."
            days == 1L -> "That is tomorrow."
            else -> "That is in $days days."
        }
    }

    fun detail(c: Change, now: Long, extraUnverified: List<String> = emptyList()): EntryDetail {
        val w = c.watch; val b = c.before; val r = c.record
        val name = w.entityName.ifBlank { w.title }
        val prior = b?.takeIf { it.lastEvidenceAt != null }?.let { old ->
            buildString {
                append("Before: ").append(old.stateSummary.ifBlank { old.state.label })
                old.deadlineAt?.let { append(", due ").append(dateText(it, old.deadlineHasTime, now)) }
                old.amountCents?.let { append(", ").append(WatchText.money(it)) }
                old.lastVerifiedAt?.let { append(". Last checked ").append(stamp(it)) }
                append('.')
            }
        }
        val verified = buildList {
            if (kotlin.math.abs(r.checkedAt - r.issuedAt) <= 2 * FollowUps.MINUTE) add("${r.sourceLabel} issued this ${stamp(r.issuedAt)}.")
            else add("${r.sourceLabel} issued this ${stamp(r.issuedAt)}. I read it ${stamp(r.checkedAt)}.")
            if (c.direct && w.state != MatterState.NOTICE && w.state != MatterState.UNKNOWN) add("$name describes it as ${w.state.label}.")
            if (r.claims.disregardIfDone) add("The notice says to disregard it if you have already paid.")
        }
        val unverified = buildList {
            if (!c.direct) add("$name has not confirmed this. The report came from ${r.entityName}.")
            if (c.kind != EntryKind.RESOLUTION) when {
                w.topic == Topic.SECURITY -> add("Who did it. The notice doesn't say.")
                w.topic == Topic.MONEY && w.state != MatterState.COMPLETED -> if (w.moneyDirection == MoneyDirection.INCOMING) {
                    add("Whether the funds have arrived in your account.")
                } else {
                    add("Whether a payment has already posted.")
                }
                w.state == MatterState.PENDING || w.state == MatterState.REQUESTED || w.state == MatterState.ACKNOWLEDGED ->
                    add("Whether it has finished. The source only says it is ${w.state.label}.")
                w.state == MatterState.SCHEDULED -> add("Whether it actually happened. It is only scheduled.")
            }
            w.conflictingDeadlineAt?.let { add("Which date is right. The sources give ${shortDay(w.deadlineAt ?: it)} and ${shortDay(it)}.") }
            if (w.deadlineEstimated) add("The date is an estimate worked out from the notice, not one the source stated.")
            c.similar?.let { add("Whether this is the same as ${it.title}. The amounts or dates match, but nothing names both.") }
            addAll(extraUnverified)
        }.distinct()
        val dates = buildList {
            w.deadlineAt?.takeIf { !w.state.closes }?.let { add(DatedFact(when {
                w.conflictingDeadlineAt != null -> "Planning date (the earlier of two)"
                w.deadlineEstimated -> "Estimated date"
                w.moneyDirection == MoneyDirection.INCOMING -> "Expected date"
                else -> "Deadline" }, it, w.deadlineHasTime, w.deadlineSourceLabel?.takeIf { w.conflictingDeadlineAt != null }?.let { s -> "from $s" })) }
            w.conflictingDeadlineAt?.let { add(DatedFact("Other date given", it, false, w.conflictingSourceLabel?.let { s -> "from $s" })) }
            r.claims.expectedAt?.let { add(DatedFact("Expected", it, false, "when the source expects it, not a deadline")) }
            b?.deadlineAt?.takeIf { c.deadlineChanged }?.let { add(DatedFact("Earlier date, replaced", it, b.deadlineHasTime)) }
            add(DatedFact("Notice issued", r.issuedAt)); add(DatedFact("Checked", r.checkedAt))
        }
        return EntryDetail(
            whatChanged = whatChanged(c, now),
            priorState = prior,
            whyItMatters = c.reason,
            verified = verified, unverified = unverified, dates = dates,
            sources = listOf(sourceRef(r)),
            nextStep = nextStep(c),
            nextStepLink = r.link,
            zone = zone.id,
            question = c.similar?.let { "Is this the same thing as ${it.title}?" },
        )
    }

    fun sourceRef(r: EvidenceRecord) = SourceRef(r.sourceLabel, r.link, r.issuedAt, r.checkedAt, r.text.take(500), r.notificationKey, r.packageName, r.appLabel, r.noticeKind)

    private fun whatChanged(c: Change, now: Long): String {
        val w = c.watch; val b = c.before
        val bits = ArrayList<String>()
        if (c.stateChanged && b != null && b.state != MatterState.UNKNOWN) bits += "Status went from ${b.state.label} to ${w.state.label}."
        if (c.deadlineChanged && w.deadlineAt != null) bits += if (b?.deadlineAt != null)
            "The date changed from ${dateText(b.deadlineAt, b.deadlineHasTime, now)} to ${dateText(w.deadlineAt, w.deadlineHasTime, now)}."
            else "It now has a date: ${dateText(w.deadlineAt, w.deadlineHasTime, now)}."
        if (c.amountChanged && w.amountCents != null) bits += if (b?.amountCents != null)
            "The amount changed from ${WatchText.money(b.amountCents)} to ${WatchText.money(w.amountCents)}." else "The amount is ${WatchText.money(w.amountCents)}."
        if (bits.isEmpty()) bits += if (b?.lastEvidenceAt == null) "New: ${c.record.entityName} says “${WatchText.headline(c.record.text, 160)}”."
            else "${c.record.entityName} says “${WatchText.headline(c.record.text, 160)}”."
        return bits.joinToString(" ")
    }

    private fun nextStep(c: Change): String? {
        val w = c.watch; val name = w.entityName.ifBlank { w.title }
        return when {
            c.kind == EntryKind.RESOLUTION -> null
            w.conflictingDeadlineAt != null -> "Confirm the real date with ${w.conflictingSourceLabel ?: name} or ${w.deadlineSourceLabel ?: name}. Until then, treat ${w.deadlineAt?.let(::shortDay) ?: "the earlier date"} as the deadline."
            !c.direct -> "Check $name itself for the current status before acting on this."
            c.similar != null -> "Check ${c.similar.entityName.ifBlank { c.similar.title }} for its current status before treating these as one."
            w.topic == Topic.SECURITY -> "If you don't recognize it, open $name and review recent activity."
            w.topic == Topic.MONEY && w.moneyDirection == MoneyDirection.INCOMING -> "Open $name to check the details."
            w.topic == Topic.MONEY && w.deadlineAt != null -> "Open $name and check whether a payment has posted. If not, pay or ask for more time before the date."
            w.state == MatterState.FAILED -> "Open $name and check the current status before trying again."
            w.state == MatterState.PENDING || w.state == MatterState.SCHEDULED -> "Nothing to do yet. I'll look again when it should have changed."
            else -> "Open $name to see the full notice."
        }
    }

    // ---- follow-ups written from the stored watch, with no new record ----------------------------

    fun followUpTitle(w: Watch, stage: Int, now: Long): String {
        val name = w.entityName.ifBlank { w.title }
        val amount = w.amountCents?.let { WatchText.money(it) + " " } ?: ""
        return when {
            w.moneyDirection == MoneyDirection.INCOMING && stage == FollowUps.AFTER -> "Did the $name payout or credit arrive?"
            w.moneyDirection == MoneyDirection.INCOMING && stage in setOf(FollowUps.DAY_BEFORE, FollowUps.DAY_OF) -> "$name: waiting on ${amount}update"
            stage == FollowUps.DAY_BEFORE -> "$name: ${amount}due tomorrow"
            stage == FollowUps.DAY_OF -> "$name: ${amount}due today, no confirmation yet"
            stage == FollowUps.AFTER -> "Did the $name ${if (w.topic == Topic.MONEY) "payment" else "deadline"} get handled?"
            else -> "$name: still ${w.state.label}, nothing new yet"
        }.take(140)
    }

    fun followUpSummary(w: Watch, stage: Int, checked: Boolean): String {
        val seen = if (checked) "I looked again and found no confirmation that it's resolved."
            else "I couldn't check my sources this time, so this is from what I last verified."
        return when (stage) {
            FollowUps.AFTER -> "$seen If you handled it, mark it resolved and I'll stop."
            FollowUps.EXPECTED -> "$seen It was expected by now."
            else -> seen
        }
    }

    fun followUpDetail(w: Watch, stage: Int, now: Long, checked: Boolean, lastEvidence: EvidenceRecord?): EntryDetail {
        val name = w.entityName.ifBlank { w.title }
        return EntryDetail(
            whatChanged = when (stage) {
                FollowUps.DAY_BEFORE, FollowUps.DAY_OF -> "No new notice arrived. The date is close: " +
                    (w.deadlineAt?.let { dateText(it, w.deadlineHasTime, now) } ?: "soon") + "."
                FollowUps.AFTER -> "The date passed and I never saw it confirmed."
                else -> "Nothing changed. It was expected to move by now."
            },
            priorState = "Last known: ${w.stateSummary.ifBlank { w.state.label }}" +
                (w.lastVerifiedAt?.let { ". Last verified ${stamp(it)}" } ?: "") + ".",
            whyItMatters = w.reason,
            verified = buildList {
                if (checked) add("I checked again ${stamp(now)} and found nothing newer from $name.")
                lastEvidence?.let { add("The last notice was issued ${stamp(it.issuedAt)}.") }
            },
            unverified = buildList {
                if (!checked) add("The current status. My sources could not be read this time.")
                add("Whether it was handled somewhere I can't see.")
            },
            dates = buildList {
                w.deadlineAt?.let { add(DatedFact(if (w.deadlineEstimated) "Estimated date" else if (w.moneyDirection == MoneyDirection.INCOMING) "Expected date" else "Deadline", it, w.deadlineHasTime)) }
                lastEvidence?.let { add(DatedFact("Last notice issued", it.issuedAt)) }
                add(DatedFact("Checked", now))
            },
            sources = listOfNotNull(lastEvidence?.let(::sourceRef)),
            nextStep = when {
                stage == FollowUps.AFTER -> "If it's done, tap Resolved. If not, contact $name about the current status."
                stage == FollowUps.EXPECTED -> "Open $name and look for its current status."
                w.topic == Topic.MONEY && w.moneyDirection == MoneyDirection.INCOMING -> "Open $name and check whether it arrived."
                w.topic == Topic.MONEY -> "Open $name and check whether a payment has posted. If not, pay or ask for more time."
                else -> "Open $name and confirm where it stands."
            },
            zone = zone.id,
            question = if (stage == FollowUps.AFTER) "Was this handled?" else null,
        )
    }

    fun certainty(c: Change): Certainty = when {
        !c.direct || c.similar != null -> Certainty.UNKNOWN
        c.watch.state == MatterState.NOTICE || c.watch.deadlineEstimated -> Certainty.LIKELY
        else -> Certainty.CONFIRMED
    }

    companion object {
        private val DAY = DateTimeFormatter.ofPattern("EEE MMM d", Locale.US)
        private val TIME = DateTimeFormatter.ofPattern("h:mm a", Locale.US)
        private val STAMP = DateTimeFormatter.ofPattern("EEE MMM d 'at' h:mm a", Locale.US)
    }
}
