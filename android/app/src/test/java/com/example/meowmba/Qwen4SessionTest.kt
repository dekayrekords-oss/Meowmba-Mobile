package com.example.meowmba

import com.example.meowmba.core.prepared.OfflineQwen4Model
import org.junit.Assert.assertEquals
import org.junit.Test

class Qwen4SessionTest {
    @Test fun theExpertCacheGrowsWithThePhonesMemory() {
        val gib = 1_073_741_824L
        assertEquals(3072, OfflineQwen4Model.expertCacheCeilingMb(11 * gib, false))
        assertEquals(2048, OfflineQwen4Model.expertCacheCeilingMb(10 * gib + gib * 83 / 100, false))
        assertEquals(2048, OfflineQwen4Model.expertCacheCeilingMb(8 * gib, false))
        assertEquals(1024, OfflineQwen4Model.expertCacheCeilingMb(6 * gib, false))
        assertEquals(1024, OfflineQwen4Model.expertCacheCeilingMb(16 * gib, true))
    }
}
