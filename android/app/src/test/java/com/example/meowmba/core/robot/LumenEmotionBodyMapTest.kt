package com.example.meowmba.core.robot

import com.example.meowmba.ui.companion.CompanionEmotion
import com.example.meowmba.ui.companion.LumenInput
import com.example.meowmba.ui.companion.LumenRig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LumenEmotionBodyMapTest {
    @Test fun liveLeaseRetainsNeckSpeedLimitsAndExactStopTime() = runTest {
        val writes = mutableListOf<Pair<Long, BodyVerb>>()
        val output = object : BodyOutput {
            override val wheelControlVerified = true // Synthetic destination; no Bluetooth.
            override fun neck(pitch: Float) { writes += testScheduler.currentTime to BodyVerb.Neck(pitch) }
            override fun profiledNeck(pitch: Float) { writes += testScheduler.currentTime to BodyVerb.Neck(pitch, true) }
            override fun turn(speedPercent: Int, ticks: Int, sign: Int) { fail("Emotion preview must not turn wheels") }
            override fun drive(speed: Float) { fail("Emotion preview must not drive wheels") }
            override fun light(on: Boolean) { fail("Emotion preview must not infer lights") }
            override fun brake() { writes += testScheduler.currentTime to BodyVerb.Brake }
        }
        val gate = BodySafety { testScheduler.currentTime }
        gate.attach(output)
        val raw = LumenEmotionBodyMap.cues(CompanionEmotion.SURPRISED)
        BodyScheduler(this, gate).play(raw)
        advanceUntilIdle()
        val expected = BodyNeckProfile.expand(raw).map { it.atMs.toLong() to it.verb }
        assertEquals(expected, writes)
        assertEquals(LumenEmotionBodyMap.DURATION_MS to BodyVerb.Brake, writes.last())
        val neck = writes.filter { it.second is BodyVerb.Neck }
        assertTrue(neck.isNotEmpty())
        neck.zipWithNext().forEach { (first, second) ->
            val travel = kotlin.math.abs((second.second as BodyVerb.Neck).pitch - (first.second as BodyVerb.Neck).pitch)
            assertTrue(travel <= (second.first - first.first) / 1000f * .7f / 1.875f + .00001f)
        }
    }
    @Test fun everyPreviewIsBoundedAndEndsWithBrake() {
        for (emotion in CompanionEmotion.entries) {
            val cues = LumenEmotionBodyMap.cues(emotion)
            assertTrue(cues.isNotEmpty())
            assertEquals(BodyCue(4500, BodyVerb.Brake), cues.last())
            cues.filter { it.verb is BodyVerb.Neck }.forEach { cue ->
                assertTrue((cue.verb as BodyVerb.Neck).pitch in -RobotManager.NECK_RANGE..RobotManager.NECK_RANGE)
                assertTrue(cue.atMs < LumenEmotionBodyMap.DURATION_MS)
            }
        }
    }
    @Test fun retainedTargetsMatchDenseLumenTimelineAndEmotionsDiffer() {
        val traces = CompanionEmotion.entries.map { emotion ->
            val expected = LumenRig(731); val byTime = mutableMapOf<Int, Float>()
            for (tick in 0..540) {
                val at = tick * 1000L / 120L
                val frame = expected.step(at / 1000f, LumenInput(emotionPreview = emotion))
                if (at in 250L..4250L && at % 250L == 0L) byTime[at.toInt()] =
                    (frame.headY / .3f).coerceIn(-RobotManager.NECK_RANGE, RobotManager.NECK_RANGE)
            }
            val actual = LumenEmotionBodyMap.cues(emotion).filter { it.verb is BodyVerb.Neck }
            actual.forEach { cue -> assertEquals(byTime[cue.atMs]!!, (cue.verb as BodyVerb.Neck).pitch, .0001f) }
            actual.map { (it.verb as BodyVerb.Neck).pitch }
        }
        assertTrue(traces.any { it.isNotEmpty() })
        assertTrue(traces.zipWithNext().any { it.first != it.second })
    }
}
