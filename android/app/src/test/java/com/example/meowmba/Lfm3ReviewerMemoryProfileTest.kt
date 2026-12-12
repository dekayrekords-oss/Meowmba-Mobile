package com.example.meowmba

import com.example.meowmba.core.agent.BasicChatPolicy
import com.example.meowmba.core.agent.Lfm3QaChat
import com.example.meowmba.core.agent.Lfm3ReviewerMemoryProfile as Reviewer
import com.example.meowmba.core.agent.Lfm3TextThermalPolicy as Thermal
import com.example.meowmba.core.agent.bundles.Lfm3BundleRegistry as Registry
import org.junit.Assert.*
import org.junit.Test

class Lfm3ReviewerMemoryProfileTest {
    private val qa = "com.example.meowmba.test229fix"

    @Test fun offNeverChangesExistingProductionOrDisabledWorkload() {
        for (id in listOf("com.meow.meowmba", qa, "com.example.meowmba")) {
            for (backend in listOf(false, true)) {
                val profile = Reviewer.resolve("off", id, backend, qaEnabled = false)
                assertEquals(Reviewer.Mode.OFF, profile.mode)
                assertEquals(listOf(2048, 4, 1400, 1800, 192), listOf(profile.contextTokens,
                    profile.maxCpuThreads, profile.inputUtf8Bytes, profile.historyUtf8Bytes, profile.outputTokens))
                assertEquals("adaptive-cpu-v1", profile.runtimeKey)
            }
        }
    }

    @Test fun baselineSeparatesDiagnosticsWithoutReducingWorkload() {
        val baseline = Reviewer.resolve("baseline", qa, backendEnabled = true, qaEnabled = true)
        val off = Reviewer.resolve("off", "com.meow.meowmba", backendEnabled = true, qaEnabled = false)
        assertEquals(Reviewer.Mode.BASELINE, baseline.mode)
        assertEquals(off.copy(mode = baseline.mode, runtimeKey = baseline.runtimeKey), baseline)
        assertNotEquals(off.runtimeKey, baseline.runtimeKey)
    }

    @Test fun fitBoundsContextAndHistoryWithoutSubstitutingWeightsOrReducingNormalOutput() {
        val fit = Reviewer.resolve("fit", qa, backendEnabled = true, qaEnabled = true)
        assertEquals(Reviewer.Mode.FIT, fit.mode)
        assertEquals(1024, fit.contextTokens)
        assertEquals(2, fit.maxCpuThreads)
        assertEquals(448, fit.inputUtf8Bytes)
        assertEquals(512, fit.historyUtf8Bytes)
        assertEquals(192, fit.outputTokens)
        assertTrue(fit.runtimeKey.contains("batch32-compact-swa"))
        assertEquals("3793e1e6e2266919d6e015287221b41100175a98eddaba92e111aed3b05c93c4", Registry.PRODUCTION_TEXT.model.sha256)
    }

    @Test fun enabledExperimentsRequireTheExactQaBackendAndNoOtherWorkload() {
        for (mode in listOf("baseline", "fit")) {
            val attempts = listOf(
                Triple("com.meow.meowmba", true, true),
                Triple("com.example.meowmba", true, true),
                Triple(qa, false, true),
                Triple(qa, true, false),
            )
            for ((id, backend, qaEnabled) in attempts) {
                assertTrue("$mode must reject $id/$backend/$qaEnabled",
                    runCatching { Reviewer.resolve(mode, id, backend, qaEnabled) }.isFailure)
            }
            assertTrue(runCatching { Reviewer.resolve(mode, qa, true, true, incompatibleWorkload = true) }.isFailure)
        }
    }

    @Test fun malformedModeDoesNotBecomeOffOrAnotherExperiment() {
        for (mode in listOf("", "FIT", " fit", "fit ", "false", "production", "../fit")) {
            assertTrue(mode, runCatching { Reviewer.resolve(mode, qa, true, true) }.isFailure)
        }
    }

    @Test fun workloadCapsDoNotWeakenThermalPacingOrIncreaseModerateOutput() {
        val fit = Reviewer.resolve("fit", qa, true, true)
        val baseline = Reviewer.resolve("baseline", qa, true, true)
        assertEquals(Thermal.Profile(2, 192), fit.cap(requireNotNull(Thermal.coldProfile(Thermal.STATUS_NONE))))
        assertEquals(Thermal.Profile(2, 128), fit.cap(requireNotNull(Thermal.coldProfile(Thermal.STATUS_MODERATE))))
        assertEquals(Thermal.Profile(4, 192), baseline.cap(Thermal.Profile(8, 512)))
        assertEquals(Thermal.Profile(2, 128), baseline.cap(requireNotNull(Thermal.coldProfile(Thermal.STATUS_MODERATE))))
        for (status in listOf(-1, 3, 4, 5, 6, 7, Int.MAX_VALUE)) {
            assertNull(Lfm3QaChat.textProfileFor(Registry.PRODUCTION_TEXT, status))
        }
    }

    @Test fun compiledQaMetadataMatchesTheSelectedOriginalModelEngine() {
        val selected = Reviewer.configured
        assertEquals(selected.contextTokens, Lfm3QaChat.contextTokensFor(Registry.PRODUCTION_TEXT))
        assertEquals(selected.inputUtf8Bytes, Lfm3QaChat.inputUtf8BytesFor(Registry.PRODUCTION_TEXT))
        assertEquals(selected.historyUtf8Bytes, Lfm3QaChat.historyUtf8BytesFor(Registry.PRODUCTION_TEXT))
        assertEquals("llama:${Registry.PRODUCTION_TEXT.fingerprint}:ctx${selected.contextTokens}:${selected.runtimeKey}",
            Lfm3QaChat.runtimeKeyFor(Registry.PRODUCTION_TEXT))
        if (selected.mode != Reviewer.Mode.OFF) {
            assertEquals(qa, BuildConfig.APPLICATION_ID)
            assertTrue(BuildConfig.QA_LFM3_CHAT && BuildConfig.LOCAL_LFM_CHAT)
            assertSame(Registry.PRODUCTION_TEXT, Registry.TEXT)
            assertEquals(selected.contextTokens, BasicChatPolicy.CONTEXT_TOKENS)
            assertEquals(selected.inputUtf8Bytes, BasicChatPolicy.INPUT_UTF8_BYTES)
            assertEquals(192, BasicChatPolicy.OUTPUT_TOKENS)
            assertEquals(2048L * 1024 * 1024, BasicChatPolicy.COLD_FREE_BYTES)
            assertEquals(900L * 1024 * 1024, BasicChatPolicy.RESIDENT_FREE_BYTES)
            assertTrue(BasicChatPolicy.MODEL_NAME.contains("QA reviewer"))
        }
    }
}
