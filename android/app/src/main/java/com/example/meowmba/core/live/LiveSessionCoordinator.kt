package com.example.meowmba.core.live

import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

/** One session owns capture, playback and transport; every exit releases all three. */
class LiveSessionCoordinator(
    private val provider: LiveSessionProvider,
    private val capture: PcmCapture,
    private val playback: PcmPlayback,
    private val scope: CoroutineScope,
    private val authorized: () -> Boolean = { true },
    private val nowMs: () -> Long = { SystemClock.elapsedRealtime() },
) {
    private val _state = MutableStateFlow(if (provider.configured) LiveState.IDLE else LiveState.UNCONFIGURED)
    val state = _state.asStateFlow()
    private val _events = MutableSharedFlow<LiveEvent>(extraBufferCapacity = 32)
    val events = _events.asSharedFlow()
    private val commands = Mutex()
    private val sequence = AtomicLong()
    private val epoch = AtomicLong()
    @Volatile private var transport: LiveTransport? = null
    private var job: Job? = null
    private var captureJob: Job? = null
    private var sessionScope: CoroutineScope? = null
    private var sessionStartMs = 0L

    suspend fun start(): Boolean = commands.withLock {
        if (!scope.isActive || !provider.configured || !authorized() || job?.isActive == true) return@withLock false
        _state.value = LiveState.CONNECTING
        val generation = epoch.incrementAndGet()
        var connected: LiveTransport? = null
        try {
            connected = provider.connect(capture.format)
            if (!scope.isActive || !authorized() || generation != epoch.get()) {
                connected.close(); _state.value = LiveState.STOPPED; return@withLock false
            }
            val t = connected
            transport = t
            // The bridge starts its relative clock immediately before ready.
            sessionStartMs = nowMs(); sequence.set(0)
            _state.value = LiveState.ACTIVE
            job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    coroutineScope {
                        sessionScope = this
                        launch {
                            t.events.collect { event ->
                                if (generation != epoch.get()) return@collect
                                _events.emit(event)
                                if (event is LiveEvent.ModelAudio) playback.play(event.frame)
                                if (event is LiveEvent.Error) error(event.message)
                            }
                            error("Duplex host disconnected")
                        }
                        startCapture(t, generation)
                        while (isActive) {
                            delay(50)
                            check(authorized()) { "Microphone authorization ended" }
                        }
                    }
                } catch (e: CancellationException) {
                    if (_state.value != LiveState.FAILED) _state.value = LiveState.STOPPED
                    throw e
                } catch (e: Throwable) {
                    _state.value = LiveState.FAILED
                    _events.tryEmit(LiveEvent.Error(e.message ?: "Duplex session failed", nowMs()))
                } finally {
                    withContext(NonCancellable) {
                        capture.stop(); playback.stop()
                        runCatching { t.close() }; playback.release()
                        if (transport === t) transport = null
                        sessionScope = null; captureJob = null
                        if (_state.value != LiveState.FAILED) _state.value = LiveState.STOPPED
                    }
                }
            }
            true
        } catch (e: Throwable) {
            withContext(NonCancellable) { runCatching { connected?.close() }; capture.stop(); playback.stop(); playback.release() }
            _state.value = if (e is CancellationException) LiveState.STOPPED else LiveState.FAILED
            if (e is CancellationException) throw e
            _events.tryEmit(LiveEvent.Error(e.message ?: "Duplex connection failed", nowMs()))
            false
        }
    }
    private fun CoroutineScope.startCapture(t: LiveTransport, generation: Long) {
        capture.reset()
        captureJob = launch {
            capture.frames().collect { frame ->
                check(authorized()) { "Microphone authorization ended" }
                if (generation == epoch.get() && _state.value == LiveState.ACTIVE) {
                    require(frame.samples.size in 1..4800) { "Audio frame exceeds the session bound" }
                    t.sendAudio(frame.copy(sequence = sequence.getAndIncrement(), timestampMs = nowMs() - sessionStartMs))
                }
            }
            if (_state.value == LiveState.ACTIVE) error("Microphone capture ended")
        }
    }
    suspend fun mute(muted: Boolean) = commands.withLock {
        val t = transport ?: return@withLock
        if (_state.value !in setOf(LiveState.ACTIVE, LiveState.MUTED)) return@withLock
        if (muted) {
            _state.value = LiveState.MUTED
            capture.stop(); captureJob?.cancelAndJoin(); captureJob = null
            t.setMuted(true)
        } else {
            check(authorized()) { "Microphone authorization ended" }
            t.setMuted(false)
            _state.value = LiveState.ACTIVE
            sessionScope?.startCapture(t, epoch.get())
        }
    }
    suspend fun interrupt() {
        playback.stop() // Must precede any network suspension.
        _events.tryEmit(LiveEvent.Interrupted(nowMs()))
        transport?.interrupt()
    }
    /** Safe even after the owner scope has been cancelled. Cleanup retains transport. */
    fun cancelNow() { epoch.incrementAndGet(); capture.stop(); playback.stop(); job?.cancel() }
    suspend fun stop() = commands.withLock {
        if (_state.value != LiveState.FAILED) _state.value = LiveState.STOPPING
        cancelNow()
        withContext(NonCancellable) {
            job?.join(); job = null
            runCatching { transport?.close() }; transport = null
            playback.release()
        }
        if (_state.value != LiveState.FAILED) _state.value = LiveState.STOPPED
    }
    suspend fun publishVisual(gazeX: Float, gazeY: Float, luma: Float, ttlMs: Long = 500) {
        throw UnsupportedOperationException("This speech host does not accept visual input; camera observations stay local")
    }
}
