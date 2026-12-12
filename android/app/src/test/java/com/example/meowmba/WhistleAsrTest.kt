package com.example.meowmba

import com.example.meowmba.core.agent.runtime.WhistleNative
import com.example.meowmba.core.audio.AsrBackend
import com.example.meowmba.core.audio.AsrBackendStatus
import com.example.meowmba.core.audio.WhistleAsrEngine
import java.io.File
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class WhistleAsrTest {
    private class Decoder(var result: String? = "hello") : WhistleNative {
        var calls = 0
        var input = floatArrayOf()
        var hints: String? = null
        var language: String? = null
        override suspend fun transcribe(modelFile: File, pcm: FloatArray, language: String?, keywords: String?): String? {
            calls++; input = pcm.copyOf(); hints = keywords; this.language = language
            return result
        }
    }

    @Test fun `bundled model is default and requires capture and verified weights`() {
        assertEquals(AsrBackend.WHISTLE_LOCAL, AsrBackend.DEFAULT)
        assertFalse(AsrBackend.WHISTLE_LOCAL.isCloud)
        assertTrue(com.example.meowmba.core.audio.WhistleModelStore.SHA256 in com.example.meowmba.core.agent.runtime.NeedleModelPins.whistleSha256)
        fun status(capture: Boolean, weights: Boolean, runtime: Boolean = true) = AsrBackendStatus.evaluate(
            AsrBackend.WHISTLE_LOCAL, false, capture, false, whistleReady = weights, whistleRuntimeAvailable = runtime)
        assertTrue(status(true, true).available)
        assertTrue(status(false, true).reason.contains("streaming"))
        assertTrue(status(true, false).reason.contains("included Whistle"))
        assertFalse(status(true, true, false).available)
    }

    @Test fun `final pass decodes in the phone language instead of guessing`() = runBlocking {
        assertEquals("en", WhistleAsrEngine.spokenLanguage(java.util.Locale.US))
        assertEquals("fr", WhistleAsrEngine.spokenLanguage(java.util.Locale.FRANCE))
        assertEquals("en", WhistleAsrEngine.spokenLanguage(java.util.Locale.ROOT))
        val decoder = Decoder()
        WhistleAsrEngine({ File("fixture") }, { decoder }).transcribe(ShortArray(1600) { 1000 })
        assertNotNull(decoder.language)
    }

    @Test fun `digital silence and overlong turns never enter native decode`() = runBlocking {
        val decoder = Decoder()
        val issues = mutableListOf<String>()
        val engine = WhistleAsrEngine({ File("fixture") }, { decoder }, onIssue = { issues += it })
        assertEquals("", engine.transcribe(shortArrayOf()))
        assertEquals("", engine.transcribe(ShortArray(160)))
        assertNull(engine.transcribe(ShortArray(WhistleAsrEngine.MAX_SAMPLES + 1) { 1 }))
        assertEquals(0, decoder.calls)
        assertTrue(issues.single().contains("30 seconds"))
    }

    @Test fun `PCM is normalized and hints are bounded without uploading audio`() = runBlocking {
        val decoder = Decoder("  hello   world  ")
        val engine = WhistleAsrEngine({ File("fixture") }, { decoder }, keywordHints = { (1..30).joinToString("\n") { "x".repeat(100) } })
        assertEquals("hello world", engine.transcribe(shortArrayOf(Short.MIN_VALUE, 0, Short.MAX_VALUE)))
        assertArrayEquals(floatArrayOf(-1f, 0f, 32767f / 32768f), decoder.input, 0f)
        assertEquals(16, decoder.hints!!.lines().size)
        assertTrue(decoder.hints!!.lines().all { it.length == 64 })
    }

    @Test fun `no speech stays empty while decode failure visibly falls back`() = runBlocking {
        val issues = mutableListOf<String>()
        val decoder = Decoder("")
        val engine = WhistleAsrEngine({ File("fixture") }, { decoder }, onIssue = { issues += it })
        assertEquals("", engine.transcribe(shortArrayOf(1)))
        decoder.result = null
        assertNull(engine.transcribe(shortArrayOf(1)))
        decoder.result = "x".repeat(8193)
        assertNull(engine.transcribe(shortArrayOf(1)))
        assertEquals(2, issues.size)
        assertTrue(issues.all { it.contains("live-listening text") })
    }

    @Test fun `missing weights keep streaming text and report repair`() = runBlocking {
        val decoder = Decoder()
        val issues = mutableListOf<String>()
        val engine = WhistleAsrEngine({ null }, { decoder }, onIssue = { issues += it })
        assertNull(engine.transcribe(shortArrayOf(1)))
        assertEquals(0, decoder.calls)
        assertTrue(issues.single().contains("repair"))
    }

    @Test fun `cancelled turn cannot deliver a late native result`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        var delivered = false
        val decoder = object : WhistleNative {
            override suspend fun transcribe(modelFile: File, pcm: FloatArray, language: String?, keywords: String?): String? {
                entered.complete(Unit)
                withContext(NonCancellable) { released.await() }
                return "late text"
            }
        }
        val engine = WhistleAsrEngine({ File("fixture") }, { decoder })
        val job = launch { engine.transcribe(shortArrayOf(1)); delivered = true }
        entered.await(); job.cancel(); released.complete(Unit); job.join()
        assertFalse(delivered)
    }
}
