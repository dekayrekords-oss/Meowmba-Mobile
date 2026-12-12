package com.example.meowmba

import android.content.Context
import com.example.meowmba.core.agent.BasicChatProvider
import com.example.meowmba.core.agent.DeviceTopic
import com.example.meowmba.core.audio.MicOwner
import com.example.meowmba.core.audio.SpeechSynthesizer
import com.example.meowmba.core.security.SecureStorageManager
import com.example.meowmba.ui.companion.CompanionViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.*

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceQuestionTurnTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val models = TestCompanionModels()
    private class Voice : SpeechSynthesizer {
        override var onSpeechStarted: (() -> Unit)? = null
        override var onSpeechFinished: (() -> Unit)? = null
        override var onWordBoundary: ((Int, Int) -> Unit)? = null
        val spoken = mutableListOf<String>()
        override fun speak(text: String) { spoken += text }
        override fun stop() {}
        override fun shutdown() {}
    }
    @Before fun setup() {
        Dispatchers.setMain(dispatcher)
        System.setProperty("meowmba.idleAnimations", "false")
        MicOwner.resetForTest()
    }
    @After fun cleanup() { models.close(); MicOwner.resetForTest(); Dispatchers.resetMain() }
    private fun model(voice: Voice, facts: suspend (Context, Set<DeviceTopic>) -> List<String>): CompanionViewModel {
        val context = mock(Context::class.java)
        `when`(context.applicationContext).thenReturn(context)
        val storage = mock(SecureStorageManager::class.java)
        `when`(storage.context).thenReturn(context)
        return CompanionViewModel(ttsManager = voice, secureStorage = storage,
            ioDispatcher = dispatcher, elapsedRealtimeMs = { 0L }, deviceQuestionFacts = facts).also {
            models.add(it)
            it.currentProvider = BasicChatProvider(context)
            CompanionViewModel::class.java.getDeclaredField("lastUserTurnAt").apply { isAccessible = true }
                .setLong(it, System.currentTimeMillis())
        }
    }
    private fun entry(vm: CompanionViewModel, text: String): Boolean =
        CompanionViewModel::class.java.getDeclaredMethod("handleBasicChatEntry", String::class.java)
            .apply { isAccessible = true }.invoke(vm, text) as Boolean

    @Test fun delayedPhoneReadingCannotSpeakAfterStop() = runTest(dispatcher) {
        val pending = CompletableDeferred<List<String>>()
        val voice = Voice()
        val vm = model(voice) { _, _ -> pending.await() }
        assertTrue(entry(vm, "How much RAM is left?"))
        assertTrue(entry(vm, "stop"))
        val afterStop = voice.spoken.toList()
        val displayedAfterStop = vm.uiState.value.features.deskReplyText
        pending.complete(listOf("Synthetic stale RAM reading")); runCurrent()
        assertEquals(afterStop, voice.spoken)
        assertEquals(displayedAfterStop, vm.uiState.value.features.deskReplyText)
        assertFalse(voice.spoken.any { "stale" in it })
    }

    @Test fun latestQuestionOwnsTheReplyWithoutLoadingChatModel() = runTest(dispatcher) {
        val first = CompletableDeferred<List<String>>()
        val voice = Voice()
        val asked = mutableListOf<Set<DeviceTopic>>()
        val vm = model(voice) { _, topics ->
            asked += topics
            if (DeviceTopic.MEMORY in topics) first.await() else listOf("Synthetic current battery reading")
        }
        assertTrue(entry(vm, "How much RAM is left?"))
        assertTrue(entry(vm, "What's my battery at?")); runCurrent()
        assertTrue(vm.uiState.value.features.deskReplyText.orEmpty().contains("current battery"))
        first.complete(listOf("Synthetic stale RAM reading")); runCurrent()
        assertFalse(voice.spoken.any { "stale" in it })
        assertTrue(vm.uiState.value.features.deskReplyText.orEmpty().contains("current battery"))
        assertEquals(listOf(setOf(DeviceTopic.MEMORY), setOf(DeviceTopic.POWER)), asked)
    }
}
