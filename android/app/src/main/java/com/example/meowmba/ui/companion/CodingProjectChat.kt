package com.example.meowmba.ui.companion

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.meowmba.BuildConfig
import com.example.meowmba.core.coding.WorkspaceEntryPoint
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class WorkspaceAddress(val url: String) {
    private val document = Uri.parse(url)
    private val prefix = document.encodedPath.orEmpty().removeSuffix("/workspace")

    private fun route(uri: Uri): String? {
        if (uri.scheme != "http" || uri.encodedAuthority != document.encodedAuthority) return null
        return uri.encodedPath?.takeIf { it.startsWith("$prefix/") }?.removePrefix(prefix)
    }

    fun isDocument(uri: Uri): Boolean = route(uri) == "/workspace"
    fun allows(uri: Uri): Boolean {
        val route = route(uri) ?: return false
        return route in listOf("/workspace", "/workspace/chat.css", "/workspace/chat.js", "/api/session",
            "/api/view", "/api/workspaces") || route.startsWith("/api/workspaces/")
    }

    fun isDownload(uri: Uri): Boolean = route(uri)?.matches(DOWNLOAD) == true
    fun isRun(uri: Uri): Boolean = route(uri)?.matches(RUN) == true

    fun runRequest(
        uri: Uri,
        page: Uri?,
        mainFrame: Boolean,
        userGesture: Boolean,
        redirect: Boolean,
    ): WorkspaceRunRequest? {
        if (!mainFrame || !userGesture || redirect || page == null || !isDocument(page) ||
            uri.encodedFragment != null) return null
        val project = route(uri)?.let(RUN::matchEntire)?.groupValues?.get(1) ?: return null
        val query = uri.encodedQuery?.let(RUN_QUERY::matchEntire) ?: return null
        val revision = query.groupValues[1]
        val apk = document.buildUpon()
            .encodedPath("$prefix/api/workspaces/$project/apk")
            .encodedQuery("revision=$revision")
            .fragment(null)
            .build()
        return WorkspaceRunRequest(project, revision.toLong(), apk.toString(), query.groupValues[2].isNotEmpty())
    }

    private companion object {
        val DOWNLOAD = Regex("/api/workspaces/[0-9a-f]{12}/(?:apk|source|media/[0-9a-f]{16}\\.[a-z0-9]+)")
        val RUN = Regex("/api/workspaces/([0-9a-f]{12})/run")
        val RUN_QUERY = Regex("revision=([1-9][0-9]{0,8})(&adjacent=1)?")
    }
}

internal fun openWorkspaceConnection(url: String): HttpURLConnection =
    (URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
        instanceFollowRedirects = false
        connectTimeout = 5000
        readTimeout = 15000
    }

private object WorkspaceDownloads {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun save(context: Context, url: String, disposition: String?, mime: String?) {
        val app = context.applicationContext
        scope.launch {
            val saved = runCatching { copy(app, url, disposition, mime) }.isSuccess
            withContext(Dispatchers.Main) {
                val message = if (saved) "Saved to Downloads/Meow" else "Couldn't save the file."
                Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun copy(context: Context, url: String, disposition: String?, mime: String?) {
        val connection = openWorkspaceConnection(url)
        val resolver = context.contentResolver
        var pending: Uri? = null
        try {
            check(connection.responseCode == HttpURLConnection.HTTP_OK)
            val type = connection.contentType?.substringBefore(';') ?: mime ?: "application/octet-stream"
            val header = connection.getHeaderField("Content-Disposition") ?: disposition
            val name = URLUtil.guessFileName(url, header, type).substringAfterLast('/').substringAfterLast('\\')
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, type)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Meow")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val item = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
            pending = item
            val bytes = connection.inputStream.use { input ->
                checkNotNull(resolver.openOutputStream(item, "w")).use { output -> input.copyTo(output) }
            }
            val expected = connection.contentLengthLong
            check(expected < 0 || bytes == expected)
            val ready = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            check(resolver.update(item, ready, null, null) == 1)
            pending = null
        } finally {
            connection.disconnect()
            pending?.let { uri -> runCatching { resolver.delete(uri, null, null) } }
        }
    }
}

/** The project conversation is hosted inside Meow Chat. Generated pages are sandboxed by the local server. */
@Composable
internal fun CodingProjectChat(appearance: ChatAppearance, modifier: Modifier = Modifier) {
    val app = LocalContext.current.applicationContext
    var address by remember { mutableStateOf<WorkspaceAddress?>(null) }
    var startupFailed by remember { mutableStateOf(false) }
    var retry by remember { mutableStateOf(0) }
    LaunchedEffect(app, retry) {
        val url = withContext(Dispatchers.IO) { runCatching { WorkspaceEntryPoint.start(app) }.getOrNull() }
        address = url?.let(::WorkspaceAddress)
        startupFailed = url == null
    }
    val workspace = address
    if (workspace == null) {
        Box(modifier) {
            Column(Modifier.align(Alignment.Center).padding(24.dp)) {
                if (startupFailed) {
                    Text("Couldn't open projects", style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = { startupFailed = false; retry += 1 }) { Text("Retry") }
                } else {
                    Text("Starting project workspace")
                }
            }
        }
        return
    }
    val latestAppearance by rememberUpdatedState(appearance)
    val brightness = if (MaterialTheme.colorScheme.surface.luminance() < 0.5f) "dark" else "light"
    val latestBrightness by rememberUpdatedState(brightness)
    fun entryUrl() = buildString {
        append("${workspace.url}?embedded=1&theme=${latestAppearance.key}&brightness=$latestBrightness")
        if (BuildConfig.QA_CHAT_CODING) {
            append("&nativeRun=1")
            if (Build.VERSION.SDK_INT >= 32) append("&splitRun=1")
        }
    }
    fun syncTheme(view: WebView) {
        val uri = view.url?.let { Uri.parse(it) } ?: return
        if (!workspace.isDocument(uri)) return
        view.evaluateJavascript("window.meowSetTheme?.('${latestAppearance.key}', '$latestBrightness')", null)
    }
    var unavailable by remember { mutableStateOf(false) }
    var webView by remember { mutableStateOf<WebView?>(null) }
    val scope = rememberCoroutineScope()
    var runningPreview by remember { mutableStateOf(false) }
    fun openTestApp(context: Context, request: WorkspaceRunRequest) {
        if (runningPreview) return
        runningPreview = true
        scope.launch {
            var prepared: WorkspaceApkPreview.Launch? = null
            try {
                val action = withContext(Dispatchers.IO) { WorkspaceApkPreview.prepare(app, request) }
                prepared = action
                context.startActivity(action.intent)
                action.message?.let { Toast.makeText(app, it, Toast.LENGTH_LONG).show() }
            } catch (error: CancellationException) {
                prepared?.installerFile?.delete()
                throw error
            } catch (error: Exception) {
                prepared?.installerFile?.delete()
                val message = (error as? WorkspaceApkPreview.Failure)?.message ?: "Couldn't open the test app."
                Toast.makeText(app, message, Toast.LENGTH_LONG).show()
            } finally {
                runningPreview = false
            }
        }
    }
    var pendingFiles by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { files ->
        val callback = pendingFiles
        pendingFiles = null
        callback?.onReceiveValue(files.takeIf { it.isNotEmpty() }?.toTypedArray())
    }
    DisposableEffect(Unit) {
        onDispose {
            pendingFiles?.onReceiveValue(null)
            pendingFiles = null
        }
    }
    Box(modifier) {
        AndroidView(modifier = Modifier.fillMaxSize(), factory = { context ->
            WebView(context).apply {
                webView = this
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                settings.setSupportMultipleWindows(false)
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        if (workspace.isRun(request.url)) {
                            if (BuildConfig.QA_CHAT_CODING) {
                                workspace.runRequest(request.url, view.url?.let(Uri::parse), request.isForMainFrame,
                                    request.hasGesture(), request.isRedirect)?.let { openTestApp(context, it) }
                            }
                            return true
                        }
                        return !workspace.allows(request.url) ||
                            (request.isForMainFrame && !workspace.isDocument(request.url) && !workspace.isDownload(request.url))
                    }

                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                        if (workspace.allows(request.url) && !workspace.isRun(request.url)) null else WebResourceResponse(
                            "text/plain", "UTF-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)),
                        )

                    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                        if (request.isForMainFrame) unavailable = true
                    }

                    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                        if (request.isForMainFrame) unavailable = true
                    }

                    override fun onPageFinished(view: WebView, url: String) { syncTheme(view) }
                }
                webChromeClient = object : WebChromeClient() {
                    override fun onShowFileChooser(
                        view: WebView,
                        callback: ValueCallback<Array<Uri>>,
                        parameters: FileChooserParams,
                    ): Boolean {
                        val page = view.url?.let { Uri.parse(it) } ?: return false
                        if (!workspace.isDocument(page)) return false
                        pendingFiles?.onReceiveValue(null)
                        pendingFiles = callback
                        runCatching { picker.launch(arrayOf("image/*", "video/*", "audio/*")) }.onFailure {
                            pendingFiles = null
                            callback.onReceiveValue(null)
                        }
                        return true
                    }

                    override fun onPermissionRequest(request: PermissionRequest) = request.deny()
                }
                setDownloadListener { url, _, disposition, mime, _ ->
                    val target = Uri.parse(url)
                    if (workspace.isDownload(target)) {
                        WorkspaceDownloads.save(context, url, disposition, mime)
                    }
                }
                loadUrl(entryUrl())
            }
        }, update = { view ->
            val selection = appearance.key to brightness
            if (view.tag != selection) {
                view.tag = selection
                syncTheme(view)
            }
        }, onRelease = { view ->
            view.stopLoading()
            view.destroy()
            webView = null
        })
        if (unavailable) Column(Modifier.align(Alignment.Center).padding(24.dp)) {
            Text("Couldn't load projects", style = MaterialTheme.typography.titleLarge)
            TextButton(onClick = { unavailable = false; webView?.loadUrl(entryUrl()) }) { Text("Retry") }
        }
    }
}
