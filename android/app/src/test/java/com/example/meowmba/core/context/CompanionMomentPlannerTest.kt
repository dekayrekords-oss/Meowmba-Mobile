package com.example.meowmba.core.context

import com.example.meowmba.core.behavior.DriveVector
import com.example.meowmba.core.integration.VisualWorkingContext
import com.example.meowmba.core.agent.runtime.ClockAnswers
import org.junit.Assert.*
import org.junit.Test

class CompanionMomentPlannerTest {
    @Test fun strictRoutingLeavesOtherRequestsAlone() {
        assertTrue(ClockAnswers.isBareQuestion("what time is it"))
        assertFalse(ClockAnswers.isBareQuestion("what time is it in tokyo"))
        assertFalse(ClockAnswers.isBareQuestion("use qwen 4 to tell me the time"))
        assertFalse(CompanionMomentPlanner.matches("explain how are you in spanish"))
        assertFalse(CompanionMomentPlanner.matches("what are you doing about the outage"))
        assertTrue(CompanionMomentPlanner.matches("how are you feeling"))
    }

    @Test fun quietLowEnergyAndSocialCuesRespectThermalPriority() {
        fun status(d: DriveVector, idle: Long = 0, hot: Boolean = false) =
            CompanionMomentPlanner.answer("how are you", d, idle, hot, false, null)!!
        assertTrue(status(DriveVector(energy = .09f, social = 1f)).contains("easy"))
        assertTrue(status(DriveVector(energy = 1f, social = 1f)).contains("mind"))
        assertTrue(status(DriveVector(), 46 * 60000L).contains("quiet"))
        assertTrue(status(DriveVector(energy = .05f), hot = true).contains("warm"))
    }

    @Test fun projectionHasARealHorizonAndExpires() {
        var now = 50L
        val trace = VisualWorkingContext { now }
        trace.observe(.5f, 0f, .9f, now, true)
        now += 100L
        trace.observe(.72f, 0f, .9f, now, true)
        assertTrue(trace.projection()!!.driftingOut)
        now += 160L
        assertFalse(trace.projection()!!.driftingOut)
        now += 340L
        assertNull(trace.projection())
    }

    @Test fun cameraOffOrUncertainNeverInventsPresence() {
        val trace = VisualWorkingContext { 500L }
        trace.observe(.1f, .2f, .3f, 495L, true)
        assertNull(trace.projection())
        trace.observe(.1f, .2f, .9f, 498L, true)
        assertTrue(trace.projection()!!.centered)
        val text = CompanionMomentPlanner.answer("am i centered", DriveVector(), 0, false, false, trace.projection())
        assertTrue(text!!.contains("off"))
        trace.clear()
        assertNull(trace.projection())
    }
}
