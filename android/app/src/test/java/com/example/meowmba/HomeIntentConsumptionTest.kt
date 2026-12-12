package com.example.meowmba

import android.content.Intent
import com.example.meowmba.ui.companion.consumeAvatarHomeIntent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HomeIntentConsumptionTest {
    @Test fun pickerReturnDoesNotReplayHomeNavigation() {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).putExtra("pending", "kept")
        assertTrue(consumeAvatarHomeIntent(home))
        assertFalse(consumeAvatarHomeIntent(home))
        assertEquals("kept", home.getStringExtra("pending"))
        assertTrue(consumeAvatarHomeIntent(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)))
    }

    @Test fun ordinaryLauncherAndNotificationAreUnchanged() {
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        assertFalse(consumeAvatarHomeIntent(launcher))
        assertTrue(launcher.hasCategory(Intent.CATEGORY_LAUNCHER))
        assertFalse(consumeAvatarHomeIntent(Intent(Intent.ACTION_VIEW)))
        assertFalse(consumeAvatarHomeIntent(null))
    }
}
