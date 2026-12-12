package com.example.meowmba.core.agent.bundles

import android.content.Context
import android.content.res.AssetManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection

/** Sources are inert factories: only an explicit store.install call opens them. */
object Lfm3BundleSources {
    fun hasBundledAssets(context: Context, spec: Lfm3BundleSpec,
        assetDirectory: String = "lfm3/${spec.id}"): Boolean = runCatching {
        val prefix = checkedAssetDirectory(assetDirectory)
        val names = context.assets.list(prefix)?.toSet().orEmpty()
        spec.files.all { file ->
            if (file.packagedAsset == null) file.name in names
            else context.assets.open(file.packagedAsset).use { it.read() >= 0 }
        }
    }.getOrDefault(false)

    fun bundledAssets(context: Context, spec: Lfm3BundleSpec,
        assetDirectory: String = "lfm3/${spec.id}"): suspend (Lfm3BundleFile) -> InputStream {
        val pinned = spec.frozen()
        val assets = context.applicationContext.assets
        val prefix = checkedAssetDirectory(assetDirectory)
        return { file ->
            require(file in pinned.files) { "File is not part of the packaged bundle" }
            currentCoroutineContext().ensureActive()
            assets.open(file.packagedAsset ?: "$prefix/${file.name}", AssetManager.ACCESS_STREAMING)
        }
    }

    /**
     * Public publisher downloads only. No token, account, media upload or cloud
     * inference is used. Redirects must remain HTTPS on known Hugging Face/Xet
     * download hosts, and signed redirect URLs are never included in errors.
     * Invoke only through store.install, which owns the IO dispatcher and closes
     * the returned stream on cancellation; no resource crosses a dispatch boundary.
     */
    /** The candidate's license and attribution are app assets, not fictitious
     * files on the GGUF repository. Store verification still hashes every byte. */
    fun pinnedHttpWithPackagedNotices(context: Context, spec: Lfm3BundleSpec,
        connectTimeoutMs: Int = 15_000, readTimeoutMs: Int = 15_000,
    ): suspend (Lfm3BundleFile) -> InputStream {
        val assets = (context.applicationContext ?: context).assets
        return pinnedHttp(spec, connectTimeoutMs, readTimeoutMs) { path ->
            assets.open(path, AssetManager.ACCESS_STREAMING)
        }
    }

    @OptIn(InternalCoroutinesApi::class)
    fun pinnedHttp(
        spec: Lfm3BundleSpec,
        connectTimeoutMs: Int = 15_000,
        readTimeoutMs: Int = 15_000,
        openPackagedNotice: ((String) -> InputStream)? = null,
    ): suspend (Lfm3BundleFile) -> InputStream {
        require(connectTimeoutMs in 1..60_000 && readTimeoutMs in 1..60_000)
        val pinned = spec.frozen()
        return source@{ file ->
            require(file in pinned.files) { "File is not part of the pinned bundle" }
            if (file.packagedAsset != null) {
                currentCoroutineContext().ensureActive()
                return@source checkNotNull(openPackagedNotice) { "This bundle needs the app's packaged license/notice source" }(file.packagedAsset)
            }
                val active = AtomicReference<HttpsURLConnection?>(null)
                val registration = currentCoroutineContext()[Job]?.invokeOnCompletion(
                    onCancelling = true, invokeImmediately = true,
                ) { reason -> if (reason != null) runCatching { active.getAndSet(null)?.disconnect() } }
                var handedOff = false
                try {
                    var url = URL(pinned.artifactUrl(file))
                    var result: InputStream? = null
                    for (redirect in 0..5) {
                        currentCoroutineContext().ensureActive()
                        checkApproved(url)
                        val connection = (url.openConnection() as HttpsURLConnection).apply {
                            instanceFollowRedirects = false
                            connectTimeout = connectTimeoutMs
                            readTimeout = readTimeoutMs
                            useCaches = false
                            requestMethod = "GET"
                            setRequestProperty("Accept", "application/octet-stream")
                            setRequestProperty("Accept-Encoding", "identity")
                            setRequestProperty("User-Agent", "Meowmba-QA-LocalBundle/1")
                        }
                        active.set(connection)
                        currentCoroutineContext().ensureActive()
                        val status = connection.responseCode
                        if (status in setOf(301, 302, 303, 307, 308)) {
                            check(redirect < 5) { "Model server exceeded the redirect limit" }
                            val location = connection.getHeaderField("Location")
                            check(!location.isNullOrBlank()) { "Model server omitted its redirect" }
                            val next = URL(url, location)
                            checkApproved(next)
                            active.compareAndSet(connection, null)
                            connection.disconnect()
                            url = next
                            continue
                        }
                        check(status == 200) { "Pinned model download was not accepted by its public server" }
                        val length = connection.contentLengthLong
                        check(length < 0 || length == file.bytes) { "Model server size does not match the pinned bundle" }
                        val encoding = connection.contentEncoding
                        check(encoding.isNullOrBlank() || encoding.equals("identity", ignoreCase = true)) {
                            "Model server returned an unsupported transfer encoding"
                        }
                        val body = connection.inputStream
                        currentCoroutineContext().ensureActive()
                        result = object : FilterInputStream(body) {
                            private val closed = AtomicBoolean(false)
                            override fun read(): Int = try { super.read() }
                            catch (_: IOException) { throw IOException("The pinned model transfer was interrupted. Retry when connected.") }
                            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                                try { super.read(buffer, offset, length) }
                                catch (_: IOException) { throw IOException("The pinned model transfer was interrupted. Retry when connected.") }
                            override fun close() {
                                if (!closed.compareAndSet(false, true)) return
                                registration?.dispose()
                                try { super.close() }
                                finally {
                                    active.compareAndSet(connection, null)
                                    connection.disconnect()
                                }
                            }
                        }
                        handedOff = true
                        break
                    }
                    checkNotNull(result) { "Pinned model download did not provide a body" }
                } catch (error: Throwable) {
                    currentCoroutineContext().ensureActive()
                    // In particular, never echo a signed CDN URL from a lower-
                    // level network exception into UI, logs or a report.
                    if (error is CancellationException || error is Error) throw error
                    throw IOException("The pinned model download could not complete. Check the connection and retry.")
                } finally {
                    if (!handedOff) {
                        registration?.dispose()
                        runCatching { active.getAndSet(null)?.disconnect() }
                    }
                }
        }
    }

    private fun checkedAssetDirectory(value: String): String {
        require(value.matches(Regex("lfm3/[A-Za-z0-9][A-Za-z0-9_-]{0,79}"))) { "Invalid packaged bundle directory" }
        return value
    }

    private fun checkApproved(url: URL) {
        val host = url.host.lowercase(Locale.ROOT)
        check(url.protocol.equals("https", ignoreCase = true) && url.userInfo == null &&
            (url.port == -1 || url.port == 443) && url.ref == null && host in DOWNLOAD_HOSTS) {
            "Model download redirect is outside the approved HTTPS hosts"
        }
    }

    private val DOWNLOAD_HOSTS = setOf(
        "huggingface.co", "cdn-lfs.huggingface.co", "cdn-lfs-us-1.huggingface.co",
        "cdn-lfs.hf.co", "cdn-lfs-us-1.hf.co", "cdn-lfs-eu-1.hf.co",
        "cas-bridge.xethub.hf.co", "cas-server.xethub.hf.co", "transfer.xethub.hf.co",
        "us.aws.cdn.hf.co", "eu.aws.cdn.hf.co", "aws.cdn.hf.co",
    )
}
