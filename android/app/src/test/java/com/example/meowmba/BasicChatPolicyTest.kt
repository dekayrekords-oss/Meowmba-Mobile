package com.example.meowmba
import com.example.meowmba.core.agent.BasicChatPolicy
import org.junit.Assert.*
import org.junit.Test
class BasicChatPolicyTest {
    @Test fun preservesExplicitUserChoices() {
        assertTrue(BasicChatPolicy.preserveSelection("OpenAI (Cloud)", null, false))
        assertTrue(BasicChatPolicy.preserveSelection(null, "local", false))
        assertTrue(BasicChatPolicy.preserveSelection(null, null, true))
        assertFalse(BasicChatPolicy.preserveSelection(null, null, false))
    }
    @Test fun rejectsPressureAndKeepsConservativeHeadroom() {
        val gb = 1024L * 1024 * 1024
        assertFalse(BasicChatPolicy.allowMemory(3*gb, gb, false))
        assertFalse(BasicChatPolicy.allowMemory(8*gb, 4*gb, true))
        assertTrue(BasicChatPolicy.allowMemory(8*gb, 4*gb, false))
    }
    @Test fun admitsConfiguredColdBudgetButVetoesPressure() {
        val mb = 1024L * 1024
        val budget = BasicChatPolicy.COLD_FREE_BYTES
        assertTrue(budget > BasicChatPolicy.RESIDENT_FREE_BYTES)
        assertTrue(BasicChatPolicy.allowMemory(12 * 1024 * mb, budget, false))
        assertFalse(BasicChatPolicy.allowMemory(12 * 1024 * mb, budget - 1, false))
        assertFalse(BasicChatPolicy.allowMemory(12 * 1024 * mb, budget, true))
        assertFalse(BasicChatPolicy.allowMemory(2 * 1024 * mb, budget, false))
    }
    @Test fun residentModelDoesNotNeedItsColdBudgetAgain() {
        val mb = 1024L * 1024
        assertFalse(BasicChatPolicy.allowMemory(8*1024*mb, 1100*mb, false, resident = false))
        assertTrue(BasicChatPolicy.allowMemory(8*1024*mb, 1100*mb, false, resident = true))
        assertFalse(BasicChatPolicy.allowMemory(8*1024*mb, 899*mb, false, resident = true))
        assertFalse(BasicChatPolicy.allowMemory(8*1024*mb, 4000*mb, true, resident = true))
    }
    @Test fun stopAndPrivacyControlsAreExactNotActionPrefixes() {
        assertEquals(BasicChatPolicy.Control.STOP, BasicChatPolicy.control("Cancel!"))
        assertEquals(BasicChatPolicy.Control.MIC_OFF, BasicChatPolicy.control("turn off the microphone"))
        assertEquals(BasicChatPolicy.Control.CAMERA_OFF, BasicChatPolicy.control("CAMERA OFF"))
        assertEquals(BasicChatPolicy.Control.NONE, BasicChatPolicy.control("turn off camera and send a message"))
        assertEquals(BasicChatPolicy.Control.NONE, BasicChatPolicy.control("stop by the store"))
    }
    @Test fun boundsInputAndSeparatesChatFromActions() {
        val prompt = BasicChatPolicy.prompt("x".repeat(100000))
        assertTrue(prompt.length < 2100)
        assertFalse(prompt.contains("You are Meow"))
        assertTrue(BasicChatPolicy.SYSTEM_INSTRUCTION.contains("cannot execute tools"))
        assertEquals(!BasicChatPolicy.LOCAL_LFM_CHAT && !BasicChatPolicy.QA_SMOL_CHAT,
            prompt.endsWith("/no_think"))
    }
    @Test fun boundsAsciiCjkAndEmojiByUtf8BytesWithoutSplittingCodePoints() {
        val cap = BasicChatPolicy.INPUT_UTF8_BYTES
        assertEquals(cap, BasicChatPolicy.boundedText("x".repeat(100000)).toByteArray(Charsets.UTF_8).size)
        assertEquals(cap / 3 * 3, BasicChatPolicy.boundedText("猫".repeat(10000)).toByteArray(Charsets.UTF_8).size)
        assertEquals("😀".repeat(cap / 4), BasicChatPolicy.boundedText("😀".repeat(1000)))
        val beforeEmoji = "x".repeat(cap - 1)
        assertEquals(beforeEmoji, BasicChatPolicy.boundedText(beforeEmoji + "😀"))
        val exactEmoji = "x".repeat(cap - 4) + "😀"
        assertEquals(exactEmoji, BasicChatPolicy.boundedText(exactEmoji + "x"))
    }
    @Test fun malformedUtf16GetsWholeReplacementCodePoints() {
        val malformed = 0xD800.toChar().toString() + "x" + 0xDC00.toChar()
        assertEquals("�x�", BasicChatPolicy.boundedText(malformed))
        assertEquals(7, BasicChatPolicy.boundedText(malformed).toByteArray(Charsets.UTF_8).size)
    }
    @Test fun byteTokenBoundLeavesInstructionTemplateAndOutputReserve() {
        assertEquals(BasicChatPolicy.CONTEXT_TOKENS,
            BasicChatPolicy.INPUT_UTF8_BYTES + BasicChatPolicy.INSTRUCTION_TEMPLATE_RESERVE + BasicChatPolicy.OUTPUT_TOKENS)
        val fixedPromptBytes = BasicChatPolicy.prompt("").toByteArray(Charsets.UTF_8).size
        val systemBytes = BasicChatPolicy.SYSTEM_INSTRUCTION.toByteArray(Charsets.UTF_8).size
        assertTrue(fixedPromptBytes + systemBytes + 128 <= BasicChatPolicy.INSTRUCTION_TEMPLATE_RESERVE)
    }
}
