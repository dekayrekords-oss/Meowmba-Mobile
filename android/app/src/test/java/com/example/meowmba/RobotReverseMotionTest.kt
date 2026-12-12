package com.example.meowmba

import com.example.meowmba.core.robot.BodyOutput
import com.example.meowmba.core.robot.BodyProfile
import com.example.meowmba.core.robot.BodySafety
import com.example.meowmba.core.robot.BodyVerb
import com.example.meowmba.core.robot.LooiBleLink
import com.example.meowmba.core.robot.RobotManager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RobotReverseMotionTest {
    @Test
    fun `unverified back is rejected before lease and emits no turn or drive`() = runTest {
        val (manager, recorder) = fixture(reverse = false)

        val result = manager.perform(RobotManager.Motion.BACK)

        assertTrue(result!!.contains("reverse drive is not verified"))
        assertTrue(recorder.verbs.isEmpty())
    }

    @Test
    fun `verified back uses one signed drive and cutoff brake without turn`() = runTest {
        val (manager, recorder) = fixture(reverse = true)
        val job = async { manager.perform(RobotManager.Motion.BACK) }

        advanceTimeBy(899)
        assertEquals(listOf(BodyVerb.Drive(-0.5f)), recorder.verbs)
        advanceTimeBy(1)
        advanceUntilIdle()

        assertEquals("Backed up.", job.await())
        assertEquals(listOf(BodyVerb.Drive(-0.5f), BodyVerb.Brake), recorder.verbs)
        assertFalse(recorder.verbs.any { it is BodyVerb.Turn })
    }

    @Test
    fun `cancelled back still brakes the lease`() = runTest {
        val (manager, recorder) = fixture(reverse = true)
        val job = async { manager.perform(RobotManager.Motion.BACK) }
        runCurrent()
        job.cancel()
        job.join()

        assertEquals(listOf(BodyVerb.Drive(-0.5f), BodyVerb.Brake), recorder.verbs)
        assertFalse(recorder.verbs.any { it is BodyVerb.Turn })
    }

    private fun fixture(reverse: Boolean): Pair<RobotManager, Recorder> {
        val link = mock(LooiBleLink::class.java)
        `when`(link.connected).thenReturn(true)
        val manager = RobotManager()
        RobotManager::class.java.getDeclaredField("bleLink").apply {
            isAccessible = true
            set(manager, link)
        }
        val safety = RobotManager::class.java.getDeclaredField("bodySafety").apply {
            isAccessible = true
        }.get(manager) as BodySafety
        val recorder = Recorder(reverse)
        safety.attach(recorder) { true }
        BodySafety::class.java.getDeclaredField("profile").apply {
            isAccessible = true
            set(safety, BodyProfile.FLOOR)
        }
        return manager to recorder
    }

    private class Recorder(
        override val reverseControlVerified: Boolean,
    ) : BodyOutput {
        override val wheelControlVerified = true
        val verbs = mutableListOf<BodyVerb>()
        override fun neck(pitch: Float) { verbs += BodyVerb.Neck(pitch) }
        override fun turn(speedPercent: Int, ticks: Int, sign: Int) {
            verbs += BodyVerb.Turn(speedPercent, ticks, sign)
        }
        override fun drive(speed: Float) { verbs += BodyVerb.Drive(speed) }
        override fun light(on: Boolean) { verbs += BodyVerb.Light(on) }
        override fun brake() { verbs += BodyVerb.Brake }
    }
}
