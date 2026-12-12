package com.example.meowmba.core.agent

import com.example.meowmba.core.agent.bundles.Lfm3BundleRegistry
import com.example.meowmba.core.agent.bundles.Lfm3BundleSpec
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A successful Flow emit across dispatchers is not delivery acknowledgement.
 * The collector must claim the exact new speech file before displaying it.
 * Cleanup and claim share a lock so a delayed claim cannot race deletion. The
 * deletion callback removes only these request-created, unclaimed paths. Owner
 * identities must be opaque tokens, never Activity/Context references. */
internal class Lfm3SpeechOwnership {
    private val pending = linkedMapOf<String, Any?>()
    @Synchronized fun created(path: String, owner: Any? = null) {
        check(path !in pending) { "Speech output is already pending" }
        pending[path] = owner
    }
    @Synchronized fun claim(path: String, acceptOwnership: () -> Unit = {}): Boolean {
        if (path !in pending) return false
        // An allocation failure while the collector registers its ownership
        // must leave this core entry available for unclaimed cleanup.
        acceptOwnership()
        return pending.keys.remove(path)
    }
    @Synchronized fun abandon(path: String) { pending.remove(path) }
    @Synchronized fun cleanup(delete: (String) -> Unit) {
        val files = pending.keys.iterator()
        while (files.hasNext()) {
            delete(files.next()) // Retain ownership if deletion fails.
            files.remove()
        }
    }
    /** A stale screen's cleanup cannot remove another adapter's output, even
     * when its token compares equal. Successful claims already left this map. */
    @Synchronized fun cleanupOwner(owner: Any, delete: (String) -> Unit) {
        val files = pending.entries.iterator()
        while (files.hasNext()) {
            val file = files.next()
            if (file.value !== owner) continue
            delete(file.key) // Retain this exact owner/path if deletion fails.
            files.remove()
        }
    }
}

/** Bounds apply before copying caller-owned input. No compressed-media decoder,
 * recorder, URI reader, permission flow or network source is hidden here. */
internal object Lfm3MediaInputs {
    const val MAX_IMAGE_SIDE = 384
    const val MAX_AUDIO_RATE = 96_000
    const val MAX_AUDIO_SECONDS = 10
    /** Both pinned Audio/Omni projectors consume 16 kHz input. Output WAVs may
     * use another rate, so this constraint belongs to ASR, not generic RIFF. */
    const val ASR_SAMPLE_RATE = 16_000
    const val MAX_PROMPT_BYTES = 1400
    const val MAX_SPEECH_BYTES = 800

    fun rgbCopy(rgb: ByteArray, width: Int, height: Int, maximumSide: Int = MAX_IMAGE_SIDE): ByteArray {
        require(maximumSide in 1..MAX_IMAGE_SIDE) { "Unknown local image bound." }
        require(width in 1..maximumSide && height in 1..maximumSide) { "Use an image no larger than $maximumSide by $maximumSide." }
        require(rgb.size == width * height * 3) { "Expected packed RGB image data." }
        return rgb.copyOf()
    }

    fun pcmCopy(pcm: FloatArray, sampleRate: Int): FloatArray {
        require(sampleRate in 1..MAX_AUDIO_RATE && pcm.isNotEmpty() &&
            pcm.size.toLong() <= sampleRate.toLong() * MAX_AUDIO_SECONDS) { "Use at most ten seconds of mono PCM." }
        // Check the snapshot, so concurrent caller mutation cannot invalidate a
        // prior check before JNI receives the samples.
        return pcm.copyOf().also { snapshot ->
            require(snapshot.all { it.isFinite() && it in -1f..1f }) { "Audio contains invalid sample values." }
        }
    }

    fun asrPcmCopy(pcm: FloatArray, sampleRate: Int): FloatArray {
        requireAsrSampleRate(sampleRate)
        return pcmCopy(pcm, sampleRate)
    }

    fun asrWavDecode(bytes: ByteArray): Lfm3Pcm16Wav.Pcm =
        Lfm3Pcm16Wav.decode(bytes, requiredSampleRate = ASR_SAMPLE_RATE)

    private fun requireAsrSampleRate(sampleRate: Int) {
        require(sampleRate == ASR_SAMPLE_RATE) { "Use 16000 Hz audio for local transcription. Resampling is not supported." }
    }

    fun prompt(text: String): String {
        require(text.length in 1..BasicChatPolicy.INPUT_CHARS && text.isNotBlank() &&
            text.toByteArray(Charsets.UTF_8).size <= MAX_PROMPT_BYTES) { "Shorten the local media request." }
        return text
    }

    fun speech(text: String): String {
        require(text.length in 1..MAX_SPEECH_BYTES && text.isNotBlank() &&
            text.toByteArray(Charsets.UTF_8).size <= MAX_SPEECH_BYTES) { "Use a short passage for local speech." }
        return text
    }
}

/** Exact experimental profile identity. These dimensions are workload limits,
 * not measured minimum RAM; no candidate gains automatic validation here. */
internal object Lfm3MediaProfiles {
    fun isSmallVision(spec: Lfm3BundleSpec): Boolean = spec.fingerprint == Lfm3BundleRegistry.SMOL_VISION.fingerprint
    fun contextTokens(spec: Lfm3BundleSpec): Int = if (isSmallVision(spec)) 1024 else 2048
    fun threads(spec: Lfm3BundleSpec): Int = if (isSmallVision(spec)) 2 else 4
    fun imageSide(spec: Lfm3BundleSpec): Int = if (isSmallVision(spec)) 256 else Lfm3MediaInputs.MAX_IMAGE_SIDE
    fun requireImageShape(spec: Lfm3BundleSpec, width: Int, height: Int) {
        val side = imageSide(spec)
        require(width in 1..side && height in 1..side) { "Image dimensions exceed this local profile." }
        require(!isSmallVision(spec) || width == 256 && height == 256) {
            "SmolVLM requires a content-preserving 256 by 256 padded image."
        }
    }
    fun textOutputTokens(spec: Lfm3BundleSpec): Int = if (isSmallVision(spec)) 128 else 192
    fun cacheKey(spec: Lfm3BundleSpec): String = if (isSmallVision(spec))
        "llama:${spec.fingerprint}:smol-vision-v2:ctx1024:batch128:cpu2:square256:output128"
        else "llama:${spec.fingerprint}:media-v1:ctx2048:cpu4"
    fun automaticallyValidated(spec: Lfm3BundleSpec): Boolean = false // No media profile has physical peak/quality acceptance.
}

/** Model-specific template policy is pinned, never guessed from an absent
 * prefix flag. Audio/Omni are not reasoning checkpoints; VL uses bounded
 * private reasoning just like the independent text checkpoint. */
internal object Lfm3MediaRuntimePolicy {
    fun requirePrefix(spec: Lfm3BundleSpec, policy: String, prefixOpen: Boolean): Boolean {
        val expectsPrivate = when (spec.fingerprint) {
            Lfm3BundleRegistry.VISION.fingerprint -> true
            Lfm3BundleRegistry.AUDIO.fingerprint, Lfm3BundleRegistry.OMNI.fingerprint,
            Lfm3BundleRegistry.SMOL_VISION.fingerprint -> false
            else -> throw IllegalArgumentException("Unknown local media template policy")
        }
        check(policy == if (expectsPrivate) "private_bounded" else "disabled") {
            "Native media thinking policy does not match this bundle."
        }
        check(prefixOpen == expectsPrivate) { "Native media generation prefix does not match its verified template." }
        return prefixOpen
    }
}

/** These admission budgets are deliberately provisional and UNMEASURED.
 * They are not inferred peak RAM measurements and must not replace the text
 * model's independently calibrated policy. Unknown bundles always refuse. */
internal object Lfm3MediaMemoryPolicy {
    private const val MIB = 1024L * 1024
    const val ONGOING_RESERVE_BYTES = 900L * MIB
    const val MIN_TOTAL_BYTES = 6L * 1024 * MIB
    fun coldFreeBytes(spec: Lfm3BundleSpec): Long = when (spec.fingerprint) {
        Lfm3BundleRegistry.VISION.fingerprint -> 4096L * MIB
        Lfm3BundleRegistry.AUDIO.fingerprint -> 4608L * MIB
        Lfm3BundleRegistry.OMNI.fingerprint -> 5120L * MIB
        // Explicit experimental QA only; this is an unmeasured reservation,
        // never an automatic admission/quality claim for a small phone.
        Lfm3BundleRegistry.SMOL_VISION.fingerprint -> 2560L * MIB
        else -> throw IllegalArgumentException("No reviewed media admission profile for this bundle")
    }
    fun minimumTotalBytes(spec: Lfm3BundleSpec): Long {
        coldFreeBytes(spec) // Unknown fingerprints never inherit a generic policy.
        return if (Lfm3MediaProfiles.isSmallVision(spec)) 3L * 1024 * MIB else MIN_TOTAL_BYTES
    }
    fun allows(spec: Lfm3BundleSpec, total: Long, available: Long, lowMemory: Boolean, resident: Boolean): Boolean {
        // Validate even for a resident engine; an unknown fingerprint must not
        // accidentally inherit the shared ongoing reserve.
        val cold = coldFreeBytes(spec)
        return !lowMemory && total >= minimumTotalBytes(spec) &&
            available >= if (resident) ONGOING_RESERVE_BYTES else cold
    }
}

internal data class Lfm3WavInfo(val sampleRate: Int, val samples: Int) {
    val durationMillis: Long get() = samples.toLong() * 1000 / sampleRate
}

/** Only the bridge's exact canonical RIFF/PCM16/mono layout is accepted.
 * No chunk walk, metadata, compressed format, allocation from header lengths or
 * partial/trailing payload is accepted. PCM16 samples are intrinsically finite. */
internal object Lfm3Pcm16Wav {
    const val HEADER_BYTES = 44
    const val MAX_BYTES = HEADER_BYTES + Lfm3MediaInputs.MAX_AUDIO_RATE * Lfm3MediaInputs.MAX_AUDIO_SECONDS * 2
    data class Pcm(val samples: FloatArray, val sampleRate: Int)

    /** Only this canonical finite format is decoded. The bounded snapshot is
     * inspected before allocating floats; there is no codec or resampler. */
    fun decode(bytes: ByteArray, requiredSampleRate: Int? = null): Pcm {
        require(bytes.size <= MAX_BYTES) { "Audio WAV exceeds its byte limit." }
        val snapshot = bytes.copyOf()
        val info = inspect(snapshot)
        // Validate the snapshot's input rate before allocating a float PCM
        // copy or entering the native model lease. Generic speech output
        // inspection/decoding keeps supporting the codec's actual rate.
        require(requiredSampleRate == null || info.sampleRate == requiredSampleRate) {
            "Use ${requiredSampleRate} Hz audio for local transcription. Resampling is not supported."
        }
        val view = ByteBuffer.wrap(snapshot).order(ByteOrder.LITTLE_ENDIAN)
        return Pcm(FloatArray(info.samples) { index -> view.getShort(HEADER_BYTES + index * 2).toFloat() / 32768f }, info.sampleRate)
    }
    fun inspect(bytes: ByteArray): Lfm3WavInfo {
        require(bytes.size in (HEADER_BYTES + 2)..MAX_BYTES) { "Speech WAV size is outside its bound." }
        fun tag(offset: Int, value: String) = value.indices.all { bytes[offset + it] == value[it].code.toByte() }
        val view = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        fun u16(offset: Int) = view.getShort(offset).toInt() and 0xffff
        fun u32(offset: Int) = view.getInt(offset).toLong() and 0xffff_ffffL
        require(tag(0, "RIFF") && tag(8, "WAVE") && tag(12, "fmt ") && tag(36, "data")) { "Invalid canonical speech WAV tags." }
        require(u32(4) == bytes.size.toLong() - 8 && u32(16) == 16L && u16(20) == 1 && u16(22) == 1 &&
            u16(32) == 2 && u16(34) == 16) { "Only canonical PCM16 mono speech WAV is supported." }
        val rate = u32(24)
        require(rate in 1L..Lfm3MediaInputs.MAX_AUDIO_RATE.toLong() && u32(28) == rate * 2) { "Invalid speech WAV sample rate." }
        val payload = u32(40)
        require(payload == bytes.size.toLong() - HEADER_BYTES && payload % 2L == 0L &&
            payload / 2 in 1L..rate * Lfm3MediaInputs.MAX_AUDIO_SECONDS) { "Invalid or oversized speech WAV sample count." }
        return Lfm3WavInfo(rate.toInt(), (payload / 2).toInt())
    }
}
