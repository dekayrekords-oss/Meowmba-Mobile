package com.example.meowmba.core.live

import kotlinx.coroutines.flow.Flow

enum class LiveState { IDLE, CONNECTING, ACTIVE, MUTED, STOPPING, STOPPED, UNCONFIGURED, FAILED }

data class PcmFormat(val sampleRateHz: Int = 24_000, val channels: Int = 1, val encoding: String = "pcm_s16le") {
    init { require(sampleRateHz in 8_000..48_000); require(channels in 1..2); require(encoding == "pcm_s16le") }
}

data class PcmFrame(val sequence: Long, val timestampMs: Long, val samples: ShortArray, val format: PcmFormat)

sealed interface LiveEvent {
    val timestampMs: Long
    data class ModelAudio(val frame: PcmFrame, override val timestampMs: Long = frame.timestampMs) : LiveEvent
    data class Transcript(val text: String, val final: Boolean, override val timestampMs: Long) : LiveEvent
    data class VisualAttention(val gazeX: Float, val gazeY: Float, val luma: Float, val ttlMs: Long, override val timestampMs: Long) : LiveEvent
    data class ExpressionEnergy(val value: Float, val ttlMs: Long, override val timestampMs: Long) : LiveEvent
    data class Interrupted(override val timestampMs: Long) : LiveEvent
    data class Error(val message: String, override val timestampMs: Long) : LiveEvent
}

interface LiveSessionProvider {
    val configured: Boolean
    suspend fun connect(format: PcmFormat): LiveTransport
}

interface LiveTransport {
    val events: Flow<LiveEvent>
    suspend fun sendAudio(frame: PcmFrame)
    suspend fun sendVisual(event: LiveEvent.VisualAttention)
    suspend fun interrupt()
    suspend fun setMuted(muted: Boolean) {}
    suspend fun close()
}

interface PcmCapture {
    val format: PcmFormat
    suspend fun frames(): Flow<PcmFrame>
    fun stop()
    fun reset() {}
    fun setEnabled(enabled: Boolean) { if (!enabled) stop() }
}

interface PcmPlayback { suspend fun play(frame: PcmFrame); fun stop(); fun release() {} }
