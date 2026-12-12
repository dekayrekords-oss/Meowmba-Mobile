package com.example.meowmba.core.audio

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

internal data class WhistleArtifact(val url: String, val sha256: String, val bytes: Long)

internal fun interface WhistleModelDownloader {
    suspend fun download(artifact: WhistleArtifact, target: File, progress: (Float, String) -> Unit)
}

/** A pinned public model; microphone recordings never enter the download path. */
class WhistleModelStore internal constructor(
    private val root: File,
    private val artifact: WhistleArtifact = OFFICIAL,
    private val downloader: WhistleModelDownloader = HttpsWhistleDownloader,
    private val bundled: (() -> InputStream)? = null,
) {
    constructor(context: Context) : this(
        root = File(context.filesDir, "voice_models/whistle"),
        bundled = { context.assets.open(BUNDLED_ASSET) },
    )

    val modelFile: File get() = File(root, "whistle.cact")

    /** Only cached verification is read on the UI thread. The hash scan is asynchronous. */
    fun ready(): Boolean = cached()?.valid == true

    fun needsValidation(): Boolean = modelFile.isFile && cached() == null

    suspend fun validatedModelFile(): File? = withContext(Dispatchers.IO) {
        mutex.withLock { if (verify()) modelFile else null }
    }

    /** Install or repair only from the APK asset. This path never opens a network connection. */
    suspend fun ensureBundled(progress: (Float, String) -> Unit = { _, _ -> }): Result<Unit> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                if (verify()) {
                    progress(1f, "Whistle model verified")
                    return@withLock Result.success(Unit)
                }
                val source = bundled ?: return@withLock Result.failure(
                    IllegalStateException("Bundled Whistle asset is unavailable"),
                )
                val part = File(root, "whistle.cact.part")
                try {
                    check(root.isDirectory || root.mkdirs()) { "Could not create Whistle model folder" }
                    progress(0f, "Installing Whistle (16.9 MB)…")
                    source().use { input ->
                        FileOutputStream(part).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var count = 0L
                            while (true) {
                                coroutineContext.ensureActive()
                                val read = input.read(buffer)
                                if (read < 0) break
                                count += read
                                check(count <= artifact.bytes) { "Bundled Whistle model exceeds its size limit" }
                                output.write(buffer, 0, read)
                                progress((count.toFloat() / artifact.bytes).coerceIn(0f, 1f), "Installing Whistle…")
                            }
                            output.fd.sync()
                        }
                    }
                    check(verifyBytes(part)) { "Bundled Whistle model integrity check failed" }
                    coroutineContext.ensureActive()
                    Files.move(part.toPath(), modelFile.toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    verification[cacheKey] = stamp(true)
                    progress(1f, "Whistle ready · offline")
                    Result.success(Unit)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Result.failure(error)
                } finally {
                    part.delete()
                }
            }
        }

    suspend fun ensure(progress: (Float, String) -> Unit = { _, _ -> }): Result<Unit> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val part = File(root, "whistle.cact.part")
                try {
                    if (verify()) {
                        progress(1f, "Whistle model verified")
                        return@withLock Result.success(Unit)
                    }
                    check(root.isDirectory || root.mkdirs()) { "Could not create Whistle model folder" }
                    val copied = bundled?.let { source ->
                        runCatching {
                            progress(0f, "Installing Whistle (16.9 MB)…")
                            source().use { input ->
                                FileOutputStream(part).use { output ->
                                    val buffer = ByteArray(64 * 1024)
                                    var count = 0L
                                    while (true) {
                                        coroutineContext.ensureActive()
                                        val read = input.read(buffer)
                                        if (read < 0) break
                                        count += read
                                        check(count <= artifact.bytes) { "Bundled Whistle model exceeds its size limit" }
                                        output.write(buffer, 0, read)
                                        progress((count.toFloat() / artifact.bytes).coerceIn(0f, 1f), "Installing Whistle…")
                                    }
                                    output.fd.sync()
                                }
                            }
                            verifyBytes(part).also { valid -> if (!valid) part.delete() }
                        }.getOrElse { error ->
                            if (error is CancellationException) throw error
                            false
                        }
                    } ?: false
                    if (!copied) {
                        progress(0f, "Downloading Whistle (16.9 MB)…")
                        downloader.download(artifact, part, progress)
                    }
                    check(verifyBytes(part)) { "Whistle model integrity check failed" }
                    coroutineContext.ensureActive()
                    Files.move(part.toPath(), modelFile.toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    verification[cacheKey] = stamp(true)
                    progress(1f, "Whistle ready · offline")
                    Result.success(Unit)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Result.failure(error)
                } finally {
                    part.delete()
                }
            }
        }

    private val cacheKey get() = "${modelFile.absolutePath}:${artifact.sha256}:${artifact.bytes}"

    private data class Verification(val size: Long, val modified: Long, val valid: Boolean)

    private fun stamp(valid: Boolean) = Verification(modelFile.length(), modelFile.lastModified(), valid)

    private fun cached(): Verification? = verification[cacheKey]?.takeIf {
        modelFile.isFile && it.size == modelFile.length() && it.modified == modelFile.lastModified()
    }

    private suspend fun verify(): Boolean {
        cached()?.let { return it.valid }
        val before = stamp(false)
        val valid = verifyBytes(modelFile)
        val after = stamp(valid)
        if (before.size != after.size || before.modified != after.modified) return false
        verification[cacheKey] = after
        return valid
    }

    private suspend fun verifyBytes(file: File): Boolean {
        if (!file.isFile || file.length() != artifact.bytes) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                coroutineContext.ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) } == artifact.sha256
    }

    companion object {
        const val REVISION = "b358ddadd89b7a713b5aa131f23032d3cca1b251"
        const val SHA256 = "b6e02f048568ac5d01a2042556c658061e699acbc0aa2a1439f52f3d461dffeb"
        const val MODEL_BYTES = 16_919_407L
        const val BUNDLED_ASSET = "whistle/whistle.cact"
        internal val OFFICIAL = WhistleArtifact(
            "https://huggingface.co/Cactus-Compute/whistle/resolve/$REVISION/whistle.cact",
            SHA256, MODEL_BYTES,
        )
        private val mutex = Mutex()
        private val verification = ConcurrentHashMap<String, Verification>()
    }
}

private object HttpsWhistleDownloader : WhistleModelDownloader {
    override suspend fun download(artifact: WhistleArtifact, target: File, progress: (Float, String) -> Unit) {
        var url = URL(artifact.url)
        repeat(6) {
            coroutineContext.ensureActive()
            check(approved(url)) { "Whistle download redirected to an unsupported host" }
            val connection = url.openConnection() as HttpsURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 20_000
            connection.readTimeout = 60_000
            connection.setRequestProperty("Accept-Encoding", "identity")
            try {
                val status = connection.responseCode
                if (status in listOf(301, 302, 303, 307, 308)) {
                    url = URL(url, connection.getHeaderField("Location") ?: error("Missing model redirect"))
                    return@repeat
                }
                check(status == 200) { "Whistle model download failed (HTTP $status)" }
                val length = connection.contentLengthLong
                check(length <= 0L || length == artifact.bytes) { "Unexpected Whistle model length" }
                connection.inputStream.use { input ->
                    FileOutputStream(target).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var count = 0L
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            count += read
                            check(count <= artifact.bytes) { "Whistle download exceeded its size limit" }
                            output.write(buffer, 0, read)
                            progress((count.toFloat() / artifact.bytes).coerceIn(0f, 1f), "Downloading Whistle…")
                        }
                        check(count == artifact.bytes) { "Incomplete Whistle model download" }
                        output.fd.sync()
                    }
                }
                return
            } finally {
                connection.disconnect()
            }
        }
        error("Too many Whistle model redirects")
    }

    private fun approved(url: URL): Boolean {
        val host = url.host.lowercase()
        return url.protocol == "https" && url.userInfo == null && (url.port == -1 || url.port == 443) &&
            (host == "huggingface.co" || host.endsWith(".huggingface.co") ||
                host == "hf.co" || host.endsWith(".hf.co"))
    }
}
