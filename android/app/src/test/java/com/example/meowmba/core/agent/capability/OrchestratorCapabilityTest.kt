package com.example.meowmba.core.agent.capability

import com.example.meowmba.core.agent.runtime.*
import com.example.meowmba.core.agent.tools.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Test
import org.junit.Assert.*

class OrchestratorCapabilityTest {
    private class Policy : CapabilityPolicy {
        val rows = mutableMapOf<String, CapabilityReceipt>()
        var allowed = true; var failTerminal = false
        var grant: CapabilityGrant? = null
        override suspend fun issue(grant: CapabilityGrant) { this.grant = grant }
        override suspend fun authorize(request: CapabilityRequest) = grant?.takeIf { allowed }
        override suspend fun accepted(request: CapabilityRequest, grant: CapabilityGrant) = save(request, grant.grantId)
        override suspend fun acceptedLegacy(request: CapabilityRequest) = save(request, null)
        private fun save(q: CapabilityRequest, grant: String?): CapabilityReceipt = CapabilityReceipt(q.requestId, q.requestId, q.toolId, q.argsHash,
            ReceiptState.ACCEPTED, 1, 1, grantId = grant, taskId = q.requestId, subject = q.subject, scope = q.scope, intent = q.intent.name).also { rows[q.requestId] = it }
        override suspend fun dispatch(request: CapabilityRequest, receipt: CapabilityReceipt): Boolean {
            if (!allowed) return false
            rows[request.requestId] = receipt.copy(state = ReceiptState.DISPATCHED); return true
        }
        override suspend fun terminal(receiptId: String, state: ReceiptState, detail: String?) {
            check(!failTerminal); rows[receiptId]?.let { if (it.state in setOf(ReceiptState.ACCEPTED, ReceiptState.DISPATCHED)) rows[receiptId] = it.copy(state = state) }
        }
        override suspend fun status(requestId: String) = rows[requestId]
        override suspend fun revoke(grantId: String): Boolean { allowed = false; return true }
    }
    private val audit = object : AuditSink { override suspend fun log(action: String, agentId: String, taskId: String?, detail: String) {} }
    private fun registry(id: String, approval: Boolean = false, execute: suspend (Map<String, String>) -> ToolResult) = ToolRegistry().apply { register(object : Tool {
        override val definition = ToolDefinition(id, id, id, riskLevel = RiskLevel.SAFE, confirmationPolicy = if (approval) ConfirmationPolicy.ALWAYS else ConfirmationPolicy.NONE)
        override suspend fun execute(args: Map<String, String>) = execute(args)
    }) }
    @Test fun legacyApprovalStillExecutesAndSubmissionArgumentsCannotMutate() = runTest {
        val policy = Policy(); var seen = ""
        val reg = registry("file.write", true) { seen = it.getValue("content"); ToolResult.Success("saved") }
        val runner = AgentOrchestrator(this, reg, audit, capabilities = CapabilityRuntime(policy, reg))
        val args = mutableMapOf("content" to "before"); runner.submit("file", "file.write", args, "save"); args["content"] = "after"
        runCurrent(); assertNotNull(runner.pendingApproval.value)
        assertThrows(UnsupportedOperationException::class.java) { (runner.tasks.value.single().args as MutableMap)["content"] = "other" }
        runner.resolveApproval(true); advanceUntilIdle()
        assertEquals("before", seen); assertEquals(TaskStatus.COMPLETED, runner.tasks.value.single().status)
        assertEquals(ReceiptState.SUCCEEDED, policy.rows.values.single().state)
    }
    @Test fun scopeChangeDuringApprovalPreventsExecution() = runTest {
        var scope = "host-a"; var calls = 0; val policy = Policy()
        val reg = registry("file.write", true) { calls++; ToolResult.Success("saved") }
        val runner = AgentOrchestrator(this, reg, audit, capabilities = CapabilityRuntime(policy, reg), scopeResolver = { _, _, _ -> scope })
        runner.submit("file", "file.write", emptyMap(), "save"); runCurrent(); scope = "host-b"; runner.resolveApproval(true); advanceUntilIdle()
        assertEquals(0, calls); assertEquals(ReceiptState.CANCELLED, policy.rows.values.single().state)
    }
    @Test fun terminalReceiptFailureDoesNotReportSuccessfulExecution() = runTest {
        val policy = Policy().apply { failTerminal = true }; var calls = 0
        val reg = registry("file.read") { calls++; ToolResult.Success("result") }
        val runner = AgentOrchestrator(this, reg, audit, capabilities = CapabilityRuntime(policy, reg))
        runner.submit("file", "file.read", emptyMap(), "read"); advanceUntilIdle()
        assertEquals(1, calls); assertEquals(TaskStatus.FAILED, runner.tasks.value.single().status)
        assertEquals(ToolOutcome.UNCONFIRMED, runner.tasks.value.single().outcome)
    }
    @Test fun revocationDuringExecutionCheckpointPreventsDispatch() = runTest {
        val policy = Policy(); var calls = 0
        val reg = registry("file.write") { calls++; ToolResult.Success("saved") }
        val journal = object : TaskJournal {
            override suspend fun read() = emptyList<AgentTask>()
            override suspend fun remove(id: String) {}
            override suspend fun write(task: AgentTask) { if (task.executionStarted) policy.allowed = false }
        }
        val runner = AgentOrchestrator(this, reg, audit, journal = journal, capabilities = CapabilityRuntime(policy, reg))
        runner.submit("file", "file.write", emptyMap(), "save"); advanceUntilIdle()
        assertEquals(0, calls); assertEquals(ReceiptState.CANCELLED, policy.rows.values.single().state)
    }
    @Test fun cancellationOfParentDuringToolClosesReceipt() = runTest {
        val parent = Job(); val policy = Policy(); val waiting = CompletableDeferred<Unit>()
        val reg = registry("file.read") { waiting.await(); ToolResult.Success("late") }
        val runner = AgentOrchestrator(CoroutineScope(coroutineContext + parent), reg, audit, capabilities = CapabilityRuntime(policy, reg))
        runner.submit("file", "file.read", emptyMap(), "read"); runCurrent(); parent.cancel(); parent.join()
        assertEquals(ReceiptState.CANCELLED, policy.rows.values.single().state)
        assertEquals(TaskStatus.CANCELLED, runner.tasks.value.single().status)
    }
}
