package com.meowmba.shared

import com.meowmba.shared.core.MemoryTextStorage
import com.meowmba.shared.ui.AppearanceMode
import com.meowmba.shared.ui.AppearanceStore
import com.meowmba.shared.ui.AppTheme
import com.meowmba.shared.ui.ChatAppearance
import kotlin.test.Test
import kotlin.test.assertEquals

class ChatAppearanceTest {
    @Test fun chatSelectionPersistsIndependentlyOfAppAppearance() {
        val storage = MemoryTextStorage(mapOf("app_theme" to "desk", "appearance_mode" to "light"))
        val store = AppearanceStore(storage)
        assertEquals(ChatAppearance.Meow, store.chatTheme.value)
        for (style in ChatAppearance.entries) {
            store.setChatTheme(style)
            val reopened = AppearanceStore(storage)
            assertEquals(style, store.chatTheme.value)
            assertEquals(style, reopened.chatTheme.value)
            assertEquals(AppTheme.DESK, reopened.theme.value)
            assertEquals(AppearanceMode.LIGHT, reopened.mode.value)
        }
    }

    @Test fun unknownStoredChatThemeUsesMeow() {
        val store = AppearanceStore(MemoryTextStorage(mapOf("chat_theme" to "obsolete")))
        assertEquals(ChatAppearance.Meow, store.chatTheme.value)
    }
}
