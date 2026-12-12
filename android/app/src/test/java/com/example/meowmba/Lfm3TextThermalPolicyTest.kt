package com.example.meowmba

import com.example.meowmba.core.agent.BasicChatUnavailable
import com.example.meowmba.core.agent.Lfm3GenerationGuard
import com.example.meowmba.core.agent.Lfm3TextThermalPolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class Lfm3TextThermalPolicyTest {
    @Test fun noOrLightThrottlingKeepsTheExistingBoundedTextProfile() {
        for (status in 0..1) {
            val profile = requireNotNull(Lfm3TextThermalPolicy.coldProfile(status))
            assertEquals(4, profile.threads)
            assertEquals(192, profile.outputTokens)
            assertFalse(Lfm3TextThermalPolicy.shouldPause(status))
            assertEquals(0L, Lfm3TextThermalPolicy.decodeDelayMillis(status))
        }
    }

    @Test fun moderateThrottlingUsesFewerThreadsShorterOutputAndPacing() {
        val profile = requireNotNull(Lfm3TextThermalPolicy.coldProfile(2))
        assertEquals(2, profile.threads)
        assertEquals(128, profile.outputTokens)
        assertFalse(Lfm3TextThermalPolicy.shouldPause(2))
        assertEquals(50L, Lfm3TextThermalPolicy.decodeDelayMillis(2))
    }

    @Test fun severeThroughShutdownNeverOpenOrContinueText() {
        for (status in 3..6) {
            assertNull(Lfm3TextThermalPolicy.coldProfile(status))
            assertNull(Lfm3TextThermalPolicy.decodeDelayMillis(status))
            assertTrue(Lfm3TextThermalPolicy.shouldPause(status))
        }
    }

    @Test fun unknownOrMalformedStatusesFailClosed() {
        for (status in listOf(Int.MIN_VALUE, -1, 7, 100, Int.MAX_VALUE)) {
            assertNull(Lfm3TextThermalPolicy.coldProfile(status))
            assertNull(Lfm3TextThermalPolicy.decodeDelayMillis(status))
            assertTrue(Lfm3TextThermalPolicy.shouldPause(status))
        }
    }

    @Test fun changingStatusDoesNotEnlargeAnAlreadyChosenResponseBudget() {
        val selectedAtModerate = requireNotNull(Lfm3TextThermalPolicy.coldProfile(2))
        val selectedAtNone = requireNotNull(Lfm3TextThermalPolicy.coldProfile(0))
        assertEquals(0L, Lfm3TextThermalPolicy.decodeDelayMillis(0))
        assertEquals(50L, Lfm3TextThermalPolicy.decodeDelayMillis(2))
        assertEquals(128, selectedAtModerate.outputTokens)
        assertEquals(192, selectedAtNone.outputTokens)
        // A running caller retains its selected profile. Only a later cold
        // admission selects another immutable profile; no mutable global mode.
        assertSame(selectedAtModerate, Lfm3TextThermalPolicy.coldProfile(2))
        assertSame(selectedAtNone, Lfm3TextThermalPolicy.coldProfile(1))
    }

    @Test fun moderateTransitionContinuesButSevereRemainsLatchedAfterCooling() = runTest {
        var status = 0
        var aborts = 0
        val guard = Lfm3GenerationGuard(
            readSafety = {
                if (Lfm3TextThermalPolicy.shouldPause(status)) throw paused()
            },
            cancelNative = { aborts++ },
            dispatcher = StandardTestDispatcher(testScheduler),
            intervalMs = 100,
        )
        val failure = runCatching {
            guard.protect { safety ->
                runCurrent()
                status = 2
                advanceTimeBy(100); runCurrent()
                safety.ensureSafe()
                assertEquals(0, aborts)
                assertEquals(50L, Lfm3TextThermalPolicy.decodeDelayMillis(status))
                status = 3
                advanceTimeBy(100); runCurrent()
                assertEquals(1, aborts)
                status = 0
                safety.ensureSafe() // Cooling cannot revive this stopped turn.
            }
        }.exceptionOrNull()
        assertTrue(failure is BasicChatUnavailable)
        assertEquals(BasicChatUnavailable.Reason.TEMPERATURE, (failure as BasicChatUnavailable).reason)
        advanceTimeBy(1_000); runCurrent()
        assertEquals(1, aborts)
    }

    @Test fun cancellationDuringModeratePacingDoesNotBeginNativeOrComplete() = runTest {
        val pacing = CompletableDeferred<Unit>()
        var nativeCalls = 0
        var completions = 0
        var aborts = 0
        val guard = Lfm3GenerationGuard(
            readSafety = { check(!Lfm3TextThermalPolicy.shouldPause(2)) },
            cancelNative = { aborts++ },
            dispatcher = StandardTestDispatcher(testScheduler),
            intervalMs = 100,
        )
        val turn = launch {
            guard.protect { safety ->
                pacing.complete(Unit)
                delay(requireNotNull(Lfm3TextThermalPolicy.decodeDelayMillis(2)))
                safety.nativeCall { nativeCalls++ }
                safety.finish()
                completions++
            }
        }
        runCurrent(); pacing.await()
        turn.cancelAndJoin()
        advanceTimeBy(1_000); runCurrent()
        assertEquals(0, nativeCalls)
        assertEquals(0, completions)
        assertEquals(0, aborts)
    }

    @Test fun severeTransitionDoesNotReturnLeaseBeforeNativeAcknowledgement(): Unit = runBlocking {
        val jni = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val sampler = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val status = AtomicInteger(2)
        val cancelSignal = CountDownLatch(1)
        val acknowledged = AtomicBoolean()
        val guard = Lfm3GenerationGuard(
            readSafety = { if (Lfm3TextThermalPolicy.shouldPause(status.get())) throw paused() },
            cancelNative = { cancelSignal.countDown() },
            dispatcher = sampler,
            intervalMs = 5,
        )
        try {
            val failure = runCatching {
                withTimeout(3_000) { withContext(jni) {
                    guard.protect { safety ->
                        safety.nativeCall {
                            status.set(3)
                            check(cancelSignal.await(2, TimeUnit.SECONDS))
                            acknowledged.set(true)
                        }
                    }
                } }
            }.exceptionOrNull()
            assertTrue(acknowledged.get())
            assertTrue(failure is BasicChatUnavailable)
            assertEquals(BasicChatUnavailable.Reason.TEMPERATURE, (failure as BasicChatUnavailable).reason)
        } finally {
            cancelSignal.countDown()
            jni.close(); sampler.close()
        }
    }

    private fun paused() = BasicChatUnavailable(BasicChatUnavailable.Reason.TEMPERATURE,
        "Let the phone cool before using local chat.")
}
