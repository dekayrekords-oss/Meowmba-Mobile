package com.example.meowmba

import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.example.meowmba.core.database.RoutineEntity
import com.example.meowmba.core.routines.RoutineScheduler
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.*
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RoutineSchedulingStatusTest {
    private val manager = mock(AlarmManager::class.java)
    private val context = object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
        override fun getSystemService(name: String): Any? = if (name == Context.ALARM_SERVICE) manager else super.getSystemService(name)
    }
    private val routine = RoutineEntity(id = 7, name = "test", timeOfDay = "08:00")

    @Test fun exactAlarmDenialIsReturnedAndCannotBeReportedAsScheduled() {
        `when`(manager.canScheduleExactAlarms()).thenReturn(false)
        val result = RoutineScheduler.schedule(context, routine)
        assertEquals(RoutineScheduler.ScheduleResult.NeedsExactAlarmAccess, result)
        assertTrue(RoutineScheduler.statusDetail(result)!!.contains("access"))
        verify(manager, never()).setExactAndAllowWhileIdle(anyInt(), anyLong(), any(PendingIntent::class.java))
    }

    @Test fun revocationBetweenPermissionCheckAndDispatchReturnsNeedsAccess() {
        `when`(manager.canScheduleExactAlarms()).thenReturn(true)
        doThrow(SecurityException("revoked")).`when`(manager)
            .setExactAndAllowWhileIdle(anyInt(), anyLong(), any(PendingIntent::class.java))
        assertEquals(RoutineScheduler.ScheduleResult.NeedsExactAlarmAccess, RoutineScheduler.schedule(context, routine))
    }

    @Test fun malformedAndDisabledRowsCannotArmAnAlarm() {
        val invalid = RoutineScheduler.schedule(context, routine.copy(timeOfDay = "25:99"))
        assertTrue(invalid is RoutineScheduler.ScheduleResult.InvalidSchedule)
        assertEquals(RoutineScheduler.ScheduleResult.Disabled, RoutineScheduler.schedule(context, routine.copy(enabled = false)))
        verify(manager, never()).setExactAndAllowWhileIdle(anyInt(), anyLong(), any(PendingIntent::class.java))
    }

    @Test fun batchReturnsEachRowsActualSchedulingOutcome() {
        `when`(manager.canScheduleExactAlarms()).thenReturn(true)
        val result = RoutineScheduler.scheduleAll(context, listOf(routine,
            routine.copy(id = 8, enabled = false), routine.copy(id = 9, timeOfDay = "bad")))
        assertTrue(result[7] is RoutineScheduler.ScheduleResult.Scheduled)
        assertEquals(RoutineScheduler.ScheduleResult.Disabled, result[8])
        assertTrue(result[9] is RoutineScheduler.ScheduleResult.InvalidSchedule)
        verify(manager, times(1)).setExactAndAllowWhileIdle(anyInt(), anyLong(), any(PendingIntent::class.java))
    }

    @Test fun settingsNavigationIsOnlyAnIntentForThisPackage() {
        val intent = RoutineScheduler.exactAlarmSettingsIntent(context)
        assertEquals(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, intent.action)
        assertEquals("package:${context.packageName}", intent.data.toString())
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
