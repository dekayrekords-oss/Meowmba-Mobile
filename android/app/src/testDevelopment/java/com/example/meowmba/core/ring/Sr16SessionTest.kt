package com.example.meowmba.core.ring

import org.junit.Assert.*
import org.junit.Test

class Sr16SessionTest {
    private class Harness(writeBytes: Int = 20) {
        val writes = mutableListOf<ByteArray>()
        val timers = mutableListOf<() -> Unit>()
        val published = mutableListOf<Sr16Frame>()
        val failures = mutableListOf<String>()
        val session = Sr16Session({ writes += it; true }, { _, action -> timers += action; { timers.remove(action); Unit } }, { published += it }, { _, _ -> }, { failures += it }, { writeBytes })
        fun response(body: ByteArray) = session.receive(Sr16Protocol.frame(body, 17))
    }
    @Test fun writeCompletionDoesNotConfirmCommandAndRepliesMayArriveFirst() {
        val h = Harness(); var completed = false
        h.session.request(Sr16Protocol.query(3), "battery") { completed = it != null }
        h.response(Sr16Protocol.body(2, 3, 16, 99))
        assertFalse(completed)
        h.session.onWrite(true); assertTrue(completed)
    }
    @Test fun packetWritesAreChunkedSeriallyAndUnrelatedResponsesDoNotReleaseQueue() {
        val h = Harness(); var result: ByteArray? = null
        val body = Sr16Protocol.notification("app", "Title", "x".repeat(70), java.time.LocalDateTime.now())
        h.session.request(body, "text") { result = it }
        h.session.request(Sr16Protocol.query(3), "battery")
        assertEquals(1, h.writes.size)
        repeat((body.size + 6 + 19) / 20) { h.session.onWrite(true) }
        assertTrue(h.writes.all { it.size <= 20 })
        val before = h.writes.size
        h.response(Sr16Protocol.body(2, 3, 16, 100)); assertEquals(before, h.writes.size); assertNull(result)
        h.response(Sr16Protocol.body(4, 1, 0, 0)); assertNotNull(result); assertEquals(before + 1, h.writes.size)
    }
    @Test fun timeoutClosesTransportInsteadOfReusingOutstandingWrite() {
        val h = Harness()
        h.session.request(Sr16Protocol.query(3), "battery")
        h.session.request(Sr16Protocol.query(100), "input")
        h.timers.first().invoke()
        assertEquals(1, h.failures.size); assertEquals(1, h.writes.size)
        h.session.onWrite(true); assertEquals(1, h.writes.size)
    }
    @Test fun sr16DisplayNotificationUsesOneNegotiatedWrite() {
        val h = Harness(182)
        val body = Sr16Protocol.notification("app", "Meowmba", "é".repeat(200), java.time.LocalDateTime.now(), 102)
        h.session.request(body, "display")
        assertEquals(1, h.writes.size)
        assertEquals(182, h.writes.single().size)
        assertArrayEquals(body, Sr16Decoder().receive(h.writes.single()).single().body)
        h.session.onWrite(true)
        assertEquals(1, h.writes.size)
        h.response(Sr16Protocol.body(4, 1, 0))
        assertTrue(h.failures.isEmpty())
    }
    @Test fun unsolicitedGestureIsAcknowledgedWhileAQueryWaitsWithoutStealingItsResponse() {
        val h = Harness(); var complete = false
        h.session.request(Sr16Protocol.query(3), "battery") { complete = it != null }
        h.session.receive(Sr16Protocol.frame(Sr16Protocol.body(4, 2, 0, 3)))
        assertEquals(1, h.writes.size)
        h.session.onWrite(true)
        val ack = Sr16Decoder().receive(h.writes.last()).single()
        assertEquals(17, ack.direction); assertArrayEquals(Sr16Protocol.body(4, 2, 0), ack.body)
        h.response(Sr16Protocol.body(2, 3, 16, 100)); assertFalse(complete)
        h.session.onWrite(true); assertTrue(complete)
    }
    @Test fun realSr16ThreeByteAckStillRequiresReadBack() {
        val h = Harness()
        h.session.change(Sr16Protocol.inputMode(3), "input", 100)
        h.response(Sr16Protocol.body(2, 100, 0))
        assertEquals(1, h.writes.size)
        h.session.onWrite(true)
        assertArrayEquals(Sr16Protocol.query(100), Sr16Decoder().receive(h.writes.last()).single().body)
    }
    @Test fun rejectedCommandNeverProducesAConfirmationQuery() {
        val h = Harness()
        h.session.change(Sr16Protocol.brightness(true, 2), "brightness", 102)
        h.response(Sr16Protocol.body(2, 102, 0, 1)); h.session.onWrite(true)
        assertEquals(1, h.writes.size)
    }
    @Test fun confirmationReadsSettingsBackRatherThanTrustingAck() {
        val h = Harness()
        h.session.change(Sr16Protocol.brightness(true, 2), "brightness", 102)
        h.session.onWrite(true)
        h.response(Sr16Protocol.body(2, 102, 0, 0))
        val query = Sr16Decoder().receive(h.writes.last()).single().body
        assertArrayEquals(Sr16Protocol.query(102), query)
    }
}
