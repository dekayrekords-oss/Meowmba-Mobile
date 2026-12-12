package com.example.meowmba.core.flow.watch.db

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import com.example.meowmba.core.flow.watch.DecisionRecord
import com.example.meowmba.core.flow.watch.EvidenceRecord
import com.example.meowmba.core.flow.watch.FlowEntry
import com.example.meowmba.core.flow.watch.Watch
import com.example.meowmba.core.flow.watch.WatchStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json

/**
 * Proactive Flow's own database file, `meow_flow_watch`.
 *
 * Kept apart from `meowmba_database` on purpose: the main schema stays at its current version,
 * so a build from another branch can still be installed over this one without a Room downgrade
 * failure. Saved goals, intentions, comments and memories are not moved or migrated.
 *
 * Rows carry a few indexed columns and the record as JSON. New optional fields then need no
 * migration (unknown keys are ignored, missing ones take their defaults).
 */
@Entity(tableName = "watches", indices = [Index("matterKey"), Index("nextCheckAt")])
data class WatchRow(@PrimaryKey val id: String, val matterKey: String, val status: String, val nextCheckAt: Long?,
    val updatedAt: Long, val json: String)

@Entity(tableName = "entries", indices = [Index(value = ["dedupeKey"], unique = true), Index("watchId"), Index("createdAt")])
data class EntryRow(@PrimaryKey val id: String, val dedupeKey: String, val watchId: String?, val status: String,
    val createdAt: Long, val json: String)

@Entity(tableName = "evidence", indices = [Index("watchId")])
data class EvidenceRow(@PrimaryKey val recordKey: String, val watchId: String?, val issuedAt: Long, val json: String)

@Entity(tableName = "decisions", indices = [Index("at")])
data class DecisionRow(@PrimaryKey(autoGenerate = true) val rowId: Long = 0, val at: Long, val json: String)

@Entity(tableName = "kv")
data class KvRow(@PrimaryKey val k: String, val v: String)

@Dao
interface FlowWatchDao {
    @Query("SELECT * FROM watches") suspend fun watches(): List<WatchRow>
    @Query("SELECT * FROM watches WHERE id = :id") suspend fun watch(id: String): WatchRow?
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putWatch(row: WatchRow)

    @Query("SELECT * FROM entries ORDER BY createdAt DESC LIMIT :limit") fun observeEntries(limit: Int): Flow<List<EntryRow>>
    @Query("SELECT * FROM entries ORDER BY createdAt DESC LIMIT :limit") suspend fun entries(limit: Int): List<EntryRow>
    @Query("SELECT * FROM entries WHERE id = :id") suspend fun entry(id: String): EntryRow?
    @Query("SELECT * FROM entries WHERE watchId = :watchId ORDER BY createdAt DESC") suspend fun entriesForWatch(watchId: String): List<EntryRow>
    @Query("SELECT COUNT(*) FROM entries WHERE dedupeKey = :key") suspend fun countEntryKey(key: String): Int
    /** Returns -1 when the unique dedupe key already exists. */
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertEntry(row: EntryRow): Long
    @Query("UPDATE entries SET status = :status, json = :json WHERE id = :id") suspend fun updateEntry(id: String, status: String, json: String)

    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertEvidence(row: EvidenceRow): Long
    @Query("SELECT COUNT(*) FROM evidence WHERE recordKey = :key") suspend fun countEvidence(key: String): Int
    @Query("SELECT * FROM evidence WHERE watchId = :watchId ORDER BY issuedAt DESC LIMIT :limit")
    suspend fun evidenceForWatch(watchId: String, limit: Int): List<EvidenceRow>

    @Insert suspend fun insertDecision(row: DecisionRow)
    @Query("SELECT * FROM decisions ORDER BY rowId DESC LIMIT :limit") suspend fun decisions(limit: Int): List<DecisionRow>

    @Query("SELECT v FROM kv WHERE k = :key") suspend fun kvGet(key: String): String?
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun kvPut(row: KvRow)
    @Query("DELETE FROM kv WHERE k = :key") suspend fun kvDelete(key: String)
    @Query("SELECT * FROM kv WHERE k LIKE :prefix || '%'") suspend fun kvPrefix(prefix: String): List<KvRow>

    /** Retention: the debug log, old evidence text and long-finished updates do not grow without bound. */
    @Query("DELETE FROM decisions WHERE rowId NOT IN (SELECT rowId FROM decisions ORDER BY rowId DESC LIMIT 500)") suspend fun pruneDecisions()
    @Query("DELETE FROM evidence WHERE issuedAt < :before") suspend fun pruneEvidence(before: Long)
    @Query("DELETE FROM entries WHERE createdAt < :before") suspend fun pruneEntries(before: Long)
}

@Database(entities = [WatchRow::class, EntryRow::class, EvidenceRow::class, DecisionRow::class, KvRow::class], version = 1, exportSchema = false)
abstract class FlowWatchDatabase : RoomDatabase() {
    abstract fun dao(): FlowWatchDao

    companion object {
        const val FILE = "meow_flow_watch"
        @Volatile private var instance: FlowWatchDatabase? = null

        fun get(context: Context): FlowWatchDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(context.applicationContext, FlowWatchDatabase::class.java, FILE).build().also { instance = it }
        }
    }
}

class RoomWatchStore(private val db: FlowWatchDatabase) : WatchStore {
    private val dao = db.dao()
    private val codec = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    private fun Watch.row() = WatchRow(id, matterKey, status.name, nextCheckAt, updatedAt, codec.encodeToString(Watch.serializer(), this))
    private fun FlowEntry.row() = EntryRow(id, dedupeKey, watchId, status.name, createdAt, codec.encodeToString(FlowEntry.serializer(), this))
    private fun WatchRow.watch() = runCatching { codec.decodeFromString(Watch.serializer(), this.json) }.getOrNull()
    private fun EntryRow.entry() = runCatching { codec.decodeFromString(FlowEntry.serializer(), this.json) }.getOrNull()

    override suspend fun <T> transaction(block: suspend () -> T): T = db.withTransaction { block() }

    override suspend fun watches(): List<Watch> = dao.watches().mapNotNull { it.watch() }
    override suspend fun watch(id: String): Watch? = dao.watch(id)?.watch()
    override suspend fun putWatch(watch: Watch) = dao.putWatch(watch.row())

    override fun observeEntries(): Flow<List<FlowEntry>> = dao.observeEntries(200).map { rows -> rows.mapNotNull { it.entry() } }
    override suspend fun entries(limit: Int): List<FlowEntry> = dao.entries(limit).mapNotNull { it.entry() }
    override suspend fun entry(id: String): FlowEntry? = dao.entry(id)?.entry()
    override suspend fun entriesForWatch(watchId: String): List<FlowEntry> = dao.entriesForWatch(watchId).mapNotNull { it.entry() }
    override suspend fun insertEntryIfAbsent(entry: FlowEntry): Boolean = dao.insertEntry(entry.row()) != -1L
    override suspend fun hasEntryKey(dedupeKey: String): Boolean = dao.countEntryKey(dedupeKey) > 0
    override suspend fun putEntry(entry: FlowEntry) {
        if (dao.entry(entry.id) == null) dao.insertEntry(entry.row())
        else dao.updateEntry(entry.id, entry.status.name, codec.encodeToString(FlowEntry.serializer(), entry))
    }

    override suspend fun insertEvidenceIfAbsent(record: EvidenceRecord, watchId: String?): Boolean =
        dao.insertEvidence(EvidenceRow(record.recordKey, watchId, record.issuedAt, codec.encodeToString(EvidenceRecord.serializer(), record))) != -1L
    override suspend fun hasEvidence(recordKey: String): Boolean = dao.countEvidence(recordKey) > 0
    override suspend fun evidenceForWatch(watchId: String, limit: Int): List<EvidenceRecord> =
        dao.evidenceForWatch(watchId, limit).mapNotNull { runCatching { codec.decodeFromString(EvidenceRecord.serializer(), it.json) }.getOrNull() }

    override suspend fun logDecision(decision: DecisionRecord) =
        dao.insertDecision(DecisionRow(at = decision.at, json = codec.encodeToString(DecisionRecord.serializer(), decision)))
    override suspend fun decisions(limit: Int): List<DecisionRecord> =
        dao.decisions(limit).mapNotNull { runCatching { codec.decodeFromString(DecisionRecord.serializer(), it.json) }.getOrNull() }.reversed()

    override suspend fun kvGet(key: String): String? = dao.kvGet(key)
    override suspend fun kvPut(key: String, value: String?) { if (value == null) dao.kvDelete(key) else dao.kvPut(KvRow(key, value)) }
    override suspend fun kvPrefix(prefix: String): Map<String, String> = dao.kvPrefix(prefix).associate { it.k to it.v }

    suspend fun prune(now: Long) {
        dao.pruneDecisions()
        dao.pruneEvidence(now - 90L * DAY)
        dao.pruneEntries(now - 180L * DAY)
    }

    private companion object { const val DAY = 24 * 60 * 60 * 1000L }
}
