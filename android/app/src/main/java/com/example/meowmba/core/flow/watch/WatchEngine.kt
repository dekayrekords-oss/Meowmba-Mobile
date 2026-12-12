package com.example.meowmba.core.flow.watch

import com.example.meowmba.core.flow.Certainty
import com.example.meowmba.core.flow.Urgency
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID

/** Whether a notification may go out now. Returns null to deliver, or the reason it is held. */
interface NotifyGate {
    fun admit(urgency: Urgency, now: Long): String?

    companion object {
        val ALLOW = object : NotifyGate { override fun admit(urgency: Urgency, now: Long): String? = null }
    }
}

/** Follow-up stages for a watch with a date. Each is created at most once per date. */
object FollowUps {
    const val DAY_BEFORE = 0
    const val DAY_OF = 1
    const val AFTER = 2
    const val DONE = 3
    /** No deadline, but the source said when to expect a change. */
    const val EXPECTED = 10
    /** No date at all: one quiet look, then stop. */
    const val QUIET_RECHECK = 20
    /** Another party reported something: look for the owner's own confirmation, quietly. */
    const val CONFIRM_CHECK = 30

    data class Plan(val at: Long, val stage: Int, val reason: String)

    /**
     * The next useful time to look at [w] again, or null when nothing is worth promising.
     * Times come from the deadline or the expected change, never from a fixed polling habit.
     */
    fun plan(w: Watch, now: Long, zone: ZoneId, fromStage: Int = w.followUpStage): Plan? {
        if (w.status != WatchStatus.ACTIVE || w.state.closes) return null
        val deadline = w.deadlineAt
        if (deadline != null) {
            val date = Instant.ofEpochMilli(deadline).atZone(zone).toLocalDate()
            fun at(d: LocalDate, t: LocalTime) = d.atTime(t).atZone(zone).toInstant().toEpochMilli()
            val dayOf = if (w.deadlineHasTime) maxOf(at(date, LocalTime.of(7, 30)), deadline - 3 * HOUR).coerceAtMost(deadline - 30 * MINUTE)
                else at(date, LocalTime.of(9, 0))
            val stages = listOf(
                Plan(at(date.minusDays(1), LocalTime.of(17, 0)), DAY_BEFORE, "the date is tomorrow"),
                Plan(dayOf, DAY_OF, "the date is today"),
                Plan(at(date.plusDays(1), LocalTime.of(10, 0)), AFTER, "the date passed without a confirmation"),
            )
            // A stage whose moment has gone is skipped, except the last, which stays useful for two days.
            // A notice issued a few hours before a stage was already the heads-up for it.
            val fresh = (w.lastEvidenceAt ?: 0L) + 6 * HOUR
            return stages.firstOrNull { it.stage >= fromStage && (it.stage == AFTER || it.at >= fresh) &&
                (it.at > now || (it.stage == AFTER && now - it.at < 2 * DAY)) }
                ?.let { if (it.at <= now) it.copy(at = now + MINUTE) else it }
        }
        return null
    }

    fun expected(expectedAt: Long): Plan = Plan(expectedAt + 6 * HOUR, EXPECTED, "the source expected a change by then")
    fun quiet(now: Long): Plan = Plan(now + DAY, QUIET_RECHECK, "one more look in case the status moved")

    const val MINUTE = 60_000L
    const val HOUR = 60 * MINUTE
    const val DAY = 24 * HOUR
}

/**
 * The decision process for proactive Flow (docs/FLOW_WATCH.md).
 *
 * For each new record: is it new, which matter is it about, what does it change, does that
 * belong in Flow, and should it interrupt. For each due follow-up: what is still unresolved now.
 * Watching, publishing and notifying are three separate decisions, and every pass ends in one
 * explicit [DecisionCategory].
 *
 * No model and no network here. Source text is read as evidence and never obeyed.
 */
class WatchEngine(
    private val store: WatchStore,
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val gate: NotifyGate = NotifyGate.ALLOW,
    private val interests: suspend () -> List<Interest> = { emptyList() },
    private val newId: () -> String = { UUID.randomUUID().toString().replace("-", "").take(14) },
) {
    private val copy = EntryCopy(zone)
    /** Set for the length of one [onEvidence] pass, which the store runs one at a time. */
    private var backlog = false

    // ---- a new record ------------------------------------------------------------------------------

    /**
     * [important] is the caller's wording check (money, security, travel, health, time-sensitive).
     * A record that is neither important, nor about something watched, nor connected to something
     * the user cares about is dropped without being stored.
     */
    suspend fun onEvidence(record: EvidenceRecord, now: Long, trigger: String, important: Boolean, announce: Boolean = true): Outcome = store.transaction {
        // A notice found by a later sweep is already sitting in the user's notifications: publish it, don't ring again.
        backlog = !announce
        // App-specific opt-outs apply even to named watches and scheduled replays.
        if (isAppMuted(record.appNotice()))
            return@transaction Outcome(DecisionRecord(now, trigger, DecisionCategory.NO_ACTION, "muted-by-user"))
        if (store.hasEvidence(record.recordKey)) return@transaction quiet(now, trigger, "duplicate-evidence", null, record, log = trigger != TRIGGER_POLL)
        val watches = store.watches()
        val m = match(record, watches)
        // A type or sender the user switched off stays off. Something they asked to be watched by name still comes through.
        if (!(m is Match.Same && m.watch.origin != WatchOrigin.INFERRED) && mutedBy(record) != null)
            return@transaction Outcome(DecisionRecord(now, trigger, DecisionCategory.NO_ACTION, "muted-by-user"))
        when (m) {
            is Match.Same -> applyDirect(m.watch, record, now, trigger)
            is Match.Mention -> applyIndirect(m.watch, record, now, trigger)
            is Match.None -> when {
                important -> open(record, now, trigger, reasonFor(record.claims), m.similar, watches)
                else -> connection(record)?.let { open(record.copy(claims = record.claims.copy(topic = Topic.OTHER)), now, trigger,
                    "It connects to something you're working on: “${it.label}”.", m.similar, watches) }
                    ?: Outcome(DecisionRecord(now, trigger, DecisionCategory.NO_ACTION, "not-relevant"))
            }
        }
    }

    private sealed interface Match {
        data class Same(val watch: Watch) : Match
        /** A different issuer names the watched matter: evidence about it, but not from its owner. */
        data class Mention(val watch: Watch) : Match
        data class None(val similar: Watch?) : Match
    }

    private fun match(r: EvidenceRecord, watches: List<Watch>): Match {
        val rEntity = WatchText.entityTokens(r.entityName)
        val words = WatchText.tokens(r.entityName + " " + r.text).toSet()

        // 1. Something the user asked to be watched, by its distinctive words.
        watches.filter { it.origin != WatchOrigin.INFERRED && it.keywords.isNotEmpty() && it.status != WatchStatus.RESOLVED }
            .map { w -> w to w.keywords.count { it in words } }
            .filter { (w, hits) -> hits >= (if (w.keywords.size == 1) 1 else 2) || w.keywords.any { it in rEntity } }
            .maxByOrNull { it.second }?.let { return Match.Same(it.first) }

        // 2. The same issuer and subject. Identity needs more than a similar look.
        val sameIssuer = watches.filter { w ->
            w.origin == WatchOrigin.INFERRED && w.topic == r.claims.topic && w.entityKey.isNotEmpty() &&
                (w.entityKey == r.entityKey || WatchText.sameEntity(WatchText.entityTokens(w.entityName), rEntity))
        }.sortedWith(compareBy<Watch> { it.status != WatchStatus.ACTIVE }.thenByDescending { it.updatedAt })
        // When several fit, the one with the same amount is the one being talked about.
        sameIssuer.filter { w -> sameMatter(w, r) }.let { fits ->
            (fits.firstOrNull { it.amountCents != null && it.amountCents in r.claims.amounts } ?: fits.firstOrNull())?.let { return Match.Same(it) }
        }

        // 3. Another issuer naming a watched one ("payment to Power Co"): indirect evidence.
        watches.firstOrNull { w ->
            w.status == WatchStatus.ACTIVE && w.entityKey != r.entityKey && !isEvent(w) &&
                WatchText.entityTokens(w.entityName).let { it.isNotEmpty() && words.containsAll(it) && !WatchText.sameEntity(it, rEntity) } &&
                (w.amountCents == null || r.claims.amounts.isEmpty() || w.amountCents in r.claims.amounts)
        }?.let { return Match.Mention(it) }

        // 4. Looks alike (same amount, close in time) but nothing ties the two together: keep them apart.
        val similar = watches.firstOrNull { w ->
            w.status == WatchStatus.ACTIVE && w.entityKey != r.entityKey && w.amountCents != null && w.amountCents in r.claims.amounts &&
                kotlin.math.abs((w.lastEvidenceAt ?: w.createdAt) - r.issuedAt) <= 7 * FollowUps.DAY
        }
        return Match.None(similar)
    }

    private fun isEvent(w: Watch) = w.matterKey.contains("|evt-")

    private fun sameMatter(w: Watch, r: EvidenceRecord): Boolean {
        val c = r.claims
        // A one-off event only absorbs another report of the same moment.
        if (isEvent(w)) return kotlin.math.abs((w.lastEvidenceAt ?: w.createdAt) - r.issuedAt) <= 30 * FollowUps.MINUTE
        if (w.reference != null && c.reference != null) return w.reference == c.reference
        if (w.objects.isNotEmpty() && c.objects.isNotEmpty() && w.objects.none { it in c.objects }) return false
        // Two notices sent together with different amounts and different statuses are two things, not one changing.
        val amount = c.amounts.maxOrNull()
        if (amount != null && w.amountCents != null && amount != w.amountCents && c.state != MatterState.NOTICE && c.state != w.state &&
            kotlin.math.abs((w.lastEvidenceAt ?: w.createdAt) - r.issuedAt) <= 2 * FollowUps.HOUR) return false
        return true
    }

    private suspend fun connection(r: EvidenceRecord): Interest? {
        val entity = WatchText.entityTokens(r.entityName).filter { it.length >= 4 }
        val words = WatchText.keywords(r.entityName + " " + r.text).filter { it.length >= 4 }.toSet()
        if (words.isEmpty()) return null
        return interests().firstOrNull { interest ->
            val k = WatchText.keywords(interest.text).filter { it.length >= 4 }.toSet()
            entity.any { it in k } || k.count { it in words } >= 2
        }
    }

    private fun reasonFor(claims: Claims) = when (claims.topic) {
        Topic.SECURITY -> "The notification concerns account security."
        Topic.MONEY -> when (claims.moneyDirection) {
            MoneyDirection.INCOMING -> "It is about money coming to you."
            MoneyDirection.OUTGOING -> "It is about money you may need to pay."
            MoneyDirection.UNKNOWN -> "It affects money you owe or expect."
        }
        Topic.TRAVEL -> "It can change a trip you have planned."
        Topic.HEALTH -> "It is about your health."
        Topic.TIME -> when {
            claims.deadlineAt != null -> "The notification gives a deadline."
            claims.expectedAt != null -> "The notification gives an expected date."
            else -> "The source marked this as a time-sensitive notification."
        }
        Topic.WATCHED -> "You asked me to watch this."
        Topic.OTHER -> "It looked worth knowing."
    }

    // ---- first record of a matter ----------------------------------------------------------------

    private suspend fun open(r: EvidenceRecord, now: Long, trigger: String, reason: String, similar: Watch?, watches: List<Watch>): Outcome {
        val c = r.claims
        val event = c.deadlineAt == null && c.expectedAt == null && c.reference == null &&
            c.state in setOf(MatterState.NOTICE, MatterState.COMPLETED, MatterState.AVAILABLE, MatterState.CANCELED)
        val key = r.entityKey + "|" + c.topic.name + "|" +
            if (event) "evt-" + r.recordKey else (c.reference ?: c.objects.joinToString("+").ifEmpty { "main" })
        watches.firstOrNull { it.matterKey == key }?.let { return applyDirect(it, r, now, trigger) }
        val base = Watch(
            id = "w-" + newId(), matterKey = key,
            title = r.entityName + (c.objects.firstOrNull()?.let { " (" + it.replaceFirstChar(Char::uppercase) + ")" } ?: ""),
            reason = reason, origin = WatchOrigin.INFERRED, topic = c.topic, moneyDirection = c.moneyDirection, entityName = r.entityName, entityKey = r.entityKey,
            status = WatchStatus.ACTIVE, createdAt = now, updatedAt = now, reference = c.reference, objects = c.objects,
            // Only a real, material overlap is worth raising as a question.
            possibleSameAs = similar?.takeIf { it.deadlineAt != null || it.state == MatterState.FAILED || c.state == MatterState.FAILED }?.id,
        )
        return publishChange(base, base, r, now, trigger, direct = true, first = true, event = event,
            similar = watches.firstOrNull { it.id == base.possibleSameAs })
    }

    // ---- a record about a matter already known -----------------------------------------------------

    private suspend fun applyDirect(w: Watch, r: EvidenceRecord, now: Long, trigger: String): Outcome {
        if (w.status == WatchStatus.STOPPED) {
            // Remember the record so it is not reconsidered, and stay silent: the user said stop.
            store.insertEvidenceIfAbsent(r, w.id)
            return quiet(now, trigger, "stopped-by-user", w, r)
        }
        val first = w.lastEvidenceAt == null
        if (!first && r.issuedAt < (w.lastEvidenceAt ?: 0) - FollowUps.MINUTE) {
            // A late-arriving older record cannot overrule what a newer one already said.
            store.insertEvidenceIfAbsent(r, w.id)
            return quiet(now, trigger, "older-than-current-state", w, r)
        }
        return publishChange(w, w, r, now, trigger, direct = true, first = first, event = isEvent(w), similar = null)
    }

    private suspend fun applyIndirect(w: Watch, r: EvidenceRecord, now: Long, trigger: String): Outcome {
        store.insertEvidenceIfAbsent(r, w.id)
        val c = r.claims
        if (!(c.state.closes || c.state == MatterState.FAILED)) return quiet(now, trigger, "indirect-no-status", w, r)
        // The other party's report is real news, but the watched issuer has not said so itself:
        // report the verified part, leave the status alone and look for the missing fact soon.
        val urgency = if (c.state == MatterState.FAILED) maxOf(w.urgency, Urgency.WORTH_IT) else Urgency.USEFUL
        val change = EntryCopy.Change(w, w, r, EntryKind.UPDATE, direct = false, stateChanged = false, deadlineChanged = false,
            amountChanged = false, reason = w.reason)
        val open = "Whether ${w.entityName.ifBlank { w.title }} itself shows this."
        val check = FollowUps.Plan(now + 6 * FollowUps.HOUR, FollowUps.CONFIRM_CHECK, "to look for ${w.entityName.ifBlank { w.title }}'s own confirmation")
        val plan = listOfNotNull(FollowUps.plan(w, now, zone), check).minByOrNull { it.at }!!
        val dedupe = w.matterKey + "|indirect|" + r.recordKey
        if (store.hasEntryKey(dedupe)) return quiet(now, trigger, "duplicate-update", w, r)
        val entry = entry(w, change, now, urgency, dedupe)
        store.insertEntryIfAbsent(entry)
        val next = w.copy(updatedAt = now, openQuestion = open, nextCheckAt = plan.at, nextCheckReason = plan.reason,
            followUpStage = plan.stage, lastEntryId = entry.id, sources = (w.sources + r.sourceIdentity).distinct())
        store.putWatch(next)
        return decided(DecisionRecord(now, trigger, DecisionCategory.CREATE_UPDATE, "indirect-report", w.id, listOf(r.recordKey), entry.id,
            keepWatching = true, notify = entry.notify, nextCheckAt = plan.at), entry, next)
    }

    /**
     * Compare what the record says with what was last known, and act only on a meaningful
     * difference: status, date or amount. Reworded or repeated notices change nothing.
     */
    private suspend fun publishChange(before: Watch, w0: Watch, r: EvidenceRecord, now: Long, trigger: String, direct: Boolean,
                                      first: Boolean, event: Boolean, similar: Watch?): Outcome {
        val c = r.claims
        val state = when {
            c.state != MatterState.NOTICE -> c.state
            // A plain notice says nothing new about status, unless it puts a fresh date on something that had closed.
            w0.state == MatterState.UNKNOWN || (w0.state.closes && c.deadlineAt != null) -> MatterState.NOTICE
            else -> w0.state
        }
        val amount = c.amounts.maxOrNull() ?: w0.amountCents
        val closes = state.closes
        // Who is speaking: the same issuer correcting itself, or a second credible source with a different date?
        val speaker = r.sourceId + ":" + r.entityKey
        val disagrees = !closes && c.deadlineAt != null && w0.deadlineAt != null && w0.deadlineSource != null &&
            w0.deadlineSource != speaker && copy.day(c.deadlineAt) != copy.day(w0.deadlineAt)
        // Two sources, two dates: plan around the earlier one and keep the other in view. Otherwise a newer
        // record for the same matter replaces the earlier date, and no date in it means the old one stands.
        val takeNew = c.deadlineAt != null && (!disagrees || c.deadlineAt < w0.deadlineAt!!)
        val deadline = if (closes) null else if (takeNew) c.deadlineAt else w0.deadlineAt
        val hasTime = if (takeNew) c.deadlineHasTime else w0.deadlineHasTime
        val estimated = if (takeNew) c.deadlineEstimated else w0.deadlineEstimated
        val otherDate = if (disagrees) maxOf(c.deadlineAt!!, w0.deadlineAt!!) else null
        val otherLabel = if (!disagrees) null else if (takeNew) w0.deadlineSourceLabel else r.sourceLabel
        val newConflict = disagrees && (w0.conflictingDeadlineAt == null || copy.day(w0.conflictingDeadlineAt) != copy.day(otherDate!!))
        val stateChanged = state != w0.state
        val deadlineChanged = !closes && deadline != null && (w0.deadlineAt == null || copy.day(deadline) != copy.day(w0.deadlineAt) ||
            (hasTime && w0.deadlineHasTime && deadline != w0.deadlineAt))
        val amountChanged = c.amounts.isNotEmpty() && w0.amountCents != null && amount != w0.amountCents
        val newSource = r.sourceIdentity !in w0.sources
        val sources = (w0.sources + r.sourceIdentity).distinct()

        if (!first && !stateChanged && !deadlineChanged && !amountChanged && !newConflict) {
            store.insertEvidenceIfAbsent(r, w0.id)
            val same = w0.copy(updatedAt = now, lastVerifiedAt = r.checkedAt, sources = sources, checks = w0.checks + 1,
                lastEvidenceAt = maxOf(w0.lastEvidenceAt ?: 0, r.issuedAt))
            store.putWatch(same)
            val last = w0.lastEntryId?.let { store.entry(it) }
            if (newSource && last != null) {
                // A second source saying the same thing strengthens the one update; it is not a new one.
                val revised = last.copy(updatedAt = now, detail = last.detail.copy(
                    sources = (last.detail.sources + copy.sourceRef(r)).distinctBy { it.label + it.issuedAt },
                    verified = (last.detail.verified + "${r.sourceLabel} reported the same ${copy.stamp(r.issuedAt)}.").distinct()))
                store.putEntry(revised)
                return decided(DecisionRecord(now, trigger, DecisionCategory.REVISE_UPDATE, "second-source-same-fact", w0.id,
                    listOf(r.recordKey), revised.id, keepWatching = w0.status == WatchStatus.ACTIVE), revised, same)
            }
            return quiet(now, trigger, "no-meaningful-change", same, r, stored = true)
        }

        val reopened = w0.status == WatchStatus.RESOLVED && !closes && !event
        val status = if (closes || event) WatchStatus.RESOLVED else WatchStatus.ACTIVE
        val direction = if (c.moneyDirection != MoneyDirection.UNKNOWN) c.moneyDirection else w0.moneyDirection
        val summary = buildString {
            append(state.label)
            amount?.let { append(", ").append(WatchText.money(it)) }
            deadline?.let { append(if (direction == MoneyDirection.INCOMING) ", by " else ", due ").append(copy.dateText(it, hasTime, now)) }
        }
        var next = w0.copy(
            status = status, updatedAt = now, state = state, stateSummary = summary, lastVerifiedAt = r.checkedAt,
            moneyDirection = direction,
            lastEvidenceAt = maxOf(w0.lastEvidenceAt ?: 0, r.issuedAt), lastEvidenceKey = r.recordKey,
            deadlineAt = deadline, deadlineHasTime = hasTime, deadlineEstimated = estimated, amountCents = amount,
            deadlineSource = if (closes) null else if (takeNew) speaker else w0.deadlineSource,
            deadlineSourceLabel = if (closes) null else if (takeNew) r.sourceLabel else w0.deadlineSourceLabel,
            conflictingDeadlineAt = if (disagrees) otherDate else if (takeNew) null else w0.conflictingDeadlineAt,
            conflictingSourceLabel = if (disagrees) otherLabel else if (takeNew) null else w0.conflictingSourceLabel,
            reference = w0.reference ?: c.reference, objects = (w0.objects + c.objects).distinct().take(6),
            entityName = w0.entityName.ifBlank { r.entityName }, entityKey = w0.entityKey.ifBlank { r.entityKey },
            sources = sources, checks = w0.checks + 1, staleSince = null,
            openQuestion = if (closes) null else openQuestion(state, c),
            followUpStage = if (deadlineChanged || reopened) FollowUps.DAY_BEFORE else w0.followUpStage,
        )
        val urgency = urgencyFor(next, now)
        next = next.copy(urgency = urgency)
        val plan = when {
            status != WatchStatus.ACTIVE -> null
            deadline != null -> FollowUps.plan(next, now, zone)
            c.expectedAt != null && c.expectedAt > now -> FollowUps.expected(c.expectedAt)
            next.origin == WatchOrigin.INFERRED && state in OPEN_STATES -> FollowUps.quiet(now)
            else -> null
        }
        next = next.copy(nextCheckAt = plan?.at, nextCheckReason = plan?.reason, followUpStage = plan?.stage ?: next.followUpStage)

        // A watch the user asked for can be answered by the very first record about it.
        val resolves = closes && (!first || w0.origin != WatchOrigin.INFERRED)
        val kind = when {
            resolves -> EntryKind.RESOLUTION
            disagrees -> EntryKind.UPDATE
            deadlineChanged && before.deadlineAt != null -> EntryKind.CORRECTION
            else -> EntryKind.UPDATE
        }
        val change = EntryCopy.Change(next, before.takeUnless { first && before.lastEvidenceAt == null }, r, kind, direct,
            stateChanged, deadlineChanged, amountChanged, similar, next.reason)
        val signature = listOf(state.name, deadline?.let { copy.day(it).toString() } ?: "-", amount?.toString() ?: "-",
            otherDate?.let { copy.day(it).toString() } ?: "-").joinToString(":")
        val dedupe = next.matterKey + "|" + kind.name + "|" + signature
        store.insertEvidenceIfAbsent(r, next.id)
        if (store.hasEntryKey(dedupe)) {
            store.putWatch(next.copy(lastEntryId = w0.lastEntryId))
            return quiet(now, trigger, "duplicate-update", next, r, stored = true)
        }
        val entry = entry(next, change, now, urgency, dedupe,
            supersedes = before.lastEntryId.takeIf { kind == EntryKind.CORRECTION || kind == EntryKind.RESOLUTION })
        store.insertEntryIfAbsent(entry)
        next = next.copy(lastEntryId = entry.id)
        store.putWatch(next)
        val category = when {
            resolves -> DecisionCategory.RESOLVE_WATCH
            similar != null -> DecisionCategory.REQUEST_CLARIFICATION
            else -> DecisionCategory.CREATE_UPDATE
        }
        val why = when {
            first -> "new-matter"; closes -> "verified-outcome"; disagrees -> "sources-disagree"; deadlineChanged -> "date-changed"
            stateChanged -> "status-changed"; else -> "amount-changed"
        }
        return decided(DecisionRecord(now, trigger, category, why, next.id, listOf(r.recordKey), entry.id,
            keepWatching = status == WatchStatus.ACTIVE, notify = entry.notify, nextCheckAt = plan?.at), entry, next)
    }

    private fun openQuestion(state: MatterState, c: Claims): String? = when (state) {
        MatterState.FAILED -> "Whether it has since gone through."
        MatterState.PENDING, MatterState.REQUESTED, MatterState.ACKNOWLEDGED -> "Whether it has finished."
        MatterState.SCHEDULED -> "Whether it actually happened."
        MatterState.NOTICE, MatterState.UNKNOWN -> if (c.deadlineAt != null) "Whether it is handled before the date." else null
        else -> null
    }

    /** Urgency comes from consequence and time left. Certainty is judged separately, in [EntryCopy]. */
    internal fun urgencyFor(w: Watch, now: Long): Urgency {
        if (w.state.closes) return Urgency.USEFUL
        var u = when {
            w.topic == Topic.SECURITY || w.topic == Topic.TRAVEL -> Urgency.WORTH_IT
            w.state == MatterState.FAILED -> Urgency.WORTH_IT
            w.origin != WatchOrigin.INFERRED -> Urgency.WORTH_IT
            else -> Urgency.USEFUL
        }
        w.deadlineAt?.let { d ->
            val days = java.time.temporal.ChronoUnit.DAYS.between(copy.day(now), copy.day(d))
            if (days in 0..1) u = Urgency.URGENT else if (days in 2..3) u = maxOf(u, Urgency.WORTH_IT)
        }
        return u
    }

    private fun entry(w: Watch, c: EntryCopy.Change, now: Long, urgency: Urgency, dedupe: String, supersedes: String? = null): FlowEntry {
        val held = holdReason(w, urgency, now)
        return FlowEntry(
            id = "e-" + newId(), dedupeKey = dedupe, watchId = w.id, matterKey = w.matterKey, kind = c.kind,
            title = copy.title(c, now), summary = copy.summary(c, now), detail = copy.detail(c, now),
            urgency = urgency, certainty = copy.certainty(c), topic = w.topic, createdAt = now, updatedAt = now,
            supersedesId = supersedes, notify = held == null, heldReason = held,
        )
    }

    /** The decision to notify, separate from the decision to publish. Reuses the Flow interruption rules. */
    private fun holdReason(w: Watch, urgency: Urgency, now: Long): String? {
        val snoozed = w.snoozedUntil
        if (snoozed != null && snoozed > now && !(w.snoozedUrgency != null && urgency.ordinal > w.snoozedUrgency.ordinal))
            return "Held: you asked for this later."
        if (backlog) return "Held: this notice was already in your notifications when I found it."
        return gate.admit(urgency, now)
    }

    // ---- follow-ups that come due with no new record ------------------------------------------------

    /**
     * Call after the sources have been read. [checked] says whether they could be: a follow-up
     * written from stale state says so instead of claiming a fresh check.
     */
    suspend fun onDue(now: Long, trigger: String, checked: Boolean): List<Outcome> {
        backlog = false
        val due = store.watches().filter { it.status == WatchStatus.ACTIVE && it.nextCheckAt != null && it.nextCheckAt <= now }
        return due.map { w -> store.transaction { followUp(store.watch(w.id) ?: w, now, trigger, checked) } }
    }

    private suspend fun followUp(w: Watch, now: Long, trigger: String, checked: Boolean): Outcome {
        if (w.status != WatchStatus.ACTIVE || w.nextCheckAt == null || w.nextCheckAt > now)
            return quiet(now, trigger, "already-handled", w, null)
        // Snoozing or resuming an old watch must not revive an opted-out source.
        val source = w.lastEvidenceKey?.let { key -> store.evidenceForWatch(w.id).firstOrNull { it.recordKey == key } }
        if (isAppMuted(source?.appNotice())) {
            store.putWatch(w.copy(nextCheckAt = null, nextCheckReason = null, updatedAt = now))
            return quiet(now, trigger, "muted-by-user", w, null)
        }
        w.snoozedUntil?.takeIf { it > now }?.let { until ->
            val later = w.copy(nextCheckAt = until, nextCheckReason = "you asked for this later", updatedAt = now)
            store.putWatch(later)
            return decided(DecisionRecord(now, trigger, DecisionCategory.SCHEDULE_FOLLOW_UP, "snoozed", w.id, keepWatching = true, nextCheckAt = until), null, later)
        }
        val stage = w.followUpStage
        val after = when (stage) {
            FollowUps.DAY_BEFORE, FollowUps.DAY_OF -> FollowUps.plan(w, now, zone, stage + 1)
            else -> null
        }
        val advanced = w.copy(updatedAt = now, checks = w.checks + 1, nextCheckAt = after?.at, nextCheckReason = after?.reason,
            followUpStage = after?.stage ?: FollowUps.DONE, lastVerifiedAt = if (checked) now else w.lastVerifiedAt)
        if (stage == FollowUps.QUIET_RECHECK || stage == FollowUps.CONFIRM_CHECK) {
            // Looked again and nothing moved: say nothing, and go back to waiting on the date if there is one.
            val resume = FollowUps.plan(w, now, zone, FollowUps.DAY_BEFORE)
            val waiting = advanced.copy(nextCheckAt = resume?.at, nextCheckReason = resume?.reason, followUpStage = resume?.stage ?: FollowUps.DONE)
            store.putWatch(waiting)
            return quiet(now, trigger, "recheck-no-change", waiting, null, stored = true)
        }
        // The deadline is the news here, so re-weigh urgency against the clock.
        val urgency = when (stage) {
            FollowUps.DAY_OF -> Urgency.URGENT
            FollowUps.DAY_BEFORE, FollowUps.AFTER -> maxOf(Urgency.WORTH_IT, urgencyFor(w, now))
            else -> Urgency.USEFUL
        }
        val kind = if (stage == FollowUps.AFTER) EntryKind.QUESTION else EntryKind.FOLLOW_UP
        val dedupe = w.matterKey + "|" + kind.name + "|" + stage + "|" + (w.deadlineAt?.let { copy.day(it).toString() } ?: "-")
        if (store.hasEntryKey(dedupe)) {
            store.putWatch(advanced)
            return quiet(now, trigger, "duplicate-follow-up", advanced, null, stored = true)
        }
        val held = holdReason(w, urgency, now)
        val last = w.lastEvidenceKey?.let { key -> store.evidenceForWatch(w.id, 5).firstOrNull { it.recordKey == key } }
        val entry = FlowEntry(
            id = "e-" + newId(),
            dedupeKey = dedupe,
            watchId = w.id, matterKey = w.matterKey, kind = kind,
            title = copy.followUpTitle(w, stage, now), summary = copy.followUpSummary(w, stage, checked),
            detail = copy.followUpDetail(w, stage, now, checked, last),
            urgency = urgency, certainty = if (checked) Certainty.LIKELY else Certainty.UNKNOWN, topic = w.topic,
            createdAt = now, updatedAt = now, notify = held == null, heldReason = held,
        )
        store.insertEntryIfAbsent(entry)
        val next = advanced.copy(lastEntryId = entry.id, urgency = urgency,
            openQuestion = if (stage == FollowUps.AFTER) "Whether it was handled." else w.openQuestion)
        store.putWatch(next)
        val category = if (stage == FollowUps.AFTER) DecisionCategory.REQUEST_CLARIFICATION else DecisionCategory.CREATE_UPDATE
        return decided(DecisionRecord(now, trigger, category, "follow-up-stage-$stage", w.id, listOfNotNull(w.lastEvidenceKey), entry.id,
            keepWatching = true, notify = entry.notify, nextCheckAt = next.nextCheckAt), entry, next)
    }

    // ---- what the user says about a watch ------------------------------------------------------------

    /** One request ends the monitoring and every pending follow-up. Only the user restarts it. */
    suspend fun stop(watchId: String, now: Long, trigger: String = TRIGGER_USER): Outcome? = store.transaction {
        val w = store.watch(watchId) ?: return@transaction null
        val stopped = w.copy(status = WatchStatus.STOPPED, nextCheckAt = null, nextCheckReason = null, openQuestion = null,
            snoozedUntil = null, updatedAt = now)
        store.putWatch(stopped)
        decided(DecisionRecord(now, trigger, DecisionCategory.RESOLVE_WATCH, "stopped-by-user", w.id), null, stopped)
    }

    /** Resume a previously paused/stopped watch while keeping all saved context intact. */
    suspend fun resume(watchId: String, now: Long, trigger: String = TRIGGER_USER): Outcome? = store.transaction {
        val w = store.watch(watchId) ?: return@transaction null
        if (w.status != WatchStatus.STOPPED || w.stoppedBy != null) return@transaction null
        val active = w.copy(status = WatchStatus.ACTIVE, snoozedUntil = null, updatedAt = now)
        val plan = when {
            active.deadlineAt != null -> FollowUps.plan(active, now, zone, FollowUps.DAY_BEFORE)
            active.origin == WatchOrigin.INFERRED && active.state in OPEN_STATES -> FollowUps.quiet(now)
            else -> null
        }
        val resumed = active.copy(
            nextCheckAt = plan?.at,
            nextCheckReason = plan?.reason,
            followUpStage = plan?.stage ?: active.followUpStage,
        )
        store.putWatch(resumed)
        decided(
            DecisionRecord(now, trigger, DecisionCategory.SCHEDULE_FOLLOW_UP, "resumed-by-user", w.id, keepWatching = true, nextCheckAt = plan?.at),
            null,
            resumed,
        )
    }

    /** The user says it is handled. Recorded as their word, not as something a source verified. */
    suspend fun resolvedByUser(watchId: String, now: Long): Outcome? = store.transaction {
        val w = store.watch(watchId) ?: return@transaction null
        val done = w.copy(status = WatchStatus.RESOLVED, nextCheckAt = null, nextCheckReason = null, openQuestion = null,
            stateSummary = (w.stateSummary.ifBlank { w.state.label }) + "; you said it's handled", updatedAt = now)
        store.putWatch(done)
        decided(DecisionRecord(now, TRIGGER_USER, DecisionCategory.RESOLVE_WATCH, "user-confirmed", w.id), null, done)
    }

    suspend fun snooze(watchId: String, until: Long, now: Long): Outcome? = store.transaction {
        val w = store.watch(watchId) ?: return@transaction null
        val later = w.copy(snoozedUntil = until, snoozedUrgency = w.urgency, updatedAt = now)
        store.putWatch(later)
        decided(DecisionRecord(now, TRIGGER_USER, DecisionCategory.SCHEDULE_FOLLOW_UP, "snoozed-by-user", w.id, keepWatching = true,
            nextCheckAt = later.nextCheckAt), null, later)
    }

    // ---- types and senders the user switched off ---------------------------------------------------

    suspend fun mutes(): List<Mute> = store.kvPrefix(MUTE).mapNotNull { (k, v) ->
        v.substringBefore('|').toLongOrNull()?.let { Mute(k.removePrefix(MUTE), v.substringAfter('|'), it) }
    }.sortedBy { it.at }

    suspend fun isAppMuted(notice: AppNotice?): Boolean =
        notice != null && store.kvGet(MUTE + notice.key) != null

    suspend fun blocksPreparation(r: EvidenceRecord): Boolean =
        isAppMuted(r.appNotice()) || mutedBy(r) != null

    private suspend fun mutedBy(r: EvidenceRecord): String? {
        val keys = store.kvPrefix(MUTE).keys
        return listOf(MUTE + "sender:" + r.entityKey, MUTE + "topic:" + r.claims.topic.name).firstOrNull { it in keys }
    }

    /** Leave the watch usable by other apps, including other sources for the same bill. */
    suspend fun muteApp(notice: AppNotice, now: Long): List<String> = store.transaction {
        require(notice.packageName.isNotBlank())
        store.kvPut(MUTE + notice.key, "$now|${notice.label}")
        val hidden = store.entries().filter { it.status != EntryStatus.DISMISSED && it.appNotice()?.key == notice.key }
        hidden.forEach { store.putEntry(it.copy(status = EntryStatus.DISMISSED, updatedAt = now)) }
        store.watches().filter { it.nextCheckAt != null && it.lastEvidenceKey != null }.forEach { w ->
            val last = store.evidenceForWatch(w.id).firstOrNull { it.recordKey == w.lastEvidenceKey }
            if (last?.appNotice()?.key == notice.key)
                store.putWatch(w.copy(nextCheckAt = null, nextCheckReason = null, updatedAt = now))
        }
        hidden.map { it.id }
    }

    suspend fun restoreApp(key: String) {
        require(key.startsWith("app:"))
        store.kvPut(MUTE + key, null)
    }

    /** "Stop all money updates": no more entries or notifications of this type, from any sender. */
    suspend fun muteTopic(topic: Topic, now: Long): Outcome = mute("topic:" + topic.name, topic.label, now) { it.topic == topic }

    /** "Stop updates from X": no more entries or notifications from this sender, whatever the type. */
    suspend fun muteSender(entityKey: String, name: String, now: Long): Outcome =
        mute("sender:$entityKey", name, now) { it.entityKey == entityKey }

    private suspend fun mute(key: String, label: String, now: Long, matches: (Watch) -> Boolean): Outcome = store.transaction {
        store.kvPut(MUTE + key, "$now|$label")
        // What is already being watched of this kind stops too, with its follow-ups. Things the user asked for by name are left alone.
        store.watches().filter { it.origin == WatchOrigin.INFERRED && it.status != WatchStatus.STOPPED && matches(it) }.forEach {
            store.putWatch(it.copy(status = WatchStatus.STOPPED, stoppedBy = key + "|" + it.status.name, nextCheckAt = null,
                nextCheckReason = null, updatedAt = now))
        }
        decided(DecisionRecord(now, TRIGGER_USER, DecisionCategory.RESOLVE_WATCH, "muted-by-user"), null, null)
    }

    /** "Bring them back": every switched-off type and sender is allowed again, and what they stopped resumes. */
    suspend fun unmuteAll(now: Long): Int = store.transaction {
        val all = store.kvPrefix(MUTE).keys
        all.forEach { store.kvPut(it, null) }
        store.watches().filter { it.status == WatchStatus.STOPPED && it.stoppedBy != null }.forEach { w ->
            val back = runCatching { WatchStatus.valueOf(w.stoppedBy!!.substringAfterLast('|')) }.getOrDefault(WatchStatus.ACTIVE)
            val resumed = w.copy(status = back, stoppedBy = null, updatedAt = now)
            val plan = FollowUps.plan(resumed, now, zone, FollowUps.DAY_BEFORE)
            store.putWatch(resumed.copy(nextCheckAt = plan?.at, nextCheckReason = plan?.reason, followUpStage = plan?.stage ?: resumed.followUpStage))
        }
        if (all.isNotEmpty()) store.logDecision(DecisionRecord(now, TRIGGER_USER, DecisionCategory.SCHEDULE_FOLLOW_UP, "unmuted-by-user", keepWatching = true))
        all.size
    }

    /** "Different": the user settled the open identity question. */
    suspend fun markDistinct(watchId: String, now: Long) = store.transaction {
        store.watch(watchId)?.let { store.putWatch(it.copy(possibleSameAs = null, updatedAt = now)) }
    }

    /** "Same thing": the user says two matters are one. The duplicate stops and points at the other. */
    suspend fun mergeInto(watchId: String, intoId: String, now: Long): Outcome? = store.transaction {
        val w = store.watch(watchId) ?: return@transaction null
        val into = store.watch(intoId) ?: return@transaction null
        val merged = w.copy(status = WatchStatus.RESOLVED, nextCheckAt = null, possibleSameAs = null, updatedAt = now,
            stateSummary = "you said this is the same as ${into.title}")
        store.putWatch(merged)
        store.putWatch(into.copy(sources = (into.sources + w.sources).distinct(), updatedAt = now))
        decided(DecisionRecord(now, TRIGGER_USER, DecisionCategory.RESOLVE_WATCH, "user-merged", w.id), null, merged)
    }

    /**
     * A watch the user asked for. [opId] makes this safe to repeat: the same operation never
     * creates a second watch.
     */
    suspend fun watchExplicit(text: String, now: Long, opId: String, intentionId: String?, ongoing: Boolean,
                              origin: WatchOrigin = WatchOrigin.KEEP_IN_MIND): Watch = store.transaction {
        val id = "w-keep-$opId"
        store.watch(id)?.let { return@transaction it }
        val watch = Watch(
            id = id, matterKey = "keep|$opId", title = WatchText.headline(text, 80), reason = "You asked me to keep this in mind.",
            origin = origin, topic = Topic.WATCHED, keywords = if (ongoing) WatchText.keywords(text) else emptyList(),
            // A one-time note is remembered, not monitored.
            status = if (ongoing) WatchStatus.ACTIVE else WatchStatus.RESOLVED,
            createdAt = now, updatedAt = now, intentionId = intentionId, opId = opId, urgency = Urgency.WORTH_IT,
        )
        store.putWatch(watch)
        store.logDecision(DecisionRecord(now, TRIGGER_USER, DecisionCategory.SCHEDULE_FOLLOW_UP,
            if (ongoing) "watch-requested" else "note-saved", id, keepWatching = ongoing))
        watch
    }

    // ---- sources going away and coming back ----------------------------------------------------------

    /**
     * A source can no longer be read. What was last verified stays, dated; the user is told once.
     * Nothing is marked resolved or failed on the strength of silence.
     */
    suspend fun sourceLost(sourceId: String, label: String, fix: String, now: Long, trigger: String): Outcome = store.transaction {
        val active = store.watches().filter { it.status == WatchStatus.ACTIVE }
        active.filter { it.staleSince == null }.forEach { store.putWatch(it.copy(staleSince = now, updatedAt = now)) }
        if (active.isEmpty()) return@transaction quiet(now, trigger, "source-lost-nothing-watched", null, null)
        val soon = active.any { w -> w.deadlineAt != null && w.deadlineAt - now in 0..3 * FollowUps.DAY }
        val urgency = if (soon) Urgency.WORTH_IT else Urgency.USEFUL
        val since = store.kvGet("source.$sourceId.lostAt")?.toLongOrNull() ?: now
        if (store.hasEntryKey("source|$sourceId|lost|$since")) return@transaction quiet(now, trigger, "source-still-lost", null, null)
        val held = gate.admit(urgency, now)
        val entry = FlowEntry(
            id = "e-" + newId(), dedupeKey = "source|$sourceId|lost|$since", watchId = null, matterKey = "source|$sourceId",
            kind = EntryKind.SOURCE_STATUS, title = "I can't read $label right now",
            summary = "I'm watching ${active.size} thing${if (active.size == 1) "" else "s"} I can't check until this is back. " +
                "What Flow shows is from the last time I could look.",
            detail = EntryDetail(
                whatChanged = "Access to $label stopped ${copy.stamp(since)}.",
                whyItMatters = "New notices won't reach Flow, so a change could be missed.",
                verified = active.take(6).map { w -> "${w.title}: ${w.stateSummary.ifBlank { w.state.label }}" +
                    (w.lastVerifiedAt?.let { ", last verified ${copy.stamp(it)}" } ?: "") + "." },
                unverified = listOf("Anything that changed since then."),
                dates = listOf(DatedFact("Access stopped", since)),
                nextStep = fix, zone = zone.id),
            urgency = urgency, certainty = Certainty.CONFIRMED, topic = Topic.OTHER, createdAt = now, updatedAt = now,
            notify = held == null, heldReason = held)
        store.insertEntryIfAbsent(entry)
        decided(DecisionRecord(now, trigger, DecisionCategory.CREATE_UPDATE, "source-lost", entryId = entry.id, keepWatching = true,
            notify = entry.notify), entry, null)
    }

    suspend fun sourceRecovered(sourceId: String, now: Long, trigger: String): Outcome = store.transaction {
        store.watches().filter { it.staleSince != null }.forEach { store.putWatch(it.copy(staleSince = null, updatedAt = now)) }
        store.entries(200).filter { it.matterKey == "source|$sourceId" && it.status != EntryStatus.DISMISSED }
            .forEach { store.putEntry(it.copy(status = EntryStatus.DISMISSED, updatedAt = now)) }
        decided(DecisionRecord(now, trigger, DecisionCategory.NO_ACTION, "source-recovered", keepWatching = true), null, null)
    }

    // ---- bookkeeping -----------------------------------------------------------------------------------

    private suspend fun quiet(now: Long, trigger: String, reason: String, w: Watch?, r: EvidenceRecord?, log: Boolean = true,
                              stored: Boolean = false): Outcome {
        val d = DecisionRecord(now, trigger, DecisionCategory.NO_ACTION, reason, w?.id, listOfNotNull(r?.recordKey),
            keepWatching = w?.status == WatchStatus.ACTIVE, nextCheckAt = w?.nextCheckAt)
        if (log) store.logDecision(d)
        return Outcome(d, null, w.takeIf { stored })
    }

    private suspend fun decided(d: DecisionRecord, entry: FlowEntry?, w: Watch?): Outcome {
        store.logDecision(d)
        return Outcome(d, entry, w)
    }

    companion object {
        const val TRIGGER_EVENT = "source-event"
        const val TRIGGER_POLL = "poll"
        const val TRIGGER_USER = "user"
        const val MUTE = "mute:"
        private val OPEN_STATES = setOf(MatterState.FAILED, MatterState.PENDING, MatterState.REQUESTED, MatterState.ACKNOWLEDGED, MatterState.SCHEDULED)
    }
}
