package com.example.meowmba.core.prepared

import android.content.Context
import com.example.meowmba.core.flow.watch.AppNotice
import com.example.meowmba.core.flow.watch.NoticeKind
import com.example.meowmba.core.flow.FlowSettingsStore
import com.example.meowmba.core.flow.sources.DeliveryNotices
import com.example.meowmba.core.flow.sources.FlowNotificationHub
import com.example.meowmba.core.flow.sources.FlowUpdates
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Work Meow prepares on its own from a notification, ready for the user to review. Preparing is
 * read-only: it writes a draft on the phone and nothing else. Meow never sends a draft, opens an
 * app or contacts anyone from here; the user copies or shares it themselves.
 */
data class PreparedWork(
    val id: String,
    val kind: Kind,
    val title: String,
    /** One line on what was noticed. */
    val summary: String,
    /** The text the user can copy or share. Placeholders in [brackets] are theirs to fill. */
    val draft: String,
    val appLabel: String,
    val at: Long,
    val status: Status = Status.NEW,
    /** The model that rewrote the draft, or null for Meow's own template. */
    val writtenBy: String? = null,
    val notice: AppNotice? = null,
) {
    /** [REPLY]: a person's message that asks something. Written and kept on the phone only. */
    enum class Kind { BETTER_RATE, REFUND, PAYMENT_FIX, SECURITY_CHECK, REPLY }
    enum class Status { NEW, DONE, DISMISSED }
}

/** Wording rules that turn one notification into at most one draft. No model, no network. */
object Preparers {
    private val CODE = Regex("(?i)(verification code|security code|one-time (code|passcode)|\\bOTP\\b)")
    private val PAYMENT = Regex("(?i)(payment (has been |has |was )?(failed|declined)|card (was |has been )?declined|past due|overdue|unable to process your payment)")
    private val REFUND = Regex("(?i)(charged twice|duplicate charge|\\b(flight|train|order|booking|reservation)\\b.*\\b(delayed|cancell?ed)\\b|" +
        "\\b(delayed|cancell?ed)\\b.*\\b(flight|train|order|booking|reservation)\\b|damaged|missing item|arrived late|late delivery|eligible for a refund)")
    private val RATE = Regex("(?i)(price (increase|change)|rate (increase|change)|\\brenew(s|al|ing)?\\b|new (monthly )?(price|rate)|your bill (is|has) (gone up|increased)|bill increase)")
    private val AMOUNT = Regex("\\$\\s?\\d[\\d,]*(\\.\\d{2})?")

    fun prepare(posted: FlowNotificationHub.Posted, now: Long): PreparedWork? {
        val seen = listOf(posted.sender.trim(), posted.text.trim()).filter { it.isNotEmpty() }.joinToString(": ")
        if (seen.isBlank()) return null
        val company = posted.appLabel.ifBlank { posted.sender }
        val amount = AMOUNT.find(seen)?.value?.replace(" ", "")
        val problemDelivery = posted.delivery?.stage == DeliveryNotices.Stage.PROBLEM
        val reason = FlowUpdates.reasonFor(posted.category, seen, posted.packageName, posted.sender, posted.appLabel)
        replyTo(posted, seen, now)?.let { return it }
        val kind = when {
            problemDelivery -> PreparedWork.Kind.REFUND
            // People and ordinary package updates belong to Flow; ads and noise have no reason.
            posted.delivery != null || posted.category in FlowNotificationHub.PEOPLE_CATEGORIES || reason == null -> return null
            reason == FlowUpdates.Reason.SECURITY -> if (CODE.containsMatchIn(seen)) return null else PreparedWork.Kind.SECURITY_CHECK
            PAYMENT.containsMatchIn(seen) -> PreparedWork.Kind.PAYMENT_FIX
            REFUND.containsMatchIn(seen) -> PreparedWork.Kind.REFUND
            RATE.containsMatchIn(seen) -> PreparedWork.Kind.BETTER_RATE
            else -> return null
        }
        if ((kind == PreparedWork.Kind.PAYMENT_FIX || kind == PreparedWork.Kind.BETTER_RATE) &&
            com.example.meowmba.core.flow.watch.ClaimExtractor.isIncomingMoney(seen)) {
            return null
        }
        val saw = "What I saw: \"${seen.take(240)}\""
        val (title, draft) = when (kind) {
            PreparedWork.Kind.BETTER_RATE -> "Ask $company for a better rate" to """
                |Message or call script for $company:
                |
                |Hi, I'm a current customer and I got a notice about my price${amount?.let { " ($it)" } ?: ""}. Before it takes effect I'd like to know what you can do to keep my rate where it is. Are there any loyalty discounts, promotions for existing customers, or a cheaper plan that fits how I use the service? If not, I'd like to talk to the cancellations or retention team about my options.
                |
                |My account: [your name or account number]
                |
                |Tips: ask for the retention department, mention how long you've been a customer, and ask them to confirm any new price in writing.
                |
                |$saw""".trimMargin()
            PreparedWork.Kind.REFUND -> "Request a refund or credit from $company" to """
                |Message for $company support:
                |
                |Hi, I'm writing about your notification${if (problemDelivery) " about my delivery" else ""}. It says: "${seen.take(160)}". Could you check whether a refund or credit applies and confirm the expected timing?
                |
                |Reference: [order or account number, if available]
                |Name on the account: [your name]
                |
                |Tip: check the company's refund or delay policy first, and keep a screenshot of the notification.
                |
                |$saw""".trimMargin()
            PreparedWork.Kind.PAYMENT_FIX -> "Fix the payment with $company and ask to waive any fee" to """
                |Steps:
                |1. Open $company and check which card or account the payment used.
                |2. Update the payment method or retry the payment.
                |3. If your retry succeeded and a late fee was added, send this:
                |
                |Hi, my first payment didn't go through and I've now completed it. Could you please waive the late fee? Thank you.
                |
                |Account: [your name or account number]
                |
                |$saw""".trimMargin()
            PreparedWork.Kind.REPLY -> return null
            PreparedWork.Kind.SECURITY_CHECK -> "Check the security alert from $company" to """
                |If this was you, nothing to do.
                |
                |If it wasn't:
                |1. Open $company yourself (not through a link in a message) and change your password.
                |2. Sign out of other devices in the account's security settings.
                |3. Turn on two-step sign-in if it's off.
                |4. Check recent activity and payments for anything you don't recognise.
                |
                |Meow cannot tell whether this alert is genuine. Be careful with any link or phone number inside it.
                |
                |$saw""".trimMargin()
        }
        // One draft per kind and source: the same company repeating itself does not stack drafts.
        val id = "${kind.name}-${posted.packageName}-${posted.sender.trim().lowercase().hashCode().toUInt()}"
        return PreparedWork(id, kind, title, "From a $company notification", draft, company, now)
    }
}

/**
 * A reply draft for a person's message that asks something or waits on an answer. Rules only: the
 * draft quotes the message and offers starting points; the user writes the real answer. Nothing is
 * sent, and a personal message never goes to a cloud model.
 */
internal object ReplyDrafts {
    private val MESSAGE_CATEGORIES = setOf("msg", "email")
    private val ASKS = Regex(
        "(?i)\\?|\\b(?:can|could|would|will) you\\b|\\blet me know\\b|\\bare you (?:free|around|coming|able|ok)\\b|" +
            "\\bwhat time\\b|\\bwhen (?:are|is|can|do|will)\\b|\\bplease (?:reply|respond|confirm|call|text)\\b|\\bget back to me\\b|\\bthoughts\\b|\\brsvp\\b"
    )
    private val INVITE = Regex("(?i)\\b(?:free|around|available|come|join|dinner|lunch|coffee|meet|tonight|tomorrow|this weekend|on (?:mon|tues|wednes|thurs|fri|satur|sun)day)\\b")
    private val NOT_A_PERSON = Regex("(?i)\\b(?:no-?reply|do not reply|unsubscribe|verification code|one-time|otp|promo|sale|% off|newsletter)\\b")

    fun asks(text: String): Boolean = ASKS.containsMatchIn(text)

    fun draft(sender: String, text: String): Pair<String, String> {
        val first = sender.trim().split(Regex("\\s+")).firstOrNull()?.takeIf { it.any(Char::isLetter) }
        val hi = if (first != null) "Hi $first," else "Hi,"
        val options = if (INVITE.containsMatchIn(text)) listOf(
            "$hi yes, that works for me. See you then.",
            "$hi thanks for asking. I can't make it then. Could we try [another day or time]?",
            "$hi let me check and get back to you by [time].",
        ) else listOf(
            "$hi thanks for your message. [Your answer.]",
            "$hi good question. Let me check and get back to you by [time].",
            "$hi yes, [details].",
        )
        val title = "Reply to ${sender.trim().ifBlank { "this message" }}"
        val body = buildString {
            append("They wrote: \"").append(text.trim().take(300)).append("\"\n\n")
            append("Pick one to start from, then edit it:\n\n")
            options.forEachIndexed { i, line -> append(i + 1).append(". ").append(line).append("\n\n") }
            append("Meow does not send this. Copy it into your messaging app when it's right.")
        }
        return title to body
    }

    fun eligible(posted: FlowNotificationHub.Posted): Boolean =
        posted.category in MESSAGE_CATEGORIES && posted.sender.isNotBlank() && posted.text.isNotBlank() &&
            !NOT_A_PERSON.containsMatchIn(posted.sender + " " + posted.text) &&
            !FlowUpdates.isSocialChatter(posted.packageName, posted.text, posted.sender, posted.appLabel) && asks(posted.text)
}

private fun replyTo(posted: FlowNotificationHub.Posted, seen: String, now: Long): PreparedWork? {
    if (!ReplyDrafts.eligible(posted)) return null
    val (title, draft) = ReplyDrafts.draft(posted.sender, posted.text)
    // One draft per message, not per sender: a friend's next question gets its own.
    val id = "REPLY-${posted.packageName}-${(posted.sender.trim().lowercase() + "|" + seen).hashCode().toUInt()}"
    return PreparedWork(id, PreparedWork.Kind.REPLY, title, "From a ${posted.appLabel.ifBlank { "message" }} message", draft,
        posted.appLabel.ifBlank { posted.sender }, now)
}

/** Bounded, on-phone list of prepared drafts. Dismissed and done entries stay so nothing is prepared twice. */
class PreparedWorkStore(private val read: () -> String?, private val write: (String) -> Unit) {
    private val state = MutableStateFlow(parse(read()))
    val items: StateFlow<List<PreparedWork>> = state

    /** Adds a draft unless one with this id was prepared in the last [REPEAT_MS]. True when added. */
    @Synchronized fun add(work: PreparedWork): Boolean {
        val old = state.value.firstOrNull { it.id == work.id }
        if (old != null && work.at - old.at < REPEAT_MS) {
            // An active notification re-seeded after the upgrade supplies the scope that
            // legacy drafts lacked. Preserve its existing draft, status and timestamp.
            if (old.notice == null && work.notice != null && old.kind == work.kind && old.appLabel == work.appLabel)
                save(state.value.map { if (it.id == old.id) it.copy(notice = work.notice) else it })
            return false
        }
        save((listOf(work) + state.value.filter { it.id != work.id }).take(MAX))
        return true
    }

    @Synchronized fun setStatus(id: String, status: PreparedWork.Status) =
        save(state.value.map { if (it.id == id) it.copy(status = status) else it })

    /** Swaps in a model-written draft for an entry that is still waiting; status and time are kept. */
    @Synchronized fun replaceDraft(id: String, draft: String, writtenBy: String) =
        save(state.value.map { if (it.id == id && it.status == PreparedWork.Status.NEW) it.copy(draft = draft, writtenBy = writtenBy) else it })

    @Synchronized fun dismissNotice(key: String) {
        if (state.value.any { it.status == PreparedWork.Status.NEW && it.notice?.key == key })
            save(state.value.map { if (it.status == PreparedWork.Status.NEW && it.notice?.key == key)
                it.copy(status = PreparedWork.Status.DISMISSED) else it })
    }

    @Synchronized fun clear() = save(emptyList())

    private fun save(next: List<PreparedWork>) {
        state.value = next
        write(JSONArray().apply { next.forEach { w -> put(JSONObject().put("id", w.id).put("kind", w.kind.name)
            .put("title", w.title).put("summary", w.summary).put("draft", w.draft).put("app", w.appLabel)
            .put("pkg", w.notice?.packageName).put("notice", w.notice?.kind?.name)
            .put("at", w.at).put("status", w.status.name).put("by", w.writtenBy ?: JSONObject.NULL)) } }.toString())
    }

    companion object {
        const val MAX = 30
        const val REPEAT_MS = 30L * 24 * 60 * 60 * 1000

        fun parse(raw: String?): List<PreparedWork> = runCatching {
            val array = JSONArray(raw ?: return emptyList())
            (0 until array.length()).mapNotNull { i ->
                val o = array.getJSONObject(i)
                val kind = PreparedWork.Kind.entries.firstOrNull { it.name == o.optString("kind") } ?: return@mapNotNull null
                PreparedWork(o.getString("id"), kind, o.getString("title"), o.optString("summary"), o.getString("draft"),
                    o.optString("app"), o.getLong("at"),
                    PreparedWork.Status.entries.firstOrNull { it.name == o.optString("status") } ?: PreparedWork.Status.NEW,
                    o.optString("by").takeIf { it.isNotBlank() && !o.isNull("by") },
                    NoticeKind.entries.firstOrNull { it.name == o.optString("notice") }?.let { type ->
                        o.optString("pkg").takeIf(String::isNotBlank)?.let { AppNotice(it, o.optString("app"), type) }
                    })
            }
        }.getOrDefault(emptyList())
    }
}

/**
 * Process-wide entry: the notification listener calls [consider] as notifications arrive, so drafts
 * are prepared even while Meow is closed. Honors the "Prepare drafts" switch in Flow settings.
 */
object PreparedWorkCenter {
    private const val PREFS = "meow_prepared"
    private const val KEY = "items"
    @Volatile private var store: PreparedWorkStore? = null

    fun store(context: Context): PreparedWorkStore = store ?: synchronized(this) {
        store ?: run {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            PreparedWorkStore({ prefs.getString(KEY, null) }, { prefs.edit().putString(KEY, it).apply() }).also { store = it }
        }
    }

    fun enabled(context: Context): Boolean = context.applicationContext
        .getSharedPreferences(FlowSettingsStore.PREFS_NAME, Context.MODE_PRIVATE)
        .getString(FlowSettingsStore.K_PREPARE, null)?.toBooleanStrictOrNull() ?: true

    /** Never throws: a failed draft must not disturb notification handling. */
    fun consider(context: Context, posted: FlowNotificationHub.Posted, notice: AppNotice?, now: Long = System.currentTimeMillis()) {
        runCatching {
            if (!enabled(context) || now - posted.at > FlowUpdates.MAX_AGE_MS) return
            val work = Preparers.prepare(posted, now)?.copy(notice = notice) ?: return
            val drafts = store(context)
            if (drafts.add(work)) {
                if (OfflineQwen4Drafts.enabled(context)) {
                    OfflineQwen4Drafts.improve(context, work, posted, drafts)
                } else if (work.kind != PreparedWork.Kind.REPLY) {
                    // A personal message stays on the phone: no cloud rewrite for replies.
                    CloudDrafts.improve(context, work, posted)
                }
            }
        }
    }
}
