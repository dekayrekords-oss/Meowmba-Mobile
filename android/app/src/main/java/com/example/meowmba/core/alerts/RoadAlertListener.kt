package com.example.meowmba.core.alerts

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Reads Waze / Google Maps notifications for police and speed-camera reports, and tells
 * Meow Flow who is waiting, with bounded text for local North Star links. Off until the user enables
 * notification access in system settings.
 */
class RoadAlertListener : NotificationListenerService() {

    override fun onListenerConnected() {
        live = this
        // Re-seed active notifications after listener/process restart so Flow can rebuild
        // message intentions and their exact conversation targets.
        val active = runCatching { getActiveNotifications()?.toList().orEmpty() }.getOrElse { return }
        com.example.meowmba.core.flow.watch.FlowWatchCenter.reconcileActive(active.map { it.key }.toSet())
        active.forEach { sbn ->
            val n = sbn.notification
            forwardToFlow(sbn, n.extras.getCharSequence("android.title")?.toString(), true,
                n.extras.getCharSequence("android.text")?.toString() ?: n.extras.getCharSequence("android.bigText")?.toString(), seed = true)
        }
    }

    override fun onListenerDisconnected() {
        if (live === this) live = null
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        if (live === this) live = null
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val n = sbn?.notification ?: return
        val extras = n.extras
        val title = extras.getCharSequence("android.title")?.toString()
        val text = extras.getCharSequence("android.text")?.toString()
            ?: extras.getCharSequence("android.bigText")?.toString()
        forwardToFlow(sbn, title, posted = true, text = text)
        val alert = RoadAlerts.fromNotification(sbn.packageName, title, text) ?: return
        RoadAlertBus.post(alert)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val n = sbn?.notification ?: return
        forwardToFlow(sbn, n.extras.getCharSequence("android.title")?.toString(), posted = false)
    }

    private var labels: Set<String> = emptySet()
    private var labelsAt = 0L

    /** Lower-cased names of launchable apps, refreshed at most every 6 hours. */
    private fun appLabels(): Set<String> {
        val now = System.currentTimeMillis()
        if (now - labelsAt > 6 * 3_600_000L) {
            labels = runCatching {
                val intent = android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_LAUNCHER)
                packageManager.queryIntentActivities(intent, 0).map { it.loadLabel(packageManager).toString().lowercase(java.util.Locale.ROOT) }.toSet()
            }.getOrDefault(labels)
            labelsAt = now
        }
        return labels
    }

    /**
     * Notification text remains local: delivery parsing and bounded North Star evidence.
     * PendingIntent is retained separately from the durable Flow item and never serialized.
     */
    private fun forwardToFlow(sbn: StatusBarNotification, title: String?, posted: Boolean, text: String? = null, seed: Boolean = false) {
        val center = com.example.meowmba.core.flow.watch.FlowWatchCenter
        if (posted) {
            val event = toPosted(sbn, title, text, seed) ?: return
            center.onPosted(this, event)
        } else {
            val n = sbn.notification
            if (sbn.isOngoing || sbn.packageName == packageName) return
            if ((n.flags and android.app.Notification.FLAG_GROUP_SUMMARY) != 0) return
            val sender = title?.trim()?.takeIf { it.isNotEmpty() } ?: return
            center.onRemoved(com.example.meowmba.core.flow.sources.FlowNotificationHub.Removed(sbn.packageName, sender, sbn.key, sbn.postTime))
        }
    }

    /** One notification as Flow evidence, or null for ones Flow never reads (ongoing, our own, group summaries, untitled). */
    private fun toPosted(sbn: StatusBarNotification, title: String?, text: String?, seed: Boolean): com.example.meowmba.core.flow.sources.FlowNotificationHub.Posted? {
        val n = sbn.notification
        if (sbn.isOngoing || sbn.packageName == packageName ||
            com.example.meowmba.core.flow.sources.FlowUpdates.isMeowPackage(sbn.packageName)) return null
        if ((n.flags and android.app.Notification.FLAG_GROUP_SUMMARY) != 0) return null
        val sender = title?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val hub = com.example.meowmba.core.flow.sources.FlowNotificationHub
        @Suppress("DEPRECATION") val label = runCatching {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(sbn.packageName, 0)).toString()
        }.getOrDefault(sbn.packageName.substringAfterLast('.'))
        // Companies and bots (an "Instagram" email, "no-reply") are not people waiting on you.
        val category = n.category?.takeIf {
            it !in hub.PEOPLE_CATEGORIES || com.example.meowmba.core.flow.sources.AppIntentions.looksLikePerson(sender, appLabels())
        }
        val delivery = if (n.category in DELIVERY_CATEGORIES || sbn.packageName in DELIVERY_APPS)
            com.example.meowmba.core.flow.sources.DeliveryNotices.parse(title, text) else null
        return com.example.meowmba.core.flow.sources.FlowNotificationHub.Posted(
            sbn.packageName, label, category, sender, sbn.key, sbn.postTime, n.contentIntent,
            text?.take(500).orEmpty(), seed, delivery)
    }

    /** What is in the shade right now, for a scheduled check. */
    private fun snapshot(): List<com.example.meowmba.core.flow.sources.FlowNotificationHub.Posted>? = runCatching {
        getActiveNotifications()?.mapNotNull { sbn ->
            val extras = sbn.notification.extras
            toPosted(sbn, extras.getCharSequence("android.title")?.toString(),
                extras.getCharSequence("android.text")?.toString() ?: extras.getCharSequence("android.bigText")?.toString(), seed = true)
        }
    }.getOrNull()

    companion object {
        /** The bound listener, or null while Android has not connected it (no access, or just after process start). */
        @Volatile private var live: RoadAlertListener? = null

        /** Null means the source could not be read; an empty list means it was read and nothing is showing. */
        fun activeSnapshot(): List<com.example.meowmba.core.flow.sources.FlowNotificationHub.Posted>? = live?.snapshot()

        /** Messages and email: where carriers and shops text you. */
        private val DELIVERY_CATEGORIES = setOf(android.app.Notification.CATEGORY_MESSAGE, android.app.Notification.CATEGORY_EMAIL)
        /** Text/email apps (some omit the category) and carrier/shop apps, never general promos. */
        private val DELIVERY_APPS = setOf(
            "com.samsung.android.messaging", "com.google.android.apps.messaging", "com.android.mms",
            "com.google.android.gm", "com.samsung.android.email.provider", "com.microsoft.office.outlook",
            "com.amazon.mShop.android.shopping", "com.ups.mobile.android", "com.fedex.ida.android",
            "gov.usps.mobile", "com.dhl.exp.dhlmobile",
        )
    }
}
