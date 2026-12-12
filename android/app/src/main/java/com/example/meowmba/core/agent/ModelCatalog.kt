package com.example.meowmba.core.agent

/**
 * Curated on-device model catalog.
 *
 * Every entry was verified against the Hugging Face API (2026-07):
 *  - URLs resolve to real MediaPipe/LiteRT `.task` bundles
 *  - `requiresHfToken = false` entries are truly ungated (Apache 2.0 repos,
 *    plain HTTPS download, no account)
 *  - `requiresHfToken = true` entries are license-gated (Gemma) and need a
 *    free Hugging Face token after accepting the license in a browser
 *
 * Any other model can still be downloaded via a custom URL — the catalog is
 * guidance, not a fence. Pure Kotlin, unit-testable.
 */
data class LocalModelOption(
    val id: String,
    val displayName: String,
    val description: String,
    val approxSize: String,
    val downloadUrl: String,
    /** Destination file name inside the app's private models directory. */
    val fileName: String,
    val minRamGb: Int,
    val requiresHfToken: Boolean,
    val recommended: Boolean = false,
    val runtime: LocalModelRuntime = LocalModelRuntime.LITERT,
    /** Authoritative remote metadata when supplied; approximate display sizes are not integrity pins. */
    val expectedBytes: Long? = null,
    val expectedSha256: String? = null,
)

enum class LocalModelRuntime(val label: String, val canActivate: Boolean) {
    LITERT("LiteRT / MediaPipe", true),
    NEEDLE("Needle native", false),
}

object ModelCatalog {

    private const val HF = "https://huggingface.co"

    val options: List<LocalModelOption> = listOf(
        LocalModelOption(
            id = "needle-3",
            displayName = "Needle 3",
            description = "Cactus Compute's third-generation local tool router. Routes actions; it is not a conversational or vision model.",
            approxSize = "~35.3 MB",
            downloadUrl = "$HF/Cactus-Compute/needle3/resolve/c1fc4d4cb32993156a880ceb8ff171b03b1f166a/needle3.cact",
            fileName = "needle3.cact",
            minRamGb = 1,
            requiresHfToken = false,
            recommended = true,
            runtime = LocalModelRuntime.NEEDLE,
        ),
        LocalModelOption(
            id = "gemma-4-e2b",
            displayName = "Gemma 4 E2B IT",
            description = "Google's mobile-first model. Apache 2.0, no token needed. Best quality for 11 GB devices.",
            approxSize = "~2.59 GB",
            downloadUrl = "$HF/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm",
            fileName = "gemma-4-E2B-it.litertlm",
            minRamGb = 4,
            requiresHfToken = false,
            recommended = false
        ),
        LocalModelOption(
            id = "qwen-0.5b",
            displayName = "Qwen 2.5 0.5B Instruct",
            description = "Tiny. Runs on any phone, instant routing decisions.",
            approxSize = "~0.6 GB",
            downloadUrl = "$HF/litert-community/Qwen2.5-0.5B-Instruct/resolve/main/" +
                "Qwen2.5-0.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
            fileName = "qwen2.5-0.5b-instruct-q8.task",
            minRamGb = 3,
            requiresHfToken = false
        ),
        LocalModelOption(
            id = "qwen-1.5b",
            displayName = "Qwen 2.5 1.5B Instruct",
            description = "Best balance of quality and footprint. No account needed.",
            approxSize = "~1.7 GB",
            downloadUrl = "$HF/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/" +
                "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
            fileName = "qwen2.5-1.5b-instruct-q8.task",
            minRamGb = 4,
            requiresHfToken = false
        ),
        LocalModelOption(
            id = "qwen-1.5b-lc",
            displayName = "Qwen 2.5 1.5B (long context)",
            description = "Same model with a 4096-token window — better for memory recall prompts.",
            approxSize = "~1.8 GB",
            downloadUrl = "$HF/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/" +
                "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.task",
            fileName = "qwen2.5-1.5b-instruct-q8-4096.task",
            minRamGb = 4,
            requiresHfToken = false
        ),
        LocalModelOption(
            id = "gemma-3-1b",
            displayName = "Gemma 3 1B IT",
            description = "Google's smallest full-quality model. Needs a free Hugging Face token.",
            approxSize = "~0.6 GB",
            downloadUrl = "$HF/litert-community/Gemma3-1B-IT/resolve/main/gemma3-1b-it-int4.task",
            fileName = "gemma3-1b-it-int4.task",
            minRamGb = 3,
            requiresHfToken = true
        )
    )

    fun optionForFile(fileName: String): LocalModelOption? =
        options.find { it.fileName == fileName || fileName.matches(Regex(
            Regex.escape(it.fileName.substringBeforeLast('.')) + "--[0-9a-f]{12}\\." +
                Regex.escape(it.fileName.substringAfterLast('.')))) }

    /**
     * Filename safety for custom downloads: simple name only (no paths or
     * traversal), and it must be a MediaPipe-runnable bundle.
     */
    fun isValidModelFileName(name: String): Boolean =
        name.matches(Regex("[a-zA-Z0-9._-]+")) &&
            (name.endsWith(".task") || name.endsWith(".litertlm") || name.endsWith(".cact"))
}

/**
 * Catalog entry for on-device image-generation models
 * (stable-diffusion.cpp, GGUF format).
 *
 * Kept as a parallel type rather than folded into [LocalModelOption]:
 * image checkpoints are GGUF-quantized diffusion models, not MediaPipe/
 * LiteRT LLM bundles, and [ModelCatalog.isValidModelFileName] structurally
 * requires `.task`/`.litertlm` (with a dedicated test asserting `.gguf` is
 * rejected). Reusing that type would mean either weakening LLM filename
 * validation or every LLM call site branching on model kind. The download
 * mechanics themselves (`ModelDownloader.download`) are already generic
 * over url/fileName and need no duplication — only the "what's in the
 * catalog" and "is it installed" surfaces need a parallel entry point, see
 * [ModelDownloader.installedFile].
 */
data class ImageModelOption(
    val id: String,
    val displayName: String,
    val description: String,
    val approxSize: String,
    val downloadUrl: String,
    /** Destination file name inside the app's private models directory. */
    val fileName: String,
    val minRamGb: Int,
    val requiresHfToken: Boolean,
    val recommended: Boolean = false
)

/**
 * Curated on-device image-model catalog.
 *
 * SDXL-Lightning entry verified against Hugging Face (2026-08):
 * `OlegSkutte/SDXL-Lightning-GGUF` hosts a Q8_0 GGUF quantization of
 * ByteDance's SDXL-Lightning (4-step distilled SDXL), matching the
 * `SD_TYPE_Q8_0` weight type hardcoded in the JNI bridge's
 * `nativeCreateContext`. The download URL was confirmed to resolve
 * (HTTP 200, no auth) to a real ~4.1 GB (4,098,988,672 byte) file.
 */
object ImageModelCatalog {

    private const val HF = "https://huggingface.co"

    val options: List<ImageModelOption> = listOf(
        ImageModelOption(
            id = "sdxl-lightning-4step-q8",
            displayName = "SDXL-Lightning (4-step, Q8_0)",
            description = "ByteDance's distilled SDXL for few-step generation, GGUF-quantized " +
                "for stable-diffusion.cpp. Generates 1024px images in ~4 steps.",
            approxSize = "~4.1 GB",
            downloadUrl = "$HF/OlegSkutte/SDXL-Lightning-GGUF/resolve/main/sdxl_lightning_4step.q8_0.gguf",
            fileName = "sdxl_lightning_4step.q8_0.gguf",
            minRamGb = 6,
            requiresHfToken = false,
            recommended = true
        )
    )

    fun optionForFile(fileName: String): ImageModelOption? =
        options.find { it.fileName == fileName }
}
