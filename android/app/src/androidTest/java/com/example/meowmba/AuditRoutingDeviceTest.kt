package com.example.meowmba

import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.meowmba.core.agent.ModelProvider
import com.example.meowmba.core.agent.ModelResponse
import com.example.meowmba.core.agent.OmniRoute
import com.example.meowmba.core.agent.StreamParsers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Production router/lease boundaries on Android's real Main dispatcher.
 *
 * Every provider and owned "cloud client" below is an in-memory fixture. No HTTP
 * client, key, native model, app preferences, Room, accounts or file store is used.
 * This tests OmniRoute and its production ProviderCallOwnership implementation;
 * it does NOT claim to validate CompanionViewModel's selected-model read fence.
 * Constructing that ViewModel would change process globals and native/mic owners,
 * even with null repositories. Its stale-selection cases remain unit coverage.
 */
@RunWith(AndroidJUnit4::class)
class AuditRoutingDeviceTest {
    @Before fun requireDedicatedQaTarget() {
        Qa229DeviceGuard.requireTarget()
    }

    private class FixtureProvider(
        override val name: String,
        private val oneShot: suspend (String) -> ModelResponse = { ModelResponse.Complete("fixture answer") },
        private val stream: ((String) -> Flow<ModelResponse>)? = null,
    ) : ModelProvider, Closeable {
        val calls = AtomicInteger(0)
        val closes = AtomicInteger(0)
        override suspend fun generate(prompt: String): ModelResponse {
            calls.incrementAndGet()
            return oneShot(prompt)
        }
        override fun generateStreaming(prompt: String): Flow<ModelResponse> = flow {
            calls.incrementAndGet()
            if (stream != null) emitAll(stream.invoke(prompt)) else emit(oneShot(prompt))
        }
        override fun close() { closes.incrementAndGet() }
    }

    /** The configured cloud fixture would win ordinary planning; the stream pins local. */
    private fun localAndCloud(local: FixtureProvider, cloud: FixtureProvider) = OmniRoute(
        listOf(
            OmniRoute.Route("cloud", "Cloud fixture", cloud, setOf(OmniRoute.RouteTag.CHAT), priority = 0),
            OmniRoute.Route("local", "Local fixture", local, setOf(OmniRoute.RouteTag.CHAT), priority = 99, offline = true),
        ), log = {}, firstTokenTimeoutMs = 2_000, ownedRemoteClients = listOf(cloud),
    )

    private fun localChain(primary: FixtureProvider, backup: FixtureProvider, timeoutMs: Long = 2_000) = OmniRoute(
        listOf(
            OmniRoute.Route("primary", "Primary local fixture", primary, setOf(OmniRoute.RouteTag.CHAT), 0, offline = true),
            OmniRoute.Route("backup", "Backup local fixture", backup, setOf(OmniRoute.RouteTag.CHAT), 1, offline = true),
        ), log = {}, firstTokenTimeoutMs = timeoutMs,
    )

    /** No virtual dispatcher or scheduler: this exercises the installed Android loop. */
    private fun onMain(case: String, block: suspend CoroutineScope.() -> Unit) {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Do not block Android Main with runBlocking" }
        runBlocking {
            withTimeout(15_000) {
                withContext(Dispatchers.Main.immediate) {
                    assertSame(Looper.getMainLooper(), Looper.myLooper())
                    coroutineScope { block() }
                }
            }
        }
        println("AUDIT_ROUTING_CASE=$case:passed; providers=in-memory; network_requests=none")
    }

    @Test fun pinnedLocalDeliveryNeverInvokesConfiguredCloud() = onMain("pinned_local_delivery") {
        val local = FixtureProvider("Local", oneShot = { ModelResponse.Complete("local answer") })
        val cloud = FixtureProvider("Cloud")
        val router = localAndCloud(local, cloud)
        try {
            assertSame(cloud, router.plan("synthetic", forceTag = OmniRoute.RouteTag.CHAT).first().provider)
            val output = router.generateStreaming("synthetic", preferRouteId = "local", forceTag = OmniRoute.RouteTag.CHAT).toList()
            assertEquals(listOf(ModelResponse.Complete("local answer")), output)
            assertEquals("Local fixture", router.lastRoute.value)
            assertEquals(1, local.calls.get())
            assertEquals(0, cloud.calls.get())
        } finally { router.close() }
        assertEquals(1, cloud.closes.get())
        assertEquals(0, local.closes.get()) // Native/local providers are borrowed, never owned by this router.
    }

    @Test fun emptyDoneAndWhitespaceFallBackToConfiguredLocalBackup() = onMain("empty_stream_local_fallback") {
        val sources: List<() -> Flow<ModelResponse>> = listOf(
            { flow { emit(checkNotNull(StreamParsers.parseOpenAISseLine("data: [DONE]"))) } },
            { flow { emit(ModelResponse.Partial(" \n")); emit(ModelResponse.Complete("\t")) } },
            { flow { } },
        )
        for (source in sources) {
            val primary = FixtureProvider("Empty local", stream = { source() })
            val backup = FixtureProvider("Backup local", oneShot = { ModelResponse.Complete("local fallback") })
            val router = localChain(primary, backup)
            try {
                val output = router.generateStreaming("synthetic", preferRouteId = "primary").toList()
                assertEquals(listOf(ModelResponse.Complete("local fallback")), output)
                assertEquals(1, primary.calls.get())
                assertEquals(1, backup.calls.get())
                assertEquals("Backup local fixture", router.lastRoute.value)
            } finally { router.close() }
        }
    }

    @Test fun emptyHeartbeatsDoNotKeepADeadRouteThinkingForever() = onMain("heartbeat_deadline") {
        val primaryCancelled = AtomicBoolean(false)
        val primary = FixtureProvider("Heartbeat local", stream = { flow {
            try { while (true) { emit(ModelResponse.Partial("")); delay(20) } }
            finally { primaryCancelled.set(true) }
        } })
        val backup = FixtureProvider("Backup local", oneShot = {
            assertTrue("Primary pump must acknowledge cancellation before fallback", primaryCancelled.get())
            ModelResponse.Complete("local fallback")
        })
        val router = localChain(primary, backup, timeoutMs = 150)
        try {
            assertEquals(listOf(ModelResponse.Complete("local fallback")),
                router.generateStreaming("synthetic", preferRouteId = "primary").toList())
            assertTrue(primaryCancelled.get())
            assertEquals(1, backup.calls.get())
        } finally { router.close() }
        // No tight elapsed-time assertion: Main-loop contention is not a scheduler contract.
    }

    @Test fun partialLocalErrorNeverStartsCloudOrDisplaysLateReplacement() = onMain("partial_error_no_cloud") {
        val local = FixtureProvider("Local", stream = { flow {
            emit(ModelResponse.Partial("local partial"))
            emit(ModelResponse.Error("synthetic disconnect"))
            emit(ModelResponse.Complete("late replacement must not reach the collector"))
        } })
        val cloud = FixtureProvider("Cloud")
        val router = localAndCloud(local, cloud)
        try {
            assertEquals(listOf(ModelResponse.Partial("local partial"), ModelResponse.Error("synthetic disconnect")),
                router.generateStreaming("synthetic", preferRouteId = "local").toList())
            assertEquals(1, local.calls.get())
            assertEquals(0, cloud.calls.get())
        } finally { router.close() }
    }

    @Test fun finalAnswerCancelsStillOpenLocalPumpWithoutCloudFallback() = onMain("terminal_cancels_pump") {
        val pumpCancelled = AtomicBoolean(false)
        val local = FixtureProvider("Local", stream = { flow {
            try { emit(ModelResponse.Complete("local final")); awaitCancellation() }
            finally { pumpCancelled.set(true) }
        } })
        val cloud = FixtureProvider("Cloud")
        val router = localAndCloud(local, cloud)
        try {
            assertEquals(listOf(ModelResponse.Complete("local final")),
                router.generateStreaming("synthetic", preferRouteId = "local").toList())
            assertTrue(pumpCancelled.get())
            assertEquals(0, cloud.calls.get())
        } finally { router.close() }
    }

    @Test fun cancellingBeforeFirstTextNeverStartsConfiguredCloud() = onMain("cancel_waiting_no_cloud") {
        val entered = CompletableDeferred<Unit>()
        val pumpCancelled = AtomicBoolean(false)
        val local = FixtureProvider("Local", stream = { flow {
            try { entered.complete(Unit); awaitCancellation() }
            finally { pumpCancelled.set(true) }
        } })
        val cloud = FixtureProvider("Cloud")
        val router = localAndCloud(local, cloud)
        val request = launch { router.generateStreaming("synthetic", preferRouteId = "local").toList() }
        try {
            entered.await()
            request.cancelAndJoin()
            assertTrue(request.isCancelled)
            assertTrue(pumpCancelled.get())
            assertEquals(0, cloud.calls.get())
            assertTrue(currentCoroutineContext().isActive)
        } finally {
            withContext(NonCancellable) { request.cancelAndJoin(); router.close() }
        }
    }

    @Test fun retirementWaitsForEveryLeasedConsumerAndFencesNewWork() = onMain("retirement_lease_ack") {
        val entered = List(2) { CompletableDeferred<Unit>() }
        val cancelling = List(2) { CompletableDeferred<Unit>() }
        val acknowledged = List(2) { CompletableDeferred<Unit>() }
        val local = FixtureProvider("Borrowed local", oneShot = { prompt ->
            val index = prompt.toInt()
            try { entered[index].complete(Unit); awaitCancellation() }
            finally { withContext(NonCancellable) { cancelling[index].complete(Unit); acknowledged[index].await() } }
        })
        val cloud = FixtureProvider("Owned cloud client fixture")
        val router = OmniRoute(
            listOf(OmniRoute.Route("local", "Local fixture", local, emptySet(), offline = true)),
            log = {}, ownedRemoteClients = listOf(cloud, cloud),
        )
        val planned = router.plan("synthetic").single().provider
        val requests = List(2) { index -> launch { router.withProviderLease(planned) { actual ->
            assertSame(local, actual)
            actual.generate(index.toString())
        } } }
        try {
            entered.forEach { it.await() }
            router.close()
            cancelling.forEach { it.await() }
            assertTrue(currentCoroutineContext().isActive)
            assertEquals(0, cloud.closes.get())
            assertEquals(0, cloud.calls.get())
            assertEquals(0, local.closes.get())
            assertTrue(runCatching { router.withProviderLease(planned) { error("Retired lease entered") } }
                .exceptionOrNull() is CancellationException)
            assertTrue(runCatching { router.generate("synthetic") }.exceptionOrNull() is CancellationException)
            assertTrue(runCatching { router.generateStreaming("synthetic").toList() }.exceptionOrNull() is CancellationException)
            acknowledged[0].complete(Unit)
            requests[0].join()
            assertFalse(requests[1].isCompleted)
            assertEquals(0, cloud.closes.get())
            acknowledged[1].complete(Unit)
            requests[1].join()
            assertEquals(1, cloud.closes.get())
            assertEquals(0, local.closes.get())
            router.close()
            assertEquals(1, cloud.closes.get())
            assertTrue(currentCoroutineContext().isActive)
        } finally {
            withContext(NonCancellable) {
                acknowledged.forEach { it.complete(Unit) }
                router.close()
                requests.forEach { it.cancelAndJoin() }
            }
        }
    }

    @Test fun foreignProviderCannotEnterRouterOwnedLease() = onMain("foreign_provider_fenced") {
        val local = FixtureProvider("Local")
        val foreignCloud = FixtureProvider("Foreign cloud fixture")
        val router = OmniRoute(listOf(OmniRoute.Route("local", "Local fixture", local, emptySet(), offline = true)), log = {})
        try {
            val error = runCatching { router.withProviderLease(foreignCloud) { actual -> actual.generate("must not execute") } }.exceptionOrNull()
            assertTrue(error is IllegalArgumentException)
            assertEquals(0, foreignCloud.calls.get())
            assertEquals(ModelResponse.Complete("fixture answer"), router.generate("synthetic"))
            assertEquals(1, local.calls.get())
            assertTrue(currentCoroutineContext().isActive)
        } finally { router.close() }
    }
}
