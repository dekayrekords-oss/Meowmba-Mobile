package com.example.meowmba.core.audio

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class WhisperNativeOwnershipTest {
    private class Decoder : WhisperAsrEngine.WhisperRecognizer {
        val releases = AtomicInteger()
        @Volatile var failClose = false
        @Volatile var onTranscribe: (() -> Unit)? = null
        @Volatile var onRelease: (() -> Unit)? = null
        override fun transcribe(pcm: ShortArray): String {
            onTranscribe?.invoke()
            return "fixture"
        }
        override fun release() {
            releases.incrementAndGet()
            onRelease?.invoke()
            check(!failClose) { "injected native close failure" }
        }
    }

    private fun await(latch: CountDownLatch) {
        assertTrue("Synthetic native worker did not acknowledge", latch.await(5, TimeUnit.SECONDS))
    }

    @Test fun automaticForegroundIdleGraceReleasesThenDemandReloads() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val first = Decoder()
        val second = Decoder()
        val builds = AtomicInteger()
        val engine = WhisperAsrEngine({ true }, { if (builds.incrementAndGet() == 1) first else second },
            loadDispatcher = dispatcher, decodeDispatcher = dispatcher, idleScope = this)
        try {
            assertTrue(engine.prepare())
            advanceTimeBy(29_999); runCurrent()
            assertEquals(0, first.releases.get())
            advanceTimeBy(1); runCurrent()
            assertEquals(1, first.releases.get())
            assertFalse(engine.isPrepared)
            assertEquals("fixture", engine.transcribe(shortArrayOf(1)))
            assertEquals(2, builds.get())
        } finally { engine.releaseAndAwait() }
        assertEquals(1, first.releases.get())
        assertEquals(1, second.releases.get())
    }

    @Test fun backgroundGraceAndTrimReleaseOnlyAnAlreadyLoadedIdleModel() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val first = Decoder()
        val second = Decoder()
        val builds = AtomicInteger()
        val engine = WhisperAsrEngine({ true }, { if (builds.incrementAndGet() == 1) first else second },
            loadDispatcher = dispatcher, decodeDispatcher = dispatcher, idleScope = this)
        try {
            engine.setAppVisible(false)
            engine.requestTrimRelease()
            advanceUntilIdle()
            assertEquals(0, builds.get())
            assertTrue(engine.prepare())
            advanceTimeBy(4_999); runCurrent()
            assertEquals(0, first.releases.get())
            advanceTimeBy(1); runCurrent()
            assertEquals(1, first.releases.get())
            engine.setAppVisible(true)
            assertTrue(engine.prepare())
            engine.requestTrimRelease(); runCurrent()
            assertEquals(1, second.releases.get())
            assertFalse(engine.isPrepared)
        } finally { engine.releaseAndAwait() }
    }

    @Test fun automaticTrimWaitsForBothActiveAndQueuedNativeUses() = runTest {
        val firstEntered = CountDownLatch(1)
        val secondEntered = CountDownLatch(1)
        val finishFirst = CountDownLatch(1)
        val finishSecond = CountDownLatch(1)
        val calls = AtomicInteger()
        val decoder = Decoder().apply {
            onTranscribe = {
                if (calls.incrementAndGet() == 1) {
                    firstEntered.countDown(); await(finishFirst)
                } else { secondEntered.countDown(); await(finishSecond) }
            }
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engine = WhisperAsrEngine({ true }, { decoder }, loadDispatcher = dispatcher, idleScope = this)
        try {
            assertTrue(engine.prepare())
            val first = async(Dispatchers.Default) { engine.transcribe(shortArrayOf(1)) }
            await(firstEntered)
            val second = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                engine.transcribe(shortArrayOf(2))
            }
            engine.setAppVisible(false)
            engine.requestTrimRelease()
            advanceTimeBy(60_000); runCurrent()
            assertEquals(0, decoder.releases.get())
            finishFirst.countDown(); await(secondEntered)
            assertEquals("fixture", first.await())
            runCurrent()
            assertEquals(0, decoder.releases.get())
            finishSecond.countDown()
            assertEquals("fixture", second.await())
            runCurrent()
            assertEquals(1, decoder.releases.get())
            assertFalse(engine.isPrepared)
        } finally {
            finishFirst.countDown(); finishSecond.countDown()
            engine.releaseAndAwait()
        }
    }

    @Test fun cancelledQueuedUseCannotPinTheIdleModelAfterActiveUseAcknowledges() = runTest {
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val decoder = Decoder().apply { onTranscribe = { entered.countDown(); await(finish) } }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engine = WhisperAsrEngine({ true }, { decoder }, loadDispatcher = dispatcher, idleScope = this)
        try {
            assertTrue(engine.prepare())
            val active = async(Dispatchers.Default) { engine.transcribe(shortArrayOf(1)) }
            await(entered)
            val queued = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { engine.prepare() }
            queued.cancel(); queued.join()
            engine.requestTrimRelease()
            runCurrent(); assertEquals(0, decoder.releases.get())
            finish.countDown()
            assertEquals("fixture", active.await())
            runCurrent()
            assertEquals(1, decoder.releases.get())
            assertNull(engine.memoryTicket())
        } finally {
            finish.countDown()
            engine.releaseAndAwait()
        }
    }

    @Test fun permanentReleaseCancelsOnlyEngineIdleWorkNotInjectedScope() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val decoder = Decoder()
        val engine = WhisperAsrEngine({ true }, { decoder },
            loadDispatcher = dispatcher, decodeDispatcher = dispatcher, idleScope = this)
        assertTrue(engine.prepare())
        engine.releaseAndAwait()
        assertTrue(currentCoroutineContext().isActive)
        advanceUntilIdle()
        assertEquals(1, decoder.releases.get())
        assertFalse(engine.prepare())
        engine.requestTrimRelease()
        engine.setAppVisible(false)
        advanceUntilIdle()
        assertEquals(1, decoder.releases.get())
    }

    @Test fun automaticFailedCloseStaysOwnedWithoutTimerRetryLoop() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val first = Decoder()
        val second = Decoder()
        val builds = AtomicInteger()
        val engine = WhisperAsrEngine({ true }, { if (builds.incrementAndGet() == 1) first else second },
            loadDispatcher = dispatcher, decodeDispatcher = dispatcher, idleScope = this)
        try {
            assertTrue(engine.prepare())
            first.failClose = true
            advanceTimeBy(30_000); runCurrent()
            assertEquals(1, first.releases.get())
            assertFalse(engine.isPrepared)
            advanceTimeBy(300_000); runCurrent()
            assertEquals(1, first.releases.get())
            assertEquals(1, builds.get())
            first.failClose = false
            assertTrue(engine.prepare())
            assertEquals(2, first.releases.get())
            assertEquals(2, builds.get())
        } finally {
            first.failClose = false
            engine.releaseAndAwait()
        }
        assertEquals(1, second.releases.get())
    }

    @Test fun idleEvictionIsLazyReversibleAndDoesNotReuseAFreedRecognizer() = runBlocking {
        val first = Decoder()
        val second = Decoder()
        val builds = AtomicInteger()
        val engine = WhisperAsrEngine({ true }, { if (builds.incrementAndGet() == 1) first else second })
        try {
            assertNull(engine.memoryTicket())
            assertFalse(engine.tryUnloadIdle(null))
            assertFalse(engine.tryUnloadIdle(Any()))
            assertEquals(0, builds.get())
            assertTrue(engine.prepare())
            val ticket = checkNotNull(engine.memoryTicket())
            assertTrue(engine.tryUnloadIdle(ticket))
            assertFalse(engine.tryUnloadIdle(ticket))
            assertNull(engine.memoryTicket())
            assertFalse(engine.isPrepared)
            assertTrue(engine.isAvailable())
            assertEquals(1, first.releases.get())
            assertEquals("fixture", engine.transcribe(shortArrayOf(1)))
            assertEquals(2, builds.get())
            assertNotSame(ticket, engine.memoryTicket())
        } finally { engine.releaseAndAwait() }
        assertEquals(1, first.releases.get())
        assertEquals(1, second.releases.get())
    }

    @Test fun newerWarmPreparationAndDecodeFenceAnOlderCleanupTicket() = runBlocking {
        val decoder = Decoder()
        val builds = AtomicInteger()
        val engine = WhisperAsrEngine({ true }, { builds.incrementAndGet(); decoder })
        try {
            assertTrue(engine.prepare())
            val firstTicket = checkNotNull(engine.memoryTicket())
            assertTrue(engine.prepare())
            val secondTicket = checkNotNull(engine.memoryTicket())
            assertNotSame(firstTicket, secondTicket)
            assertFalse(engine.tryUnloadIdle(firstTicket))
            assertEquals("fixture", engine.transcribe(shortArrayOf(1)))
            val thirdTicket = checkNotNull(engine.memoryTicket())
            assertNotSame(secondTicket, thirdTicket)
            assertFalse(engine.tryUnloadIdle(secondTicket))
            assertEquals(0, decoder.releases.get())
            assertEquals(1, builds.get())
            assertTrue(engine.tryUnloadIdle(thirdTicket))
        } finally { engine.releaseAndAwait() }
        assertEquals(1, decoder.releases.get())
    }

    @Test fun idleAttemptDoesNotQueueBehindAnActiveSingleThreadPreparation() = runBlocking {
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val decoder = Decoder()
        val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val engine = WhisperAsrEngine({ true }, {
            entered.countDown(); await(finish); decoder
        }, loadDispatcher = dispatcher)
        try {
            val preparation = async(Dispatchers.Default) { engine.prepare() }
            await(entered)
            assertNull(engine.memoryTicket())
            assertFalse(withTimeout(1_000) { engine.tryUnloadIdle(Any()) })
            assertEquals(0, decoder.releases.get())
            finish.countDown()
            assertTrue(preparation.await())
            assertTrue(engine.tryUnloadIdle(engine.memoryTicket()))
        } finally {
            finish.countDown()
            engine.releaseAndAwait()
            dispatcher.close()
        }
        assertEquals(1, decoder.releases.get())
    }

    @Test fun activeDecodeKeepsItsPointerAndAnIdleRetryReleasesAfterAcknowledgement() = runBlocking {
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val decoder = Decoder().apply { onTranscribe = { entered.countDown(); await(finish) } }
        val engine = WhisperAsrEngine({ true }, { decoder })
        try {
            assertTrue(engine.prepare())
            val decode = async(Dispatchers.Default) { engine.transcribe(shortArrayOf(1)) }
            await(entered)
            val ticket = checkNotNull(engine.memoryTicket())
            assertFalse(withTimeout(1_000) { engine.tryUnloadIdle(ticket) })
            assertEquals(0, decoder.releases.get())
            finish.countDown()
            assertEquals("fixture", decode.await())
            assertTrue(engine.tryUnloadIdle(ticket))
        } finally {
            finish.countDown()
            engine.releaseAndAwait()
        }
        assertEquals(1, decoder.releases.get())
    }

    @Test fun failedIdleCloseStaysOwnedAndBlocksReplacementUntilCloseAcknowledges() = runBlocking {
        val first = Decoder()
        val second = Decoder()
        val builds = AtomicInteger()
        val engine = WhisperAsrEngine({ true }, { if (builds.incrementAndGet() == 1) first else second })
        try {
            assertTrue(engine.prepare())
            val oldTicket = checkNotNull(engine.memoryTicket())
            first.failClose = true
            try { engine.tryUnloadIdle(oldTicket); fail("Failed native close was reported successful") }
            catch (_: IllegalStateException) { }
            assertSame(oldTicket, engine.memoryTicket())
            assertFalse(engine.isPrepared)
            assertFalse(engine.prepare())
            assertEquals(1, builds.get())
            assertEquals(2, first.releases.get())
            assertFalse(engine.tryUnloadIdle(oldTicket))
            first.failClose = false
            assertTrue(engine.tryUnloadIdle(engine.memoryTicket()))
            assertEquals(3, first.releases.get())
            assertTrue(engine.prepare())
            assertEquals(2, builds.get())
        } finally {
            first.failClose = false
            engine.releaseAndAwait()
        }
        assertEquals(1, second.releases.get())
    }

    @Test fun cancelledIdleCleanupPublishesCloseBeforeReloadAndNeverFreesTwice() = runBlocking {
        val closing = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val first = Decoder().apply { onRelease = { closing.countDown(); await(finish) } }
        val second = Decoder()
        val builds = AtomicInteger()
        val engine = WhisperAsrEngine({ true }, { if (builds.incrementAndGet() == 1) first else second })
        try {
            assertTrue(engine.prepare())
            val ticket = checkNotNull(engine.memoryTicket())
            val cleanup = launch(Dispatchers.Default) { engine.tryUnloadIdle(ticket) }
            await(closing)
            cleanup.cancel()
            finish.countDown()
            withTimeout(5_000) { cleanup.join() }
            assertNull(engine.memoryTicket())
            assertFalse(engine.isPrepared)
            assertEquals(1, first.releases.get())
            assertTrue(engine.prepare())
            assertEquals(2, builds.get())
        } finally {
            finish.countDown()
            engine.releaseAndAwait()
        }
        assertEquals(1, first.releases.get())
        assertEquals(1, second.releases.get())
    }

    @Test fun permanentReleaseRacingIdleCloseAwaitsItWithoutDoubleFreeOrReopen() = runBlocking {
        val closing = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val decoder = Decoder().apply { onRelease = { closing.countDown(); await(finish) } }
        val builds = AtomicInteger()
        val engine = WhisperAsrEngine({ true }, { builds.incrementAndGet(); decoder })
        try {
            assertTrue(engine.prepare())
            val ticket = checkNotNull(engine.memoryTicket())
            val cleanup = async(Dispatchers.Default) { engine.tryUnloadIdle(ticket) }
            await(closing)
            engine.release()
            finish.countDown()
            assertTrue(cleanup.await())
            engine.releaseAndAwait()
            assertFalse(engine.prepare())
            assertNull(engine.memoryTicket())
            assertFalse(engine.tryUnloadIdle(ticket))
            assertEquals(1, builds.get())
        } finally {
            finish.countDown()
            engine.releaseAndAwait()
        }
        assertEquals(1, decoder.releases.get())
    }

    @Test fun finalReleaseFailureCanBeExplicitlyRetriedWithoutReinitialization() = runBlocking {
        val decoder = Decoder()
        val builds = AtomicInteger()
        val engine = WhisperAsrEngine({ true }, { builds.incrementAndGet(); decoder })
        assertTrue(engine.prepare())
        decoder.failClose = true
        try {
            engine.releaseAndAwait()
            fail("Native close failure must not be reported as success")
        } catch (_: IllegalStateException) { }
        assertEquals(1, decoder.releases.get())
        assertFalse(engine.isPrepared)
        assertFalse(engine.prepare())
        assertNull(engine.transcribe(shortArrayOf(1)))
        assertEquals(1, builds.get())
        decoder.failClose = false
        engine.releaseAndAwait()
        assertEquals(2, decoder.releases.get())
        engine.releaseAndAwait()
        assertEquals(2, decoder.releases.get())
    }

    @Test fun cancelledLateInitializationWithFailedCloseCannotLoseOrReplaceHandle() = runBlocking {
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val first = Decoder().apply { failClose = true }
        val second = Decoder()
        val builds = AtomicInteger()
        val engine = WhisperAsrEngine({ true }, {
            if (builds.incrementAndGet() == 1) {
                entered.countDown()
                check(finish.await(5, TimeUnit.SECONDS))
                first
            } else second
        })
        try {
            val prepare = launch(Dispatchers.Default) { engine.prepare() }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            prepare.cancel()
            finish.countDown()
            withTimeout(5_000) { prepare.join() }
            assertEquals(1, first.releases.get())
            assertFalse(engine.isPrepared)
            assertFalse(engine.prepare()) // failed retained close, no new model
            assertEquals(1, builds.get())
            assertEquals(2, first.releases.get())
            first.failClose = false
            assertTrue(engine.prepare()) // explicit later preparation completes close first
            assertEquals(3, first.releases.get())
            assertEquals(2, builds.get())
        } finally {
            finish.countDown()
            first.failClose = false
            engine.releaseAndAwait()
        }
        assertEquals(1, second.releases.get())
    }
}
