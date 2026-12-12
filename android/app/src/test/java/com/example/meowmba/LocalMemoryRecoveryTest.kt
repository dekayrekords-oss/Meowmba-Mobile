package com.example.meowmba

import com.example.meowmba.core.agent.BasicChatUnavailable
import com.example.meowmba.core.agent.LocalMemoryAdmission
import com.example.meowmba.core.agent.LocalMemoryFailureKind
import com.example.meowmba.core.agent.LocalMemoryRecovery
import com.example.meowmba.core.agent.LocalMemoryRecoveryFailed
import com.example.meowmba.core.agent.LocalNativeModelPool
import com.example.meowmba.core.agent.RecoveryNotice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LocalMemoryRecoveryTest {
    private sealed class Event {
        data class Text(val value: String) : Event()
        data class Complete(val value: String = "") : Event()
        data class Status(val value: RecoveryNotice) : Event()
    }

    private fun recover(
        primary: () -> Flow<Event>,
        release: suspend () -> Unit = {},
        admission: suspend () -> Unit = {},
        notice: (RecoveryNotice) -> Event = { Event.Status(it) },
        canReplay: () -> Boolean = { true },
    ) = LocalMemoryRecovery.stream(primary, {
        when (it) {
            is Event.Text -> it.value.isNotEmpty()
            is Event.Complete -> true
            is Event.Status -> false
        }
    }, notice, release, admission, canReplay)

    /** withContext may add a recovered exception copy. Accept only that
     * coroutine shape: unchanged class/message, boundary frame and a cause
     * chain ending at the exact injected failure, never an arbitrary wrapper. */
    private fun assertSameFailureThroughCoroutineRecovery(expected: Throwable, actual: Throwable?) {
        var cursor = checkNotNull(actual)
        val seen = java.util.IdentityHashMap<Throwable, Boolean>()
        while (cursor !== expected) {
            assertTrue("Recovered failure cause chain contains a cycle", seen.put(cursor, true) == null)
            assertEquals("Recovery changed the failure class", expected.javaClass, cursor.javaClass)
            assertEquals("Recovery changed the failure message", expected.message, cursor.message)
            assertTrue("Unexpected exception wrapper instead of coroutine recovery",
                cursor.stackTrace.any { it.className == "_COROUTINE._BOUNDARY" })
            cursor = cursor.cause ?: throw AssertionError("Recovered failure lost the original instance")
        }
        assertSame(expected, cursor)
    }

    @Test fun guardRefusalAndAllocationFailureAreDifferentTypedRecoveryCauses() = runTest {
        val mib = 1024L * 1024
        for ((failure, expected) in listOf(
            BasicChatUnavailable(BasicChatUnavailable.Reason.MEMORY, "guard sample") to LocalMemoryFailureKind.ADMISSION,
            LocalMemoryAdmission("Vision", 2305 * mib, 4096 * mib) to LocalMemoryFailureKind.ADMISSION,
            OutOfMemoryError("synthetic native allocation failure") to LocalMemoryFailureKind.ALLOCATION,
        )) {
            var attempts = 0
            var releases = 0
            var admissions = 0
            val output = recover({ flow {
                if (++attempts == 1) throw failure
                emit(Event.Complete("actual second-attempt output"))
            } }, { releases++ }, { admissions++ }).toList()
            assertEquals(2, attempts)
            assertEquals(1, releases)
            assertEquals(1, admissions)
            val notices = output.filterIsInstance<Event.Status>().map { it.value }
            assertEquals(listOf(RecoveryNotice.Stage.RELEASED, RecoveryNotice.Stage.RETRYING), notices.map { it.stage })
            assertTrue(notices.all { it.kind == expected })
            assertEquals(Event.Complete("actual second-attempt output"), output.last())
            assertEquals(1, output.count { it is Event.Complete })
        }
    }

    @Test fun factoryAllocationFailureIsAlsoRecoveredBeforeAnyOutput() = runTest {
        var factories = 0
        var releases = 0
        val output = recover({
            if (++factories == 1) throw OutOfMemoryError("synthetic factory failure")
            flowOf(Event.Complete("answer"))
        }, { releases++ }).toList()
        assertEquals(2, factories)
        assertEquals(1, releases)
        assertEquals(Event.Complete("answer"), output.last())
    }

    @Test fun nativeAcknowledgementAndConfirmedReleaseBothPrecedeRetry() = runTest {
        val nativeEntered = CompletableDeferred<Unit>()
        val nativeAcknowledgement = CompletableDeferred<Unit>()
        val releaseEntered = CompletableDeferred<Unit>()
        val releaseAcknowledgement = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        var attempts = 0
        val job = launch {
            recover({ flow {
                if (++attempts == 1) {
                    try {
                        nativeEntered.complete(Unit)
                        throw OutOfMemoryError("synthetic native call")
                    } finally {
                        withContext(NonCancellable) {
                            nativeAcknowledgement.await()
                            events += "native.ack"
                        }
                    }
                }
                events += "retry.open"
                emit(Event.Complete("answer"))
            } }, release = {
                events += "release.begin"
                releaseEntered.complete(Unit)
                releaseAcknowledgement.await()
                events += "release.ack"
            }, admission = { events += "admission" }).collect()
        }
        nativeEntered.await(); runCurrent()
        assertTrue(events.isEmpty())
        assertEquals(1, attempts)
        nativeAcknowledgement.complete(Unit)
        releaseEntered.await(); runCurrent()
        assertEquals(listOf("native.ack", "release.begin"), events)
        assertEquals(1, attempts)
        releaseAcknowledgement.complete(Unit)
        job.join()
        assertEquals(listOf("native.ack", "release.begin", "release.ack", "admission", "retry.open"), events)
        assertEquals(2, attempts)
    }

    @Test fun unsafeAdmissionAfterReleaseNeverStartsAnotherModel() = runTest {
        val mib = 1024L * 1024
        val first = OutOfMemoryError("synthetic allocation")
        val unsafe = LocalMemoryAdmission("Vision", 2305 * mib, 4096 * mib)
        var attempts = 0
        var releases = 0
        val output = mutableListOf<Event>()
        try {
            recover({ flow { attempts++; throw first } }, { releases++ }, { throw unsafe }).collect { output += it }
            fail("Unsafe admission must stop recovery")
        } catch (actual: LocalMemoryRecoveryFailed) {
            assertSame(first, actual.cause)
            assertSame(unsafe, actual.recoveryFailure)
            assertEquals(LocalMemoryFailureKind.ALLOCATION, actual.kind)
            assertEquals(LocalMemoryRecoveryFailed.StopReason.UNSAFE_ADMISSION, actual.stopReason)
            assertFalse(actual.retried)
            assertFalse(actual.afterOutput)
            assertTrue(actual.message!!.contains("2305 MiB"))
            assertTrue(actual.message!!.contains("4096 MiB"))
            assertTrue(actual.message!!.contains("No automatic retry"))
        }
        assertEquals(1, attempts)
        assertEquals(1, releases)
        assertEquals(listOf(RecoveryNotice.Stage.RELEASED), output.filterIsInstance<Event.Status>().map { it.value.stage })
    }

    @Test fun aNewThermalRefusalAfterMemoryCleanupDoesNotAuthorizeRetry() = runTest {
        val unsafe = BasicChatUnavailable(BasicChatUnavailable.Reason.TEMPERATURE, "thermal sample")
        var attempts = 0
        var releases = 0
        try {
            recover({ flow { attempts++; throw OutOfMemoryError("synthetic") } }, { releases++ }, { throw unsafe }).collect()
            fail("Temperature must be rechecked after cleanup")
        } catch (actual: LocalMemoryRecoveryFailed) {
            assertSame(unsafe, actual.recoveryFailure)
            assertEquals(LocalMemoryRecoveryFailed.StopReason.UNSAFE_ADMISSION, actual.stopReason)
            assertTrue(actual.message!!.contains("cool"))
            assertFalse(actual.retried)
        }
        assertEquals(1, attempts)
        assertEquals(1, releases)
    }

    @Test fun unconfirmedReleaseRetainsFailureAndBlocksAllReplacementWork() = runTest {
        val first = OutOfMemoryError("synthetic allocation")
        val cleanup = IllegalStateException("native close did not acknowledge")
        var attempts = 0
        var admissions = 0
        val output = mutableListOf<Event>()
        try {
            recover({ flow { attempts++; throw first } }, { throw cleanup }, { admissions++ }).collect { output += it }
            fail("A model must not open after failed destruction")
        } catch (actual: LocalMemoryRecoveryFailed) {
            assertSame(first, actual.cause)
            assertSameFailureThroughCoroutineRecovery(cleanup, actual.recoveryFailure)
            assertEquals(LocalMemoryRecoveryFailed.StopReason.CLEANUP_FAILED, actual.stopReason)
            assertFalse(actual.retried)
            assertTrue(actual.message!!.contains("release could not be confirmed"))
            assertTrue(actual.message!!.contains("Nothing else was loaded"))
        }
        assertEquals(1, attempts)
        assertEquals(0, admissions)
        assertTrue(output.isEmpty())
    }

    @Test fun unavailableInputContextStillAwaitsReleaseButSkipsAdmissionAndRetry() = runTest {
        val first = OutOfMemoryError("synthetic bounded-history snapshot failure")
        val releaseEntered = CompletableDeferred<Unit>()
        val releaseAcknowledgement = CompletableDeferred<Unit>()
        val terminal = CompletableDeferred<LocalMemoryRecoveryFailed>()
        val events = mutableListOf<String>()
        val output = mutableListOf<Event>()
        var attempts = 0
        var admissions = 0
        var replayChecks = 0
        val job = launch {
            try {
                recover({ flow { attempts++; throw first } }, release = {
                    events += "release.begin"
                    releaseEntered.complete(Unit)
                    releaseAcknowledgement.await()
                    events += "release.ack"
                }, admission = { admissions++ }, canReplay = {
                    replayChecks++
                    events += "input.check"
                    false
                }).collect { output += it }
                fail("A request without its original context must not replay")
            } catch (failure: LocalMemoryRecoveryFailed) { terminal.complete(failure) }
        }
        releaseEntered.await(); runCurrent()
        assertEquals(listOf("release.begin"), events)
        assertEquals(0, replayChecks)
        assertEquals(0, admissions)
        assertEquals(1, attempts)
        assertFalse(job.isCompleted)
        releaseAcknowledgement.complete(Unit)
        val failure = terminal.await()
        job.join()
        assertSame(first, failure.cause)
        assertEquals(LocalMemoryRecoveryFailed.StopReason.INPUT_CONTEXT_UNAVAILABLE, failure.stopReason)
        assertFalse(failure.retried)
        assertFalse(failure.afterOutput)
        assertTrue(failure.message!!.contains("context could not be preserved"))
        assertTrue(failure.message!!.contains("not automatically restarted"))
        assertEquals(listOf("release.begin", "release.ack", "input.check"), events)
        assertEquals(1, replayChecks)
        assertEquals(0, admissions)
        assertEquals(1, attempts)
        assertTrue(output.isEmpty())
    }

    @Test fun preservedInputContextAllowsOneNormallyAdmittedReplay() = runTest {
        var attempts = 0
        var releases = 0
        var admissions = 0
        var replayChecks = 0
        val events = mutableListOf<String>()
        val output = recover({ flow {
            if (++attempts == 1) throw OutOfMemoryError("synthetic first allocation")
            events += "retry"
            emit(Event.Complete("same request context"))
        } }, release = { releases++; events += "released" }, admission = {
            admissions++; events += "admitted"
        }, canReplay = { replayChecks++; events += "input.available"; true }).toList()
        assertEquals(listOf("released", "input.available", "admitted", "retry"), events)
        assertEquals(2, attempts)
        assertEquals(1, releases)
        assertEquals(1, admissions)
        assertEquals(1, replayChecks)
        assertEquals(Event.Complete("same request context"), output.last())
    }

    @Test fun unexpectedAdmissionFailureIsNotRelabeledAsMemoryPressure() = runTest {
        for (original in listOf(IllegalArgumentException("invalid admission configuration"), LinkageError("missing runtime"))) {
            var attempts = 0
            var releases = 0
            try {
                recover({ flow { attempts++; throw OutOfMemoryError("synthetic") } },
                    { releases++ }, { throw original }).collect()
                fail("Unexpected policy failure must retain its identity")
            } catch (actual: Throwable) { assertSame(original, actual) }
            assertEquals(1, attempts)
            assertEquals(1, releases)
        }
    }

    @Test fun secondMemoryFailureIsReleasedWithoutAThirdAttempt() = runTest {
        var attempts = 0
        var releases = 0
        var admissions = 0
        val output = mutableListOf<Event>()
        try {
            recover({ flow { attempts++; throw OutOfMemoryError("synthetic") } }, { releases++ }, { admissions++ }).collect { output += it }
            fail("Repeated memory failure must stop")
        } catch (actual: LocalMemoryRecoveryFailed) {
            assertEquals(LocalMemoryRecoveryFailed.StopReason.RETRY_EXHAUSTED, actual.stopReason)
            assertTrue(actual.retried)
            assertFalse(actual.afterOutput)
            assertTrue(actual.message!!.contains("after one retry"))
        }
        assertEquals(2, attempts)
        assertEquals(2, releases)
        assertEquals(1, admissions)
        assertEquals(2, output.size)
    }

    @Test fun publishedPartialOrTerminalOutputPreventsAnyRestart() = runTest {
        for (published in listOf(Event.Text("first visible output"), Event.Complete(""))) {
            var attempts = 0
            var releases = 0
            var admissions = 0
            val output = mutableListOf<Event>()
            try {
                recover({ flow { attempts++; emit(published); throw OutOfMemoryError("synthetic after output") } },
                    { releases++ }, { admissions++ }).collect { output += it }
                fail("Published output must never be duplicated")
            } catch (actual: LocalMemoryRecoveryFailed) {
                assertEquals(LocalMemoryRecoveryFailed.StopReason.AFTER_OUTPUT, actual.stopReason)
                assertTrue(actual.afterOutput)
                assertFalse(actual.retried)
            }
            assertEquals(listOf(published), output)
            assertEquals(1, attempts)
            assertEquals(1, releases)
            assertEquals(0, admissions)
        }
    }

    @Test fun emptyPartialDoesNotPretendAnAnswerHasStarted() = runTest {
        var attempts = 0
        val output = recover({ flow {
            if (++attempts == 1) {
                emit(Event.Text(""))
                throw BasicChatUnavailable(BasicChatUnavailable.Reason.MEMORY, "guard")
            }
            emit(Event.Complete("answer"))
        } }).toList()
        assertEquals(2, attempts)
        assertEquals(1, output.count { it is Event.Complete })
        assertEquals(Event.Complete("answer"), output.last())
    }

    @Test fun secondAttemptPartialIsNotDuplicatedWhenItRunsOutOfMemory() = runTest {
        var attempts = 0
        var releases = 0
        val output = mutableListOf<Event>()
        try {
            recover({ flow {
                if (++attempts == 2) emit(Event.Text("only visible prefix"))
                throw OutOfMemoryError("synthetic")
            } }, { releases++ }).collect { output += it }
            fail("A second failure must stop")
        } catch (actual: LocalMemoryRecoveryFailed) {
            assertEquals(LocalMemoryRecoveryFailed.StopReason.AFTER_OUTPUT, actual.stopReason)
            assertTrue(actual.retried)
            assertTrue(actual.afterOutput)
        }
        assertEquals(2, attempts)
        assertEquals(2, releases)
        assertEquals(listOf(Event.Text("only visible prefix")), output.filterIsInstance<Event.Text>())
    }

    @Test fun cancellationDuringCleanupStillWaitsForReleaseButNeverRetries() = runTest {
        val releaseEntered = CompletableDeferred<Unit>()
        val acknowledge = CompletableDeferred<Unit>()
        var attempts = 0
        var releases = 0
        var releaseFinished = false
        var admissions = 0
        val output = mutableListOf<Event>()
        val job = launch {
            recover({ flow { attempts++; throw OutOfMemoryError("synthetic") } }, {
                releases++
                releaseEntered.complete(Unit)
                acknowledge.await()
                releaseFinished = true
            }, { admissions++ }).collect { output += it }
        }
        releaseEntered.await()
        job.cancel(); runCurrent()
        assertFalse(job.isCompleted)
        assertFalse(releaseFinished)
        acknowledge.complete(Unit)
        job.join()
        assertTrue(releaseFinished)
        assertEquals(1, attempts)
        assertEquals(1, releases)
        assertEquals(0, admissions)
        assertTrue(output.isEmpty())
    }

    @Test fun cancellationAfterNewAdmissionCannotStartTheSecondAttempt() = runTest {
        var attempts = 0
        var releases = 0
        val output = mutableListOf<Event>()
        val job = launch {
            recover({ flow { attempts++; throw OutOfMemoryError("synthetic") } }, { releases++ }, {
                currentCoroutineContext()[Job]!!.cancel()
            }).collect { output += it }
        }
        job.join()
        assertEquals(1, attempts)
        assertEquals(1, releases)
        assertEquals(listOf(RecoveryNotice.Stage.RELEASED), output.filterIsInstance<Event.Status>().map { it.value.stage })
    }

    @Test fun cancellationAndNonMemoryUpstreamFailuresKeepTheirIdentity() = runTest {
        for (original in listOf(
            CancellationException("Stop"),
            BasicChatUnavailable(BasicChatUnavailable.Reason.TEMPERATURE, "cool first"),
            IllegalStateException("message says out of memory but has no typed proof"),
            LinkageError("missing runtime"),
        )) {
            var attempts = 0
            var releases = 0
            try {
                recover({ flow { attempts++; throw original } }, { releases++ }).collect()
                fail("Expected original failure")
            } catch (actual: Throwable) { assertSame(original, actual) }
            assertEquals(1, attempts)
            assertEquals(0, releases)
        }
    }

    @Test fun collectorAllocationOrOtherFailureNeverBecomesARecoveryRequest() = runTest {
        for (original in listOf(
            OutOfMemoryError("synthetic downstream allocation"),
            BasicChatUnavailable(BasicChatUnavailable.Reason.MEMORY, "downstream typed failure"),
            IllegalStateException("persistence failed"),
            CancellationException("collector stopped"),
        )) {
            var attempts = 0
            var releases = 0
            try {
                recover({ attempts++; flowOf(Event.Text("one prefix")) }, { releases++ }).collect { throw original }
                fail("Expected downstream failure")
            } catch (actual: Throwable) { assertSame(original, actual) }
            assertEquals(1, attempts)
            assertEquals(0, releases)
        }
    }

    @Test fun statusCollectorFailureOccursAfterCleanupAndNeverRetries() = runTest {
        val downstream = OutOfMemoryError("synthetic progress rendering failure")
        var attempts = 0
        var releases = 0
        var admissions = 0
        try {
            recover({ flow { attempts++; throw OutOfMemoryError("model allocation") } }, { releases++ }, { admissions++ })
                .collect { throw downstream }
            fail("Expected status collector failure")
        } catch (actual: Throwable) { assertSame(downstream, actual) }
        assertEquals(1, attempts)
        assertEquals(1, releases)
        assertEquals(0, admissions)
    }

    @Test fun allocatingNoticeFactoryCannotPreventTheReleaseAcknowledgement() = runTest {
        val noticeFailure = OutOfMemoryError("synthetic status construction failure")
        var attempts = 0
        var releases = 0
        try {
            recover({ flow { attempts++; throw OutOfMemoryError("model allocation") } }, { releases++ },
                notice = { throw noticeFailure }).collect()
            fail("Expected status factory failure")
        } catch (actual: Throwable) { assertSame(noticeFailure, actual) }
        assertEquals(1, attempts)
        assertEquals(1, releases)
    }

    @Test fun aNonMemorySecondFailureIsNotRetriedOrDisguised() = runTest {
        val unrelated = IllegalArgumentException("invalid second input")
        var attempts = 0
        var releases = 0
        try {
            recover({ flow {
                if (++attempts == 1) throw OutOfMemoryError("synthetic")
                throw unrelated
            } }, { releases++ }).collect()
            fail("Expected unrelated second failure")
        } catch (actual: Throwable) { assertSame(unrelated, actual) }
        assertEquals(2, attempts)
        assertEquals(1, releases)
    }

    @Test fun successfulFlowKeepsItsOwnOutputAndDoesNotReleaseIntentionalIdleCaches() = runTest {
        val existingStatus = Event.Status(RecoveryNotice(LocalMemoryFailureKind.ADMISSION, RecoveryNotice.Stage.RELEASED))
        val expected = listOf(existingStatus, Event.Text("answer"), Event.Complete("answer"))
        var attempts = 0
        var releases = 0
        var admissions = 0
        val actual = recover({ attempts++; flowOf(*expected.toTypedArray()) }, { releases++ }, { admissions++ }).toList()
        assertEquals(expected, actual)
        assertEquals(1, attempts)
        assertEquals(0, releases)
        assertEquals(0, admissions)
    }

    @Test fun fiftyRecoveryCyclesKeepOneIntentionalResidentAndResetRetryBudgetPerCollection() = runTest {
        val pool = LocalNativeModelPool()
        var live = 0
        var peakLive = 0
        var opens = 0
        var closes = 0
        var attempts = 0
        var admissions = 0
        class Engine : AutoCloseable {
            var ready = false
            var failed = false
            private var closed = false
            init { opens++; live++; peakLive = maxOf(peakLive, live) }
            override fun close() {
                check(!closed)
                closed = true
                closes++; live--
            }
        }
        // Recollect this same cold Flow, rather than allocating a new recovery
        // coordinator for every request. Its two-attempt state must be local.
        val stream = recover({ flow {
            pool.withModel("model", create = { Engine() }, canReuse = { it.ready && !it.failed }) { engine ->
                if (++attempts % 2 == 1) {
                    engine.failed = true
                    throw OutOfMemoryError("synthetic bounded-cycle failure")
                }
                engine.ready = true
                emit(Event.Complete("real fixture result"))
            }
        } }, release = { pool.releaseWhenIdle(); Unit }, admission = {
            admissions++
            assertEquals(0, live)
        })
        repeat(50) { cycle ->
            val output = stream.toList()
            assertEquals(2 * (cycle + 1), attempts)
            assertEquals(1, output.count { it is Event.Complete })
            assertEquals(1, live) // Successful engines intentionally remain reusable.
            assertFalse(pool.isBusy)
        }
        assertEquals(50, admissions)
        assertEquals(1, peakLive)
        assertEquals(51, opens)
        assertEquals(50, closes)
        assertTrue(pool.releaseWhenIdle())
        assertEquals(0, live)
        assertEquals(opens, closes)
    }
}
