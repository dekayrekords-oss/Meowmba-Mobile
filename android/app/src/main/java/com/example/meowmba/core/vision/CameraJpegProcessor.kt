package com.example.meowmba.core.vision

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/** The sampled JPEG transformation used by camera capture. This boundary also
 * permits synthetic codec/orientation tests without opening a camera, reading
 * personal media, or changing a permission. */
internal object CameraJpegProcessor {
    suspend fun process(bytes: ByteArray, rotation: Int, maxDimension: Int): ByteArray = withContext(Dispatchers.Default) {
        currentCoroutineContext().ensureActive()
        require(bytes.size in 1..CameraJpegPolicy.MAX_COMPRESSED_BYTES) { "The camera JPEG exceeds the compressed image limit" }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val plan = CameraJpegPolicy.plan(bounds.outWidth, bounds.outHeight, maxDimension, rotation)
        var decoded: Bitmap? = null
        var output: Bitmap? = null
        try {
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
                inSampleSize = plan.sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inScaled = false
            }) ?: error("The camera JPEG could not be decoded")
            decoded = bitmap
            require(CameraJpegPolicy.decodedPixelsFit(bitmap.width, bitmap.height, bitmap.allocationByteCount, plan.decodeSideLimit)) {
                "The decoded camera JPEG exceeds its pixel limit"
            }
            currentCoroutineContext().ensureActive()
            val (width, height) = CameraJpegPolicy.outputSize(bitmap.width, bitmap.height, maxDimension, plan.rotation)
            val target = if (plan.rotation == 0 && bitmap.width == width && bitmap.height == height) {
                bitmap.also { output = it }
            } else {
                val transformed = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                output = transformed
                val unrotatedWidth = if (plan.rotation == 90 || plan.rotation == 270) height else width
                val unrotatedHeight = if (plan.rotation == 90 || plan.rotation == 270) width else height
                val transform = Matrix().apply {
                    postScale(unrotatedWidth.toFloat() / bitmap.width, unrotatedHeight.toFloat() / bitmap.height)
                    postRotate(plan.rotation.toFloat())
                    when (plan.rotation) {
                        90 -> postTranslate(width.toFloat(), 0f)
                        180 -> postTranslate(width.toFloat(), height.toFloat())
                        270 -> postTranslate(0f, height.toFloat())
                    }
                }
                Canvas(transformed).drawBitmap(bitmap, transform, Paint(Paint.FILTER_BITMAP_FLAG))
                transformed
            }
            currentCoroutineContext().ensureActive()
            ByteArrayOutputStream().use { compressed ->
                check(target.compress(Bitmap.CompressFormat.JPEG, 80, compressed)) { "The camera JPEG could not be encoded" }
                compressed.toByteArray()
            }
        } finally {
            if (output !== decoded) output?.recycle()
            decoded?.recycle()
        }
    }
}
