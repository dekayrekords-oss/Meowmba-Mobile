package com.example.meowmba.core.agent

import java.io.File
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Imports into staging first: a failed picker read must never destroy a working model. */
object LocalModelImport {
    const val MAX_BYTES = ModelTransferConstraints.MAX_MODEL_BYTES

    /** Owns/always closes the picker stream; cancellation is checked each chunk and before promotion. */
    suspend fun copyCancellable(input: InputStream, directory: File, fileName: String, expectedBytes: Long? = null): File =
        input.use { source ->
            // Acquire stream ownership before dispatch: an already-cancelled
            // caller may never enter withContext's body.
            withContext(Dispatchers.IO) {
                val context = currentCoroutineContext()
                copy(source, directory, fileName, expectedBytes, checkCancellation = { context.ensureActive() })
            }
        }

    fun copy(input: InputStream, directory: File, fileName: String, expectedBytes: Long? = null,
        checkCancellation: () -> Unit = {}, availableBytes: () -> Long = { directory.usableSpace }): File {
        require(ModelCatalog.isValidModelFileName(fileName)) { "Choose a .task, .litertlm or .cact model file" }
        require(expectedBytes == null || expectedBytes in 1..MAX_BYTES) { "The model is empty or exceeds the 11 GB import limit" }
        directory.mkdirs()
        val limits = ModelTransferConstraints(expectedBytes = expectedBytes)
        checkCancellation()
        limits.checkSpace(availableBytes(), expectedBytes ?: 0)
        val destination = File(directory, fileName)
        require(!destination.exists()) { "A model named $fileName is already installed. Use that copy, or rename your file before importing." }
        val staging = File.createTempFile("model-import-", ".part", directory)
        try {
            var count = 0L
            staging.outputStream().buffered().use { out ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    checkCancellation()
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    count += read
                    limits.checkCount(count)
                    limits.checkSpace(availableBytes(), read.toLong())
                    out.write(buffer, 0, read)
                }
            }
            check(count > 0 && (expectedBytes == null || expectedBytes == count)) { "The model file was empty or incomplete" }
            checkCancellation()
            // Refuse a same-name file that appeared during the copy.
            return java.nio.file.Files.move(staging.toPath(), destination.toPath()).toFile()
        } finally {
            staging.delete()
        }
    }
}
