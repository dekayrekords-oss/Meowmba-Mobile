package com.example.meowmba.core.flow.watch

import com.example.meowmba.core.flow.FlowPolicy
import com.example.meowmba.core.flow.FlowSettings
import com.example.meowmba.core.flow.LedgerStore
import com.example.meowmba.core.flow.Urgency
import com.example.meowmba.core.flow.sources.FlowNotificationHub
import com.example.meowmba.core.flow.sources.FlowUpdates
import java.time.Instant
import java.time.ZoneId

/**
 * What each source can and cannot establish. Proactive Flow only reads sources the user already
 * granted through the app's existing access screens; it adds no account and no new service.
 *
 * | source        | arrives by            | can verify                                   | cannot verify                        | access lost when                    |
 * |---------------|-----------------------|----------------------------------------------|--------------------------------------|-------------------------------------|
 * | notification  | events, plus a poll   | that an issuer posted a notice, its wording, | that the notice is still true, any   | notification access is switched off |
 * |               | of what is still shown| and when                                     | balance or live status               | or the listener is not bound        |
 * | calendar      | poll                  | that an event is on the calendar and when    | that the event will happen           | calendar permission is revoked      |
 * | clock         | scheduled             | that a stored date is near or has passed     | anything about the outside world     | never                               |
 */
enum class FlowSourceKind(val id: String, val label: String, val pushes: Boolean) {
    NOTIFICATION("notification", "notifications", true),
    CALENDAR("calendar", "your calendar", false),
}

/** Turns a posted notification into evidence. All on the phone; the text is bounded to 500 characters upstream. */
class NotificationEvidence(private val extractor: ClaimExtractor) {

    /**
     * Worth a Flow update on its own: money, security, travel, health or dated wording (the existing
     * Updates rules), or a record that itself states a failure or an amount with a deadline. People and
     * parcels are left out because Flow already carries them; promotions and background chatter never count.
     */
    fun important(p: FlowNotificationHub.Posted, record: EvidenceRecord): Boolean {
        val wording = "${p.sender} ${p.text}"
        val reason = FlowUpdates.reasonFor(p.category, wording, p.packageName, p.sender, p.appLabel)
        if (reason == FlowUpdates.Reason.SECURITY) return true
        // Someone else's post or comment is not the user's bill, trip or deadline, whatever words it uses.
        if (FlowUpdates.isSocialChatter(p.packageName, wording, p.sender, p.appLabel)) return false
        if (p.delivery != null || p.category in FlowNotificationHub.PEOPLE_CATEGORIES) return false
        if (FlowUpdates.isNoise(p.category, wording)) return false
        val c = record.claims
        if (reason == FlowUpdates.Reason.TIME) {
            return c.deadlineAt != null || c.expectedAt != null || FlowUpdates.isTimedCategory(p.category)
        }
        if (reason != null) return true
        return (c.state == MatterState.FAILED && (c.amounts.isNotEmpty() || c.deadlineAt != null)) ||
            // Money coming in only gets a deadline when the user has to act ("submit the tax form by…"), so it counts too.
            (c.deadlineAt != null && c.amounts.isNotEmpty())
    }

    fun from(p: FlowNotificationHub.Posted, checkedAt: Long): EvidenceRecord {
        // In a mail or messaging app the title is who wrote, and the same goes for any title that reads as a
        // name. Otherwise the title is a subject line and the app itself is the issuer.
        val viaInbox = p.packageName in INBOXES || p.category in FlowNotificationHub.PEOPLE_CATEGORIES ||
            (!p.sender.equals(p.appLabel, ignoreCase = true) && WatchText.looksLikeName(p.sender))
        val issuer = (if (viaInbox) p.sender else p.appLabel).trim().ifBlank { p.appLabel.ifBlank { p.packageName } }
        val text = (if (viaInbox || p.sender.equals(p.appLabel, ignoreCase = true)) p.text
            else listOf(p.sender.trim().trimEnd('.', ':'), p.text.trim()).filter { it.isNotEmpty() }.joinToString(". ")).take(600)
        val entityKey = WatchText.entityKey(issuer)
        val chatter = FlowUpdates.isSocialChatter(p.packageName, "${p.sender} ${p.text}", p.sender, p.appLabel)
        val topic = when (FlowUpdates.reasonFor(p.category, "${p.sender} ${p.text}", p.packageName, p.sender, p.appLabel)) {
            FlowUpdates.Reason.SECURITY -> Topic.SECURITY
            FlowUpdates.Reason.MONEY -> Topic.MONEY
            FlowUpdates.Reason.TRAVEL -> Topic.TRAVEL
            FlowUpdates.Reason.HEALTH -> Topic.HEALTH
            FlowUpdates.Reason.TIME -> Topic.TIME
            null -> Topic.OTHER
        }
        // Named things are read from the body only: an app's title line is a subject, not what the notice is about.
        val read = extractor.extract(text, p.at, topic, WatchText.entityTokens(issuer))
            .let { it.copy(objects = extractor.objects(p.text, WatchText.entityTokens(issuer))) }
        // No wording rule matched, but the record states an amount or a date: file it by what it carries.
        // A price or a date inside another person's post is theirs, so it files nothing.
        val claims = if (topic != Topic.OTHER || chatter) read else read.copy(topic = when {
            read.amounts.isNotEmpty() -> Topic.MONEY
            read.deadlineAt != null -> Topic.TIME
            else -> Topic.OTHER
        })
        return EvidenceRecord(
            // Content identity: an app re-posting the same notice, or a poll seeing it again, is the same record.
            recordKey = "n-" + WatchText.hash(p.packageName + "|" + entityKey + "|" + WatchText.tokens(text).joinToString(" ")),
            sourceId = FlowSourceKind.NOTIFICATION.id,
            sourceIdentity = p.packageName + "/" + entityKey,
            sourceLabel = if (viaInbox && !issuer.equals(p.appLabel, ignoreCase = true)) "$issuer, in ${p.appLabel}" else issuer,
            entityName = issuer, entityKey = entityKey, text = text,
            issuedAt = p.at, checkedAt = checkedAt,
            link = LINK.find(text)?.value?.trimEnd('.', ',', ')'),
            notificationKey = p.notificationKey, packageName = p.packageName,
            claims = claims, appLabel = p.appLabel, noticeKind = NoticeKind.classify(claims.topic, p),
        )
    }

    companion object {
        private val LINK = Regex("https://[\\w.-]+(?:/[\\w./%?=&#+-]*)?")
        /** Mail and text apps, where a notification relays someone else's message. */
        val INBOXES = setOf(
            "com.google.android.gm", "com.samsung.android.email.provider", "com.microsoft.office.outlook", "com.yahoo.mobile.client.android.mail",
            "com.samsung.android.messaging", "com.google.android.apps.messaging", "com.android.mms",
        )
    }
}

/** A calendar event that mentions something the user asked to be watched. */
object CalendarEvidence {
    fun from(eventId: Long?, title: String, startAt: Long, checkedAt: Long): EvidenceRecord = EvidenceRecord(
        recordKey = "c-" + WatchText.hash("${eventId ?: title}|$startAt"),
        sourceId = FlowSourceKind.CALENDAR.id, sourceIdentity = "calendar/" + (eventId ?: WatchText.hash(title)),
        sourceLabel = "Your calendar", entityName = "Calendar", entityKey = "calendar",
        text = "$title is on your calendar.", issuedAt = checkedAt, checkedAt = checkedAt,
        // The start time is what the calendar can vouch for, so it is the date to watch.
        claims = Claims(state = MatterState.SCHEDULED, deadlineAt = startAt, deadlineHasTime = true, topic = Topic.WATCHED),
    )
}

/**
 * The existing Flow interruption settings applied to update notifications: the "notify me in
 * other apps" switch, the minimum urgency, the daily cap and the minimum gap, sharing one ledger
 * with Flow's own interruptions. There is no separate quiet-hours setting in Flow; Android's
 * Do Not Disturb still applies to the channel.
 */
class FlowNotifyGate(
    private val settings: () -> FlowSettings,
    private val ledger: LedgerStore,
    private val flowOnScreen: () -> Boolean,
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val policy: FlowPolicy = FlowPolicy(zone),
) : NotifyGate {
    override fun admit(urgency: Urgency, now: Long): String? {
        if (flowOnScreen()) return ON_SCREEN
        val s = settings().normalized()
        if (!s.notifyOtherApps) return "Held: notifications outside Meow are switched off in Adjust."
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val current = ledger.load().forDay(today)
        policy.holdReason(urgency, s, current, now)?.let { return it }
        ledger.save(current.copy(countToday = current.countToday + 1, lastAt = now))
        return null
    }

    companion object { const val ON_SCREEN = "Shown in Flow, which was already open." }
}
