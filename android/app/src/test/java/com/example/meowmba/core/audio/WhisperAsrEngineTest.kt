package com.example.meowmba.core.audio

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class WhisperAsrEngineTest {
    private class Decoder : WhisperAsrEngine.WhisperRecognizer {
        val decodes = AtomicInteger()
        val releases = AtomicInteger()
        var decode: () -> String? = { "Hello" }
        override fun transcribe(pcm: ShortArray): String? { decodes.incrementAndGet(); return decode() }
        override fun release() { releases.incrementAndGet() }
    }

    @Test fun concurrentWarmupAndDecodeInitializeOnlyOnce() = runBlocking {
        val builds = AtomicInteger()
        val decoder = Decoder()
        val engine = WhisperAsrEngine({ true }, { builds.incrementAndGet(); decoder })
        try {
            withTimeout(5_000) {
                val work = listOf(async { engine.prepare() }, async { engine.prepare() },
                    async { engine.transcribe(shortArrayOf(42)) })
                work.awaitAll()
            }
            assertTrue(engine.isPrepared)
            assertEquals("Hello", engine.transcribe(shortArrayOf(42)))
            assertEquals(1, builds.get())
            assertEquals(2, decoder.decodes.get())
        } finally { engine.releaseAndAwait() }
        assertEquals(1, decoder.releases.get())
    }

    @Test fun registeredMemoryRecoveryEvictsIdleWhisperAndNextDecodeReloadsLazily() = runBlocking {
        val first = Decoder()
        val second = Decoder()
        val builds = AtomicInteger()
        val engine = WhisperAsrEngine({ true }, {
            when (builds.incrementAndGet()) {
                1 -> first
                2 -> second
                else -> error("Unexpected recognizer reload")
            }
        })
        try {
            assertTrue(engine.prepare())
            withTimeout(5_000) { AsrMemoryRecovery.shared.unloadIdle() }
            assertEquals(1, first.releases.get())
            assertFalse(engine.isPrepared)
            assertEquals(1, builds.get()) // Recovery must not replace what it just freed.
            assertEquals(0, second.releases.get())

            assertEquals("Hello", engine.transcribe(shortArrayOf(42)))
            assertEquals(2, builds.get())
            assertEquals(0, first.decodes.get()) // Never reuse a freed recognizer.
            assertEquals(1, second.decodes.get())
        } finally { engine.releaseAndAwait() }

        assertEquals(1, first.releases.get())
        assertEquals(1, second.releases.get())
        withTimeout(5_000) { AsrMemoryRecovery.shared.unloadIdle() }
        assertFalse(engine.prepare())
        assertEquals(2, builds.get())
        assertEquals(1, first.releases.get())
        assertEquals(1, second.releases.get())
    }

    @Test fun registeredMemoryRecoveryDeclinesBusyWhisperUntilNativeDecodeAcknowledges() = runBlocking {
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val decoder = Decoder().apply { decode = {
            entered.countDown()
            check(unblock.await(5, TimeUnit.SECONDS))
            "Hello"
        } }
        val engine = WhisperAsrEngine({ true }, { decoder })
        try {
            assertTrue(engine.prepare())
            val result = async(Dispatchers.Default) { engine.transcribe(shortArrayOf(42)) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            withTimeout(1_000) { AsrMemoryRecovery.shared.unloadIdle() }
            assertEquals(0, decoder.releases.get())
            assertTrue(engine.isPrepared)
            assertFalse(result.isCompleted) // The registry neither waits for nor interrupts decode.

            unblock.countDown()
            assertEquals("Hello", withTimeout(5_000) { result.await() })
            withTimeout(5_000) { AsrMemoryRecovery.shared.unloadIdle() }
            assertEquals(1, decoder.releases.get())
            assertFalse(engine.isPrepared)
        } finally { unblock.countDown(); engine.releaseAndAwait() }
        assertEquals(1, decoder.releases.get())
    }

    @Test fun unavailableAndDigitalMuteDoNotInitializeAndFailureCanRetry() = runBlocking {
        var available = false
        val builds = AtomicInteger()
        val decoder = Decoder()
        val engine = WhisperAsrEngine({ available }, {
            if (builds.incrementAndGet() == 1) throw IllegalStateException("fixture initialization failure")
            decoder
        })
        try {
            assertFalse(engine.prepare())
            available = true
            assertEquals("", engine.transcribe(ShortArray(16_000)))
            assertEquals(0, builds.get())
            assertFalse(engine.prepare())
            assertTrue(engine.prepare())
            assertEquals("Hello", engine.transcribe(shortArrayOf(1)))
            assertEquals(2, builds.get())
        } finally { engine.releaseAndAwait() }
    }

    @Test fun cancelledNativeInitializationReleasesLateResultAndCanRetry() = runBlocking {
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val made = mutableListOf<Decoder>()
        val engine = WhisperAsrEngine({ true }, {
            Decoder().also {
                synchronized(made) { made += it }
                entered.countDown()
                check(unblock.await(5, TimeUnit.SECONDS))
            }
        })
        try {
            val warm = launch(Dispatchers.Default) { engine.prepare() }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            warm.cancel()
            unblock.countDown()
            withTimeout(5_000) { warm.join() }
            assertFalse(engine.isPrepared)
            assertEquals(1, made.single().releases.get())
            assertTrue(engine.prepare())
            assertEquals(2, made.size)
        } finally { unblock.countDown(); engine.releaseAndAwait() }
        assertTrue(made.all { it.releases.get() == 1 })
    }

    @Test fun releaseWaitsForNativeDecodeAndPreventsLateResultOrReinitialization() = runBlocking {
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val decoder = Decoder().apply { decode = {
            entered.countDown(); check(unblock.await(5, TimeUnit.SECONDS)); "late command"
        } }
        val engine = WhisperAsrEngine({ true }, { decoder })
        try {
            assertTrue(engine.prepare())
            val result = async(Dispatchers.Default) { engine.transcribe(shortArrayOf(42)) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            engine.release()
            assertEquals(0, decoder.releases.get())
            unblock.countDown()
            assertNull(withTimeout(5_000) { result.await() })
            engine.releaseAndAwait()
            assertEquals(1, decoder.releases.get())
            assertFalse(engine.prepare())
        } finally { unblock.countDown(); engine.releaseAndAwait() }
    }

    @Test fun cancelledNativeDecodeCannotReturnACommand() = runBlocking {
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val decoder = Decoder().apply { decode = {
            entered.countDown(); check(unblock.await(5, TimeUnit.SECONDS)); "late command"
        } }
        val engine = WhisperAsrEngine({ true }, { decoder })
        var delivered = false
        try {
            val result = launch(Dispatchers.Default) { engine.transcribe(shortArrayOf(42)); delivered = true }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            result.cancel(); unblock.countDown()
            withTimeout(5_000) { result.join() }
            assertFalse(delivered)
        } finally { unblock.countDown(); engine.releaseAndAwait() }
    }
}
