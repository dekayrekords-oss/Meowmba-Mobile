package com.example.meowmba.core.agent.runtime

import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.MessageDigest

internal object NativeCpuCapabilities {
    init { System.loadLibrary("meow_cpu_features") }
    external fun arm64Hwcap(): Long
}

/** The pinned Needle 3 archive contains SDOT instructions. Check before loading it. */
internal object NeedleCpuPolicy {
    const val DOT_PRODUCT = 1L shl 20 // Linux arm64 HWCAP_ASIMDDP.
    const val UNAVAILABLE = "This phone doesn't support the local Needle action model. Other configured assistants and basic commands remain available."
    fun supported(hwcap: Long): Boolean = hwcap and DOT_PRODUCT != 0L
    fun <T> loadWhenSupported(hwcap: Long, loadRuntime: () -> T): T {
        if (!supported(hwcap)) throw UnsupportedOperationException(UNAVAILABLE)
        return loadRuntime()
    }
}

internal fun defaultNeedleNative(): NeedleNative =
    NeedleCpuPolicy.loadWhenSupported(NativeCpuCapabilities.arm64Hwcap()) { NeedleJniNative }

private object NeedleJniNative : NeedleNative {
    init { System.loadLibrary("needle_jni_bridge") }
    override fun load(bytes: ByteArray): Int = if (NeedleModelPins.sha256(bytes) == NeedleModelPins.textSha256) loadChecked(bytes) else -4
    private external fun loadChecked(bytes: ByteArray): Int
    override fun loadSpeech(bytes: ByteArray): Int = if (NeedleModelPins.sha256(bytes) in NeedleModelPins.whistleSha256) loadSpeechChecked(bytes) else -4
    private external fun loadSpeechChecked(bytes: ByteArray): Int
    external override fun initialize(systemPrompt: String, toolsJson: String): Int
    external override fun complete(input: String, maxTokens: Int): String?
    external override fun transcribe(pcm: FloatArray, language: String?, keywords: String?): String?
    external override fun reset()
}

/** Native speech adapter used by the audio worker. Calls share Needle's process-global state. */
public interface WhistleNative {
    suspend fun transcribe(modelFile: java.io.File, pcm: FloatArray, language: String? = null, keywords: String? = null): String?
}

internal class DefaultWhistleNative(private val native: NeedleNative = NeedleJniNative, private val acceptedPins: Set<String> = NeedleModelPins.whistleSha256) : WhistleNative {
    private var loadedPath: String? = null
    private var loadedSize: Long = -1
    private var loadedModified: Long = -1
    override suspend fun transcribe(modelFile: java.io.File, pcm: FloatArray, language: String?, keywords: String?): String? =
        NeedleRuntimeBroker.withLock {
            if (!modelFile.isFile || modelFile.length() > 16_919_407L || pcm.isEmpty() || pcm.size > 480000) return@withLock null
            val unchanged = loadedPath == modelFile.absolutePath && loadedSize == modelFile.length() && loadedModified == modelFile.lastModified()
            if (!unchanged) {
                val bytes = modelFile.readBytes()
                val digest = NeedleModelPins.sha256(bytes)
                if (digest !in acceptedPins || native.loadSpeech(bytes) < 0) {
                    loadedPath = null
                    return@withLock null
                }
                loadedPath = modelFile.absolutePath
                loadedSize = modelFile.length()
                loadedModified = modelFile.lastModified()
            }
            val raw = native.transcribe(pcm, language, keywords) ?: return@withLock null
            runCatching {
                val value = kotlinx.serialization.json.Json.parseToJsonElement(raw).jsonObject["text"]?.jsonPrimitive
                if (value == null || !value.isString) null else value.contentOrNull
            }.getOrNull()
        }

}

public fun defaultWhistleNative(): WhistleNative =
    NeedleCpuPolicy.loadWhenSupported(NativeCpuCapabilities.arm64Hwcap()) { DefaultWhistleNative() }

internal object NeedleRuntimeBroker {
    private val mutex = kotlinx.coroutines.sync.Mutex()
    suspend fun <T> withLock(block: suspend () -> T): T = mutex.withLock { block() }
}

internal object NeedleModelPins {
    const val textSha256 = "c9d915eca282ed42d1a09b143b592adb4cc6744ffe2d294adf5cfc5548170c38"
    // Same immutable artifact pin used by WhistleModelStore's download verifier.
    val whistleSha256: Set<String> = setOf("b6e02f048568ac5d01a2042556c658061e699acbc0aa2a1439f52f3d461dffeb")
    fun sha256(file: java.io.File): String = MessageDigest.getInstance("SHA-256")
        .digest(file.readBytes()).joinToString("") { "%02x".format(it) }
    fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }
}
