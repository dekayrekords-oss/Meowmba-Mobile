package com.example.meowmba.core.ring

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime

class Sr16ProtocolTest {
    private fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    @Test fun crcUsesArcVectorAndNeverR08Framing() {
        assertEquals(0xbb3d, Sr16Protocol.crc("123456789".toByteArray()))
        val frame = Sr16Protocol.frame(Sr16Protocol.query(3))
        assertEquals(0xab.toByte(), frame[0]); assertEquals(1, frame[1].toInt()); assertEquals(3, frame[3].toInt())
        assertFalse(frame.contentEquals(ringPacket(0)))
    }
    @Test fun realRingFirmwareCapsAndScheduleFixtures() {
        val caps = bytes("02631000010100010101010101010101010000010200000000000100000000010000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000101010001000101010001000000000000000000")
        val parsed = Sr16Protocol.capabilities(caps)!!
        assertTrue(parsed.input && parsed.music && parsed.notifications && parsed.led)
        assertTrue(parsed.heartRate && parsed.oxygen && parsed.hrv && parsed.stress && parsed.steps && parsed.sleep)
        assertNull(Sr16Protocol.capabilities(caps.copyOf(20)))
        assertEquals(Sr16Schedule(true, 0, 1439, 60), Sr16Protocol.parseSchedule(bytes("022510010000173b3c013c")))
        assertNull(Sr16Protocol.parseSchedule(bytes("022510011800173b3c")))
        assertArrayEquals(bytes("02160001060017001e"), Sr16Protocol.schedule(Sr16Measure.HEART_RATE, Sr16Schedule(true, 360, 1380, 30)))
    }
    @Test fun decoderHandlesEverySplitAndCoalescedFrames() {
        val body = bytes("02041002050500300040003330333830303030")
        val packet = Sr16Protocol.frame(body, 17)
        for (split in 1 until packet.size) {
            val decoder = Sr16Decoder()
            assertTrue(decoder.receive(packet.copyOfRange(0, split)).isEmpty())
            assertArrayEquals(body, decoder.receive(packet.copyOfRange(split, packet.size)).single().body)
        }
        assertEquals(2, Sr16Decoder().receive(packet + packet).size)
    }
    @Test fun malformedPacketsCannotBecomeReadings() {
        val valid = Sr16Protocol.frame(bytes("020310641049"), 17)
        val corrupt = valid.copyOf().also { it[7] = 12 }
        val decoder = Sr16Decoder()
        assertTrue(decoder.receive(corrupt).isEmpty())
        assertEquals(1, decoder.receive(bytes("ab11ffff0000") + valid).size)
        assertTrue(Sr16Decoder().receive(ByteArray(20_000)).isEmpty())
    }
    @Test fun textFieldWidthsAndUtf8BoundariesArePreserved() {
        val now = LocalDateTime.of(2026, 10, 6, 10, 20, 30)
        val body = Sr16Protocol.notification("x".repeat(40), "🐈".repeat(12), "é".repeat(200), now)
        assertEquals(324, body.size)
        assertEquals("🐈".repeat(8), body.copyOfRange(42, 74).toString(Charsets.UTF_8))
        assertFalse(body.toString(Charsets.UTF_8).contains('�'))
        assertEquals("é".repeat(125), body.copyOfRange(74, body.size).toString(Charsets.UTF_8))
        assertArrayEquals(bytes("0201001a0a060a141e"), Sr16Protocol.time(now))
    }
    @Test fun measurementTypesMatchTheRingsCommandsRatherThanOtherWatchSensors() {
        assertArrayEquals(bytes("060900030501"), Sr16Protocol.measure(Sr16Measure.HEART_RATE, true))
        assertArrayEquals(bytes("060900090501"), Sr16Protocol.measure(Sr16Measure.OXYGEN, true))
        assertArrayEquals(bytes("0609000a0500"), Sr16Protocol.measure(Sr16Measure.HRV, false))
        assertArrayEquals(bytes("0609000d0501"), Sr16Protocol.measure(Sr16Measure.STRESS, true))
    }
    @Test fun singleButtonLayoutSupportsClickScrollAndBackWithExistingVerification() {
        val state = RingState(profile = RingProfile.SR16, sr16 = Sr16State(hidMode = 3), controlsConsent = true, connected = true, paused = false, allApps = true,
            mappings = sr16TapNavigationMappings(), verifiedGestures = setOf("Single tap", "Double tap", "Triple tap", "Quadruple tap"))
        assertEquals(RingAction.CLICK, ringActionFor(state, "Single tap", "com.android.settings"))
        assertEquals(RingAction.SCROLL_DOWN, ringActionFor(state, "Double tap", "com.android.settings"))
        assertEquals(RingAction.SCROLL_UP, ringActionFor(state, "Triple tap", "com.android.settings"))
        assertEquals(RingAction.BACK, ringActionFor(state, "Quadruple tap", "com.android.settings"))
        assertEquals(RingAction.NONE, ringActionFor(state.copy(sr16 = Sr16State(hidMode = 0)), "Single tap", "com.android.settings"))
        assertEquals(RingAction.NONE, ringActionFor(state.copy(testing = true), "Single tap", "com.android.settings"))
        assertEquals(RingAction.NONE, ringActionFor(state.copy(sleeping = true), "Double tap", "com.android.settings"))
    }
    @Test fun invalidSettingsFailBeforeBluetoothWrites() {
        assertThrows(IllegalArgumentException::class.java) { Sr16Protocol.schedule(Sr16Measure.HRV, Sr16Schedule(intervalMinutes = 256)) }
        assertThrows(IllegalArgumentException::class.java) { Sr16Protocol.brightness(true, 4) }
        assertThrows(IllegalArgumentException::class.java) { Sr16Protocol.inputMode(9) }
    }
}
