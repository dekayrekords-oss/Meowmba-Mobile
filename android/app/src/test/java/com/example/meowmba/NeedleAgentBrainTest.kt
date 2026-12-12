package com.example.meowmba

import com.example.meowmba.core.agent.runtime.NeedleAgentBrain
import com.example.meowmba.core.agent.tools.RiskLevel
import com.example.meowmba.core.agent.tools.Tool
import com.example.meowmba.core.agent.tools.ToolDefinition
import com.example.meowmba.core.agent.tools.ToolRegistry
import com.example.meowmba.core.agent.tools.ToolResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.launch

class NeedleAgentBrainTest {
    @Test fun `text completion keeps the existing adapter contract`() = kotlinx.coroutines.test.runTest {
        var called = false
        val native = object : com.example.meowmba.core.agent.runtime.NeedleNative {
            override fun load(bytes: ByteArray) = 0
            override fun initialize(systemPrompt: String, toolsJson: String) = 0
            override fun complete(input: String, maxTokens: Int): String? { called = true; return "{}" }
            override fun reset() {}
        }
        val file = java.nio.file.Files.createTempFile("needle-text", ".cact").toFile()
        try { NeedleAgentBrain(file, native).route("please save this memory", registry()); assertTrue(called) }
        finally { file.delete() }
    }

    @Test fun `whistle preserves empty transcript and returns null on native failure`() = kotlinx.coroutines.test.runTest {
        val file = java.nio.file.Files.createTempFile("whistle", ".cact").toFile()
        val native = object : com.example.meowmba.core.agent.runtime.NeedleNative {
            override fun load(bytes: ByteArray) = 0
            override fun initialize(systemPrompt: String, toolsJson: String) = 0
            override fun complete(input: String, maxTokens: Int) = null
            override fun transcribe(pcm: FloatArray, language: String?, keywords: String?) = "{\"text\":\"\"}"
            override fun reset() {}
        }
        val fixturePins = setOf(com.example.meowmba.core.agent.runtime.NeedleModelPins.sha256(file))
        try { assertEquals("", com.example.meowmba.core.agent.runtime.DefaultWhistleNative(native, fixturePins).transcribe(file, FloatArray(4))) }
        finally { file.delete() }
        val failed = object : com.example.meowmba.core.agent.runtime.NeedleNative {
            override fun load(bytes: ByteArray) = -1
            override fun initialize(systemPrompt: String, toolsJson: String) = 0
            override fun complete(input: String, maxTokens: Int) = null
            override fun reset() {}
        }
        val failedFile = java.nio.file.Files.createTempFile("whistle-fail", ".cact").toFile()
        try { assertNull(com.example.meowmba.core.agent.runtime.DefaultWhistleNative(failed, fixturePins).transcribe(failedFile, FloatArray(4))) }
        finally { failedFile.delete() }
    }

    @Test fun `shared runtime broker serializes transactions`() = kotlinx.coroutines.test.runTest {
        val active = AtomicBoolean(false)
        val overlap = AtomicBoolean(false)
        suspend fun transaction() = com.example.meowmba.core.agent.runtime.NeedleRuntimeBroker.withLock {
            if (!active.compareAndSet(false, true)) overlap.set(true)
            kotlinx.coroutines.yield()
            active.set(false)
        }
        kotlinx.coroutines.coroutineScope { repeat(8) { launch { transaction() } } }
        assertTrue(!overlap.get())
    }

    @Test fun `speech cache survives text loading and rejects wrong model before native load`() = kotlinx.coroutines.test.runTest {
        var speechLoads = 0
        var textLoads = 0
        val native = object : com.example.meowmba.core.agent.runtime.NeedleNative {
            override fun load(bytes: ByteArray): Int { textLoads++; return 0 }
            override fun loadSpeech(bytes: ByteArray): Int { speechLoads++; return 0 }
            override fun initialize(systemPrompt: String, toolsJson: String) = 0
            override fun complete(input: String, maxTokens: Int) = "{}"
            override fun transcribe(pcm: FloatArray, language: String?, keywords: String?) = """{"text":"hello"}"""
            override fun reset() {}
        }
        val file = java.nio.file.Files.createTempFile("whistle-cache", ".cact").toFile().apply { writeText("speech fixture") }
        try {
            val pins = setOf(com.example.meowmba.core.agent.runtime.NeedleModelPins.sha256(file))
            val speech = com.example.meowmba.core.agent.runtime.DefaultWhistleNative(native, pins)
            assertEquals("hello", speech.transcribe(file, FloatArray(4)))
            NeedleAgentBrain(file, native).route("Remember that my favorite color is blue", registry())
            assertEquals("hello", speech.transcribe(file, FloatArray(4)))
            assertEquals(1, speechLoads)
            assertEquals(1, textLoads)
            file.appendText("wrong-kind or damaged model")
            assertNull(speech.transcribe(file, FloatArray(4)))
            assertEquals(1, speechLoads)
        } finally { file.delete() }
    }
    @Test fun `casual chat never loads or calls the native router`() = kotlinx.coroutines.test.runTest {
        val native = object : com.example.meowmba.core.agent.runtime.NeedleNative {
            override fun load(bytes: ByteArray): Int = error("Must not load for casual chat")
            override fun initialize(systemPrompt: String, toolsJson: String): Int = error("Must not initialize")
            override fun complete(input: String, maxTokens: Int): String? = error("Must not infer")
            override fun reset() {}
        }
        val model = java.nio.file.Files.createTempFile("needle-chat-gate", ".cact").toFile()
        try {
            val brain = NeedleAgentBrain(model, native)
            listOf("Just chillin with the cats.", "I watched a video of cats", "my computer is loud", "(buzzing)").forEach {
                assertNull(brain.route(it, registry()))
            }
        } finally { model.delete() }
    }
    @Test fun `native status distinguishes loading running and idle`() = kotlinx.coroutines.test.runTest {
        val states = mutableListOf<com.example.meowmba.core.agent.runtime.NeedleStatus>()
        val native = object : com.example.meowmba.core.agent.runtime.NeedleNative {
            override fun load(bytes: ByteArray) = 7 // Vendor APIs use negative returns for failure.
            override fun initialize(systemPrompt: String, toolsJson: String) = 12
            override fun complete(input: String, maxTokens: Int) = "{}"
            override fun reset() {}
        }
        val model = java.nio.file.Files.createTempFile("needle-status", ".cact").toFile()
        try {
            val brain = NeedleAgentBrain(model, native, onStatus = { synchronized(states) { states.add(it) }; Unit })
            brain.route("Remember that my favorite color is blue", registry())
            assertEquals(listOf(com.example.meowmba.core.agent.runtime.NeedleStatus.LOADING,
                com.example.meowmba.core.agent.runtime.NeedleStatus.RUNNING,
                com.example.meowmba.core.agent.runtime.NeedleStatus.IDLE), states)
        } finally { model.delete() }
    }

    private fun registry() = ToolRegistry().apply {
        register(object : Tool {
            override val definition = ToolDefinition(
                id = "memory.save",
                displayName = "Save memory",
                description = "Save a memory",
                inputSchema = mapOf("text" to "string"),
                riskLevel = RiskLevel.SAFE,
            )
            override suspend fun execute(args: Map<String, String>) = ToolResult.Success("unused")
        })
    }

    @Test
    fun `official call response resolves only a registered tool`() {
        val intent = NeedleAgentBrain.parse(
            """{"type":"call","success":true,"function_calls":[{"name":"memory.save","arguments":{"text":"Phoenix"}}]}""",
            registry(),
        )
        assertEquals("memory.save", intent?.toolId)
        assertEquals("Phoenix", intent?.args?.get("text"))
    }

    @Test
    fun `unknown or malformed output is declined`() {
        assertNull(NeedleAgentBrain.parse("""{"type":{},"function_calls":[]}""", registry()))
        assertNull(NeedleAgentBrain.parse("""{"type":"call","function_calls":[{"name":[]}]}""", registry()))
        assertNull(NeedleAgentBrain.parse("not json", registry()))
        assertNull(NeedleAgentBrain.parse(
            """{"type":"call","function_calls":[{"name":"shell.exec","arguments":{}}]}""",
            registry(),
        ))
    }

    @Test fun `structured arguments do not crash the native response parser`() {
        val intent = NeedleAgentBrain.parse(
            """{"type":"call","function_calls":[{"name":"memory.save","arguments":{"text":{"nested":"value"}}}]}""",
            registry(),
        )
        assertEquals("""{"nested":"value"}""", intent?.args?.get("text"))
    }

    @Test
    fun `tool schema includes declared inputs`() {
        val schema = NeedleAgentBrain.toolsJson(registry().definitions())
        assertTrue(schema.contains("memory.save"))
        assertTrue(schema.contains("text"))
    }
}
