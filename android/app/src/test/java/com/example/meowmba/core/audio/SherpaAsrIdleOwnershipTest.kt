package com.example.meowmba.core.audio

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Exercises the real engine's pre-roll/capture mutex and idle adapter with
 * synthetic native acknowledgements. No microphone, model files or JNI. */
@OptIn(ExperimentalCoroutinesApi::class)
class SherpaAsrIdleOwnershipTest {
    private class Decoder : SherpaAsrEngine.Recognizer {
        val releases = AtomicInteger()
        val streamsClosed = AtomicInteger()
        val streamsCreated = AtomicInteger()
        var failClose = false
        var onResult: () -> Unit = {}
        var onRelease: () -> Unit = {}
        var onStreamClose: () -> Unit = {}
        var closed = false
        override fun createStream(): SherpaAsrEngine.Stream {
            check(!closed)
            streamsCreated.incrementAndGet()
            return object : SherpaAsrEngine.Stream {
                override val isValid = true
                override fun acceptWaveform(samples: FloatArray, sampleRate: Int) { check(!closed) }
                override fun inputFinished() { check(!closed) }
                override fun release() { onStreamClose(); streamsClosed.incrementAndGet() }
            }
        }
        override fun reset(stream: SherpaAsrEngine.Stream) { check(!closed) }
        override fun decode(stream: SherpaAsrEngine.Stream) { check(!closed) }
        override fun isEndpoint(stream: SherpaAsrEngine.Stream) = false
        override fun isReady(stream: SherpaAsrEngine.Stream) = false
        override fun resultText(stream: SherpaAsrEngine.Stream): String {
            check(!closed); onResult(); return "Synthetic words"
        }
        override fun release() {
            releases.incrementAndGet()
            assertEquals("Streams must acknowledge before recognizer close", streamsCreated.get(), streamsClosed.get())
            onRelease()
            check(!failClose) { "Synthetic close failure" }
            closed = true
        }
    }

    private fun engine(scope: CoroutineScope, dispatcher: CoroutineDispatcher,
                       decodeDispatcher: CoroutineDispatcher = dispatcher,
                       factory: () -> Decoder): SherpaAsrEngine {
        val context = mock(Context::class.java)
        `when`(context.applicationContext).thenReturn(context)
        return SherpaAsrEngine(context, scope, 0, false, factory, { true }, dispatcher, decodeDispatcher, scope)
    }

    private fun await(latch: CountDownLatch) =
        assertTrue("Synthetic native work did not acknowledge", latch.await(5, TimeUnit.SECONDS))

    @Test fun foregroundIdleEvictsOnceAndNextPreRollLazilyReloads() = runTest {
        val made = mutableListOf<Decoder>()
        val engine = engine(this, StandardTestDispatcher(testScheduler)) { Decoder().also { made += it } }
        try {
            assertEquals("Synthetic words", engine.transcribePcm(shortArrayOf(1)))
            advanceTimeBy(29_999); runCurrent(); assertEquals(0, made.single().releases.get())
            advanceTimeBy(1); runCurrent()
            assertEquals(1, made.single().releases.get()); assertNull(engine.memoryTicket())
            advanceTimeBy(60_000); runCurrent(); assertEquals(1, made.single().releases.get())
            assertTrue(engine.isAvailable)
            assertEquals("Synthetic words", engine.transcribePcm(shortArrayOf(2)))
            assertEquals(2, made.size)
        } finally { engine.destroyAndAwait() }
        assertTrue(made.all { it.releases.get() == 1 })
    }

    /** The first session parks like a native read still returning after stop(). */
    private fun drainingCapture(block: suspend (SherpaAsrEngine, CountDownLatch, AtomicInteger) -> Unit) = runBlocking {
        val entered = CountDownLatch(1); val drain = CountDownLatch(1)
        val opens = AtomicInteger()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val context = mock(Context::class.java)
        `when`(context.applicationContext).thenReturn(context)
        val engine = SherpaAsrEngine(context, scope, 0, false, { Decoder() }, { true }, Dispatchers.Default,
            Dispatchers.Default, scope) {
            if (opens.incrementAndGet() == 1) withContext(NonCancellable) { entered.countDown(); await(drain) }
            else awaitCancellation()
        }
        try {
            engine.startListening({}, {})
            await(entered)
            engine.stop()
            block(engine, drain, opens)
        } finally { drain.countDown(); engine.destroyAndAwait(); scope.cancel() }
    }

    private suspend fun awaitOpens(opens: AtomicInteger, expected: Int) {
        withTimeoutOrNull(5_000) { while (opens.get() < expected) delay(10) }
        assertEquals(expected, opens.get())
    }

    @Test fun sessionOpenedWhileOldCaptureDrainsStartsAfterItAcknowledges() = drainingCapture { engine, drain, opens ->
        engine.startListening({}, {})
        assertEquals(1, opens.get())
        drain.countDown()
        awaitOpens(opens, 2)
    }

    @Test fun stopCancelsASessionWaitingForTheOldCaptureToDrain() = drainingCapture { engine, drain, opens ->
        engine.startListening({}, {})
        engine.stop()
        drain.countDown()
        delay(200)
        assertEquals(1, opens.get())
    }

    @Test fun modelMemoryRecoveryReleasesIdleRecognizerAndSkipsDestroyedEngine() = runTest {
        val made = mutableListOf<Decoder>()
        val engine = engine(this, StandardTestDispatcher(testScheduler)) { Decoder().also { made += it } }
        try {
            engine.transcribePcm(shortArrayOf(1))
            assertTrue(AsrMemoryRecovery.shared.unloadIdle() >= 1)
            runCurrent()
            assertEquals(1, made.single().releases.get()); assertNull(engine.memoryTicket())
            assertEquals("Synthetic words", engine.transcribePcm(shortArrayOf(2)))
            assertEquals(2, made.size)
            engine.destroyAndAwait()
            assertEquals(0, AsrMemoryRecovery.shared.unloadIdle())
            assertTrue(made.all { it.releases.get() == 1 })
        } finally { engine.destroyAndAwait() }
    }

    @Test fun backgroundAndTrimOnlyReleaseExistingIdleCacheWithoutPreloading() = runTest {
        val made = mutableListOf<Decoder>()
        val engine = engine(this, StandardTestDispatcher(testScheduler)) { Decoder().also { made += it } }
        try {
            engine.setAppVisible(false); engine.requestTrimRelease(); advanceUntilIdle()
            assertTrue(made.isEmpty())
            engine.transcribePcm(shortArrayOf(1))
            advanceTimeBy(4_999); runCurrent(); assertEquals(0, made.single().releases.get())
            advanceTimeBy(1); runCurrent(); assertEquals(1, made.single().releases.get())
            engine.setAppVisible(true); engine.transcribePcm(shortArrayOf(2))
            engine.requestTrimRelease(); runCurrent()
            assertEquals(1, made.last().releases.get()); assertNull(engine.memoryTicket())
        } finally { engine.destroyAndAwait() }
    }

    @Test fun trimDefersForActiveAndQueuedTranscriptionUntilNativeAcknowledges() = runTest {
        val entered = CountDownLatch(1); val finish = CountDownLatch(1)
        val calls = AtomicInteger()
        val decoder = Decoder().apply { onResult = { if (calls.incrementAndGet() == 1) { entered.countDown(); await(finish) } } }
        val engine = engine(this, StandardTestDispatcher(testScheduler), Dispatchers.Default) { decoder }
        try {
            val active = async { engine.transcribePcm(shortArrayOf(1)) }
            runCurrent(); await(entered)
            val queued = async(start = CoroutineStart.UNDISPATCHED) { engine.transcribePcm(shortArrayOf(2)) }
            engine.requestTrimRelease(); runCurrent()
            assertEquals(0, decoder.releases.get())
            assertFalse(engine.tryUnloadIdle(engine.memoryTicket()))
            finish.countDown()
            assertEquals("Synthetic words", active.await())
            assertEquals("Synthetic words", queued.await())
            runCurrent()
            assertEquals(2, calls.get()); assertEquals(1, decoder.releases.get())
        } finally { finish.countDown(); engine.destroyAndAwait() }
    }

    @Test fun oldTicketCannotEvictNewerUseOfTheSameRecognizer() = runTest {
        val decoder = Decoder()
        val engine = engine(this, StandardTestDispatcher(testScheduler)) { decoder }
        try {
            engine.transcribePcm(shortArrayOf(1)); val old = engine.memoryTicket()
            engine.transcribePcm(shortArrayOf(2)); val newer = engine.memoryTicket()
            assertNotSame(old, newer)
            assertFalse(engine.tryUnloadIdle(old)); assertEquals(0, decoder.releases.get())
            assertTrue(engine.tryUnloadIdle(newer)); assertEquals(1, decoder.releases.get())
        } finally { engine.destroyAndAwait() }
    }

    @Test fun captureMutexPreventsIdleCloseEvenAfterCancellationWasRequested() = runTest {
        val decoder = Decoder()
        val engine = engine(this, StandardTestDispatcher(testScheduler)) { decoder }
        try {
            engine.transcribePcm(shortArrayOf(1))
            val mutex = SherpaAsrEngine::class.java.getDeclaredField("captureMutex").apply { isAccessible = true }.get(engine) as Mutex
            mutex.lock()
            try {
                // This is the lock held until a native capture read/decode exits;
                // a stop request alone cannot authorize freeing its recognizer.
                engine.stop()
                assertFalse(engine.tryUnloadIdle(engine.memoryTicket()))
                assertEquals(0, decoder.releases.get())
            } finally { mutex.unlock() }
            engine.requestTrimRelease(); runCurrent(); assertEquals(1, decoder.releases.get())
        } finally { engine.destroyAndAwait() }
    }

    @Test fun cancelledLateInitializationIsClosedAndNextDemandCanReload() = runTest {
        val entered = CountDownLatch(1); val finish = CountDownLatch(1)
        val made = mutableListOf<Decoder>()
        val engine = engine(this, Dispatchers.Default, StandardTestDispatcher(testScheduler)) {
            Decoder().also {
                synchronized(made) { made += it }
                if (made.size == 1) { entered.countDown(); await(finish) }
            }
        }
        try {
            val loading = launch { engine.transcribePcm(shortArrayOf(1)) }
            runCurrent(); await(entered)
            loading.cancel(); finish.countDown(); loading.join()
            assertEquals(1, made.single().releases.get()); assertNull(engine.memoryTicket())
            assertEquals("Synthetic words", engine.transcribePcm(shortArrayOf(2)))
            assertEquals(2, made.size)
        } finally { finish.countDown(); engine.destroyAndAwait() }
        assertTrue(made.all { it.releases.get() == 1 })
    }

    @Test fun failedCloseRetainsExactOwnerAndRetryAcknowledgesBeforeReload() = runTest {
        val first = Decoder(); val second = Decoder(); val builds = AtomicInteger()
        val engine = engine(this, StandardTestDispatcher(testScheduler)) { if (builds.incrementAndGet() == 1) first else second }
        try {
            engine.transcribePcm(shortArrayOf(1)); val old = engine.memoryTicket()
            first.failClose = true
            try { engine.tryUnloadIdle(old); fail("Synthetic close should fail") }
            catch (_: IllegalStateException) { }
            assertSame(old, engine.memoryTicket()); assertEquals(1, builds.get()); assertFalse(first.closed)
            first.failClose = false
            assertEquals("Synthetic words", engine.transcribePcm(shortArrayOf(2)))
            assertTrue(first.closed); assertEquals(2, first.releases.get()); assertEquals(2, builds.get())
            assertEquals(1, second.streamsCreated.get())
        } finally { engine.destroyAndAwait() }
    }

    @Test fun destroyWaitsForNativeCompletionAndForbidsReloadOrLateResult() = runTest {
        val entered = CountDownLatch(1); val finish = CountDownLatch(1)
        val decoder = Decoder().apply { onResult = { entered.countDown(); await(finish) } }
        val engine = engine(this, StandardTestDispatcher(testScheduler), Dispatchers.Default) { decoder }
        try {
            val transcribing = async { engine.transcribePcm(shortArrayOf(1)) }
            runCurrent(); await(entered)
            engine.destroy()
            assertEquals(0, decoder.releases.get())
            finish.countDown(); assertNull(transcribing.await()); engine.destroyAndAwait()
            assertEquals(1, decoder.releases.get())
            assertFalse(engine.isAvailable); assertNull(engine.transcribePcm(shortArrayOf(2)))
            engine.requestTrimRelease(); advanceTimeBy(60_000); runCurrent()
            assertEquals(1, decoder.releases.get())
        } finally { finish.countDown(); engine.destroyAndAwait() }
    }
}
