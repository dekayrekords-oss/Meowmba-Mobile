package com.example.meowmba.core.agent

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.contentLength
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.URLEncoder

/** Turns a human-facing Hub/GitHub page into a bounded, compatible model-file request. */
object ModelSourceResolver {
    data class Resolved(val url: String, val fileName: String, val sizeBytes: Long? = null, val sha256: String? = null)
    private data class Candidate(val path: String, val bytes: Long?, val sha256: String? = null)
    internal const val MAX_METADATA_BYTES = 2 * 1024 * 1024
    private val extensions = listOf(".litertlm", ".task", ".cact")
    private val revisionPattern = Regex("[a-fA-F0-9]{40}|[a-fA-F0-9]{64}")
    private val checksumPattern = Regex("[a-fA-F0-9]{64}")
    private val repositoryPattern = Regex("[a-zA-Z0-9][a-zA-Z0-9._-]{0,95}/[a-zA-Z0-9][a-zA-Z0-9._-]{0,95}")
    private val client by lazy {
        HttpClient(OkHttp) {
            followRedirects = false
            engine { config { followRedirects(false); followSslRedirects(false) } }
            install(HttpTimeout) {
                connectTimeoutMillis = 10_000
                socketTimeoutMillis = 15_000
                requestTimeoutMillis = 15_000
            }
        }
    }

    fun isDirect(input: String): Boolean = runCatching {
        val path = URI(input.trim()).path.lowercase()
        extensions.any(path::endsWith)
    }.getOrDefault(false)

    suspend fun resolve(input: String, preferredName: String = ""): Result<Resolved> =
        resolveUsing(input, preferredName) { fetchMetadataWithClient(client, it) }

    /** Injected metadata only; no model bytes or remote code execute during resolution. */
    internal suspend fun resolveUsing(input: String, preferredName: String = "",
        fetch: suspend (String) -> PhoneModelHttpResponse): Result<Resolved> {
        return try {
            val result = withTimeoutOrNull(45_000) {
                val safe = ModelDownloadPolicy.validateUrl(input)
                val uri = URI(safe)
                if (preferredName.isNotBlank()) require(ModelCatalog.isValidModelFileName(preferredName)) { "Unsupported model file type" }
                if (isDirect(safe)) {
                    val name = preferredName.ifBlank { uri.path.substringAfterLast('/') }
                    require(ModelCatalog.isValidModelFileName(name)) { "Unsupported model file type" }
                    Resolved(normalizeDirect(uri), name)
                } else {
                    suspend fun request(url: String): PhoneModelHttpResponse = fetch(url).also {
                        require(it.body.toByteArray(Charsets.UTF_8).size <= MAX_METADATA_BYTES) { "Model metadata is too large." }
                    }
                    when (uri.host.lowercase()) {
                        "huggingface.co", "www.huggingface.co" -> resolveHuggingFace(uri, preferredName, ::request)
                        "github.com", "www.github.com" -> resolveGitHub(uri, preferredName, ::request)
                        else -> error("Use a direct model file, Hugging Face page, or GitHub repository")
                    }
                }
            } ?: throw IOException("Model lookup timed out. Try a direct model-file link or retry.")
            Result.success(result)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    private fun normalizeDirect(uri: URI): String {
        val path = uri.rawPath
        val host = uri.host.lowercase()
        return when {
            host in setOf("github.com", "www.github.com") && path.contains("/blob/") ->
                "https://raw.githubusercontent.com" + path.replaceFirst("/blob/", "/")
            host in setOf("huggingface.co", "www.huggingface.co") && path.contains("/blob/") ->
                "https://huggingface.co" + path.replaceFirst("/blob/", "/resolve/") + (uri.rawQuery?.let { "?$it" } ?: "")
            else -> uri.toString()
        }.let(ModelDownloadPolicy::validateUrl)
    }

    internal suspend fun fetchMetadataWithClient(http: HttpClient, url: String): PhoneModelHttpResponse {
        val uri = URI(url)
        require(uri.scheme == "https" && uri.host in setOf("huggingface.co", "api.github.com") &&
            uri.port in setOf(-1, 443) && uri.rawUserInfo == null) { "Invalid model metadata address." }
        return http.prepareGet(url) { header(HttpHeaders.Accept, "application/json") }.execute { response ->
            require(response.contentLength()?.let { it <= MAX_METADATA_BYTES } != false) { "Model metadata is too large." }
            val output = ByteArrayOutputStream()
            val channel = response.bodyAsChannel()
            val buffer = ByteArray(16 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = channel.readAvailable(buffer)
                if (count < 0) break
                check(count <= MAX_METADATA_BYTES - output.size()) { "Model metadata is too large." }
                if (count > 0) output.write(buffer, 0, count)
            }
            PhoneModelHttpResponse(response.status.value, output.toString("UTF-8"))
        }
    }

    private suspend fun resolveHuggingFace(uri: URI, preferred: String,
        fetch: suspend (String) -> PhoneModelHttpResponse): Resolved {
        val parts = uri.path.trim('/').split('/').filter(String::isNotBlank)
        val offset = if (parts.firstOrNull() == "models") 1 else 0
        require(parts.size >= offset + 2) { "Hugging Face address must include owner and model" }
        val repo = parts.drop(offset).take(2).joinToString("/")
        require(repositoryPattern.matches(repo)) { "Invalid model repository" }
        val response = fetch("https://huggingface.co/api/models/$repo?blobs=true")
        check(response.status in 200..299) { "Hugging Face model page was not found" }
        val metadata = parse(response.body)
        check(metadata.string("id") == repo) { "Repository metadata did not match the requested model." }
        val revision = metadata.string("sha")?.takeIf(revisionPattern::matches) ?: "main"
        val candidates = metadata.array("siblings").mapNotNull { node ->
            val item = node as? JsonObject ?: return@mapNotNull null
            val path = item.string("rfilename") ?: return@mapNotNull null
            if (!validPath(path)) return@mapNotNull null
            val lfs = item["lfs"] as? JsonObject
            Candidate(path, lfs?.positiveLong("size") ?: item.positiveLong("size"),
                lfs?.string("sha256")?.takeIf(checksumPattern::matches)?.lowercase())
        }
        val selected = choose(candidates, preferred) ?: error("No Android-compatible .task, .litertlm, or .cact model was found")
        return Resolved("https://huggingface.co/$repo/resolve/$revision/${encodePath(selected.path)}",
            preferred.ifBlank { selected.path.substringAfterLast('/') }, selected.bytes, selected.sha256)
    }

    private suspend fun resolveGitHub(uri: URI, preferred: String,
        fetch: suspend (String) -> PhoneModelHttpResponse): Resolved {
        val repo = uri.path.trim('/').split('/').take(2).joinToString("/")
        require(repositoryPattern.matches(repo)) { "GitHub address must include a valid owner and repository" }
        val release = fetch("https://api.github.com/repos/$repo/releases/latest")
        if (release.status in 200..299) {
            val assets = parse(release.body).array("assets").mapNotNull { node ->
                val item = node as? JsonObject ?: return@mapNotNull null
                val name = item.string("name") ?: return@mapNotNull null
                if (!ModelCatalog.isValidModelFileName(name)) return@mapNotNull null
                val address = item.string("browser_download_url") ?: return@mapNotNull null
                if (!address.startsWith("https://github.com/$repo/releases/download/")) return@mapNotNull null
                Candidate(name, item.positiveLong("size"), item.string("digest")?.removePrefix("sha256:")
                    ?.takeIf(checksumPattern::matches)?.lowercase()) to address
            }
            val selected = choose(assets.map { it.first }, preferred)
            if (selected != null) return Resolved(assets.first { it.first == selected }.second,
                preferred.ifBlank { selected.path }, selected.bytes, selected.sha256)
        }
        for (branch in listOf("main", "master")) {
            val commit = fetch("https://api.github.com/repos/$repo/commits/$branch")
            if (commit.status !in 200..299) continue
            val revision = parse(commit.body).string("sha")?.takeIf(revisionPattern::matches) ?: continue
            val tree = fetch("https://api.github.com/repos/$repo/git/trees/$revision?recursive=1")
            if (tree.status !in 200..299) continue
            val candidates = parse(tree.body).array("tree").mapNotNull { node ->
                val item = node as? JsonObject ?: return@mapNotNull null
                val path = item.string("path") ?: return@mapNotNull null
                if (item.string("type") != "blob" || !validPath(path)) return@mapNotNull null
                Candidate(path, item.positiveLong("size"))
            }
            val selected = choose(candidates, preferred) ?: continue
            return Resolved("https://raw.githubusercontent.com/$repo/$revision/${encodePath(selected.path)}",
                preferred.ifBlank { selected.path.substringAfterLast('/') }, selected.bytes)
        }
        error("No compatible model file was found in this GitHub repository or its latest release")
    }

    private fun choose(items: List<Candidate>, preferred: String): Candidate? = items
        .filter { (it.bytes == null || it.bytes <= ModelTransferConstraints.MAX_MODEL_BYTES) &&
            (preferred.isBlank() || it.path.substringAfterLast('/') == preferred) }
        .minByOrNull { item -> extensions.indexOfFirst { item.path.endsWith(it, true) }.let { if (it < 0) Int.MAX_VALUE else it } }

    private fun validPath(path: String): Boolean = path.length <= 1024 && !path.startsWith('/') && '\\' !in path &&
        path.none { it.code < 32 } && path.split('/').all { it.isNotEmpty() && it != "." && it != ".." } &&
        ModelCatalog.isValidModelFileName(path.substringAfterLast('/'))
    private fun encodePath(path: String) = path.split('/').joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
    private fun parse(body: String) = Json.parseToJsonElement(body) as? JsonObject ?: error("Invalid model metadata.")
    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.positiveLong(key: String): Long? = string(key)?.toLongOrNull()?.takeIf { it > 0 }
    private fun JsonObject.array(key: String): JsonArray = this[key] as? JsonArray ?: JsonArray(emptyList())
}
