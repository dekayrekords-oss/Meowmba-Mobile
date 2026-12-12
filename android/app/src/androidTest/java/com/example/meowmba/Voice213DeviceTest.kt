package com.example.meowmba

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.example.meowmba.core.audio.*
import com.example.meowmba.core.security.SecureStorageManager
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Provisioned file-only timing/recognition check; never opens the mic or plays audio. */
class Voice213DeviceTest {
    @Test fun baselineWhisperTiming() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val engine = WhisperAsrEngine(context)
        try {
            val pcm = fixture()
            val start = android.os.SystemClock.elapsedRealtime()
            val first = engine.transcribe(pcm)
            val firstMs = android.os.SystemClock.elapsedRealtime() - start
            val again = android.os.SystemClock.elapsedRealtime()
            val second = engine.transcribe(pcm)
            val warmMs = android.os.SystemClock.elapsedRealtime() - again
            val quiet = engine.transcribe(ShortArray(pcm.size) { (pcm[it].toInt() / 16).toShort() })
            assertTrue("Whisper must recognize the fixture's color", first?.contains("blue", true) == true)
            assertTrue(second?.contains("blue", true) == true)
            Log.i("Voice213", "baselineWhisper coldTotalMs=$firstMs reusedDecodeMs=$warmMs " +
                "quietColorRecognized=${quiet?.contains("blue", true) == true} samples=${pcm.size}")
        } finally { engine.release() }
        Unit
    }

    @Test fun preparedWhisperAndWhistleRecognizeFileWithoutChangingSettings() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val storage = SecureStorageManager(context)
        val selection = storage.getPreference(AsrBackend.PREF_KEY)
        val micEnabled = MicrophonePrivacy.isEnabled(storage)
        val cameraEnabled = storage.getBooleanPreference("camera_enabled", false)
        val brain = storage.getPreference("brain_provider")?.takeIf {
            it in setOf("local", "meow", "openrouter", "bigpickle", "anthropic", "openai", "custom")
        } ?: "other_or_default"
        val engine = WhisperAsrEngine(context)
        try {
            val pcm = fixture()
            val init = android.os.SystemClock.elapsedRealtime()
            assertTrue(engine.prepare())
            val initMs = android.os.SystemClock.elapsedRealtime() - init
            val decode = android.os.SystemClock.elapsedRealtime()
            assertTrue(engine.transcribe(pcm)?.contains("blue", true) == true)
            val decodeMs = android.os.SystemClock.elapsedRealtime() - decode
            // A quieter recording exercises the final decoder, not live microphone sensitivity.
            val quiet = ShortArray(pcm.size) { (pcm[it].toInt() / 16).toShort() }
            assertTrue("Quiet Whisper recording should retain its test color", engine.transcribe(quiet)?.contains("blue", true) == true)
            val issues = mutableListOf<String>()
            val whistle = WhistleAsrEngine(context, onIssue = { issues += it })
            val whistleStart = android.os.SystemClock.elapsedRealtime()
            assertTrue("Whistle fixture: $issues", whistle.transcribe(pcm)?.contains("blue", true) == true)
            val whistleMs = android.os.SystemClock.elapsedRealtime() - whistleStart
            assertTrue(whistle.transcribe(quiet)?.contains("blue", true) == true)
            assertTrue(issues.isEmpty())
            assertEquals(selection, storage.getPreference(AsrBackend.PREF_KEY))
            assertEquals(micEnabled, MicrophonePrivacy.isEnabled(storage))
            assertEquals(cameraEnabled, storage.getBooleanPreference("camera_enabled", false))
            Log.i("Voice213", "fileChecks initMs=$initMs whisperDecodeMs=$decodeMs whistleColdTotalMs=$whistleMs " +
                "backend=${AsrBackend.fromId(selection).id} brain=$brain micEnabled=$micEnabled cameraEnabled=$cameraEnabled samples=${pcm.size}")
        } finally { engine.releaseAndAwait() }
        Unit
    }

    private fun fixture(): ShortArray {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val bytes = File(context.cacheDir, "voice213-fixture.wav").readBytes()
        check(String(bytes, 0, 4) == "RIFF" && String(bytes, 8, 4) == "WAVE")
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 12
        var valid = false
        while (offset + 8 <= bytes.size) {
            val length = buffer.getInt(offset + 4)
            check(length >= 0 && offset.toLong() + 8 + length <= bytes.size)
            when (String(bytes, offset, 4)) {
                "fmt " -> { check(length >= 16); valid = buffer.getShort(offset + 8).toInt() == 1 &&
                    buffer.getShort(offset + 10).toInt() == 1 && buffer.getInt(offset + 12) == 16_000 &&
                    buffer.getShort(offset + 22).toInt() == 16 }
                "data" -> { check(valid && length % 2 == 0)
                    return ShortArray(length / 2) { buffer.getShort(offset + 8 + it * 2) } }
            }
            offset += 8 + length + (length and 1)
        }
        error("PCM fixture missing")
    }
}
