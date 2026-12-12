package com.example.meowmba

import com.example.meowmba.core.database.RoutineEntity
import com.example.meowmba.core.routines.RoutineAlarmDelivery
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RoutineAlarmDeliveryTest {
    private val enabled = RoutineEntity(id = 7, name = "test", timeOfDay = "08:00", enabled = true)

    @Test fun queuedDisabledAlarmDoesNotRearmOrLaunch() = runBlocking {
        val events = mutableListOf<String>()
        val result = RoutineAlarmDelivery.deliver(7, { enabled.copy(enabled = false) },
            { events += "rearm" }, { events += "cancel:$it" }, { events += "launch" })
        assertEquals(RoutineAlarmDelivery.Outcome.DISABLED_OR_MISSING, result)
        assertEquals(listOf("cancel:7"), events)
    }

    @Test fun deletedQueuedAlarmDoesNotLaunch() = runBlocking {
        val events = mutableListOf<String>()
        RoutineAlarmDelivery.deliver(7, { null }, { events += "rearm" }, { events += "cancel:$it" }, { events += "launch" })
        assertEquals(listOf("cancel:7"), events)
    }

    @Test fun toolWhoseScheduleWasRemovedCannotLaunchFromAnOldQueuedAlarm() = runBlocking {
        val events = mutableListOf<String>()
        val result = RoutineAlarmDelivery.deliver(7, { enabled.copy(timeOfDay = null) },
            { events += "rearm" }, { events += "cancel:$it" }, { events += "launch" })
        assertEquals(RoutineAlarmDelivery.Outcome.UNSCHEDULED, result)
        assertEquals(listOf("cancel:7"), events)
    }

    @Test fun invalidRestoredAlarmIsQuarantinedBeforeAnyLaunch() = runBlocking {
        val events = mutableListOf<String>()
        val result = RoutineAlarmDelivery.deliver(7, { enabled.copy(timeOfDay = "99:99") },
            { events += "rearm" }, { events += "cancel:$it" }, { events += "launch" })
        assertEquals(RoutineAlarmDelivery.Outcome.INVALID_SCHEDULE, result)
        assertEquals(listOf("cancel:7"), events)
    }

    @Test fun disableCommittedDuringRearmCancelsStaleAlarmAndDoesNotLaunch() = runBlocking {
        val events = mutableListOf<String>()
        var current = enabled
        val result = RoutineAlarmDelivery.deliver(7, { current },
            { events += "rearm"; current = current.copy(enabled = false) },
            { events += "cancel:$it" }, { events += "launch" })
        assertEquals(RoutineAlarmDelivery.Outcome.DISABLED_OR_MISSING, result)
        assertEquals(listOf("rearm", "cancel:7"), events)
    }

    @Test fun enabledRoutineRearmsBeforeOneLaunch() = runBlocking {
        val events = mutableListOf<String>()
        val result = RoutineAlarmDelivery.deliver(7, { enabled },
            { events += "rearm:${it.id}" }, { events += "cancel:$it" }, { events += "launch:$it" })
        assertEquals(RoutineAlarmDelivery.Outcome.DELIVERED, result)
        assertEquals(listOf("rearm:7", "launch:7"), events)
    }
}
