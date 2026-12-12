package com.example.meowmba

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.meowmba.core.agent.LocalModelImport
import com.example.meowmba.core.agent.LocalModelOption
import com.example.meowmba.core.agent.ModelDownloader
import com.example.meowmba.core.agent.ModelTransferConstraints
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Production file-integrity paths with at most a few KiB of synthetic bytes and
 * IPv4 loopback. Never opens preferences, real model directories, a foreground
 * service or any inference/provider. Existing QaDownloadRecoveryDeviceTest owns
 * the separate production active-network-cancel/retry test; this does not duplicate it.
 */
@RunWith(AndroidJUnit4::class)
class AuditModelIntegrityDeviceTest {
    private lateinit var cacheRoot: File
    private lateinit var folder: File
    private val name = "audit-synthetic.litertlm"
    private val previous = "previous synthetic bytes".toByteArray()
    private val correct = ByteArray(4096) { (it % 239).toByte() }

    @Before fun requireDedicatedQaFixture() {
        cacheRoot = Qa229DeviceGuard.requireTarget().cacheDir.canonicalFile
        val candidate = File(cacheRoot, "qa229-audit-integrity-${UUID.randomUUID()}")
        check(candidate.canonicalFile.parentFile == cacheRoot && candidate.mkdir())
        // Cleanup ownership is acquired only after creating this exact directory.
        folder = candidate
    }

    @After fun removeOnlyThisFixture() {
        if (::folder.isInitialized) {
            Qa229DeviceGuard.requireTarget()
            check(folder.canonicalFile.parentFile == cacheRoot)
            check(folder.name.startsWith("qa229-audit-integrity-"))
            check(folder.deleteRecursively())
        }
    }

    @Test fun verifiedLoopbackMismatchPreservesExistingFileAndRetryCommits() = runBlocking {
        Qa229DeviceGuard.requireTarget()
        val installed = File(folder, name).apply { writeBytes(previous) }
        val downloader = ModelDownloader(folder)
        val limits = ModelTransferConstraints(expectedBytes = correct.size.toLong(), expectedSha256 = sha(correct))

        val wrongHash = ByteArray(correct.size) { 7 }
        val hashFailure = rejectTransfer(downloader, limits, wrongHash)
        assertTrue("Exercise a completed-body SHA failure, not an unrelated network error",
            hashFailure.message.orEmpty().contains("SHA-256"))
        assertPreserved(installed)

        val wrongSize = correct.copyOf(correct.size - 1)
        val sizeFailure = rejectTransfer(downloader, limits, wrongSize, allowEarlyPeerClose = true)
        assertTrue("Exercise expected-size rejection before promotion",
            sizeFailure.message.orEmpty().contains("size", ignoreCase = true))
        assertPreserved(installed)

        val progress = mutableListOf<ModelDownloader.DownloadProgress>()
        LoopbackReply { writeFixed(it, correct) }.use { server ->
            val result = withTimeout(15_000) {
                downloader.download(server.url, name, limits) { progress += it }
            }
            server.awaitSuccess()
            assertEquals(installed.canonicalFile, result.canonicalFile)
        }
        assertArrayEquals(correct, installed.readBytes())
        assertFalse(File(folder, "$name.part").exists())
        assertTrue(progress.lastOrNull()?.done == true)
        downloader.verifyFile(installed, limits)
        report("verified_download_failure_retry", JSONObject()
            .put("hash_mismatch_rejected", true).put("size_mismatch_rejected", true)
            .put("old_file_preserved_until_retry", true).put("retry_verified_bytes", correct.size))
    }

    @Test fun chunkedBoundAndExistingHashChecksRejectInvalidBytes() = runBlocking {
        Qa229DeviceGuard.requireTarget()
        val installed = File(folder, name).apply { writeBytes(previous) }
        val downloader = ModelDownloader(folder)
        val bound = ModelTransferConstraints(maximumBytes = 8)
        val progress = mutableListOf<ModelDownloader.DownloadProgress>()
        LoopbackReply { socket ->
            val body = "20\r\n".toByteArray(Charsets.US_ASCII) + ByteArray(32) { 1 } +
                "\r\n0\r\n\r\n".toByteArray(Charsets.US_ASCII)
            writeResponse(socket, "Transfer-Encoding: chunked\r\n", body)
        }.use { server ->
            val failure = expectFailure {
                withTimeout(15_000) { downloader.download(server.url, name, bound) { progress += it } }
            }
            assertTrue("Exercise decoded-byte bounds with no Content-Length",
                failure.message.orEmpty().contains("exceeds", ignoreCase = true))
            server.awaitSuccess(allowEarlyPeerClose = true)
        }
        assertFalse(progress.any { it.done })
        assertPreserved(installed)

        val option = LocalModelOption("audit-synthetic", "Synthetic", "Test bytes only", "24 bytes",
            "https://example.invalid/never-requested.litertlm", name, 1, false,
            expectedBytes = previous.size.toLong(), expectedSha256 = sha(previous))
        assertEquals(installed.canonicalFile, downloader.verifyInstalled(option)?.canonicalFile)
        installed.writeBytes(ByteArray(previous.size) { 5 })
        val existingFailure = expectFailure { downloader.verifyInstalled(option) }
        assertTrue(existingFailure.message.orEmpty().contains("SHA-256"))
        assertArrayEquals(ByteArray(previous.size) { 5 }, installed.readBytes())
        report("decoded_bounds_existing_integrity", JSONObject()
            .put("chunked_actual_bytes_rejected", 32).put("maximum_bytes", 8)
            .put("same_size_existing_hash_mismatch_rejected", true)
            .put("existing_file_not_deleted_by_verification", true))
    }

    @Test fun cancellableImportAndRepeatedAttemptsPreserveScopedFiles() = runBlocking {
        Qa229DeviceGuard.requireTarget()
        val keep = File(folder, "keep.litertlm").apply { writeBytes(previous) }
        val importedName = "imported.litertlm"
        val imported = LocalModelImport.copyCancellable(ByteArrayInputStream(correct), folder, importedName,
            expectedBytes = correct.size.toLong())
        ModelDownloader(folder).verifyFile(imported,
            ModelTransferConstraints(correct.size.toLong(), sha(correct)))

        assertTrue(runCatching { ModelTransferConstraints(expectedBytes = 0) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { ModelTransferConstraints(expectedSha256 = "not-a-sha256") }.exceptionOrNull() is IllegalArgumentException)
        val truncated = expectFailure {
            LocalModelImport.copyCancellable(ByteArrayInputStream(correct), folder, "truncated.litertlm",
                expectedBytes = correct.size + 1L)
        }
        assertTrue(truncated.message.orEmpty().contains("incomplete"))
        assertFalse(File(folder, "truncated.litertlm").exists())
        assertNoPartialFiles()

        val firstRead = CompletableDeferred<Unit>()
        val releaseRead = CountDownLatch(1)
        val closed = AtomicBoolean(false)
        val blocked = object : ByteArrayInputStream(ByteArray(128 * 1024) { 3 }) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val count = super.read(buffer, offset, length)
                if (firstRead.complete(Unit)) {
                    check(releaseRead.await(15, TimeUnit.SECONDS)) { "Synthetic import read was not released" }
                }
                return count
            }
            override fun close() { closed.set(true); super.close() }
        }
        supervisorScope {
            val request = async {
                LocalModelImport.copyCancellable(blocked, folder, "cancelled.litertlm", 128L * 1024)
            }
            try {
                withTimeout(10_000) {
                    select<Unit> {
                        firstRead.onAwait {}
                        request.onAwait { error("Import ended before the cancellation handoff") }
                    }
                }
                assertTrue(request.isActive)
                request.cancel(CancellationException("Synthetic scoped import cancellation"))
                releaseRead.countDown()
                withTimeout(10_000) { request.join() }
                assertTrue(request.isCancelled)
                assertTrue("Cancelled import must close its owned picker stream", closed.get())
                assertFalse(File(folder, "cancelled.litertlm").exists())
                assertNoPartialFiles()
            } finally {
                releaseRead.countDown()
                request.cancel()
                withTimeout(10_000) { request.join() }
            }
        }
        val retried = LocalModelImport.copyCancellable(ByteArrayInputStream(correct), folder,
            "cancelled.litertlm", correct.size.toLong())
        repeat(2) {
            val failure = expectFailure {
                LocalModelImport.copyCancellable(ByteArrayInputStream(byteArrayOf(9)), folder, retried.name, 1)
            }
            assertTrue(failure.message.orEmpty().contains("already installed"))
            assertArrayEquals(correct, retried.readBytes())
        }
        assertArrayEquals(correct, imported.readBytes())
        assertArrayEquals(previous, keep.readBytes())
        assertNoPartialFiles()
        report("scoped_import_cancel_retry", JSONObject()
            .put("strict_metadata_rejected", true).put("truncated_import_rejected", true)
            .put("cancel_acknowledged_and_stream_closed", true).put("retry_committed_bytes", correct.size)
            .put("repeated_existing_target_refusals", 2).put("other_fixture_files_preserved", true))
    }

    private suspend fun rejectTransfer(downloader: ModelDownloader, constraints: ModelTransferConstraints,
        bytes: ByteArray, allowEarlyPeerClose: Boolean = false): Exception {
        val progress = mutableListOf<ModelDownloader.DownloadProgress>()
        val failure = LoopbackReply { writeFixed(it, bytes) }.use { server ->
            expectFailure {
                withTimeout(15_000) { downloader.download(server.url, name, constraints) { progress += it } }
            }.also { server.awaitSuccess(allowEarlyPeerClose) }
        }
        assertFalse("Rejected download cannot publish done", progress.any { it.done })
        return failure
    }

    private suspend fun expectFailure(action: suspend () -> Any?): Exception {
        try { action() }
        catch (error: Exception) {
            if (error is CancellationException) throw error
            return error
        }
        throw AssertionError("Synthetic invalid operation unexpectedly succeeded")
    }

    private fun assertPreserved(installed: File) {
        assertArrayEquals(previous, installed.readBytes())
        assertFalse(File(folder, "$name.part").exists())
    }

    private fun assertNoPartialFiles() = assertTrue(folder.listFiles().orEmpty().none { it.name.endsWith(".part") })
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun report(case: String, details: JSONObject) {
        println("AUDIT_MODEL_INTEGRITY=" + details.put("case", case).put("scope", "synthetic cache/loopback only"))
    }

    private fun writeFixed(socket: Socket, bytes: ByteArray) =
        writeResponse(socket, "Content-Length: ${bytes.size}\r\n", bytes)

    private fun writeResponse(socket: Socket, framing: String, bytes: ByteArray) {
        val head = ("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n" + framing +
            "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII)
        socket.getOutputStream().apply { write(head + bytes); flush() }
    }

    private class LoopbackReply(reply: (Socket) -> Unit) : AutoCloseable {
        private val listener = ServerSocket(0, 1, LOOPBACK).apply { soTimeout = 15_000 }
        private val accepted = AtomicReference<Socket?>()
        private val closed = AtomicBoolean(false)
        private val failure = AtomicReference<Throwable?>()
        private val finished = CountDownLatch(1)
        val url = "http://127.0.0.1:${listener.localPort}/audit-synthetic"
        private val worker = thread(name = "qa229-audit-integrity-loopback", isDaemon = true) {
            try {
                listener.accept().use { socket ->
                    accepted.set(socket)
                    socket.soTimeout = 10_000
                    var tail = 0
                    var count = 0
                    val input = socket.getInputStream()
                    while (tail != 0x0d0a0d0a) {
                        val next = input.read()
                        check(next >= 0 && ++count <= 16_384) { "Invalid bounded synthetic HTTP request" }
                        tail = (tail shl 8) or next
                    }
                    reply(socket)
                }
            } catch (error: Throwable) {
                if (!closed.get()) failure.set(error)
            } finally { finished.countDown() }
        }

        fun awaitSuccess(allowEarlyPeerClose: Boolean = false) {
            check(finished.await(5, TimeUnit.SECONDS)) { "Synthetic loopback responder did not finish" }
            failure.get()?.let {
                // Header/bounds rejection may close a tiny response before its
                // writer finishes; the caller also checks the exact policy error.
                if (!(allowEarlyPeerClose && it is IOException)) throw AssertionError("Synthetic loopback responder failed", it)
            }
        }

        override fun close() {
            closed.set(true)
            listener.close()
            accepted.get()?.close()
            worker.interrupt()
            worker.join(2000)
            check(!worker.isAlive) { "Synthetic loopback thread did not stop" }
        }
    }

    companion object {
        private val LOOPBACK = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    }
}
