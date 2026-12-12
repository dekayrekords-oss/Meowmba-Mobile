package com.example.meowmba

import android.app.AlarmManager
import android.content.Intent
import com.example.meowmba.core.database.RoutineEntity
import com.example.meowmba.core.routines.RoutineReschedulePolicy
import org.junit.Assert.*
import org.junit.Test

class RoutineReschedulePolicyTest {
    private val daily = RoutineEntity(id = 1, name = "daily", timeOfDay = "08:00")
    private val interval = RoutineEntity(id = 2, name = "interval", intervalMinutes = 10)
    private val disabled = daily.copy(id = 3, enabled = false)

    @Test fun timezoneChangeOnlyRearmsEnabledDailyRoutines() {
        assertEquals(listOf(daily), RoutineReschedulePolicy.candidates(Intent.ACTION_TIMEZONE_CHANGED, listOf(daily, interval, disabled)))
    }

    @Test fun bootClockChangeAndExplicitAccessGrantReconcileAllEnabledSchedules() {
        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_TIME_CHANGED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED)) {
            assertEquals(action, listOf(daily, interval), RoutineReschedulePolicy.candidates(action, listOf(daily, interval, disabled)))
        }
    }

    @Test fun unrelatedBroadcastsCannotTriggerRescheduling() {
        assertFalse(RoutineReschedulePolicy.handles(null))
        assertTrue(RoutineReschedulePolicy.candidates("unrelated.action", listOf(daily)).isEmpty())
    }
}
