package com.example.meowmba

import android.app.Application
import android.content.ComponentName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31, 35], application = Application::class)
class DevelopmentRingManifestTest {
    @Test fun developmentNotificationListenerRemainsAnAndroidService() {
        val context = RuntimeEnvironment.getApplication()
        val info = context.packageManager.getServiceInfo(ComponentName(context.packageName,
            "com.example.meowmba.core.ring.RingNotificationService"), 0)
        assertEquals("android.permission.BIND_NOTIFICATION_LISTENER_SERVICE", info.permission)
        assertTrue(info.exported)
        Class.forName("com.example.meowmba.core.ring.RingNotificationService")
    }
}
