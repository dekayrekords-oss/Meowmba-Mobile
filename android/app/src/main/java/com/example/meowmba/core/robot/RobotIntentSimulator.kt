package com.example.meowmba.core.robot

data class RobotIntent(val device: String, val forward: Float, val turn: Float,
    val durationMs: Long, val deadlineMs: Long, val sensorObservedAtMs: Long? = null)
data class RobotSimulation(val forward: Float = 0f, val turn: Float = 0f,
    val expiresAt: Long = 0, val reason: String = "Simulation stopped")

/** Pure simulation has no transport or motor reference. Expiry and faults always stop it. */
class RobotIntentSimulator(private val clock: () -> Long = { System.currentTimeMillis() }) {
    private var current = RobotSimulation()
    fun accept(intent: RobotIntent): RobotSimulation {
        val now = clock()
        require(intent.device == "simulation") { "Only the simulated device is available" }
        require(intent.forward.isFinite() && intent.turn.isFinite() && intent.forward in -1f..1f && intent.turn in -1f..1f) { "Movement must be finite and bounded" }
        require(intent.durationMs in 1..1000 && intent.deadlineMs in (now + 1)..(now + 5000)) { "Intent is expired or exceeds the simulation deadline" }
        require(intent.sensorObservedAtMs == null || intent.sensorObservedAtMs in (now - 500)..now) { "Simulated sensor input is stale" }
        current = RobotSimulation(intent.forward, intent.turn, minOf(now + intent.durationMs, intent.deadlineMs), "Simulated movement")
        return current
    }
    fun fault(reason: String): RobotSimulation = stop("Simulation fault: $reason")
    fun restart(): RobotSimulation = stop("Simulation controller restarted")
    fun snapshot(): RobotSimulation {
        if (current.expiresAt > 0 && clock() >= current.expiresAt) stop("Simulation watchdog expired")
        return current
    }
    fun stop(reason: String = "Simulation stopped"): RobotSimulation { current = RobotSimulation(reason = reason); return current }
}
