package com.example.meowmba.flow.watch

import androidx.lifecycle.viewModelScope
import com.example.meowmba.ScopedCompanionAndroidMocks
import com.example.meowmba.core.agent.ModelProvider
import com.example.meowmba.core.agent.ModelResponse
import com.example.meowmba.core.database.MessageRole
import com.example.meowmba.core.memory.MemoryRepository
import com.example.meowmba.ui.companion.CompanionViewModel
import com.example.meowmba.ui.companion.DrawerQuery
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails

/**
 * 10. "Chat" in Flow hands the text to the same call the chat screen's Send button makes
 * (`onUserTextSubmitted`), then opens the conversation: the words are stored as the user's turn
 * and the selected model's reply comes back through the normal pipeline.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FlowChatEntryTest {
    private class Provider(private val reply: String) : ModelProvider {
        override val name = "Chat fixture"
        var prompts = 0
        override fun generateStreaming(prompt: String): Flow<ModelResponse> { prompts++; return flowOf(ModelResponse.Complete(reply)) }
        override suspend fun generate(prompt: String): ModelResponse { prompts++; return ModelResponse.Complete(reply) }
    }

    @Test fun chatSendsARealConversationTurnAndGetsTheNormalReply() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val previousIdle = System.getProperty("meowmba.idleAnimations")
        System.setProperty("meowmba.idleAnimations", "false")
        val android = ScopedCompanionAndroidMocks { testScheduler.currentTime }
        // A conversation store that records what it is given and returns empty history.
        val assistantSaved = CompletableDeferred<Unit>()
        val repo = mock(MemoryRepository::class.java) { call ->
            when (call.method.name) {
                "addMessage" -> {
                    if (call.arguments.firstOrNull() == MessageRole.ASSISTANT) assistantSaved.complete(Unit)
                    1L
                }
                "addMemory" -> 1L
                "getRecentMessages", "recallCandidates", "getRecentMemories", "searchMessages", "searchMemories" -> emptyList<Any>()
                "getAllMessages", "getAllMemories", "getPolicies" -> kotlinx.coroutines.flow.emptyFlow<Any>()
                else -> if (call.method.returnType == Boolean::class.javaPrimitiveType) false else kotlin.Unit
            }
        }
        var model: CompanionViewModel? = null
        try {
            val vm = CompanionViewModel(ioDispatcher = dispatcher, memoryRepository = repo).also { model = it }
            vm.setMuted(true)
            val provider = Provider("Tides come from the Moon's pull on the oceans.")
            vm.currentProvider = provider
            assertFalse(vm.uiState.value.isChatExpanded)

            // Exactly what the composer's Chat link does.
            vm.onUserTextSubmitted("why are there tides")
            vm.openChat()
            // The visible reply arrives before the conversation store records it.
            val deadline = System.currentTimeMillis() + 10_000
            while (!assistantSaved.isCompleted && System.currentTimeMillis() < deadline) {
                runCurrent()
                Thread.sleep(20)
            }
            runCurrent()

            assertTrue(vm.uiState.value.isChatExpanded)
            assertTrue("the model was asked", provider.prompts >= 1)
            assertEquals("Tides come from the Moon's pull on the oceans.", vm.uiState.value.deskReplyText)
            // Both turns went to the conversation store, as the user's message and Meow's reply.
            val turns = mockingDetails(repo).invocations.filter { it.method.name == "addMessage" }.map { it.arguments[0] to it.arguments[1] }
            assertTrue(turns.toString(), (MessageRole.USER to "why are there tides") in turns)
            assertTrue(turns.toString(), (MessageRole.ASSISTANT to "Tides come from the Moon's pull on the oceans.") in turns)
        } finally {
            model?.viewModelScope?.coroutineContext?.get(Job)?.cancelAndJoin()
            runCurrent()
            android.close()
            if (previousIdle == null) System.clearProperty("meowmba.idleAnimations") else System.setProperty("meowmba.idleAnimations", previousIdle)
            Dispatchers.resetMain()
        }
    }

    @Test fun ordinaryEntryPointsAreNamedChat() {
        assertEquals("Chat", DrawerQuery.hint("what should I cook tonight?", matchCount = 0, singleLabel = null))
    }
}
