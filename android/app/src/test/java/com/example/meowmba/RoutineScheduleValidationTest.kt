package com.example.meowmba

import com.example.meowmba.core.database.RoutineEntity
import com.example.meowmba.core.routines.RoutineScheduleValidation
import com.example.meowmba.core.routines.RoutineScheduler
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.TimeZone

class RoutineScheduleValidationTest {
    @Test fun strictClockTimeRejectsMalformedAndOutOfRangeRestores() {
        for (value in listOf("00:00", "08:05", "23:59")) assertTrue(value, RoutineScheduleValidation.isValidTime(value))
        for (value in listOf("", "8:05", "08:5", "24:00", "23:60", "-1:00", "08:00:00", "08:00 ", " 08:00", "٠٨:٠٠", "hello")) {
            assertFalse(value, RoutineScheduleValidation.isValidTime(value))
            assertEquals(0L, RoutineScheduler.nextTrigger(RoutineEntity(name = "restored", timeOfDay = value), 1_000_000))
        }
    }

    @Test fun unscheduledToolsArePreservedAndSchedulesCannotBeAmbiguousOrNonpositive() {
        assertNull(RoutineScheduleValidation.validationError("08:00", null))
        assertNull(RoutineScheduleValidation.validationError(null, 1))
        assertNull(RoutineScheduleValidation.validationError(null, null))
        assertEquals(0L, RoutineScheduler.nextTrigger(RoutineEntity(name = "no time set"), 1_000_000))
        assertNotNull(RoutineScheduleValidation.validationError("08:00", 10))
        assertNotNull(RoutineScheduleValidation.validationError(null, 0))
        assertNotNull(RoutineScheduleValidation.validationError(null, -1))
        assertNotNull(RoutineScheduleValidation.validationError(RoutineEntity(name = "bad", intervalMinutes = 1, lastRunAt = -1)))
    }

    @Test(timeout = 1_000) fun oldOneMinuteIntervalCatchesUpWithoutAnUnboundedLoop() {
        val now = 1_793_145_600_000L
        val trigger = RoutineScheduler.nextTrigger(RoutineEntity(name = "old", intervalMinutes = 1, lastRunAt = 1), now)
        assertTrue(trigger > now)
        assertTrue(trigger - now <= 60_000)
        assertEquals(1L, trigger % 60_000)
    }

    @Test fun overflowIsQuarantinedRatherThanWrappingOrLooping() {
        assertEquals(0L, RoutineScheduler.nextTrigger(RoutineEntity(name = "overflow", intervalMinutes = 1, lastRunAt = Long.MAX_VALUE), 1_000))
        assertEquals(0L, RoutineScheduler.nextTrigger(RoutineEntity(name = "overflow", intervalMinutes = Int.MAX_VALUE), Long.MAX_VALUE - 1))
    }

    @Test fun dailyTriggerRecalculatesInTheSuppliedTimezoneWithoutChangingGlobalSettings() {
        val now = Instant.parse("2026-10-27T06:00:00Z").toEpochMilli()
        val routine = RoutineEntity(name = "daily", timeOfDay = "08:00")
        assertEquals(Instant.parse("2026-10-27T12:00:00Z").toEpochMilli(),
            RoutineScheduler.nextTrigger(routine, now, TimeZone.getTimeZone("America/New_York")))
        assertEquals(Instant.parse("2026-10-27T15:00:00Z").toEpochMilli(),
            RoutineScheduler.nextTrigger(routine, now, TimeZone.getTimeZone("America/Los_Angeles")))
    }

    @Test fun springGapUsesTheNextValidOffsetAndDailyEqualityRollsForward() {
        val zone = ZoneId.of("America/New_York")
        val now = LocalDateTime.of(2026, 3, 8, 1, 45).atZone(zone).toInstant().toEpochMilli()
        val at = RoutineScheduler.nextTrigger(RoutineEntity(name = "gap", timeOfDay = "02:30"), now, TimeZone.getTimeZone(zone))
        assertEquals(LocalDateTime.of(2026, 3, 8, 3, 30).atZone(zone).toInstant().toEpochMilli(), at)
        val equal = Instant.parse("2026-10-27T08:00:00Z").toEpochMilli()
        assertEquals(Instant.parse("2026-10-28T08:00:00Z").toEpochMilli(),
            RoutineScheduler.nextTrigger(RoutineEntity(name = "daily", timeOfDay = "08:00"), equal, TimeZone.getTimeZone("UTC")))
    }
}
