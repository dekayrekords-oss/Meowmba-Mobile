package com.example.meowmba

import com.example.meowmba.core.agent.ModelDownloader
import com.example.meowmba.core.agent.modelDownloadHttpClient
import io.ktor.client.engine.okhttp.OkHttpEngine
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/** Real sockets and the production client factory; no remote model or credentials. */
class ModelDownloadTransportTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun activeOkHttpDownloadCancelsPreservesInstalledModelAndRetries() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse.Builder().code(200).body("x".repeat(512 * 1024))
                .throttleBody(4096, 1, TimeUnit.SECONDS).build())
            server.enqueue(MockResponse.Builder().code(200).body("replacement").build())
            server.start()
            val client = modelDownloadHttpClient()
            try {
                assertTrue("Production downloads must use bundled OkHttp", client.engine is OkHttpEngine)
                val folder = temporary.newFolder()
                val installed = File(folder, "model.task").apply { writeText("existing model") }
                val started = CompletableDeferred<Unit>()
                val downloader = ModelDownloader(folder, dispatcher = Dispatchers.IO,
                    engine = { url, file, token, progress -> ModelDownloader.downloadWithClient(client, url, file, token, progress) })
                val transfer = async(Dispatchers.IO) {
                    downloader.download(server.url("/model.task").toString(), "model.task") {
                        if (it.received > 0) started.complete(Unit)
                    }
                }
                try {
                    withTimeout(5_000) { started.await() }
                    assertTrue("Exercise cancellation while bytes are still arriving", transfer.isActive)
                    withTimeout(5_000) { transfer.cancelAndJoin() }
                    assertTrue(transfer.isCancelled)
                    assertEquals("existing model", installed.readText())
                    assertFalse(File(folder, "model.task.part").exists())
                    val retried = withTimeout(5_000) {
                        downloader.download(server.url("/model.task").toString(), "model.task") {}
                    }
                    assertEquals("replacement", retried.readText())
                    assertFalse(File(folder, "model.task.part").exists())
                    assertEquals(2, server.requestCount)
                } finally { transfer.cancelAndJoin() }
            } finally { client.close() }
        }
    }

    @Test fun productionClientDoesNotAutomaticallyFollowRedirectOrForwardAuthorization() = runBlocking {
        MockWebServer().use { target ->
            target.enqueue(MockResponse.Builder().code(200).body("must not be reached").build())
            target.start()
            MockWebServer().use { origin ->
                origin.enqueue(MockResponse.Builder().code(302).addHeader("Location", target.url("/elsewhere")).build())
                origin.start()
                // Even a test transport hook cannot re-enable automatic redirects.
                val client = modelDownloadHttpClient { followRedirects(true); followSslRedirects(true) }
                try {
                    val response = withTimeout(5_000) {
                        client.get(origin.url("/model.task").toString()) { header(HttpHeaders.Authorization, "Bearer test-only") }
                    }
                    assertEquals(302, response.status.value)
                    assertEquals(1, origin.requestCount)
                    assertEquals(0, target.requestCount)
                    assertEquals("Bearer test-only", origin.takeRequest().headers["Authorization"])
                } finally { client.close() }
            }
        }
    }
}
