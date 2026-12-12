package com.example.meowmba.core.routines

import android.content.Context
import java.time.DayOfWeek

/**
 * Which days a daily-time routine runs on, for plain-language schedules like "every weekday at 7"
 * or "Mondays and Thursdays at 6pm". Kept beside the routine table (not in it), so the database
 * schema is unchanged; no entry means every day.
 */
object RoutineDays {
    private const val PREFS = "meow_routine_days"
    val WEEKDAYS = setOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY)
    val WEEKEND = setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)

    fun get(context: Context, routineId: Long): Set<DayOfWeek>? =
        decode(context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(routineId.toString(), null))

    fun set(context: Context, routineId: Long, days: Set<DayOfWeek>?) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
            if (days.isNullOrEmpty() || days.size == 7) remove(routineId.toString()) else putString(routineId.toString(), encode(days))
        }.apply()
    }

    internal fun encode(days: Set<DayOfWeek>): String = days.sortedBy { it.value }.joinToString(",") { it.value.toString() }

    internal fun decode(raw: String?): Set<DayOfWeek>? = raw?.split(',')?.mapNotNull { it.trim().toIntOrNull() }
        ?.filter { it in 1..7 }?.map(DayOfWeek::of)?.toSet()?.takeIf { it.isNotEmpty() && it.size < 7 }

    /** "every weekday at 7:00 AM", "Mondays and Thursdays at 6:00 PM", "every 3 hours". */
    fun describe(timeOfDay: String?, intervalMinutes: Int?, days: Set<DayOfWeek>?): String {
        intervalMinutes?.let { m ->
            return when {
                m % 1440 == 0 && m / 1440 > 1 -> "every ${m / 1440} days"
                m % 60 == 0 -> if (m == 60) "every hour" else "every ${m / 60} hours"
                else -> "every $m minutes"
            }
        }
        val time = timeOfDay?.let { " at " + clock(it) }.orEmpty()
        val which = when {
            days == null || days.size == 7 -> "every day"
            days == WEEKDAYS -> "every weekday"
            days == WEEKEND -> "every weekend day"
            days.size == 1 -> "every " + name(days.first())
            else -> days.sortedBy { it.value }.map { name(it) + "s" }.let { it.dropLast(1).joinToString(", ") + " and " + it.last() }
        }
        return which + time
    }

    private fun name(day: DayOfWeek) = day.name.lowercase().replaceFirstChar { it.uppercaseChar() }

    private fun clock(hhmm: String): String {
        val h = hhmm.substring(0, 2).toInt()
        val m = hhmm.substring(3, 5)
        val hour = if (h % 12 == 0) 12 else h % 12
        return "$hour:$m ${if (h < 12) "AM" else "PM"}"
    }
}
