package com.example.meowmba.core.ring

import org.junit.Assert.*
import org.junit.Test

class Sr16MediaInputTest {
    private fun input(code: Int, direction: Int = 1) = Sr16Frame(direction, Sr16Protocol.body(4, 2, 0, code))
    @Test fun forwardsEachReportedMediaActionWithoutGuessingGestures() {
        val actions = mutableListOf<Sr16MediaAction>()
        val media = Sr16MediaInput({ 0L }, actions::add)
        for (code in listOf(2, 3, 4)) assertTrue(media.receive(input(code), true, true, 3))
        assertEquals(Sr16MediaAction.entries.toList(), actions)
    }
    @Test fun repeatedNextSignalsNeverInventPreviousOrPlayPause() {
        var now = 0L; val actions = mutableListOf<Sr16MediaAction>()
        val media = Sr16MediaInput({ now }, actions::add)
        repeat(3) { media.receive(input(3), true, true, 3); now += 1000 }
        assertEquals(List(3) { Sr16MediaAction.NEXT }, actions)
    }
    @Test fun disabledDisconnectedOrUnconfirmedModesCannotControlMedia() {
        val actions = mutableListOf<Sr16MediaAction>()
        val media = Sr16MediaInput({ 0L }, actions::add)
        assertFalse(media.receive(input(3), false, true, 3))
        assertFalse(media.receive(input(3), true, false, 3))
        for (mode in listOf(null, 0, 1, 2)) assertFalse(media.receive(input(3), true, true, mode))
        assertTrue(actions.isEmpty())
    }
    @Test fun receiptsUnknownCommandsAndSensorFramesNeverControlMedia() {
        val actions = mutableListOf<Sr16MediaAction>()
        val media = Sr16MediaInput({ 0L }, actions::add)
        val invalid = listOf(input(3, 17), input(255), Sr16Frame(1, Sr16Protocol.body(4, 2, 0)),
            Sr16Frame(1, Sr16Protocol.body(4, 2, 0, 3, 0)), Sr16Frame(1, Sr16Protocol.body(2, 36, 16, 3)))
        invalid.forEach { assertFalse(media.receive(it, true, true, 3)) }
        assertTrue(actions.isEmpty())
    }
    @Test fun suppressesOnlyImmediateDuplicatePacketsAndResetsForReconnect() {
        var now = 0L; val actions = mutableListOf<Sr16MediaAction>()
        val media = Sr16MediaInput({ now }, actions::add)
        assertTrue(media.receive(input(3), true, true, 3))
        now = 119; assertFalse(media.receive(input(3), true, true, 3))
        now = 120; assertTrue(media.receive(input(3), true, true, 3))
        media.reset(); assertTrue(media.receive(input(3), true, true, 3))
        assertEquals(3, actions.size)
    }
}
