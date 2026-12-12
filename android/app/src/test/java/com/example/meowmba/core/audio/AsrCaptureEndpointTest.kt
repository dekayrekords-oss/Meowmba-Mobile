package com.example.meowmba.core.audio

import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AsrCaptureEndpointTest {
    @Test fun capturedSpeechWithNoStreamingWordsStillReachesFinalDecoderOnQuietTail() = runTest {
        val gate = SpeechEnergyGate(16_000)
        val recording = PcmRingBuffer(32_000)
        var wasOpen = false
        var endpoints = 0
        var decodes = 0
        val delivered = mutableListOf<String>()
        val finalizer = SpeechFinalizer(this, refine = { audio ->
            decodes++
            assertTrue(audio.any { it == 17_170.toShort() })
            "Hello"
        }, deliver = { text, _ -> delivered += text })
        try {
            val chunks = listOf(ShortArray(1_600) { 17_170 }) + List(24) { ShortArray(1_600) }
            for (chunk in chunks) {
                val open = gate.shouldDecode(chunk, chunk.size)
                val finish = AsrCaptureEndpoint.finishOnQuietTail(wasOpen, open, recording.size)
                if (open || finish) recording.append(chunk)
                if (finish) {
                    endpoints++
                    assertTrue(finalizer.offer("", recording.snapshot()))
                    recording.clear(); gate.reset()
                }
                wasOpen = open && !finish
            }
            advanceUntilIdle()
            assertEquals(1, endpoints)
            assertEquals(1, decodes)
            assertEquals(listOf("Hello"), delivered)
        } finally { finalizer.close() }
    }

    @Test fun quietRoomAndHardwareMuteDoNotCreateAudioOnlyTurns() {
        for (amplitude in listOf(0, 130)) {
            val gate = SpeechEnergyGate(16_000)
            var wasOpen = false
            repeat(200) {
                val open = gate.shouldDecode(ShortArray(1_600) { amplitude.toShort() }, 1_600)
                assertFalse(open)
                assertFalse(AsrCaptureEndpoint.finishOnQuietTail(wasOpen, open, 0))
                wasOpen = open
            }
        }
    }

    @Test fun quietTailEndpointsEvenWithoutAnOptionalFinalDecoder() {
        assertTrue(AsrCaptureEndpoint.finishOnQuietTail(true, false, 16_000))
        assertFalse(AsrCaptureEndpoint.finishOnQuietTail(true, false, 0))
        assertFalse(AsrCaptureEndpoint.finishOnQuietTail(true, true, 16_000))
    }

    @Test fun decoderBlankTokensCanOnlyEndACaptureAfterAcousticQuiet() {
        val gate = SpeechEnergyGate(16_000)
        val speech = ShortArray(1_600) { 17_170 }
        val silence = ShortArray(1_600)
        repeat(90) {
            assertTrue(gate.shouldDecode(speech, speech.size))
            assertFalse(gate.hasEndpointSilence)
        }
        repeat(15) { gate.shouldDecode(silence, silence.size) }
        assertFalse(gate.hasEndpointSilence)
        assertTrue(gate.shouldDecode(silence, silence.size))
        assertTrue(gate.hasEndpointSilence)
        assertTrue(gate.shouldDecode(speech, speech.size))
        assertFalse(gate.hasEndpointSilence)
    }
}
