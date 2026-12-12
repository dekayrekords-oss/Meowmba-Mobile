package com.example.meowmba

import com.example.meowmba.core.audio.IdleResourceRelease
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class IdleResourceReleaseTest {
    @Test fun completedUseReleasesAfterOneForegroundGrace() = runTest {
        val ticket = Any(); val released = mutableListOf<Any?>()
        val policy = IdleResourceRelease(this, { ticket }, { released += it })
        val use = policy.beginUse(); policy.endUse(use)
        advanceTimeBy(29_999); runCurrent(); assertTrue(released.isEmpty())
        advanceTimeBy(1); runCurrent(); assertEquals(listOf(ticket), released)
        policy.close()
    }
    @Test fun backgroundDuringUseWaitsForAcknowledgement() = runTest {
        val released = mutableListOf<Any?>(); val ticket = Any()
        val policy = IdleResourceRelease(this, { ticket }, { released += it })
        val use = policy.beginUse(); policy.setAppVisible(false)
        advanceTimeBy(10_000); runCurrent(); assertTrue(released.isEmpty())
        policy.endUse(use); advanceTimeBy(5_000); runCurrent()
        assertEquals(listOf(ticket), released); policy.close()
    }
    @Test fun pressureWaitsForAllQueuedUsesAndCannotCloseNewerUse() = runTest {
        var ticket: Any = Any(); val released = mutableListOf<Any?>()
        val policy = IdleResourceRelease(this, { ticket }, { released += it })
        val first = policy.beginUse(); policy.requestTrimRelease()
        val second = policy.beginUse(); ticket = Any()
        policy.endUse(first); runCurrent(); assertTrue(released.isEmpty())
        policy.endUse(second); runCurrent(); assertTrue(released.isEmpty())
        advanceTimeBy(30_000); runCurrent(); assertEquals(listOf(ticket), released)
        policy.close()
    }
    @Test fun idlePressureIsImmediateAndMissingCacheIsNoop() = runTest {
        var ticket: Any? = null; val released = mutableListOf<Any?>()
        val policy = IdleResourceRelease(this, { ticket }, { released += it })
        policy.requestTrimRelease(); runCurrent(); assertTrue(released.isEmpty())
        ticket = Any(); policy.requestTrimRelease(); runCurrent()
        assertEquals(listOf(ticket), released); policy.close()
    }
    @Test fun foregroundReturnReplacesBackgroundTimerAndCloseCancelsTimer() = runTest {
        val released = mutableListOf<Any?>()
        val policy = IdleResourceRelease(this, { Any() }, { released += it })
        policy.setAppVisible(false); advanceTimeBy(4_000)
        policy.setAppVisible(true); advanceTimeBy(1_000); runCurrent()
        assertTrue(released.isEmpty()); policy.close(); advanceUntilIdle()
        assertTrue(released.isEmpty())
    }
}
