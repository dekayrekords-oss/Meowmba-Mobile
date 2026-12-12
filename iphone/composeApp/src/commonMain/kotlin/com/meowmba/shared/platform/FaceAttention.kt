package com.meowmba.shared.platform

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Where the tracked face is, as seen by the front camera, in normalized coordinates (0..1).
 * Written by the face-tracking sink, read every frame by the Lumen renderer; null means
 * "no face", and Lumen falls back to its own idle gaze.
 */
object FaceAttention {
    private val _target = MutableStateFlow<Pair<Float, Float>?>(null)
    val target: StateFlow<Pair<Float, Float>?> = _target
    fun update(x: Float, y: Float) { _target.value = x.coerceIn(0f, 1f) to y.coerceIn(0f, 1f) }
    fun clear() { _target.value = null }

    /** Lumen gaze: the front camera is mirrored, so a face on the image's left is on the user's right. */
    fun gazeX(): Float? = _target.value?.let { ((it.first - .5f) * 2f).coerceIn(-1f, 1f) }
    fun gazeUp(): Float? = _target.value?.let { ((.5f - it.second) * 1.2f).coerceIn(-.6f, .6f) }
}
