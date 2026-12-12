package com.example.meowmba

import com.example.meowmba.core.agent.Lfm3RetainedHistory
import com.example.meowmba.core.agent.LocalNativeModelPool
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class Lfm3RetainedHistoryTest {
    @Test fun nativeCloseAndReloadPreserveTheSameBoundedConversation() = runBlocking {
        val history = Lfm3RetainedHistory()
        val pool = LocalNativeModelPool()
        var opens = 0
        var closes = 0
        fun open() = AutoCloseable { closes++ }.also { opens++ }
        pool.withModel("text", ::open) {
            val turn = history.begin("model", "conversation", 1800)
            assertTrue(turn.messages.isEmpty())
            assertTrue(history.complete(turn, "My codename is PEAR", "Understood"))
        }
        assertTrue(pool.releaseWhenIdle())
        pool.withModel("text", ::open) {
            val next = history.begin("model", "conversation", 1800)
            assertEquals(listOf("My codename is PEAR", "Understood"), next.messages.map { it.second })
            assertTrue(history.complete(next, "What is my codename?", "PEAR"))
        }
        assertTrue(pool.releaseWhenIdle())
        assertEquals(2, opens)
        assertEquals(2, closes)
        Unit
    }

    @Test fun scopeChangesAndNewerTurnsFenceStaleCompletion() {
        val history = Lfm3RetainedHistory()
        val old = history.begin("model", "old", 1800)
        assertTrue(history.complete(old, "secret old scope", "OK"))
        val current = history.begin("model", "new", 1800)
        assertTrue(current.messages.isEmpty())
        assertFalse(history.complete(old, "stale", "must not persist"))
        val newer = history.begin("model", "new", 1800)
        assertFalse(history.complete(current, "also stale", "must not persist"))
        assertTrue(history.complete(newer, "fresh", "answer"))
        assertEquals(listOf("fresh", "answer"), history.begin("model", "new", 1800).messages.map { it.second })
    }

    @Test fun anotherSuccessfulConversationCannotEraseOrReadCompletedContext() {
        val history = Lfm3RetainedHistory()
        val first = history.begin("model", "A", 512)
        assertTrue(history.complete(first, "Remember VELVETPINE", "OK"))
        val other = history.begin("model", "B", 512)
        assertTrue(other.messages.isEmpty())
        assertTrue(history.complete(other, "Remember BLUEBIRD", "OK"))
        assertEquals(listOf("Remember VELVETPINE", "OK"), history.begin("model", "A", 512).messages.map { it.second })
        assertEquals(listOf("Remember BLUEBIRD", "OK"), history.begin("model", "B", 512).messages.map { it.second })
    }

    @Test fun refusedOtherScopePreservesCompletedContextWithoutAddingAReply() {
        val history = Lfm3RetainedHistory()
        val first = history.begin("model", "A", 512)
        assertTrue(history.complete(first, "Remember VELVETPINE", "OK"))
        val refused = history.begin("model", "B", 512)
        assertTrue(refused.messages.isEmpty())
        // Admission can refuse after begin: no complete call is made.
        val resumed = history.begin("model", "A", 512)
        assertEquals(listOf("Remember VELVETPINE", "OK"), resumed.messages.map { it.second })
        assertFalse(history.complete(refused, "late refused request", "must not persist"))
        assertFalse(history.restoreIfEmpty(refused, listOf("user" to "wrong", "assistant" to "wrong")))
        assertTrue(history.begin("model", "B", 512).messages.isEmpty())
    }

    @Test fun cancelledSameScopeDoesNotCommitAndCannotPublishAfterRetry() {
        val history = Lfm3RetainedHistory()
        val completed = history.begin("model", "A", 512)
        assertTrue(history.complete(completed, "Stored question", "Stored answer"))
        val cancelled = history.begin("model", "A", 512)
        // Cancellation leaves the completed window untouched.
        val retry = history.begin("model", "A", 512)
        assertEquals(listOf("Stored question", "Stored answer"), retry.messages.map { it.second })
        assertFalse(history.complete(cancelled, "cancelled question", "late answer"))
        assertFalse(history.restoreIfEmpty(cancelled, emptyList()))
        assertTrue(history.complete(retry, "Retry question", "Retry answer"))
        assertEquals(listOf("Stored question", "Stored answer", "Retry question", "Retry answer"),
            history.begin("model", "A", 512).messages.map { it.second })
    }

    @Test fun concurrentLaterBeginFencesEarlierCompletionWithoutErasingItsHistory() {
        val history = Lfm3RetainedHistory()
        val completed = history.begin("model", "A", 512)
        assertTrue(history.complete(completed, "Stored A", "Answer A"))
        val began = CountDownLatch(1)
        val otherBegan = CountDownLatch(1)
        val accepted = AtomicReference<Boolean>()
        val failure = AtomicReference<Throwable>()
        val worker = Thread {
            try {
                val old = history.begin("model", "A", 512)
                began.countDown()
                check(otherBegan.await(2, TimeUnit.SECONDS)) { "Other turn did not begin" }
                accepted.set(history.complete(old, "Stale concurrent A", "must not persist"))
            } catch (error: Throwable) { failure.set(error) }
        }
        worker.start()
        try {
            assertTrue("Earlier turn did not begin", began.await(2, TimeUnit.SECONDS))
            val other = history.begin("model", "B", 512)
            assertTrue(other.messages.isEmpty())
            assertTrue(history.complete(other, "Stored B", "Answer B"))
        } finally { otherBegan.countDown(); worker.join(2_000) }
        assertFalse("Synthetic worker did not exit", worker.isAlive)
        assertNull(failure.get())
        assertEquals(false, accepted.get())
        assertEquals(listOf("Stored A", "Answer A"), history.begin("model", "A", 512).messages.map { it.second })
        assertEquals(listOf("Stored B", "Answer B"), history.begin("model", "B", 512).messages.map { it.second })
    }

    @Test fun sameProfileConversationsShareOneTotalLruBoundAndAccessRefreshesIt() {
        val history = Lfm3RetainedHistory()
        for (scope in listOf("A", "B")) {
            val turn = history.begin("model", scope, 512)
            assertTrue(history.complete(turn, "Question $scope", "Answer $scope"))
        }
        assertEquals(2, history.begin("model", "A", 512).messages.size) // B becomes oldest.
        val third = history.begin("model", "C", 512)
        assertTrue(history.complete(third, "Question C", "Answer C"))
        assertEquals(listOf("Question A", "Answer A"), history.begin("model", "A", 512).messages.map { it.second })
        assertTrue(history.begin("model", "B", 512).messages.isEmpty())
    }

    @Test fun structuralKeysIsolateProfilesWithoutDelimiterCollisions() {
        val history = Lfm3RetainedHistory()
        val first = history.begin("model:scope", "name", 512)
        assertTrue(history.complete(first, "Only first key", "First answer"))
        val second = history.begin("model", "scope:name", 512)
        assertTrue(second.messages.isEmpty())
        assertTrue(history.complete(second, "Only second key", "Second answer"))
        assertEquals(listOf("Only first key", "First answer"), history.begin("model:scope", "name", 512).messages.map { it.second })
        assertEquals(listOf("Only second key", "Second answer"), history.begin("model", "scope:name", 512).messages.map { it.second })
    }

    @Test fun byteLimitReplacementFencesPreviousTurnWithoutAffectingOtherScope() {
        val history = Lfm3RetainedHistory()
        val old = history.begin("model", "A", 1800)
        assertTrue(history.complete(old, "Old larger window", "Answer"))
        val other = history.begin("model", "B", 512)
        assertTrue(history.complete(other, "Other scope", "Answer B"))
        val smaller = history.begin("model", "A", 512)
        assertTrue(smaller.messages.isEmpty())
        assertFalse(history.complete(old, "stale old limit", "must not persist"))
        assertTrue(history.complete(smaller, "New small window", "Answer A"))
        assertEquals(listOf("Other scope", "Answer B"), history.begin("model", "B", 512).messages.map { it.second })
    }

    @Test fun restoreIsScopeSpecificAndCannotOverwriteAnotherCompletedConversation() {
        val history = Lfm3RetainedHistory()
        val first = history.begin("model", "A", 512)
        val captured = listOf("user" to "Remember A", "assistant" to "Answer A")
        assertTrue(history.restoreIfEmpty(first, captured))
        val other = history.begin("model", "B", 512)
        assertTrue(history.complete(other, "Remember B", "Answer B"))
        assertFalse(history.restoreIfEmpty(first, listOf("user" to "stale", "assistant" to "wrong")))
        val resumed = history.begin("model", "A", 512)
        assertEquals(captured, resumed.messages)
        assertTrue(history.restoreIfEmpty(resumed, listOf("user" to "replacement", "assistant" to "wrong")))
        assertEquals(captured, history.begin("model", "A", 512).messages)
        assertEquals(listOf("Remember B", "Answer B"), history.begin("model", "B", 512).messages.map { it.second })
    }

    @Test fun boundsKeepTwoExchangesAndCapUtf8Bytes() {
        val history = Lfm3RetainedHistory()
        repeat(3) {
            val turn = history.begin("model", "scope", 512)
            assertTrue(history.complete(turn, "question$it", "answer$it"))
        }
        val latest = history.begin("model", "scope", 512)
        assertEquals(listOf("question1", "answer1", "question2", "answer2"), latest.messages.map { it.second })
        assertTrue(history.complete(latest, "猫".repeat(180), "OK"))
        assertTrue(history.begin("model", "scope", 512).messages.isEmpty())
    }

    @Test fun bothRetainedScopesKeepTheirOwnUtf8LimitAndWholeExchanges() {
        val history = Lfm3RetainedHistory()
        for (scope in listOf("A", "B")) repeat(2) {
            val turn = history.begin("model", scope, 512)
            assertTrue(history.complete(turn, "猫".repeat(84), "猫a")) // 256 UTF-8 bytes per pair.
        }
        for (scope in listOf("A", "B")) {
            val messages = history.begin("model", scope, 512).messages
            assertEquals(4, messages.size)
            assertEquals(512, messages.sumOf { it.second.toByteArray(Charsets.UTF_8).size })
            assertEquals(listOf("user", "assistant", "user", "assistant"), messages.map { it.first })
        }
    }

    @Test fun profileEvictionCannotRetainOrRepopulateAnUnboundedCollection() {
        val history = Lfm3RetainedHistory()
        val first = history.begin("first", "scope", 1800)
        assertTrue(history.complete(first, "one", "answer"))
        history.begin("second", "scope", 1800)
        history.begin("third", "scope", 1800)
        assertFalse(history.complete(first, "stale evicted", "answer"))
        assertTrue(history.begin("first", "scope", 1800).messages.isEmpty())
    }

    @Test fun recoveryRestoresOnlyEmptyOwnedContextAndNeverOverwritesNewerSuccess() {
        val history = Lfm3RetainedHistory()
        val captured = listOf("user" to "old question", "assistant" to "old answer")
        val retry = history.begin("model", "scope", 1800)
        assertTrue(history.restoreIfEmpty(retry, captured))
        assertTrue(history.complete(retry, "retry question", "retry answer"))
        val newer = history.begin("model", "scope", 1800)
        assertFalse(history.restoreIfEmpty(retry, emptyList()))
        assertTrue(history.restoreIfEmpty(newer, listOf("user" to "wrong", "assistant" to "wrong")))
        assertEquals(listOf("old question", "old answer", "retry question", "retry answer"),
            history.begin("model", "scope", 1800).messages.map { it.second })
    }
}
