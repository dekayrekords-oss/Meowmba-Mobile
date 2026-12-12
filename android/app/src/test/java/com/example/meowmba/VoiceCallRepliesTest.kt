package com.example.meowmba

import com.example.meowmba.core.agent.VoiceCallReplies
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class VoiceCallRepliesTest {
    @Test fun onlyTheFinalTranscriptCanClaimItsPreview() = runBlocking {
        val replies = VoiceCallReplies(this)
        replies.prepare(1, "Why does it rain", 40) { "Draft" }
        assertEquals("Draft", replies.takeDraft(1, "why does it rain?", 320)?.await())
        assertNull(replies.takeDraft(1, "Why does it rain?", 321))
        for ((chat,text,time) in listOf(Triple(1L,"Why does it snow?",400L),
            Triple(2L,"Why does it rain?",400L), Triple(1L,"Why does it rain?",4500L))) {
            replies.prepare(1, "Why does it rain", 40) { "Wrong turn" }
            assertNull(replies.takeDraft(chat, text, time))
        }
    }

    @Test fun partialCommandsAndReferencesNeverStartInference() = runBlocking {
        val replies = VoiceCallReplies(this)
        var calls = 0
        for (s in listOf("Open the browser", "Why does it do that?", "Why is this important",
              "How do I", "Where is the", "What is the name of")) {
            replies.prepare(1,s,5) { calls++; "bad" }
            yield()
        }
        assertEquals(0,calls)
    }

    @Test fun firstReplyReturnsWhileQwenIsPendingAndDetailIsSingleUse() = runBlocking {
        val replies = VoiceCallReplies(this)
        val blocked = CompletableDeferred<String>()
        val started = CompletableDeferred<Unit>()
        replies.start(42,"A short answer.",{true}) { started.complete(Unit); blocked.await() }
        started.await()
        assertEquals(42L, replies.detail.value!!.chat)
        assertNull(replies.takeDetail(42))
        assertFalse(blocked.isCompleted)
        blocked.complete("Here is a longer answer.")
        yield()
        assertNull(replies.takeDetail(12))
        assertEquals("Here is a longer answer.",replies.takeDetail(42))
        assertNull(replies.takeDetail(42))
    }

    @Test fun staleJobsNeverPublishEvenIfTheirBackendIgnoresStop() = runBlocking {
        val replies = VoiceCallReplies(this)
        val blocked = CompletableDeferred<Unit>()
        replies.start(8, "Quick", {true}) { withContext(NonCancellable) { blocked.await() }; "Stale" }
        yield()
        replies.start(8,"Fresh", {true}) { "Current detail" }
        blocked.complete(Unit)
        repeat(3) { yield() }
        assertEquals("Current detail", replies.takeDetail(8))
        replies.start(42,"First", {false}) { "Wrong chat" }
        assertNull(replies.detail.value)
        replies.start(42,"First", {true}) { throw IllegalStateException("unavailable") }
        yield()
        assertNull(replies.detail.value)
        replies.clear()
    }

    @Test fun discardTruncatedDetailAndPrivateMarkersBeforeOfferingPlayback() {
        assertEquals("Clouds cool.", VoiceCallReplies.completeDetail("Clouds cool. As the vapor"))
        assertEquals("It reaches 2.5 degrees.", VoiceCallReplies.completeDetail("It reaches 2.5 degrees. 2. More"))
        assertEquals("Water freezes!", VoiceCallReplies.completeDetail("**Water** freezes!"))
        assertNull(VoiceCallReplies.completeDetail("As clouds start forming"))
        assertNull(VoiceCallReplies.completeDetail("1. A partial list"))
        assertNull(VoiceCallReplies.completeDetail("Private.</think> Here."))
    }

    @Test fun noRepeatedOrPrivateDetail() {
        assertFalse(VoiceCallReplies.useful("The answer is 42.","the answer is 42!"))
        assertFalse(VoiceCallReplies.useful("Okay","<think>reasoning</think>Text"))
        assertFalse(VoiceCallReplies.useful("Okay","<|im_end|>"))
        assertTrue(VoiceCallReplies.wantsDetail("Tell me more."))
        assertFalse(VoiceCallReplies.wantsDetail("Tell me more about Mars."))
    }
}
