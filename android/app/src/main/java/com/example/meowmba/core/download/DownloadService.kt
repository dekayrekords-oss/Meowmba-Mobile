package com.example.meowmba.core.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.example.meowmba.MainActivity
import com.example.meowmba.R
import com.example.meowmba.core.agent.ModelDownloader
import com.example.meowmba.core.agent.ModelTransferConstraints
import com.example.meowmba.core.agent.ModelDownloadPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.Locale

class DownloadService : Service() {

    companion object {
        data class Status(val fileName: String = "", val active: Boolean = false, val received: Long = 0,
            val total: Long? = null, val error: String? = null, val requestId: Long = 0, val completed: Boolean = false)
        private val mutableStatus = kotlinx.coroutines.flow.MutableStateFlow(Status())
        val status: kotlinx.coroutines.flow.StateFlow<Status> = mutableStatus
        const val CHANNEL_ID = "meowmba_download"
        const val NOTIFICATION_ID = 100
        const val ACTION_DOWNLOAD = "com.example.meowmba.DOWNLOAD_MODEL"
        const val ACTION_CANCEL = "com.example.meowmba.CANCEL_MODEL_DOWNLOAD"
        const val EXTRA_URL = "url"
        const val EXTRA_FILE_NAME = "file_name"
        const val EXTRA_FILE_ID = "file_id"
        const val EXTRA_MODELS_DIR = "models_dir"
        const val EXTRA_REQUEST_ID = "request_id"
        const val EXTRA_EXPECTED_BYTES = "expected_bytes"
        const val EXTRA_EXPECTED_SHA256 = "expected_sha256"

        /** Token stays in-process — never in the Intent extras dumpsys can read. */
        @Volatile
        var pendingHfToken: String? = null
        @Volatile private var activeWriter: Job? = null
        @Volatile private var requestSerial = 0L
        // Neither source addresses nor credentials enter public progress state.
        // This process-private fingerprint covers every parameter that controls
        // the destination or bytes; same filename alone never establishes a join.
        @Volatile private var activeRequestFingerprint: String? = null

        private fun requestFingerprint(url: String, fileName: String, fileId: String,
            token: String?, modelsDir: File, constraints: ModelTransferConstraints): String {
            val digest = MessageDigest.getInstance("SHA-256")
            listOf(url, fileName, fileId, token, modelsDir.canonicalPath,
                constraints.expectedBytes?.toString(), constraints.expectedSha256?.lowercase(Locale.ROOT),
                constraints.maximumBytes.toString(), constraints.reserveBytes.toString()).forEach { field ->
                val bytes = field?.toByteArray(Charsets.UTF_8)
                // Length prefixes distinguish null/empty and embedded delimiters.
                digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes?.size ?: -1).array())
                if (bytes != null) digest.update(bytes)
            }
            return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }

        @Synchronized private fun publish(requestId: Long, value: Status): Boolean {
            if (requestId != requestSerial || mutableStatus.value.requestId != requestId) return false
            mutableStatus.value = value.copy(requestId = requestId)
            return true
        }

        @Synchronized private fun finishReservation(requestId: Long, value: Status): Boolean {
            if (requestId != requestSerial || mutableStatus.value.requestId != requestId) return false
            activeRequestFingerprint = null
            pendingHfToken = null
            mutableStatus.value = value.copy(requestId = requestId)
            return true
        }

        @Synchronized private fun isReserved(requestId: Long, fingerprint: String): Boolean =
            requestId == requestSerial && mutableStatus.value.requestId == requestId &&
                mutableStatus.value.active && activeRequestFingerprint == fingerprint

        private fun failureMessage(error: Throwable, url: String? = null, token: String? = null): String {
            val message = ModelDownloadRecovery.failureMessage(error)
            return if (message.contains("://") || (!url.isNullOrBlank() && message.contains(url)) ||
                (!token.isNullOrBlank() && message.contains(token))) {
                "Model download failed. Check the connection and model link, then Retry."
            } else message
        }

        /** A stale model row/notification cannot cancel a different model's transfer. */
        @Synchronized fun cancel(context: Context, expectedFileName: String): Boolean {
            if (!mutableStatus.value.active || mutableStatus.value.fileName != expectedFileName) return false
            val requestId = mutableStatus.value.requestId
            return runCatching {
                context.startService(Intent(context, DownloadService::class.java).apply {
                    action = ACTION_CANCEL
                    putExtra(EXTRA_FILE_NAME, expectedFileName)
                    putExtra(EXTRA_REQUEST_ID, requestId)
                }) ?: error("Android could not find the download service")
                true
            }.getOrElse {
                // A dispatch denial does not prove a running writer stopped.
                // Keep its ownership until completion; stale/pending startup
                // state without a writer can become a retryable error now.
                val running = activeWriter?.isCompleted == false
                val result = mutableStatus.value.copy(active = running, completed = false,
                    error = "Could not cancel the download. Android denied the request. " +
                        if (running) "The download may still be running; try Cancel again." else "You can retry the download.")
                if (running) publish(requestId, result) else finishReservation(requestId, result)
                false
            }
        }

        @Synchronized fun start(
            context: Context,
            url: String,
            fileName: String,
            fileId: String,
            hfToken: String?,
            modelsDir: File
        ) = start(context, url, fileName, fileId, hfToken, modelsDir, ModelTransferConstraints())

        @Synchronized fun start(
            context: Context,
            url: String,
            fileName: String,
            fileId: String,
            hfToken: String?,
            modelsDir: File,
            constraints: ModelTransferConstraints,
        ) {
            require(constraints.maximumBytes == ModelTransferConstraints.MAX_MODEL_BYTES &&
                constraints.reserveBytes == ModelTransferConstraints.STORAGE_RESERVE_BYTES) {
                "Background downloads use the app's fixed file and storage bounds."
            }
            val safeUrl = ModelDownloadPolicy.validateUrl(url)
            require(ModelDownloadPolicy.validFileName(fileName)) { "Use a simple model filename without folders or traversal." }
            val safeDirectory = modelsDir.canonicalFile
            val fingerprint = requestFingerprint(safeUrl, fileName, fileId, hfToken, safeDirectory, constraints)
            if (mutableStatus.value.active || activeWriter?.isCompleted == false) {
                check(mutableStatus.value.active && activeRequestFingerprint == fingerprint) {
                    "Another model request is downloading. Let it finish or cancel it before retrying."
                }
                return
            }
            pendingHfToken = hfToken
            val requestId = ++requestSerial
            activeRequestFingerprint = fingerprint
            // Publish synchronously; two taps before onStartCommand must not
            // queue duplicate downloads or overwrite another request's token.
            mutableStatus.value = Status(fileName, active = true, requestId = requestId)
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_DOWNLOAD
                putExtra(EXTRA_URL, safeUrl)
                putExtra(EXTRA_FILE_NAME, fileName)
                putExtra(EXTRA_FILE_ID, fileId)
                putExtra(EXTRA_MODELS_DIR, safeDirectory.absolutePath)
                putExtra(EXTRA_REQUEST_ID, requestId)
                constraints.expectedBytes?.let { putExtra(EXTRA_EXPECTED_BYTES, it) }
                constraints.expectedSha256?.let { putExtra(EXTRA_EXPECTED_SHA256, it.lowercase(java.util.Locale.ROOT)) }
            }
            // minSdk is 31. ContextCompat's convenience wrapper returns void,
            // so only Context's API preserves a null unresolved-component result.
            try { check(context.startForegroundService(intent) != null) { "Android could not find the download service" } }
            catch (e: Exception) {
                val running = activeWriter?.isCompleted == false
                val value = Status(fileName, active = running, error = if (running)
                    "Download start reported an error. The download may still be running; try Cancel."
                    else "Download could not start. Android denied the request; Retry when ready.")
                if (running) publish(requestId, value) else finishReservation(requestId, value)
                throw IllegalStateException(value.error, e)
            }
        }

        /** Only the observed Android HttpURLConnection cleanup defect is tolerated. */
        internal fun cancelSafely(cancel: () -> Unit) {
            try { cancel() }
            catch (error: Throwable) {
                var cause: Throwable? = error
                repeat(16) {
                    if (cause is IllegalStateException && cause?.message == "Unbalanced enter/exit") {
                        android.util.Log.w("DownloadService", "Swallowed platform okhttp cleanup failure while cancelling a download", error)
                        return
                    }
                    val next = cause?.cause
                    cause = if (next === cause) null else next
                }
                throw error
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var job: Job? = null
    @Volatile private var serviceStartId = 0

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        serviceStartId = startId
        if (intent?.action == ACTION_CANCEL) {
            if (intent.getLongExtra(EXTRA_REQUEST_ID, -1) == requestSerial &&
                intent.getLongExtra(EXTRA_REQUEST_ID, -1) == mutableStatus.value.requestId &&
                intent.getStringExtra(EXTRA_FILE_NAME) == mutableStatus.value.fileName && mutableStatus.value.active) {
                val writer = activeWriter
                cancelSafely { writer?.cancel(kotlinx.coroutines.CancellationException(ModelDownloadRecovery.CANCELLED)) }
                if (writer == null) {
                    finishReservation(requestSerial, Status(mutableStatus.value.fileName, error = ModelDownloadRecovery.CANCELLED))
                    stopSelf(startId)
                }
            } else if (!mutableStatus.value.active && activeWriter?.isCompleted != false) stopSelf(startId)
            return START_NOT_STICKY
        }
        // One writer per service: a second request must not race or cancel a
        // model that is already downloading into the same .part file.
        if (activeWriter?.isCompleted == false) return START_NOT_STICKY
        if (intent?.action != ACTION_DOWNLOAD) {
            if (!mutableStatus.value.active) stopSelf(startId)
            return START_NOT_STICKY
        }
        // Cancel can be delivered while startup has not created a writer yet.
        // A queued old start/cancel must not affect a subsequent retry of the
        // same filename, even when both intents reach the service together.
        val requestId = intent.getLongExtra(EXTRA_REQUEST_ID, -1)
        if (requestId != requestSerial || requestId != mutableStatus.value.requestId || !mutableStatus.value.active) {
            // A stale queued start cannot stop a newer pending reservation.
            if (!mutableStatus.value.active) stopSelf(startId)
            return START_NOT_STICKY
        }

        val url = intent.getStringExtra(EXTRA_URL) ?: return START_NOT_STICKY
        val fileName = intent.getStringExtra(EXTRA_FILE_NAME) ?: return START_NOT_STICKY
        val fileId = intent.getStringExtra(EXTRA_FILE_ID) ?: return START_NOT_STICKY
        val hfToken = pendingHfToken
        val modelsDir = intent.getStringExtra(EXTRA_MODELS_DIR)?.let { File(it) }
            ?: return START_NOT_STICKY
        val constraints = try {
            ModelTransferConstraints(
                expectedBytes = intent.getLongExtra(EXTRA_EXPECTED_BYTES, 0).takeUnless { it == 0L },
                expectedSha256 = intent.getStringExtra(EXTRA_EXPECTED_SHA256),
            )
        } catch (_: IllegalArgumentException) {
            return START_NOT_STICKY
        }
        val fingerprint = runCatching {
            requestFingerprint(ModelDownloadPolicy.validateUrl(url), fileName, fileId, hfToken, modelsDir, constraints)
        }.getOrNull() ?: return START_NOT_STICKY
        // ID alone is insufficient: never consume a queued reservation's token
        // for a changed source/destination/constraint payload.
        if (!isReserved(requestId, fingerprint)) return START_NOT_STICKY

        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification("Starting download…", 0f),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } catch (_: Exception) {
            finishReservation(requestId, Status(fileName, error = "Download could not start. Android denied foreground access; Retry when ready."))
            stopSelf(startId)
            return START_NOT_STICKY
        }

        var terminalStatus = Status(fileName, error = ModelDownloadRecovery.INTERRUPTED, requestId = requestId)
        val launchedJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                publish(requestId, Status(fileName, active = true))
                var lastProgress = 0L
                // Use the same validated destination, cleanup and atomic replace
                // path as foreground downloads. A failed replacement keeps the
                // existing usable model, and cancellation removes its .part file.
                val dest = ModelDownloader(modelsDir, hfTokenProvider = { hfToken }).download(url, fileName, constraints) { progress ->
                    val received = progress.received
                    val total = progress.total
                    val fraction = if (total != null && total > 0) {
                        (received.toFloat() / total).coerceIn(0f, 1f)
                    } else 0f
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastProgress >= 500 || received == total) {
                        lastProgress = now
                        publish(requestId, Status(fileName, true, received, total))
                        updateNotification("Downloading $fileName", fraction)
                    }
                }

                com.example.meowmba.core.security.SecureStorageManager(this@DownloadService)
                    .savePreference("model_downloaded_at:$fileName", System.currentTimeMillis().toString())
                terminalStatus = Status(fileName, received = dest.length(), total = dest.length(), completed = true)

                withContext(Dispatchers.Main) {
                    val notification = buildNotification("$fileName downloaded", 1f)
                    val manager = getSystemService(NotificationManager::class.java)
                    manager.notify(NOTIFICATION_ID, notification)
                }
            } catch (e: Exception) {
                val message = failureMessage(e, url, hfToken)
                terminalStatus = Status(fileName, error = message)
                if (e is kotlinx.coroutines.CancellationException) throw e
                withContext(Dispatchers.Main) {
                    val notification = NotificationCompat.Builder(this@DownloadService, CHANNEL_ID)
                            .setSmallIcon(R.mipmap.ic_launcher)
                            .setContentTitle("Download failed")
                            .setContentText(message.take(120))
                            .setAutoCancel(true)
                            .setContentIntent(openAppIntent())
                            .build()
                    val manager = getSystemService(NotificationManager::class.java)
                    manager.notify(NOTIFICATION_ID, notification)
                }
            }
        }
        synchronized(Companion) {
            // Cancellation/start-dispatch failure may have released a pending
            // request while foreground promotion was in progress.
            if (!isReserved(requestId, fingerprint)) {
                launchedJob.cancel()
                stopSelf(startId)
                return START_NOT_STICKY
            }
            pendingHfToken = null
            job = launchedJob
            activeWriter = launchedJob
        }
        launchedJob.invokeOnCompletion { error ->
            // Publish Retry only after the writer is completely stopped. The old
            // code exposed failure while the old job was still active, so an
            // immediate retry could be ignored and then stopped by that job.
            if (error is kotlinx.coroutines.CancellationException) {
                terminalStatus = Status(fileName, error = ModelDownloadRecovery.CANCELLED)
            }
            val stopId = serviceStartId
            val finished = synchronized(Companion) {
                if (activeWriter === launchedJob) activeWriter = null
                if (job === launchedJob) job = null
                finishReservation(requestId, terminalStatus)
            }
            if (finished) stopSelf(stopId)
        }
        launchedJob.start()

        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        // A cleanup failure must not kill the process.
        //
        // Cancelling a Ktor request while its response body is still open makes
        // the engine close the underlying stream from a coroutine completion
        // handler (io.ktor.client.engine.UtilsKt.attachToUserJob). The Ktor
        // Android engine is HttpURLConnection-backed, so that close lands in the
        // platform's com.android.okhttp, which on some Samsung builds throws
        // IllegalStateException("Unbalanced enter/exit") from an R8-outlined
        // synthetic (com.android.okhttp.Cache$2).
        //
        // kotlinx.coroutines wraps anything a completion handler throws in
        // CompletionHandlerException and rethrows it on the thread that called
        // cancel(). This runs on main, so an uncaught handler throwable escapes
        // to the Looper and kills the app — observed ~3 min apart on an
        // AOT-compiled build (pids 525 and 2089, 2026-09-10).
        //
        // Only that one platform failure is swallowed; anything else still
        // propagates, so this cannot mask a real bug in our own code. The root
        // cause is in platform okhttp, not here; the real fix is moving the
        // model download off the HttpURLConnection-backed Ktor engine.
        cancelSafely { job?.cancel() }
        cancelSafely { scope.cancel() }
        super.onDestroy()
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Model downloads", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun buildNotification(text: String, progress: Float): Notification {
        val max = if (progress > 0) 100 else 0
        val cur = if (progress > 0) (progress * 100).toInt() else 0
        val indeterminate = progress <= 0f

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Model download")
            .setContentText(text)
            .setOngoing(progress < 1f)
            .setProgress(max, cur, indeterminate)
            .setContentIntent(openAppIntent())
            .apply {
                if (progress < 1f) addAction(0, "Cancel", PendingIntent.getService(
                    this@DownloadService, mutableStatus.value.fileName.hashCode() xor requestSerial.hashCode(),
                    Intent(this@DownloadService, DownloadService::class.java).apply {
                        action = ACTION_CANCEL
                        putExtra(EXTRA_FILE_NAME, mutableStatus.value.fileName)
                        putExtra(EXTRA_REQUEST_ID, requestSerial)
                    }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                ))
            }
            .build()
    }

    private fun updateNotification(text: String, progress: Float) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(text, progress))
    }

    private fun openAppIntent(): PendingIntent =
        PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
}
