package com.example.meowmba.core.thermal

import android.os.PowerManager
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.*

class ThermalGovernorTest {
    private var nowMs = 0L

    @Before fun setup() {
        ThermalGovernor.uninstall()
        nowMs = 0L
        ThermalGovernor.resetForTest { nowMs }
    }

    private fun status(status: Int, atMs: Long) {
        nowMs = atMs
        ThermalGovernor.apply(status, nowMs)
    }

    /**
     * The governor is a process-wide singleton and [ThermalGovernor.pollIntervalScale]
     * feeds RoadFeedPoller's delay. Leaving a tier behind would silently change
     * timing in unrelated tests, so every test cleans up.
     */
    @After fun tearDown() {
        ThermalGovernor.uninstall()
        ThermalGovernor.resetForTest()
    }

    @Test fun `cached tier does not query a failed fallback or relax from stale cool data`() {
        val power = mock(PowerManager::class.java)
        `when`(power.currentThermalStatus).thenThrow(SecurityException("synthetic unavailable reading"))
        ThermalGovernor::class.java.getDeclaredField("power").apply { isAccessible = true }
            .set(null, power)
        status(PowerManager.THERMAL_STATUS_SEVERE, 0L)
        status(PowerManager.THERMAL_STATUS_NONE, 1L)
        nowMs = 120_000L
        assertEquals(ThermalTier.SURVIVAL, ThermalGovernor.currentTier())
        assertFalse(ThermalGovernor.allowAlwaysOnMic())
        verifyNoInteractions(power)
    }

    @Test fun `status maps to tiers with severe as the cutoff for dropping the mic`() {
        assertEquals(ThermalTier.NORMAL, ThermalGovernor.tierFor(PowerManager.THERMAL_STATUS_NONE))
        assertEquals(ThermalTier.NORMAL, ThermalGovernor.tierFor(PowerManager.THERMAL_STATUS_LIGHT))
        assertEquals(ThermalTier.ECONOMY, ThermalGovernor.tierFor(PowerManager.THERMAL_STATUS_MODERATE))
        assertEquals(ThermalTier.SURVIVAL, ThermalGovernor.tierFor(PowerManager.THERMAL_STATUS_SEVERE))
        assertEquals(ThermalTier.SURVIVAL, ThermalGovernor.tierFor(PowerManager.THERMAL_STATUS_CRITICAL))
        assertEquals(ThermalTier.SURVIVAL, ThermalGovernor.tierFor(PowerManager.THERMAL_STATUS_EMERGENCY))
    }

    @Test fun `escalation is immediate so a hot device drops load now`() {
        status(PowerManager.THERMAL_STATUS_SEVERE, 1_000L)
        assertEquals(ThermalTier.SURVIVAL, ThermalGovernor.currentTier())
        assertFalse(ThermalGovernor.allowAlwaysOnMic())
    }

    @Test fun `recovery waits out the cooldown instead of flapping`() {
        status(PowerManager.THERMAL_STATUS_SEVERE, 1_000L)
        assertEquals(ThermalTier.SURVIVAL, ThermalGovernor.currentTier())

        // A device sitting exactly on the threshold reports cool for one sample.
        // Restarting the microphone on that would cost more heat than waiting.
        status(PowerManager.THERMAL_STATUS_NONE, 2_000L)
        assertEquals(ThermalTier.SURVIVAL, ThermalGovernor.currentTier())
        status(PowerManager.THERMAL_STATUS_NONE, 61_000L)
        assertEquals(ThermalTier.SURVIVAL, ThermalGovernor.currentTier())
        status(PowerManager.THERMAL_STATUS_NONE, 62_000L)
        assertEquals(ThermalTier.NORMAL, ThermalGovernor.currentTier())
        assertTrue(ThermalGovernor.allowAlwaysOnMic())
    }

    @Test fun `a relapse during cooldown cancels the recovery clock`() {
        status(PowerManager.THERMAL_STATUS_SEVERE, 1_000L)
        status(PowerManager.THERMAL_STATUS_NONE, 2_000L)
        status(PowerManager.THERMAL_STATUS_SEVERE, 3_000L)
        assertEquals(ThermalTier.SURVIVAL, ThermalGovernor.currentTier())
        // 62s of reported cool, but the clock restarted at 3_000L, so still hot.
        status(PowerManager.THERMAL_STATUS_NONE, 65_000L)
        assertEquals(ThermalTier.SURVIVAL, ThermalGovernor.currentTier())
    }

    @Test fun `moderate backsoff polls and speech gate but keeps the mic`() {
        assertEquals(1, ThermalGovernor.pollIntervalScale())
        assertEquals(1.0f, ThermalGovernor.asrGateScale(), 0.001f)
        assertTrue(ThermalGovernor.allowDecorativeAnimation())

        status(PowerManager.THERMAL_STATUS_MODERATE, 10_000L)
        assertEquals(ThermalTier.ECONOMY, ThermalGovernor.currentTier())
        assertEquals(3, ThermalGovernor.pollIntervalScale())
        assertEquals(2.0f, ThermalGovernor.asrGateScale(), 0.001f)
        assertFalse(ThermalGovernor.allowDecorativeAnimation())
        // Voice still has to work at status 2 — only a severe device loses it.
        assertTrue(ThermalGovernor.allowAlwaysOnMic())
    }

    @Test fun `severe suspends the mic and stretches polls hardest`() {
        status(PowerManager.THERMAL_STATUS_CRITICAL, 10_000L)
        assertEquals(6, ThermalGovernor.pollIntervalScale())
        assertFalse(ThermalGovernor.allowAlwaysOnMic())
        assertFalse(ThermalGovernor.allowDecorativeAnimation())
    }


    @Test fun `stable cool status recovers without a second platform callback`() {
        status(PowerManager.THERMAL_STATUS_SEVERE, 1_000L)
        status(PowerManager.THERMAL_STATUS_NONE, 2_000L)
        nowMs = 61_999L
        assertEquals(ThermalTier.SURVIVAL, ThermalGovernor.currentTier())
        assertFalse(ThermalGovernor.allowAlwaysOnMic())
        nowMs = 62_000L
        assertEquals(PowerManager.THERMAL_STATUS_NONE, ThermalGovernor.currentStatus())
        assertEquals(ThermalTier.NORMAL, ThermalGovernor.currentTier())
        assertTrue(ThermalGovernor.allowAlwaysOnMic())
        assertEquals(1, ThermalGovernor.pollIntervalScale())
        assertEquals(1.0f, ThermalGovernor.asrGateScale(), 0.001f)
        assertTrue(ThermalGovernor.allowDecorativeAnimation())
    }

    @Test fun `stable moderate status recovers only to economy after the full cooldown`() {
        status(PowerManager.THERMAL_STATUS_SEVERE, 1_000L)
        status(PowerManager.THERMAL_STATUS_MODERATE, 2_000L)
        nowMs = 61_999L
        assertFalse(ThermalGovernor.allowAlwaysOnMic())
        nowMs = 62_000L
        assertTrue(ThermalGovernor.allowAlwaysOnMic())
        assertEquals(ThermalTier.ECONOMY, ThermalGovernor.currentTier())
        assertEquals(3, ThermalGovernor.pollIntervalScale())
        assertEquals(2.0f, ThermalGovernor.asrGateScale(), 0.001f)
        assertFalse(ThermalGovernor.allowDecorativeAnimation())
    }

    @Test fun `reheating cancels pending lazy recovery and starts a fresh cooldown`() {
        status(PowerManager.THERMAL_STATUS_SEVERE, 1_000L)
        status(PowerManager.THERMAL_STATUS_NONE, 2_000L)
        nowMs = 61_999L
        assertEquals(ThermalTier.SURVIVAL, ThermalGovernor.currentTier())
        status(PowerManager.THERMAL_STATUS_CRITICAL, 62_000L)
        nowMs = 200_000L
        assertFalse(ThermalGovernor.allowAlwaysOnMic())
        status(PowerManager.THERMAL_STATUS_LIGHT, 201_000L)
        nowMs = 260_999L
        assertEquals(ThermalTier.SURVIVAL, ThermalGovernor.currentTier())
        nowMs = 261_000L
        assertEquals(ThermalTier.NORMAL, ThermalGovernor.currentTier())
    }

    @Test fun `monotonic zero is a valid cooldown start not an unset sentinel`() {
        status(PowerManager.THERMAL_STATUS_EMERGENCY, 0L)
        status(PowerManager.THERMAL_STATUS_NONE, 0L)
        nowMs = 59_999L
        assertFalse(ThermalGovernor.allowAlwaysOnMic())
        nowMs = 60_000L
        assertTrue(ThermalGovernor.allowAlwaysOnMic())
    }

    @Test fun `severe callbacks during lazy recovery preserve the hard stop`() {
        for (hot in listOf(PowerManager.THERMAL_STATUS_SEVERE,
                PowerManager.THERMAL_STATUS_CRITICAL, PowerManager.THERMAL_STATUS_EMERGENCY,
                PowerManager.THERMAL_STATUS_SHUTDOWN)) {
            ThermalGovernor.resetForTest { nowMs }
            status(hot, 1_000L)
            status(PowerManager.THERMAL_STATUS_LIGHT, 2_000L)
            status(hot, 62_000L)
            nowMs = 122_000L
            assertEquals(ThermalTier.SURVIVAL, ThermalGovernor.currentTier())
            assertFalse(ThermalGovernor.allowAlwaysOnMic())
            assertEquals(6, ThermalGovernor.pollIntervalScale())
        }
    }

    @Test fun `cool default leaves every consumer at full rate`() {
        ThermalGovernor.resetForTest()
        assertEquals(ThermalTier.NORMAL, ThermalGovernor.currentTier())
        assertEquals(1, ThermalGovernor.pollIntervalScale())
        assertTrue(ThermalGovernor.allowAlwaysOnMic())
        assertTrue(ThermalGovernor.allowDecorativeAnimation())
    }
}
