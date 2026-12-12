package com.example.meowmba

import com.example.meowmba.core.prepared.Qwen4Conversation
import com.example.meowmba.core.prepared.Qwen4Chat
import com.example.meowmba.core.audio.SpeechChunker
import com.example.meowmba.core.agent.Lfm3QaChat
import com.example.meowmba.core.audio.VoiceEndpointing
import org.junit.Assert.*
import org.junit.Test

class Qwen4VoiceSessionTest {
    @Test fun removeOnlyLeadingRoutes() {
        assertEquals("What is 13 times 17?", Qwen4Chat.question("Use Qwen 4. What is 13 times 17?", false))
        assertEquals("explain rain", Qwen4Chat.question("ask Qwen four to explain rain", true))
        assertEquals("Why is Qwen slow?", Qwen4Chat.question("Why is Qwen slow?", true))
        assertEquals("What if I use Qwen 4?", Qwen4Chat.question("What if I use Qwen 4?", true))
        assertEquals("Use Qwen 4", Qwen4Chat.question("Use Qwen 4", true))
        assertEquals("why does it rain", Qwen4Chat.question("use Gwen four why does it rain", true))
        assertEquals(Qwen4Chat.Depth.HARD, Qwen4Chat.depth("Ask Gwen four about robots", true))
        assertNull(Qwen4Chat.depth("Ask Gwen about robots", true))
        assertNull(Qwen4Chat.depth("Use Gwen four", false))
    }

    @Test fun nativeStateOnlyReusedWhenScopeAndRoomMatch() {
        assertTrue(Qwen4Conversation.canContinue(true, 96, 16, 96, 4096))
        assertFalse(Qwen4Conversation.canContinue(false, 96, 16, 96, 4096))
        assertFalse(Qwen4Conversation.canContinue(true, 0, 16, 96, 4096))
        assertFalse(Qwen4Conversation.canContinue(true, 4000, 16, 96, 4096))
        assertFalse(Qwen4Conversation.canContinue(true, Int.MAX_VALUE, 16, 96, 4096))
    }

    @Test fun nativeTextDeltasRespectReset() {
        assertEquals("rain falls", Qwen4Conversation.update("rain", " falls", false))
        assertEquals("snow", Qwen4Conversation.update("rain", "snow", true))
    }

    @Test fun recoveryFitsWholeExchanges() {
        val turns = listOf("old" to "x".repeat(1200), "second" to "new")
        val restored = Qwen4Chat.restoreQuestion("next", turns, 250)
        assertTrue(restored.contains("second"))
        assertFalse(restored.contains("old"))
        assertTrue(restored.endsWith("next"))
        assertEquals("next", Qwen4Chat.restoreQuestion("next", turns, 65))
    }

    @Test fun speechQueuesOnlyAnIntactOpening() {
        val lead = "Rain falls from clouds"
        val full = "$lead when water drops get heavy."
        val chunk = SpeechChunker.nextChunk(full.dropLast(1), 0, true)
        assertEquals(lead, chunk)
        assertEquals(full, chunk + SpeechChunker.nextChunk(full, lead.length, true))
        assertNull(SpeechChunker.nextChunk(full.dropLast(1), 0))
        assertNull(SpeechChunker.nextChunk("Rain happens when ", 0, true))
    }

    @Test fun endpointsProtectHesitation() {
        assertEquals(500L, VoiceEndpointing.acousticPauseMs("why does it rain"))
        for (s in listOf("could you", "what is", "tell me about", "why is the", "and", "it was..."))
            assertEquals(s, 1600L, VoiceEndpointing.acousticPauseMs(s))
    }

    @Test fun commonVoiceRecognitionErrorsKeepQuestionAndModelSeparate() {
        for (route in listOf("Use Gwynfort.", "Ask when for", "Use the big model.")) {
            val request = "$route What is seven times nine?"
            assertEquals(Qwen4Chat.Depth.HARD, Qwen4Chat.depth(request, true))
            assertEquals("What is seven times nine?", Qwen4Chat.question(request, true))
            assertNull(Qwen4Chat.depth(request, false))
        }
        assertNull(Qwen4Chat.depth("Ask when for next week's schedule", true))
        assertNull(Qwen4Chat.depth("What did Gwynfort do?", true))
    }
    @Test fun voicePromptRetainsOrdinaryFollowUps() {
        for (q in listOf("Why is this important?", "Who is she?", "Why does it do that?", "How does that work?",
                "Why is your name Meow?", "What is the other one?", "And what about the ocean?")) {
            assertFalse(q, Lfm3QaChat.independentQuestion(q))
        }
        for (q in listOf("Why is the sky blue?", "Where is Vancouver?", "How do bicycles work?", "Why does it rain ?", "Why does it rain?"))
            assertTrue(q, Lfm3QaChat.independentQuestion(q))
    }
    @Test fun unstablePartialsNeverShortCircuitTheDecoder() {
        assertFalse(VoiceEndpointing.readyForFinalPass("why is the sky", "why is the"))
        assertFalse(VoiceEndpointing.readyForFinalPass("can you tell me about", "can you tell me about"))
        assertFalse(VoiceEndpointing.readyForFinalPass("tell me a good joke", "tell me a good joke"))
        assertTrue(VoiceEndpointing.readyForFinalPass("why is the sky blue", "why is the sky blue"))
    }
}
