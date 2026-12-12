package com.example.meowmba.ui.companion

import com.example.meowmba.core.agent.LocalModelOption
import com.example.meowmba.core.agent.ModelTransferConstraints
import com.example.meowmba.core.agent.ModelDownloader
import com.example.meowmba.core.download.DownloadService
import com.example.meowmba.core.download.ModelDownloadRecovery
import com.example.meowmba.core.security.SecureStorageManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/** Owns curated model download policy while leaving UI state ownership to the ViewModel. */
class CompanionModelDownloads(
    private val scope: CoroutineScope,
    private val downloader: ModelDownloader?,
    private val secureStorage: SecureStorageManager?,
    private val downloadServiceStarter: ((android.content.Context, String, String, String, String?, File, ModelTransferConstraints) -> Unit)? = null,
    private val isImportRunning: () -> Boolean,
    private val readProgress: (String) -> ModelDownloader.DownloadProgress? = { null },
    private val setProgress: (String, ModelDownloader.DownloadProgress) -> Unit,
    private val setError: (String, String) -> Unit,
    private val recordDownload: (File) -> Unit,
    private val install: (String) -> Unit,
    private val loadNeedle: (File) -> Unit,
    private val refresh: () -> Unit,
    private val recordIntegrity: (File, ModelTransferConstraints) -> Unit = { _, _ -> },
) {
    fun downloadModel(option: LocalModelOption) {
        if (isImportRunning()) return setError(option.id, "Let the current model import finish first.")
        val dl = downloader ?: return setError(option.id, "Downloads are unavailable in this build")
        readProgress(option.id)?.let { existing ->
            if (!existing.done && existing.error == null) return
        }
        setProgress(option.id, ModelDownloader.DownloadProgress())
        scope.launch {
            try {
                // UI presence checks stay cheap; only an explicit download
                // action performs authoritative existing-file verification.
                val existing = try { dl.verifyInstalled(option) }
                    catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (_: Exception) { null } // Re-download; retain the old file until verified promotion.
                if (existing != null) {
                    if (option.expectedSha256 != null)
                        recordIntegrity(existing, ModelTransferConstraints(option.expectedBytes, option.expectedSha256))
                    if (option.id == "needle-3") loadNeedle(existing)
                    setProgress(option.id, ModelDownloader.DownloadProgress(existing.length(), existing.length(), done = true))
                    refresh()
                    return@launch
                }
                if (option.requiresHfToken && secureStorage?.getApiKey("huggingface").isNullOrBlank()) {
                    setError(option.id, "Needs a Hugging Face token with read access — add it in AI and models → Local → Settings, then accept the model's license on its page")
                    return@launch
                }
                val constraints = ModelTransferConstraints(option.expectedBytes, option.expectedSha256)
                val starter = downloadServiceStarter
                val ctx = secureStorage?.context
                if (starter == null || ctx == null) {
                    val file = dl.download(option.downloadUrl, option.fileName, constraints) { setProgress(option.id, if (it.done) it.copy(done = false) else it) }
                    recordIntegrity(file, constraints)
                    recordDownload(file)
                    if (option.id == "needle-3") loadNeedle(file)
                    refresh()
                    setProgress(option.id, ModelDownloader.DownloadProgress(file.length(), file.length(), done = true))
                    return@launch
                }
                starter(ctx, option.downloadUrl, option.fileName, option.id,
                    secureStorage?.getApiKey("huggingface"), dl.destinationFor(option.fileName).parentFile!!, constraints)
                val target = dl.destinationFor(option.fileName)
                val requestId = DownloadService.status.value.requestId
                check(requestId > 0 && DownloadService.status.value.fileName == option.fileName) { "Download did not acknowledge the request" }
                var staleTicks = 0
                while (true) {
                    delay(2000)
                    val status = DownloadService.status.value
                    if (status.requestId != requestId) {
                        setError(option.id, "The download request changed. Check installed models or retry.")
                        break
                    }
                    if (status.fileName == option.fileName && status.completed && !status.active && status.error == null && target.isFile) {
                        dl.verifyFile(target, constraints)
                        val verifiedStatus = DownloadService.status.value
                        check(verifiedStatus.requestId == requestId && verifiedStatus.completed && !verifiedStatus.active && verifiedStatus.error == null) {
                            "The download request changed during verification. Check installed models or retry."
                        }
                        recordIntegrity(target, constraints)
                        recordDownload(target)
                        setProgress(option.id, ModelDownloader.DownloadProgress(target.length(), target.length(), done = true))
                        if (option.id == "needle-3") loadNeedle(target)
                        refresh()
                        break
                    }
                    val interrupted = ModelDownloadRecovery.interrupted(status.fileName, status.active, status.error, option.fileName)
                    if (interrupted != null) {
                        setError(option.id, interrupted)
                        break
                    }
                    val part = File(target.parentFile, "${option.fileName}.part")
                    if (part.isFile) {
                        staleTicks = 0
                        setProgress(option.id, ModelDownloader.DownloadProgress(part.length(), status.total))
                    } else if (++staleTicks > 30) {
                        setError(option.id, "Download timed out or was cancelled")
                        break
                    }
                }
            } catch (error: Exception) {
                setError(option.id, ModelDownloadRecovery.failureMessage(error))
                if (error is kotlinx.coroutines.CancellationException) throw error
            }
        }
    }
}
