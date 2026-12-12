package com.example.meowmba

import com.example.meowmba.core.agent.ModelDownloader
import com.example.meowmba.core.download.ModelDownloadRecovery
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.UnknownHostException

@OptIn(ExperimentalCoroutinesApi::class)
class ModelDownloadRecoveryTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `DNS failure cleans the partial file and retry succeeds without a new account`() = runTest {
        val folder = temporary.newFolder()
        var attempts = 0
        val progress = mutableListOf<ModelDownloader.DownloadProgress>()
        val downloader = ModelDownloader(folder, dispatcher = StandardTestDispatcher(testScheduler), engine = { _, file, token, _ ->
            assertNull(token)
            file.writeText("partial")
            if (++attempts == 1) throw UnknownHostException("huggingface.co")
            file.writeText("usable")
        })
        val failure = runCatching { downloader.download("https://huggingface.co/owner/repo/resolve/main/model.task", "model.task", progress::add) }.exceptionOrNull()!!
        assertTrue(ModelDownloadRecovery.failureMessage(failure).contains("DNS"))
        assertFalse(File(folder, "model.task").exists())
        assertFalse(File(folder, "model.task.part").exists())
        assertFalse(progress.any { it.done })
        assertEquals("usable", downloader.download("https://huggingface.co/owner/repo/resolve/main/model.task", "model.task", progress::add).readText())
        assertEquals(2, attempts)
        assertTrue(progress.last().done)
    }

    @Test fun `failed replacement preserves a usable installed model`() = runTest {
        val folder = temporary.newFolder()
        File(folder, "model.task").writeText("existing")
        val downloader = ModelDownloader(folder, dispatcher = StandardTestDispatcher(testScheduler), engine = { _, file, _, _ ->
            file.writeText("incomplete")
            throw IOException("connection lost")
        })
        assertTrue(runCatching { downloader.download("https://example.com/model.task", "model.task") {} }.isFailure)
        assertEquals("existing", File(folder, "model.task").readText())
        assertFalse(File(folder, "model.task.part").exists())
    }

    @Test fun `HTTP unavailable response never installs and a later retry uses the same download path`() = runTest {
        val folder = temporary.newFolder()
        var attempts = 0
        val client = HttpClient(MockEngine {
            if (++attempts == 1) respond("unavailable", HttpStatusCode.ServiceUnavailable)
            else respond("model", HttpStatusCode.OK, headersOf(HttpHeaders.ContentLength, "5"))
        }) { followRedirects = false }
        val downloader = ModelDownloader(folder, dispatcher = StandardTestDispatcher(testScheduler),
            engine = { url, file, token, progress -> ModelDownloader.downloadWithClient(client, url, file, token, progress) })
        try {
            val failure = runCatching { downloader.download("https://example.com/model.task", "model.task") {} }.exceptionOrNull()!!
            assertEquals("HTTP 503", failure.message)
            assertFalse(File(folder, "model.task").exists())
            assertFalse(File(folder, "model.task.part").exists())
            assertEquals("model", downloader.download("https://example.com/model.task", "model.task") {}.readText())
            assertEquals(2, attempts)
        } finally { client.close() }
    }

    @Test fun `cancel while receiving removes partial file and permits retry`() = runTest {
        val folder = temporary.newFolder()
        var attempts = 0
        val downloader = ModelDownloader(folder, dispatcher = StandardTestDispatcher(testScheduler), engine = { _, file, _, _ ->
            file.writeText("partial")
            if (++attempts == 1) awaitCancellation()
            file.writeText("complete")
        })
        val first = async { downloader.download("https://example.com/model.task", "model.task") {} }
        runCurrent()
        assertTrue(File(folder, "model.task.part").exists())
        first.cancelAndJoin()
        assertFalse(File(folder, "model.task.part").exists())
        assertFalse(File(folder, "model.task").exists())
        assertEquals("complete", downloader.download("https://example.com/model.task", "model.task") {}.readText())
    }

    @Test fun `cancellation after last bytes cannot replace an installed model`() = runTest {
        val folder = temporary.newFolder()
        File(folder, "model.task").writeText("existing")
        val downloader = ModelDownloader(folder, dispatcher = StandardTestDispatcher(testScheduler), engine = { _, file, _, _ ->
            file.writeText("cancelled replacement")
            currentCoroutineContext().cancel()
        })
        val attempt = async { downloader.download("https://example.com/model.task", "model.task") {} }
        runCurrent()
        assertTrue(attempt.isCancelled)
        assertEquals("existing", File(folder, "model.task").readText())
        assertFalse(File(folder, "model.task.part").exists())
    }

    @Test fun `only the expected active service keeps a progress row downloading`() {
        assertNull(ModelDownloadRecovery.interrupted("model.task", true, null, "model.task"))
        assertNull(ModelDownloadRecovery.interrupted("model.task", true, "Cancel denied; try again", "model.task"))
        assertEquals("offline", ModelDownloadRecovery.interrupted("model.task", false, "offline", "model.task"))
        assertEquals(ModelDownloadRecovery.INTERRUPTED, ModelDownloadRecovery.interrupted("", false, null, "model.task"))
        assertEquals(ModelDownloadRecovery.INTERRUPTED, ModelDownloadRecovery.interrupted("other.task", true, null, "model.task"))
        assertEquals(ModelDownloadRecovery.INTERRUPTED, ModelDownloadRecovery.interrupted("model.task", false, null, "model.task"))
    }

    @Test fun `wrapped DNS and cancellation failures keep actionable recovery messages`() {
        assertTrue(ModelDownloadRecovery.failureMessage(IOException("wrapped", UnknownHostException())).contains("DNS"))
        assertEquals(ModelDownloadRecovery.CANCELLED, ModelDownloadRecovery.failureMessage(CancellationException("worker cancelled")))
        assertEquals("HTTP 404", ModelDownloadRecovery.failureMessage(IllegalStateException("HTTP 404")))
    }
}
