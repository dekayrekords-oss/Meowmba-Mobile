package com.example.meowmba.core.agent

/** File/storage bounds, not a claim about a model's inference memory requirements. */
data class ModelTransferConstraints(
    val expectedBytes: Long? = null,
    val expectedSha256: String? = null,
    val maximumBytes: Long = MAX_MODEL_BYTES,
    val reserveBytes: Long = STORAGE_RESERVE_BYTES,
) {
    init {
        require(maximumBytes in 1..MAX_MODEL_BYTES) { "The model exceeds the 11 GiB file limit." }
        require(expectedBytes == null || expectedBytes in 1..maximumBytes) { "The model size is invalid or exceeds the file limit." }
        require(expectedSha256 == null || expectedSha256.matches(Regex("[a-fA-F0-9]{64}"))) { "The model SHA-256 is invalid." }
        require(reserveBytes >= 0) { "The storage reserve cannot be negative." }
    }

    fun checkCount(bytes: Long, advertisedBytes: Long? = null) {
        check(bytes in 0..maximumBytes && (expectedBytes == null || bytes <= expectedBytes) &&
            (advertisedBytes == null || advertisedBytes <= 0 || bytes <= advertisedBytes)) {
            "The model download exceeds its declared size or the 11 GiB file limit."
        }
    }

    fun checkAdvertised(advertisedBytes: Long?) {
        if (advertisedBytes == null || advertisedBytes <= 0) return
        check(advertisedBytes <= maximumBytes && (expectedBytes == null || advertisedBytes == expectedBytes)) {
            "The model server's file size does not match the expected model."
        }
    }

    fun checkSpace(availableBytes: Long, bytesNeeded: Long = 0) {
        check(availableBytes >= reserveBytes && bytesNeeded <= availableBytes - reserveBytes) {
            "Not enough free storage for the model and 512 MiB storage reserve."
        }
    }

    companion object {
        const val MAX_MODEL_BYTES = 11L * 1_073_741_824L
        const val STORAGE_RESERVE_BYTES = 512L * 1024 * 1024
    }
}
