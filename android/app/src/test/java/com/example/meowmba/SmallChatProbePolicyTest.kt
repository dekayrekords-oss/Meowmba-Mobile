package com.example.meowmba

import com.example.meowmba.core.agent.BasicChatPolicy
import com.example.meowmba.core.agent.Lfm3QaChat
import com.example.meowmba.core.agent.Lfm3TextThermalPolicy
import com.example.meowmba.core.agent.bundles.Lfm3BundleRegistry
import org.junit.Assert.*
import org.junit.Test

class SmallChatProbePolicyTest {
    @Test fun probeDoesNotDeclareProductionFallbackValidatedOrReplacePublishedIdentity() {
        assertFalse(BuildConfig.LOCAL_SMALL_CHAT_VALIDATED)
        assertEquals(3072L * 1024 * 1024, BuildConfig.LOCAL_SMALL_CHAT_COLD_FREE_BYTES)
        assertEquals(900L * 1024 * 1024, BasicChatPolicy.RESIDENT_FREE_BYTES)
        if (BuildConfig.QA_SMALL_CHAT_PROBE) {
            assertEquals("com.example.meowmba.test229fix", BuildConfig.APPLICATION_ID)
            assertTrue(BuildConfig.LOCAL_LFM_CHAT && BuildConfig.LOCAL_SMALL_CHAT && BuildConfig.QA_LFM3_CHAT)
            assertTrue(BasicChatPolicy.MODEL_NAME.contains("QA acceptance only"))
        }
        assertEquals("lfm3-text-1_7b", Lfm3BundleRegistry.PRODUCTION_TEXT.id)
        assertFalse(Lfm3BundleRegistry.SMALL_TEXT in Lfm3BundleRegistry.all)
    }

    @Test fun smallProfileKeepsItsOwnBoundsAndSevereThermalStop() {
        val spec = Lfm3BundleRegistry.SMALL_TEXT
        assertEquals(2048, Lfm3QaChat.contextTokensFor(spec))
        assertEquals(1024, Lfm3QaChat.inputUtf8BytesFor(spec))
        assertEquals(512, Lfm3QaChat.historyUtf8BytesFor(spec))
        for (status in 0..2) assertEquals(Lfm3TextThermalPolicy.Profile(2, 128), Lfm3QaChat.textProfileFor(spec, status))
        for (status in listOf(-1, 3, 4, 5, 6, 7)) assertNull(Lfm3QaChat.textProfileFor(spec, status))
        assertNotEquals(Lfm3QaChat.runtimeKeyFor(spec), Lfm3QaChat.runtimeKeyFor(Lfm3BundleRegistry.PRODUCTION_TEXT))
    }

    @Test fun exactCandidateStaysPinnedWithItsApacheLicense() {
        val spec = Lfm3BundleRegistry.SMALL_TEXT
        assertEquals("qwen2_5-0_5b-text", spec.id)
        assertEquals(491400032L, spec.model.bytes)
        assertEquals("74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db", spec.model.sha256)
        assertEquals("9217f5db79a29953eb74d5343926648285ec7e67", spec.revision)
        assertEquals("Apache License 2.0", spec.license.name)
    }
}
