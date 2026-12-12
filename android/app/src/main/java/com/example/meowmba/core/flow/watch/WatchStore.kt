package com.example.meowmba.core.flow.watch

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Durable state for proactive Flow. The Room implementation lives in its own database file
 * (db/FlowWatchDatabase.kt) so the main database version is untouched.
 *
 * Two inserts are "if absent" by a unique key. They are what makes a repeated event, a worker
 * retry or two overlapping runs end in one evidence row and one entry.
 */
interface WatchStore {
    /** All of [block] or none of it. A crash inside leaves no half-applied decision. */
    suspend fun <T> transaction(block: suspend () -> T): T

    suspend fun watches(): List<Watch>
    suspend fun watch(id: String): Watch?
    suspend fun putWatch(watch: Watch)

    fun observeEntries(): Flow<List<FlowEntry>>
    suspend fun entries(limit: Int = 200): List<FlowEntry>
    suspend fun entry(id: String): FlowEntry?
    suspend fun entriesForWatch(watchId: String): List<FlowEntry>
    /** False when an entry with the same [FlowEntry.dedupeKey] already exists. */
    suspend fun insertEntryIfAbsent(entry: FlowEntry): Boolean
    suspend fun hasEntryKey(dedupeKey: String): Boolean
    suspend fun putEntry(entry: FlowEntry)

    /** False when this record was already seen. */
    suspend fun insertEvidenceIfAbsent(record: EvidenceRecord, watchId: String?): Boolean
    suspend fun hasEvidence(recordKey: String): Boolean
    suspend fun evidenceForWatch(watchId: String, limit: Int = 20): List<EvidenceRecord>

    suspend fun logDecision(decision: DecisionRecord)
    suspend fun decisions(limit: Int = 100): List<DecisionRecord>

    /** Checkpoints, run lease, source health and pending operations. */
    suspend fun kvGet(key: String): String?
    suspend fun kvPut(key: String, value: String?)
    suspend fun kvPrefix(prefix: String): Map<String, String>
}

class InMemoryWatchStore : WatchStore {
    private val lock = Mutex()
    private val watchMap = LinkedHashMap<String, Watch>()
    private val entryMap = LinkedHashMap<String, FlowEntry>()
    private val evidence = LinkedHashMap<String, Pair<EvidenceRecord, String?>>()
    private val decisionLog = ArrayList<DecisionRecord>()
    private val kv = LinkedHashMap<String, String>()
    private val entryState = MutableStateFlow<List<FlowEntry>>(emptyList())

    /** Test hook: the next transaction throws after this many writes, as a crash mid-decision would. */
    @Volatile var failAfterWrites: Int = -1
    private var writes = 0

    /** Marks a coroutine that already holds [lock], so nested calls do not wait on themselves. */
    private object InTransaction : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
        object Key : kotlin.coroutines.CoroutineContext.Key<InTransaction>
    }

    private suspend fun inside() = kotlin.coroutines.coroutineContext[InTransaction.Key] != null

    private suspend fun <T> locked(block: suspend () -> T): T = if (inside()) block() else lock.withLock { block().also { publish() } }

    private suspend fun wrote() {
        if (!inside()) return
        writes++
        if (failAfterWrites in 0 until writes) { failAfterWrites = -1; throw IllegalStateException("simulated crash") }
    }

    override suspend fun <T> transaction(block: suspend () -> T): T {
        if (inside()) return block()
        return lock.withLock {
            val snapshot = Snapshot(LinkedHashMap(watchMap), LinkedHashMap(entryMap), LinkedHashMap(evidence), ArrayList(decisionLog), LinkedHashMap(kv))
            writes = 0
            try { kotlinx.coroutines.withContext(InTransaction) { block() }.also { publish() } }
            catch (e: Throwable) { restore(snapshot); throw e }
        }
    }

    private class Snapshot(val w: Map<String, Watch>, val e: Map<String, FlowEntry>, val ev: Map<String, Pair<EvidenceRecord, String?>>,
        val d: List<DecisionRecord>, val kv: Map<String, String>)

    private fun restore(s: Snapshot) {
        watchMap.clear(); watchMap.putAll(s.w); entryMap.clear(); entryMap.putAll(s.e); evidence.clear(); evidence.putAll(s.ev)
        decisionLog.clear(); decisionLog.addAll(s.d); kv.clear(); kv.putAll(s.kv)
    }

    private fun publish() { entryState.value = entryMap.values.sortedByDescending { it.createdAt } }

    override suspend fun watches(): List<Watch> = locked { watchMap.values.toList() }
    override suspend fun watch(id: String): Watch? = locked { watchMap[id] }
    override suspend fun putWatch(watch: Watch) = locked { wrote(); watchMap[watch.id] = watch }

    override fun observeEntries(): Flow<List<FlowEntry>> = entryState.asStateFlow()
    override suspend fun entries(limit: Int): List<FlowEntry> = locked { entryMap.values.sortedByDescending { it.createdAt }.take(limit) }
    override suspend fun entry(id: String): FlowEntry? = locked { entryMap[id] }
    override suspend fun entriesForWatch(watchId: String): List<FlowEntry> =
        locked { entryMap.values.filter { it.watchId == watchId }.sortedByDescending { it.createdAt } }
    override suspend fun insertEntryIfAbsent(entry: FlowEntry): Boolean = locked {
        if (entryMap.values.any { it.dedupeKey == entry.dedupeKey }) false
        else { wrote(); entryMap[entry.id] = entry; true }
    }
    override suspend fun hasEntryKey(dedupeKey: String): Boolean = locked { entryMap.values.any { it.dedupeKey == dedupeKey } }
    override suspend fun putEntry(entry: FlowEntry) = locked { wrote(); entryMap[entry.id] = entry }

    override suspend fun insertEvidenceIfAbsent(record: EvidenceRecord, watchId: String?): Boolean = locked {
        if (record.recordKey in evidence) false
        else { wrote(); evidence[record.recordKey] = record to watchId; true }
    }
    override suspend fun hasEvidence(recordKey: String): Boolean = locked { recordKey in evidence }
    override suspend fun evidenceForWatch(watchId: String, limit: Int): List<EvidenceRecord> =
        locked { evidence.values.filter { it.second == watchId }.map { it.first }.sortedByDescending { it.issuedAt }.take(limit) }

    override suspend fun logDecision(decision: DecisionRecord) = locked { decisionLog += decision; Unit }
    override suspend fun decisions(limit: Int): List<DecisionRecord> = locked { decisionLog.takeLast(limit) }

    override suspend fun kvGet(key: String): String? = locked { kv[key] }
    override suspend fun kvPut(key: String, value: String?) = locked { if (value == null) kv.remove(key) else kv[key] = value; Unit }
    override suspend fun kvPrefix(prefix: String): Map<String, String> = locked { kv.filterKeys { it.startsWith(prefix) } }
}
