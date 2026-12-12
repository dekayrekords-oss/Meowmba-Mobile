package com.example.meowmba.core.agent.bundles

import org.junit.Assert.*
import org.junit.Test
import java.net.URI

class Lfm3BundleRegistryTest {
    @Test fun fourPinnedBundlesContainOneQuantizationAndEveryRequiredCompanion() {
        val all = Lfm3BundleRegistry.productionBundles.filter { it.repository.startsWith("LiquidAI/") }
        assertEquals(4, all.size)
        assertEquals(setOf("LFM3-1.7B", "LFM3-VL-2B", "LFM3-Audio-2B", "LFM3-Omni-2B"), all.map { it.label }.toSet())
        val revisions = mapOf(
            "LiquidAI/LFM3-1.7B-GGUF" to "4b423c332fd97961416f2e8b69467758fd27370d",
            "LiquidAI/LFM3-VL-2B-GGUF" to "017b19da2dcffadb41d67745941f3d785f0d162f",
            "LiquidAI/LFM3-Audio-2B-GGUF" to "642697a5597a675cb819ed236ac415c1e60a4f6f",
            "LiquidAI/LFM3-Omni-2B-GGUF" to "5e850dad8e109c728e99d24660fed65bb3c2c362",
        )
        for (spec in all) {
            assertEquals(revisions.getValue(spec.repository), spec.revision)
            assertEquals(1, spec.files.count { it.role == Lfm3FileRole.MODEL })
            assertEquals(1, spec.files.count { it.role == Lfm3FileRole.LICENSE })
            assertTrue(spec.model.name.endsWith("-Q4_K_M.gguf"))
            assertFalse(spec.model.name.contains("QAD"))
            assertFalse(spec.model.name.contains("Base", ignoreCase = true))
            assertFalse(spec.model.name.contains("d1", ignoreCase = true))
            if (spec == Lfm3BundleRegistry.PRODUCTION_TEXT) {
                assertEquals(2, spec.files.size)
                assertEquals(setOf(Lfm3Capability.TEXT), spec.capabilities)
            } else {
                assertEquals(3, spec.files.size)
                val projector = spec.files.single { it.role == Lfm3FileRole.PROJECTOR }
                assertTrue(projector.name.startsWith("mmproj-"))
                assertTrue(projector.name.endsWith("-Q8_0.gguf"))
            }
        }
        assertEquals(listOf(1_099_638_382L, 1_302_670_254L, 1_437_498_670L, 1_640_533_422L), all.map { it.totalBytes })
    }

    @Test fun sourcesAreHttpsAndPinnedToExactRepositoryRevisionAndFilename() {
        for (spec in Lfm3BundleRegistry.productionBundles) {
            for (file in spec.files) {
                if (file.packagedAsset != null) {
                    assertTrue(runCatching { spec.artifactUrl(file) }.isFailure)
                    continue
                }
                val uri = URI(spec.artifactUrl(file))
                assertEquals("https", uri.scheme)
                assertEquals("huggingface.co", uri.host)
                assertEquals("/${spec.repository}/resolve/${spec.revision}/${file.name}", uri.path)
                assertNull(uri.rawQuery)
                assertNull(uri.rawUserInfo)
                assertTrue(file.sha256.matches(Regex("[0-9a-f]{64}")))
            }
            assertTrue(runCatching {
                spec.artifactUrl(Lfm3BundleFile("unregistered.gguf", 1, "0".repeat(64), Lfm3FileRole.MODEL))
            }.isFailure)
        }
        assertEquals("3793e1e6e2266919d6e015287221b41100175a98eddaba92e111aed3b05c93c4",
            Lfm3BundleRegistry.PRODUCTION_TEXT.model.sha256)
        assertEquals("56dac2e192ff0d9ab8507f4f1aeb4aed0463449bbbefaac79497f041c95f21eb",
            Lfm3BundleRegistry.VISION.model.sha256)
        assertEquals("9a773289bd321ed879cd3a76545f6aca506e403851a45fb315420aee45625be2",
            Lfm3BundleRegistry.AUDIO.model.sha256)
        assertEquals("9f8d30e9d4fd7a9349d586e077988229b3ca0a0e4ad730897563d1eccc9893e2",
            Lfm3BundleRegistry.OMNI.model.sha256)
    }

    @Test fun customLicenseNoticesAndRevenueReviewRequirementsArePreserved() {
        val common = "4d28ca14dedc0b3d0fcc2b3339f0e79931faa33874f3d24f522183a8fc70068c"
        val vision = "30adf9d6478191fb87f2424f63ba0728598335aaf99cd2848ef17e8e545fe94b"
        for (spec in Lfm3BundleRegistry.productionBundles.filter { it.repository.startsWith("LiquidAI/") }) {
            assertEquals("LFM Open License 1.0", spec.license.name)
            assertEquals("https://www.liquid.ai/lfm-license", spec.license.termsUrl)
            assertEquals(10_000_000L, spec.license.commercialLicenseRevenueThresholdUsd)
            assertTrue(spec.license.includesCommonControlEntities)
            assertTrue(spec.license.distributionReviewRequired)
            val notice = spec.files.single { it.role == Lfm3FileRole.LICENSE }
            assertEquals("LICENSE", notice.name)
            assertEquals(10_574L, notice.bytes)
            assertEquals(if (spec == Lfm3BundleRegistry.VISION) vision else common, notice.sha256)
        }
    }

    @Test fun runtimeTemplateAndUntestedCapabilityStatusDoNotImplyAndroidAcceptance() {
        for (spec in Lfm3BundleRegistry.productionBundles) {
            assertEquals("llama.cpp", spec.runtime.name)
            assertEquals("b11960", spec.runtime.tag)
            assertEquals("8642541b255bfb5dc39cd351a178be09013a55d6", spec.runtime.commit)
            assertTrue(spec.template.source.contains("embedded in the pinned GGUF"))
            assertEquals("common_chat_templates_apply with Jinja", spec.template.processor)
            assertEquals(Lfm3TestedStatus.UNTESTED, spec.testedStatus)
        }
    }

    @Test fun measuredStatusChangesDoNotDuplicateWeightsButIntegrityChangesDo() {
        val text = Lfm3BundleRegistry.PRODUCTION_TEXT
        assertEquals(text.fingerprint, text.copy(testedStatus = Lfm3TestedStatus.ANDROID_TEXT_VERIFIED).fingerprint)
        assertNotEquals(text.fingerprint, text.copy(files = text.files.map {
            if (it.role == Lfm3FileRole.MODEL) it.copy(sha256 = "0".repeat(64)) else it
        }).fingerprint)
        assertNotEquals(text.fingerprint, text.copy(revision = "0".repeat(40)).fingerprint)
        assertNotEquals(text.fingerprint, text.copy(runtime = text.runtime.copy(commit = "0".repeat(40))).fingerprint)
    }

    @Test fun verifiedEmbeddedTemplateEvidenceDoesNotChangeWeightIdentityOrImplyInferenceAcceptance() {
        for (spec in Lfm3BundleRegistry.productionBundles) {
            assertTrue(spec.template.embeddedEquivalenceVerified)
            assertEquals(spec.fingerprint,
                spec.copy(template = spec.template.copy(embeddedEquivalenceVerified = false)).fingerprint)
            assertEquals(Lfm3TestedStatus.UNTESTED, spec.testedStatus)
        }
        assertEquals(12_129L, Lfm3BundleRegistry.VISION.template.referenceBytes)
        assertEquals(9_328L, Lfm3BundleRegistry.AUDIO.template.referenceBytes)
        assertEquals(13_513L, Lfm3BundleRegistry.OMNI.template.referenceBytes)
    }

    @Test fun malformedOrMutableRegistryMetadataCannotBecomeDownloadTargets() {
        val text = Lfm3BundleRegistry.PRODUCTION_TEXT
        for (name in listOf("../model.gguf", "/model.gguf", "model/child.gguf", "model\\child.gguf")) {
            assertTrue(runCatching { text.model.copy(name = name) }.isFailure)
        }
        assertTrue(runCatching { text.copy(revision = "main") }.isFailure)
        assertTrue(runCatching { text.copy(repository = "OtherPublisher/LFM3") }.isFailure)
        assertTrue(runCatching { text.copy(files = listOf(text.model)) }.isFailure)
        assertTrue(runCatching { text.model.copy(bytes = 0) }.isFailure)
        assertTrue(runCatching { text.model.copy(sha256 = "unknown") }.isFailure)
        assertTrue(runCatching { (Lfm3BundleRegistry.productionBundles as MutableList<*>).clear() }.isFailure)
        assertTrue(runCatching { (text.files as MutableList<*>).clear() }.isFailure)
        assertTrue(runCatching { (text.capabilities as MutableSet<*>).clear() }.isFailure)
        assertEquals(5, Lfm3BundleRegistry.productionBundles.size)
        assertEquals(2, text.files.size)
    }
}
