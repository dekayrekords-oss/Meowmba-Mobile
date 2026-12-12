package com.example.meowmba.core.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

/**
 * Runs the proposed real pool and unchanged native-flow/cancellation sources.
 * The small collector harness represents LiteRtProvider's Android/JNI boundary;
 * it is not a substitute for compiling/testing the actual Android provider.
 */
class AdmissionGapStateTest {
    private class Engine(val events: MutableList<String>, val id: String) : AutoCloseable {
        var ready = false
        var closes = 0
        var failClose = false
        override fun close() {
            events += "close $id"
            if (failClose) error("close failed")
            closes++
        }
    }

    private class Session(
        val onStart: (NativeTextCallback) -> Unit = {},
        val acknowledgeCancel: Boolean = true,
        val failClose: Boolean = false,
    ) : NativeTextSession {
        lateinit var callback: NativeTextCallback
        val started = CompletableDeferred<Unit>()
        var cancels = 0
        var closes = 0
        override fun start(callback: NativeTextCallback) {
            this.callback = callback
            started.complete(Unit)
            onStart(callback)
        }
        override fun cancel() {
            cancels++
            if (acknowledgeCancel) callback.complete()
        }
        override fun close() {
            closes++
            if (failClose) error("session close failed")
        }
    }

    private class SentenceCap : RuntimeException()

    // Same readiness placement as the proposal: observe the native Complete,
    // but promote only after normal collection/session cleanup. The sentence
    // cap produces a wrapper Complete outside that natural-completion branch.
    private suspend fun collectNative(
        engine: Engine,
        session: Session,
        consumer: (ModelResponse) -> Unit = {},
    ): List<ModelResponse> {
        var nativeComplete = false
        val output = mutableListOf<ModelResponse>()
        try {
            NativeTextGeneration.stream { session }.collect { response ->
                if (response is ModelResponse.Complete) nativeComplete = true
                consumer(response)
                output += response
            }
            if (nativeComplete) engine.ready = true
        } catch (_: SentenceCap) {
            output += ModelResponse.Complete("bounded wrapper answer")
        }
        return output
    }

    private suspend fun <R> basic(
        pool: LocalNativeModelPool,
        create: () -> Engine,
        block: suspend (Engine) -> R,
    ): R = pool.withModel("basic", create, canReuse = { it.ready }, block = block)

    @Test fun `one cold admission survives own initialization allocation within same lease`() = runBlocking {
        val pool = LocalNativeModelPool()
        val events = mutableListOf<String>()
        var available = 2816
        var coldChecks = 0
        basic(pool, {
            coldChecks++
            check(available >= 2816)
            available -= 700 // Fake initialization allocation, not a measured budget.
            Engine(events, "new")
        }) { engine ->
            assertTrue(available < 2816)
            check(available >= 900)
            collectNative(engine, Session({ it.partial("Paris"); it.complete() }))
            assertTrue(engine.ready)
        }
        assertEquals(1, coldChecks)
    }

    @Test fun `init-only warmup is closed before next cold check and insufficient RAM refuses`() = runBlocking {
        val pool = LocalNativeModelPool()
        val events = mutableListOf<String>()
        val unprimed = Engine(events, "warmup")
        pool.withModel("basic", { unprimed }) { }
        var loads = 0
        val failure = runCatching {
            basic(pool, {
                events += "cold check"
                assertEquals(1, unprimed.closes)
                check(1700 >= 2816) { "cold refused" }
                loads++
                Engine(events, "new")
            }) { fail("must not generate") }
        }
        assertEquals("cold refused", failure.exceptionOrNull()?.message)
        assertEquals(listOf("close warmup", "cold check"), events)
        assertEquals(0, loads)
        assertFalse(pool.isLoaded())
    }

    @Test fun `cancel during initialization retains ownership then Basic closes before retry cold check`() = runBlocking {
        val pool = LocalNativeModelPool()
        val events = mutableListOf<String>()
        val old = Engine(events, "cancelled-init")
        val first = launch {
            val owner = currentCoroutineContext().job
            basic(pool, { owner.cancel(); old }) { fail("cancelled load must not generate") }
        }
        first.join()
        assertTrue(pool.isLoaded("basic"))
        assertEquals(0, old.closes)
        basic(pool, {
            events += "cold check"
            assertEquals(1, old.closes)
            Engine(events, "retry")
        }) { assertFalse(it.ready) }
        assertEquals(listOf("close cancelled-init", "cold check"), events)
    }

    @Test fun `natural complete primes engine and later resident turn reuses without cold check`() = runBlocking {
        val pool = LocalNativeModelPool()
        val engine = Engine(mutableListOf(), "one")
        basic(pool, { engine }) {
            collectNative(it, Session({ callback -> callback.partial("4"); callback.complete() }))
        }
        basic(pool, { error("a primed engine must not reload") }) {
            assertSame(engine, it)
            assertTrue(it.ready)
            check(900 >= 900)
        }
        assertEquals(0, engine.closes)
    }

    @Test fun `native error emitted as value does not prime and late complete cannot override it`() = runBlocking {
        val pool = LocalNativeModelPool()
        val old = Engine(mutableListOf(), "failed")
        basic(pool, { old }) {
            val result = collectNative(it, Session({ callback ->
                callback.error(IllegalStateException("native failure"))
                callback.complete("late")
            }))
            assertTrue(result.single() is ModelResponse.Error)
        }
        assertFalse(old.ready)
        basic(pool, { Engine(mutableListOf(), "retry") }) { }
        assertEquals(1, old.closes)
    }

    @Test fun `first partial then cancellation waits for native acknowledgement before unprimed replacement`() = runBlocking {
        withTimeout(5000) {
            val pool = LocalNativeModelPool()
            val old = Engine(mutableListOf(), "cancelled-turn")
            val session = Session({ it.partial("partial") }, acknowledgeCancel = false)
            val first = launch { basic(pool, { old }) { collectNative(it, session) } }
            session.started.await()
            first.cancel()
            val attempting = CompletableDeferred<Unit>()
            val next = launch {
                attempting.complete(Unit)
                basic(pool, {
                    assertEquals(1, session.closes)
                    assertEquals(1, old.closes)
                    Engine(mutableListOf(), "next")
                }) { }
            }
            attempting.await()
            assertFalse(first.isCompleted)
            assertEquals(0, old.closes)
            assertFalse(old.ready)
            session.callback.complete()
            first.join()
            next.join()
            assertEquals(1, session.cancels)
            assertEquals(1, old.closes)
        }
    }

    @Test fun `sentence-cap synthesized complete does not prime unready engine`() = runBlocking {
        val pool = LocalNativeModelPool()
        val engine = Engine(mutableListOf(), "bounded")
        basic(pool, { engine }) {
            val result = collectNative(it, Session({ callback -> callback.partial("one. two. three.") })) {
                if (it is ModelResponse.Partial) throw SentenceCap()
            }
            assertTrue(result.last() is ModelResponse.Complete)
        }
        assertFalse(engine.ready)
    }

    @Test fun `native complete followed by session-close failure does not prime`() = runBlocking {
        val pool = LocalNativeModelPool()
        val engine = Engine(mutableListOf(), "close-error")
        val outcome = runCatching {
            basic(pool, { engine }) {
                collectNative(it, Session({ callback -> callback.complete("answer") }, failClose = true))
            }
        }
        assertTrue(outcome.isFailure)
        assertFalse(engine.ready)
    }

    @Test fun `downstream failure after native complete does not prime`() = runBlocking {
        val pool = LocalNativeModelPool()
        val engine = Engine(mutableListOf(), "consumer-error")
        val outcome = runCatching {
            basic(pool, { engine }) {
                collectNative(it, Session({ callback -> callback.complete("answer") })) { response ->
                    if (response is ModelResponse.Complete) error("consumer failed")
                }
            }
        }
        assertEquals("consumer failed", outcome.exceptionOrNull()?.message)
        assertFalse(engine.ready)
    }

    @Test fun `failed engine close retains ownership and blocks cold check or new allocation`() = runBlocking {
        val pool = LocalNativeModelPool()
        val old = Engine(mutableListOf(), "old").also { it.failClose = true }
        pool.withModel("basic", { old }) { }
        var attemptedColdCheck = false
        val result = runCatching {
            basic(pool, { attemptedColdCheck = true; Engine(mutableListOf(), "new") }) { }
        }
        assertEquals("close failed", result.exceptionOrNull()?.message)
        assertFalse(attemptedColdCheck)
        assertTrue(pool.isLoaded("basic"))
    }

    @Test fun `default generic reuse still preserves non-Basic initialized handles after cancellation`() = runBlocking {
        val pool = LocalNativeModelPool()
        val engine = Engine(mutableListOf(), "mediapipe")
        val first = launch {
            val owner = currentCoroutineContext().job
            pool.withModel("mediapipe", { owner.cancel(); engine }) { fail("cancelled") }
        }
        first.join()
        pool.withModel<Engine, Unit>("mediapipe", { error("default reuse must stay unchanged") }) {
            assertSame(engine, it)
        }
        assertEquals(0, engine.closes)
    }

    @Test fun `primed engine stays reusable after later cancellation`() = runBlocking {
        val pool = LocalNativeModelPool()
        val engine = Engine(mutableListOf(), "ready")
        basic(pool, { engine }) { collectNative(it, Session({ callback -> callback.complete("first") })) }
        val secondSession = Session()
        val second = launch { basic(pool, { error("reuse") }) { collectNative(it, secondSession) } }
        secondSession.started.await()
        second.cancel()
        second.join()
        assertTrue(engine.ready)
        basic(pool, { error("a later cancellation does not erase prior successful priming") }) { }
        assertEquals(0, engine.closes)
    }
}
