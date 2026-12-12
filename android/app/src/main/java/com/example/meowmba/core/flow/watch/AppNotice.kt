package com.example.meowmba.core.flow.watch

import com.example.meowmba.core.flow.Intention
import com.example.meowmba.core.flow.sources.FlowNotificationHub
import kotlinx.serialization.Serializable

/** Keys use the Android package, never a mutable display name or the sender on an email. */
@Serializable
enum class NoticeKind(val wording: String) {
    SECURITY("account security alerts"), MONEY("money updates"), TRAVEL("travel updates"),
    HEALTH("health updates"), TIME("time-sensitive updates"), DELIVERY("delivery updates"),
    MESSAGE("message updates"), EMAIL("email updates"), CALL("call updates"), SOCIAL("social updates"),
    OTHER("uncategorized updates");

    companion object {
        fun classify(topic: Topic, posted: FlowNotificationHub.Posted? = null): NoticeKind = when {
            topic == Topic.SECURITY -> SECURITY
            posted?.delivery != null -> DELIVERY
            topic == Topic.MONEY -> MONEY
            topic == Topic.TRAVEL -> TRAVEL
            topic == Topic.HEALTH -> HEALTH
            topic == Topic.TIME -> TIME
            else -> when (posted?.category) {
                "email" -> EMAIL
                "msg" -> MESSAGE
                "call", "missed_call" -> CALL
                "social" -> SOCIAL
                else -> OTHER
            }
        }
    }
}

data class AppNotice(val packageName: String, val appLabel: String, val kind: NoticeKind) {
    val key get() = "app:${kind.name}:$packageName"
    val label get() = "${kind.wording} from ${appLabel.ifBlank { packageName }}"
    val action get() = "Stop $label"
}

fun EvidenceRecord.appNotice(): AppNotice? = packageName?.takeIf { it.isNotBlank() }?.let {
    AppNotice(it, appLabel ?: sourceLabel.substringAfterLast(", in "), noticeKind ?: NoticeKind.classify(claims.topic))
}

// The first source is the evidence behind this update. Older entries predate source-level kinds.
fun FlowEntry.appNotice(): AppNotice? {
    val source = detail.sources.firstOrNull() ?: return null
    val pkg = source.packageName?.takeIf { it.isNotBlank() } ?: return null
    val kind = source.noticeKind ?: if (topic == Topic.WATCHED || topic == Topic.OTHER) return null
        else NoticeKind.classify(topic)
    return AppNotice(pkg, source.appLabel ?: source.label.substringAfterLast(", in "), kind)
}

private const val SOURCE_PACKAGE = "notice_package"
private const val SOURCE_APP = "notice_app"
private const val SOURCE_TYPE = "notice_type"

fun Intention.withNotice(n: AppNotice?): Intention =
    if (n == null) this else copy(facts = facts + mapOf(
        SOURCE_PACKAGE to n.packageName, SOURCE_APP to n.appLabel, SOURCE_TYPE to n.kind.name))

fun Intention.appNotice(): AppNotice? {
    val pkg = facts[SOURCE_PACKAGE] ?: return null
    val type = NoticeKind.entries.firstOrNull { it.name == facts[SOURCE_TYPE] } ?: return null
    return AppNotice(pkg, facts[SOURCE_APP] ?: pkg, type)
}
