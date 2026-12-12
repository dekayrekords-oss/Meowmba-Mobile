package com.example.meowmba.core.agent

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/** Pinned publisher provenance supplied only after model/runtime/license selection. */
data class BundledChatSpec(
    val id: String,
    val assetPath: String,
    val byteCount: Long,
    val sha256: String,
    val licenseAssetPath: String,
    val noticeAssetPath: String,
    val publisherRevision: String,
    val minimumRuntimeVersion: String,
) {
    init {
        require(id.matches(Regex("[a-z0-9-]+")))
        require(assetPath.matches(Regex("basic_chat/[a-zA-Z0-9._-]+\\.(task|litertlm)")))
        require(byteCount > 0 && sha256.matches(Regex("[a-f0-9]{64}")))
        require(publisherRevision.isNotBlank() && minimumRuntimeVersion.isNotBlank())
        require(licenseAssetPath.startsWith("basic_chat/") && !licenseAssetPath.contains(".."))
        require(noticeAssetPath.startsWith("basic_chat/") && !noticeAssetPath.contains(".."))
    }
}

/** Offline-only extraction. Does not download, select a provider or load native inference. */
object BundledChatAssets {
    private val extraction = Mutex()
    /** Display/discovery path only. Existence is not proof of verified contents. */
    fun modelFile(context: Context, spec: BundledChatSpec): File {
        val suffix = spec.assetPath.substringAfterLast('.')
        return File(File(context.noBackupFilesDir, "bundled-basic-chat"), "${spec.id}-${spec.sha256.take(16)}.$suffix")
    }
    suspend fun prepare(context: Context, spec: BundledChatSpec): File = extraction.withLock { prepareLocked(context, spec) }

    private suspend fun prepareLocked(context: Context, spec: BundledChatSpec): File = withContext(Dispatchers.IO) {
        // Missing legal files are a packaging error, not a reason to continue silently.
        for (path in listOf(spec.licenseAssetPath, spec.noticeAssetPath)) {
            context.assets.open(path).use { require(it.read() >= 0) { "Bundled chat license/notice missing" } }
        }
        val directory = File(context.noBackupFilesDir, "bundled-basic-chat").apply { mkdirs() }
        require(directory.isDirectory && !java.nio.file.Files.isSymbolicLink(directory.toPath()))
        val target = modelFile(context, spec)
        require(!java.nio.file.Files.isSymbolicLink(target.toPath()))
        // Never consider nonempty alone sufficient: verify pinned bytes before first inference.
        if (target.isFile && target.length() == spec.byteCount && digest(target) == spec.sha256) return@withContext target
        require(directory.usableSpace >= spec.byteCount + 32L * 1024 * 1024) {
            "Basic offline chat needs more storage. Free space, then retry."
        }
        val temporary = File.createTempFile("basic-chat-", ".part", directory)
        try {
            val hash = MessageDigest.getInstance("SHA-256")
            var count = 0L
            context.assets.open(spec.assetPath).use { input ->
                temporary.outputStream().use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        count += n
                        require(count <= spec.byteCount) { "Bundled model exceeds pinned size" }
                        hash.update(buffer, 0, n)
                        output.write(buffer, 0, n)
                    }
                }
            }
            require(count == spec.byteCount && hex(hash.digest()) == spec.sha256) { "Bundled model verification failed" }
            // Same-filesystem replacement; an interrupted copy is never a usable model.
            java.nio.file.Files.move(temporary.toPath(), target.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            target
        } finally {
            temporary.delete()
        }
    }

    private suspend fun digest(file: File): String {
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                coroutineContext.ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                hash.update(buffer, 0, n)
            }
        }
        return hex(hash.digest())
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
}
