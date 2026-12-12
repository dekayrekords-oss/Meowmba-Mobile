package com.example.meowmba

import com.example.meowmba.core.agent.BasicChatPolicy
import com.example.meowmba.core.agent.Lfm3ConversationWindow
import com.example.meowmba.core.agent.Lfm3QaChat
import com.example.meowmba.core.agent.Lfm3TextThermalPolicy as Thermal
import com.example.meowmba.core.agent.bundles.Lfm3BundleRegistry as Registry
import com.example.meowmba.core.agent.bundles.Lfm3Capability
import com.example.meowmba.core.agent.bundles.Lfm3FileRole
import com.example.meowmba.core.agent.bundles.Lfm3TestedStatus
import org.junit.Assert.*
import org.junit.Test

class Lfm3QaCompactPolicyTest {
    private val compact = Registry.QA_COMPACT_TEXT
    private val original = Registry.PRODUCTION_TEXT

    @Test fun compactCheckpointHasIndependentImmutableIdentityAndCompleteNotice() {
        assertEquals("lfm3-text-1_7b-qad-compact", compact.id)
        assertEquals("LFM3-1.7B-QAD-Q4_0.gguf", compact.model.name)
        assertEquals(1_049_615_680L, compact.model.bytes)
        assertEquals("43a7d09a0e9cba91b63eb7052488b9564569bddfd65754d2e426465e572a7452", compact.model.sha256)
        assertEquals(original.repository, compact.repository)
        assertEquals(original.revision, compact.revision)
        assertEquals(original.template, compact.template)
        assertEquals(original.license, compact.license)
        assertEquals(original.runtime, compact.runtime)
        assertEquals(setOf(Lfm3Capability.TEXT), compact.capabilities)
        assertEquals(Lfm3TestedStatus.UNTESTED, compact.testedStatus)
        assertNotEquals(original.fingerprint, compact.fingerprint)
        val notice = compact.files.single { it.role == Lfm3FileRole.NOTICE }
        assertEquals("lfm3/text/NOTICE", notice.packagedAsset)
        assertEquals(1167L, notice.bytes)
        assertEquals("f6942af6697b7d23cfa44fd3a591363471f505a73261b79df758fa5a798cd3f1", notice.sha256)
        assertTrue(runCatching { compact.artifactUrl(notice) }.isFailure)
        assertEquals(original.files.single { it.role == Lfm3FileRole.LICENSE },
            compact.files.single { it.role == Lfm3FileRole.LICENSE })
    }

    @Test fun acceptedProductionDescriptorStaysUnchangedInEveryQaConfiguration() {
        assertEquals("lfm3-text-1_7b", original.id)
        assertEquals("LFM3-1.7B", original.label)
        assertEquals("LFM3-1.7B-Q4_K_M.gguf", original.model.name)
        assertEquals(1_099_627_808L, original.model.bytes)
        assertEquals("3793e1e6e2266919d6e015287221b41100175a98eddaba92e111aed3b05c93c4", original.model.sha256)
        assertEquals(2, original.files.size)
        assertTrue(original in Registry.productionBundles)
        assertFalse(compact in Registry.productionBundles)
        assertSame(original, Registry.byId(original.id))
    }

    @Test fun onlyExplicitQaFlagSelectsCompactPrimaryWithoutAddingAnAutomaticCandidate() {
        // The private Qwen chat app packages the direct LFM3 profile as its
        // only primary. It must never select the separate compact QA pack.
        val expectedPrimary = when {
            BuildConfig.QA_QWEN4_LFM3_CHAT -> {
                assertEquals("com.example.meowmba.qwen4test", BuildConfig.APPLICATION_ID)
                assertFalse(BuildConfig.QA_COMPACT_LFM_CHAT)
                Registry.DIRECT_TEXT
            }
            BuildConfig.QA_COMPACT_LFM_CHAT -> compact
            else -> original
        }
        assertSame(expectedPrimary, Registry.TEXT)
        assertSame(expectedPrimary, Registry.byId(expectedPrimary.id))
        assertEquals(5, Registry.all.size)
        assertEquals(4, Registry.all.count { it.repository.startsWith("LiquidAI/") })
        assertEquals(1, Registry.all.count { it.capabilities == setOf(Lfm3Capability.TEXT) })
        assertTrue(Registry.TEXT in Registry.all)
        assertSame(if (BuildConfig.QA_COMPACT_LFM_CHAT) compact else null, Registry.byId(compact.id))
        assertTrue(runCatching { (Registry.all as MutableList<*>).clear() }.isFailure)
        if (BuildConfig.QA_COMPACT_LFM_CHAT) {
            assertEquals("com.example.meowmba.test229fix", BuildConfig.APPLICATION_ID)
            assertTrue(BuildConfig.QA_LFM3_CHAT && BuildConfig.LOCAL_LFM_CHAT)
            assertEquals(2048L * 1024 * 1024, BasicChatPolicy.COLD_FREE_BYTES)
        }
        assertEquals(900L * 1024 * 1024, BasicChatPolicy.RESIDENT_FREE_BYTES)
    }

    @Test fun compactWorkloadIsBoundedAtEverySupportedThermalLevel() {
        assertEquals(1024, Lfm3QaChat.contextTokensFor(compact))
        assertEquals(512, Lfm3QaChat.inputUtf8BytesFor(compact))
        assertEquals(512, Lfm3QaChat.historyUtf8BytesFor(compact))
        for (status in Thermal.STATUS_NONE..Thermal.STATUS_MODERATE) {
            assertEquals(Thermal.Profile(2, 128), Lfm3QaChat.textProfileFor(compact, status))
        }
        for (status in listOf(-1, Thermal.STATUS_SEVERE, Thermal.STATUS_CRITICAL, Thermal.STATUS_EMERGENCY,
            Thermal.STATUS_SHUTDOWN, 7)) assertNull(Lfm3QaChat.textProfileFor(compact, status))
        assertTrue(Lfm3QaChat.runtimeKeyFor(compact).contains(":ctx1024:qad-compact-cpu2-128-batch32-v1"))
        assertNotEquals(Lfm3QaChat.runtimeKeyFor(original), Lfm3QaChat.runtimeKeyFor(compact))
    }

    @Test fun originalWorkloadChangesOnlyForTheExplicitReviewerQaProfile() {
        val fit = BuildConfig.QA_REVIEWER_PROFILE == "fit"
        assertEquals(if (fit) 1024 else 2048, Lfm3QaChat.contextTokensFor(original))
        assertEquals(if (fit) 448 else 1400, Lfm3QaChat.inputUtf8BytesFor(original))
        assertEquals(if (fit) 512 else 1800, Lfm3QaChat.historyUtf8BytesFor(original))
        assertEquals(Thermal.Profile(if (fit) 2 else 4, 192), Lfm3QaChat.textProfileFor(original, Thermal.STATUS_NONE))
        assertEquals(Thermal.Profile(2, 128), Lfm3QaChat.textProfileFor(original, Thermal.STATUS_MODERATE))
        val suffix = when (BuildConfig.QA_REVIEWER_PROFILE) {
            "baseline" -> "qa-reviewer-baseline-cpu4-192-batch64-v1"
            "fit" -> "qa-reviewer-fit-cpu2-192-batch32-compact-swa-v1"
            else -> "adaptive-cpu-v1"
        }
        assertEquals("llama:${original.fingerprint}:ctx${if (fit) 1024 else 2048}:$suffix", Lfm3QaChat.runtimeKeyFor(original))
    }

    @Test fun selectedBasicMetadataMatchesActualCompactEngineAndUtf8Policy() {
        assertEquals(Lfm3QaChat.contextTokensFor(Registry.TEXT), Lfm3QaChat.CONTEXT_TOKENS)
        if (BuildConfig.QA_COMPACT_LFM_CHAT) {
            assertEquals(1024, BasicChatPolicy.CONTEXT_TOKENS)
            assertEquals(128, BasicChatPolicy.OUTPUT_TOKENS)
            assertEquals(2, Lfm3QaChat.THREADS)
            assertEquals(128, Lfm3QaChat.OUTPUT_TOKENS)
            assertEquals(512, BasicChatPolicy.INPUT_UTF8_BYTES)
            assertEquals(384, BasicChatPolicy.INSTRUCTION_TEMPLATE_RESERVE)
            assertEquals(512, BasicChatPolicy.boundedText("x".repeat(1000)).toByteArray(Charsets.UTF_8).size)
            assertEquals(510, BasicChatPolicy.boundedText("猫".repeat(1000)).toByteArray(Charsets.UTF_8).size)
            assertTrue(BasicChatPolicy.MODEL_NAME.contains("QAD"))
        } else if (BuildConfig.QA_REVIEWER_PROFILE == "fit") {
            assertEquals(1024, BasicChatPolicy.CONTEXT_TOKENS)
            assertEquals(448, BasicChatPolicy.INPUT_UTF8_BYTES)
            assertEquals(2, Lfm3QaChat.THREADS)
            assertEquals(192, BasicChatPolicy.OUTPUT_TOKENS)
            assertEquals(192, Lfm3QaChat.OUTPUT_TOKENS)
            assertEquals(447, BasicChatPolicy.boundedText("猫".repeat(1000)).toByteArray(Charsets.UTF_8).size)
            assertEquals(384, BasicChatPolicy.INSTRUCTION_TEMPLATE_RESERVE)
            assertTrue(BasicChatPolicy.MODEL_NAME.contains("reviewer fit"))
        }
    }

    @Test fun compactHistoryReleasesWholeExchangesAt512Utf8Bytes() {
        val history = Lfm3ConversationWindow(Lfm3QaChat.historyUtf8BytesFor(compact))
        assertTrue(history.messagesFor("synthetic").isEmpty())
        history.complete("synthetic", "猫".repeat(170), "OK")
        assertEquals(512, history.messagesFor("synthetic").sumOf { it.second.toByteArray(Charsets.UTF_8).size })
        history.complete("synthetic", "new", "answer")
        assertEquals(listOf("new", "answer"), history.messagesFor("synthetic").map { it.second })
        history.complete("synthetic", "x".repeat(513), "answer")
        assertTrue(history.messagesFor("synthetic").isEmpty())
    }
}
