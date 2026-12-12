package com.example.meowmba

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.meowmba.core.agent.BasicChatProvider
import com.example.meowmba.core.agent.BundledChatAssets
import com.example.meowmba.core.agent.ModelResponse
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.toList
import org.junit.Assert.*
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModel
import com.example.meowmba.core.security.SecureStorageManager
import com.example.meowmba.ui.companion.CompanionViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import org.junit.Test
import org.junit.Before
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith

/** Actual bundled bytes and native CPU replies; dedicated fresh QA device only. */
@RunWith(AndroidJUnit4::class)
class BasicChatInferenceDeviceTest {
    @Before fun requireDedicatedQaTarget() {
        Qa229DeviceGuard.requireTarget()
    }

    @Test fun actualCpuCancellationReleasesLeaseAndNextChatAnswers() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val provider = BasicChatProvider(context)
        val firstPartial = CompletableDeferred<Unit>()
        val request = launch {
            provider.generateStreaming("List the numbers from one to one hundred, with a short description for each number.").collect {
                if (it is ModelResponse.Partial && it.text.isNotBlank()) firstPartial.complete(Unit)
                if (it is ModelResponse.Error) error("Native cancellation probe failed: ${it.message}")
            }
        }
        var activeAtStop = false
        try {
            withTimeout(30000) { firstPartial.await() }
            activeAtStop = request.isActive && com.example.meowmba.core.agent.LocalInferenceRuntime.isGenerating
            assumeTrue("Native reply completed before Stop; this run does not establish active cancellation", activeAtStop)
        }
        finally {
            val stopAt = android.os.SystemClock.elapsedRealtime()
            withTimeout(5000) { request.cancelAndJoin() }
            println("BASIC_CHAT_NATIVE_ACTIVE_BEFORE_STOP=$activeAtStop")
            println("BASIC_CHAT_NATIVE_STOP_MS=${android.os.SystemClock.elapsedRealtime() - stopAt}")
        }
        assertFalse("Native generation lease retained after Stop", com.example.meowmba.core.agent.LocalInferenceRuntime.isGenerating)
        val results = withTimeout(30000) { provider.generateStreaming("What is two plus two? Reply briefly.").toList() }
        assertTrue("Native retry errors: $results", results.none { it is ModelResponse.Error })
        val answer = results.filterIsInstance<ModelResponse.Complete>().lastOrNull()?.text.orEmpty()
        println("BASIC_CHAT_NATIVE_RETRY_REPLY=$answer")
        assertTrue(answer.contains("4") || answer.contains("four", ignoreCase = true))
    }
    @Test fun gpuBackendCompatibilityProbe() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val path = BundledChatAssets.prepare(context, BasicChatProvider.SPEC)
        val provider = com.example.meowmba.core.agent.LiteRtProvider(context, path.path)
        val results = withTimeout(60000) { provider.generateStreaming("What is the capital of France? Reply briefly. /no_think").toList() }
        assertTrue("GPU/native errors: $results", results.none { it is ModelResponse.Error })
        val answer = results.filterIsInstance<ModelResponse.Complete>().lastOrNull()?.text.orEmpty()
        println("QWEN_GPU_COMPATIBILITY_REPLY=$answer")
        assertTrue(answer.contains("Paris", ignoreCase = true))
    }
    @Test fun freshUnconfiguredDefaultChatAnswersThroughViewModel() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val storage = SecureStorageManager(context)
        assertNull(storage.getPreference("selected_model"))
        assertNull(storage.getApiKey("openai"))
        assertNull(storage.getApiKey("openrouter"))
        val store = ViewModelStore()
        lateinit var vm: CompanionViewModel
        instrumentation.runOnMainSync {
            vm = ViewModelProvider(store, object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = CompanionViewModel(secureStorage = storage) as T
            })[CompanionViewModel::class.java]
            assertTrue(vm.uiState.value.loadedModels.basicChatSelected)
            vm.onUserTextSubmitted("What is the capital of France? Reply briefly.")
        }
        try {
            val response = withTimeout(60000) { vm.uiState.first { it.liveAssistantReply.orEmpty().contains("Paris", ignoreCase = true) } }
            assertTrue(response.loadedModels.basicChatPackaged)
            println("BASIC_CHAT_FRESH_DEFAULT_REPLY=${response.liveAssistantReply}")
        } finally { instrumentation.runOnMainSync { store.clear() } }
    }

    @Test fun pinnedOfflineCpuModelAnswersTwoTurnsAndRefusesPlanning() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue("install-time model pack missing", BasicChatProvider.packaged(context))
        val path = BundledChatAssets.prepare(context, BasicChatProvider.SPEC)
        assertEquals(BasicChatProvider.SPEC.byteCount, path.length())
        val provider = BasicChatProvider(context)
        assertTrue(provider.generate("Use a browser and buy something") is ModelResponse.Error)
        val questions = listOf("What is the capital of France? Reply in one short sentence.",
            "What is two plus two? Reply briefly.")
        for ((index, question) in questions.withIndex()) {
            val results = withTimeout(240000) { provider.generateStreaming(question).toList() }
            val errors = results.filterIsInstance<ModelResponse.Error>()
            assertTrue("native reply error: ${errors.joinToString()}", errors.isEmpty())
            val answer = results.filterIsInstance<ModelResponse.Complete>().lastOrNull()?.text.orEmpty()
            assertTrue("native reply empty", answer.isNotBlank())
            if (index == 0) assertTrue("capital quality probe failed: $answer", answer.contains("Paris", ignoreCase = true))
            else assertTrue("arithmetic quality probe failed: $answer", answer.contains("4") || answer.contains("four", ignoreCase = true))
            println("BASIC_CHAT_CPU_PROBE_$index=$answer")
        }
    }
}
