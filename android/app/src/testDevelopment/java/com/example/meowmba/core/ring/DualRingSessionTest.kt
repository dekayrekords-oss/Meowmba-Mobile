package com.example.meowmba.core.ring

import android.app.Notification
import android.bluetooth.BluetoothGatt
import android.content.Context
import android.os.Looper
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
@Config(sdk = [35])
class DualRingSessionTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private fun singleton(name: String, value: AndroidSmartRing?) {
        AndroidSmartRing::class.java.getDeclaredField(name).apply { isAccessible = true }.set(null, value)
    }
    @Before fun reset() {
        singleton("singleton", null); singleton("displaySingleton", null)
        for (name in listOf("ring_connection", "smart_ring", "smart_ring_sr16", "smart_ring_sr16_38000001261C"))
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().apply()
    }
    @Test fun legacyDisplaySelectionCannotReplaceSavedMouseSettings() {
        context.getSharedPreferences("ring_connection", Context.MODE_PRIVATE).edit()
            .putString("settings_file", "smart_ring_sr16_38000001261C").apply()
        val mousePrefs = context.getSharedPreferences("smart_ring", Context.MODE_PRIVATE)
        mousePrefs.edit().putInt("cursor_axes_revision", 1).putBoolean("controls_consent_v3", true)
            .putBoolean("paused", false).putFloat("distance", .75f).putString("map_Single tap", "CLICK")
            .putStringSet("verified_gestures", setOf("Single tap", "Double tap", "Next", "Previous"))
            .putString("input_descriptor", "original-mouse").apply()
        val displayPrefs = context.getSharedPreferences("smart_ring_sr16_38000001261C", Context.MODE_PRIVATE)
        displayPrefs.edit().putBoolean("controls_consent_v2", true).putString("custom_text", "Hello")
            .putBoolean("notification_consent_v1", true).putBoolean("notifications_enabled", true).putString("notification_packages", "messages.app").apply()
        val mouse = AndroidSmartRing.get(context); val display = AndroidSmartRing.getDisplay(context)
        assertNotSame(mouse, display); assertSame(mouse, AndroidSmartRing.get(context))
        assertSame(display, AndroidSmartRing.getDisplay(context))
        assertEquals(RingProfile.R08, mouse.state.value.profile)
        assertEquals(.75f, mouse.state.value.distance, .001f)
        assertFalse(mouse.state.value.paused); assertEquals("original-mouse", mouse.verifiedDescriptor)
        assertEquals(RingAction.CLICK, mouse.state.value.mappings["Single tap"])
        assertEquals("Hello", display.state.value.sr16.customText)
        assertTrue(display.state.value.sr16.notificationsEnabled)
        assertFalse(display.state.value.controlsConsent); assertTrue(display.state.value.paused)
        display.setControlsConsent(true); display.setPaused(false)
        assertFalse(display.state.value.controlsConsent); assertTrue(display.state.value.paused)
        display.setSr16CustomText("Display only")
        assertEquals("Display only", displayPrefs.getString("custom_text", null))
        assertFalse(mousePrefs.contains("custom_text")); assertFalse(mouse.state.value.paused)
        display.setSr16MediaEnabled(true)
        assertTrue(display.state.value.sr16.mediaEnabled)
        assertTrue(displayPrefs.getBoolean("media_enabled", false))
        assertFalse(mousePrefs.contains("media_enabled")); assertFalse(mouse.state.value.paused)
    }
    @Test fun explicitDisplayFileWinsAndMalformedMetadataNeverSelectsMouseSecrets() {
        assertEquals("smart_ring", ringRoleSettingsFile(RingProfile.R08, "smart_ring_sr16_38000001261C", "smart_ring_sr16"))
        assertEquals("smart_ring_sr16_38000001261C", ringRoleSettingsFile(RingProfile.SR16, "smart_ring_sr16_38000001261C", "smart_ring_sr16"))
        assertEquals("smart_ring_sr16", ringRoleSettingsFile(RingProfile.SR16, "../smart_ring", "smart_ring"))
    }
    @Test fun disconnectingDisplayDoesNotCloseMouseTransportOrChangeItsVerification() {
        val mouse = AndroidSmartRing.get(context); val display = AndroidSmartRing.getDisplay(context)
        val mouseGatt = mock(BluetoothGatt::class.java); val displayGatt = mock(BluetoothGatt::class.java)
        val field = AndroidSmartRing::class.java.getDeclaredField("gatt").apply { isAccessible = true }
        field.set(mouse, mouseGatt); field.set(display, displayGatt)
        mouse.state.value = mouse.state.value.copy(connected = true, verifiedGestures = setOf("Single tap"))
        display.state.value = display.state.value.copy(connected = true)
        display.disconnect()
        verify(displayGatt).disconnect(); verify(displayGatt).close()
        verifyNoInteractions(mouseGatt)
        assertTrue(mouse.state.value.connected); assertEquals(setOf("Single tap"), mouse.state.value.verifiedGestures)
        assertFalse(display.state.value.connected)
    }
    @Test fun scanningForDisplayKeepsBothExistingLinks() {
        val mouse = AndroidSmartRing.get(context); val display = AndroidSmartRing.getDisplay(context)
        val mouseGatt = mock(BluetoothGatt::class.java); val displayGatt = mock(BluetoothGatt::class.java)
        val field = AndroidSmartRing::class.java.getDeclaredField("gatt").apply { isAccessible = true }
        field.set(mouse, mouseGatt); field.set(display, displayGatt)
        mouse.state.value = mouse.state.value.copy(connected = true)
        display.state.value = display.state.value.copy(connected = true)
        shadowOf(context).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT, android.Manifest.permission.BLUETOOTH_SCAN)
        shadowOf(android.bluetooth.BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
        display.scan()
        assertTrue(mouse.state.value.connected); assertTrue(display.state.value.connected)
        verifyNoInteractions(mouseGatt, displayGatt)
    }
    @Test fun legacySr16InputCannotDispatchToOrCancelMouseService() {
        val display = AndroidSmartRing.getDisplay(context)
        val service = mock(RingAccessibilityService::class.java)
        val instance = RingAccessibilityService::class.java.getDeclaredField("instance").apply { isAccessible = true }
        instance.set(null, service)
        try {
            display.state.value = display.state.value.copy(connected = true, sr16 = Sr16State(hidMode = 3))
            val receive = AndroidSmartRing::class.java.getDeclaredMethod("receiveSr16", Sr16Frame::class.java).apply { isAccessible = true }
            receive.invoke(display, Sr16Frame(1, Sr16Protocol.body(4, 2, 0, 3)))
            display.disconnect()
            verifyNoInteractions(service)
        } finally { instance.set(null, null) }
    }
    @Test fun notificationRoutingUsesDisplayEvenWhileMouseSettingsAreActive() {
        val mouse = mock(AndroidSmartRing::class.java); val display = mock(AndroidSmartRing::class.java)
        singleton("singleton", mouse); singleton("displaySingleton", display)
        val state = RingState(profile = RingProfile.SR16, connected = true, sr16 = Sr16State(
            notificationConsent = true, notificationsEnabled = true, notificationPackages = context.packageName,
            notificationTextBytes = 102, capabilities = Sr16Capabilities(notifications = true)))
        `when`(display.state).thenReturn(MutableStateFlow(state)); `when`(display.hasNotificationAccess()).thenReturn(true)
        val service = Robolectric.buildService(RingNotificationService::class.java).create().get()
        val notification = Notification.Builder(context, "test").setContentTitle("Private title").setContentText("Private body").build()
        val sbn = mock(StatusBarNotification::class.java)
        `when`(sbn.notification).thenReturn(notification); `when`(sbn.packageName).thenReturn(context.packageName)
        shadowOf(service.getSystemService(android.app.KeyguardManager::class.java)).setIsDeviceLocked(false)
        service.onNotificationPosted(sbn); shadowOf(Looper.getMainLooper()).idle()
        val sent = mockingDetails(display).invocations.filter { it.method.name == "sendRingNotification" }
        assertEquals(1, sent.size)
        assertEquals(context.packageName, sent.single().arguments[0])
        assertEquals("New notification", sent.single().arguments[2])
        assertFalse(sent.single().arguments.contains("Private title"))
        assertFalse(sent.single().arguments.contains("Private body"))
        verifyNoInteractions(mouse)
    }
}
