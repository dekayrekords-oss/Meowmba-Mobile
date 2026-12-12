package com.example.meowmba.core.routines

import android.app.AlarmManager
import android.content.Intent
import com.example.meowmba.core.database.RoutineEntity

object RoutineReschedulePolicy {
    fun handles(action: String?): Boolean = action in setOf(
        Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_TIMEZONE_CHANGED,
        Intent.ACTION_TIME_CHANGED, AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED,
    )

    fun candidates(action: String?, routines: List<RoutineEntity>): List<RoutineEntity> {
        if (!handles(action)) return emptyList()
        val dailyOnly = action == Intent.ACTION_TIMEZONE_CHANGED
        return routines.filter { it.enabled && (!dailyOnly || it.timeOfDay != null) }
    }
}
