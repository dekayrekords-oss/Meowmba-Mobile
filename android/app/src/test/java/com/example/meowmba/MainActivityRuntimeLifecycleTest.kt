package com.example.meowmba

import android.app.Application
import android.content.ComponentName
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.example.meowmba.core.audio.AudioStreamingManager
import com.example.meowmba.core.audio.SpeechService
import com.example.meowmba.core.audio.TextToSpeechManager
import com.example.meowmba.core.notification.NotificationHelper
import com.example.meowmba.core.security.SecureStorageManager
import com.example.meowmba.core.vision.VisionManager
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Runs the same resource-store/attach/detach contract as MainActivity without
 * starting its database, robot, microphone, account clients or physical camera.
 * The real VisionManager callback/rebind behavior has separate controlled-
 * provider coverage in VisionManagerLifecycleTest.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MainActivityRuntimeLifecycleTest {
    private lateinit var resources: MainActivityRuntimeResources
    private lateinit var tts: TextToSpeechManager
    private lateinit var vision: VisionManager
    private lateinit var audio: AudioStreamingManager
    private lateinit var speech: SpeechService

    @Before fun setup() {
        val application = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(application.packageManager).addActivityIfNotPresent(
            ComponentName(application, RetainedRuntimeHostActivity::class.java))
        speech = mock(SpeechService::class.java)
        tts = mock(TextToSpeechManager::class.java)
        vision = mock(VisionManager::class.java)
        audio = mock(AudioStreamingManager::class.java)
        resources = MainActivityRuntimeResources(speech, tts, mock(SecureStorageManager::class.java),
            audio, vision, mock(NotificationHelper::class.java))
        RetainedRuntimeHostActivity.createResources = { resources }
        RetainedRuntimeHostActivity.creationCount = 0
    }

    @After fun cleanup() {
        RetainedRuntimeHostActivity.createResources = null
        resources.close()
    }

    @Test fun activityRecreationKeepsConsumerAndUsableEnginesUntilFinalClose() {
        val scenario = ActivityScenario.launch(RetainedRuntimeHostActivity::class.java)
        lateinit var first: RetainedRuntimeHostActivity
        lateinit var retainedConsumer: RuntimeConsumerViewModel
        scenario.onActivity {
            first = it
            retainedConsumer = it.consumer
            assertSame(resources, it.runtime.resources)
        }

        scenario.recreate()
        scenario.onActivity {
            assertNotSame(first, it)
            assertSame(retainedConsumer, it.consumer)
            assertSame(tts, it.consumer.tts)
            assertSame(vision, it.consumer.vision)
            it.consumer.tts.speak("Synthetic speech after recreation")
            verify(vision).attachLifecycleOwner(it)
        }

        assertEquals(1, RetainedRuntimeHostActivity.creationCount)
        verify(vision).detachLifecycleOwner(first)
        verify(tts, never()).shutdown()
        verify(vision, never()).close()
        verify(speech, never()).destroy()
        verify(tts).speak("Synthetic speech after recreation")

        scenario.close()
        verify(tts, times(1)).shutdown()
        verify(vision, times(1)).close()
        verify(speech, times(1)).destroy()
        verify(audio, times(1)).abandonFocus()
    }

    @Test fun repeatedFinalReleaseDoesNotCloseEnginesTwice() {
        resources.close()
        resources.close()

        verify(tts, times(1)).shutdown()
        verify(vision, times(1)).close()
        verify(speech, times(1)).destroy()
        verify(audio, times(1)).abandonFocus()
    }

    @Test fun failedCameraReleaseStillReleasesSpeechAndAudio() {
        doThrow(IllegalStateException("Synthetic camera cleanup failure")).`when`(vision).close()

        resources.close()

        verify(tts).shutdown()
        verify(speech).destroy()
        verify(audio).abandonFocus()
    }
}

class RuntimeConsumerViewModel(val tts: TextToSpeechManager, val vision: VisionManager) : ViewModel()

class RetainedRuntimeHostActivity : ComponentActivity() {
    companion object {
        internal var createResources: (() -> MainActivityRuntimeResources)? = null
        internal var creationCount = 0
    }

    internal lateinit var runtime: MainActivityRuntimeViewModel
    internal lateinit var consumer: RuntimeConsumerViewModel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runtime = ViewModelProvider(this, object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                creationCount++
                @Suppress("UNCHECKED_CAST")
                return MainActivityRuntimeViewModel(checkNotNull(createResources).invoke()) as T
            }
        })[MainActivityRuntimeViewModel::class.java]
        runtime.resources.attach(this)
        consumer = ViewModelProvider(this, object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                @Suppress("UNCHECKED_CAST")
                return RuntimeConsumerViewModel(runtime.resources.ttsManager, runtime.resources.visionManager) as T
            }
        })[RuntimeConsumerViewModel::class.java]
    }

    override fun onDestroy() {
        runtime.resources.detach(this)
        super.onDestroy()
    }
}
