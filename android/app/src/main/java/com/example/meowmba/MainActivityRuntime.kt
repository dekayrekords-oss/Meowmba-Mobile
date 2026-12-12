package com.example.meowmba

import android.content.Context
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import com.example.meowmba.core.audio.AudioStreamingManager
import com.example.meowmba.core.audio.SpeechService
import com.example.meowmba.core.audio.TextToSpeechManager
import com.example.meowmba.core.notification.NotificationHelper
import com.example.meowmba.core.security.SecureStorageManager
import com.example.meowmba.core.vision.VisionManager
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The companion ViewModel survives Activity recreation, so its injected engines
 * must survive with it. Activity teardown only detaches CameraX from that host;
 * the shared ViewModelStore's final clear releases the engines exactly once.
 * All service contexts are application-scoped. Vision holds its current host
 * weakly and fences callbacks when that lifecycle owner changes.
 */
internal class MainActivityRuntimeViewModel(
    val resources: MainActivityRuntimeResources,
) : ViewModel() {
    override fun onCleared() {
        resources.close()
        super.onCleared()
    }
}

internal class MainActivityRuntimeResources(
    val speechService: SpeechService,
    val ttsManager: TextToSpeechManager,
    val secureStorage: SecureStorageManager,
    val audioStreamingManager: AudioStreamingManager,
    val visionManager: VisionManager,
    val notificationHelper: NotificationHelper,
) {
    private val closed = AtomicBoolean(false)

    fun attach(owner: LifecycleOwner) {
        check(!closed.get()) { "Companion resources have been released" }
        visionManager.attachLifecycleOwner(owner)
    }

    fun detach(owner: LifecycleOwner) {
        if (!closed.get()) visionManager.detachLifecycleOwner(owner)
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        // A failed release must not prevent the remaining owned engines from
        // being stopped. No Activity or ViewModel callback may rearm speech.
        ttsManager.onSpeechStarted = null
        ttsManager.onSpeechFinished = null
        ttsManager.onWordBoundary = null
        listOf<() -> Unit>(
            visionManager::close,
            ttsManager::shutdown,
            speechService::destroy,
            audioStreamingManager::abandonFocus,
        ).forEach { release ->
            runCatching(release).onFailure {
                android.util.Log.w("MainActivityRuntime", "Could not release a companion resource", it)
            }
        }
    }

    companion object {
        fun create(context: Context, owner: LifecycleOwner): MainActivityRuntimeResources {
            val application = context.applicationContext
            return MainActivityRuntimeResources(
                SpeechService(application),
                TextToSpeechManager(application),
                SecureStorageManager(application),
                AudioStreamingManager(application),
                VisionManager(application, owner),
                NotificationHelper(application),
            )
        }
    }
}
