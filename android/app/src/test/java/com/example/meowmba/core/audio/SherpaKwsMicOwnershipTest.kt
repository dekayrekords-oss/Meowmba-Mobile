package com.example.meowmba.core.audio

import android.content.Context
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito.*

/** Real KWS ownership adapter, without starting capture or allocating JNI.
 * A held Main queue reproduces a lease arriving during final acknowledgement. */
@OptIn(ExperimentalCoroutinesApi::class)
class SherpaKwsMicOwnershipTest {
    private class HeldMain : CoroutineDispatcher() {
        val pending = LinkedBlockingQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { pending.add(block) }
        fun next(): Runnable = checkNotNull(pending.poll(5, TimeUnit.SECONDS)) { "Main acknowledgement did not arrive" }
    }
    private class Fixture : AutoCloseable {
        val main = HeldMain()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val logs = mockStatic(Log::class.java)
        val engine: SherpaKwsEngine
        init {
            Dispatchers.setMain(main)
            MicOwner.resetForTest()
            val context = mock(Context::class.java)
            `when`(context.applicationContext).thenReturn(context)
            engine = SherpaKwsEngine(context, scope, "synthetic")
            // Reserve bookkeeping only. No spotter, stream or recorder exists.
            val owner = field("cleanupOwner") as NativeAudioCleanupOwner
            owner.beforeNativeAllocation()
        }
        fun field(name: String): Any? = SherpaKwsEngine::class.java.getDeclaredField(name).apply { isAccessible = true }.get(engine)
        fun acknowledgement(): Deferred<Unit> {
            val state = checkNotNull(field("captureAcknowledgement"))
            @Suppress("UNCHECKED_CAST")
            return state.javaClass.getDeclaredField("task").apply { isAccessible = true }.get(state) as Deferred<Unit>
        }
        fun await(task: Deferred<Unit>) = runBlocking { withTimeout(5_000) { task.await() } }
        override fun close() {
            runBlocking {
                withTimeout(5_000) {
                    val released = async(Dispatchers.Default) { engine.releaseAndAwait() }
                    while (!released.isCompleted) { main.pending.poll()?.run(); delay(1) }
                    released.await()
                }
            }
            scope.cancel(); MicOwner.resetForTest(); Dispatchers.resetMain(); logs.close()
        }
    }

    @Test fun lateSameLeaseGetsFollowingAcknowledgementAndOldPassCannotClearIt() {
        Fixture().use { f ->
            val lease = "synthetic-mic-lease"
            assertTrue(MicOwner.acquire(lease))
            f.engine.stopAndReleaseMicLease(lease)
            val first = f.acknowledgement()
            val firstMain = f.main.next() // Native close is done; Main release is held.
            f.engine.stopAndReleaseMicLease(lease)
            val second = f.acknowledgement()
            assertNotSame(first, second)
            f.engine.start()
            assertFalse(f.engine.isRunning.value)
            firstMain.run()
            f.await(first)
            assertNotNull("Old pass must not clear the newer lease request", f.field("micLeaseToRelease"))
            f.main.next().run()
            f.await(second)
            assertNull(f.field("micLeaseToRelease"))
            assertNull(MicOwner.current)
        }
    }

    @Test fun timeoutLeavesLeaseHeldUntilActualMainAcknowledgement() {
        Fixture().use { f ->
            val lease = "synthetic-timeout"
            assertTrue(MicOwner.acquire(lease))
            val acknowledged = runBlocking { f.engine.stopAndAwaitMicLease(lease, 20) }
            assertFalse(acknowledged)
            assertEquals(lease, MicOwner.current)
            assertFalse(f.acknowledgement().isCompleted)
            f.main.next().run()
            f.await(f.acknowledgement())
            assertNull(MicOwner.current)
        }
    }

    @Test fun failedAcknowledgementBlocksRestartEvenAfterItsJobCompleted() {
        Fixture().use { f ->
            f.engine.stopAndReleaseMicLease("synthetic-failed")
            f.main.next().run()
            f.await(f.acknowledgement())
            val state = checkNotNull(f.field("captureAcknowledgement"))
            val failed = CompletableDeferred<Unit>().apply { completeExceptionally(IllegalStateException("injected close failure")) }
            state.javaClass.getDeclaredField("task").apply { isAccessible = true }.set(state, failed)
            f.engine.start()
            assertFalse(f.engine.isRunning.value)
        }
    }
}
