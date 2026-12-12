package com.example.meowmba.core.live

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

class LiveSessionCoordinatorTest {
    private class Capture : PcmCapture {
        override val format = PcmFormat()
        var stopped = false; var starts = 0
        val source = MutableSharedFlow<PcmFrame>(extraBufferCapacity = 4)
        override suspend fun frames(): Flow<PcmFrame> { starts++; return source }
        override fun stop() { stopped = true }
    }
    private class Playback : PcmPlayback {
        var stopped = false; var released = false
        override suspend fun play(frame: PcmFrame) {}
        override fun stop() { stopped = true }
        override fun release() { released = true }
    }
    private class Transport : LiveTransport {
        override val events = MutableSharedFlow<LiveEvent>()
        var closed = false; var mute = false; var blockInterrupt: CompletableDeferred<Unit>? = null
        override suspend fun sendAudio(frame: PcmFrame) {}
        override suspend fun sendVisual(event: LiveEvent.VisualAttention) {}
        override suspend fun setMuted(muted: Boolean) { mute = muted }
        override suspend fun interrupt() { blockInterrupt?.await() }
        override suspend fun close() { closed = true }
    }
    @Test fun revocationWithoutAnyAudioStopsAllResources() = runTest {
        val c = Capture(); val p = Playback(); val t = Transport(); var allowed = true
        val x = LiveSessionCoordinator(object : LiveSessionProvider { override val configured = true; override suspend fun connect(format: PcmFormat) = t }, c, p, backgroundScope, { allowed }, { testScheduler.currentTime })
        assertTrue(x.start()); runCurrent(); allowed = false; advanceTimeBy(60); runCurrent()
        assertEquals(LiveState.FAILED, x.state.value); assertTrue(c.stopped && p.stopped && p.released && t.closed)
    }
    @Test fun interruptionStopsPlaybackBeforeNetworkReturns() = runTest {
        val c = Capture(); val p = Playback(); val t = Transport(); t.blockInterrupt = CompletableDeferred()
        val x = LiveSessionCoordinator(object : LiveSessionProvider { override val configured = true; override suspend fun connect(format: PcmFormat) = t }, c, p, backgroundScope, nowMs = { testScheduler.currentTime })
        x.start(); runCurrent(); val interrupt = launch { x.interrupt() }; runCurrent()
        assertTrue(p.stopped); assertFalse(interrupt.isCompleted); t.blockInterrupt!!.complete(Unit); interrupt.join(); x.stop()
    }
    @Test fun muteStopsCaptureAndUnmuteStartsNewCapture() = runTest {
        val c = Capture(); val p = Playback(); val t = Transport()
        val x = LiveSessionCoordinator(object : LiveSessionProvider { override val configured = true; override suspend fun connect(format: PcmFormat) = t }, c, p, backgroundScope, nowMs = { testScheduler.currentTime })
        x.start(); runCurrent(); assertEquals(1, c.starts)
        x.mute(true); assertTrue(c.stopped && t.mute); assertEquals(LiveState.MUTED, x.state.value)
        x.mute(false); runCurrent(); assertEquals(2, c.starts); assertFalse(t.mute); x.stop()
    }
    @Test fun parentCancellationClosesTransportAndReleasesPlayback() = runTest {
        val parent = Job(); val owned = CoroutineScope(coroutineContext + parent)
        val c = Capture(); val p = Playback(); val t = Transport()
        val x = LiveSessionCoordinator(object : LiveSessionProvider { override val configured = true; override suspend fun connect(format: PcmFormat) = t }, c, p, owned, nowMs = { testScheduler.currentTime })
        x.start(); runCurrent(); parent.cancel(); parent.join()
        assertTrue(c.stopped && p.released && t.closed); assertEquals(LiveState.STOPPED, x.state.value)
    }
    @Test fun cancelImmediatelyAfterConnectCannotSkipCleanup() = runTest {
        val c = Capture(); val p = Playback(); val t = Transport()
        val x = LiveSessionCoordinator(object : LiveSessionProvider { override val configured = true; override suspend fun connect(format: PcmFormat) = t }, c, p, backgroundScope, nowMs = { testScheduler.currentTime })
        x.start(); x.cancelNow(); runCurrent()
        assertTrue(t.closed && p.released); assertEquals(LiveState.STOPPED, x.state.value)
    }
    @Test fun wireRequiresTypedReadyAndBoundedMonotonicFrames() {
        LiveWire.ready("""{"type": "ready", "sessionId": "edb98548-2bf9-41f8-ae75-736af6f9c181", "sampleRate":24000,"channels":1,"encoding":"pcm_s16le","supportsVisual":false}""")
        assertThrows(IllegalArgumentException::class.java) { LiveWire.ready("""{"type":"ready","sampleRate":24000}""") }
        val frame = PcmFrame(1, 100, shortArrayOf(-1, 32767), PcmFormat())
        assertArrayEquals(frame.samples, LiveWire.pcm(LiveWire.bytes(frame), 0, 100, PcmFormat()).samples)
        assertThrows(IllegalArgumentException::class.java) { LiveWire.pcm(LiveWire.bytes(frame), 1, 100, PcmFormat()) }
        assertThrows(IllegalArgumentException::class.java) { LiveWire.pcm(LiveWire.bytes(frame), 0, 4000, PcmFormat()) }
    }
}
