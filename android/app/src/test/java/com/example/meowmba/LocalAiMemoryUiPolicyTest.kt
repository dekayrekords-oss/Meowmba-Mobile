package com.example.meowmba

import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.example.meowmba.core.agent.LocalAiPressureEvents
import com.example.meowmba.core.agent.LocalSystemRam
import com.example.meowmba.ui.companion.localAiPressureGuidance
import com.example.meowmba.ui.companion.memoryAppsSettingsIntent
import com.example.meowmba.ui.companion.rememberedHardwareTotal
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LocalAiMemoryUiPolicyTest {
    private val context get() = RuntimeEnvironment.getApplication() as Context
    @Before fun clearFixture() {
        context.getSharedPreferences("local_ai_hardware_v1", Context.MODE_PRIVATE).edit().clear().commit()
        LocalAiPressureEvents.latest.value?.let { LocalAiPressureEvents.dismiss(it.id) }
    }
    @Test fun smallKernelReservationChangesDoNotChurnStoredTier() {
        val total = 4L * 1024 * 1024 * 1024
        assertEquals(total, rememberedHardwareTotal(context, total))
        assertEquals(total, rememberedHardwareTotal(context, total - 50 * 1024 * 1024))
    }
    @Test fun restoredConfigurationRechecksMateriallyDifferentHardware() {
        rememberedHardwareTotal(context, 3L * 1024 * 1024 * 1024)
        val prefs = context.getSharedPreferences("local_ai_hardware_v1", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("automatic_set_prepared", true).putString("automatic_vision_bundle", "old-auto")
            .putString("explicit_vision_bundle", "user-choice").putBoolean("notice_seen", true).commit()
        val larger = 8L * 1024 * 1024 * 1024
        assertEquals(larger, rememberedHardwareTotal(context, larger))
        assertFalse(prefs.contains("automatic_set_prepared"))
        assertFalse(prefs.contains("automatic_vision_bundle"))
        assertFalse(prefs.getBoolean("notice_seen", true))
        assertEquals("user-choice", prefs.getString("explicit_vision_bundle", null))
    }
    @Test fun smallDownwardChangeAcrossFourGibRechecksTierAndPreservesExplicitChoice() {
        val four = 4L * 1024 * 1024 * 1024
        val delta = 64L * 1024 * 1024
        rememberedHardwareTotal(context, four + delta)
        val prefs = context.getSharedPreferences("local_ai_hardware_v1", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("automatic_set_prepared", true).putString("automatic_vision_bundle", "old-auto")
            .putString("explicit_vision_bundle", "user-choice").putBoolean("notice_seen", true).commit()
        assertEquals(four - delta, rememberedHardwareTotal(context, four - delta))
        assertFalse(prefs.contains("automatic_set_prepared"))
        assertFalse(prefs.contains("automatic_vision_bundle"))
        assertFalse(prefs.getBoolean("notice_seen", true))
        assertEquals("user-choice", prefs.getString("explicit_vision_bundle", null))
    }
    @Test fun smallUpwardChangeAcrossFourGibRechecksTier() {
        val four = 4L * 1024 * 1024 * 1024
        val delta = 64L * 1024 * 1024
        rememberedHardwareTotal(context, four - delta)
        assertEquals(four + delta, rememberedHardwareTotal(context, four + delta))
    }
    @Test fun smallChangeToExactlyFourGibUsesConservativeSmallTier() {
        val four = 4L * 1024 * 1024 * 1024
        rememberedHardwareTotal(context, four + 64L * 1024 * 1024)
        assertEquals(four, rememberedHardwareTotal(context, four))
    }
    @Test fun missingSystemTotalDoesNotPersistAnInventedTier() {
        assertEquals(0L, rememberedHardwareTotal(context, 0))
        assertFalse(context.getSharedPreferences("local_ai_hardware_v1", Context.MODE_PRIVATE).contains("total_bytes"))
    }
    @Test fun settingsActionIsUserControlledAppsOverviewWithoutPermissionOrPackageExtras() {
        val intent = memoryAppsSettingsIntent()
        assertEquals(Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS, intent.action)
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, intent.flags)
        assertNull(intent.data); assertNull(intent.component); assertNull(intent.extras)
    }
    @Test fun dismissingStalePressureCannotHideNewerRequest() {
        LocalAiPressureEvents.record("Vision", 2000, 4000, "vision")
        val old = checkNotNull(LocalAiPressureEvents.latest.value)
        LocalAiPressureEvents.record("Text", 1000, 3000, "text")
        val fresh = checkNotNull(LocalAiPressureEvents.latest.value)
        LocalAiPressureEvents.dismiss(old.id)
        assertEquals(fresh, LocalAiPressureEvents.latest.value)
        LocalAiPressureEvents.dismiss(fresh.id)
        assertNull(LocalAiPressureEvents.latest.value)
    }
    @Test fun invalidBudgetDoesNotCreatePressurePrompt() {
        LocalAiPressureEvents.record("", 2000, 4000, "vision")
        LocalAiPressureEvents.record("Vision", 2000, 0, "vision")
        assertNull(LocalAiPressureEvents.latest.value)
    }

    @Test fun pressureGuidanceUsesLatestAvailableAndRequestedBudgetWithoutOtherAppAttribution() {
        val mib = 1024L * 1024
        val request = LocalAiPressureEvents.Block(1, "Local vision", 1024 * mib, 3072 * mib, "vision", 0)
        val guidance = localAiPressureGuidance(request, LocalSystemRam(8 * 1024 * mib, 2048 * mib, false, 200 * mib))
        assertEquals("Local vision needs at least 3072 MiB available RAM.", guidance.requirement)
        assertEquals("Latest Android estimate: 2048 MiB available.", guidance.available)
        assertNull(guidance.platformPressure)
    }

    @Test fun unknownCurrentEstimateDoesNotReuseStaleRefusalBytesAsCurrentRam() {
        val request = LocalAiPressureEvents.Block(1, "Local text", 123L * 1024 * 1024, 3072L * 1024 * 1024, "text", 0)
        val guidance = localAiPressureGuidance(request, null)
        assertTrue(guidance.available.contains("temporarily unavailable"))
        assertFalse(guidance.available.contains("123"))
        assertFalse(guidance.available.contains("0 MiB"))
    }

    @Test fun osPressureIsExplainedEvenWhenTheAvailableNumberExceedsModelBudget() {
        val mib = 1024L * 1024
        val request = LocalAiPressureEvents.Block(1, "Local text", 4096 * mib, 3072 * mib, "text", 0)
        val guidance = localAiPressureGuidance(request, LocalSystemRam(8 * 1024 * mib, 4096 * mib, true, 200 * mib))
        assertTrue(checkNotNull(guidance.platformPressure).contains("Android also reports memory pressure"))
        assertEquals("Latest Android estimate: 4096 MiB available.", guidance.available)
    }

    @Test fun wholeMibFormattingNeverUnderstatesRequiredOrOverstatesAvailableRam() {
        val mib = 1024L * 1024
        val request = LocalAiPressureEvents.Block(1, "Local text", 3 * mib, 3 * mib + 1, "text", 0)
        val guidance = localAiPressureGuidance(request, LocalSystemRam(8 * mib, 4 * mib - 1, false, 1))
        assertEquals("Local text needs at least 4 MiB available RAM.", guidance.requirement)
        assertEquals("Latest Android estimate: 3 MiB available.", guidance.available)
    }
}
