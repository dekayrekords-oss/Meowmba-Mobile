package com.example.meowmba.core.agent

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** System-wide estimates, not a promise that [availableBytes] can all be used
 * by this app. Android includes reclaimable memory and needs its own reserve. */
internal data class LocalSystemRam(
    val totalBytes: Long,
    val availableBytes: Long,
    val lowMemory: Boolean,
    val thresholdBytes: Long,
)

/** These metrics overlap and must not be added together. Native heap excludes
 * mmap weights; PSS is a sampled process estimate, not an allocation/peak cap. */
internal data class LocalOwnProcessRam(
    val pssBytes: Long,
    val nativeHeapAllocatedBytes: Long,
    val managedHeapUsedBytes: Long,
    val managedHeapLimitBytes: Long,
)

/** Raw callback hint only: UI_HIDDEN (20) is not numerically more severe than
 * RUNNING_CRITICAL (15). Most pressure levels and onLowMemory are not delivered
 * since API34. Fresh system sampling remains necessary on current Android. */
internal data class LocalRamTrimSignal(val level: Int?, val legacyLowMemory: Boolean = false)

internal data class LocalRamSnapshot(
    val sampledAtElapsedMs: Long,
    val system: LocalSystemRam?,
    val ownProcess: LocalOwnProcessRam?,
    /** Read-at time; the platform may itself return cached PSS data. */
    val ownProcessReadAtElapsedMs: Long?,
    val lastTrim: LocalRamTrimSignal?,
    val lastTrimAtElapsedMs: Long?,
    val systemReadFailed: Boolean,
    val ownProcessReadFailed: Boolean,
)

/** Injectable read-only boundary. There is intentionally no process catalog,
 * task killer, permissions request, model release, GC or settings mutation. */
internal interface LocalRamSampleSource {
    suspend fun readSystem(): LocalSystemRam
    suspend fun readOwnProcess(): LocalOwnProcessRam
    fun observeTrim(listener: (LocalRamTrimSignal) -> Unit): AutoCloseable
}

/** UI-only monitor. Admission must take a fresh sample under the model lease,
 * not reuse this cached overview. One instance supports several UI owners and
 * several collectors but runs at most one polling loop. Sampling only runs
 * while an owner is foreground AND snapshots has a subscriber. Repeated trim
 * callbacks/Refresh requests are conflated and cannot bypass [minimumSampleGapMs]
 * or the more expensive [ownProcessIntervalMs] rate limit.
 *
 * Owner.setForeground should follow STARTED/STOPPED and Owner.close should run
 * on disposal. close cancels the monitor; callback detachment runs in finally.
 * The owner scope should also end with the host lifecycle. No Activity is held
 * by the Android source, which normalizes to applicationContext.
 */
internal class LocalRamMonitor(
    private val source: LocalRamSampleSource,
    scope: CoroutineScope,
    private val clock: () -> Long,
    private val sampleDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val systemIntervalMs: Long = SYSTEM_INTERVAL_MS,
    private val ownProcessIntervalMs: Long = OWN_PROCESS_INTERVAL_MS,
    private val minimumSampleGapMs: Long = MINIMUM_SAMPLE_GAP_MS,
) : AutoCloseable {
    init {
        require(systemIntervalMs > 0 && ownProcessIntervalMs >= systemIntervalMs)
        require(minimumSampleGapMs in 1..systemIntervalMs)
    }

    private val lock = Any()
    private val owners = IdentityHashMap<Any, Boolean>()
    private val foregroundOwners = MutableStateFlow(0)
    private val mutableSnapshots = MutableStateFlow<LocalRamSnapshot?>(null)
    private val mutableMonitoring = MutableStateFlow(false)
    private val closed = AtomicBoolean(false)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private data class Trim(val signal: LocalRamTrimSignal, val atElapsedMs: Long)
    private val trim = AtomicReference<Trim?>(null)
    private var ownCache: LocalOwnProcessRam? = null
    private var ownReadAt: Long? = null
    private var lastOwnAttemptAt: Long? = null
    private var lastSystemAttemptAt: Long? = null

    val snapshots: StateFlow<LocalRamSnapshot?> = mutableSnapshots.asStateFlow()
    val isMonitoring: StateFlow<Boolean> = mutableMonitoring.asStateFlow()

    private val coordinator: Job = scope.launch {
        combine(foregroundOwners, mutableSnapshots.subscriptionCount) { foreground, subscribers ->
            foreground > 0 && subscribers > 0
        }.distinctUntilChanged().collectLatest { active ->
            if (active && !closed.get()) poll()
        }
    }

    fun acquire(): Owner = synchronized(lock) {
        check(!closed.get()) { "RAM monitor is closed" }
        val token = Any()
        owners[token] = false
        Owner(token)
    }

    inner class Owner internal constructor(private val token: Any) : AutoCloseable {
        private val released = AtomicBoolean(false)
        fun setForeground(foreground: Boolean) = synchronized(lock) {
            if (released.get() || closed.get() || !owners.containsKey(token)) return@synchronized
            owners[token] = foreground
            foregroundOwners.value = owners.values.count { it }
        }
        override fun close() = synchronized(lock) {
            if (released.compareAndSet(false, true)) {
                owners.remove(token)
                foregroundOwners.value = owners.values.count { it }
            }
        }
    }

    /** Requests a debounced system refresh; never forces a PSS scan. */
    fun requestSample() { if (!closed.get()) wake.trySend(Unit) }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(lock) { owners.clear(); foregroundOwners.value = 0 }
        coordinator.cancel()
        // Do not race a suspended receive with ClosedReceiveChannelException;
        // cancellation first acknowledges the old polling loop/callback lease.
        coordinator.invokeOnCompletion { wake.close() }
        mutableMonitoring.value = false
    }

    private suspend fun poll() {
        val accepting = AtomicBoolean(true)
        val registration = try {
            source.observeTrim { signal ->
                if (accepting.get() && !closed.get()) {
                    trim.set(Trim(signal, clock()))
                    wake.trySend(Unit)
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null } // Polling works even when callbacks are unavailable.
        mutableMonitoring.value = true
        try {
            var first = true
            while (currentCoroutineContext().isActive && !closed.get()) {
                if (!first) {
                    val remaining = remaining(lastSystemAttemptAt, systemIntervalMs)
                    if (remaining > 0) withTimeoutOrNull(remaining) { wake.receive() }
                }
                first = false
                val minimumWait = remaining(lastSystemAttemptAt, minimumSampleGapMs)
                if (minimumWait > 0) delay(minimumWait)
                // Discard all coalesced notifications before this new sample.
                wake.tryReceive()
                currentCoroutineContext().ensureActive()
                if (closed.get()) break
                val attemptedAt = clock()
                lastSystemAttemptAt = attemptedAt
                var systemFailed = false
                val system = try {
                    withContext(sampleDispatcher) { source.readSystem() }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { systemFailed = true; null }
                currentCoroutineContext().ensureActive()
                var ownFailed = false
                if (remaining(lastOwnAttemptAt, ownProcessIntervalMs) == 0L) {
                    lastOwnAttemptAt = clock()
                    try {
                        val measured = withContext(sampleDispatcher) { source.readOwnProcess() }
                        currentCoroutineContext().ensureActive()
                        ownCache = measured
                        ownReadAt = clock()
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { ownFailed = true }
                }
                currentCoroutineContext().ensureActive()
                if (closed.get()) break
                val hint = trim.get()
                mutableSnapshots.value = LocalRamSnapshot(
                    sampledAtElapsedMs = clock(), system = system,
                    ownProcess = ownCache, ownProcessReadAtElapsedMs = ownReadAt,
                    lastTrim = hint?.signal, lastTrimAtElapsedMs = hint?.atElapsedMs,
                    systemReadFailed = systemFailed, ownProcessReadFailed = ownFailed,
                )
            }
        } finally {
            accepting.set(false)
            // Android source clears its listener reference before unregistering,
            // so even a failed unregister cannot retain this monitor/callback.
            try { registration?.close() } catch (_: Exception) { }
            mutableMonitoring.value = false
        }
    }

    private fun remaining(previous: Long?, interval: Long): Long {
        if (previous == null) return 0
        val elapsed = clock() - previous
        // elapsedRealtime is monotonic; an injected/reset clock must not cause
        // rapid resampling or negative delays.
        return if (elapsed < 0) interval else (interval - elapsed).coerceAtLeast(0)
    }

    companion object {
        const val SYSTEM_INTERVAL_MS = 5_000L
        const val OWN_PROCESS_INTERVAL_MS = 30_000L
        const val MINIMUM_SAMPLE_GAP_MS = 1_000L

        fun android(context: Context, scope: CoroutineScope): LocalRamMonitor = LocalRamMonitor(
            source = AndroidLocalRamSource(checkNotNull(context.applicationContext) {
                "Application context is unavailable for the RAM overview"
            }),
            scope = scope, clock = SystemClock::elapsedRealtime,
        )
    }
}

/** Android Q restricts other-process memory queries to the caller's UID. Query
 * exactly our PID, never enumerate apps or request UsageStats/DUMP privileges.
 * ActivityManager's PSS can be platform-cached; the UI must call it an estimate.
 */
private class AndroidLocalRamSource(private val context: Context) : LocalRamSampleSource {
    private val manager get() = checkNotNull(context.getSystemService(ActivityManager::class.java))
    override suspend fun readSystem(): LocalSystemRam {
        val info = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        return LocalSystemRam(info.totalMem, info.availMem, info.lowMemory, info.threshold)
    }
    override suspend fun readOwnProcess(): LocalOwnProcessRam {
        val info = manager.getProcessMemoryInfo(intArrayOf(Process.myPid())).singleOrNull()
            ?: error("Own process memory is unavailable")
        val runtime = Runtime.getRuntime()
        return LocalOwnProcessRam(
            pssBytes = info.totalPss.toLong() * 1024,
            nativeHeapAllocatedBytes = Debug.getNativeHeapAllocatedSize(),
            managedHeapUsedBytes = (runtime.totalMemory() - runtime.freeMemory()).coerceAtLeast(0),
            managedHeapLimitBytes = runtime.maxMemory(),
        )
    }
    override fun observeTrim(listener: (LocalRamTrimSignal) -> Unit): AutoCloseable {
        val target = AtomicReference<((LocalRamTrimSignal) -> Unit)?>(listener)
        val callback = object : ComponentCallbacks2 {
            override fun onConfigurationChanged(newConfig: Configuration) = Unit
            override fun onTrimMemory(level: Int) { target.get()?.invoke(LocalRamTrimSignal(level)) }
            @Deprecated("Legacy callback; modern Android does not deliver it")
            override fun onLowMemory() { target.get()?.invoke(LocalRamTrimSignal(null, legacyLowMemory = true)) }
        }
        context.registerComponentCallbacks(callback)
        return AutoCloseable {
            if (target.getAndSet(null) != null) context.unregisterComponentCallbacks(callback)
        }
    }
}
