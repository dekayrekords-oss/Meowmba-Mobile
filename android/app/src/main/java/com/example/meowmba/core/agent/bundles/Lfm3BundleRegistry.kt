package com.example.meowmba.core.agent.bundles

import com.example.meowmba.BuildConfig
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.Collections

enum class Lfm3FileRole { MODEL, PROJECTOR, LICENSE, NOTICE }

/** Vendor capabilities describe the checkpoint, not a tested Android feature. */
enum class Lfm3Capability { TEXT, VISION_INPUT, AUDIO_INPUT, AUDIO_OUTPUT, VIDEO_INPUT }
enum class Lfm3TestedStatus { UNTESTED, ANDROID_TEXT_VERIFIED }

data class Lfm3BundleFile(val name: String, val bytes: Long, val sha256: String, val role: Lfm3FileRole,
    /** Local notices are verified just like weights; no fictitious publisher URL. */
    val packagedAsset: String? = null,
) {
    init {
        require(name.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,179}"))) { "Invalid bundle filename" }
        require(bytes in 1..11L * 1_073_741_824L) { "Invalid bundle file size" }
        require(sha256.matches(Regex("[0-9a-f]{64}"))) { "Bundle SHA-256 must be pinned" }
        require(packagedAsset == null || ((role == Lfm3FileRole.LICENSE || role == Lfm3FileRole.NOTICE) &&
            packagedAsset.matches(Regex("lfm3/[A-Za-z0-9][A-Za-z0-9_-]{0,79}/[A-Za-z0-9][A-Za-z0-9._-]{0,179}")))) {
            "Only a bounded packaged license/notice may replace a download source"
        }
    }
}

data class Lfm3RuntimeRequirement(
    val name: String = "llama.cpp",
    val tag: String = "b11960",
    val commit: String = "8642541b255bfb5dc39cd351a178be09013a55d6",
) {
    init { require(commit.matches(Regex("[0-9a-f]{40}"))) }
}

data class Lfm3TemplateRequirement(
    val source: String = "tokenizer.chat_template embedded in the pinned GGUF",
    val processor: String = "common_chat_templates_apply with Jinja",
    val referenceRepository: String? = null,
    val referenceRevision: String? = null,
    val referenceFileName: String = "chat_template.jinja",
    val referenceSha256: String? = null,
    val referenceBytes: Long? = null,
    /** Reference equality is evidence to collect, never inferred from the model label. */
    val embeddedEquivalenceVerified: Boolean = false,
) {
    init {
        require(referenceRevision == null || referenceRevision.matches(Regex("[0-9a-f]{40}")))
        require(referenceSha256 == null || referenceSha256.matches(Regex("[0-9a-f]{64}")))
        require(referenceBytes == null || referenceBytes > 0)
    }
}

/** This is a release-review requirement, never a declaration of eligibility. */
data class Lfm3LicenseRequirement(
    val name: String = "LFM Open License 1.0",
    val termsUrl: String = "https://www.liquid.ai/lfm-license",
    val commercialLicenseRevenueThresholdUsd: Long = 10_000_000,
    val includesCommonControlEntities: Boolean = true,
    val distributionReviewRequired: Boolean = true,
)

data class Lfm3BundleSpec(
    val id: String,
    val label: String,
    val repository: String,
    val revision: String,
    val files: List<Lfm3BundleFile>,
    val capabilities: Set<Lfm3Capability>,
    val runtime: Lfm3RuntimeRequirement = Lfm3RuntimeRequirement(),
    val template: Lfm3TemplateRequirement = Lfm3TemplateRequirement(),
    val license: Lfm3LicenseRequirement = Lfm3LicenseRequirement(),
    val testedStatus: Lfm3TestedStatus = Lfm3TestedStatus.UNTESTED,
) {
    init {
        require(id.matches(Regex("[a-z0-9][a-z0-9_-]{0,79}"))) { "Invalid bundle identifier" }
        require(repository.matches(Regex("LiquidAI/[A-Za-z0-9][A-Za-z0-9._-]{0,119}")) ||
            repository == "ggml-org/SmolVLM-256M-Instruct-GGUF" ||
            repository == "Qwen/Qwen2.5-0.5B-Instruct-GGUF") { "Only reviewed publisher repositories are accepted" }
        require(revision.matches(Regex("[0-9a-f]{40}"))) { "An immutable model revision is required" }
        require(files.size in 2..4 && files.map { it.name }.distinct().size == files.size) { "Invalid complete bundle file set" }
        require(files.count { it.role == Lfm3FileRole.MODEL } == 1 && files.count { it.role == Lfm3FileRole.LICENSE } == 1)
        require(files.count { it.role == Lfm3FileRole.PROJECTOR } <= 1)
        require(files.count { it.role == Lfm3FileRole.NOTICE } <= 1)
        require(Lfm3Capability.TEXT in capabilities)
        require(capabilities == setOf(Lfm3Capability.TEXT) || files.any { it.role == Lfm3FileRole.PROJECTOR }) {
            "A modality bundle must include its projector"
        }
    }

    val model: Lfm3BundleFile get() = files.single { it.role == Lfm3FileRole.MODEL }
    val totalBytes: Long get() = files.fold(0L) { count, file -> Math.addExact(count, file.bytes) }

    fun artifactUrl(file: Lfm3BundleFile): String {
        require(file in files) { "File is not part of this pinned bundle" }
        require(file.packagedAsset == null) { "This verified notice is packaged with the app, not downloaded from the model repository" }
        return "https://huggingface.co/$repository/resolve/$revision/${file.name}"
    }

    /** Measured status is deliberately excluded: new evidence must not duplicate weights. */
    val fingerprint: String get() {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeUTF("meowmba-lfm3-bundle-v1")
            out.writeUTF(id); out.writeUTF(repository); out.writeUTF(revision)
            out.writeUTF(runtime.name); out.writeUTF(runtime.tag); out.writeUTF(runtime.commit)
            out.writeUTF(template.source); out.writeUTF(template.processor)
            out.writeUTF(template.referenceRepository.orEmpty()); out.writeUTF(template.referenceRevision.orEmpty())
            out.writeUTF(template.referenceFileName); out.writeUTF(template.referenceSha256.orEmpty())
            out.writeLong(template.referenceBytes ?: 0L)
            out.writeUTF(license.name); out.writeUTF(license.termsUrl)
            out.writeLong(license.commercialLicenseRevenueThresholdUsd)
            out.writeBoolean(license.includesCommonControlEntities)
            out.writeBoolean(license.distributionReviewRequired)
            capabilities.sortedBy { it.name }.forEach { out.writeUTF(it.name) }
            files.sortedBy { it.name }.forEach {
                out.writeUTF(it.name); out.writeLong(it.bytes); out.writeUTF(it.sha256); out.writeUTF(it.role.name)
            }
            // Existing LFM bundle identities stay byte-for-byte stable. The
            // candidate's local notice sources are nevertheless part of its pin.
            if (files.any { it.packagedAsset != null }) {
                out.writeUTF("packaged-notices-v1")
                files.filter { it.packagedAsset != null }.sortedBy { it.name }.forEach {
                    out.writeUTF(it.name); out.writeUTF(checkNotNull(it.packagedAsset))
                }
            }
        }
        return MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()).hexString()
    }

    internal fun frozen(): Lfm3BundleSpec = copy(
        files = Collections.unmodifiableList(ArrayList(files)),
        capabilities = Collections.unmodifiableSet(LinkedHashSet(capabilities)),
    )
}

/** One quantization per official checkpoint. No Base/d1 substitution or remote code. */
object Lfm3BundleRegistry {
    private const val SHARED_LICENSE = "4d28ca14dedc0b3d0fcc2b3339f0e79931faa33874f3d24f522183a8fc70068c"
    private fun file(name: String, bytes: Long, sha: String, role: Lfm3FileRole) = Lfm3BundleFile(name, bytes, sha, role)
    private fun license(sha: String = SHARED_LICENSE) = file("LICENSE", 10_574, sha, Lfm3FileRole.LICENSE)
    private fun template(repository: String, revision: String, sha: String, bytes: Long) =
        Lfm3TemplateRequirement(referenceRepository = repository, referenceRevision = revision,
            referenceSha256 = sha, referenceBytes = bytes)

    val PRODUCTION_TEXT = Lfm3BundleSpec("lfm3-text-1_7b", "LFM3-1.7B", "LiquidAI/LFM3-1.7B-GGUF",
        "4b423c332fd97961416f2e8b69467758fd27370d", listOf(
            file("LFM3-1.7B-Q4_K_M.gguf", 1_099_627_808, "3793e1e6e2266919d6e015287221b41100175a98eddaba92e111aed3b05c93c4", Lfm3FileRole.MODEL),
            license()), setOf(Lfm3Capability.TEXT), template = template("LiquidAI/LFM3-1.7B",
            "ac2586a34f1a1c03329dbdcdefabd8b6478ddaa7", "f45005c50cd2a97329722bf3a2dee9f16c04cdf825a589b280fb7e99e6827818", 12_129)
            .copy(embeddedEquivalenceVerified = true)).frozen()

    /** Nonshipping integrated measurement, not an automatic fallback or a
     * production weight replacement. QAD has distinct trained weights. */
    val QA_COMPACT_TEXT = PRODUCTION_TEXT.copy(
        id = "lfm3-text-1_7b-qad-compact",
        label = "LFM3-1.7B QAD compact (QA memory test)",
        files = listOf(
            file("LFM3-1.7B-QAD-Q4_0.gguf", 1_049_615_680,
                "43a7d09a0e9cba91b63eb7052488b9564569bddfd65754d2e426465e572a7452", Lfm3FileRole.MODEL),
            license(),
            Lfm3BundleFile("NOTICE", 1167, "f6942af6697b7d23cfa44fd3a591363471f505a73261b79df758fa5a798cd3f1",
                Lfm3FileRole.NOTICE, packagedAsset = "lfm3/text/NOTICE")),
    ).frozen()

    val DIRECT_TEXT = PRODUCTION_TEXT.copy(
        id = "lfm3-text-1_7b-direct",
        label = "LFM3-1.7B (thinking off)",
    ).frozen()

    val TEXT = when {
        BuildConfig.QA_QWEN4_LFM3_CHAT -> DIRECT_TEXT
        BuildConfig.QA_COMPACT_LFM_CHAT -> {
            check(BuildConfig.APPLICATION_ID == "com.example.meowmba.test229fix" && BuildConfig.QA_LFM3_CHAT && BuildConfig.LOCAL_LFM_CHAT)
            QA_COMPACT_TEXT
        }
        else -> PRODUCTION_TEXT
    }

    /** Packaged engineering candidate only. It is absent from optional-model
     * suggestions and cannot become a fallback without Android validation. */
    val SMALL_TEXT = Lfm3BundleSpec("qwen2_5-0_5b-text", "Qwen2.5-0.5B Instruct",
        "Qwen/Qwen2.5-0.5B-Instruct-GGUF", "9217f5db79a29953eb74d5343926648285ec7e67", listOf(
            file("qwen2.5-0.5b-instruct-q4_k_m.gguf", 491400032,
                "74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db", Lfm3FileRole.MODEL),
            file("LICENSE", 11343, "832dd9e00a68dd83b3c3fb9f5588dad7dcf337a0db50f7d9483f310cd292e92e", Lfm3FileRole.LICENSE),
            Lfm3BundleFile("NOTICE", 458, "a6fe11b7a7f22ea33ea0bed9abc23ecadd56ec1aec7c79fdbd7f8cbaf4647565", Lfm3FileRole.NOTICE,
                packagedAsset = "lfm3/small-text/NOTICE")), setOf(Lfm3Capability.TEXT),
        template = Lfm3TemplateRequirement(referenceRepository = "Qwen/Qwen2.5-0.5B-Instruct-GGUF",
            referenceRevision = "9217f5db79a29953eb74d5343926648285ec7e67", referenceFileName = "tokenizer.chat_template",
            referenceSha256 = "d5495a1e5db0611132a97e46a65dbb64a642a499421228b9c8b93229097fa9a4",
            referenceBytes = 2509, embeddedEquivalenceVerified = true),
        license = Lfm3LicenseRequirement(name = "Apache License 2.0", termsUrl = "https://www.apache.org/licenses/LICENSE-2.0",
            commercialLicenseRevenueThresholdUsd = 0, includesCommonControlEntities = false, distributionReviewRequired = false)
    ).frozen()

    val VISION = Lfm3BundleSpec("lfm3-vision-2b", "LFM3-VL-2B", "LiquidAI/LFM3-VL-2B-GGUF",
        "017b19da2dcffadb41d67745941f3d785f0d162f", listOf(
            file("LFM3-VL-2B-Q4_K_M.gguf", 1_099_627_808, "56dac2e192ff0d9ab8507f4f1aeb4aed0463449bbbefaac79497f041c95f21eb", Lfm3FileRole.MODEL),
            file("mmproj-LFM3-VL-2B-Q8_0.gguf", 203_031_872, "c5c5b58d544a18da919172d2d0368090ea1a4a351b6feb7f8a326a264a5918ab", Lfm3FileRole.PROJECTOR),
            license("30adf9d6478191fb87f2424f63ba0728598335aaf99cd2848ef17e8e545fe94b")),
        setOf(Lfm3Capability.TEXT, Lfm3Capability.VISION_INPUT, Lfm3Capability.VIDEO_INPUT),
        template = template("LiquidAI/LFM3-VL-2B", "da10385c697f8a02ca97a8593267931f06c9ae5e",
            "f45005c50cd2a97329722bf3a2dee9f16c04cdf825a589b280fb7e99e6827818", 12_129)
            .copy(embeddedEquivalenceVerified = true)).frozen()

    val AUDIO = Lfm3BundleSpec("lfm3-audio-2b", "LFM3-Audio-2B", "LiquidAI/LFM3-Audio-2B-GGUF",
        "642697a5597a675cb819ed236ac415c1e60a4f6f", listOf(
            file("LFM3-Audio-2B-Q4_K_M.gguf", 1_099_626_016, "9a773289bd321ed879cd3a76545f6aca506e403851a45fb315420aee45625be2", Lfm3FileRole.MODEL),
            file("mmproj-LFM3-Audio-2B-Q8_0.gguf", 337_862_080, "26601e904245a85bd8f3cf320a629e897cfc01c1d09369e8b4fd951f13024d3e", Lfm3FileRole.PROJECTOR),
            license()), setOf(Lfm3Capability.TEXT, Lfm3Capability.AUDIO_INPUT, Lfm3Capability.AUDIO_OUTPUT),
        template = template("LiquidAI/LFM3-Audio-2B", "9d49701c372d6011d900f6abb40c6b296fb706dd",
            "8769fc2ac03684665a009b1908fee359e418329019dd83dbc57152167e448099", 9_328)
            .copy(embeddedEquivalenceVerified = true)).frozen()

    val OMNI = Lfm3BundleSpec("lfm3-omni-2b", "LFM3-Omni-2B", "LiquidAI/LFM3-Omni-2B-GGUF",
        "5e850dad8e109c728e99d24660fed65bb3c2c362", listOf(
            file("LFM3-Omni-2B-Q4_K_M.gguf", 1_099_630_080, "9f8d30e9d4fd7a9349d586e077988229b3ca0a0e4ad730897563d1eccc9893e2", Lfm3FileRole.MODEL),
            file("mmproj-LFM3-Omni-2B-Q8_0.gguf", 540_892_768, "720ff4fc09df0e026c4ec641d0c698bf27b5bcd50561944c88eda5e3dffe1839", Lfm3FileRole.PROJECTOR),
            license()), setOf(Lfm3Capability.TEXT, Lfm3Capability.VISION_INPUT, Lfm3Capability.AUDIO_INPUT,
                Lfm3Capability.AUDIO_OUTPUT, Lfm3Capability.VIDEO_INPUT),
        template = template("LiquidAI/LFM3-Omni-2B", "ce2458cbce4ad970f92032ed94e3d18d30b04f9c",
            "ea74cc1d14319ed436dc0f37632893004d436913113e7605267f2b01694d65e4", 13_513)
            .copy(embeddedEquivalenceVerified = true)).frozen()

    /** Official small vision candidate. No Android peak/quality acceptance is
     * implied, and this entry must not be automatically admitted while untested. */
    val SMOL_VISION = Lfm3BundleSpec("smolvlm-256m-vision", "SmolVLM-256M Instruct (experimental)",
        "ggml-org/SmolVLM-256M-Instruct-GGUF", "b9e4379657e1450d04d02eec8e345667265b0a00", listOf(
            file("SmolVLM-256M-Instruct-Q8_0.gguf", 175_054_528,
                "2a31195d3769c0b0fd0a4906201666108834848db768af11de1d2cef7cd35e65", Lfm3FileRole.MODEL),
            file("mmproj-SmolVLM-256M-Instruct-Q8_0.gguf", 103_769_856,
                "7e943f7c53f0382a6fc41b6ee0c2def63ba4fded9ab8ed039cc9e2ab905e0edd", Lfm3FileRole.PROJECTOR),
            Lfm3BundleFile("APACHE_LICENSE.txt", 11_358,
                "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30", Lfm3FileRole.LICENSE,
                "lfm3/smolvlm/APACHE_LICENSE.txt"),
            Lfm3BundleFile("SMOL_NOTICE.txt", 803, "0ab972edea912e05c21bb3dd50c7afd2fe5cb058144ee44bfb99a8c67a83eecc",
                Lfm3FileRole.NOTICE, "lfm3/smolvlm/SMOL_NOTICE.txt")),
        setOf(Lfm3Capability.TEXT, Lfm3Capability.VISION_INPUT),
        template = Lfm3TemplateRequirement(referenceRepository = "HuggingFaceTB/SmolVLM-256M-Instruct",
            referenceRevision = "7e3e67edbbed1bf9888184d9df282b700a323964", referenceFileName = "chat_template.json",
            referenceSha256 = "a68ad1a42681ae44eacd109ff8dd56a840f761c03d72f4ff4c515d092f882168", referenceBytes = 429,
            embeddedEquivalenceVerified = true),
        license = Lfm3LicenseRequirement(name = "Apache License 2.0", termsUrl = "https://www.apache.org/licenses/LICENSE-2.0",
            commercialLicenseRevenueThresholdUsd = 0, includesCommonControlEntities = false, distributionReviewRequired = false),
        testedStatus = Lfm3TestedStatus.UNTESTED).frozen()

    val productionBundles: List<Lfm3BundleSpec> = Collections.unmodifiableList(listOf(PRODUCTION_TEXT, VISION, AUDIO, OMNI, SMOL_VISION))
    val all: List<Lfm3BundleSpec> = if (TEXT.id != PRODUCTION_TEXT.id)
        Collections.unmodifiableList(listOf(TEXT, VISION, AUDIO, OMNI, SMOL_VISION)) else productionBundles
    fun byId(id: String): Lfm3BundleSpec? = when (id) {
        SMALL_TEXT.id -> SMALL_TEXT
        PRODUCTION_TEXT.id -> PRODUCTION_TEXT
        else -> all.firstOrNull { it.id == id }
    }
}

internal fun ByteArray.hexString(): String {
    val alphabet = "0123456789abcdef"
    return buildString(size * 2) { for (byte in this@hexString) {
        val value = byte.toInt() and 255
        append(alphabet[value ushr 4]); append(alphabet[value and 15])
    } }
}
