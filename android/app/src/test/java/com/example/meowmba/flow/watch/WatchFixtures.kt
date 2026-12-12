package com.example.meowmba.flow.watch

import com.example.meowmba.core.flow.FlowSettings
import com.example.meowmba.core.flow.InMemoryLedgerStore
import com.example.meowmba.core.flow.Urgency
import com.example.meowmba.core.flow.sources.FlowNotificationHub.Posted
import com.example.meowmba.core.flow.watch.ClaimExtractor
import com.example.meowmba.core.flow.watch.EvidenceRecord
import com.example.meowmba.core.flow.watch.FlowNotifyGate
import com.example.meowmba.core.flow.watch.InMemoryWatchStore
import com.example.meowmba.core.flow.watch.Interest
import com.example.meowmba.core.flow.watch.NotificationEvidence
import com.example.meowmba.core.flow.watch.NotifyGate
import com.example.meowmba.core.flow.watch.Outcome
import com.example.meowmba.core.flow.watch.WatchEngine
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Synthetic fixtures for proactive Flow. Every issuer, amount and date here is invented; none
 * comes from a real conversation. The topics are deliberately unrelated to each other (a water
 * bill, an insurer, a clinic refund, a venue, a library) to show the rules do not depend on topic.
 */
internal object Wx {
    val zone: ZoneId = ZoneId.of("America/Chicago")

    /** March 2026, local time. March 3 is a Tuesday. */
    fun at(day: Int, hour: Int = 9, minute: Int = 0): Long =
        LocalDateTime.of(2026, 3, day, hour, minute).atZone(zone).toInstant().toEpochMilli()

    val evidence = NotificationEvidence(ClaimExtractor(zone))

    /** A notification from an app speaking for itself. */
    fun app(label: String, text: String, at: Long, title: String = label, pkg: String = "com." + label.lowercase().filter(Char::isLetter),
            category: String? = null, key: String = "$pkg|$at") = Posted(pkg, label, category, title, key, at, text = text)

    /** A message from an issuer arriving in a mail app. */
    fun mail(sender: String, text: String, at: Long, key: String = "gm|$sender|$at") =
        Posted("com.google.android.gm", "Gmail", null, sender, key, at, text = text)

    class Rig(
        settings: FlowSettings = FlowSettings(),
        var flowOnScreen: Boolean = false,
        var interests: List<Interest> = emptyList(),
        gate: NotifyGate? = null,
    ) {
        val store = InMemoryWatchStore()
        val ledger = InMemoryLedgerStore()
        var settings = settings
        private var n = 0
        val engine = WatchEngine(store, zone, gate ?: FlowNotifyGate({ this.settings }, ledger, { flowOnScreen }, zone),
            interests = { interests }, newId = { "id" + (++n) })

        fun record(p: Posted, checkedAt: Long = p.at): EvidenceRecord = evidence.from(p, checkedAt)

        /** What the notification listener does for each post. */
        suspend fun post(p: Posted, now: Long = p.at, trigger: String = WatchEngine.TRIGGER_EVENT): Outcome {
            val r = record(p, now)
            return engine.onEvidence(r, now, trigger, evidence.important(p, r))
        }

        suspend fun due(now: Long, checked: Boolean = true) = engine.onDue(now, "scheduled", checked)
        suspend fun entries() = store.entries()
        suspend fun watch() = store.watches().single()
    }

    /** Lets every notification through, so a test about something else is not about limits. */
    val open = object : NotifyGate { override fun admit(urgency: Urgency, now: Long): String? = null }
}
