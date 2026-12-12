package com.example.meowmba

import android.app.Application
import android.content.ComponentName
import android.content.pm.PackageManager
import com.example.meowmba.core.ring.RingProfile
import com.example.meowmba.core.ring.isR08RingName
import com.example.meowmba.core.ring.r08ConnectionName
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Tests the actual Play classpath and manifest, including legacy device names. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31, 35], application = Application::class)
class PlaySr16ExclusionTest {
    @Test fun playContainsOnlyTheR08RoleAndNoDisplayRingRuntime() {
        assertEquals(listOf("R08"), RingProfile.entries.map { it.name })
        val removed = listOf(
            "core.ring.Sr16State", "core.ring.Sr16Protocol", "core.ring.Sr16Session",
            "core.ring.Sr16History", "core.ring.Sr16HistoryKt", "core.ring.Sr16MediaInput",
            "core.ring.RingRolesKt", "core.ring.RingNotificationService",
            "ui.companion.Sr16RingSettingsKt"
        )
        removed.forEach { name ->
            assertThrows("$name must not be compiled into Play", ClassNotFoundException::class.java) {
                Class.forName("com.example.meowmba.$name")
            }
        }
    }

    @Test fun removedRingListenerIsNotAnAndroidComponent() {
        val context = RuntimeEnvironment.getApplication()
        assertThrows(PackageManager.NameNotFoundException::class.java) {
            context.packageManager.getServiceInfo(ComponentName(context.packageName,
                "com.example.meowmba.core.ring.RingNotificationService"), 0)
        }
        // Notification access for the remaining Flow/road/media features stays.
        val shared = context.packageManager.getServiceInfo(ComponentName(context.packageName,
            "com.example.meowmba.core.alerts.RoadAlertListener"), 0)
        assertEquals("android.permission.BIND_NOTIFICATION_LISTENER_SERVICE", shared.permission)
    }

    @Test fun savedOrSelectedDisplayAndUnknownDevicesCannotBecomeR08() {
        listOf("R08", "R08_4D04", "r08-1234", "QRing", "qring ABC").forEach {
            assertTrue("Expected supported mouse ring: $it", isR08RingName(it))
        }
        listOf(null, "", "SR16", "SR16_4D04", "Ring", "NotR08", "R08spoof", "Pixel phone").forEach {
            assertFalse("Unsupported device must not restore or connect: $it", isR08RingName(it))
        }
    }

    @Test fun missingPairingNameUsesOnlyThePreviouslyValidatedSelectedDevice() {
        assertEquals("R08_4D04", r08ConnectionName(null, "R08_4D04", "AA", "AA"))
        assertEquals("QRing", r08ConnectionName(" ", "QRing", "AA", "AA"))
        assertNull(r08ConnectionName(null, "R08_4D04", "AA", "BB"))
        assertNull(r08ConnectionName(null, "SR16", "AA", "AA"))
        assertNull(r08ConnectionName("SR16", "R08_4D04", "AA", "AA"))
        assertNull(r08ConnectionName("Unknown", "R08_4D04", "AA", "AA"))
        assertEquals("R08", r08ConnectionName("R08", null, null, "AA"))
    }
}
