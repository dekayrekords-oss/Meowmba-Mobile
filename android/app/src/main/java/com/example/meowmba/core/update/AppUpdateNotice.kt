package com.example.meowmba.core.update

sealed interface AppUpdateStatus {
    data object Idle : AppUpdateStatus
    data object Checking : AppUpdateStatus
    data class Available(val versionCode: Int) : AppUpdateStatus
    data object UpToDate : AppUpdateStatus
    data class Failed(val reason: String) : AppUpdateStatus
}

data class AppUpdateNoticeState(
    val status: AppUpdateStatus = AppUpdateStatus.Idle,
    val dismissedVersion: Int = 0,
    val lastAvailableVersion: Int = 0,
) {
    val availableVersion: Int get() = (status as? AppUpdateStatus.Available)?.versionCode ?: lastAvailableVersion
    val visible: Boolean get() = availableVersion > dismissedVersion
}

fun dismissUpdate(state: AppUpdateNoticeState): AppUpdateNoticeState =
    state.copy(dismissedVersion = maxOf(state.dismissedVersion, state.availableVersion))

fun shouldCheckUpdate(nowMs: Long, lastCheckMs: Long, force: Boolean = false, intervalMs: Long = 86_400_000L): Boolean =
    force || lastCheckMs <= 0L || nowMs < lastCheckMs || nowMs - lastCheckMs >= intervalMs
