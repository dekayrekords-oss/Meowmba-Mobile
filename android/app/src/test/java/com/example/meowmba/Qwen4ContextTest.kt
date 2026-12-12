package com.example.meowmba

import com.example.meowmba.core.prepared.OfflineQwen4Model
import com.example.meowmba.core.prepared.Qwen4Chat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Qwen4ContextTest {
    private val gib = 1_073_741_824L

    @Test fun ceilingFollowsThePhonesMemory() {
        assertEquals(32768, OfflineQwen4Model.contextCeiling(16 * gib, false))
        assertEquals(32768, OfflineQwen4Model.contextCeiling(10 * gib + gib * 83 / 100, false))
        assertEquals(16384, OfflineQwen4Model.contextCeiling(9 * gib, false))
        assertEquals(16384, OfflineQwen4Model.contextCeiling(8 * gib, false))
        assertEquals(8192, OfflineQwen4Model.contextCeiling(6 * gib, false))
        assertEquals(4096, OfflineQwen4Model.contextCeiling(4 * gib, false))
        assertEquals(4096, OfflineQwen4Model.contextCeiling(16 * gib, true))
    }

    @Test fun aJobGetsTheRoomItNeedsAndNoMore() {
        assertEquals(3072, OfflineQwen4Model.contextFor(300, 1000, 3072, 32768))
        assertEquals(512, OfflineQwen4Model.contextFor(60, 12, 512, 32768))
        assertEquals(8192, OfflineQwen4Model.contextFor(4000, 2560, 4096, 32768))
        assertEquals(32768, OfflineQwen4Model.contextFor(17000, 2560, 4096, 32768))
        assertEquals(4096, OfflineQwen4Model.contextFor(300, 1000, 8192, 4096))
        assertNull(OfflineQwen4Model.contextFor(31000, 2560, 4096, 32768))
        assertNull(OfflineQwen4Model.contextFor(4000, 2560, 4096, 4096))
        assertEquals(1100L, OfflineQwen4Model.limitSeconds(300, 1000))
        assertTrue(OfflineQwen4Model.limitSeconds(17000, 2560) > 17000 / 7 + 2560 / 2)
    }

    @Test fun earlierTurnsAreKeptWholeNewestFirstWithinTheBudget() {
        val turns = (1..6).map { "question $it " + "q".repeat(600) to "answer $it " + "a".repeat(3000) }
        val all = Qwen4Chat.prompt("Compare them", turns, Qwen4Chat.Depth.HARD, 20_000)
        assertTrue(all.indexOf("question 1 ") in 0 until all.indexOf("question 6 "))
        assertTrue(all.contains("a".repeat(3000)))
        val some = Qwen4Chat.prompt("Compare them", turns, Qwen4Chat.Depth.HARD, 2_800)
        assertTrue(some.contains("question 6 ") && some.contains("question 5 "))
        assertFalse(some.contains("question 4 "))
        assertFalse(Qwen4Chat.prompt("Compare them", turns, Qwen4Chat.Depth.HARD, 0).contains("question 6 "))
    }

    @Test fun interactiveHistoryHasABoundedPromptBudget() {
        assertEquals(6_144, Qwen4Chat.MAX_INTERACTIVE_PROMPT_TOKENS)
        val turns = (1..8).map { "question $it " + "q".repeat(700) to "answer $it " + "a".repeat(5000) }
        val prompt = Qwen4Chat.prompt(
            "Compare them",
            turns,
            Qwen4Chat.Depth.HARD,
            Qwen4Chat.MAX_INTERACTIVE_PROMPT_TOKENS,
        )
        assertTrue(prompt.contains("question 8 "))
        assertFalse(prompt.contains("question 1 "))
    }

    @Test fun chatReceivesOnlyTheNewTextEachTime() {
        assertEquals("Hello", Qwen4Chat.added("", "Hello"))
        assertEquals(" world", Qwen4Chat.added("Hello", "Hello world"))
        assertEquals("", Qwen4Chat.added("Hello world", "Hello world"))
        assertEquals("", Qwen4Chat.added("Hello", "Help"))
    }
}
