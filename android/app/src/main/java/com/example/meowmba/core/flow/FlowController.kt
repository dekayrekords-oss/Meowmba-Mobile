package com.example.meowmba.core.flow

import com.example.meowmba.core.flow.decide.Assessor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Builds the current [Situation] from the context sources (location, calendar, driving…). */
fun interface SituationProvider {
    suspend fun current(now: Long): Situation
}

/** Persists the interruption ledger across process restarts. */
interface LedgerStore {
    fun load(): InterruptLedger
    fun save(ledger: InterruptLedger)
}

class InMemoryLedgerStore(private var ledger: InterruptLedger = InterruptLedger()) : LedgerStore {
    override fun load() = ledger
    override fun save(ledger: InterruptLedger) { this.ledger = ledger }
}

/**
 * Orchestrates Meow Flow (master plan §1): evidence → debounce → situation →
 * assessor chain → [FlowPolicy] → [snapshot].
 *
 * Heat rules: nothing runs unless evidence, an intention change, a user action or a
 * settings change arrives. Settings changes re-apply the policy to the last
 * assessments without calling a model. One recompute at a time.
 */
class FlowController(
    private val scope: CoroutineScope,
    private val store: IntentionStore,
    private val bus: EvidenceBus,
    private val situations: SituationProvider,
    private val assessor: Assessor,
    private val settings: StateFlow<FlowSettings>,
    private val ledgerStore: LedgerStore = InMemoryLedgerStore(),
    private val outcomes: OutcomeLog = InMemoryOutcomeLog(),
    private val policy: FlowPolicy = FlowPolicy(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val debounceMs: Long = DEBOUNCE_MS,
) {
    private val state = MutableStateFlow(FlowSnapshot.EMPTY)
    val snapshot: StateFlow<FlowSnapshot> = state.asStateFlow()
    private val reviewPool = MutableStateFlow(FlowSnapshot.EMPTY)
    internal val priorityCandidates = reviewPool.asStateFlow()
    private var priorityPick: QwenFlowPriority.Pick? = null

    /** Inference runs outside the policy lock. Never restart the interrupt ledger or undo an action. */
    internal suspend fun acceptPriority(pick: QwenFlowPriority.Pick) = publishLock.withLock {
        val pool = reviewPool.value
        if (!settings.value.qwen4Decisions || pick.plan.tasks.isEmpty() ||
            QwenFlowPriority.plan(pool, emptyList()).tasks != pick.plan.tasks) return@withLock
        priorityPick = pick
        val result = QwenFlowPriority.chooseTasks(pool, pick)
        state.value = state.value.copy(main = result.main, more = result.more)
    }

    /** One model pass at a time. Held for the whole (possibly slow) assessment. */
    private val mutex = Mutex()
    /** Guards only the fast decide-and-publish step, so a tap never waits behind a model pass. */
    private val publishLock = Mutex()
    private var jobs: List<Job> = emptyList()
    private var pending: Job? = null
    @Volatile private var lastSituation: Situation? = null
    @Volatile private var lastAssessments: List<Assessment> = emptyList()
    /**
     * Items the user just answered, kept out of every snapshot until the store has caught up. Without
     * this a model pass that began before the tap publishes the old list and the card comes back.
     */
    private val answered = HashMap<String, Long>()
    private var lastInterruptId: String? = null
    /** Interruptions already answered/passed, with the time they stay suppressed until. */
    private val suppressedUntil = HashMap<String, Long>()
    private var lastHeld: Set<String> = emptySet()

    /** Id of the assessor that produced the current snapshot ("laya-q8-phone", "rules", …). */
    var engineUsed: String? = null
        private set

    val running: Boolean get() = jobs.any { it.isActive }

    fun start() {
        if (running) return
        jobs = listOf(
            scope.launch { bus.events.collect { schedule() } },
            scope.launch { store.intentions.drop(1).collect { schedule() } },
            scope.launch { settings.drop(1).collect { reapplyPolicy() } },
        )
        schedule(immediate = true)
    }

    fun stop() {
        jobs.forEach { it.cancel() }
        jobs = emptyList()
        pending?.cancel()
    }

    /** Coalesce bursts of evidence into one decision. */
    fun schedule(immediate: Boolean = false) {
        pending?.cancel()
        pending = scope.launch {
            if (!immediate) delay(debounceMs)
            recompute()
        }
    }

    /** Full pass: new situation and fresh judgments. */
    suspend fun recompute() = mutex.withLock {
        val now = clock()
        val situation = situations.current(now)
        val open = store.open(now)
        val assessments = assessor.assess(situation, open) ?: emptyList()
        engineUsed = (assessor as? com.example.meowmba.core.flow.decide.AssessorChain)?.lastUsed ?: assessor.id
        lastSituation = situation
        lastAssessments = assessments
        publish(situation, open)
    }

    /** Settings changed: same judgments, new policy result. No model call, and never queued behind one. */
    suspend fun reapplyPolicy() {
        val situation = lastSituation ?: return
        publish(situation.copy(now = clock()), store.open(clock()))
    }

    private suspend fun publish(situation: Situation, open: List<Intention>) = publishLock.withLock {
        val now = situation.now
        suppressedUntil.entries.removeAll { it.value <= now }
        answered.entries.removeAll { it.value <= now }
        val visible = if (answered.isEmpty()) open else open.filter { it.id !in answered }
        val result = policy.decide(
            situation, visible, lastAssessments, settings.value, ledgerStore.load(),
            activeInterrupt = lastInterruptId, suppressed = suppressedUntil.keys.toSet(),
        )
        ledgerStore.save(result.ledger)
        val snap = result.snapshot
        val interrupt = snap.interrupt
        if (interrupt != null && interrupt.item.intentionId != lastInterruptId) {
            outcomes.record(OutcomeRecord(interrupt.item.intentionId, snap.at, Outcome.INTERRUPTED, interrupt.channel, interrupt.item.urgency, engineUsed))
        }
        lastInterruptId = interrupt?.item?.intentionId
        val heldNow = snap.more.filter { it.heldReason != null }
        heldNow.filter { it.intentionId !in lastHeld }.forEach {
            outcomes.record(OutcomeRecord(it.intentionId, snap.at, Outcome.HELD, null, it.urgency, engineUsed))
        }
        lastHeld = heldNow.map { it.intentionId }.toSet()
        val pool = snap.copy(more = result.reviewRows)
        reviewPool.value = pool
        if (priorityPick != null && (!settings.value.qwen4Decisions ||
                priorityPick?.plan?.tasks != QwenFlowPriority.plan(pool, emptyList()).tasks)) priorityPick = null
        state.value = priorityPick?.let { QwenFlowPriority.chooseTasks(pool, it) } ?: snap
    }

    /** User pressed the item's primary action. The intention is done unless the action only opens something. */
    suspend fun onPrimary(intentionId: String, completes: Boolean = true) {
        outcomes.record(OutcomeRecord(intentionId, clock(), Outcome.ACTED, engine = engineUsed))
        if (completes) store.setStatus(intentionId, IntentionStatus.DONE)
        dismissInterruptIf(intentionId)
        if (completes) hideNow(intentionId)
    }

    /** "Later" / "Not today": snooze without losing the intention. */
    suspend fun onLater(intentionId: String, forMs: Long = SNOOZE_MS) {
        outcomes.record(OutcomeRecord(intentionId, clock(), Outcome.SNOOZED, engine = engineUsed))
        store.setStatus(intentionId, IntentionStatus.SNOOZED, clock() + forMs)
        dismissInterruptIf(intentionId)
        hideNow(intentionId)
    }

    /** "Ignore": never show this again. Nothing re-adds it; [restoreIgnored] is the only way back. */
    suspend fun onIgnore(intentionId: String) {
        outcomes.record(OutcomeRecord(intentionId, clock(), Outcome.DISMISSED, engine = engineUsed))
        store.setStatus(intentionId, IntentionStatus.IGNORED)
        dismissInterruptIf(intentionId)
        hideNow(intentionId)
    }

    /** Bring back everything that was ignored. Returns how many. */
    suspend fun restoreIgnored(): Int {
        val back = store.ignored()
        back.forEach { store.setStatus(it.id, IntentionStatus.OPEN) }
        // Restoring right after ignoring must not be hidden by the short "just answered" hold.
        publishLock.withLock { back.forEach { answered.remove(it.id) } }
        if (back.isNotEmpty()) schedule(immediate = true)
        return back.size
    }

    /**
     * The card disappears now: re-decide from the judgments already held (no model call, no wait
     * behind a slow pass) and keep the item out of any snapshot a pass already in flight publishes.
     */
    private suspend fun hideNow(intentionId: String) {
        publishLock.withLock { answered[intentionId] = clock() + ANSWERED_HOLD_MS }
        reapplyPolicy()
    }

    /** The chance passed without an answer (e.g. the store is behind the user). */
    suspend fun onChancePassed(intentionId: String) {
        outcomes.record(OutcomeRecord(intentionId, clock(), Outcome.TOO_LATE, engine = engineUsed))
        dismissInterruptIf(intentionId)
    }

    private fun dismissInterruptIf(intentionId: String) {
        suppressedUntil[intentionId] = clock() + SUPPRESS_MS
        if (lastInterruptId == intentionId) lastInterruptId = null
        val snap = state.value
        if (snap.interrupt?.item?.intentionId == intentionId) state.value = snap.copy(interrupt = null)
    }

    companion object {
        const val DEBOUNCE_MS = 2_000L
        const val SNOOZE_MS = 60 * 60 * 1000L
        /** Long enough for the store's own change feed to catch up with a status write. */
        const val ANSWERED_HOLD_MS = 2 * 60 * 1000L
        /** After an interruption is answered or passes, don't interrupt for it again for this long. */
        const val SUPPRESS_MS = 6 * 60 * 60 * 1000L
    }
}
