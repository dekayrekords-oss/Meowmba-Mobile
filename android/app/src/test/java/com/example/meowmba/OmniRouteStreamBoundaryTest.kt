package com.example.meowmba

import com.example.meowmba.core.agent.ModelProvider
import com.example.meowmba.core.agent.ModelResponse
import com.example.meowmba.core.agent.OmniRoute
import com.example.meowmba.core.agent.StreamParsers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.io.IOException

/** Stream boundaries must not turn an empty protocol marker into a winning answer. */
@OptIn(ExperimentalCoroutinesApi::class)
class OmniRouteStreamBoundaryTest {
    @Test fun appProgressDoesNotCountAsTextOrWinBeforeRealAnswer() = runTest {
        val status = ModelResponse.Progress("Releasing local model memory")
        lateinit var route: OmniRoute
        val primary = ScriptedProvider(source = { flow {
            emit(status)
            assertEquals(null, route.lastRoute.value)
            emit(ModelResponse.Partial("Four"))
            emit(ModelResponse.Complete("Four"))
        } })
        val backup = ScriptedProvider()
        route = router(primary, backup)
        val output = route.generateStreaming("hello").toList()
        assertEquals(listOf(status, ModelResponse.Partial("Four"), ModelResponse.Complete("Four")), output)
        assertEquals("Four", output.filterIsInstance<ModelResponse.Partial>().joinToString("") { it.text })
        assertEquals("Primary", route.lastRoute.value)
        assertEquals(0, backup.calls)
    }

    @Test fun appProgressThenErrorDoesNotStartAnotherProvider() = runTest {
        val output = listOf(ModelResponse.Progress("Retrying once"), ModelResponse.Error("Memory admission still refused"))
        val primary = ScriptedProvider(source = { flow { output.forEach { emit(it) } } })
        val backup = ScriptedProvider()
        assertEquals(output, router(primary, backup).generateStreaming("hello").toList())
        assertEquals(0, backup.calls)
    }

    @Test fun appProgressOnlyEofIsAnErrorWithoutFallbackOrAnswer() = runTest {
        val status = ModelResponse.Progress("Releasing local model memory")
        val primary = ScriptedProvider(source = { flow { emit(status) } })
        val backup = ScriptedProvider()
        val route = router(primary, backup)
        val result = route.generateStreaming("hello").toList()
        assertEquals(status, result.first())
        assertTrue(result.last() is ModelResponse.Error)
        assertEquals(2, result.size)
        assertEquals(null, route.lastRoute.value)
        assertEquals(0, backup.calls)
    }

    @Test fun appProgressCannotResetTextDeadlineOrStartFallback() = runTest {
        var cancelled = false
        val primary = ScriptedProvider(source = { flow {
            try { while (true) { emit(ModelResponse.Progress("Preparing")); delay(10) } }
            finally { cancelled = true }
        } })
        val backup = ScriptedProvider()
        val result = router(primary, backup).generateStreaming("hello").toList()
        assertTrue(result.last() is ModelResponse.Error)
        assertTrue(result.none { it is ModelResponse.Partial || it is ModelResponse.Complete })
        assertEquals(50L, testScheduler.currentTime)
        assertTrue(cancelled)
        assertEquals(0, backup.calls)
    }

    @Test fun appProgressThenBlankCompletionDoesNotClaimSuccessOrFallback() = runTest {
        val primary = ScriptedProvider(source = { flow {
            emit(ModelResponse.Progress("Preparing")); emit(ModelResponse.Complete(""))
        } })
        val backup = ScriptedProvider()
        val result = router(primary, backup).generateStreaming("hello").toList()
        assertTrue(result.last() is ModelResponse.Error)
        assertTrue(result.none { it is ModelResponse.Complete })
        assertEquals(0, backup.calls)
    }

    @Test fun appProgressThenExceptionDoesNotStartAnotherProvider() = runTest {
        val primary = ScriptedProvider(source = { flow {
            emit(ModelResponse.Progress("Preparing")); throw IOException("fixture release failed")
        } })
        val backup = ScriptedProvider()
        val result = router(primary, backup).generateStreaming("hello").toList()
        assertTrue(result.last() is ModelResponse.Error)
        assertTrue((result.last() as ModelResponse.Error).message.contains("fixture release failed"))
        assertEquals(0, backup.calls)
    }

    @Test fun unexpectedOneShotProgressDoesNotWinOrStartAnotherProvider() = runTest {
        val status = ModelResponse.Progress("Preparing")
        val primary = ScriptedProvider(status)
        val backup = ScriptedProvider()
        val route = router(primary, backup)
        assertEquals(status, route.generate("hello"))
        assertEquals(null, route.lastRoute.value)
        assertEquals(0, backup.calls)
    }

    @Test fun progressCollectorFailureIsNotRewrittenOrRetried() = runTest {
        for (expected in listOf(
            IOException("fixture consumer failure"),
            OutOfMemoryError("fixture consumer allocation failure"),
            AssertionError("fixture consumer fatal error"),
            CancellationException("fixture consumer cancellation"),
        )) {
            val primary = ScriptedProvider(source = { flow { emit(ModelResponse.Progress("Preparing")) } })
            val backup = ScriptedProvider()
            var deliveries = 0
            val actual = runCatching {
                router(primary, backup).generateStreaming("hello").collect {
                    deliveries++
                    throw expected
                }
            }.exceptionOrNull()
            // Coroutine stack-trace recovery may copy a copyable exception at
            // a scope boundary. Preserve its exact type/message AND original
            // cause identity; a rewritten error or another emission still fails.
            assertEquals("Unexpected propagated failure: $actual", expected.javaClass, actual?.javaClass)
            assertEquals(expected.message, actual?.message)
            assertTrue("Lost original failure: $actual; cause=${actual?.cause}",
                generateSequence(actual) { it.cause }.take(16).any { it === expected })
            assertEquals(1, deliveries)
            assertEquals(0, backup.calls)
        }
    }

    @Test fun deadlineCancellationOfStatusCollectorCannotEmitAnotherItemOrFallback() = runTest {
        val primary = ScriptedProvider(source = { flow { emit(ModelResponse.Progress("Preparing")); awaitCancellation() } })
        val backup = ScriptedProvider()
        var deliveries = 0
        val failure = runCatching {
            router(primary, backup).generateStreaming("hello").collect {
                deliveries++
                delay(100)
            }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(1, deliveries)
        assertEquals(0, backup.calls)
    }

    @Test fun cancellationAfterProgressDoesNotStartAnotherProvider() = runTest {
        val entered = CompletableDeferred<Unit>()
        val primary = ScriptedProvider(source = { flow {
            emit(ModelResponse.Progress("Preparing")); entered.complete(Unit); awaitCancellation()
        } })
        val backup = ScriptedProvider()
        val request = async { router(primary, backup).generateStreaming("hello").toList() }
        entered.await(); request.cancelAndJoin()
        assertTrue(request.isCancelled)
        assertEquals(0, backup.calls)
    }

    private class ScriptedProvider(
        private val response: ModelResponse = ModelResponse.Complete("answer"),
        private val source: () -> Flow<ModelResponse> = { flow { emit(response) } },
    ) : ModelProvider {
        override val name = "fixture"
        var calls = 0
        override suspend fun generate(prompt: String): ModelResponse { calls++; return response }
        override fun generateStreaming(prompt: String): Flow<ModelResponse> = flow {
            calls++
            source().collect { emit(it) }
        }
    }

    private fun router(primary: ModelProvider, backup: ModelProvider, timeout: Long = 50) = OmniRoute(
        routes = listOf(
            OmniRoute.Route("primary", "Primary", primary, setOf(OmniRoute.RouteTag.CHAT), 0),
            OmniRoute.Route("backup", "Backup", backup, setOf(OmniRoute.RouteTag.CHAT), 1),
        ), log = {}, firstTokenTimeoutMs = timeout,
    )

    @Test fun doneOnlyFallsBackInsteadOfClaimingSuccess() = runTest {
        val empty = ScriptedProvider(source = { flow { emit(StreamParsers.parseOpenAISseLine("data: [DONE]")!!) } })
        val backup = ScriptedProvider()
        val router = router(empty, backup)
        assertEquals(listOf(ModelResponse.Complete("answer")), router.generateStreaming("hello").toList())
        assertEquals(1, empty.calls)
        assertEquals(1, backup.calls)
        assertEquals("Backup", router.lastRoute.value)
    }

    @Test fun emptyPartialDoesNotDiscardLaterValidAnswer() = runTest {
        val primary = ScriptedProvider(source = { flow {
            emit(ModelResponse.Partial(""))
            emit(ModelResponse.Complete("valid final answer"))
        } })
        val backup = ScriptedProvider()
        assertEquals(listOf(ModelResponse.Complete("valid final answer")), router(primary, backup).generateStreaming("hello").toList())
        assertEquals(0, backup.calls)
    }

    @Test fun whitespaceOnlyStreamFallsBackWithoutDisplayingIt() = runTest {
        val primary = ScriptedProvider(source = { flow {
            emit(ModelResponse.Partial(" \n"))
            emit(ModelResponse.Complete("\t"))
        } })
        val backup = ScriptedProvider()
        assertEquals(listOf(ModelResponse.Complete("answer")), router(primary, backup).generateStreaming("hello").toList())
        assertEquals(1, backup.calls)
    }

    @Test fun meaningfulAnswerRetainsItsLeadingFormatting() = runTest {
        val primary = ScriptedProvider(source = { flow {
            emit(ModelResponse.Partial("\n  "))
            emit(ModelResponse.Partial("code"))
            emit(ModelResponse.Complete(""))
        } })
        val backup = ScriptedProvider()
        assertEquals(listOf(ModelResponse.Partial("\n  code"), ModelResponse.Complete("")),
            router(primary, backup).generateStreaming("hello").toList())
        assertEquals(0, backup.calls)
    }

    @Test fun emptyHeartbeatsDoNotRestartFirstTextDeadline() = runTest {
        var cancelled = false
        val primary = ScriptedProvider(source = { flow {
            try { while (true) { emit(ModelResponse.Partial("")); delay(10) } }
            finally { cancelled = true }
        } })
        val backup = ScriptedProvider()
        assertEquals(listOf(ModelResponse.Complete("answer")), router(primary, backup).generateStreaming("hello").toList())
        assertEquals(50L, testScheduler.currentTime)
        assertTrue(cancelled)
        assertEquals(1, backup.calls)
    }

    @Test fun unboundedWhitespaceCannotAccumulateBeforeAnAnswer() = runTest {
        val primary = ScriptedProvider(source = { flow { emit(ModelResponse.Partial(" ".repeat(10_000))) } })
        val backup = ScriptedProvider()
        assertEquals(listOf(ModelResponse.Complete("answer")), router(primary, backup).generateStreaming("hello").toList())
        assertEquals(1, backup.calls)
    }

    @Test fun finalOnlyAnswerTerminatesEvenIfProviderBodyStaysOpen() = runTest {
        var cancelled = false
        val primary = ScriptedProvider(source = { flow {
            try { emit(ModelResponse.Complete("final only")); awaitCancellation() }
            finally { cancelled = true }
        } })
        val backup = ScriptedProvider()
        val results = withTimeout(100) { router(primary, backup).generateStreaming("hello").toList() }
        assertEquals(listOf(ModelResponse.Complete("final only")), results)
        assertTrue(cancelled)
        assertEquals(0, backup.calls)
    }

    @Test fun emptyDoneAfterDeliveredTextCompletesWithoutFallback() = runTest {
        var cancelled = false
        val primary = ScriptedProvider(source = { flow {
            try { emit(ModelResponse.Partial("answer")); emit(ModelResponse.Complete("")); awaitCancellation() }
            finally { cancelled = true }
        } })
        val backup = ScriptedProvider()
        val results = withTimeout(100) { router(primary, backup).generateStreaming("hello").toList() }
        assertEquals(listOf(ModelResponse.Partial("answer"), ModelResponse.Complete("")), results)
        assertTrue(cancelled)
        assertEquals(0, backup.calls)
    }

    @Test fun errorAfterDeliveredTextIsTerminalWithoutFallbackOrLateText() = runTest {
        val primary = ScriptedProvider(source = { flow {
            emit(ModelResponse.Partial("answer"))
            emit(ModelResponse.Error("connection lost"))
            emit(ModelResponse.Complete("late replacement"))
        } })
        val backup = ScriptedProvider()
        assertEquals(listOf(ModelResponse.Partial("answer"), ModelResponse.Error("connection lost")),
            router(primary, backup).generateStreaming("hello").toList())
        assertEquals(0, backup.calls)
    }

    @Test fun exceptionAfterDeliveredTextReportsFailureWithoutFallback() = runTest {
        val primary = ScriptedProvider(source = { flow {
            emit(ModelResponse.Partial("answer"))
            throw IOException("fixture disconnected")
        } })
        val backup = ScriptedProvider()
        val results = router(primary, backup).generateStreaming("hello").toList()
        assertEquals(ModelResponse.Partial("answer"), results.first())
        assertTrue(results.last() is ModelResponse.Error)
        assertTrue((results.last() as ModelResponse.Error).message.contains("fixture disconnected"))
        assertEquals(2, results.size)
        assertEquals(0, backup.calls)
    }

    @Test fun prematureEofAfterTextIsAnErrorWithoutFallback() = runTest {
        val primary = ScriptedProvider(source = { flow { emit(ModelResponse.Partial("unfinished")) } })
        val backup = ScriptedProvider()
        val results = router(primary, backup).generateStreaming("hello").toList()
        assertEquals(ModelResponse.Partial("unfinished"), results.first())
        assertTrue(results.last() is ModelResponse.Error)
        assertEquals(0, backup.calls)
    }

    @Test fun emptyEofFallsBack() = runTest {
        val primary = ScriptedProvider(source = { flow { } })
        val backup = ScriptedProvider()
        assertEquals(listOf(ModelResponse.Complete("answer")), router(primary, backup).generateStreaming("hello").toList())
        assertEquals(1, backup.calls)
    }

    @Test fun cancellationWhileWaitingNeverStartsBackup() = runTest {
        val entered = CompletableDeferred<Unit>()
        val primary = ScriptedProvider(source = { flow { entered.complete(Unit); awaitCancellation() } })
        val backup = ScriptedProvider()
        val request = async { router(primary, backup).generateStreaming("hello").toList() }
        entered.await()
        request.cancelAndJoin()
        assertTrue(request.isCancelled)
        assertEquals(0, backup.calls)
    }

    @Test fun blankOneShotResponsesFallBack() = runTest {
        for (response in listOf(ModelResponse.Complete(""), ModelResponse.Complete(" \n"), ModelResponse.Partial(""))) {
            val primary = ScriptedProvider(response)
            val backup = ScriptedProvider()
            assertEquals(ModelResponse.Complete("answer"), router(primary, backup).generate("hello"))
            assertEquals(1, backup.calls)
        }
    }

    @Test fun closeOwnsOnlyExplicitRemoteClientsAndIsIdempotent() {
        var ownedCloses = 0
        var borrowedCloses = 0
        val owned = Closeable { ownedCloses++ }
        val borrowed = object : ModelProvider, Closeable {
            override val name = "Borrowed local"
            override suspend fun generate(prompt: String) = ModelResponse.Complete("local")
            override fun generateStreaming(prompt: String) = flow { emit(ModelResponse.Complete("local")) }
            override fun close() { borrowedCloses++ }
        }
        val router = OmniRoute(listOf(OmniRoute.Route("local", "Local", borrowed, emptySet())),
            log = {}, ownedRemoteClients = listOf(owned, owned))
        router.close()
        router.close()
        assertEquals(1, ownedCloses)
        assertEquals(0, borrowedCloses)
    }

    @Test fun failedClientCloseDoesNotLeakTheOtherOwnedClients() {
        var subsequentCloses = 0
        val router = OmniRoute(emptyList(), log = {}, ownedRemoteClients = listOf(
            Closeable { throw IOException("fixture") }, Closeable { subsequentCloses++ }))
        router.close()
        assertEquals(1, subsequentCloses)
    }

    @Test fun closedRouterRejectsBothRequestPathsWithoutCallingAProvider() = runTest {
        val primary = ScriptedProvider()
        val backup = ScriptedProvider()
        val router = router(primary, backup)
        router.close()
        assertTrue(runCatching { router.generate("hello") }.exceptionOrNull() is CancellationException)
        assertTrue(runCatching { router.generateStreaming("hello").toList() }.exceptionOrNull() is CancellationException)
        assertEquals(0, primary.calls)
        assertEquals(0, backup.calls)
    }

    @Test fun retiredRouterCannotFallBackFromAnInflightResponse() = runTest {
        lateinit var router: OmniRoute
        val primary = ScriptedProvider(source = { flow {
            router.close()
            emit(ModelResponse.Error("retired route"))
        } })
        val backup = ScriptedProvider()
        router = router(primary, backup)
        assertTrue(runCatching { router.generateStreaming("hello").toList() }.exceptionOrNull() is CancellationException)
        assertEquals(0, backup.calls)
        assertFalse(router.lastRoute.value == "Backup")
    }
}
