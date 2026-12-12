package com.example.meowmba.core.update

import android.content.Context
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.install.model.UpdateAvailability
import com.example.meowmba.BuildConfig
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

class PlayUpdateChecker(context: Context) {
    private val app = context.applicationContext
    suspend fun check(): AppUpdateStatus = suspendCancellableCoroutine { continuation ->
        val manager = AppUpdateManagerFactory.create(app)
        manager.appUpdateInfo
            .addOnSuccessListener { info ->
                if (continuation.isActive) continuation.resume(playUpdateStatus(
                    info.updateAvailability(), info.availableVersionCode(), BuildConfig.VERSION_CODE))
            }
            .addOnFailureListener {
                if (continuation.isActive) continuation.resume(AppUpdateStatus.Failed("Google Play could not verify updates"))
            }
    }
}

internal fun playUpdateStatus(availability: Int, availableCode: Int, installedCode: Int): AppUpdateStatus = when (availability) {
    UpdateAvailability.UPDATE_AVAILABLE, UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS ->
        if (availableCode > installedCode) AppUpdateStatus.Available(availableCode) else AppUpdateStatus.UpToDate
    UpdateAvailability.UPDATE_NOT_AVAILABLE -> AppUpdateStatus.UpToDate
    else -> AppUpdateStatus.Failed("Google Play could not verify updates")
}
