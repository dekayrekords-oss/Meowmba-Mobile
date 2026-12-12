package com.example.meowmba.ui.companion

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LocalModelLibraryOperationsTest {
    @Test fun concurrentMutationIsRejectedUntilTheFirstActuallyCompletes() = runTest {
        val finish = CompletableDeferred<Unit>(); var secondRan = false
        val messages = mutableListOf<String>()
        val helper = LocalModelLibraryOperations(this, {}, { messages += it })
        assertTrue(helper.start("Use model") { finish.await() })
        runCurrent()
        assertFalse(helper.start("Delete model") { secondRan = true })
        assertTrue(helper.isBusy); assertFalse(secondRan)
        finish.complete(Unit); runCurrent()
        assertFalse(helper.isBusy)
        assertTrue(helper.start("Delete model") { secondRan = true })
        runCurrent(); assertTrue(secondRan); assertFalse(helper.isBusy)
        assertTrue(messages.any { it.contains("still running") })
    }

    @Test fun cancellingImportKeepsItsFenceUntilNonCancellableCleanupCompletes() = runTest {
        var importing = false
        val cleanup = CompletableDeferred<Unit>(); val enteredCleanup = CompletableDeferred<Unit>()
        val helper = LocalModelLibraryOperations(this, { importing = it }, {})
        helper.start("Model import", importing = true) {
            try { CompletableDeferred<Unit>().await() }
            finally { withContext(NonCancellable) { enteredCleanup.complete(Unit); cleanup.await() } }
        }
        runCurrent()
        assertTrue(helper.cancelImport()); runCurrent()
        assertTrue(enteredCleanup.isCompleted); assertTrue(helper.isBusy); assertTrue(importing)
        assertFalse(helper.start("Use model") { fail("Must not run during import cleanup") })
        cleanup.complete(Unit); runCurrent()
        assertFalse(helper.isBusy); assertFalse(importing); assertFalse(helper.cancelImport())
        var retried = false
        assertTrue(helper.start("Model import", importing = true) { retried = true })
        runCurrent(); assertTrue(retried); assertFalse(importing)
    }

    @Test fun cancelBeforeLazyBodyStartsDoesNotLeaveTheImportFlagSet() = runTest {
        var importing = false; var bodyRan = false
        lateinit var helper: LocalModelLibraryOperations
        helper = LocalModelLibraryOperations(this, {
            importing = it
            if (it) assertTrue(helper.cancelImport())
        }, {})
        assertTrue(helper.start("Model import", importing = true) { bodyRan = true })
        runCurrent()
        assertFalse(bodyRan); assertFalse(importing); assertFalse(helper.isBusy)
    }

    @Test fun cancelledScopeRejectsWithoutSettingImportFlag() = runTest {
        val parent = Job()
        val scope = CoroutineScope(parent + StandardTestDispatcher(testScheduler))
        parent.cancel()
        var importing = false; var bodyRan = false
        val helper = LocalModelLibraryOperations(scope, { importing = it }, {})
        assertFalse(helper.start("Model import", importing = true) { bodyRan = true })
        runCurrent()
        assertFalse(bodyRan); assertFalse(importing); assertFalse(helper.isBusy)
    }

    @Test fun cancelOnlyTargetsImportsAndAnOldCompletionCannotClearTheNextImport() = runTest {
        val first = CompletableDeferred<Unit>(); val next = CompletableDeferred<Unit>()
        var importing = false
        val helper = LocalModelLibraryOperations(this, { importing = it }, {})
        helper.start("Use model") { first.await() }; runCurrent()
        assertFalse(helper.cancelImport()); assertTrue(helper.isBusy)
        first.complete(Unit); runCurrent()
        helper.start("Model import", importing = true) { next.await() }; runCurrent()
        // Additional scheduler draining must not replay the old completion's state.
        runCurrent(); assertTrue(helper.isBusy); assertTrue(importing)
        next.complete(Unit); runCurrent(); assertFalse(helper.isBusy); assertFalse(importing)
    }

    @Test fun ordinaryFailureIsReportedAndReleasesTheOperationForRetry() = runTest {
        val messages = mutableListOf<String>()
        val helper = LocalModelLibraryOperations(this, {}, { messages += it })
        helper.start("Verify model") { error("SHA-256 mismatch") }
        runCurrent()
        assertEquals(listOf("SHA-256 mismatch"), messages); assertFalse(helper.isBusy)
        var retried = false
        helper.start("Verify model") { retried = true }; runCurrent()
        assertTrue(retried)
    }
}
