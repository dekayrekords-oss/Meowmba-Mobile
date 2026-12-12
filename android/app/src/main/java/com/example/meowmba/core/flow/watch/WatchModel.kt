package com.example.meowmba.core.flow.watch

import com.example.meowmba.core.flow.Certainty
import com.example.meowmba.core.flow.Urgency
import kotlinx.serialization.Serializable

/**
 * Proactive Flow: what Meow is watching, what each source said, what was decided and the
 * durable update the user reads. Pure Kotlin so the whole decision path is JVM-testable.
 * Design and behaviour mapping: docs/FLOW_WATCH.md.
 *
 * Three things are kept apart on purpose:
 * - the reason to watch ([Watch.reason], set by the user or a concrete connection), and
 * - the current verified status ([Watch.state], set only by evidence), and
 * - what the user was told ([FlowEntry]).
 */

@Serializable enum class WatchOrigin { EXPLICIT, KEEP_IN_MIND, INFERRED }

/** [STOPPED]: the user said to stop. Nothing reopens it; later evidence for it stays silent. */
@Serializable enum class WatchStatus { ACTIVE, RESOLVED, STOPPED }

/**
 * What a source says happened. These are different facts and copy must not blur them:
 * a request is not an acknowledgement, a schedule is not a completion.
 */
@Serializable enum class MatterState(val label: String) {
    UNKNOWN("not confirmed"), NOTICE("notice issued"), REQUESTED("requested"), ACKNOWLEDGED("acknowledged"),
    SCHEDULED("scheduled"), PENDING("pending"), FAILED("did not go through"), COMPLETED("completed"),
    CANCELED("canceled"), AVAILABLE("publicly available");

    val closes: Boolean get() = this == COMPLETED || this == CANCELED || this == AVAILABLE
}

@Serializable enum class Topic(val label: String) {
    SECURITY("Account security"), MONEY("Money"), TRAVEL("Travel"), TIME("Time-sensitive"), HEALTH("Health"),
    WATCHED("You asked"), OTHER("For you"),
}

@Serializable enum class MoneyDirection { UNKNOWN, OUTGOING, INCOMING }

/** What one record says, limited to what its text supports. Selected by rules, never generated. */
@Serializable data class Claims(
    val state: MatterState = MatterState.NOTICE,
    /** Amounts in cents, in the order they appear. */
    val amounts: List<Long> = emptyList(),
    val deadlineAt: Long? = null,
    /** False when the source gave a date with no hour; the deadline then means "that local day". */
    val deadlineHasTime: Boolean = false,
    /** True when the date was worked out (e.g. "2-3 business days"), not stated. */
    val deadlineEstimated: Boolean = false,
    val deadlinePhrase: String? = null,
    /** When a pending or scheduled thing is expected to happen; not a deadline. */
    val expectedAt: Long? = null,
    val reference: String? = null,
    val topic: Topic = Topic.OTHER,
    val moneyDirection: MoneyDirection = MoneyDirection.UNKNOWN,
    /** The source itself says to ignore the notice if the thing is already done. */
    val disregardIfDone: Boolean = false,
    /** Distinct named things in the text (e.g. which plan or order), used to keep matters apart. */
    val objects: List<String> = emptyList(),
)

/** One record read from a source. [text] stays on the phone; logs carry only [recordKey]. */
@Serializable data class EvidenceRecord(
    /** Stable identity of the record's content, so a re-post or a retry is recognised. */
    val recordKey: String,
    /** "notification", "calendar", "user". */
    val sourceId: String,
    /** Who issued it: package plus normalised issuer. */
    val sourceIdentity: String,
    val sourceLabel: String,
    /** Display name of the issuer. */
    val entityName: String,
    val entityKey: String,
    val text: String,
    /** When the source issued or last updated the record. */
    val issuedAt: Long,
    /** When Meow read it. */
    val checkedAt: Long,
    val link: String? = null,
    val notificationKey: String? = null,
    val packageName: String? = null,
    val claims: Claims = Claims(),
    val appLabel: String? = null,
    val noticeKind: NoticeKind? = null,
)

@Serializable data class Watch(
    val id: String,
    /** Identity of the underlying matter. Unique. */
    val matterKey: String,
    /** What is being watched, as the user will read it. */
    val title: String,
    /** Why it matters to this user: their own words, or the concrete connection. */
    val reason: String,
    val origin: WatchOrigin,
    val topic: Topic,
    val moneyDirection: MoneyDirection = MoneyDirection.UNKNOWN,
    val entityName: String = "",
    val entityKey: String = "",
    /** Distinctive words for explicit watches. */
    val keywords: List<String> = emptyList(),
    val status: WatchStatus = WatchStatus.ACTIVE,
    val createdAt: Long,
    val updatedAt: Long,
    val state: MatterState = MatterState.UNKNOWN,
    val stateSummary: String = "",
    /** When a source was last read and agreed with [state]. */
    val lastVerifiedAt: Long? = null,
    /** Issue time of the newest record applied to [state]; older records never override it. */
    val lastEvidenceAt: Long? = null,
    val lastEvidenceKey: String? = null,
    val deadlineAt: Long? = null,
    val deadlineHasTime: Boolean = false,
    val deadlineEstimated: Boolean = false,
    val amountCents: Long? = null,
    /** Who stated [deadlineAt] (source kind and issuer), and how to name them. */
    val deadlineSource: String? = null,
    val deadlineSourceLabel: String? = null,
    /** A different date for the same thing from another credible source. [deadlineAt] is the earlier, safer one. */
    val conflictingDeadlineAt: Long? = null,
    val conflictingSourceLabel: String? = null,
    val reference: String? = null,
    val objects: List<String> = emptyList(),
    /** What is still unresolved, in words. */
    val openQuestion: String? = null,
    /** The persisted follow-up: when to check again and why. Null means nothing is promised. */
    val nextCheckAt: Long? = null,
    val nextCheckReason: String? = null,
    val followUpStage: Int = 0,
    val snoozedUntil: Long? = null,
    /** Urgency when the user snoozed; only something more urgent breaks through. */
    val snoozedUrgency: Urgency? = null,
    val urgency: Urgency = Urgency.USEFUL,
    /** Flow intention this watch came from (Keep in mind). */
    val intentionId: String? = null,
    /** Shared operation id with the Flow entry and the memory (Keep in mind). */
    val opId: String? = null,
    /** Source identities that reported on this matter. */
    val sources: List<String> = emptyList(),
    val lastEntryId: String? = null,
    /** Set while a source this watch depends on cannot be read. */
    val staleSince: Long? = null,
    /** Another matter this one may be the same as; the match is unproven. */
    val possibleSameAs: String? = null,
    /** Set when the user switched off this type or sender: the mute key and the status to return to. */
    val stoppedBy: String? = null,
    val checks: Int = 0,
)

@Serializable enum class EntryKind(val label: String) {
    UPDATE("Update"), CORRECTION("Correction"), FOLLOW_UP("Follow-up"), RESOLUTION("Resolved"),
    QUESTION("Check"), SOURCE_STATUS("Sources"), SAVED("Kept in mind"), ROUTINE("Routine"),
}

@Serializable enum class EntryStatus { NEW, SEEN, DISMISSED }

@Serializable data class SourceRef(
    val label: String,
    val link: String? = null,
    val issuedAt: Long? = null,
    val checkedAt: Long? = null,
    val quote: String? = null,
    val notificationKey: String? = null,
    val packageName: String? = null,
    val appLabel: String? = null,
    val noticeKind: NoticeKind? = null,
)

@Serializable data class DatedFact(val label: String, val at: Long, val hasTime: Boolean = true, val note: String? = null)

/** Everything an entry's opened details show, saved with the entry so it renders without any source. */
@Serializable data class EntryDetail(
    val whatChanged: String,
    val priorState: String? = null,
    val whyItMatters: String? = null,
    val verified: List<String> = emptyList(),
    val unverified: List<String> = emptyList(),
    val dates: List<DatedFact> = emptyList(),
    val sources: List<SourceRef> = emptyList(),
    val nextStep: String? = null,
    val nextStepLink: String? = null,
    /** Zone the dates were read in, e.g. "America/Phoenix". */
    val zone: String? = null,
    val question: String? = null,
)

@Serializable data class FlowEntry(
    val id: String,
    /** Matter + kind + meaningful state. Unique, so retries and overlapping runs publish once. */
    val dedupeKey: String,
    val watchId: String?,
    val matterKey: String,
    val kind: EntryKind,
    /** What changed. */
    val title: String,
    /** Why it matters, one or two sentences. */
    val summary: String,
    val detail: EntryDetail,
    val urgency: Urgency,
    val certainty: Certainty,
    val topic: Topic,
    val createdAt: Long,
    val updatedAt: Long,
    val status: EntryStatus = EntryStatus.NEW,
    val supersedesId: String? = null,
    /** The decision to notify, taken once when the entry was created. */
    val notify: Boolean = false,
    val notifiedAt: Long? = null,
    /** Why a notification was held back, in the existing Flow wording. */
    val heldReason: String? = null,
)

/** Every check ends in exactly one of these. */
@Serializable enum class DecisionCategory {
    CREATE_UPDATE, REVISE_UPDATE, SCHEDULE_FOLLOW_UP, RESOLVE_WATCH, REQUEST_CLARIFICATION, NO_ACTION,
}

/** Debug record of a decision. Holds categories, ids and times only: no source text, names or amounts. */
@Serializable data class DecisionRecord(
    val at: Long,
    val trigger: String,
    val category: DecisionCategory,
    val reason: String,
    val watchId: String? = null,
    val evidenceKeys: List<String> = emptyList(),
    val entryId: String? = null,
    val keepWatching: Boolean = false,
    val notify: Boolean = false,
    val nextCheckAt: Long? = null,
)

data class Outcome(val decision: DecisionRecord, val entry: FlowEntry? = null, val watch: Watch? = null)

/** A type of update, or a sender, the user asked Flow to stop bringing up. [key] is `topic:<NAME>` or `sender:<entity key>`. */
data class Mute(val key: String, val label: String, val at: Long)

/** Something the user already cares about: an active goal, an open Flow item or a saved memory. */
data class Interest(val label: String, val text: String)

enum class SourceHealth { OK, ACCESS_MISSING, DISCONNECTED, OFFLINE }
