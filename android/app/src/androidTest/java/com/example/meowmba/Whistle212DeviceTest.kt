package com.example.meowmba

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.example.meowmba.core.agent.runtime.NeedleAgentBrain
import com.example.meowmba.core.agent.runtime.NeedleStatus
import com.example.meowmba.core.agent.tools.*
import com.example.meowmba.core.audio.WhistleAsrEngine
import com.example.meowmba.core.audio.WhistleModelStore
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Requires pinned private models and a synthetic WAV; never records, plays, or executes tools. */
class Whistle212DeviceTest {
    @Test fun prerecordedSpeech_textRouterAndSilenceRemainIndependent() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val model = WhistleModelStore(context).validatedModelFile()
        assertNotNull("Pinned Whistle model must be provisioned for this check", model)
        val fixture = File(context.cacheDir, "whistle212-fixture.wav")
        assertTrue("Private synthetic fixture absent", fixture.isFile)
        val pcm = wavePcm(fixture.readBytes())
        val issues = mutableListOf<String>()
        val speech = WhistleAsrEngine(context, onIssue = { issues += it })
        val start = android.os.SystemClock.elapsedRealtime()
        val first = speech.transcribe(pcm)
        val millis = android.os.SystemClock.elapsedRealtime() - start
        assertNotNull("Decode failed: $issues", first)
        assertTrue("Synthetic speech should include its test color: $first", first!!.contains("blue", ignoreCase = true))

        val states = mutableListOf<NeedleStatus>()
        val registry = ToolRegistry().apply {
            register(object : Tool {
                override val definition = ToolDefinition(id = "memory.save", displayName = "Save memory", description = "Save a memory",
                    inputSchema = java.util.Collections.singletonMap("text", "string"), riskLevel = RiskLevel.SAFE)
                override suspend fun execute(args: Map<String, String>): ToolResult = error("Device acceptance must never execute a tool")
            })
        }
        val textModel = File(context.filesDir, "models/needle3.cact")
        assertTrue("Pinned text model must be provisioned", textModel.isFile)
        val digest = MessageDigest.getInstance("SHA-256").digest(textModel.readBytes()).joinToString("") { "%02x".format(it) }
        assertEquals("c9d915eca282ed42d1a09b143b592adb4cc6744ffe2d294adf5cfc5548170c38", digest)
        val text = NeedleAgentBrain(textModel, onStatus = { states += it })
        val firstIntent = text.route("Remember that my favorite color is blue", registry)
        assertNotNull("Existing text model must return a valid tool proposal", firstIntent)
        assertEquals("memory.save", firstIntent!!.toolId)
        assertTrue("Existing text model must remain compatible: $states", states.contains(NeedleStatus.IDLE))
        val second = speech.transcribe(pcm)
        assertNotNull(second)
        assertTrue(second!!.contains("blue", ignoreCase = true))
        val secondIntent = text.route("Remember that my favorite color is blue", registry)
        assertNotNull("Text routing must still work after speech decoding", secondIntent)
        assertEquals("memory.save", secondIntent!!.toolId)
        assertEquals(2, states.count { it == NeedleStatus.IDLE })
        assertEquals("", speech.transcribe(ShortArray(16_000)))
        assertTrue("No fallback should be needed: $issues", issues.isEmpty())
        Log.i("Whistle212", "file-only acceptance passed; first decode=${millis}ms; samples=${pcm.size}; text/speech/text ownership verified")
        Unit
    }

    private fun wavePcm(bytes: ByteArray): ShortArray {
        check(String(bytes, 0, 4) == "RIFF" && String(bytes, 8, 4) == "WAVE")
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 12
        var formatValid = false
        while (offset + 8 <= bytes.size) {
            val length = buffer.getInt(offset + 4)
            check(length >= 0 && offset.toLong() + 8 + length <= bytes.size)
            when (String(bytes, offset, 4)) {
                "fmt " -> {
                    check(length >= 16)
                    formatValid = buffer.getShort(offset + 8).toInt() == 1 && buffer.getShort(offset + 10).toInt() == 1 &&
                        buffer.getInt(offset + 12) == 16_000 && buffer.getShort(offset + 22).toInt() == 16
                }
                "data" -> {
                    check(formatValid && length % 2 == 0)
                    return ShortArray(length / 2) { buffer.getShort(offset + 8 + it * 2) }
                }
            }
            offset += 8 + length + (length and 1)
        }
        error("No PCM data")
    }
}
