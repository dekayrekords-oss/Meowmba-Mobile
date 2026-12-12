package com.example.meowmba

import com.example.meowmba.core.agent.Lfm3ConversationWindow
import org.junit.Assert.*
import org.junit.Test

class Lfm3ConversationWindowTest {
    @Test fun changingVisibleConversationCannotRecallThePreviousOne() {
        val window = Lfm3ConversationWindow()
        assertTrue(window.messagesFor("first").isEmpty())
        window.complete("first", "The code is PEAR", "OK")
        assertEquals(2, window.messagesFor("first").size)
        assertTrue(window.messagesFor("second").isEmpty())
        window.complete("second", "Hello", "Hi")
        assertFalse(window.messagesFor("second").toString().contains("PEAR"))
    }
    @Test fun staleCompletionCannotRepopulateANewConversation() {
        val window = Lfm3ConversationWindow()
        window.messagesFor("old"); window.messagesFor("new")
        try { window.complete("old", "stale", "response"); fail("Stale turn accepted") }
        catch (_: IllegalStateException) { }
        assertTrue(window.messagesFor("new").isEmpty())
    }
    @Test fun boundsRemoveWholeExchangesAndUnloadClearsEverything() {
        val window = Lfm3ConversationWindow()
        window.messagesFor("one")
        repeat(3) { window.complete("one", "question$it", "answer$it") }
        assertEquals(listOf("question1", "answer1", "question2", "answer2"), window.messagesFor("one").map { it.second })
        window.complete("one", "猫".repeat(700), "OK")
        assertTrue(window.messagesFor("one").isEmpty())
        window.clear()
        assertTrue(window.messagesFor("one").isEmpty())
    }
}
