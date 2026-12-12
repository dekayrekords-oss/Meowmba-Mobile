package com.example.meowmba.ui.companion

import java.io.ByteArrayOutputStream
import java.io.InputStream

/** Pure bounds shared by the one-shot picker adapter and host regression tests.
 * Length/MIME supplied by a document provider is never an allocation authority. */
internal object Lfm3MediaUiInputs {
    const val MAX_IMAGE_BYTES = 8 * 1024 * 1024
    const val MAX_HEADER_SIDE = 8192
    const val MAX_HEADER_PIXELS = 16_000_000L
    const val MAX_DECODED_SIDE = 768
    const val MAX_DECODED_BYTES = MAX_DECODED_SIDE * MAX_DECODED_SIDE * 4

    /** Center padding preserves every caller pixel without stretching or
     * cropping and matches the square profile used for candidate validation.
     * The pinned Idefics3 encoder is512 pixels; caller pixels are not its peak. */
    fun squareRgb(rgb: ByteArray, width: Int, height: Int, side: Int = 256): ByteArray {
        require(side == 256 && width in 1..side && height in 1..side && rgb.size == width * height * 3)
        val output = ByteArray(side * side * 3) { 255.toByte() }
        val x = (side - width) / 2
        val y = (side - height) / 2
        for (row in 0 until height) System.arraycopy(rgb, row * width * 3, output, ((row + y) * side + x) * 3, width * 3)
        return output
    }

    fun readBounded(input: InputStream, limit: Int, checkActive: () -> Unit): ByteArray {
        require(limit > 0)
        val output = ByteArrayOutputStream(minOf(limit, 64 * 1024))
        val buffer = ByteArray(16 * 1024)
        while (true) {
            checkActive()
            // Read one sentinel byte beyond the bound; never trust available().
            val remaining = limit - output.size()
            var count = input.read(buffer, 0, minOf(buffer.size, remaining + 1))
            if (count < 0) return output.toByteArray()
            if (count == 0) {
                val single = input.read()
                if (single < 0) return output.toByteArray()
                buffer[0] = single.toByte(); count = 1
            }
            checkActive()
            require(count <= remaining) { "Selected file exceeds the local media size limit." }
            output.write(buffer, 0, count)
        }
    }

    fun imageSample(width: Int, height: Int): Int {
        require(width in 1..MAX_HEADER_SIDE && height in 1..MAX_HEADER_SIDE &&
            width.toLong() * height <= MAX_HEADER_PIXELS) { "Use an image up to 8192 pixels per side and 16 megapixels." }
        var sample = 1
        while ((width.toLong() + sample - 1) / sample > MAX_DECODED_SIDE ||
            (height.toLong() + sample - 1) / sample > MAX_DECODED_SIDE) sample *= 2
        return sample
    }

    /** PNG animation is rejected before BitmapFactory sees its compressed data.
     * JPEG/PNG integrity is still checked by the Android decoder, not by MIME. */
    fun requireStillImage(bytes: ByteArray) {
        require(bytes.size in 4..MAX_IMAGE_BYTES) { "Use a nonempty JPEG or PNG up to 8 MiB." }
        if (bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte()) return
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
        require(bytes.size >= 33 && bytes.copyOfRange(0, 8).contentEquals(png)) { "Only still JPEG and PNG images are supported." }
        var offset = 8
        var first = true
        while (offset.toLong() + 12 <= bytes.size) {
            val size = (0..3).fold(0L) { value, index -> (value shl 8) or (bytes[offset + index].toLong() and 255) }
            val next = offset.toLong() + size + 12
            require(next <= bytes.size) { "PNG has a truncated chunk." }
            val kind = String(bytes, offset + 4, 4, Charsets.US_ASCII)
            if (first) require(kind == "IHDR" && size == 13L) { "PNG header is invalid." }
            require(kind != "acTL" && kind != "fcTL" && kind != "fdAT") { "Animated PNG is not supported. Export a still image first." }
            if (kind == "IEND") {
                require(size == 0L && next == bytes.size.toLong()) { "PNG end is invalid." }
                return
            }
            first = false; offset = next.toInt()
        }
        throw IllegalArgumentException("PNG is missing its complete end chunk.")
    }
}
