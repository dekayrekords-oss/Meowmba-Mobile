package com.example.meowmba

import com.example.meowmba.core.agent.LocalNativeModelPool
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

/** Bundle switching is a resource boundary, including when cancellation arrives
 * during a blocking projector/codec call. Tests use an acknowledged call fixture;
 * they do not claim that Android JNI cancellation or memory has been measured. */
class Lfm3MediaOwnershipTest {
    @Test fun imageCancellationMustAcknowledgeBeforeAudioCanAllocate() = runBlocking {
        val pool = LocalNativeModelPool()
        val entered = CompletableDeferred<Unit>()
        val nativeReturned = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val image = launch {
            pool.withModel("vision", create = {
                events += "vision.open"; AutoCloseable { events += "vision.close" }
            }) {
                entered.complete(Unit)
                withContext(NonCancellable) { nativeReturned.await() }
                events += "vision.native-return"
                currentCoroutineContext().ensureActive()
                fail("Cancelled image must not publish a completion")
            }
        }
        entered.await(); image.cancel()
        val audio = async {
            pool.withModel("audio", create = {
                events += "audio.open"; AutoCloseable { events += "audio.close" }
            }) { events += "audio.generate" }
        }
        yield()
        assertEquals(listOf("vision.open"), events)
        nativeReturned.complete(Unit)
        image.join(); audio.await(); pool.releaseWhenIdle()
        assertEquals(listOf("vision.open", "vision.native-return", "vision.close",
            "audio.open", "audio.generate", "audio.close"), events)
    }

    @Test fun failedOmniDestructionRetainsOwnershipAndBlocksTextAllocation() = runBlocking {
        val pool = LocalNativeModelPool()
        var textOpens = 0
        var allowClose = false
        pool.withModel("omni", create = {
            AutoCloseable { check(allowClose) { "codec cleanup failed" } }
        }) { }
        val failure = runCatching {
            pool.withModel("text", create = { textOpens++; AutoCloseable { } }) { }
        }.exceptionOrNull()
        assertEquals("codec cleanup failed", failure?.message)
        assertEquals(0, textOpens)
        assertTrue(pool.isLoaded("omni"))
        allowClose = true
        pool.withModel("text", create = { textOpens++; AutoCloseable { } }) { }
        assertEquals(1, textOpens)
        assertTrue(pool.isLoaded("text"))
        pool.releaseWhenIdle()
        Unit
    }

    @Test fun bundleRepairRunsOnlyAfterOldProjectorIsClosedAndBeforeNewOpen() = runBlocking {
        val pool = LocalNativeModelPool()
        val repairEntered = CompletableDeferred<Unit>()
        val repairDone = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        pool.withModel("vision", create = { AutoCloseable { events += "vision.close" } }) { }
        val repair = launch {
            pool.withReleasedBundleFiles {
                events += "repair.start"; repairEntered.complete(Unit)
                repairDone.await(); events += "repair.end"
            }
        }
        repairEntered.await()
        val next = async {
            pool.withModel("omni", create = {
                events += "omni.open"; AutoCloseable { }
            }) { }
        }
        yield()
        assertEquals(listOf("vision.close", "repair.start"), events)
        repairDone.complete(Unit); repair.join(); next.await()
        assertEquals(listOf("vision.close", "repair.start", "repair.end", "omni.open"), events)
        pool.releaseWhenIdle()
        Unit
    }
}
