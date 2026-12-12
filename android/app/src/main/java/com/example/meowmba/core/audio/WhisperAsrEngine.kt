package com.example.meowmba.core.audio

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineStream
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.getFeatureConfig
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.coroutineContext

/** Local Whisper base.en int8 final decoder; capture and live captions stay with Sherpa. */
class WhisperAsrEngine internal constructor(
    private val available: () -> Boolean,
    private val factory: () -> WhisperRecognizer,
    private val report: (String, Throwable?) -> Unit = { _, _ -> },
    private val loadDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val decodeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    idleScope: CoroutineScope? = null,
) : FinalTranscriptRefiner {
    constructor(context: Context) : this(
        available = availabilityFor(context),
        factory = recognizerFactoryFor(context),
        report = { message, error -> if (error == null) Log.i(TAG, message) else Log.w(TAG, message, error) },
    )

    private val decodeMutex = Mutex()
    @Volatile private var recognizer: WhisperRecognizer? = null
    @Volatile private var latestUse: Any? = null
    @Volatile private var released = false
    @Volatile private var closePending = false
    // Cancel only this engine's housekeeping. Final native cleanup has its own
    // process owner and must survive cancellation of an Activity/test scope.
    private val idleJob = SupervisorJob(idleScope?.coroutineContext?.get(Job))
    private val idleRelease = IdleResourceRelease(
        CoroutineScope((idleScope?.coroutineContext ?: loadDispatcher) + idleJob),
        ticket = ::memoryTicket,
        release = { tryUnloadIdle(it); Unit },
    )
    private val asrMemoryOwner = AsrMemoryRecovery.Owner { tryUnloadIdle(memoryTicket()) }
    private val cleanupOwner = NativeAudioCleanupOwner {
        decodeMutex.withLock {
            recognizer?.release()
            recognizer = null
            latestUse = null
            closePending = false
        }
    }

    init { AsrMemoryRecovery.shared.register(asrMemoryOwner) }

    fun isAvailable(): Boolean = !released && available()
    val isPrepared: Boolean get() = !released && !closePending && recognizer != null

    internal fun setAppVisible(visible: Boolean) = idleRelease.setAppVisible(visible)
    internal fun requestTrimRelease() = idleRelease.requestTrimRelease()

    /** Count queued work too: cleanup must not run between two callers that
     * already own demand but are still waiting for the native mutex. */
    private suspend fun <T> withDemandUse(whenReleased: T, block: suspend () -> T): T {
        val use = synchronized(this) { if (released) null else idleRelease.beginUse() }
            ?: return whenReleased
        return try { block() } finally { idleRelease.endUse(use) }
    }

    /** Snapshot only: no native call or wait for preparation/decode. A ticket
     * identifies the last use, so deferred cleanup cannot close a newer use. */
    internal fun memoryTicket(): Any? = if (!released && recognizer != null) latestUse else null

    /** Reversible idle eviction, distinct from permanent [release]. Never waits
     * for an active preparation/decode or interrupts its microphone owner. The
     * successful close is published before a cancelled dispatcher return, and
     * a failed close stays owned/quarantined for a later explicit attempt.
     * Persistent model files and the selected speech backend are untouched. */
    internal suspend fun tryUnloadIdle(expectedTicket: Any?): Boolean {
        // Try before dispatch: a busy single-thread load dispatcher must not
        // queue idle cleanup behind the preparation it is meant to leave alone.
        if (expectedTicket == null || !decodeMutex.tryLock()) return false
        try {
            return withContext(NonCancellable + loadDispatcher) {
                if (released || latestUse !== expectedTicket) return@withContext false
                val old = recognizer ?: return@withContext false
                try {
                    old.release()
                    recognizer = null
                    latestUse = null
                    closePending = false
                    true
                } catch (failure: Throwable) {
                    closePending = true
                    throw failure
                }
            }
        } finally { decodeMutex.unlock() }
    }

    /** Explicit preparation owns no microphone and can overlap the user's first spoken turn. */
    suspend fun prepare(): Boolean = withDemandUse(false) { decodeMutex.withLock {
        coroutineContext.ensureActive()
        if (!isAvailable()) return@withLock false
        latestUse = Any()
        ensureRecognizerLocked() != null
    } }

    override suspend fun transcribe(pcm: ShortArray): String? = withDemandUse<String?>(null) { decodeMutex.withLock {
        coroutineContext.ensureActive()
        if (pcm.isEmpty() || !isAvailable()) return@withLock null
        if (pcm.all { it == 0.toShort() }) return@withLock ""
        latestUse = Any()
        val rec = ensureRecognizerLocked() ?: return@withLock null
        try {
            val started = System.nanoTime()
            val text = withContext(decodeDispatcher) {
                coroutineContext.ensureActive()
                rec.transcribe(pcm)
            }
            coroutineContext.ensureActive()
            if (released) return@withLock null
            report("Whisper final audioMs=${pcm.size.toLong() * 1000L / SAMPLE_RATE} " +
                "decodeMs=${(System.nanoTime() - started) / 1_000_000L} characters=${text?.length ?: 0}", null)
            text
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            report("whisper transcription failed", error)
            null
        }
    } }

    private suspend fun ensureRecognizerLocked(): WhisperRecognizer? {
        recognizer?.let { old ->
            if (!closePending) return old
            // An explicit later preparation may finish a failed unused close,
            // but cannot create another recognizer on top of it.
            try {
                withContext(NonCancellable + loadDispatcher) {
                    old.release()
                    // Publish successful destruction before returning to the
                    // cancelled caller's dispatcher. That return can itself
                    // throw, and must never leave a freed pointer owned again.
                    if (recognizer === old) recognizer = null
                    closePending = false
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                report("whisper cleanup is still pending", failure)
                return null
            }
        }
        var made: WhisperRecognizer? = null
        val started = System.nanoTime()
        try {
            // Retain a late native result even when withContext cancels at its
            // return boundary, so its native allocation can still be released.
            cleanupOwner.beforeNativeAllocation()
            withContext(loadDispatcher) {
                made = factory()
                // Publish the owner before withContext's cancellable return.
                recognizer = made
            }
            coroutineContext.ensureActive()
            if (released) return null
            made = null
            report("Whisper initMs=${(System.nanoTime() - started) / 1_000_000L}", null)
            return recognizer
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            report("whisper init failed", error)
            return null
        } catch (error: LinkageError) {
            report("whisper init failed", error)
            return null
        } finally {
            if (!released) made?.let { unused ->
                try {
                    withContext(NonCancellable + loadDispatcher) {
                        unused.release()
                        if (recognizer === unused) {
                            recognizer = null
                            latestUse = null
                        }
                        closePending = false
                    }
                } catch (_: Throwable) {
                    // The reserved process owner retains this recognizer after
                    // a caller drops its cancelled preparation. Never forget it.
                    if (recognizer === unused) closePending = true
                }
            }
        }
    }

    /** Teardown waits off-main for native initialization/decode instead of releasing live pointers. */
    @Synchronized fun release() {
        released = true
        AsrMemoryRecovery.shared.unregister(asrMemoryOwner)
        idleRelease.close()
        idleJob.cancel()
        cleanupOwner.request()
    }

    suspend fun releaseAndAwait() { release(); withContext(NonCancellable) { cleanupOwner.await() } }

    internal interface WhisperRecognizer {
        fun transcribe(pcm: ShortArray): String?
        fun release()
    }

    private class NativeWhisperRecognizer : WhisperRecognizer {
        private var recognizer: OfflineRecognizer? = null
        private val streams = NativeAudioStreamOwner<OfflineStream> { it.release() }
        fun initialize(model: OfflineRecognizer) { check(recognizer == null); recognizer = model }
        override fun transcribe(pcm: ShortArray): String {
            val rec = checkNotNull(recognizer)
            return streams.use(rec::createStream) { stream ->
                var frame: FloatArray? = null
                try {
                    val samples = FloatArray(pcm.size) { pcm[it] / PCM16_FULL_SCALE }
                    frame = samples
                    stream.acceptWaveform(samples, SAMPLE_RATE)
                    rec.decode(stream)
                    // Presentation normalization only; provisional word substitutions do not alter finals.
                    SpokenText.normalize(rec.getResult(stream).text)
                } finally { frame?.fill(0f) }
            }
        }
        override fun release() {
            streams.releasePending()
            recognizer?.release()
            recognizer = null
        }
    }

    companion object {
        private const val TAG = "WhisperAsr"
        private const val SAMPLE_RATE = 16_000
        private const val PCM16_FULL_SCALE = 32_768.0f
        private fun availabilityFor(context: Context): () -> Boolean {
            val app = context.applicationContext ?: context
            return { VoiceModelStore(app).whisperReady() }
        }
        private fun recognizerFactoryFor(context: Context): () -> WhisperRecognizer {
            val app = context.applicationContext ?: context
            return { NativeWhisperRecognizer().apply { initialize(buildRecognizer(app)) } }
        }
        private fun buildRecognizer(context: Context): OfflineRecognizer {
            val dir = VoiceModelStore(context).whisperDir.absolutePath
            Log.i(TAG, "loading local Whisper base.en int8, cpu, threads=4")
            return OfflineRecognizer(assetManager = null, config = OfflineRecognizerConfig(
                featConfig = getFeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                modelConfig = OfflineModelConfig(
                    whisper = OfflineWhisperModelConfig(
                        encoder = "$dir/${VoiceModelPack.WHISPER_ENCODER}",
                        decoder = "$dir/${VoiceModelPack.WHISPER_DECODER}", language = "en", task = "transcribe"),
                    tokens = "$dir/${VoiceModelPack.WHISPER_TOKENS}", numThreads = 4, provider = "cpu"),
                decodingMethod = "greedy_search"))
        }
    }
}
