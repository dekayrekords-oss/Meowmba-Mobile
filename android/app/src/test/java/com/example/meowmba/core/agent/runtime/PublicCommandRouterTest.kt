package com.example.meowmba.core.agent.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PublicCommandRouterTest {
    @Test fun `opens youtube through the public action gate`() {
        val result = PublicCommandRouter.route("Hey Meow, open YouTube")
        assertEquals("phone.launch_app", (result as PublicCommandRouter.Decision.Action).intent.toolId)
        assertEquals("youtube", result.intent.args["name"]?.lowercase())
    }

    @Test fun `wake prefix and polite launch remain actionable`() {
        val result = PublicCommandRouter.route("Could you please open YouTube")
        assertEquals("phone.launch_app", (result as PublicCommandRouter.Decision.Action).intent.toolId)
    }

    @Test fun `compound open and search is unavailable without partial launch`() {
        val result = PublicCommandRouter.route("open YouTube and search for cats")
        assertTrue(result is PublicCommandRouter.Decision.Unavailable)
    }

    @Test fun `ordinary chat stays conversation`() {
        assertEquals(PublicCommandRouter.Decision.Conversation, PublicCommandRouter.route("How are you?"))
    }

    @Test fun `restricted routes never pass the public gate`() {
        assertFalse(PublicCommandRouter.route("run on my computer: open YouTube")
            is PublicCommandRouter.Decision.Action)
        assertEquals(PublicCommandRouter.Decision.Conversation, PublicCommandRouter.route("send an email to bob@example.com"))
    }

    @Test fun `simple media and settings remain available`() {
        assertEquals("phone.media_control", (PublicCommandRouter.route("pause the music") as PublicCommandRouter.Decision.Action).intent.toolId)
        assertEquals("phone.open_settings", (PublicCommandRouter.route("open settings") as PublicCommandRouter.Decision.Action).intent.toolId)
    }

    @Test fun `action model admission rejects casual and dependent requests`() {
        assertTrue(PublicCommandRouter.mayUseActionModel("Hey Meow, open YouTube"))
        assertTrue(PublicCommandRouter.mayUseActionModel("please pause the music"))
        listOf("How are you?", "open YouTube and search for cats", "open it", "show me what you can do", "I saw a video on YouTube")
            .forEach { assertFalse(it, PublicCommandRouter.mayUseActionModel(it)) }
    }

    @Test fun `filtered registry exposes only public adapters`() {
        val full = com.example.meowmba.core.agent.tools.ToolRegistry()
        listOf("phone.launch_app", "phone.list_apps", "phone.open_url", "phone.open_settings", "phone.media_control", "phone.run_goal")
            .forEach { id -> full.register(fakeTool(id)) }
        val filtered = PublicCommandRouter.actionRegistry(full)
        assertTrue(filtered.byId("phone.launch_app") != null)
        assertTrue(filtered.byId("phone.media_control") != null)
        assertTrue(filtered.byId("phone.run_goal") == null)
    }

    private fun fakeTool(id: String) = object : com.example.meowmba.core.agent.tools.Tool {
        override val definition = com.example.meowmba.core.agent.tools.ToolDefinition(id, id, id, riskLevel = com.example.meowmba.core.agent.tools.RiskLevel.SAFE)
        override suspend fun execute(args: Map<String, String>) = com.example.meowmba.core.agent.tools.ToolResult.Success("ok")
    }
}
