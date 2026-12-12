package com.example.meowmba

import android.content.Context
import com.example.meowmba.core.agent.BasicChatPolicy
import com.example.meowmba.core.agent.BasicChatProvider
import com.example.meowmba.core.agent.ModelResponse
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions

/** Active QA-profile contracts; native quality and memory measurements are separate device tests. */
class SmolQaProfileTest {
    private val mib = 1024L * 1024
    private val minimumTotal = 3072L * mib

    @Before fun onlyForExplicitSmolQaProfile() {
        assumeTrue("Smol is an explicit QA alternative; production retains Qwen", BuildConfig.QA_SMOL_CHAT)
    }

    @Test fun activeProfileIsRestrictedToTheDedicatedQaPackage() {
        assertEquals("com.example.meowmba.test229fix", BuildConfig.APPLICATION_ID)
        assertTrue(BasicChatPolicy.QA_SMOL_CHAT)
        assertEquals("Basic offline chat", BasicChatPolicy.LABEL)
        assertTrue(BasicChatPolicy.MODEL_NAME.contains("SmolLM2-135M"))
        assertEquals(1792L * mib, BuildConfig.QA_SMOL_COLD_FREE_BYTES)
    }

    @Test fun contextBudgetLeavesSeparateInstructionAndOutputReserves() {
        assertEquals(1024, BasicChatPolicy.CONTEXT_TOKENS)
        assertEquals(128, BasicChatPolicy.OUTPUT_TOKENS)
        assertEquals(520, BasicChatPolicy.INSTRUCTION_TEMPLATE_RESERVE)
        assertEquals(376, BasicChatPolicy.INPUT_UTF8_BYTES)
        assertEquals(BasicChatPolicy.CONTEXT_TOKENS,
            BasicChatPolicy.INPUT_UTF8_BYTES + BasicChatPolicy.INSTRUCTION_TEMPLATE_RESERVE + BasicChatPolicy.OUTPUT_TOKENS)
        assertTrue(BasicChatPolicy.SYSTEM_INSTRUCTION.contains("cannot execute tools"))
        assertEquals("hello", BasicChatPolicy.prompt("hello"))
        assertFalse(BasicChatPolicy.prompt("hello").contains("/no_think"))
        assertFalse(BasicChatPolicy.prompt("hello").contains(BasicChatPolicy.SYSTEM_INSTRUCTION))
    }

    @Test fun asciiCjkAndEmojiInputsAreBoundedByUtf8Bytes() {
        assertEquals("x".repeat(376), BasicChatPolicy.boundedText("x".repeat(10_000)))
        assertEquals("猫".repeat(125), BasicChatPolicy.boundedText("猫".repeat(10_000)))
        assertEquals("😀".repeat(94), BasicChatPolicy.boundedText("😀".repeat(10_000)))
        for (input in listOf("x".repeat(10_000), "猫".repeat(10_000), "😀".repeat(10_000))) {
            val bounded = BasicChatPolicy.boundedText(input)
            assertTrue(bounded.toByteArray(Charsets.UTF_8).size <= 376)
            assertEquals(bounded, BasicChatPolicy.prompt(input))
        }
    }

    @Test fun boundaryTruncationPreservesWholeUnicodeCodePoints() {
        assertEquals("x".repeat(375), BasicChatPolicy.boundedText("x".repeat(375) + "😀"))
        val exactEmoji = "x".repeat(372) + "😀"
        assertEquals(exactEmoji, BasicChatPolicy.boundedText(exactEmoji + "x"))
        val exactCjk = "x".repeat(373) + "猫"
        assertEquals(exactCjk, BasicChatPolicy.boundedText(exactCjk + "猫"))
        val malformed = 0xD800.toChar().toString() + "x" + 0xDC00.toChar()
        assertEquals("�x�", BasicChatPolicy.boundedText(malformed))
        assertEquals("x".repeat(373) + "�", BasicChatPolicy.boundedText("x".repeat(373) + 0xD800.toChar() + "x"))
    }

    @Test fun measuredColdAdmissionIsInclusiveWithoutWeakeningResidentHeadroom() {
        assertEquals(1792L * mib, BasicChatPolicy.COLD_FREE_BYTES)
        assertEquals(900L * mib, BasicChatPolicy.RESIDENT_FREE_BYTES)
        val cold = BasicChatPolicy.COLD_FREE_BYTES
        assertFalse(BasicChatPolicy.allowMemory(minimumTotal, cold - 1, false))
        assertTrue(BasicChatPolicy.allowMemory(minimumTotal, cold, false))
        assertTrue(BasicChatPolicy.allowMemory(minimumTotal, cold + 1, false))
        assertFalse(BasicChatPolicy.allowMemory(minimumTotal, 900L * mib, false))
        assertTrue(BasicChatPolicy.allowMemory(minimumTotal, 900L * mib, false, resident = true))
        assertFalse(BasicChatPolicy.allowMemory(minimumTotal, 900L * mib - 1, false, resident = true))
        assertFalse(BasicChatPolicy.allowMemory(minimumTotal, 899L * mib, false, resident = true))
    }

    @Test fun reviewerReadingsPassPolicyButPressureAndSmallDevicesStillVeto() {
        // These are policy-boundary checks, not induced global-pressure or native-memory tests.
        for (availableMiB in listOf(2281L, 2305L, 2485L)) {
            assertTrue(BasicChatPolicy.allowMemory(6L * 1024 * mib, availableMiB * mib, false))
            assertFalse(BasicChatPolicy.allowMemory(6L * 1024 * mib, availableMiB * mib, true))
        }
        assertFalse(BasicChatPolicy.allowMemory(minimumTotal - 1, 4000L * mib, false))
        assertFalse(BasicChatPolicy.allowMemory(2048L * mib, 4000L * mib, false))
        assertFalse(BasicChatPolicy.allowMemory(minimumTotal, 4000L * mib, true))
        assertFalse(BasicChatPolicy.allowMemory(minimumTotal, 900L * mib, true, resident = true))
    }

    @Test fun selectedSpecPinsDerivedModelAndDistinctLegalProvenance() {
        val spec = BasicChatProvider.SPEC
        assertEquals("smollm2-135m-chatml-qa", spec.id)
        assertEquals("basic_chat/SmolLM2_135M_Instruct-chatml.litertlm", spec.assetPath)
        assertEquals(142819328L, spec.byteCount)
        assertEquals("fc669ecfaa7cfc743c67caf2ffe49ad5203efffccc697786cec66e68958529bd", spec.sha256)
        assertEquals("basic_chat/SMOL_DERIVED_LICENSE.txt", spec.licenseAssetPath)
        assertEquals("basic_chat/SMOL_DERIVED_NOTICE.txt", spec.noticeAssetPath)
        assertEquals("basic_chat/SMOL_DERIVED_PROVENANCE.json", BasicChatProvider.PROVENANCE_ASSET)
        assertEquals("8111e0a65fda719f0a6855e8e1a8ec8c3f9ccb22", spec.publisherRevision)
        assertEquals("0.16.1", spec.minimumRuntimeVersion)
        assertEquals(":basic-smol135-cpu2-128-ctx1024", BasicChatPolicy.RUNTIME_KEY_SUFFIX)
    }

    @Test fun basicProviderStillRefusesOneShotToolPlanningWithoutAccessingAssets() = runTest {
        val context = mock(Context::class.java)
        val provider = BasicChatProvider(context)
        for (prompt in listOf("send an email", "control my phone", "make a website")) {
            val response = provider.generate(prompt)
            assertTrue(response is ModelResponse.Error)
            assertTrue((response as ModelResponse.Error).message.contains("cannot plan tools or advanced workflows"))
        }
        verifyNoInteractions(context)
    }
}
