package com.example.meowmba

import android.app.ActivityManager
import android.content.ComponentCallbacks
import android.content.Context
import android.os.Debug
import android.os.Process
import com.example.meowmba.core.agent.LocalOwnProcessRam
import com.example.meowmba.core.agent.LocalRamMonitor
import com.example.meowmba.core.agent.LocalRamSampleSource
import com.example.meowmba.core.agent.LocalRamSnapshot
import com.example.meowmba.core.agent.LocalRamTrimSignal
import com.example.meowmba.core.agent.LocalSystemRam
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentCaptor
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
class LocalRamMonitorTest {
    private class Source : LocalRamSampleSource {
        var systemReads = 0
        var ownReads = 0
        var registrations = 0
        var unregistrations = 0
        var systemFails = false
        var ownFails = false
        var registrationFails = false
        var listener: ((LocalRamTrimSignal) -> Unit)? = null
        var firstReadGate: CompletableDeferred<Unit>? = null
        var concurrentReads = 0
        var maxConcurrentReads = 0
        override suspend fun readSystem(): LocalSystemRam {
            val sequence = ++systemReads
            concurrentReads++
            maxConcurrentReads = maxOf(maxConcurrentReads, concurrentReads)
            try {
                if (sequence == 1) firstReadGate?.let { withContext(NonCancellable) { it.await() } }
                if (systemFails) error("synthetic system sampling failure")
                return LocalSystemRam(8L * 1024 * 1024 * 1024, sequence.toLong(), false, 900)
            } finally { concurrentReads-- }
        }
        override suspend fun readOwnProcess(): LocalOwnProcessRam {
            ownReads++
            if (ownFails) error("synthetic own-process sampling failure")
            return LocalOwnProcessRam(100, 40, 20, 256)
        }
        override fun observeTrim(listener: (LocalRamTrimSignal) -> Unit): AutoCloseable {
            if (registrationFails) error("synthetic callback registration failure")
            registrations++
            this.listener = listener
            var closed = false
            return AutoCloseable {
                if (!closed) { closed = true; unregistrations++; this.listener = null }
            }
        }
    }

    private fun TestScope.monitor(source: Source) = LocalRamMonitor(
        source, backgroundScope, { testScheduler.currentTime }, StandardTestDispatcher(testScheduler),
    )

    @Test fun samplingRequiresBothForegroundOwnerAndSnapshotSubscriber() = runTest {
        val source = Source()
        val monitor = monitor(source)
        runCurrent()
        assertEquals(0, source.systemReads)
        val owner = monitor.acquire()
        owner.setForeground(true)
        runCurrent()
        assertEquals(0, source.systemReads)
        owner.setForeground(false)
        val collector = backgroundScope.launch { monitor.snapshots.collect() }
        runCurrent()
        assertEquals(0, source.systemReads)
        owner.setForeground(true)
        runCurrent()
        assertEquals(1, source.systemReads)
        assertEquals(1, source.ownReads)
        assertTrue(monitor.isMonitoring.value)
        collector.cancel(); owner.close(); monitor.close(); runCurrent()
    }

    @Test fun concurrentOwnersAndCollectorsShareOneLoopAndLastForegroundExitStopsIt() = runTest {
        val source = Source()
        val monitor = monitor(source)
        val first = monitor.acquire()
        val second = monitor.acquire()
        val collectors = List(2) { backgroundScope.launch { monitor.snapshots.collect() } }
        first.setForeground(true); second.setForeground(true); runCurrent()
        assertEquals(1, source.systemReads)
        assertEquals(1, source.registrations)
        advanceTimeBy(5_000); runCurrent()
        assertEquals(2, source.systemReads)
        assertEquals(1, source.ownReads)
        first.close(); first.close(); runCurrent()
        assertTrue(monitor.isMonitoring.value)
        assertEquals(0, source.unregistrations)
        second.setForeground(false); runCurrent()
        assertEquals(1, source.unregistrations)
        assertFalse(monitor.isMonitoring.value)
        advanceTimeBy(60_000); runCurrent()
        assertEquals(2, source.systemReads)
        second.close(); collectors.forEach { it.cancel() }; monitor.close(); runCurrent()
    }

    @Test fun losingAllSubscribersStopsPollingAndResumeKeepsPssRateLimit() = runTest {
        val source = Source()
        val monitor = monitor(source)
        val owner = monitor.acquire()
        owner.setForeground(true)
        val first = backgroundScope.launch { monitor.snapshots.collect() }
        runCurrent()
        first.cancel(); runCurrent()
        assertFalse(monitor.isMonitoring.value)
        assertEquals(1, source.unregistrations)
        advanceTimeBy(5_000); runCurrent()
        val second = backgroundScope.launch { monitor.snapshots.collect() }
        runCurrent()
        assertEquals(2, source.systemReads)
        assertEquals(1, source.ownReads)
        assertEquals(0L, monitor.snapshots.value?.ownProcessReadAtElapsedMs)
        assertEquals(2, source.registrations)
        second.cancel(); owner.close(); monitor.close(); runCurrent()
        assertEquals(2, source.unregistrations)
    }

    @Test fun processPssIsCachedForThirtySecondsWhileSystemSamplesEveryFive() = runTest {
        val source = Source()
        val monitor = monitor(source)
        val owner = monitor.acquire()
        val collector = backgroundScope.launch { monitor.snapshots.collect() }
        owner.setForeground(true); runCurrent()
        advanceTimeBy(29_999); runCurrent()
        assertEquals(6, source.systemReads)
        assertEquals(1, source.ownReads)
        assertEquals(0L, monitor.snapshots.value?.ownProcessReadAtElapsedMs)
        advanceTimeBy(1); runCurrent()
        assertEquals(7, source.systemReads)
        assertEquals(2, source.ownReads)
        assertEquals(30_000L, monitor.snapshots.value?.ownProcessReadAtElapsedMs)
        owner.close(); collector.cancel(); monitor.close(); runCurrent()
    }

    @Test fun trimAndManualRefreshBurstsAreConflatedAndDoNotForcePss() = runTest {
        val source = Source()
        val monitor = monitor(source)
        val owner = monitor.acquire()
        val collector = backgroundScope.launch { monitor.snapshots.collect() }
        owner.setForeground(true); runCurrent()
        repeat(100) {
            source.listener!!.invoke(LocalRamTrimSignal(20))
            monitor.requestSample()
        }
        runCurrent()
        assertEquals(1, source.systemReads)
        advanceTimeBy(999); runCurrent()
        assertEquals(1, source.systemReads)
        advanceTimeBy(1); runCurrent()
        assertEquals(2, source.systemReads)
        assertEquals(1, source.ownReads)
        assertEquals(LocalRamTrimSignal(20), monitor.snapshots.value?.lastTrim)
        assertEquals(false, monitor.snapshots.value?.system?.lowMemory)
        advanceTimeBy(4_999); runCurrent()
        assertEquals(2, source.systemReads)
        owner.close(); collector.cancel(); monitor.close(); runCurrent()
    }

    @Test fun detachedTrimCallbacksCannotUpdateLaterOwnerOrRestartSampling() = runTest {
        val source = Source()
        val monitor = monitor(source)
        val first = monitor.acquire()
        val collector = backgroundScope.launch { monitor.snapshots.collect() }
        first.setForeground(true); runCurrent()
        val stale = source.listener!!
        first.close(); runCurrent()
        stale(LocalRamTrimSignal(15))
        advanceTimeBy(5_000); runCurrent()
        assertEquals(1, source.systemReads)
        val second = monitor.acquire()
        second.setForeground(true); runCurrent()
        assertEquals(2, source.systemReads)
        assertNull(monitor.snapshots.value?.lastTrim)
        second.close(); collector.cancel(); monitor.close(); runCurrent()
    }

    @Test fun sourceFailuresStayUnknownAndDoNotCauseFastRetryLoops() = runTest {
        val source = Source().apply { systemFails = true; ownFails = true }
        val monitor = monitor(source)
        val owner = monitor.acquire()
        val collector = backgroundScope.launch { monitor.snapshots.collect() }
        owner.setForeground(true); runCurrent()
        assertNull(monitor.snapshots.value?.system)
        assertNull(monitor.snapshots.value?.ownProcess)
        assertTrue(monitor.snapshots.value!!.systemReadFailed)
        assertTrue(monitor.snapshots.value!!.ownProcessReadFailed)
        source.systemFails = false; source.ownFails = false
        advanceTimeBy(5_000); runCurrent()
        assertNotNull(monitor.snapshots.value?.system)
        assertNull(monitor.snapshots.value?.ownProcess)
        assertEquals(2, source.systemReads)
        assertEquals(1, source.ownReads)
        advanceTimeBy(25_000); runCurrent()
        assertNotNull(monitor.snapshots.value?.ownProcess)
        assertEquals(2, source.ownReads)
        owner.close(); collector.cancel(); monitor.close(); runCurrent()
    }

    @Test fun cancellationAcknowledgesInFlightReadBeforeNewForegroundPollAndFencesOldResult() = runTest {
        val gate = CompletableDeferred<Unit>()
        val source = Source().apply { firstReadGate = gate }
        val monitor = monitor(source)
        val owner = monitor.acquire()
        val snapshots = mutableListOf<LocalRamSnapshot>()
        val collector = backgroundScope.launch { monitor.snapshots.collect { if (it != null) snapshots += it } }
        owner.setForeground(true); runCurrent()
        assertEquals(1, source.systemReads)
        owner.setForeground(false); runCurrent()
        owner.setForeground(true); runCurrent()
        assertEquals(1, source.systemReads)
        assertNull(monitor.snapshots.value)
        gate.complete(Unit); runCurrent()
        // Restart respects the minimum sample gap, even when the old read
        // cancelled before publishing a value.
        advanceTimeBy(1_000); runCurrent()
        assertEquals(2, source.systemReads)
        assertEquals(1, source.maxConcurrentReads)
        assertTrue(snapshots.isNotEmpty())
        assertTrue(snapshots.all { it.system?.availableBytes == 2L })
        owner.close(); collector.cancel(); monitor.close(); runCurrent()
    }

    @Test fun callbackRegistrationFailureDoesNotDisableSupportedSystemSampling() = runTest {
        val source = Source().apply { registrationFails = true }
        val monitor = monitor(source)
        val owner = monitor.acquire()
        val collector = backgroundScope.launch { monitor.snapshots.collect() }
        owner.setForeground(true); runCurrent()
        assertEquals(1, source.systemReads)
        assertEquals(1, source.ownReads)
        assertNotNull(monitor.snapshots.value?.system)
        owner.close(); collector.cancel(); monitor.close(); runCurrent()
    }

    @Test fun finalCloseIsIdempotentAndRejectsNewOwnersWithoutAnyFurtherReads() = runTest {
        val source = Source()
        val monitor = monitor(source)
        val owner = monitor.acquire()
        val collector = backgroundScope.launch { monitor.snapshots.collect() }
        owner.setForeground(true); runCurrent()
        monitor.close(); monitor.close(); owner.close(); runCurrent()
        assertEquals(1, source.unregistrations)
        assertFalse(monitor.isMonitoring.value)
        monitor.requestSample()
        advanceTimeBy(60_000); runCurrent()
        assertEquals(1, source.systemReads)
        try { monitor.acquire(); fail("A closed monitor accepted a new owner") }
        catch (_: IllegalStateException) { }
        collector.cancel(); runCurrent()
    }
}

/** Platform boundary only; no real app/database, other PID, account or UI. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class LocalRamMonitorAndroidTest {
    @Test fun factoryUsesOnlyApplicationContextAndOwnPidAndDetachesExactCallback(): Unit = runBlocking {
        val host = mock(Context::class.java)
        val application = mock(Context::class.java)
        val manager = mock(ActivityManager::class.java)
        `when`(host.applicationContext).thenReturn(application)
        `when`(application.getSystemService(ActivityManager::class.java)).thenReturn(manager)
        doAnswer { call ->
            call.getArgument<ActivityManager.MemoryInfo>(0).apply {
                totalMem = 5L * 1024 * 1024 * 1024
                availMem = 2L * 1024 * 1024 * 1024
                threshold = 512L * 1024 * 1024
                lowMemory = false
            }
            null
        }.`when`(manager).getMemoryInfo(any(ActivityManager.MemoryInfo::class.java))
        `when`(manager.getProcessMemoryInfo(any(IntArray::class.java)))
            .thenReturn(arrayOf(Debug.MemoryInfo()))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val monitor = LocalRamMonitor.android(host, scope)
        val owner = monitor.acquire()
        try {
            owner.setForeground(true)
            val sample = withTimeout(5_000) { monitor.snapshots.filterNotNull().first() }
            assertEquals(5L * 1024 * 1024 * 1024, sample.system?.totalBytes)
            assertEquals(2L * 1024 * 1024 * 1024, sample.system?.availableBytes)
            assertEquals(512L * 1024 * 1024, sample.system?.thresholdBytes)
            assertEquals(false, sample.system?.lowMemory)
            assertNotNull(sample.ownProcess)
            assertFalse(sample.ownProcessReadFailed)
            val pid = ArgumentCaptor.forClass(IntArray::class.java)
            verify(manager).getProcessMemoryInfo(pid.capture())
            assertArrayEquals(intArrayOf(Process.myPid()), pid.value)
            val callback = ArgumentCaptor.forClass(ComponentCallbacks::class.java)
            verify(application).registerComponentCallbacks(callback.capture())
            withTimeout(5_000) { monitor.isMonitoring.first { !it } }
            verify(application).unregisterComponentCallbacks(same(callback.value))
            verify(host).applicationContext
            verifyNoMoreInteractions(host)
        } finally {
            owner.close(); monitor.close(); scope.cancel()
        }
    }

    @Test fun missingApplicationContextFailsBeforeRegisteringOrRetainingHost() {
        val host = mock(Context::class.java)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            try { LocalRamMonitor.android(host, scope); fail("Host context was used as an application fallback") }
            catch (_: IllegalStateException) { }
            verify(host).applicationContext
            verifyNoMoreInteractions(host)
        } finally { scope.cancel() }
    }
}
