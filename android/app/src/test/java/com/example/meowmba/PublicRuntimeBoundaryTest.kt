package com.example.meowmba

import android.content.Context
import com.example.meowmba.core.agent.*
import com.example.meowmba.core.agent.tools.*
import com.example.meowmba.core.agentic.HttpsRuntimeClient
import com.example.meowmba.core.config.PublicBuildPolicy
import com.example.meowmba.core.mcp.McpHttpClient
import com.example.meowmba.core.memory.Mem0MetaMemoryConnector
import com.example.meowmba.core.setup.BrainConnection
import com.example.meowmba.core.workflows.*
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.*
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

class PublicRuntimeBoundaryTest {
    @get:Rule val temp = TemporaryFolder()
    @Before fun publicOnly() = assumeFalse(BuildConfig.EXTERNAL_INTEGRATIONS_ENABLED)

    @Test fun savedCloudProviderCannotConstructOrFetchWithInjectedCredentials() = runBlocking {
        var calls = 0
        val client = HttpClient(MockEngine { calls++; respond("{}") })
        try {
            assertThrows(IllegalStateException::class.java) {
                RemoteModelProvider("OpenRouter", "https://example.invalid", "synthetic-key", "model", clientOverride = client)
            }
            val result = ProviderModels.fetch("openai", "https://example.invalid", "synthetic-key", clientOverride = client)
            assertEquals(PublicBuildPolicy.UNAVAILABLE, result.exceptionOrNull()?.message)
            assertEquals(0, calls)
        } finally { client.close() }
    }
    @Test fun authenticatedPlaceSourceCannotReadTheKeyOrReplaceOfflineNavigation() = runBlocking {
        var keys = 0
        val source = com.example.meowmba.core.nav.GeoapifyPlaceSource { keys++; "synthetic-key" }
        assertFalse(source.isAvailable())
        assertEquals(PublicBuildPolicy.UNAVAILABLE, runCatching { source.searchByName("coffee", 1.0, 2.0, 100, 2) }.exceptionOrNull()?.message)
        assertEquals(0, keys)
    }
    @Test fun independentKeyVerifierStopsBeforeStartingItsHttpClient() = runBlocking {
        val error = runCatching { BrainConnection.verifyKey("synthetic-key") }.exceptionOrNull()
        assertEquals(PublicBuildPolicy.UNAVAILABLE, error?.message)
        assertEquals(PublicBuildPolicy.UNAVAILABLE, OpenRouterModels.fetch("synthetic-key").exceptionOrNull()?.message)
    }
    @Test fun directMcpAndComputerOperationsProduceZeroRequestsEvenWithValidEndpoints() = runBlocking {
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            requests.incrementAndGet(); val bytes = "{\"ok\":true}".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/"
            assertFalse(McpHttpClient(url).ping())
            assertEquals(PublicBuildPolicy.UNAVAILABLE, runCatching { McpHttpClient(url).callTool("read", JSONObject()) }.exceptionOrNull()?.message)
            assertEquals(PublicBuildPolicy.UNAVAILABLE, runCatching { WorkflowMcpClient(url, "synthetic-key").listTools() }.exceptionOrNull()?.message)
            val health = HttpsRuntimeClient(url, "synthetic-key").health()
            assertFalse(health.ok); assertEquals(PublicBuildPolicy.UNAVAILABLE, health.detail)
            assertEquals(0, requests.get())
        } finally { server.stop(0) }
    }
    @Test fun restoredMcpToolsNeverResolveTheirStoredCredentialAndLocalFilesStillWork() = runBlocking {
        val root = temp.newFolder("business")
        val registry = WorkflowTools.local(root)
        val c = BusinessMcpConnection(name = "Restored server", endpoint = "https://example.invalid", tools = listOf(BusinessMcpTool("read", "Read", "{\"type\":\"object\"}")))
        var keysRead = 0
        WorkflowMcpTools.register(registry, listOf(c), { c }, { keysRead++; "synthetic-key" })
        assertNull(registry.byId("mcp.${c.id}.read")); assertEquals(0, keysRead)
        val result = registry.byId("files.write")!!.execute(mapOf("path" to "notes/reviewer.txt", "content" to "Local file retained"))
        assertTrue(result is ToolResult.Success)
        assertEquals("Local file retained", root.resolve("notes/reviewer.txt").readText())
        assertTrue((registry.byId("files.read")!!.execute(mapOf("path" to "notes/reviewer.txt")) as ToolResult.Success).output.contains("Local file retained"))
    }
    @Test fun restoredCloudBackgroundJobIsBlockedWithoutReadingCredentialsOrDeletingIt() = runBlocking {
        val context = mock(Context::class.java)
        `when`(context.applicationContext).thenReturn(context)
        `when`(context.filesDir).thenReturn(temp.newFolder("appfiles"))
        val runtime = WorkflowRuntime.get(context)
        val agent = BusinessAgent(name = "Restored cloud schedule", instructions = "Do the task", tools = emptySet(), provider = "openrouter", cloudConsent = true)
        runtime.store.saveAgent(agent)
        val run = runtime.store.enqueue(agent.id, "Check saved job")
        WorkflowEngine(runtime.store, runtime.tools, runtime.brain, { true }).tick(run)
        assertEquals("BLOCKED", runtime.store.run(run)?.status)
        assertEquals(PublicBuildPolicy.UNAVAILABLE, runtime.store.run(run)?.note)
        assertEquals(agent, runtime.store.agent(agent.id))
        verify(context, never()).getSharedPreferences(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyInt())
        Unit
    }
    @Test fun semanticMemoryCannotCheckSyncOrPullFromItsSavedServer() = runBlocking {
        var requests = 0
        val engine = MockEngine { requests++; respond("{}") }
        val connector = Mem0MetaMemoryConnector("https://example.invalid", "test-user", engine)
        assertFalse(connector.isAvailable())
        assertEquals(PublicBuildPolicy.UNAVAILABLE, connector.push(emptyList()).exceptionOrNull()?.message)
        assertEquals(PublicBuildPolicy.UNAVAILABLE, connector.pull().exceptionOrNull()?.message)
        assertEquals(0, requests)
        engine.close()
    }
}
