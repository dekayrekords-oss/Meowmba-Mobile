package com.example.meowmba.core.routines

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.example.meowmba.core.database.RoutineDao
import com.example.meowmba.core.database.RoutineEntity
import java.time.Instant
import java.time.LocalTime
import java.util.TimeZone

/**
 * Phase E routines engine: schedules exact alarms for time-of-day or
 * interval routines. All time math is pure ([nextTrigger]) and unit-tested.
 */
object RoutineScheduler {

    const val EXTRA_ROUTINE_ID = "meowmba.routine_id"

    sealed interface ScheduleResult {
        data class Scheduled(val triggerAtMillis: Long) : ScheduleResult
        data object Disabled : ScheduleResult
        data object Unscheduled : ScheduleResult
        data object NeedsExactAlarmAccess : ScheduleResult
        data object AlarmServiceUnavailable : ScheduleResult
        data class InvalidSchedule(val reason: String) : ScheduleResult
        data class Failed(val reason: String) : ScheduleResult
    }

    /** An enabled switch is not proof an exact alarm was accepted by Android. */
    fun statusDetail(result: ScheduleResult): String? = when (result) {
        is ScheduleResult.Scheduled, ScheduleResult.Disabled, ScheduleResult.Unscheduled -> null
        ScheduleResult.NeedsExactAlarmAccess -> "Needs Alarms & reminders access"
        ScheduleResult.AlarmServiceUnavailable -> "Alarm service is unavailable"
        is ScheduleResult.InvalidSchedule -> "Invalid schedule: ${result.reason}"
        is ScheduleResult.Failed -> "Could not schedule this routine: ${result.reason}"
    }

    /** Construct only; the UI must launch this in response to an explicit user action. */
    fun exactAlarmSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Default templates, seeded once on first run. */
    val DEFAULTS = listOf(
        RoutineEntity(name = "Morning brief", timeOfDay = "08:00", action = "morning_brief", enabled = true),
        RoutineEntity(name = "Memory follow-ups", timeOfDay = "20:00", action = "memory_followup", enabled = true),
    )

    /**
     * Next fire time for [routine] strictly after [now] (epoch millis).
     * Time-of-day routines fire daily; interval routines fire relative to
     * their last run (or now when never run).
     */
    fun nextTrigger(
        routine: RoutineEntity,
        now: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
        /** Days a daily-time routine may run on; null is every day ([RoutineDays]). */
        days: Set<java.time.DayOfWeek>? = null,
    ): Long {
        if (RoutineScheduleValidation.validationError(routine) != null ||
            !RoutineScheduleValidation.hasSchedule(routine) || now < 0) return 0L
        return try {
            routine.timeOfDay?.let { tod ->
                val zone = timeZone.toZoneId()
                val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
                val time = LocalTime.of(tod.substring(0, 2).toInt(), tod.substring(3, 5).toInt())
                // atZone applies the platform's DST gap rule; a daily routine is
                // armed once per local date, rather than twice in an overlap.
                // The first allowed day, today included, whose time is still ahead.
                for (offset in 0L..7L) {
                    val date = today.plusDays(offset)
                    if (days != null && days.isNotEmpty() && date.dayOfWeek !in days) continue
                    val at = date.atTime(time).atZone(zone).toInstant().toEpochMilli()
                    if (at > now) return at
                }
                return 0L
            }
            val interval = checkNotNull(routine.intervalMinutes)
            val base = if (routine.lastRunAt > 0) routine.lastRunAt else now
            val step = Math.multiplyExact(interval.toLong(), 60_000L)
            // Division replaces a potentially multi-billion-iteration catch-up
            // loop for an old restored lastRunAt. Checked arithmetic refuses an
            // impossible timestamp instead of overflowing into an endless loop.
            val periods = if (base > now) 1L else Math.addExact((now - base) / step, 1L)
            Math.addExact(base, Math.multiplyExact(periods, step))
        } catch (_: ArithmeticException) {
            0L
        } catch (_: java.time.DateTimeException) {
            0L
        }
    }

    /** Seed the default templates when the table is empty. */
    suspend fun seedDefaults(dao: RoutineDao) {
        if (dao.count() == 0) DEFAULTS.forEach { dao.insert(it) }
    }

    fun scheduleAll(context: Context, routines: List<RoutineEntity>): Map<Long, ScheduleResult> =
        routines.associate { it.id to schedule(context, it) }

    fun schedule(context: Context, routine: RoutineEntity): ScheduleResult {
        if (!routine.enabled) {
            cancel(context, routine.id)
            return ScheduleResult.Disabled
        }
        RoutineScheduleValidation.validationError(routine)?.let {
            cancel(context, routine.id)
            return ScheduleResult.InvalidSchedule(it)
        }
        if (!RoutineScheduleValidation.hasSchedule(routine)) {
            cancel(context, routine.id)
            return ScheduleResult.Unscheduled
        }
        val at = nextTrigger(routine, System.currentTimeMillis(), days = RoutineDays.get(context, routine.id))
        if (at <= 0L) {
            cancel(context, routine.id)
            return ScheduleResult.InvalidSchedule("The next alarm time is outside the supported range.")
        }
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            ?: return ScheduleResult.AlarmServiceUnavailable
        return try {
            if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) {
                cancel(context, routine.id)
                ScheduleResult.NeedsExactAlarmAccess
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pendingIntent(context, routine.id))
                ScheduleResult.Scheduled(at)
            }
        } catch (_: SecurityException) {
            // Access may be revoked between canScheduleExactAlarms and dispatch.
            cancel(context, routine.id)
            ScheduleResult.NeedsExactAlarmAccess
        } catch (error: RuntimeException) {
            cancel(context, routine.id)
            android.util.Log.w("RoutineScheduler", "Alarm dispatch failed: ${error.javaClass.simpleName}")
            ScheduleResult.Failed("Android did not accept the alarm.")
        }
    }

    fun cancel(context: Context, routineId: Long) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        try { am.cancel(pendingIntent(context, routineId)) }
        catch (_: RuntimeException) { /* Android may revoke access during reconciliation. */ }
    }

    private fun pendingIntent(context: Context, routineId: Long): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            routineId.toInt(),
            Intent(context, RoutineAlarmReceiver::class.java)
                .putExtra(EXTRA_ROUTINE_ID, routineId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
}
