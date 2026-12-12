package com.example.meowmba

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.meowmba.core.agent.ModelDownloader
import com.example.meowmba.core.download.DownloadService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Tiny synthetic byte transfers through the production Ktor downloader. These
 * exercise no Hub/DNS/cloud host, model loading, foreground service or grants.
 * Failure means a closed loopback port; it does not establish external DNS or
 * airplane-mode behavior. The existing release cleartext policy permits only
 * this loopback fixture; the test never changes that policy.
 */
@RunWith(AndroidJUnit4::class)
class QaDownloadRecoveryDeviceTest {
    private lateinit var folder: File
    private val name = "qa-download-fixture.litertlm"
    private val previous = "previous synthetic installed bytes".toByteArray()
    private val replacement = ByteArray(4096) { (it % 251).toByte() }

    @Before fun requireDedicatedQaTarget() {
        val context = Qa229DeviceGuard.requireTarget()
        val candidate = File(context.cacheDir, "qa229-download-${UUID.randomUUID()}")
        check(candidate.canonicalFile.parentFile == context.cacheDir.canonicalFile)
        check(candidate.mkdir())
        folder = candidate
    }

    @After fun removeOnlyThisQaFixture() {
        if (::folder.isInitialized) check(folder.deleteRecursively())
    }

    @Test fun unavailableLoopbackPreservesExistingFileAndRetryReplacesIt() = runBlocking {
        Qa229DeviceGuard.requireTarget()
        val installed = File(folder, name).apply { writeBytes(previous) }
        val downloader = ModelDownloader(folder)
        // No listener remains on this freshly allocated loopback port. An
        // unexpected successful connection fails the test rather than passing.
        val closedPort = ServerSocket(0, 1, LOOPBACK).use { it.localPort }
        var failure: Exception? = null
        try {
            withTimeout(20_000) {
                downloader.download("http://127.0.0.1:$closedPort/unavailable", name) {}
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            failure = error
        }
        assertTrue("The closed loopback port unexpectedly downloaded bytes", failure != null)
        assertArrayEquals(previous, installed.readBytes())
        assertFalse("Failure retained a partial model", File(folder, "$name.part").exists())
        println("QA_DOWNLOAD_UNAVAILABLE_ERROR=${failure?.javaClass?.name}: ${failure?.message}")
        assertRetryCommits(downloader, installed)
    }

    @Test fun activeTransferCancellationPreservesExistingFileAndRetryReplacesIt() = runBlocking {
        Qa229DeviceGuard.requireTarget()
        val installed = File(folder, name).apply { writeBytes(previous) }
        val downloader = ModelDownloader(folder)
        val firstBytes = CompletableDeferred<Unit>()
        val progress = Collections.synchronizedList(mutableListOf<ModelDownloader.DownloadProgress>())
        val releaseSlowBody = CountDownLatch(1)
        LoopbackReply { socket ->
            val output = socket.getOutputStream()
            output.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n" +
                "Content-Length: 1048576\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
            output.write(ByteArray(8192) { 7 })
            output.flush()
            check(releaseSlowBody.await(25, TimeUnit.SECONDS)) { "QA slow-body fixture timed out" }
        }.use { server ->
            supervisorScope {
                val request = async {
                    downloader.download(server.url, name) {
                        progress.add(it)
                        if (it.received > 0 && !it.done) firstBytes.complete(Unit)
                    }
                }
                try {
                    withTimeout(15_000) {
                        select<Unit> {
                            firstBytes.onAwait {}
                            request.onAwait { error("Transfer ended before the active-cancel probe") }
                        }
                    }
                    assertTrue("Transfer was no longer active at Stop", request.isActive)
                    assertArrayEquals(previous, installed.readBytes())
                    assertTrue("No partial writer was observed", File(folder, "$name.part").isFile)
                    val started = android.os.SystemClock.elapsedRealtime()
                    // Use the same narrow Samsung/HttpURLConnection cleanup
                    // workaround as production; do not mask other exceptions.
                    DownloadService.cancelSafely { request.cancel(CancellationException("QA active-transfer cancellation")) }
                    withTimeout(10_000) { request.join() }
                    println("QA_DOWNLOAD_ACTIVE_CANCEL_MS=${android.os.SystemClock.elapsedRealtime() - started}")
                    assertTrue("The writer did not acknowledge cancellation", request.isCancelled)
                    assertFalse("Cancelled transfer published success", progress.any { it.done })
                    assertFalse("Cancelled transfer retained .part", File(folder, "$name.part").exists())
                    assertArrayEquals(previous, installed.readBytes())
                } finally {
                    releaseSlowBody.countDown()
                    DownloadService.cancelSafely { request.cancel() }
                    withTimeout(10_000) { request.join() }
                }
            }
            server.awaitSuccess()
        }
        assertRetryCommits(downloader, installed)
    }

    private suspend fun assertRetryCommits(downloader: ModelDownloader, installed: File) {
        val progress = mutableListOf<ModelDownloader.DownloadProgress>()
        LoopbackReply { socket ->
            socket.getOutputStream().use { output ->
                output.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n" +
                    "Content-Length: ${replacement.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                output.write(replacement)
                output.flush()
            }
        }.use { server ->
            val result = withTimeout(15_000) {
                downloader.download(server.url, name) { progress.add(it) }
            }
            server.awaitSuccess()
            assertTrue(result.canonicalFile == installed.canonicalFile)
        }
        assertArrayEquals(replacement, installed.readBytes())
        assertFalse("Successful retry retained .part", File(folder, "$name.part").exists())
        assertTrue("Successful retry did not publish done", progress.lastOrNull()?.done == true)
        println("QA_DOWNLOAD_RETRY_COMMITTED_BYTES=${installed.length()}")
    }

    private class LoopbackReply(reply: (Socket) -> Unit) : AutoCloseable {
        private val server = ServerSocket(0, 1, LOOPBACK).apply { soTimeout = 15_000 }
        private val accepted = AtomicReference<Socket?>()
        private val closed = AtomicBoolean(false)
        private val failure = AtomicReference<Throwable?>()
        private val finished = CountDownLatch(1)
        val url = "http://127.0.0.1:${server.localPort}/qa-fixture"
        private val worker = thread(name = "qa229-loopback-download", isDaemon = true) {
            try {
                server.accept().use { socket ->
                    accepted.set(socket)
                    socket.soTimeout = 10_000
                    val input = socket.getInputStream()
                    var tail = 0
                    var bytes = 0
                    while (tail != 0x0d0a0d0a) {
                        val next = input.read()
                        check(next >= 0 && ++bytes <= 16_384) { "Invalid/bounded QA HTTP request" }
                        tail = (tail shl 8) or next
                    }
                    reply(socket)
                }
            } catch (error: Throwable) {
                if (!closed.get()) failure.set(error)
            } finally { finished.countDown() }
        }

        fun awaitSuccess() {
            check(finished.await(5, TimeUnit.SECONDS)) { "QA loopback writer did not finish" }
            failure.get()?.let { throw AssertionError("QA loopback writer failed", it) }
        }

        override fun close() {
            closed.set(true)
            server.close()
            accepted.get()?.close()
            worker.interrupt()
            worker.join(2000)
            check(!worker.isAlive) { "QA loopback thread did not stop" }
        }
    }

    companion object {
        private val LOOPBACK = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    }
}
