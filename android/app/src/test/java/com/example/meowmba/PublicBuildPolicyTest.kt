package com.example.meowmba

import com.example.meowmba.core.config.PublicBuildPolicy
import com.example.meowmba.core.agent.BasicChatPolicy
import com.example.meowmba.core.agent.tools.*
import org.junit.Assert.*
import org.junit.Test

class PublicBuildPolicyTest {
    private fun definition(id: String, environment: ToolEnvironment = ToolEnvironment.PHONE) =
        ToolDefinition(id, id, id, riskLevel = RiskLevel.SAFE, environments = setOf(environment))

    @Test fun forbiddenOperationsCannotMasqueradeAsPhoneTools() {
        for (id in listOf("desktop.run_goal", "logic.run_goal", "blender.scene", "ssh.run", "ssh.meow", "server.shell", "opencode.run", "external.read", "live.session", "glasses.take_photo", "spotify.search", "home.states", "home.call_service", "media.generate_audio", "media.generate_video")) {
            assertFalse(id, PublicBuildPolicy.allowsTool(definition(id), false))
            assertTrue(id, PublicBuildPolicy.allowsTool(definition(id), true))
        }
    }
    @Test fun unknownRemoteToolsAreDeniedButExistingLocalOperationsRemain() {
        for (env in listOf(ToolEnvironment.SERVER, ToolEnvironment.DESKTOP, ToolEnvironment.CLOUD))
            assertFalse(PublicBuildPolicy.allowsTool(definition("new_service.write", env), false))
        for (id in listOf("memory.save", "memory.search", "file.read", "file.write", "project.create", "studio.create_comic", "studio.write_script", "avatar.animate", "vault.note.write", "phone.media_control", "calendar.list_events"))
            assertTrue(id, PublicBuildPolicy.allowsTool(definition(id), false))
        assertTrue(PublicBuildPolicy.allowsTool(definition("github.repos", ToolEnvironment.CLOUD), false))
    }
    @Test fun compiledVariantCannotBeReenabledByAStoredSelection() {
        if (BuildConfig.EXTERNAL_INTEGRATIONS_ENABLED) {
            assertEquals("OpenRouter (Cloud)", PublicBuildPolicy.modelSelection("OpenRouter (Cloud)"))
            assertEquals("https://example.invalid", PublicBuildPolicy.preference("mem0_server_url", "https://example.invalid"))
        } else {
            assertEquals(BasicChatPolicy.LABEL, PublicBuildPolicy.modelSelection("OpenRouter (Cloud)"))
            assertEquals(BasicChatPolicy.LABEL, PublicBuildPolicy.preference("selected_model", "Custom API (Cloud)"))
            assertNull(PublicBuildPolicy.preference("mem0_server_url", "https://example.invalid"))
            assertEquals("RATE", PublicBuildPolicy.preference("neural_substrate", "MALECNS_REMOTE"))
            assertThrows(IllegalStateException::class.java) { PublicBuildPolicy.requireIntegrations() }
        }
        assertEquals("On-device (Local)", PublicBuildPolicy.modelSelection("On-device (Local)"))
        assertEquals("note contents", PublicBuildPolicy.preference("local_note", "note contents"))
    }
    @Test fun registryFiltersRestoredRemoteDefinitionsBeforeTheyCanBeDispatched() {
        val registry = ToolRegistry()
        val tool = object : Tool {
            override val definition = definition("home.call_service")
            override suspend fun execute(args: Map<String, String>): ToolResult = error("Must not execute in public")
        }
        registry.register(tool)
        assertEquals(BuildConfig.EXTERNAL_INTEGRATIONS_ENABLED, registry.byId("home.call_service") != null)
    }
}
