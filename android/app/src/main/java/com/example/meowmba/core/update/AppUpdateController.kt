package com.example.meowmba.core.update

import android.content.Context
import android.content.SharedPreferences
import com.example.meowmba.BuildConfig
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Main-thread controller shared by the foreground notice and Settings. */
class AppUpdateController internal constructor(
    private val prefs: SharedPreferences,
    private val installedCode: Int,
    private val checkAvailability: suspend () -> AppUpdateStatus,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val cached = prefs.getInt("available_version", 0)
    private val _state = MutableStateFlow(AppUpdateNoticeState(
        status = if (cached > installedCode) AppUpdateStatus.Available(cached) else AppUpdateStatus.Idle,
        dismissedVersion = prefs.getInt("dismissed_version", 0),
    ))
    val state: StateFlow<AppUpdateNoticeState> = _state.asStateFlow()
    private var job: Job? = null

    fun check(scope: CoroutineScope, force: Boolean = false) {
        if (job?.isActive == true || !shouldCheckUpdate(nowMs(), prefs.getLong("last_check", 0), force)) return
        job = scope.launch {
            val previous = _state.value
            _state.value = previous.copy(status = AppUpdateStatus.Checking, lastAvailableVersion = previous.availableVersion)
            try {
                val result = try { withTimeout(8_000) { checkAvailability() } }
                catch (_: TimeoutCancellationException) { AppUpdateStatus.Failed("Google Play did not respond") }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { AppUpdateStatus.Failed("Google Play could not verify updates") }
                val available = when (result) {
                    is AppUpdateStatus.Available -> result.versionCode
                    is AppUpdateStatus.Failed -> previous.availableVersion
                    else -> 0
                }
                _state.value = _state.value.copy(status = result, lastAvailableVersion = available)
                prefs.edit().putLong("last_check", nowMs())
                    .putInt("available_version", available).apply()
            } catch (e: CancellationException) {
                _state.value = _state.value.copy(status = previous.status, lastAvailableVersion = previous.availableVersion)
                throw e
            } finally { job = null }
        }
    }

    fun dismiss() {
        val next = dismissUpdate(_state.value)
        _state.value = next
        prefs.edit().putInt("dismissed_version", next.dismissedVersion).apply()
    }

    companion object {
        @Volatile private var instance: AppUpdateController? = null
        fun get(context: Context): AppUpdateController = instance ?: synchronized(this) {
            instance ?: context.applicationContext.let { app ->
                AppUpdateController(app.getSharedPreferences("app_updates", Context.MODE_PRIVATE),
                    BuildConfig.VERSION_CODE, PlayUpdateChecker(app)::check).also { instance = it }
            }
        }
    }
}
