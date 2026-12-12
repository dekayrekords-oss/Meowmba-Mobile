package com.example.meowmba.core.ring

enum class Sr16MediaAction(val label: String) {
    PLAY_PAUSE("Play / pause"), NEXT("Next track"), PREVIOUS("Previous track")
}

/** Only device-originated, CRC-checked music events can control the active media app. */
internal class Sr16MediaInput(private val now: () -> Long, private val send: (Sr16MediaAction) -> Unit) {
    private var lastAction: Sr16MediaAction? = null
    private var lastTime = 0L
    fun reset() { lastAction = null; lastTime = 0L }
    fun receive(frame: Sr16Frame, enabled: Boolean, connected: Boolean, mode: Int?): Boolean {
        val body = frame.body
        if (!enabled || !connected || mode != 3 || frame.direction != 1 || body.size != 4 ||
            body.take(3) != Sr16Protocol.body(4, 2, 0).toList()) return false
        val action = when (body[3].toInt() and 255) {
            2 -> Sr16MediaAction.PLAY_PAUSE
            3 -> Sr16MediaAction.NEXT
            4 -> Sr16MediaAction.PREVIOUS
            else -> return false
        }
        val time = now()
        if (lastAction == action && time - lastTime in 0..119) return false
        lastAction = action; lastTime = time
        send(action)
        return true
    }
}
