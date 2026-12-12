package com.example.meowmba.core.ring

import android.app.KeyguardManager
import android.app.Notification
import android.content.Context
import android.os.Looper
import android.provider.Settings
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31, 35])
class RingNotificationConsentTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("smart_ring_sr16", Context.MODE_PRIVATE)
    private fun singleton(name: String, value: AndroidSmartRing?) {
        AndroidSmartRing::class.java.getDeclaredField(name).apply { isAccessible = true }.set(null, value)
    }
    @Before fun reset() {
        singleton("singleton", null); singleton("displaySingleton", null)
        for (name in listOf("ring_connection", "smart_ring", "smart_ring_sr16"))
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().apply()
    }
    @Test fun legacyForwardingRequiresFreshConsentWithoutLosingOtherSettings() {
        prefs.edit().putBoolean("notifications_enabled", true).putBoolean("notification_content", true)
            .putString("notification_packages", "messages.app").putBoolean("media_enabled", true)
            .putString("custom_text", "Owner display text").apply()
        val driver = AndroidSmartRing.getDisplay(context)
        assertFalse(driver.state.value.sr16.notificationConsent)
        assertFalse(driver.state.value.sr16.notificationsEnabled)
        assertFalse(driver.state.value.sr16.notificationContent)
        assertEquals("messages.app", driver.state.value.sr16.notificationPackages)
        assertTrue(driver.state.value.sr16.mediaEnabled)
        assertEquals("Owner display text", driver.state.value.sr16.customText)
        assertTrue(prefs.getBoolean("notifications_enabled", false))
        driver.setNotificationConsent(true)
        // Agreeing before opening Settings must not silently enroll legacy forwarding.
        assertTrue(driver.state.value.sr16.notificationConsent)
        assertFalse(driver.state.value.sr16.notificationsEnabled)
        assertFalse(prefs.getBoolean("notifications_enabled", true))
    }
    @Test fun contentNeedsExplicitConsentAndWithdrawalStopsForwarding() {
        var driver = AndroidSmartRing.getDisplay(context)
        driver.setRingNotifications(true, "messages.app", true)
        assertFalse(driver.state.value.sr16.notificationsEnabled)
        assertFalse(driver.state.value.sr16.notificationContent)
        driver.setNotificationConsent(true)
        driver.setRingNotifications(true, "messages.app", false)
        assertTrue(driver.state.value.sr16.notificationsEnabled)
        driver.setRingNotifications(true, "messages.app", true)
        assertFalse(driver.state.value.sr16.notificationContent)
        driver.setNotificationConsent(true, includeContent = true)
        assertTrue(driver.state.value.sr16.notificationContent)
        driver.setNotificationConsent(false)
        singleton("displaySingleton", null)
        driver = AndroidSmartRing.getDisplay(context)
        assertFalse(driver.state.value.sr16.notificationConsent)
        assertFalse(driver.state.value.sr16.notificationsEnabled)
        assertFalse(driver.state.value.sr16.notificationContent)
        assertEquals("messages.app", driver.state.value.sr16.notificationPackages)
    }
    @Test fun notificationSettingsCannotOpenBeforeConsentAndAgreementDoesNotEnableForwarding() {
        val driver = AndroidSmartRing.getDisplay(context)
        driver.openNotificationAccess()
        assertNull(shadowOf(context).nextStartedActivity)
        driver.setNotificationConsent(true)
        driver.openNotificationAccess()
        assertEquals(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS, shadowOf(context).nextStartedActivity.action)
        assertFalse(driver.state.value.sr16.notificationsEnabled)
    }
    @Test fun revisedRingDisclosureRequiresNewConsentButRetainsBindings() {
        val mousePrefs = context.getSharedPreferences("smart_ring", Context.MODE_PRIVATE)
        mousePrefs.edit().putBoolean("controls_consent_v2", true).putBoolean("paused", false)
            .putInt("cursor_axes_revision", 1).putString("allowlist", "messages.app")
            .putString("map_Single tap", "CLICK").putString("input_descriptor", "owner-ring")
            .putStringSet("verified_gestures", setOf("Single tap")).apply()
        val mouse = AndroidSmartRing.get(context)
        mouse.state.value = mouse.state.value.copy(connected = true)
        assertFalse(mouse.state.value.controlsConsent); assertTrue(mouse.state.value.paused)
        assertEquals(RingAction.NONE, ringActionFor(mouse.state.value, "Single tap", "messages.app"))
        assertEquals("owner-ring", mouse.verifiedDescriptor)
        assertEquals("messages.app", mouse.state.value.allowlist)
        assertEquals(setOf("Single tap"), mouse.state.value.verifiedGestures)
        mouse.setControlsConsent(true); mouse.setPaused(false)
        assertEquals(RingAction.CLICK, ringActionFor(mouse.state.value, "Single tap", "messages.app"))
        assertTrue(mousePrefs.getBoolean("controls_consent_v2", false))
        assertTrue(mousePrefs.getBoolean("controls_consent_v3", false))
    }
    private fun notificationHarness(consent: Boolean, content: Boolean = false): Triple<RingNotificationService, MutableStateFlow<RingState>, Pair<AndroidSmartRing, StatusBarNotification>> {
        val display = mock(AndroidSmartRing::class.java)
        singleton("displaySingleton", display)
        val state = MutableStateFlow(RingState(profile = RingProfile.SR16, connected = true,
            sr16 = Sr16State(notificationConsent = consent, notificationsEnabled = true,
                notificationContent = content, notificationPackages = context.packageName,
                notificationTextBytes = 102, capabilities = Sr16Capabilities(notifications = true))))
        `when`(display.state).thenReturn(state); `when`(display.hasNotificationAccess()).thenReturn(true)
        val service = Robolectric.buildService(RingNotificationService::class.java).create().get()
        shadowOf(service.getSystemService(KeyguardManager::class.java)).setIsDeviceLocked(false)
        val notification = Notification.Builder(context, "test").setContentTitle("Private title").setContentText("Private body").build()
        val sbn = mock(StatusBarNotification::class.java)
        `when`(sbn.notification).thenReturn(notification); `when`(sbn.packageName).thenReturn(context.packageName)
        clearInvocations(sbn)
        return Triple(service, state, display to sbn)
    }
    @Test fun listenerDoesNotReadNotificationBeforeConsentOrAfterWithdrawal() {
        val (service, state, mocks) = notificationHarness(consent = false)
        val (display, sbn) = mocks
        service.onNotificationPosted(sbn); shadowOf(Looper.getMainLooper()).idle()
        verifyNoInteractions(sbn)
        state.value = state.value.copy(sr16 = state.value.sr16.copy(notificationConsent = true))
        service.onNotificationPosted(sbn)
        // A posted callback must recheck withdrawal when its main-thread work runs.
        state.value = state.value.copy(sr16 = state.value.sr16.copy(notificationConsent = false))
        shadowOf(Looper.getMainLooper()).idle()
        verifyNoInteractions(sbn)
        assertTrue(mockingDetails(display).invocations.none { it.method.name == "sendRingNotification" })
    }
    @Test fun consentedContentUsesOnlyChosenRingAndHonorsLockedPhone() {
        val (service, _, mocks) = notificationHarness(consent = true, content = true)
        val (display, sbn) = mocks
        val keyguard = service.getSystemService(KeyguardManager::class.java)
        shadowOf(keyguard).setIsDeviceLocked(true)
        service.onNotificationPosted(sbn); shadowOf(Looper.getMainLooper()).idle()
        verify(display, never()).sendRingNotification(anyString(), anyString(), anyString())
        shadowOf(keyguard).setIsDeviceLocked(false)
        service.onNotificationPosted(sbn); shadowOf(Looper.getMainLooper()).idle()
        verify(display).sendRingNotification(context.packageName, "Private title", "Private body")
    }
}
