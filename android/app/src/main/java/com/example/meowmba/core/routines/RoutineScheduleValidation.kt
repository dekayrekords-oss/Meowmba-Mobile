package com.example.meowmba.core.routines

import com.example.meowmba.core.database.RoutineEntity

/** Shared by creation, backup validation and scheduling; never normalizes a malformed restored time. */
object RoutineScheduleValidation {
    private val clockTime = Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]")

    fun isValidTime(value: String): Boolean = clockTime.matches(value)

    fun validationError(timeOfDay: String?, intervalMinutes: Int?): String? = when {
        timeOfDay != null && intervalMinutes != null -> "Choose a daily time or an interval, not both."
        timeOfDay != null && !isValidTime(timeOfDay) -> "Daily time must be HH:mm from 00:00 to 23:59."
        intervalMinutes != null && intervalMinutes <= 0 -> "The repeat interval must be positive."
        else -> null
    }

    /** Existing user tools may deliberately have no time set. */
    fun hasSchedule(routine: RoutineEntity): Boolean = routine.timeOfDay != null || routine.intervalMinutes != null

    fun validationError(routine: RoutineEntity): String? =
        validationError(routine.timeOfDay, routine.intervalMinutes)
            ?: if (routine.lastRunAt < 0) "The previous run time must not be negative." else null
}
