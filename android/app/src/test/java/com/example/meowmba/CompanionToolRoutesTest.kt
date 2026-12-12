package com.example.meowmba

import com.example.meowmba.ui.companion.CompanionToolRoutes
import com.example.meowmba.ui.flow.HomeShelves
import org.junit.Assert.*
import org.junit.Test

class CompanionToolRoutesTest {
    @Test fun persistedShelfEntriesResolveAndLegacyAliasesKeepTheirDestination() {
        HomeShelves.TOOLS.forEach { assertNotNull("Saved shelf route: $it", CompanionToolRoutes.canonical(it)) }
        assertEquals(CompanionToolRoutes.canonical("LLM"), CompanionToolRoutes.canonical("Hardware"))
        assertEquals(CompanionToolRoutes.canonical("Auto"), CompanionToolRoutes.canonical("NAV"))
        assertEquals(CompanionToolRoutes.canonical("Robot"), CompanionToolRoutes.canonical("LOOI"))
        assertEquals("Brain", CompanionToolRoutes.canonical("Brain"))
    }

    @Test fun displayLabelsAndUnknownInputNeverBecomeExecutableShortcuts() {
        listOf("Connections", "AI and models", "", "tools", "unknown").forEach {
            assertNull(CompanionToolRoutes.canonical(it))
        }
    }
}
