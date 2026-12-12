package com.example.meowmba.ui.companion

import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File
import java.net.HttpURLConnection

internal data class WorkspaceRunRequest(
    val projectId: String,
    val revision: Long,
    val apkUrl: String,
    val adjacent: Boolean,
)

internal object WorkspaceApkPreview {
    private const val APK_TYPE = "application/vnd.android.package-archive"
    private const val ENTRY_ACTIVITY = "com.meow.generated.MainActivity"
    private const val FLAGS = PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_ACTIVITIES

    data class Launch(val intent: Intent, val message: String? = null, val installerFile: File? = null)
    class Failure(message: String) : Exception(message)

    @Suppress("DEPRECATION")
    fun prepare(context: Context, request: WorkspaceRunRequest): Launch {
        val manager = context.packageManager
        val directory = File(context.cacheDir, "workspace-apks")
        check(directory.isDirectory || directory.mkdirs())
        val file = File.createTempFile("preview-", ".apk", directory)
        var offered = false
        try {
            download(file, request.apkUrl)
            val archive = manager.getPackageArchiveInfo(file.path, FLAGS)
                ?: throw Failure("Android couldn't read this APK. Build it again in Preview.")
            verifyArchive(archive, request)
            val installed = try {
                manager.getPackageInfo(archive.packageName, FLAGS)
            } catch (_: PackageManager.NameNotFoundException) {
                null
            }
            if (installed != null) {
                if (installed.signers() != archive.signers()) {
                    throw Failure("The installed app uses a different signing key.")
                }
                if (installed.longVersionCode > request.revision) {
                    throw Failure("A newer version of this app is already installed.")
                }
                if (installed.longVersionCode == request.revision) {
                    return Launch(launchInstalled(archive.packageName, request.adjacent, Build.VERSION.SDK_INT))
                }
            }
            if (!manager.canRequestPackageInstalls()) {
                return Launch(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", context.packageName, null))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    "Allow installs from Meow, then return to Preview and tap Run app.",
                )
            }
            val content = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val installer = Intent(Intent.ACTION_VIEW).setDataAndType(content, APK_TYPE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .apply { clipData = ClipData.newRawUri("Test APK", content) }
            val target = manager.resolveActivity(installer, PackageManager.MATCH_SYSTEM_ONLY or PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo ?: throw Failure("Android couldn't open the system app installer.")
            installer.component = ComponentName(target.packageName, target.name)
            offered = true
            return Launch(installer, installerFile = file)
        } finally {
            // Android needs the URI until its installer has read the cached APK.
            if (!offered) file.delete()
        }
    }

    internal fun launchInstalled(packageName: String, adjacent: Boolean, sdk: Int): Intent =
        Intent.makeMainActivity(ComponentName(packageName, ENTRY_ACTIVITY)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (adjacent && sdk >= 32) addFlags(Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT)
        }

    private fun verifyArchive(archive: PackageInfo, request: WorkspaceRunRequest) {
        val namespace = Regex("com\\.meow\\.projects\\.a[a-z0-9]{1,24}${request.projectId.take(8)}")
        val main = archive.activities.orEmpty().any { it.name == ENTRY_ACTIVITY && it.exported && it.enabled }
        if (!namespace.matches(archive.packageName) || archive.longVersionCode != request.revision ||
            !main || archive.signers().isEmpty()) {
            throw Failure("This APK doesn't match the selected project version. Build it again in Preview.")
        }
    }

    private fun PackageInfo.signers() = signingInfo?.apkContentsSigners?.toSet().orEmpty()

    private fun download(file: File, url: String) {
        val connection = openWorkspaceConnection(url)
        try {
            if (connection.responseCode != HttpURLConnection.HTTP_OK ||
                connection.contentType?.substringBefore(';') != APK_TYPE) {
                throw Failure("This APK version isn't ready. Build it again in Preview.")
            }
            val bytes = connection.inputStream.use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
            val expected = connection.contentLengthLong
            check(bytes > 0 && (expected < 0 || bytes == expected))
        } finally {
            connection.disconnect()
        }
    }
}
