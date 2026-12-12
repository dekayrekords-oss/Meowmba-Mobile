package com.example.meowmba

import com.example.meowmba.core.agent.ModelProvider
import com.example.meowmba.core.agent.ModelResponse
import com.example.meowmba.core.agent.OmniRoute
import com.example.meowmba.ui.companion.CompanionViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.Closeable

@OptIn(ExperimentalCoroutinesApi::class)
class ExplicitModelRoutingTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val models = TestCompanionModels()
    @Before fun setup() { Dispatchers.setMain(dispatcher) }
    @After fun cleanup() { models.close(); Dispatchers.resetMain() }

    private class CountingProvider(private val fail: Boolean = false) : ModelProvider, Closeable {
        override val name = "Synthetic provider"
        var calls = 0
        var closes = 0
        override suspend fun generate(prompt: String): ModelResponse {
            calls++
            return if (fail) ModelResponse.Error("Synthetic local failure") else ModelResponse.Complete("Synthetic answer")
        }
        override fun generateStreaming(prompt: String): Flow<ModelResponse> = flow { emit(generate(prompt)) }
        override fun close() { closes++ }
    }
    private fun model() = CompanionViewModel(ioDispatcher = dispatcher).also(models::add)
    private fun router(provider: CountingProvider) = OmniRoute(listOf(OmniRoute.Route(
        "synthetic-cloud", "Synthetic cloud", provider, setOf(OmniRoute.RouteTag.CHAT))),
        ownedRemoteClients = listOf(provider))
    private fun setRouter(vm: CompanionViewModel, router: OmniRoute) {
        CompanionViewModel::class.java.getDeclaredField("omniRoute").apply { isAccessible = true }.set(vm, router)
    }

    @Test fun selectingMissingLocalClearsAndClosesOldRouterWithoutCloudFallback() = runTest(dispatcher) {
        val vm = model()
        val cloud = CountingProvider()
        val old = router(cloud)
        setRouter(vm, old); vm.currentProvider = old
        vm.onModelSelected("On-device (Local)")
        assertNull(vm.selectedProviderForTurn())
        assertEquals(1, cloud.closes)
        try { vm.askAssetBrain("Synthetic question"); fail("Missing local must fail honestly") }
        catch (expected: IllegalStateException) { assertTrue(expected.message!!.contains("Choose a working")) }
        assertEquals(0, cloud.calls)
    }

    @Test fun failedExplicitLocalCannotUseStaleRouterInChatCallOrPlanner() = runTest(dispatcher) {
        val vm = model()
        vm.onModelSelected("On-device (Local)")
        val cloud = CountingProvider()
        // Simulate stale state retained by another consumer, exercising the read
        // fence as well as the normal selection-time clearing path above.
        setRouter(vm, router(cloud))
        val local = CountingProvider(fail = true)
        vm.currentProvider = local
        assertSame(local, vm.selectedProviderForTurn())
        try { vm.askAssetBrain("Synthetic question"); fail("Local error must remain an error") }
        catch (expected: IllegalStateException) { assertTrue(expected.message!!.contains("Synthetic local failure")) }
        assertEquals(1, local.calls)
        assertEquals(0, cloud.calls)
        cloud.close()
    }

    @Test fun explicitLocalRejectsAStaleDirectRemoteDuringSelectionTransition() = runTest(dispatcher) {
        val vm = model()
        vm.onModelSelected("On-device (Local)")
        val stale = org.mockito.Mockito.mock(com.example.meowmba.core.agent.RemoteModelProvider::class.java)
        vm.currentProvider = stale
        assertNull(vm.selectedProviderForTurn())
        try { vm.askAssetBrain("Synthetic question"); fail("A stale remote must not be eligible") }
        catch (expected: IllegalStateException) { assertTrue(expected.message!!.contains("Choose a working")) }
        org.mockito.Mockito.verifyNoInteractions(stale)
    }

    @Test fun explicitLocalRejectsARouterRetainedAsTheCurrentProvider() = runTest(dispatcher) {
        val vm = model()
        vm.onModelSelected("On-device (Local)")
        val cloud = CountingProvider()
        vm.currentProvider = router(cloud)
        assertNull(vm.selectedProviderForTurn())
        assertEquals(0, cloud.calls)
        (vm.currentProvider as OmniRoute).close()
    }

    @Test fun supersededRouterClosesOnlyAfterCancelledResponseAcknowledgesCleanup() = runTest(dispatcher) {
        val vm = model()
        val cloud = CountingProvider()
        val old = router(cloud)
        setRouter(vm, old); vm.currentProvider = old
        val release = CompletableDeferred<Unit>()
        val response = launch {
            old.withProviderLease(cloud) {
                try { awaitCancellation() }
                finally { withContext(NonCancellable) { release.await() } }
            }
        }
        CompanionViewModel::class.java.getDeclaredField("responseJob").apply { isAccessible = true }.set(vm, response)
        vm.onModelSelected("On-device (Local)")
        assertTrue(response.isCancelled)
        assertFalse(response.isCompleted)
        assertEquals(0, cloud.closes)
        release.complete(Unit); runCurrent()
        assertTrue(response.isCompleted)
        assertEquals(1, cloud.closes)
        assertEquals(0, cloud.calls)
    }
}
