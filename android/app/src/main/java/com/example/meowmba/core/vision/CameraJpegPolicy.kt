package com.example.meowmba.core.vision

import kotlin.math.roundToInt

/** Camera JPEGs are compressed before this boundary. Never decode their full
 * sensor resolution merely to produce a small vision frame. Sampling and
 * orientation math are pure so their allocation limits can be tested on JVM. */
internal object CameraJpegPolicy {
    const val MAX_COMPRESSED_BYTES = 32 * 1024 * 1024
    const val MAX_OUTPUT_SIDE = 2048
    const val MAX_DECODED_SIDE = 2048

    data class Plan(val sample: Int, val decodeSideLimit: Int, val rotation: Int)

    fun requireOutputSide(maxDimension: Int) {
        require(maxDimension in 1..MAX_OUTPUT_SIDE) { "Camera output side must be between 1 and $MAX_OUTPUT_SIDE pixels" }
    }

    fun plan(width: Int, height: Int, maxDimension: Int, rotationDegrees: Int): Plan {
        requireOutputSide(maxDimension)
        require(width > 0 && height > 0) { "The camera JPEG has invalid dimensions" }
        val rotation = ((rotationDegrees % 360) + 360) % 360
        require(rotation % 90 == 0) { "The camera JPEG has an unsupported rotation" }
        val limit = minOf(MAX_DECODED_SIDE, maxDimension * 2)
        var sample = 1
        // Ceil division covers decoders which round sampled edges upward.
        while ((maxOf(width, height).toLong() + sample - 1) / sample > limit) {
            sample *= 2
        }
        return Plan(sample, limit, rotation)
    }

    fun outputSize(decodedWidth: Int, decodedHeight: Int, maxDimension: Int, rotation: Int): Pair<Int, Int> {
        requireOutputSide(maxDimension)
        require(decodedWidth > 0 && decodedHeight > 0)
        require(rotation in setOf(0, 90, 180, 270))
        val scale = minOf(1.0, maxDimension.toDouble() / maxOf(decodedWidth, decodedHeight))
        val width = maxOf(1, (decodedWidth * scale).roundToInt())
        val height = maxOf(1, (decodedHeight * scale).roundToInt())
        return if (rotation == 90 || rotation == 270) height to width else width to height
    }

    fun decodedPixelsFit(width: Int, height: Int, allocationBytes: Int, limit: Int): Boolean =
        limit in 1..MAX_DECODED_SIDE && width in 1..limit && height in 1..limit &&
            allocationBytes.toLong() in 1..limit.toLong() * limit * 4
}
