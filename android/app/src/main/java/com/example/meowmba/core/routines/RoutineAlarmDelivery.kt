package com.example.meowmba.core.routines

import com.example.meowmba.core.database.RoutineEntity

/** Separates queued-broadcast policy from Android/Room so the disable race is testable. */
object RoutineAlarmDelivery {
    enum class Outcome { DISABLED_OR_MISSING, UNSCHEDULED, INVALID_SCHEDULE, DELIVERED }

    suspend fun deliver(
        id: Long,
        load: suspend (Long) -> RoutineEntity?,
        rearm: (RoutineEntity) -> Unit,
        cancel: (Long) -> Unit,
        launch: (Long) -> Unit,
    ): Outcome {
        val routine = load(id)
        if (routine == null || !routine.enabled) {
            cancel(id)
            return Outcome.DISABLED_OR_MISSING
        }
        if (RoutineScheduleValidation.validationError(routine) != null) {
            cancel(id)
            return Outcome.INVALID_SCHEDULE
        }
        if (!RoutineScheduleValidation.hasSchedule(routine)) {
            cancel(id)
            return Outcome.UNSCHEDULED
        }
        rearm(routine)
        // A disable/delete committed while rearming must cancel that stale
        // alarm and must not bring the Activity forward. runRoutine rechecks
        // enabled again at execution, covering a later disable before actions.
        val current = load(id)
        if (current == null || !current.enabled) {
            cancel(id)
            return Outcome.DISABLED_OR_MISSING
        }
        if (RoutineScheduleValidation.validationError(current) != null) {
            cancel(id)
            return Outcome.INVALID_SCHEDULE
        }
        if (!RoutineScheduleValidation.hasSchedule(current)) {
            cancel(id)
            return Outcome.UNSCHEDULED
        }
        launch(id)
        return Outcome.DELIVERED
    }
}
