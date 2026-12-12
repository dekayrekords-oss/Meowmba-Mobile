package com.example.meowmba.core.agent

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.contentLength
import io.ktor.http.isSuccess
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import okhttp3.OkHttpClient

/** Downloads use bundled OkHttp, avoiding Android HttpURLConnection cancellation failures. */
internal fun modelDownloadHttpClient(configureEngine: OkHttpClient.Builder.() -> Unit = {}): HttpClient = HttpClient(OkHttp) {
    followRedirects = false
    engine {
        config {
            configureEngine()
            // The downloader validates every hop and strips Hub credentials.
            // Neither Ktor nor the underlying transport may follow on its own.
            followRedirects(false)
            followSslRedirects(false)
        }
    }
    install(HttpTimeout) {
        connectTimeoutMillis = 15_000
        // Large model transfers have no overall deadline, only a stall guard.
        requestTimeoutMillis = Long.MAX_VALUE
        socketTimeoutMillis = 120_000
    }
}

/**
 * Downloads on-device model bundles into the app's PRIVATE storage
 * (`filesDir/models`) — the only location the app can both write to and load
 * from. The historical default `/data/local/tmp/llm/` is adb-only, which is
 * why "no model is installed" could never fix itself.
 *
 * Downloads stream to a `.part` file and atomically rename on success, so a
 * failed attempt never leaves a corrupt "installed" model. The byte engine
 * is injectable for tests.
 */
class ModelDownloader(
    private val modelsDir: File,
    private val hfTokenProvider: () -> String? = { null },
    private val engine: (suspend (url: String, dest: File, token: String?, onProgress: (Long, Long?) -> Unit) -> Unit)? = null,
    private val dispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
    private val availableSpace: (File) -> Long = { it.usableSpace },
) {
    data class DownloadProgress(
        val received: Long = 0,
        val total: Long? = null,
        val done: Boolean = false,
        val error: String? = null
    ) {
        val fraction: Float?
            get() = total?.takeIf { it > 0 }?.let { (received.toFloat() / it).coerceIn(0f, 1f) }
    }

    init {
        modelsDir.mkdirs()
    }

    /** The installed file for a catalog option, or null when absent/empty. */
    fun installedFile(option: LocalModelOption): File? =
        File(modelsDir, option.fileName).takeIf { it.isFile && it.length() > 0 &&
            (option.expectedBytes == null || it.length() == option.expectedBytes) }

    /**
     * Explicit asynchronous validation before adopting an existing catalog file.
     * UI presence checks do not hash multi-GB models; callers must not treat
     * [installedFile] alone as an integrity check. Unknown custom hashes remain
     * unverified even when their file passes the bounds/length checks.
     */
    suspend fun verifyInstalled(option: LocalModelOption): File? = withContext(dispatcher) {
        val file = installedFile(option) ?: return@withContext null
        verifyFile(file, ModelTransferConstraints(option.expectedBytes, option.expectedSha256))
        file
    }

    /** Read-only validation; caller must fence concurrent activation/replacement. */
    suspend fun verifyFile(file: File, constraints: ModelTransferConstraints = ModelTransferConstraints()) = withContext(dispatcher) {
        require(destinationFor(file.name).canonicalFile == file.canonicalFile) { "The model must stay inside the app's models folder." }
        validateStagedFile(file, constraints)
    }

    private suspend fun validateStagedFile(file: File, constraints: ModelTransferConstraints) {
        currentCoroutineContext().ensureActive()
        check(file.isFile && file.length() > 0) { "The model file was empty or missing." }
        constraints.checkCount(file.length())
        check(constraints.expectedBytes == null || file.length() == constraints.expectedBytes) {
            "The model file was incomplete or did not match its expected size."
        }
        constraints.expectedSha256?.let { expected ->
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            check(actual.equals(expected, ignoreCase = true)) { "The model SHA-256 did not match. Retry the download." }
        }
        currentCoroutineContext().ensureActive()
    }

    /**
     * The installed file for an image-model catalog option, or null when
     * absent/empty. Overload (not a new type) because installed-check and
     * download both key purely on `fileName` — see [ImageModelOption]'s doc
     * for why the catalog entry itself is a separate type.
     */
    fun installedFile(option: ImageModelOption): File? =
        File(modelsDir, option.fileName).takeIf { it.isFile && it.length() > 0 }

    /** An installed CHAT model. Needle must never reach MediaPipe at startup. */
    fun firstInstalledOption(): LocalModelOption? =
        options.firstOrNull { it.runtime.canActivate && installedFile(it) != null }

    /**
     * Every model bundle actually present in the models dir — catalog or
     * custom — so the UI can show what is really on disk (never guessed).
     */
    fun listInstalled(): List<File> =
        modelsDir.listFiles { f ->
            f.isFile && f.length() > 0 &&
                (f.name.endsWith(".task") || f.name.endsWith(".litertlm") || f.name.endsWith(".cact"))
        }?.sortedBy { it.name } ?: emptyList()

    private val options get() = ModelCatalog.options

    fun destinationFor(fileName: String): File {
        require(ModelDownloadPolicy.validFileName(fileName)) { "Use a simple model filename without folders or traversal." }
        val file = File(modelsDir, fileName)
        require(!Files.isSymbolicLink(file.toPath()) && file.canonicalFile.parentFile == modelsDir.canonicalFile) {
            "The model destination must stay inside the app's models folder."
        }
        return file
    }

    fun delete(option: LocalModelOption): Boolean =
        destinationFor(option.fileName).delete()

    /** Delete an installed image-model catalog entry. Mirrors [delete] for [LocalModelOption]. */
    fun delete(option: ImageModelOption): Boolean =
        destinationFor(option.fileName).delete()

    /**
     * Download [url] to [fileName] in the models directory.
     * Throws on HTTP/network errors (caller maps to user-facing state).
     */
    suspend fun download(
        url: String,
        fileName: String,
        onProgress: (DownloadProgress) -> Unit
    ): File = download(url, fileName, ModelTransferConstraints(), onProgress)

    suspend fun download(
        url: String,
        fileName: String,
        constraints: ModelTransferConstraints,
        onProgress: (DownloadProgress) -> Unit
    ): File = withContext(dispatcher) {
        val safeUrl = ModelDownloadPolicy.validateUrl(url)
        val finalFile = destinationFor(fileName)
        val partFile = destinationFor("$fileName.part")
        if (partFile.exists()) partFile.delete()

        val token = ModelDownloadPolicy.tokenForUrl(safeUrl, hfTokenProvider())
        try {
            constraints.checkSpace(availableSpace(modelsDir), constraints.expectedBytes ?: 0)
            val progress: (Long, Long?) -> Unit = { received, total ->
                constraints.checkAdvertised(total)
                constraints.checkCount(received, total)
                constraints.checkSpace(availableSpace(modelsDir))
                onProgress(DownloadProgress(received, total))
            }
            if (engine != null) engine.invoke(safeUrl, partFile, token, progress)
            else downloadWithClient(client, safeUrl, partFile, token, constraints, { availableSpace(modelsDir) }, progress)
            // Cancellation can arrive after the final read (or an injected byte
            // engine can return while cancelled). Never promote that attempt.
            currentCoroutineContext().ensureActive()
            check(partFile.isFile && partFile.length() > 0) { "Download produced an empty file" }
            validateStagedFile(partFile, constraints)
            // Never delete a usable model before its replacement is committed.
            // Both paths are on the same filesystem; rename is atomic on Android.
            Files.move(partFile.toPath(), finalFile.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            onProgress(DownloadProgress(finalFile.length(), finalFile.length(), done = true))
            finalFile
        } catch (e: Exception) {
            partFile.delete()
            throw e
        }
    }

    companion object {
        private val client by lazy { modelDownloadHttpClient() }

        /**
         * Follow at most eight redirects as fresh requests. Hugging Face serves
         * large files from signed CDN URLs; those requests must not carry the
         * user's Hub token. CleartextPolicy applies again to every redirect.
         */
        suspend fun downloadWithKtor(
            url: String,
            dest: File,
            token: String?,
            onProgress: (Long, Long?) -> Unit
        ) = downloadWithClient(client, url, dest, token, onProgress)

        /** Injected client must disable automatic redirects, as the production client does. */
        internal suspend fun downloadWithClient(
            downloadClient: HttpClient,
            url: String,
            dest: File,
            token: String?,
            onProgress: (Long, Long?) -> Unit,
        ) = downloadWithClient(downloadClient, url, dest, token, ModelTransferConstraints(),
            { dest.parentFile?.usableSpace ?: 0L }, onProgress)

        internal suspend fun downloadWithClient(
            downloadClient: HttpClient,
            url: String,
            dest: File,
            token: String?,
            constraints: ModelTransferConstraints,
            availableBytes: () -> Long,
            onProgress: (Long, Long?) -> Unit,
        ) {
            if (!token.isNullOrBlank()) com.example.meowmba.core.config.PublicBuildPolicy.requireIntegrations()
            var currentUrl = ModelDownloadPolicy.validateUrl(url)
            // A custom server cannot obtain Hub credentials by redirecting there.
            val hubToken = ModelDownloadPolicy.tokenForUrl(currentUrl, token)
            repeat(9) { hop ->
                currentCoroutineContext().ensureActive()
                val redirect = downloadClient.prepareGet(currentUrl) {
                    ModelDownloadPolicy.tokenForUrl(currentUrl, hubToken)?.let { header(HttpHeaders.Authorization, "Bearer $it") }
                }.execute { response ->
                    if (response.status.value in setOf(301, 302, 303, 307, 308)) {
                        check(hop < 8) { "The model download redirected too many times." }
                        val location = response.headers[HttpHeaders.Location]
                            ?: throw IllegalStateException("The model server returned a redirect without an address.")
                        return@execute ModelDownloadPolicy.redirectTarget(currentUrl, location)
                    }
                    if (!response.status.isSuccess()) {
                        val hint = if ((response.status.value == 401 || response.status.value == 403) &&
                            ModelDownloadPolicy.tokenForUrl(currentUrl, "origin-check") != null) {
                            " (license-gated: add your Hugging Face token in Settings)"
                        } else ""
                        throw IllegalStateException("HTTP ${response.status.value}$hint")
                    }
                    val total = response.contentLength()
                    constraints.checkAdvertised(total)
                    constraints.checkSpace(availableBytes(), constraints.expectedBytes ?: total?.takeIf { it > 0 } ?: 0)
                    check(!response.headers[HttpHeaders.ContentType].orEmpty().contains("text/html", true)) {
                        "The download returned a web page, not a model. Check the model link or sign-in requirements."
                    }
                    val channel: ByteReadChannel = response.bodyAsChannel()
                    dest.outputStream().buffered().use { out ->
                        val buffer = ByteArray(64 * 1024)
                        var received = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = channel.readAvailable(buffer, 0, buffer.size)
                            if (read < 0) break
                            if (read > 0) {
                                check(received <= Long.MAX_VALUE - read) { "The model download is too large." }
                                constraints.checkCount(received + read, total)
                                constraints.checkSpace(availableBytes(), read.toLong())
                                out.write(buffer, 0, read)
                                received += read
                                onProgress(received, total)
                            }
                        }
                        check(received > 0 && (total == null || total <= 0 || received == total)) {
                            "Model download was incomplete. Retry the download when online."
                        }
                    }
                    null
                }
                if (redirect == null) return
                currentUrl = redirect
            }
        }
    }
}
