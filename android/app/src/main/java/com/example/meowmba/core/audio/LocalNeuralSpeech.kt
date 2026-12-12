package com.example.meowmba.core.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import com.k2fsa.sherpa.onnx.*
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** One native model per app process. Never load one copy per voice. */
object LocalVoiceRuntime {
    val lastError = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    private val model = IdleNativeResource<OfflineTts> { it.release() }
    private val idleRelease = IdleResourceRelease(
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO),
        model::memoryTicket,
        { model.tryUnloadIdle(it); Unit },
    )

    /** Visibility changes never preload or cancel synthesis. */
    fun setAppVisible(visible: Boolean) = idleRelease.setAppVisible(visible)
    fun requestTrimRelease() = idleRelease.requestTrimRelease()

    /** True once the Kokoro graph is resident. Diagnostics and tests only. */
    fun isLoaded(): Boolean = model.isLoaded

    /** Snapshot only; it does not wait for synthesis or retain a caller. */
    fun memoryTicket(): Any? = model.memoryTicket()

    /** Scoped memory recovery may release this cache only if no newer use or
     * active synthesis owns it. No playback is stopped and no setting changes. */
    fun tryUnloadIdle(expectedTicket: Any?): Boolean = model.tryUnloadIdle(expectedTicket)

    /** Deferred explicit cleanup waits for synthesis to acknowledge, then
     * releases only the captured use; a newer selection/use is left alone. */
    fun unloadOwned(expectedTicket: Any?): Boolean = model.unloadOwned(expectedTicket)

    /**
     * Frees the resident Kokoro graph and its native session. Loading is lazy,
     * so the next [generate] simply pays for it again. Release failures retain
     * ownership and prevent reuse/replacement until release acknowledges.
     *
     * A completed use now schedules one idle release (30s visible, 5s hidden).
     * Brief launcher/app hops avoid per-pause churn; pressure releases only
     * after synthesis acknowledges and the captured use is still current.
     */
    fun unload() { model.unload() }

    fun generate(context: Context, text: String, voice: LocalVoice,
        speed: Float = 1f, callback: ((FloatArray) -> Int)? = null): GeneratedAudio {
        val pack = LocalVoicePack(context)
        val use = idleRelease.beginUse()
        try {
        return model.withResource(create = {
            check(pack.ready()) { "Download the local voice pack first" }
            val root = pack.directory.path
            OfflineTts(config = OfflineTtsConfig(
                model = OfflineTtsModelConfig(kokoro = OfflineTtsKokoroModelConfig(
                    model = "$root/model.onnx", voices = "$root/voices.bin", tokens = "$root/tokens.txt",
                    dataDir = "$root/espeak-ng-data", lexicon = "$root/lexicon-us-en.txt", lang = "en-us"
                ), numThreads = 4), maxNumSentences = 1, silenceScale = 0.15f
            ))
        }) { tts ->
            check(pack.ready()) { "Download the local voice pack first" }
            if (callback == null) tts.generate(text, voice.speaker, speed)
            else tts.generateWithCallback(text, voice.speaker, speed, callback)
        }
        } finally { idleRelease.endUse(use) }
    }
}

/** Sequential neural synthesis with streamed PCM playback and cancel-safe callbacks. */
class LocalNeuralSpeech(private val context: Context,
    private val started: () -> Unit, private val finished: () -> Unit,
    private val failed: (String) -> Unit) {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val epoch = AtomicInteger()
    private val pending = AtomicInteger()
    @Volatile private var track: AudioTrack? = null
    @Volatile private var startedEpoch = -1
    fun isSpeaking() = pending.get() > 0

    fun enqueue(text: String, flush: Boolean, previewVoice: LocalVoice? = null, rate: Float = 1f, onStarted: (() -> Unit)? = null) {
        if (text.isBlank()) return
        if (flush) stop()
        val speed = VoiceExpression(rate = rate).bounded().rate
        val turn = epoch.get()
        val voice = previewVoice ?: LocalVoices.selected(context)
        pending.incrementAndGet()
        worker.execute {
            var player: AudioTrack? = null
            var written = 0L
            var reportedOutput = false
            try {
                if (turn != epoch.get()) return@execute
                LocalVoiceRuntime.generate(context, text, voice, speed = speed) { samples ->
                    if (turn != epoch.get()) return@generate 0
                    if (player == null) {
                        player = AudioTrack.Builder()
                            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                            .setAudioFormat(AudioFormat.Builder().setSampleRate(24000).setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                            .setBufferSizeInBytes(maxOf(24000, AudioTrack.getMinBufferSize(24000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)))
                            .setTransferMode(AudioTrack.MODE_STREAM).build()
                        track = player
                        player!!.play()
                        if (startedEpoch != turn) {
                            startedEpoch = turn
                            main.post { if (epoch.get() == turn) started() }
                        }
                    }
                    var offset = 0
                    while (offset < samples.size && turn == epoch.get()) {
                        val n = player!!.write(samples, offset, samples.size - offset, AudioTrack.WRITE_BLOCKING)
                        check(n > 0) { "Local voice playback failed ($n)" }
                        offset += n
                        written += n
                        if (!reportedOutput) {
                            reportedOutput = true
                            main.post { if (epoch.get() == turn) onStarted?.invoke() }
                        }
                    }
                    if (turn == epoch.get()) 1 else 0
                }
                check(written > 0 || turn != epoch.get()) { "Local voice returned no audio" }
                val deadline = android.os.SystemClock.elapsedRealtime() + written * 1000 / 24000 + 2000
                while (turn == epoch.get() && player != null &&
                    (player!!.playbackHeadPosition.toLong() and 0xffffffffL) < written &&
                    android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(10)
            } catch (_: OutOfMemoryError) {
                if (turn == epoch.get()) main.post {
                    if (turn == epoch.get()) failed("Local voice ran out of memory. Speech may be incomplete; try a shorter passage.")
                }
            } catch (e: LinkageError) {
                if (turn == epoch.get()) main.post { if (turn == epoch.get()) failed("Local voice runtime is unavailable: ${e.message}") }
            } catch (e: Exception) {
                if (turn == epoch.get()) main.post { if (turn == epoch.get()) failed(e.message ?: "Local voice failed") }
            } finally {
                if (track === player) track = null
                runCatching { player?.release() }
                if (turn == epoch.get() && pending.decrementAndGet() == 0) {
                    startedEpoch = -1
                    main.post { if (turn == epoch.get() && pending.get() == 0) finished() }
                }
            }
        }
    }
    fun stop() {
        epoch.incrementAndGet()
        pending.set(0)
        startedEpoch = -1
        runCatching { track?.pause(); track?.flush() }
    }
    fun shutdown() { stop(); worker.shutdown() }
}
