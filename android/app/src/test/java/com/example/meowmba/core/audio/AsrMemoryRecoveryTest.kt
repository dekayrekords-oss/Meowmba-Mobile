package com.example.meowmba.core.audio

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class AsrMemoryRecoveryTest {
    @Test fun unloadsEveryRegisteredOwnerAndCountsAcknowledgedReleases() = runTest {
        val recovery = AsrMemoryRecovery()
        val calls = AtomicInteger()
        recovery.register { calls.incrementAndGet(); true }
        recovery.register { calls.incrementAndGet(); false } // A live microphone declines.
        assertEquals(1, recovery.unloadIdle())
        assertEquals(2, calls.get())
    }

    @Test fun failedCloseDoesNotStopTheNextOwner() = runTest {
        val recovery = AsrMemoryRecovery()
        recovery.register { error("Synthetic close failure") }
        recovery.register { true }
        assertEquals(1, recovery.unloadIdle())
    }

    @Test fun unregisteredOwnerIsNotCalled() = runTest {
        val recovery = AsrMemoryRecovery()
        val calls = AtomicInteger()
        val owner = AsrMemoryRecovery.Owner { calls.incrementAndGet(); true }
        recovery.register(owner)
        recovery.unregister(owner)
        assertEquals(0, recovery.unloadIdle())
        assertEquals(0, calls.get())
    }

    @Test fun cancellationIsNotSwallowed() {
        val recovery = AsrMemoryRecovery()
        recovery.register { throw CancellationException("Synthetic stop") }
        assertThrows(CancellationException::class.java) {
            kotlinx.coroutines.runBlocking { recovery.unloadIdle() }
        }
    }
}
