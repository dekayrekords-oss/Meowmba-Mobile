package com.example.meowmba

import android.app.ActivityManager
import android.content.Context
import com.example.meowmba.core.agent.Lfm3MediaInputs
import com.example.meowmba.core.agent.Lfm3MediaMemoryPolicy
import com.example.meowmba.core.agent.Lfm3MediaRuntimePolicy
import com.example.meowmba.core.agent.Lfm3MediaQa
import com.example.meowmba.core.agent.Lfm3SpeechOwnership
import com.example.meowmba.core.agent.Lfm3Pcm16Wav
import com.example.meowmba.core.agent.bundles.Lfm3BundleRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Pure bounds/format tests; these do not establish device model compatibility. */
class Lfm3MediaInputsTest {
    private fun wav(rate: Int = 24_000, samples: Int = 240): ByteArray {
        val output = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        output.put("RIFF".toByteArray()); output.putInt(output.capacity() - 8); output.put("WAVEfmt ".toByteArray())
        output.putInt(16); output.putShort(1); output.putShort(1); output.putInt(rate); output.putInt(rate * 2)
        output.putShort(2); output.putShort(16); output.put("data".toByteArray()); output.putInt(samples * 2)
        repeat(samples) { output.putShort((it % 255).toShort()) }
        return output.array()
    }

    @Test fun canonicalSpeechWavExposesActualDuration() {
        val info = Lfm3Pcm16Wav.inspect(wav(rate = 24_000, samples = 24_000))
        assertEquals(24_000, info.sampleRate)
        assertEquals(24_000, info.samples)
        assertEquals(1000L, info.durationMillis)
    }

    @Test fun canonicalWavDecodesSignedPcmWithoutResampling() {
        val source = wav(samples = 3)
        ByteBuffer.wrap(source).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(44, Short.MIN_VALUE); putShort(46, 0); putShort(48, Short.MAX_VALUE)
        }
        val decoded = Lfm3Pcm16Wav.decode(source)
        assertEquals(24_000, decoded.sampleRate)
        assertEquals(-1f, decoded.samples[0], 0f)
        assertEquals(0f, decoded.samples[1], 0f)
        assertEquals(32767f / 32768f, decoded.samples[2], 0f)
        source[44] = 1
        assertEquals(-1f, decoded.samples[0], 0f)
        assertThrows(IllegalArgumentException::class.java) { Lfm3Pcm16Wav.decode(source.copyOf(45)) }
    }

    @Test fun truncatedAndTrailingWavDataNeverPassHeaderClaims() {
        val valid = wav()
        assertThrows(IllegalArgumentException::class.java) { Lfm3Pcm16Wav.inspect(valid.copyOf(valid.size - 2)) }
        assertThrows(IllegalArgumentException::class.java) { Lfm3Pcm16Wav.inspect(valid + byteArrayOf(0, 0)) }
        val wrongRiff = valid.copyOf().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(4, 0x7fffffff) }
        assertThrows(IllegalArgumentException::class.java) { Lfm3Pcm16Wav.inspect(wrongRiff) }
    }

    @Test fun compressedStereoAndUnknownChunkLayoutAreRefused() {
        for ((offset, value) in listOf(20 to 3, 22 to 2, 34 to 32)) {
            val invalid = wav().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putShort(offset, value.toShort()) }
            assertThrows(IllegalArgumentException::class.java) { Lfm3Pcm16Wav.inspect(invalid) }
        }
        val unknown = wav().also { "LIST".toByteArray().copyInto(it, 36) }
        assertThrows(IllegalArgumentException::class.java) { Lfm3Pcm16Wav.inspect(unknown) }
    }

    @Test fun durationAndRateMustAgreeWithFinitePayload() {
        assertThrows(IllegalArgumentException::class.java) { Lfm3Pcm16Wav.inspect(wav(rate = 24_000, samples = 240_001)) }
        val badRate = wav().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(24, 0) }
        assertThrows(IllegalArgumentException::class.java) { Lfm3Pcm16Wav.inspect(badRate) }
        val badByteRate = wav().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(28, 17) }
        assertThrows(IllegalArgumentException::class.java) { Lfm3Pcm16Wav.inspect(badByteRate) }
        assertThrows(IllegalArgumentException::class.java) { Lfm3Pcm16Wav.inspect(ByteArray(8)) }
    }

    @Test fun audioRejectsInvalidSamplesAndSnapshotsCallerBuffer() {
        for (bad in floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY, -1.1f, 1.1f)) {
            assertThrows(IllegalArgumentException::class.java) { Lfm3MediaInputs.pcmCopy(floatArrayOf(bad), 24_000) }
        }
        assertThrows(IllegalArgumentException::class.java) { Lfm3MediaInputs.pcmCopy(FloatArray(240_001), 24_000) }
        val source = floatArrayOf(0f, 1f, -1f)
        val snapshot = Lfm3MediaInputs.pcmCopy(source, 24_000)
        source[0] = Float.NaN
        assertTrue(snapshot[0].isFinite())
    }

    @Test fun transcriptionRateIsCheckedBeforeRawPcmInspectionAndCopy() {
        val refused = assertThrows(IllegalArgumentException::class.java) {
            Lfm3MediaInputs.asrPcmCopy(floatArrayOf(Float.NaN), 24_000)
        }
        assertTrue(refused.message!!.contains("16000 Hz"))
        val source = floatArrayOf(0.25f, -0.5f)
        val input = Lfm3MediaInputs.asrPcmCopy(source, 16_000)
        source[0] = Float.NaN
        assertEquals(0.25f, input[0], 0f)
    }

    @Test fun transcriptionWavRejectsOutputRateWithoutRestrictingTtsWav() {
        val output = wav(rate = 24_000)
        assertEquals(24_000, Lfm3Pcm16Wav.inspect(output).sampleRate)
        assertEquals(24_000, Lfm3Pcm16Wav.decode(output).sampleRate)
        assertTrue(assertThrows(IllegalArgumentException::class.java) {
            Lfm3MediaInputs.asrWavDecode(output)
        }.message!!.contains("16000 Hz"))
        val input = Lfm3MediaInputs.asrWavDecode(wav(rate = 16_000))
        assertEquals(16_000, input.sampleRate)
        assertEquals(240, input.samples.size)
    }

    @Test fun actualTranscriptionAdaptersRefuseWrongRateBeforeModelServices() {
        assumeTrue("Actual media adapters exist only in the explicit LFM3 QA profile", BuildConfig.QA_LFM3_CHAT)
        val context = mock(Context::class.java)
        `when`(context.packageName).thenReturn("com.example.meowmba.test229fix")
        `when`(context.cacheDir).thenReturn(File(System.getProperty("java.io.tmpdir"), "lfm3-asr-rate-test"))
        val adapter = Lfm3MediaQa(context)
        for (spec in listOf(Lfm3BundleRegistry.AUDIO, Lfm3BundleRegistry.OMNI)) {
            val raw = assertThrows(IllegalArgumentException::class.java) {
                runBlocking { adapter.transcribe(spec.id, floatArrayOf(0f), 24_000, experimentalAcknowledged = true).toList() }
            }
            val encoded = assertThrows(IllegalArgumentException::class.java) {
                runBlocking { adapter.transcribeWav(spec.id, wav(rate = 24_000), experimentalAcknowledged = true).toList() }
            }
            assertTrue(raw.message!!.contains("16000 Hz"))
            assertTrue(encoded.message!!.contains("16000 Hz"))
        }
        // Before this fix the valid 24k WAV/raw PCM reached requireMemory,
        // then bundle verification/native opening before rate comparison.
        verify(context, never()).getSystemService(ActivityManager::class.java)
        verify(context, never()).noBackupFilesDir
    }

    @Test fun imageRejectsOverflowBeforeCopyAndSnapshotsCallerBuffer() {
        assertThrows(IllegalArgumentException::class.java) { Lfm3MediaInputs.rgbCopy(ByteArray(3), Int.MAX_VALUE, Int.MAX_VALUE) }
        assertThrows(IllegalArgumentException::class.java) { Lfm3MediaInputs.rgbCopy(ByteArray(1), 1, 1) }
        val source = byteArrayOf(1, 2, 3)
        val snapshot = Lfm3MediaInputs.rgbCopy(source, 1, 1)
        source[0] = 99
        assertEquals(1.toByte(), snapshot[0])
    }

    @Test fun multibyteInputMustFitByteBudgetWithoutSilentTruncation() {
        assertEquals("Describe this.", Lfm3MediaInputs.prompt("Describe this."))
        assertThrows(IllegalArgumentException::class.java) { Lfm3MediaInputs.prompt("界".repeat(467)) }
        assertThrows(IllegalArgumentException::class.java) { Lfm3MediaInputs.speech("界".repeat(267)) }
        assertThrows(IllegalArgumentException::class.java) { Lfm3MediaInputs.speech("x".repeat(801)) }
    }

    @Test fun mediaAdmissionDoesNotBorrowTextBudgetOrDemandColdBudgetTwice() {
        val gib = 1024L * 1024 * 1024
        val reserve = Lfm3MediaMemoryPolicy.ONGOING_RESERVE_BYTES
        assertFalse(Lfm3MediaMemoryPolicy.allows(Lfm3BundleRegistry.OMNI, 11 * gib, 4 * gib, false, false))
        assertTrue(Lfm3MediaMemoryPolicy.allows(Lfm3BundleRegistry.OMNI, 11 * gib, reserve, false, true))
        assertFalse(Lfm3MediaMemoryPolicy.allows(Lfm3BundleRegistry.OMNI, 11 * gib, reserve - 1, false, true))
        assertFalse(Lfm3MediaMemoryPolicy.allows(Lfm3BundleRegistry.VISION, 11 * gib, 8 * gib, true, false))
        assertThrows(IllegalArgumentException::class.java) { Lfm3MediaMemoryPolicy.coldFreeBytes(Lfm3BundleRegistry.TEXT) }
        assertThrows(IllegalArgumentException::class.java) { Lfm3MediaMemoryPolicy.allows(Lfm3BundleRegistry.TEXT, 11 * gib, reserve, false, true) }
    }

    @Test fun perBundlePrefixPolicyRefusesMissingOrMismatchedReasoning() {
        assertTrue(Lfm3MediaRuntimePolicy.requirePrefix(Lfm3BundleRegistry.VISION, "private_bounded", true))
        for (spec in listOf(Lfm3BundleRegistry.AUDIO, Lfm3BundleRegistry.OMNI)) {
            assertFalse(Lfm3MediaRuntimePolicy.requirePrefix(spec, "disabled", false))
            assertThrows(IllegalStateException::class.java) { Lfm3MediaRuntimePolicy.requirePrefix(spec, "private_bounded", true) }
            assertThrows(IllegalStateException::class.java) { Lfm3MediaRuntimePolicy.requirePrefix(spec, "", false) }
        }
        assertThrows(IllegalStateException::class.java) { Lfm3MediaRuntimePolicy.requirePrefix(Lfm3BundleRegistry.VISION, "private_bounded", false) }
    }

    @Test fun cappedOrPrivateMediaResultsCannotClaimComplete() {
        fun result(reason: String, private: Boolean = false, stopped: Boolean = false) =
            Lfm3MediaQa.Metrics("test", "test", 2048, reason, 1.0, 1.0, 1.0, private, stopped)
        assertTrue(result("eog").complete)
        assertFalse(result("eog", private = true).complete)
        assertFalse(result("eog", stopped = true).complete)
        assertTrue(result("max_tokens").limited)
        assertTrue(result("context_limit").limited)
        assertTrue(result("error").limited)
    }

    @Test fun bufferedSpeechNeedsExplicitCollectorOwnership() {
        val ownership = Lfm3SpeechOwnership()
        ownership.created("claimed.wav"); ownership.created("dropped.wav")
        var accepted = false
        assertTrue(ownership.claim("claimed.wav") { accepted = true })
        assertTrue(accepted)
        val deleted = mutableListOf<String>()
        ownership.cleanup { deleted += it }
        assertEquals(listOf("dropped.wav"), deleted)
        assertFalse(ownership.claim("dropped.wav"))
        assertFalse(ownership.claim("claimed.wav"))
    }

    @Test fun failedCollectorHandoffOrCleanupRetainsCoreOwnership() {
        val ownership = Lfm3SpeechOwnership()
        ownership.created("handoff.wav")
        assertThrows(OutOfMemoryError::class.java) { ownership.claim("handoff.wav") { throw OutOfMemoryError("test") } }
        assertThrows(IllegalStateException::class.java) { ownership.cleanup { throw IllegalStateException("test") } }
        assertTrue(ownership.claim("handoff.wav"))
        ownership.created("retry.wav")
        assertThrows(IllegalStateException::class.java) { ownership.created("retry.wav") }
        ownership.abandon("retry.wav")
        assertFalse(ownership.claim("retry.wav"))
    }
}
