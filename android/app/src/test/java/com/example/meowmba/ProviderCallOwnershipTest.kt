package com.example.meowmba

import com.example.meowmba.core.agent.ModelProvider
import com.example.meowmba.core.agent.ModelResponse
import com.example.meowmba.core.agent.OmniRoute
import com.example.meowmba.core.agent.ProviderCallOwnership
import com.example.meowmba.core.agent.RemoteModelProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito.*
import java.io.Closeable

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderCallOwnershipTest {
    @Test fun retirementWaitsForTwoNonChatConsumersAndNeverClosesBorrowedProvider() = runTest {
        val entered = List(2) { CompletableDeferred<Unit>() }
        val cancelling = List(2) { CompletableDeferred<Unit>() }
        val acknowledgements = List(2) { CompletableDeferred<Unit>() }
        var remoteCloses = 0
        var borrowedCloses = 0
        val provider = object : ModelProvider, Closeable {
            override val name = "Borrowed native fixture"
            override suspend fun generate(prompt: String): ModelResponse {
                val index = prompt.toInt()
                try { entered[index].complete(Unit); awaitCancellation() }
                finally { withContext(NonCancellable) {
                    cancelling[index].complete(Unit)
                    acknowledgements[index].await()
                } }
            }
            override fun generateStreaming(prompt: String) = flow { emit(generate(prompt)) }
            override fun close() { borrowedCloses++ }
        }
        val router = OmniRoute(listOf(OmniRoute.Route("native", "Native", provider, emptySet())),
            log = {}, ownedRemoteClients = listOf(Closeable { remoteCloses++ }))
        val planned = router.plan("synthetic").single().provider
        val calls = List(2) { index -> launch {
            router.withProviderLease(planned) { actual ->
                assertSame(provider, actual)
                actual.generate(index.toString())
            }
        } }
        try {
            entered.forEach { it.await() }
            router.close()
            cancelling.forEach { it.await() }
            assertTrue(currentCoroutineContext().isActive)
            assertEquals(0, remoteCloses)
            assertEquals(0, borrowedCloses)
            acknowledgements[0].complete(Unit)
            calls[0].join()
            assertFalse(calls[1].isCompleted)
            assertEquals(0, remoteCloses)
            assertTrue(runCatching { router.withProviderLease(planned) { fail("Closed lease entered") } }
                .exceptionOrNull() is CancellationException)
            acknowledgements[1].complete(Unit)
            calls[1].join()
            assertEquals(1, remoteCloses)
            assertEquals(0, borrowedCloses)
            router.close()
            assertEquals(1, remoteCloses)
        } finally {
            acknowledgements.forEach { it.complete(Unit) }
            router.close()
            calls.forEach { it.cancelAndJoin() }
        }
    }

    @Test fun routerStreamLeasePreservesFlowContextAndWaitsForCancellationAcknowledgement() = runTest {
        val firstText = CompletableDeferred<Unit>()
        val cancelling = CompletableDeferred<Unit>()
        val acknowledgement = CompletableDeferred<Unit>()
        var closes = 0
        val provider = object : ModelProvider {
            override val name = "Synthetic stream"
            override suspend fun generate(prompt: String): ModelResponse = error("Use stream")
            override fun generateStreaming(prompt: String) = flow {
                try { emit(ModelResponse.Partial("answer")); awaitCancellation() }
                finally { withContext(NonCancellable) { cancelling.complete(Unit); acknowledgement.await() } }
            }
        }
        val router = OmniRoute(listOf(OmniRoute.Route("stream", "Stream", provider, emptySet())),
            log = {}, ownedRemoteClients = listOf(Closeable { closes++ }))
        val request = launch {
            router.generateStreaming("hello").collect {
                assertEquals(ModelResponse.Partial("answer"), it)
                firstText.complete(Unit)
            }
        }
        try {
            firstText.await()
            router.close()
            cancelling.await()
            assertTrue(currentCoroutineContext().isActive)
            assertEquals(0, closes)
            acknowledgement.complete(Unit)
            request.join()
            assertEquals(1, closes)
        } finally { acknowledgement.complete(Unit); router.close(); request.cancelAndJoin() }
    }

    @Test fun callLeaseIncludesDescendantsAfterItsBodyReturns() = runTest {
        var releases = 0
        val owner = ProviderCallOwnership("fixture", { releases++ })
        val entered = CompletableDeferred<Unit>()
        val cancelling = CompletableDeferred<Unit>()
        val acknowledgement = CompletableDeferred<Unit>()
        val request = launch {
            owner.withCall {
                // This child belongs to the lease's child scope, not the caller scope.
                launch(currentCoroutineContext()) {
                    try { entered.complete(Unit); awaitCancellation() }
                    finally { withContext(NonCancellable) { cancelling.complete(Unit); acknowledgement.await() } }
                }
            }
        }
        try {
            entered.await()
            owner.close()
            cancelling.await()
            assertEquals(0, releases)
            acknowledgement.complete(Unit)
            request.join()
            assertEquals(1, releases)
        } finally { acknowledgement.complete(Unit); owner.close(); request.cancelAndJoin() }
    }

    @Test fun leaseRejectsForeignProviderWithoutInvokingItsBlock() = runTest {
        val provider = object : ModelProvider {
            override val name = "foreign"
            override suspend fun generate(prompt: String) = ModelResponse.Complete("unused")
            override fun generateStreaming(prompt: String) = flow { emit(ModelResponse.Complete("unused")) }
        }
        val router = OmniRoute(emptyList(), log = {})
        assertTrue(runCatching { router.withProviderLease(provider) { fail("Foreign provider entered") } }
            .exceptionOrNull() is IllegalArgumentException)
        assertTrue(currentCoroutineContext().isActive)
        router.close()
    }

    @Test fun closedOwnerFencesFutureCallsAfterCompletedCalls() = runTest {
        var released = false
        var entered = 0
        val owner = ProviderCallOwnership("fixture", { released = true })
        repeat(20) {
            owner.withCall { assertFalse(released); entered++ }
        }
        owner.close()
        assertTrue(released)
        repeat(20) {
            assertTrue(runCatching { owner.withCall { fail("Closed call entered") } }.exceptionOrNull() is CancellationException)
        }
        assertEquals(20, entered)
        assertTrue(currentCoroutineContext().isActive)
    }

    private fun fixtureClient(engine: MockEngine): HttpClient = HttpClient(engine) {
        install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        install(HttpTimeout)
    }

    @Test fun directRemoteStreamRetirementCancelsCallBeforeClosingClient() = runTest {
        val entered = CompletableDeferred<Unit>()
        val cancelling = CompletableDeferred<Unit>()
        val acknowledgement = CompletableDeferred<Unit>()
        val engine = MockEngine(MockEngineConfig().apply {
            // Share the test clock; the default engine dispatcher is real IO.
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler {
                try { entered.complete(Unit); awaitCancellation() }
                finally { withContext(NonCancellable) { cancelling.complete(Unit); acknowledgement.await() } }
            }
        })
        val client = spy(fixtureClient(engine))
        val provider = RemoteModelProvider("Custom API", "https://fixture.invalid", "synthetic-key", "fixture", clientOverride = client)
        val request = launch { provider.generateStreaming("hello").toList() }
        try {
            withTimeout(5_000) { entered.await() }
            provider.close()
            withTimeout(5_000) { cancelling.await() }
            verify(client, never()).close()
            assertTrue(currentCoroutineContext().isActive)
            acknowledgement.complete(Unit)
            request.join()
            verify(client, times(1)).close()
        } finally { acknowledgement.complete(Unit); provider.close(); request.cancelAndJoin() }
    }

    @Test fun directRemoteControllerRetirementAlsoWaitsForRequestCleanup() = runTest {
        val entered = CompletableDeferred<Unit>()
        val cancelling = CompletableDeferred<Unit>()
        val acknowledgement = CompletableDeferred<Unit>()
        val engine = MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler {
                try { entered.complete(Unit); awaitCancellation() }
                finally { withContext(NonCancellable) { cancelling.complete(Unit); acknowledgement.await() } }
            }
        })
        val client = spy(fixtureClient(engine))
        val provider = RemoteModelProvider("Custom API", "https://fixture.invalid", "synthetic-key", "fixture", clientOverride = client)
        val request = launch { provider.generateToolDecision("synthetic", "{}", validate = { true }) }
        try {
            withTimeout(5_000) { entered.await() }
            provider.close()
            withTimeout(5_000) { cancelling.await() }
            verify(client, never()).close()
            acknowledgement.complete(Unit)
            request.join()
            verify(client, times(1)).close()
            assertTrue(currentCoroutineContext().isActive)
        } finally { acknowledgement.complete(Unit); provider.close(); request.cancelAndJoin() }
    }

    @Test fun closedRemoteRejectsEveryEntryPointWithoutAnyRequest() = runTest {
        var requests = 0
        val client = spy(fixtureClient(MockEngine { requests++; error("Closed provider requested network") }))
        val provider = RemoteModelProvider("Custom API", "https://fixture.invalid", "synthetic-key", "fixture", clientOverride = client)
        provider.close()
        assertTrue(runCatching { provider.generate("hello") }.exceptionOrNull() is CancellationException)
        assertTrue(runCatching { provider.generateStreaming("hello").toList() }.exceptionOrNull() is CancellationException)
        assertTrue(runCatching { provider.generateToolDecision("synthetic", "{}") }.exceptionOrNull() is CancellationException)
        assertTrue(runCatching { provider.ping() }.exceptionOrNull() is CancellationException)
        provider.close()
        assertEquals(0, requests)
        verify(client, times(1)).close()
        assertTrue(currentCoroutineContext().isActive)
    }
}
