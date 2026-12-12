package com.example.meowmba.core.robot

import com.example.meowmba.ui.companion.CompanionEmotion
import com.example.meowmba.ui.companion.LumenInput
import com.example.meowmba.ui.companion.LumenRig

/**
 * Offline emotion intent sampled from a neutral Lumen rig. The visible rig can
 * retain prior velocity, gaze and live inputs, so this is not its measured pose.
 * BodyScheduler applies the existing neck speed limits within a fenced lease;
 * neither this projection nor a preview grants physical actuator access.
 */
object LumenEmotionBodyMap {
    const val DURATION_MS = 4_500L
    private const val SAMPLE_MS = 250
    fun cues(emotion: CompanionEmotion): List<BodyCue> {
        val rig = LumenRig(731)
        val out = ArrayList<BodyCue>(DURATION_MS.toInt() / SAMPLE_MS + 1)
        var previous = 0f
        var nextSample = SAMPLE_MS
        val totalTicks = (DURATION_MS * 120L / 1000L).toInt()
        for (tick in 0..totalTicks) {
            val at = tick * 1000L / 120L
            val frame = rig.step(at / 1000f, LumenInput(emotionPreview = emotion))
            if (at >= nextSample && at < DURATION_MS) {
                val raw = frame.headY / .3f
                if (!raw.isFinite()) return listOf(BodyCue(0, BodyVerb.Brake))
                val pitch = raw.coerceIn(-RobotManager.NECK_RANGE, RobotManager.NECK_RANGE)
                if (pitch != previous) out += BodyCue(at.toInt(), BodyVerb.Neck(pitch))
                nextSample += SAMPLE_MS
                previous = pitch
            }
        }
        out += BodyCue(DURATION_MS.toInt(), BodyVerb.Brake)
        return out
    }
}
