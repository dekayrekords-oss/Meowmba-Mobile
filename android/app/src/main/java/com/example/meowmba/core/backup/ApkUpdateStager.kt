package com.example.meowmba.core.backup

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream

/**
 * Bounded staging for the app's full-model APKs (the verified QA APK is about
 * 938 MB). This is our manual-picker policy, not an Android or Play size limit.
 * A sibling temporary file keeps an existing selected update intact until the
 * caller validates package/signature/version and publishes the new candidate.
 */
internal class ApkUpdateStager(
    private val maxBytes: Long = MAX_APK_BYTES,
    private val reserveBytes: Long = STORAGE_RESERVE_BYTES,
) {
    init { require(maxBytes > 0 && reserveBytes >= 0 && maxBytes <= Long.MAX_VALUE - reserveBytes) }

    fun copy(
        input: InputStream,
        directory: File,
        expectedBytes: Long?,
        usableBytes: () -> Long = { directory.usableSpace },
        checkActive: () -> Unit = {},
    ): File {
        checkActive()
        require(expectedBytes == null || expectedBytes in 1..maxBytes) { "APK is empty or exceeds the 2 GiB update limit" }
        require(directory.isDirectory || directory.mkdirs()) { "Update staging folder is unavailable" }
        requireSpace(usableBytes(), expectedBytes ?: 1L)
        // Keep an APK suffix for PackageManager's archive parser, but never use
        // the published candidate.apk name before validation.
        val pending = File.createTempFile("candidate-", ".pending.apk", directory)
        try {
            var bytes = 0L
            FileOutputStream(pending).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    checkActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    require(count > 0) { "APK source stopped providing bytes" }
                    require(bytes <= maxBytes - count) { "APK exceeds the 2 GiB update limit" }
                    bytes += count
                    require(expectedBytes == null || bytes <= expectedBytes) { "APK exceeds the document's declared size" }
                    requireSpace(usableBytes(), count.toLong())
                    output.write(buffer, 0, count)
                }
                checkActive()
                require(bytes > 0) { "APK is empty" }
                require(expectedBytes == null || bytes == expectedBytes) { "APK is shorter than the document's declared size" }
                output.fd.sync()
            }
            checkActive()
            return pending
        } catch (error: Throwable) {
            pending.delete()
            throw error
        }
    }

    fun requireInstallSpace(usableBytes: Long, stagedBytes: Long) {
        require(stagedBytes in 1..maxBytes) { "Choose a supported APK again" }
        requireSpace(usableBytes, stagedBytes)
    }

    private fun requireSpace(usableBytes: Long, incomingBytes: Long) {
        require(usableBytes >= reserveBytes && incomingBytes <= usableBytes - reserveBytes) {
            "Not enough free storage for this APK and the 256 MiB safety reserve"
        }
    }

    companion object {
        const val MAX_APK_BYTES = 2L * 1024 * 1024 * 1024
        const val STORAGE_RESERVE_BYTES = 256L * 1024 * 1024
    }
}
