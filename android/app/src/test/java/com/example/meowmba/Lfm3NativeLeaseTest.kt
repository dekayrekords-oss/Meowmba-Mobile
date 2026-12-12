package com.example.meowmba

import com.example.meowmba.core.agent.LocalNativeModelPool
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class Lfm3NativeLeaseTest {
    @Test fun cancelledSuspendingCreationRetainsItsReturnedHandleUntilNextLeaseClosesIt() = runBlocking {
        val pool = LocalNativeModelPool()
        val entered = CompletableDeferred<Unit>()
        val acknowledge = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val first = launch {
            pool.withModelSuspending("first", create = {
                entered.complete(Unit)
                withContext(NonCancellable) { acknowledge.await() }
                events += "first.open"
                AutoCloseable { events += "first.close" }
            }) { fail("Cancelled creation must not generate") }
        }
        entered.await()
        first.cancel()
        val second = async {
            pool.withModel("second", create = {
                events += "second.open"
                AutoCloseable { events += "second.close" }
            }) { events += "second.generate" }
        }
        yield()
        assertTrue(events.isEmpty())
        acknowledge.complete(Unit)
        first.join(); second.await()
        assertEquals(listOf("first.open", "first.close", "second.open", "second.generate"), events)
        pool.releaseWhenIdle()
        Unit
    }

    @Test fun cancelledBundleMutationDoesNotReleaseTheNativeLeaseBeforeCleanupAcknowledges() = runBlocking {
        val pool = LocalNativeModelPool()
        val entered = CompletableDeferred<Unit>()
        val cleaned = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val mutation = launch {
            pool.withReleasedBundleFiles {
                entered.complete(Unit)
                withContext(NonCancellable) { cleaned.await() }
                events += "staging.cleaned"
            }
        }
        entered.await(); mutation.cancel()
        val next = async {
            pool.withModel("next", create = {
                events += "next.open"
                AutoCloseable { }
            }) { }
        }
        yield(); assertTrue(events.isEmpty())
        cleaned.complete(Unit)
        mutation.join(); next.await()
        assertEquals(listOf("staging.cleaned", "next.open"), events)
        pool.releaseWhenIdle()
        Unit
    }
}
