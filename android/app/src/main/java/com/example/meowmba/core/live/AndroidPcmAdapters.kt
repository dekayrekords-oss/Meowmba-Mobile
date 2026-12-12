package com.example.meowmba.core.live

import android.media.*
import android.media.audiofx.AcousticEchoCanceler
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.concurrent.atomic.AtomicLong

class AndroidPcmCapture(override val format: PcmFormat = PcmFormat(), private val permissionGranted: () -> Boolean) : PcmCapture {
    private val lock = Any()
    @Volatile private var running = false
    private var active: AudioRecord? = null
    override suspend fun frames(): Flow<PcmFrame> = flow {
        check(permissionGranted()) { "Microphone permission is required" }
        val min = AudioRecord.getMinBufferSize(format.sampleRateHz, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        require(min > 0) { "Microphone buffer unavailable" }
        val record = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, format.sampleRateHz,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 9600))
        } catch (denied: SecurityException) {
            // Permission can change between the trusted check and native creation.
            throw IllegalStateException("Microphone permission was revoked", denied)
        }
        var echo: AcousticEchoCanceler? = null
        try {
            synchronized(lock) { active = record; running = true; check(record.state == AudioRecord.STATE_INITIALIZED); record.startRecording() }
            if (AcousticEchoCanceler.isAvailable()) echo = AcousticEchoCanceler.create(record.audioSessionId)?.apply { enabled = true }
            val buffer = ShortArray(2400); var sequence = 0L
            while (currentCoroutineContext().isActive && running) {
                check(permissionGranted()) { "Microphone authorization ended" }
                val count = record.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
                if (count > 0 && running) emit(PcmFrame(sequence++, android.os.SystemClock.elapsedRealtime(), buffer.copyOf(count), format))
                else if (count < 0 && running) error("Microphone capture failed")
                delay(10)
            }
        } finally {
            synchronized(lock) { if (active === record) { active = null; running = false }; runCatching { record.stop() }; record.release() }
            echo?.release()
        }
    }.flowOn(Dispatchers.IO)
    override fun stop() { synchronized(lock) { running = false; runCatching { active?.stop() } } }
    override fun reset() { stop() }
}

class AndroidPcmPlayback(private val format: PcmFormat = PcmFormat()) : PcmPlayback {
    private val lock = Any()
    private val epoch = AtomicLong()
    private var track: AudioTrack? = null
    override suspend fun play(frame: PcmFrame) = withContext(Dispatchers.IO) {
        require(frame.format == format && frame.samples.size in 1..4800)
        val generation = epoch.get()
        val t = synchronized(lock) {
            (track ?: AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()).setAudioFormat(AudioFormat.Builder()
                .setSampleRate(format.sampleRateHz).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(maxOf(9600, AudioTrack.getMinBufferSize(format.sampleRateHz, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)))
                .build().also { track = it }).also { it.play() }
        }
        var offset = 0
        while (offset < frame.samples.size && isActive && generation == epoch.get()) {
            val count = synchronized(lock) { if (t !== track || generation != epoch.get()) return@synchronized -1
                t.write(frame.samples, offset, frame.samples.size - offset, AudioTrack.WRITE_NON_BLOCKING) }
            if (count < 0) { if (generation == epoch.get()) error("Duplex playback failed"); break }
            offset += count
            if (count == 0) delay(5)
        }
    }
    override fun stop() { epoch.incrementAndGet(); synchronized(lock) { runCatching { track?.pause(); track?.flush() } } }
    override fun release() { stop(); synchronized(lock) { track?.release(); track = null } }
}
