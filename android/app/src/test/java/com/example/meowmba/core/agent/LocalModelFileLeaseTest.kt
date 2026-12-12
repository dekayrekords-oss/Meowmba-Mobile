package com.example.meowmba.core.agent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LocalModelFileLeaseTest {
    @Test fun fileMutationWaitsUntilTheActiveNativeLeaseAcknowledgesCompletion() = runTest {
        val pool = LocalNativeModelPool()
        val release = CompletableDeferred<Unit>()
        var closed = 0; var unlinked = false
        val generation = launch { pool.withModel("fixture", { AutoCloseable { closed++ } }) { release.await() } }
        runCurrent()
        val deletion = launch { pool.withModelFilesReleased { unlinked = true } }
        runCurrent()
        assertFalse(unlinked); assertEquals(0, closed); assertTrue(pool.isLoaded())
        release.complete(Unit); generation.join(); deletion.join()
        assertTrue(unlinked); assertEquals(1, closed); assertFalse(pool.isLoaded())
    }
    @Test fun failedNativeCloseKeepsOwnershipAndNeverUnlinks() = runTest {
        val pool = LocalNativeModelPool()
        pool.withModel("fixture", { AutoCloseable { error("close failed") } }) { }
        var unlinked = false
        try { pool.withModelFilesReleased { unlinked = true }; fail("Expected close failure") }
        catch (_: IllegalStateException) { }
        assertFalse(unlinked); assertTrue(pool.isLoaded())
    }
    @Test fun cancellingAQueuedDeletionNeverMutatesTheFile() = runTest {
        val pool = LocalNativeModelPool()
        val release = CompletableDeferred<Unit>()
        var unlinked = false; var closed = 0
        val generation = launch { pool.withModel("fixture", { AutoCloseable { closed++ } }) { release.await() } }
        runCurrent()
        val deletion = launch { pool.withModelFilesReleased { unlinked = true } }
        runCurrent(); deletion.cancelAndJoin()
        assertFalse(unlinked); assertEquals(0, closed)
        release.complete(Unit); generation.join()
        pool.withModelFilesReleased { }
        assertFalse(unlinked); assertEquals(1, closed)
    }
}
