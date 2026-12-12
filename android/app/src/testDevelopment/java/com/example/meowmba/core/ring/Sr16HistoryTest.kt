package com.example.meowmba.core.ring

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime

class Sr16HistoryTest {
    @Test fun emptyHistoryIsDifferentFromMalformedHistory() {
        assertEquals(emptyList<Sr16HistorySample>(), sr16History(Sr16Protocol.body(5, 5, 16))!!.second)
        assertNull(sr16History(Sr16Protocol.body(5, 5, 16, 0)))
        assertNull(sr16History(Sr16Protocol.body(5, 99, 16)))
        assertNull(sr16History(Sr16Protocol.body(5, 5, 48)))
    }
    @Test fun samplesUseBigEndianRingClockAndKnownSleepStates() {
        val samples = sr16History(Sr16Protocol.body(5, 5, 16, 0, 0, 1, 0, 4, 0, 0))!!.second
        assertEquals(LocalDateTime.of(2000, 1, 1, 0, 4, 16), samples.single().localTime)
        assertEquals("REM sleep", samples.single().value)
        assertEquals("70 bpm", sr16History(Sr16Protocol.body(5, 3, 16, 0, 0, 1, 0, 70, 0))!!.second.single().value)
        assertTrue(sr16History(Sr16Protocol.body(5, 8, 16, 0, 0, 1, 0, 255, 0))!!.second.isEmpty())
    }
}
