package com.example.meowmba.ui.companion

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.InputStream
import org.junit.Assert.*
import org.junit.Test

class Lfm3MediaUiInputsTest {
    @Test fun wideAndTallPicturesAreCenteredWithoutCroppingOrStretching() {
        for ((width, height) in listOf(256 to 64, 64 to 256, 1 to 256, 256 to 1, 256 to 256)) {
            val rgb = ByteArray(width * height * 3) { (it % 239).toByte() }
            val square = Lfm3MediaUiInputs.squareRgb(rgb, width, height)
            assertEquals(256 * 256 * 3, square.size)
            val x = (256 - width) / 2; val y = (256 - height) / 2
            for (row in 0 until height) {
                assertArrayEquals(rgb.copyOfRange(row * width * 3, (row + 1) * width * 3),
                    square.copyOfRange(((y + row) * 256 + x) * 3, ((y + row) * 256 + x + width) * 3))
            }
            if (x > 0 || y > 0) assertEquals(255.toByte(), square[0])
            rgb[0] = 99
            assertNotEquals(rgb[0], square[(y * 256 + x) * 3])
        }
    }
    @Test fun letterboxRejectsInvalidInputBeforeAllocation() {
        rejects { Lfm3MediaUiInputs.squareRgb(ByteArray(1), 1, 1) }
        rejects { Lfm3MediaUiInputs.squareRgb(ByteArray(0), Int.MAX_VALUE, 1) }
        rejects { Lfm3MediaUiInputs.squareRgb(ByteArray(0), 0, 256) }
        rejects { Lfm3MediaUiInputs.squareRgb(ByteArray(3), 1, 1, 384) }
    }
    @Test fun exactByteLimitAcceptsAndOneExtraByteRefuses() {
        assertArrayEquals(byteArrayOf(1, 2, 3), Lfm3MediaUiInputs.readBounded(ByteArrayInputStream(byteArrayOf(1, 2, 3)), 3) {})
        rejects { Lfm3MediaUiInputs.readBounded(ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)), 3) {} }
    }

    @Test fun providerZeroReadsProgressWithoutTrustingAvailable() {
        val input = object : InputStream() {
            var calls = 0
            override fun available() = Int.MAX_VALUE
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int = if (calls++ == 0) 0 else -1
            override fun read(): Int = 42
        }
        assertArrayEquals(byteArrayOf(42), Lfm3MediaUiInputs.readBounded(input, 2) {})
    }

    @Test fun cancellationIsCheckedBeforeReadingAndAfterEveryRead() {
        var reads = 0
        val input = object : InputStream() { override fun read(): Int { reads++; return 1 } }
        try { Lfm3MediaUiInputs.readBounded(input, 3) { throw InterruptedException("cancel") }; fail() }
        catch (_: InterruptedException) { assertEquals(0, reads) }
        var checks = 0
        try {
            Lfm3MediaUiInputs.readBounded(ByteArrayInputStream(byteArrayOf(1, 2)), 2) { if (++checks == 2) throw InterruptedException("cancel") }
            fail()
        } catch (_: InterruptedException) { assertEquals(2, checks) }
    }

    @Test fun imageBoundsUseLongArithmeticAndLimitDecodeDimensions() {
        assertEquals(1, Lfm3MediaUiInputs.imageSample(384, 384))
        assertEquals(8, Lfm3MediaUiInputs.imageSample(4000, 4000))
        assertEquals(16, Lfm3MediaUiInputs.imageSample(8192, 1))
        rejects { Lfm3MediaUiInputs.imageSample(Int.MAX_VALUE, Int.MAX_VALUE) }
        rejects { Lfm3MediaUiInputs.imageSample(8192, 8192) }
        rejects { Lfm3MediaUiInputs.imageSample(0, 10) }
        rejects { Lfm3MediaUiInputs.imageSample(-1, 10) }
    }

    @Test fun magicAcceptsOnlyInitialStillImageFormats() {
        Lfm3MediaUiInputs.requireStillImage(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0))
        Lfm3MediaUiInputs.requireStillImage(png())
        rejects { Lfm3MediaUiInputs.requireStillImage("GIF89a".toByteArray()) }
        rejects { Lfm3MediaUiInputs.requireStillImage("RIFFxxxxWEBP".toByteArray()) }
        rejects { Lfm3MediaUiInputs.requireStillImage(byteArrayOf(1, 2, 3)) }
    }

    @Test fun animationChunksAndTrailingBytesRefuseBeforeDecoder() {
        rejects { Lfm3MediaUiInputs.requireStillImage(png("acTL")) }
        rejects { Lfm3MediaUiInputs.requireStillImage(png("fcTL")) }
        rejects { Lfm3MediaUiInputs.requireStillImage(png("fdAT")) }
        rejects { Lfm3MediaUiInputs.requireStillImage(png() + byteArrayOf(0)) }
    }

    @Test fun truncatedOrUnboundedPngChunkRefusesWithoutAllocation() {
        val valid = png()
        rejects { Lfm3MediaUiInputs.requireStillImage(valid.copyOf(valid.size - 1)) }
        val huge = valid.copyOf().apply { for (i in 8..11) this[i] = 0xff.toByte() }
        rejects { Lfm3MediaUiInputs.requireStillImage(huge) }
        val noHeader = valid.copyOf().apply { this[12] = 'x'.code.toByte() }
        rejects { Lfm3MediaUiInputs.requireStillImage(noHeader) }
    }

    private fun png(extra: String? = null): ByteArray = ByteArrayOutputStream().also { bytes ->
        val out = DataOutputStream(bytes)
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a))
        // Structural fixture only: BitmapFactory remains responsible for CRC,
        // compressed image integrity and actual pixel decode on Android.
        out.writeInt(13); out.writeBytes("IHDR"); out.write(ByteArray(13)); out.writeInt(0)
        if (extra != null) { out.writeInt(0); out.writeBytes(extra); out.writeInt(0) }
        out.writeInt(0); out.writeBytes("IEND"); out.writeInt(0)
    }.toByteArray()

    private fun rejects(block: () -> Unit) {
        try { block(); fail("Expected invalid input to be refused") }
        catch (_: IllegalArgumentException) { }
    }
}
