package com.example.meowmba.core.agent

import androidx.annotation.Keep
import org.json.JSONObject

/** Explicitly packaged local CPU GGUF bridge. Every blocking call belongs off Main.
 *
 * begin/next are synchronous and serialized per native handle; they create no
 * bridge worker thread. cancel must be callable concurrently from another
 * thread while decode blocks. close requests abort, waits for in-flight native
 * calls, then frees the context/model before acknowledging. The shared app
 * LocalInferenceRuntime lease must cover the entire generation and close.
 *
 * JSON is an array of {role, content}, ending in a user message. The native
 * model template formats all turns, refuses overflow and bounds private thinking.
 * next returns raw UTF-8 token bytes (including control markers for the caller's
 * private-channel filter), or null on normal end. A cancelled generation throws
 * CancellationException; a stale generation throws IllegalStateException.
 */
@Keep
internal object Lfm3Native {
    private val loaded by lazy { System.loadLibrary("meow_lfm3_jni"); true }
    private fun ensureLoaded() {
        LocalInferenceRuntimeProfile.requirePackage()
        // Fail before loading an accidentally unconfigured production library.
        LocalInferenceRuntimeProfile.nativeLibrarySha256
        check(loaded)
    }

    fun open(modelPath: String, contextTokens: Int, threads: Int): Long {
        ensureLoaded()
        return nativeOpen(modelPath, contextTokens, threads)
    }

    /** Only an explicitly registered, hash-verified bundled text profile can
     * use another template. Native code validates architecture, basename and
     * the non-thinking prefix before publishing its globally owned handle. */
    fun openTextProfile(modelPath: String, profileId: String, contextTokens: Int, threads: Int): Long {
        ensureLoaded()
        return nativeOpenTextProfile(modelPath, profileId, contextTokens, threads)
    }

    fun begin(handle: Long, messagesJson: String, maxTokens: Int, generationId: Long) {
        ensureLoaded()
        nativeBegin(handle, messagesJson, maxTokens, generationId)
    }

    fun next(handle: Long, generationId: Long): ByteArray? {
        ensureLoaded()
        return nativeNext(handle, generationId)
    }

    /** Same native single-bundle registry as open(); caller keeps the global lease.
     * Bundles must already be atomically verified, with a pinned local projector.
     */
    fun openBundle(modelPath: String, projectorPath: String, bundleId: String,
                   contextTokens: Int, threads: Int): Long {
        ensureMediaLoaded()
        require(contextTokens in 256..2048 && threads in 1..4)
        return nativeOpenBundle(modelPath, projectorPath, bundleId, contextTokens, threads)
    }

    /** Packed RGB only, no decoder/camera access. Maximum 384 x 384.
     * prompt is the same bounded messages JSON as begin(), preserving system policy.
     */
    fun beginImage(handle: Long, rgb: ByteArray, width: Int, height: Int,
                   prompt: String, maxTokens: Int, generationId: Long) {
        ensureMediaLoaded()
        require(maxTokens in 1..512)
        require(width in 1..384 && height in 1..384 && rgb.size == width * height * 3)
        nativeBeginImage(handle, rgb, width, height, prompt, maxTokens, generationId)
    }

    /** Mono PCM F32 at the loaded bundle's exact input rate; at most ten seconds.
     * This accepts supplied samples and never starts recording. prompt is messages
     * JSON; the native ASR task is added to the existing system policy.
     */
    fun beginAudio(handle: Long, pcm: FloatArray, sampleRate: Int, prompt: String,
                   maxTokens: Int, generationId: Long) {
        ensureMediaLoaded()
        require(maxTokens in 1..512)
        require(sampleRate in 1..96_000 && pcm.isNotEmpty() && pcm.size.toLong() <= sampleRate.toLong() * 10)
        require(pcm.all { it.isFinite() && it in -1f..1f })
        nativeBeginAudio(handle, pcm, sampleRate, prompt, maxTokens, generationId)
    }

    /** Uses the bundle's named TTS template; returns audio only through nextEvent.
     * No voice cloning, automatic playback or shared-storage write is performed.
     */
    fun beginSpeech(handle: Long, text: String, maxTokens: Int, generationId: Long) {
        ensureMediaLoaded()
        require(maxTokens in 1..512 && text.isNotEmpty())
        nativeBeginSpeech(handle, text, maxTokens, generationId)
    }

    const val EVENT_TEXT_UTF8: Byte = 1
    const val EVENT_PCM16_WAV: Byte = 2

    private fun ensureMediaLoaded() {
        ensureLoaded()
        check(JSONObject(nativeDiagnostics(0)).optInt("media_api_version") == 1) {
            "This local runtime does not contain LFM3 media support"
        }
    }

    /** First byte is the event type; the rest is raw UTF-8 or a finite PCM16 WAV.
     * UTF-8 may split between text events: reuse Lfm3Utf8/private-channel filtering.
     * A WAV must be atomically saved only to a new app-owned cache file after the
     * caller checks the generation ID again. Null means normal end, never error.
     */
    fun nextEvent(handle: Long, generationId: Long): ByteArray? {
        ensureMediaLoaded()
        return nativeNextEvent(handle, generationId)?.also {
            check(it.size > 1 && (it[0] == EVENT_TEXT_UTF8 || it[0] == EVENT_PCM16_WAV)) {
                "Invalid LFM3 native event"
            }
        }
    }

    fun cancel(handle: Long, generationId: Long): Boolean {
        ensureLoaded()
        return nativeCancel(handle, generationId)
    }

    fun close(handle: Long) {
        ensureLoaded()
        nativeClose(handle)
    }

    /** handle0 reports only registry/runtime metadata; no prompts or paths. */
    fun diagnostics(handle: Long = 0): String {
        ensureLoaded()
        return nativeDiagnostics(handle)
    }

    @JvmStatic private external fun nativeOpen(modelPath: String, contextTokens: Int, threads: Int): Long
    @JvmStatic private external fun nativeOpenTextProfile(modelPath: String, profileId: String, contextTokens: Int, threads: Int): Long
    @JvmStatic private external fun nativeBegin(handle: Long, messagesJson: String, maxTokens: Int, generationId: Long)
    @JvmStatic private external fun nativeNext(handle: Long, generationId: Long): ByteArray?
    @JvmStatic private external fun nativeOpenBundle(modelPath: String, projectorPath: String, bundleId: String, contextTokens: Int, threads: Int): Long
    @JvmStatic private external fun nativeBeginImage(handle: Long, rgb: ByteArray, width: Int, height: Int, prompt: String, maxTokens: Int, generationId: Long)
    @JvmStatic private external fun nativeBeginAudio(handle: Long, pcm: FloatArray, sampleRate: Int, prompt: String, maxTokens: Int, generationId: Long)
    @JvmStatic private external fun nativeBeginSpeech(handle: Long, text: String, maxTokens: Int, generationId: Long)
    @JvmStatic private external fun nativeNextEvent(handle: Long, generationId: Long): ByteArray?
    @JvmStatic private external fun nativeCancel(handle: Long, generationId: Long): Boolean
    @JvmStatic private external fun nativeClose(handle: Long)
    @JvmStatic private external fun nativeDiagnostics(handle: Long): String
}
