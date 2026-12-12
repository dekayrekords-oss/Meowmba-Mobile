package com.example.meowmba

import android.graphics.Bitmap
import com.google.mediapipe.framework.image.BitmapExtractor
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.google.mediapipe.tasks.genai.llminference.jni.proto.LlmOptionsProto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/** Checks retained SDK/JNI linkage after removing the unused image-generator dependency. */
class Cleanup214RuntimeDeviceTest {
    @Test fun retainedInferenceLibrariesAndLiteProtobufResolve() {
        arrayOf("sherpa-onnx-jni", "onnxruntime4j_jni", "llm_inference_engine_jni", "litertlm_jni")
            .forEach(System::loadLibrary)
        // This is the real lite-protobuf payload used by LlmInference.createFromOptions.
        val settings = LlmOptionsProto.LlmModelSettings.newBuilder()
            .setModelPath("/nonexistent/cleanup-linkage-check.task").setMaxTokens(32).build()
        assertEquals(settings, LlmOptionsProto.LlmModelSettings.parseFrom(settings.toByteArray()))
        assertNotNull(LlmInference.LlmInferenceOptions.builder()
            .setModelPath("/nonexistent/cleanup-linkage-check.task").setMaxTokens(32).build())
        // GenAI's image entry points retain this baseline Java-only container API.
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val image = BitmapImageBuilder(bitmap).build()
        try {
            assertEquals(2, image.width)
            assertEquals(2, image.height)
            assertEquals(bitmap, BitmapExtractor.extract(image))
            assertEquals(1, image.containedImageProperties.size)
        } finally {
            image.close()
        }
    }
}
