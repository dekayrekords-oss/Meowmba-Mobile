package com.example.meowmba

import com.example.meowmba.core.agent.ModelProvider
import com.example.meowmba.core.agent.ModelResponse
import com.example.meowmba.core.agent.tools.AvatarFormInventor
import com.example.meowmba.core.agent.tools.PropInventor
import com.example.meowmba.core.workflows.BusinessAgent
import com.example.meowmba.core.workflows.BusinessRun
import com.example.meowmba.core.workflows.WorkflowModelBrain
import com.example.meowmba.ui.companion.InventReasonLevel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A preparation notice is never schema data or permission for a repair call. */
class ModelProgressBoundaryTest {
    @Test fun oneShotProgressCannotTriggerWorkflowRepairOrReturnAnAction() = runTest {
        var calls = 0
        val provider = object : ModelProvider {
            override val name = "Progress fixture"
            override fun generateStreaming(prompt: String) = emptyFlow<ModelResponse>()
            override suspend fun generate(prompt: String): ModelResponse {
                calls++
                return ModelResponse.Progress("Preparing local response")
            }
        }
        val agent = BusinessAgent(name = "Fixture", instructions = "Inspect synthetic input", tools = emptySet())
        val run = BusinessRun(agentId = agent.id, goal = "Inspect synthetic input")
        val failure = runCatching {
            WorkflowModelBrain { provider }.decide(agent, run.frames.first(), run, emptyList(), emptyList())
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals(1, calls)
    }

    @Test fun oneShotProgressCannotBecomeAvatarOrTriggerSchemaRepair() = runTest {
        var calls = 0
        val inventor = AvatarFormInventor {
            calls++
            ModelResponse.Progress("Preparing local response")
        }
        assertTrue(runCatching { inventor.invent("A paper fox", InventReasonLevel.FAST) }.isFailure)
        assertEquals(1, calls)
    }

    @Test fun oneShotProgressCannotBecomePropOrTriggerSchemaRepair() = runTest {
        var calls = 0
        val inventor = PropInventor {
            calls++
            ModelResponse.Progress("Preparing local response")
        }
        assertTrue(runCatching { inventor.invent("A paper umbrella", InventReasonLevel.FAST) }.isFailure)
        assertEquals(1, calls)
    }
}
