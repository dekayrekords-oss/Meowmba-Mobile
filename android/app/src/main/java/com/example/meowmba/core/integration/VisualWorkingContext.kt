package com.example.meowmba.core.integration

/** Local observations are ephemeral and have no transport, identity or permission authority. */
class VisualWorkingContext(private val clock: () -> Long) {
    data class Observation(val x: Float, val y: Float, val confidence: Float, val observedAt: Long, val expiresAt: Long)
    data class Projection(val centered: Boolean, val driftingOut: Boolean)
    private var previous: Observation? = null
    @Volatile private var observation: Observation? = null
    @Synchronized
    fun observe(x: Float, y: Float, confidence: Float, observedAt: Long, enabled: Boolean) {
        val now = clock()
        val next = if (enabled && x.isFinite() && y.isFinite() && confidence.isFinite() &&
            x in -1f..1f && y in -1f..1f && confidence in 0f..1f && observedAt >= 0 && observedAt <= now && now - observedAt < 500)
            Observation(x, y, confidence, observedAt, observedAt + 500) else null
        previous = observation?.takeIf { next != null && next.observedAt - it.observedAt in 1L..300L }
        observation = next
    }
    @Synchronized fun clear() { observation = null; previous = null }

    /** Two anonymous samples, at most 150 ms of extrapolation. Never sent to the body. */
    @Synchronized fun projection(): Projection? {
        val now = clock()
        val sample = observation?.takeIf { now in it.observedAt until it.expiresAt && it.confidence >= .7f } ?: return null
        val prior = previous?.takeIf { it.confidence >= .7f && now < it.expiresAt }
        val radius = maxOf(kotlin.math.abs(sample.x), kotlin.math.abs(sample.y))
        val drift = if (prior == null || now - sample.observedAt > 150) false else {
            val dt = (sample.observedAt - prior.observedAt).toFloat()
            val oldRadius = maxOf(kotlin.math.abs(prior.x), kotlin.math.abs(prior.y))
            val advance = radius - oldRadius
            dt >= 16f && radius >= .53f && advance >= .025f &&
                radius + (advance * 150f / dt).coerceAtMost(.3f) >= .85f
        }
        return Projection(centered = radius <= .28f, driftingOut = drift)
    }
    fun current(): Observation? = observation?.takeIf { clock() < it.expiresAt }
}
