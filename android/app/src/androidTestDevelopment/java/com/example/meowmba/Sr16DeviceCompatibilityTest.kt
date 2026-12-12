package com.example.meowmba

import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import com.example.meowmba.core.ring.*
import org.junit.Assert.*
import org.junit.Test

/** Runs only on the owner's explicitly identified SR16. No voice, account or robot actions. */
class Sr16DeviceCompatibilityTest {
    @Test fun verifyNotificationsAndSensorRole() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val args = InstrumentationRegistry.getArguments()
        val address = args.getString("sr16Address") ?: error("Pass the selected SR16 address explicitly")
        require(address.matches(Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")))
        val verifyBoth = args.getString("verifyBothRings") == "true"
        lateinit var mouse: AndroidSmartRing
        lateinit var ring: AndroidSmartRing
        fun main(action: () -> Unit) = instrumentation.runOnMainSync(action)
        fun waitFor(label: String, timeout: Long = 20_000, condition: () -> Boolean) {
            val until = android.os.SystemClock.elapsedRealtime() + timeout
            while (android.os.SystemClock.elapsedRealtime() < until) {
                if (condition()) return
                Thread.sleep(100)
            }
            error("$label: ${ring.state.value.status} / ${ring.state.value.sr16.status}")
        }
        main {
            mouse = AndroidSmartRing.get(context)
            if (verifyBoth) mouse.restoreConnection()
            ring = AndroidSmartRing.getDisplay(context); ring.scan(); ring.connect(address)
        }
        waitFor("SR16 feature handshake", 30_000) { ring.state.value.connected && ring.state.value.sr16.capabilities != null && ring.state.value.sr16.hidMode == (if (ring.state.value.sr16.mediaEnabled) 3 else 0) && ring.state.value.sr16.schedules.size == 4 && ring.state.value.sr16.ledEnabled != null && !ring.state.value.sr16.busy }
        assertEquals(RingProfile.SR16, ring.state.value.profile)
        assertEquals("2.5.5", ring.state.value.sr16.firmware)
        assertFalse(ring.state.value.controlsConsent)
        val mediaEnabled = ring.state.value.sr16.mediaEnabled
        try {
            for (enabled in listOf(true, false)) {
                main { ring.setSr16MediaEnabled(enabled) }
                waitFor("Media mode confirmed") { !ring.state.value.sr16.busy && ring.state.value.sr16.hidMode == if (enabled) 3 else 0 }
                assertFalse(ring.state.value.controlsConsent)
            }
        } finally {
            main { ring.setSr16MediaEnabled(mediaEnabled) }
            waitFor("Restore media mode") { !ring.state.value.sr16.busy && ring.state.value.sr16.hidMode == if (mediaEnabled) 3 else 0 }
        }
        assertTrue(ring.state.value.sr16.capabilities!!.notifications)
        assertTrue(ring.state.value.sr16.notificationTextBytes > 0)
        assertEquals(4, ring.state.value.sr16.schedules.size)
        if (verifyBoth) {
            waitFor("R08 connected alongside SR16", 30_000) { mouse.state.value.connected }
            assertEquals(RingProfile.R08, mouse.state.value.profile)
            assertNotSame(mouse, ring)
        }
        val led = ring.state.value.sr16.ledEnabled ?: error("LED settings missing")
        val level = ring.state.value.sr16.brightness
        try {
            main { ring.setSr16Brightness(led, if (level == 2) 1 else 2) }
            waitFor("LED read-back") { !ring.state.value.sr16.busy && ring.state.value.sr16.brightness == if (level == 2) 1 else 2 }
        } finally {
            main { ring.setSr16Brightness(led, level) }
            waitFor("Restore LED brightness") { !ring.state.value.sr16.busy && ring.state.value.sr16.brightness == level }
        }
        for ((metric, schedule) in ring.state.value.sr16.schedules) {
            main { ring.setSr16Schedule(metric, schedule) }
            waitFor("${metric.label} schedule round-trip") { !ring.state.value.sr16.busy }
            assertEquals(schedule, ring.state.value.sr16.schedules[metric])
            assertTrue(ring.state.value.sr16.status.contains("confirmed"))
        }
        main { ring.syncSr16Time() }
        waitFor("Time sync acknowledgement") { !ring.state.value.sr16.busy }
        assertTrue(ring.state.value.connected)
        val custom = ring.state.value.sr16.customText
        try {
            main { ring.setSr16CustomText("Meowmba"); ring.sendSr16Text() }
            waitFor("Custom text acknowledgement") { !ring.state.value.sr16.busy }
            assertTrue(ring.state.value.sr16.status, ring.state.value.connected)
        } finally { main { ring.setSr16CustomText(custom) } }
        main { ring.readSr16History() }
        waitFor("Stored records", 30_000) { !ring.state.value.sr16.busy }
        assertEquals(6, ring.state.value.sr16.historyReceived.size)
        if (verifyBoth) {
            assertTrue("R08 stayed connected through SR16 feature checks", mouse.state.value.connected)
            assertTrue("SR16 stayed connected alongside R08", ring.state.value.connected)
        }
        main {
            context.startActivity(Intent(context, SmartRingActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        instrumentation.sendStatus(0, android.os.Bundle().apply {
            putString("sr16", "Firmware/capabilities/media mode on-off read-back/LED/time/text/schedule/history verified")
            putString("dualRing", if (verifyBoth) "Both links stayed connected throughout SR16 checks" else "Not requested")
        })
    }
}
