package com.example.meowmba.core.ring

import android.app.Notification
import android.app.KeyguardManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.os.Handler
import android.os.Looper

/** Explicit app allowlist; content hidden by default. Notification text never enters diagnostics. */
class RingNotificationService : NotificationListenerService() {
    private val main = Handler(Looper.getMainLooper())
    private var lastSent = 0L
    override fun onListenerConnected() { main.post { AndroidSmartRing.getDisplay(this).apply { refreshNotificationAccess(); restoreConnection() } } }
    override fun onListenerDisconnected() { main.post { AndroidSmartRing.getDisplay(this).refreshNotificationAccess() } }
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        main.post {
            val ring = AndroidSmartRing.getDisplay(this)
            val state = ring.state.value
            val settings = state.sr16
            if (!settings.notificationConsent || !state.connected || state.profile != RingProfile.SR16 || !settings.notificationsEnabled ||
                !ring.hasNotificationAccess() || settings.capabilities?.notifications != true || settings.notificationTextBytes == 0 ||
                sbn.packageName !in ringAllowedPackages(settings.notificationPackages) ||
                getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false) return@post
            val notification = sbn.notification
            if (notification.flags and (Notification.FLAG_ONGOING_EVENT or Notification.FLAG_GROUP_SUMMARY) != 0) return@post
            val now = android.os.SystemClock.elapsedRealtime()
            if (lastSent != 0L && now - lastSent < 3_000 || settings.busy) return@post
            val app = runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(sbn.packageName, 0)).toString() }.getOrDefault("App")
            val content = settings.notificationContent && notification.visibility != Notification.VISIBILITY_SECRET
            val title = if (content) notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty() else app
            val text = if (content) notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty() else "New notification"
            ring.sendRingNotification(sbn.packageName, title.ifBlank { app }, text)
            lastSent = now
        }
    }
    override fun onDestroy() { main.removeCallbacksAndMessages(null); super.onDestroy() }
}
