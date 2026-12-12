package com.example.meowmba

import com.example.meowmba.core.agent.Lfm3MediaInputs
import com.example.meowmba.core.agent.Lfm3MediaMemoryPolicy
import com.example.meowmba.core.agent.Lfm3MediaProfiles
import com.example.meowmba.core.agent.Lfm3MediaRuntimePolicy
import com.example.meowmba.core.agent.bundles.Lfm3BundleRegistry
import com.example.meowmba.core.agent.bundles.Lfm3BundleSources
import com.example.meowmba.core.agent.bundles.Lfm3Capability
import com.example.meowmba.core.agent.bundles.Lfm3FileRole
import com.example.meowmba.core.agent.bundles.Lfm3TestedStatus
import java.io.ByteArrayInputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Registry, source, profile and admission boundaries; not inference/peak proof. */
class SmolVlmCandidatePolicyTest {
    private val small = Lfm3BundleRegistry.SMOL_VISION
    private val mib = 1024L * 1024

    @Test fun officialCompleteBundleIsPinnedAndDoesNotImplyAndroidAcceptance() {
        assertEquals("ggml-org/SmolVLM-256M-Instruct-GGUF", small.repository)
        assertEquals("b9e4379657e1450d04d02eec8e345667265b0a00", small.revision)
        assertEquals(4, small.files.size)
        assertEquals(278_836_545L, small.totalBytes)
        assertEquals("2a31195d3769c0b0fd0a4906201666108834848db768af11de1d2cef7cd35e65", small.model.sha256)
        assertEquals("7e943f7c53f0382a6fc41b6ee0c2def63ba4fded9ab8ed039cc9e2ab905e0edd",
            small.files.single { it.role == Lfm3FileRole.PROJECTOR }.sha256)
        assertEquals(setOf(Lfm3Capability.TEXT, Lfm3Capability.VISION_INPUT), small.capabilities)
        assertEquals(Lfm3TestedStatus.UNTESTED, small.testedStatus)
        assertFalse(Lfm3MediaProfiles.automaticallyValidated(small))
        assertEquals("Apache License 2.0", small.license.name)
        assertEquals(0L, small.license.commercialLicenseRevenueThresholdUsd)
        assertFalse(small.license.includesCommonControlEntities)
        assertEquals("chat_template.json", small.template.referenceFileName)
        assertEquals("a68ad1a42681ae44eacd109ff8dd56a840f761c03d72f4ff4c515d092f882168", small.template.referenceSha256)
        for (file in small.files.filter { it.packagedAsset == null }) {
            assertEquals("https://huggingface.co/${small.repository}/resolve/${small.revision}/${file.name}", small.artifactUrl(file))
        }
    }

    @Test fun licenseAndNoticeAreLocalSourcesNeverInventedRepositoryUrls() = runBlocking<Unit> {
        val opened = mutableListOf<String>()
        val source = Lfm3BundleSources.pinnedHttp(small, openPackagedNotice = { path ->
            opened += path
            ByteArrayInputStream(path.toByteArray())
        })
        val notices = small.files.filter { it.packagedAsset != null }
        assertEquals(2, notices.size)
        for (file in notices) {
            assertThrows(IllegalArgumentException::class.java) { small.artifactUrl(file) }
            assertEquals(file.packagedAsset, source(file).bufferedReader().use { it.readText() })
        }
        assertEquals(notices.map { it.packagedAsset }, opened)
        assertThrows(IllegalArgumentException::class.java) {
            small.model.copy(packagedAsset = "lfm3/smolvlm/APACHE_LICENSE.txt")
        }
        assertThrows(IllegalArgumentException::class.java) {
            notices.first().copy(packagedAsset = "../../private")
        }
    }

    @Test fun profileIsSeparateBoundedAndDoesNotChangeLfmVision() {
        assertEquals(1024, Lfm3MediaProfiles.contextTokens(small))
        assertEquals(2, Lfm3MediaProfiles.threads(small))
        assertEquals(256, Lfm3MediaProfiles.imageSide(small))
        assertEquals(128, Lfm3MediaProfiles.textOutputTokens(small))
        val lfm = Lfm3BundleRegistry.VISION
        assertEquals(2048, Lfm3MediaProfiles.contextTokens(lfm))
        assertEquals(4, Lfm3MediaProfiles.threads(lfm))
        assertEquals(384, Lfm3MediaProfiles.imageSide(lfm))
        assertEquals(192, Lfm3MediaProfiles.textOutputTokens(lfm))
        assertNotEquals(Lfm3MediaProfiles.cacheKey(small), Lfm3MediaProfiles.cacheKey(lfm))
        assertEquals("llama:${lfm.fingerprint}:media-v1:ctx2048:cpu4", Lfm3MediaProfiles.cacheKey(lfm))
    }

    @Test fun smallProfileStillRefusesPressureAndNeverAutomaticallyBecomesValidated() {
        assertEquals(2560 * mib, Lfm3MediaMemoryPolicy.coldFreeBytes(small))
        assertEquals(3 * 1024 * mib, Lfm3MediaMemoryPolicy.minimumTotalBytes(small))
        assertFalse(Lfm3MediaMemoryPolicy.allows(small, 4 * 1024 * mib, 2559 * mib, false, false))
        assertFalse(Lfm3MediaMemoryPolicy.allows(small, 2 * 1024 * mib, 2 * 1024 * mib, false, false))
        assertFalse(Lfm3MediaMemoryPolicy.allows(small, 12 * 1024 * mib, 3 * 1024 * mib, true, false))
        assertTrue(Lfm3MediaMemoryPolicy.allows(small, 4 * 1024 * mib, 2560 * mib, false, false))
        assertFalse(Lfm3MediaMemoryPolicy.allows(small, 4 * 1024 * mib, 899 * mib, false, true))
        assertFalse(Lfm3MediaProfiles.automaticallyValidated(small))
        assertEquals(4096 * mib, Lfm3MediaMemoryPolicy.coldFreeBytes(Lfm3BundleRegistry.VISION))
    }

    @Test fun candidateCannotInheritLfmPrivateReasoningOrOversizeInput() {
        Lfm3MediaProfiles.requireImageShape(small, 256, 256)
        for ((width, height) in listOf(256 to 1, 1 to 256, 255 to 256, 256 to 255, 0 to 0, 257 to 256, Int.MAX_VALUE to 1)) {
            assertThrows(IllegalArgumentException::class.java) { Lfm3MediaProfiles.requireImageShape(small, width, height) }
        }
        Lfm3MediaProfiles.requireImageShape(Lfm3BundleRegistry.VISION, 384, 1)
        assertFalse(Lfm3MediaRuntimePolicy.requirePrefix(small, "disabled", false))
        assertThrows(IllegalStateException::class.java) { Lfm3MediaRuntimePolicy.requirePrefix(small, "private_bounded", true) }
        assertThrows(IllegalStateException::class.java) { Lfm3MediaRuntimePolicy.requirePrefix(small, "disabled", true) }
        val rgb = ByteArray(256 * 256 * 3)
        val copy = Lfm3MediaInputs.rgbCopy(rgb, 256, 256, Lfm3MediaProfiles.imageSide(small))
        rgb[0] = 1
        assertEquals(0.toByte(), copy[0])
        assertThrows(IllegalArgumentException::class.java) {
            Lfm3MediaInputs.rgbCopy(ByteArray(257 * 256 * 3), 257, 256, Lfm3MediaProfiles.imageSide(small))
        }
    }
}
