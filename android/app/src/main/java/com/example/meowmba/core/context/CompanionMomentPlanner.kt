package com.example.meowmba.core.context

import com.example.meowmba.core.behavior.DriveVector
import com.example.meowmba.core.integration.VisualWorkingContext

/** Read-only summaries. There is no sensor, actuator, network or speech authority here. */
internal object CompanionMomentPlanner {
    private val status = setOf("how are you", "how are you feeling", "how do you feel",
        "what are you up to", "what are you doing", "how are you doing")
    private val framing = setOf("am i in the frame", "am i centered", "am i in frame", "am i moving out of frame")

    fun matches(normalized: String) = normalized in status || normalized in framing

    fun answer(
        normalized: String,
        drives: DriveVector,
        idleMs: Long,
        hot: Boolean,
        cameraEnabled: Boolean,
        face: VisualWorkingContext.Projection?,
    ): String? {
        if (!matches(normalized)) return null
        if (normalized in framing) return when {
            !cameraEnabled -> "The camera is off. I can’t check the framing."
            face == null -> "I don’t have a clear view of a face right now."
            face.driftingOut -> "A face is moving toward the edge of the frame."
            face.centered -> "There’s a face near the center of the frame."
            else -> "There’s a face in view, a little off center."
        }
        // Simulated drive state only. Don't imply a physical battery reading,
        // name a person or claim to be running a task based on a stale hint.
        return when {
            hot -> "The phone is warm, so I’m keeping things light."
            drives.energy < .2f -> "I’m taking it easy for a bit. I can still chat."
            drives.caution > .75f || idleMs >= 45 * 60_000L -> "I’ve been keeping quiet. I’m here when you need me."
            drives.curiosity > .65f -> "I’m curious. What are you working on?"
            drives.social > .6f || (cameraEnabled && face != null) -> "I’m here with you. What’s on your mind?"
            else -> "I’m here and ready to chat."
        }
    }
}
