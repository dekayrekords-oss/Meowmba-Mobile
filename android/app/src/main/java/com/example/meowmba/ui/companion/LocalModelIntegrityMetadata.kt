package com.example.meowmba.ui.companion

import com.example.meowmba.core.agent.ModelTransferConstraints
import com.example.meowmba.core.agent.LocalModelOption

/** Only expected publisher metadata, never file size/mtime as a digest cache or a URL containing credentials. */
internal object LocalModelIntegrityMetadata {
    private val receipt = Regex("""v1\|([0-9]*)\|([a-fA-F0-9]*)""")
    fun encode(value: ModelTransferConstraints): String =
        "v1|${value.expectedBytes ?: ""}|${value.expectedSha256?.lowercase() ?: ""}"
    fun decode(value: String?): ModelTransferConstraints {
        if (value.isNullOrBlank()) return ModelTransferConstraints()
        require(value.length <= 128) { "Saved model integrity data is invalid; download the model again." }
        val fields = requireNotNull(receipt.matchEntire(value)) { "Saved model integrity data is invalid; download the model again." }.groupValues
        val bytes = fields[1].takeIf(String::isNotEmpty)?.let {
            requireNotNull(it.toLongOrNull()) { "Saved model size is invalid." }
        }
        return ModelTransferConstraints(bytes, fields[2].takeIf(String::isNotEmpty)?.lowercase())
    }
    fun forModel(option: LocalModelOption?, saved: String?): ModelTransferConstraints {
        // A new publisher hash supersedes old receipts; size-only metadata must
        // not silently discard an existing expected digest for unchanged bytes.
        if (option?.expectedSha256 != null) return ModelTransferConstraints(option.expectedBytes, option.expectedSha256)
        val previous = decode(saved)
        return ModelTransferConstraints(option?.expectedBytes ?: previous.expectedBytes, previous.expectedSha256)
    }
    fun description(value: ModelTransferConstraints): String = if (value.expectedSha256 != null)
        "Publisher SHA-256 checked. Runtime and memory compatibility still need testing."
    else "No publisher SHA-256 is available; this file remains unverified. Runtime and memory requirements still apply."
}
