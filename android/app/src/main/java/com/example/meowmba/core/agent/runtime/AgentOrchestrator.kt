package com.example.meowmba.core.agent.runtime

import com.example.meowmba.core.agent.tools.ConfirmationPolicy
import com.example.meowmba.core.agent.tools.RiskLevel
import com.example.meowmba.core.agent.tools.ToolRegistry
import com.example.meowmba.core.agent.tools.ToolResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.example.meowmba.core.agent.tools.ToolOutcome
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import com.example.meowmba.core.agent.capability.CapabilityIntent
import com.example.meowmba.core.agent.capability.CapabilityRequest
import com.example.meowmba.core.agent.capability.CapabilityRuntime

/** A tool call that needs the user's explicit decision before it may run. */
data class ApprovalRequest(
    val id: String = UUID.randomUUID().toString().take(8),
    val taskId: String,
    val toolId: String,
    val title: String,
    val riskLevel: RiskLevel,
    val detail: String
)

/** Where audit events go. Implementations must not throw. */
interface AuditSink {
    suspend fun log(action: String, agentId: String, taskId: String?, detail: String)
}

sealed class SubmitResult {
    data class Started(val taskId: String, val queued: Boolean) : SubmitResult()
    data class Rejected(val reason: String) : SubmitResult()
}

/**
 * The companion's agent orchestrator (Phase 5).
 *
 * Owns the full task lifecycle: permission checks, per-agent concurrency
 * limits, approval gates (with auto-deny timeout), execution timeouts,
 * cancellation, queue draining, and audit emission. Agents never run tools
 * they don't own; users always have the final say on risky actions.
 *
 * Pure Kotlin + coroutines: fully testable with a TestScope.
 */
class AgentOrchestrator(
    private val scope: CoroutineScope,
    private val toolRegistry: ToolRegistry,
    private val auditSink: AuditSink,
    // 60s was long enough to auto-deny anything the user didn't answer while
    // the phone was in their pocket, and the task then reported "Denied by
    // user" for a decision they never made. Five minutes, and the timeout now
    // says what actually happened.
    private val approvalTimeoutMs: Long = 300_000,
    private val journal: TaskJournal? = null,
    private val capabilities: CapabilityRuntime? = null,
    private val scopeResolver: (String, Map<String, String>, Long?) -> String = { _, _, projectId -> projectId?.let { "project:$it" } ?: "project:unscoped" },
) {
    private val _tasks = MutableStateFlow<List<AgentTask>>(emptyList())
    val tasks: StateFlow<List<AgentTask>> = _tasks.asStateFlow()

    private val _pendingApproval = MutableStateFlow<ApprovalRequest?>(null)
    val pendingApproval: StateFlow<ApprovalRequest?> = _pendingApproval.asStateFlow()

    /** Fired when a task reaches a terminal state (for voice feedback). */
    var onTaskCompleted: ((AgentTask) -> Unit)? = null

    private val approvals = ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<Boolean>>()
    private val jobs = ConcurrentHashMap<String, Job>()

    /** Approval requests surface one at a time; the rest wait in order. */
    private val approvalQueue = java.util.concurrent.ConcurrentLinkedQueue<ApprovalRequest>()

    private val historyReady = CompletableDeferred<Unit>()
    private val journalLock = Mutex()
    private var historyReadable = true
    private val _historyProblem = MutableStateFlow<String?>(null)
    val historyProblem: StateFlow<String?> = _historyProblem.asStateFlow()

    init {
        if (journal == null) historyReady.complete(Unit)
        else scope.launch {
            try {
                val history = journalLock.withLock {
                    val records = journal.read()
                    records.map { TaskHistory.recover(it, System.currentTimeMillis()) }.also { recovered ->
                        records.zip(recovered).filter { !it.first.isTerminal }.forEach { journal.write(it.second) }
                    }
                }
                _tasks.update { live -> (live + history.filter { old -> live.none { it.id == old.id } }).sortedByDescending { it.createdAt } }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                historyReadable = false
                _historyProblem.value = "Saved work could not be read. No new tool action will run until history is available. Reopen Meow to retry."
            } finally { historyReady.complete(Unit) }
        }
    }

    /** Persist the current revision under one writer; an old queued save cannot overwrite cancellation. */
    private suspend fun checkpoint(id: String): Boolean {
        if (journal == null) return true
        historyReady.await()
        if (!historyReadable) return false
        return try {
            journalLock.withLock { _tasks.value.firstOrNull { it.id == id }?.let { journal.write(it) } }
            true
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            _historyProblem.value = "Some work could not be saved. Check the result before closing Meow or repeating the action."
            false
        }
    }

    fun removeSavedTask(id: String) {
        if (_tasks.value.firstOrNull { it.id == id }?.isTerminal == false) return
        scope.launch {
            historyReady.await()
            try {
                journalLock.withLock {
                    journal?.remove(id)
                    _tasks.update { tasks -> tasks.filterNot { it.id == id } }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { _historyProblem.value = "This saved result could not be removed. Please try again." }
        }
    }

    private fun saveSoon(id: String) { if (journal != null) scope.launch { checkpoint(id) } }

    // ── Submission ──────────────────────────────────────────────────────────

    fun submit(agentId: String, toolId: String, args: Map<String, String>, title: String,
        projectId: Long? = com.example.meowmba.core.work.ProjectExecutionContext.projectId,
        conversationId: Long? = com.example.meowmba.core.work.ProjectExecutionContext.conversationId): SubmitResult {
        if (toolRegistry.byId(toolId)?.definition?.let { com.example.meowmba.core.config.PublicBuildPolicy.allowsTool(it) } == false)
            return SubmitResult.Rejected(com.example.meowmba.core.config.PublicBuildPolicy.UNAVAILABLE)
        val agent = AgentRegistry.byId(agentId)
            ?: return SubmitResult.Rejected("Unknown agent '$agentId'")
        if (!agent.available) {
            return SubmitResult.Rejected("${agent.name} isn't available: ${agent.statusNote ?: "no adapter"}")
        }
        if (toolId !in agent.allowedTools) {
            return SubmitResult.Rejected("${agent.name} isn't allowed to use $toolId")
        }
        val tool = toolRegistry.byId(toolId)
            ?: return SubmitResult.Rejected("Tool '$toolId' is not installed")

        // A desktop goal reserves one slot for its approved child action.
        // A second parent waiting on approval would otherwise occupy that slot.
        val desktopGoals = setOf("desktop.run_goal", "logic.run_goal")
        if (toolId in desktopGoals && _tasks.value.any { it.toolId in desktopGoals && !it.isTerminal }) {
            return SubmitResult.Rejected("Another desktop goal is active. Stop or finish it first.")
        }

        val frozenArgs: Map<String, String> = java.util.Collections.unmodifiableMap(LinkedHashMap(args))
        val task = AgentTask(agentId = agentId, toolId = toolId, title = title, args = frozenArgs,
            projectId = projectId, conversationId = conversationId,
            capabilityScope = scopeResolver(toolId, frozenArgs, projectId))
        _tasks.update { listOf(task) + it }
        saveSoon(task.id)

        val running = runningCount(agentId)
        return if (running < agent.maxConcurrentTasks) {
            launchTask(task)
            audit("task.submit", agentId, task.id, title)
            SubmitResult.Started(task.id, queued = false)
        } else {
            audit("task.queued", agentId, task.id, "$title (limit ${agent.maxConcurrentTasks})")
            SubmitResult.Started(task.id, queued = true)
        }
    }

    // ── Approval ────────────────────────────────────────────────────────────

    /** User decision on the currently displayed approval request. */
    fun resolveApproval(approved: Boolean) {
        val request = _pendingApproval.value ?: return
        approvalQueue.remove(request)
        approvals.remove(request.taskId)?.complete(approved)
        showNextApproval()
    }

    // ── Cancellation ────────────────────────────────────────────────────────

    fun cancel(taskId: String) {
        cancelTask(taskId, cancelJob = true)
    }

    /** Cancellation can originate in a tool, a UI control, or the parent scope. */
    private fun cancelTask(taskId: String, cancelJob: Boolean) {
        // Mark terminal before waking/cancelling work: an immediate dispatcher
        // can otherwise report a denied approval or late success over Cancelled.
        val task = finishTask(taskId, TaskStatus.CANCELLED, null) ?: return
        if (cancelJob) jobs.remove(taskId)?.cancel()
        approvals.remove(taskId)?.cancel()
        approvalQueue.removeAll { it.taskId == taskId }
        if (_pendingApproval.value?.taskId == taskId) showNextApproval()
        // Receipt cancellation is conditional in the capability store; a late
        // tool result can never overwrite the user's cancellation.
        scope.launch { capabilities?.status(taskId)?.let { runCatching { capabilities.cancel(it, "Task cancelled") } } }
        audit("task.cancelled", task.agentId, taskId, task.title)
        drainQueue(task.agentId)
    }

    // ── Internals ───────────────────────────────────────────────────────────

    private fun launchTask(task: AgentTask) {
        // Reserve the slot before dispatch: multiple submits can happen before
        // the dispatcher runs the first coroutine (and otherwise exceed the limit).
        updateTask(task.id) { it.copy(status = TaskStatus.RUNNING, startedAt = System.currentTimeMillis()) }
        // Register the job before it can run on Main.immediate. Its completion
        // callback also handles cancellation before the coroutine body starts.
        val job = scope.launch(com.example.meowmba.core.work.ProjectExecutionContext.element(task.projectId, task.conversationId),
            start = CoroutineStart.LAZY) {
            try {
                runTask(task)
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) { runCatching { capabilities?.status(task.id)?.let { capabilities.cancel(it, "Task cancelled") } } }
                cancelTask(task.id, cancelJob = false)
                throw cancelled
            }
        }
        jobs[task.id] = job
        job.invokeOnCompletion { cause ->
            jobs.remove(task.id, job)
            if (cause is CancellationException) cancelTask(task.id, cancelJob = false)
        }
        job.start()
    }

    private suspend fun runTask(task: AgentTask) {
        historyReady.await()
        if (_tasks.value.firstOrNull { it.id == task.id }?.isTerminal != false) return
        if (!checkpoint(task.id)) {
            failTask(task, "Could not save this task, so its tool was not run. Check saved work and try again.")
            return
        }
        val tool = toolRegistry.byId(task.toolId) ?: run {
            failTask(task, "Tool '${task.toolId}' disappeared")
            return
        }

        updateTask(task.id) { it.copy(status = TaskStatus.RUNNING, startedAt = System.currentTimeMillis()) }
        audit("task.start", task.agentId, task.id, task.title)

        // Approval gate: risky tools wait for the user's explicit decision
        if (tool.definition.confirmationPolicy == ConfirmationPolicy.ALWAYS) {
            updateTask(task.id) { it.copy(status = TaskStatus.WAITING_APPROVAL) }
            val argsSummary = task.args.entries.joinToString("\n") {
                val limit = if (task.toolId in setOf("logic.edit", "logic.act")) 1000 else if (task.toolId == "project.plan") 8000 else if (task.toolId == "desktop.control" && it.key in setOf("value", "text")) 8000 else if (it.key == "goal") 3000 else 160
                "${it.key}=${it.value.take(limit)}${if (it.value.length > limit) " … (truncated; review before approving)" else ""}"
            }
            val request = ApprovalRequest(
                taskId = task.id,
                toolId = task.toolId,
                title = task.title,
                riskLevel = tool.definition.riskLevel,
                detail = (task.projectId?.let { "Project #$it · Files/projects/project-$it\nThis approval stays with that project even if another is open.\n\n" } ?: "") +
                    "${tool.definition.description}\n$argsSummary"
            )
            val decision = kotlinx.coroutines.CompletableDeferred<Boolean>()
            approvals[task.id] = decision
            approvalQueue.add(request)
            if (_pendingApproval.value == null) showNextApproval()
            audit("task.approval_requested", task.agentId, task.id, task.title)

            var timedOut = false
            val approved = withTimeoutOrNull(approvalTimeoutMs) { decision.await() } ?: run {
                timedOut = true
                audit("task.approval_timeout", task.agentId, task.id, "auto-denied")
                false
            }
            approvals.remove(task.id)
            // If this request is still the displayed one (timeout path), advance the queue
            if (approvalQueue.remove(request) && _pendingApproval.value?.id == request.id) {
                showNextApproval()
            }

            if (!approved) {
                failTask(
                    task,
                    if (timedOut) {
                        "No answer on the approval card after ${approvalTimeoutMs / 1000}s, " +
                            "so it wasn't run. Ask again to retry."
                    } else {
                        "Denied by user"
                    }
                )
                return
            }
            audit("task.approved", task.agentId, task.id, task.title)
            updateTask(task.id) { it.copy(status = TaskStatus.RUNNING) }
        }

        val intent = when {
            task.toolId.startsWith("robot.") -> CapabilityIntent.ROBOT
            task.toolId.startsWith("live.") -> CapabilityIntent.LIVE
            task.toolId.startsWith("external.") -> CapabilityIntent.EXTERNAL_READ
            else -> CapabilityIntent.LEGACY
        }
        if (capabilities == null && intent != CapabilityIntent.LEGACY) {
            failTask(task, "Capability policy is unavailable")
            return
        }
        val capabilityRequest = CapabilityRequest(requestId = task.id, subject = task.agentId, toolId = task.toolId,
            args = task.args, intent = intent, scope = task.capabilityScope ?: "project:unscoped", projectId = task.projectId)
        val capabilityReceipt = try {
            if (intent == CapabilityIntent.LEGACY) capabilities?.beginLegacy(capabilityRequest) else capabilities?.begin(capabilityRequest)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { failTask(task, "Capability denied: ${e.message ?: "no matching grant"}"); return }
        if (scopeResolver(task.toolId, task.args, task.projectId) != capabilityRequest.scope) {
            capabilityReceipt?.let { runCatching { capabilities?.cancel(it, "Authorization changed before dispatch") } }
            failTask(task, "Authorization changed before dispatch")
            return
        }

        // Write ahead of the external call. Recovery displays uncertainty and never replays a write.
        val dispatch = updateTask(task.id) { it.copy(executionStarted = true) }
        if (dispatch == null || dispatch.isTerminal) {
            capabilityReceipt?.let { runCatching { capabilities?.cancel(it, "Task ended before execution") } }
            return
        }
        if (!checkpoint(task.id)) {
            updateTask(task.id) { it.copy(executionStarted = false) }
            // The accepted receipt is write-ahead state. If the execution
            // checkpoint cannot be persisted, close it before reporting the
            // task failure so recovery cannot mistake it for runnable work.
            capabilityReceipt?.let { receipt -> runCatching { capabilities?.cancel(receipt, "Execution checkpoint could not be saved") } }
            failTask(task, "Could not save the action checkpoint, so the tool was not run.")
            return
        }
        if (_tasks.value.firstOrNull { it.id == task.id }?.isTerminal != false) {
            capabilityReceipt?.let { runCatching { capabilities?.cancel(it, "Task ended before execution") } }
            return
        }

        if (scopeResolver(task.toolId, task.args, task.projectId) != capabilityRequest.scope ||
            (capabilityReceipt != null && !runCatching { capabilities?.dispatch(capabilityRequest, capabilityReceipt) == true }.getOrDefault(false))) {
            capabilityReceipt?.let { runCatching { capabilities?.cancel(it, "Authorization ended before execution") } }
            updateTask(task.id) { it.copy(executionStarted = false) }
            failTask(task, "Authorization ended before execution")
            return
        }

        // Execute with the tool's own timeout.
        //
        // A tool that THROWS rather than returning ToolResult.Failure used to
        // take the whole process with it: this runs in a coroutine scope with
        // no exception handler, so a single unchecked exception anywhere in any
        // tool — a malformed intent, a SecurityException from a revoked
        // permission, a parser meeting input it did not expect — became a crash
        // instead of a failed task. Tools are the least trusted code in the
        // app (several parse model-authored arguments), so the boundary belongs
        // here rather than in each of the two dozen implementations.
        //
        // Cancellation propagates to launchTask, which releases the task slot
        // and approval state. An ordinary tool timeout remains a failed task.
        val result = try {
            withTimeoutOrNull(tool.definition.timeoutMs) {
                if (!com.example.meowmba.core.config.PublicBuildPolicy.allowsTool(tool.definition)) ToolResult.Failure(com.example.meowmba.core.config.PublicBuildPolicy.UNAVAILABLE)
                else withContext(com.example.meowmba.core.agent.capability.CapabilityExecutionContext.element(capabilityRequest.scope)) { tool.execute(task.args) }
            } ?: ToolResult.Failure("Tool timed out after ${tool.definition.timeoutMs}ms. Check the destination before repeating it.", ToolOutcome.UNCONFIRMED)
        } catch (e: kotlinx.coroutines.CancellationException) {
            withContext(NonCancellable) { capabilityReceipt?.let { runCatching { capabilities?.cancel(it, "Tool cancelled; check destination for any dispatched effect") } } }
            throw e
        } catch (e: Throwable) {
            runCatching {
                android.util.Log.w("AgentOrchestrator", "tool ${tool.definition.id} threw", e)
            }
            ToolResult.Failure(
                "${tool.definition.displayName} failed: ${e.message ?: e::class.java.simpleName}. Its outcome could not be confirmed.", ToolOutcome.UNCONFIRMED
            )
        }

        when (result) {
            is ToolResult.Success -> if (result.output.isBlank()) {
                capabilityReceipt?.let { capabilities?.safeComplete(it, false, "empty result") }
                failTask(task, "The tool returned no result. Completion could not be confirmed.", ToolOutcome.UNCONFIRMED)
            } else {
                if (capabilityReceipt != null && capabilities?.safeComplete(capabilityReceipt, true) != true) {
                    failTask(task, "Result could not be confirmed because its receipt could not be saved", ToolOutcome.UNCONFIRMED)
                    return
                }
                completeTask(task, result.output, result.outcome)
            }
            is ToolResult.Failure -> {
                capabilityReceipt?.let {
                    val saved = runCatching { if (result.outcome == ToolOutcome.UNCONFIRMED) capabilities?.uncertain(it, "Tool outcome is unconfirmed") else capabilities?.complete(it, false, "Tool failed") }.isSuccess
                    if (!saved) { failTask(task, "Tool failed; its receipt could not be saved", ToolOutcome.UNCONFIRMED); return }
                }
                failTask(task, result.error, result.outcome)
            }
        }
    }

    private suspend fun completeTask(task: AgentTask, output: String, outcome: ToolOutcome) {
        val finalTask = finishTask(task.id, TaskStatus.COMPLETED, output, outcome) ?: return
        checkpoint(task.id)
        audit("task.complete", task.agentId, task.id, output.take(120))
        onTaskCompleted?.invoke(finalTask)
        drainQueue(task.agentId)
    }

    private suspend fun failTask(task: AgentTask, error: String, outcome: ToolOutcome = ToolOutcome.RESULT) {
        val finalTask = finishTask(task.id, TaskStatus.FAILED, error, outcome) ?: return
        checkpoint(task.id)
        audit("task.fail", task.agentId, task.id, error.take(120))
        onTaskCompleted?.invoke(finalTask)
        drainQueue(task.agentId)
    }

    /** The first terminal result owns audit/callback/queue cleanup; late work cannot resurrect it. */
    private fun finishTask(id: String, status: TaskStatus, result: String?, outcome: ToolOutcome = ToolOutcome.RESULT): AgentTask? {
        while (true) {
            val before = _tasks.value
            val task = before.find { it.id == id } ?: return null
            if (task.isTerminal) return null
            val finished = task.copy(status = status, result = result, completedAt = System.currentTimeMillis(),
                outcome = if (status == TaskStatus.CANCELLED && task.executionStarted) ToolOutcome.UNCONFIRMED else outcome,
                log = (task.log + status.name.lowercase().replace('_', ' ')).takeLast(12))
            if (_tasks.compareAndSet(before, before.map { if (it.id == id) finished else it })) {
                saveSoon(id)
                return finished
            }
        }
    }

    /** Start the oldest queued task when a concurrency slot frees up. */
    private fun drainQueue(agentId: String) {
        if (!scope.isActive) return
        val agent = AgentRegistry.byId(agentId) ?: return
        if (runningCount(agentId) >= agent.maxConcurrentTasks) return
        val next = _tasks.value
            .filter { it.agentId == agentId && it.status == TaskStatus.QUEUED }
            .minByOrNull { it.createdAt }   // oldest queued genuinely goes first (was maxBy: LIFO, starved old tasks)
            ?: return
        launchTask(next)
    }

    private fun runningCount(agentId: String): Int =
        _tasks.value.count {
            it.agentId == agentId &&
                (it.status == TaskStatus.RUNNING || it.status == TaskStatus.WAITING_APPROVAL)
        }

    private fun showNextApproval() {
        _pendingApproval.value = approvalQueue.peek()
    }

    private fun updateTask(id: String, transform: (AgentTask) -> AgentTask): AgentTask? {
        while (true) {
            val before = _tasks.value
            val task = before.firstOrNull { it.id == id } ?: return null
            if (task.isTerminal) return task
            val next = transform(task).let { changed ->
                if (changed.status != task.status) changed.copy(log = (task.log + changed.status.name.lowercase().replace('_', ' ')).takeLast(12)) else changed
            }
            if (_tasks.compareAndSet(before, before.map { if (it.id == id) next else it })) { saveSoon(id); return next }
        }
    }

    /** Fire-and-forget audit emission; never blocks or throws into callers. */
    private fun audit(action: String, agentId: String, taskId: String?, detail: String) {
        scope.launch {
            runCatching { auditSink.log(action, agentId, taskId, detail) }
        }
    }
}
