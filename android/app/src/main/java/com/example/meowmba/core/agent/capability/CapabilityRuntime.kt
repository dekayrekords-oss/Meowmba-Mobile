package com.example.meowmba.core.agent.capability

import androidx.room.*
import com.example.meowmba.core.agent.tools.ToolDefinition
import com.example.meowmba.core.agent.tools.ToolRegistry
import com.example.meowmba.core.database.MeowmbaDatabase
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.coroutines.flow.map

@Serializable
enum class CapabilityIntent { EXTERNAL_READ, LIVE, ROBOT, LEGACY, MEMORY, COMPUTER }
@Serializable
enum class ReceiptState { ACCEPTED, DISPATCHED, SUCCEEDED, FAILED, CANCELLED, REJECTED, UNKNOWN, UNCONFIRMED }

@Serializable
data class CapabilityRequest(
    val requestId: String = UUID.randomUUID().toString(), val subject: String,
    val toolId: String, val args: Map<String, String>, val intent: CapabilityIntent,
    val scope: String, val projectId: Long? = null, val nowMs: Long = System.currentTimeMillis()
) {
    val argsHash: String get() = canonicalArgsHash(args)
}

@Serializable
data class CapabilityGrant(
    val grantId: String, val subject: String, val toolId: String, val intent: CapabilityIntent,
    val scope: String, val argsHash: String? = null, val issuedAt: Long,
    val expiresAt: Long? = null, val revokedAt: Long? = null, val oneShot: Boolean = false, val consumedAt: Long? = null
) {
    fun permits(request: CapabilityRequest, nowMs: Long): Boolean =
        revokedAt == null && issuedAt <= nowMs && expiresAt != null && nowMs < expiresAt && subject == request.subject &&
            toolId == request.toolId && intent == request.intent && scope == request.scope &&
            (argsHash == null || argsHash == request.argsHash) && (!oneShot || consumedAt == null)
}

@Serializable
data class PolicyDecision(val allowed: Boolean, val reason: String? = null, val grantId: String? = null)
@Serializable
data class ExecutionAuthorization(val requestId: String, val toolId: String, val argsHash: String, val grantId: String)
@Serializable
data class CapabilityReceipt(
    val receiptId: String, val requestId: String, val toolId: String, val argsHash: String,
    val state: ReceiptState, val createdAt: Long, val updatedAt: Long, val detail: String? = null,
    val grantId: String? = null, val taskId: String? = null,
    val subject: String = "", val scope: String = "", val intent: String = ""
)

fun canonicalArgsHash(args: Map<String, String>): String {
    val canonical = buildString { args.toSortedMap().forEach { (key, value) ->
        append(key.toByteArray(Charsets.UTF_8).size).append(':').append(key)
        append(value.toByteArray(Charsets.UTF_8).size).append(':').append(value)
    }}
    return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}

@Entity(tableName = "capability_grants")
data class CapabilityGrantEntity(
    @PrimaryKey val grantId: String, val subject: String, val toolId: String, val intent: String,
    val scope: String, val argsHash: String?, val issuedAt: Long, val expiresAt: Long?, val revokedAt: Long?, val oneShot: Boolean, val consumedAt: Long?
)

@Entity(tableName = "capability_receipts", indices = [Index(value = ["requestId"], unique = true)])
data class CapabilityReceiptEntity(
    @PrimaryKey val receiptId: String, val requestId: String, val toolId: String, val argsHash: String,
    val state: String, val createdAt: Long, val updatedAt: Long, val detail: String?, val grantId: String? = null, val taskId: String? = null,
    val subject: String = "", val scope: String = "", val intent: String = ""
)

@Dao
interface CapabilityDao {
    @Query("SELECT * FROM capability_grants WHERE grantId = :id LIMIT 1") suspend fun grant(id: String): CapabilityGrantEntity?
    @Query("SELECT * FROM capability_grants WHERE subject = :subject AND toolId = :toolId") suspend fun grants(subject: String, toolId: String): List<CapabilityGrantEntity>
    @Query("SELECT * FROM capability_grants") suspend fun allGrants(): List<CapabilityGrantEntity>
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun insertGrant(grant: CapabilityGrantEntity)
    @Query("UPDATE capability_grants SET revokedAt = :at WHERE grantId = :id AND revokedAt IS NULL") suspend fun revoke(id: String, at: Long): Int
    @Query("SELECT * FROM capability_receipts WHERE requestId = :requestId LIMIT 1") suspend fun receipt(requestId: String): CapabilityReceiptEntity?
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun insertReceipt(receipt: CapabilityReceiptEntity)
    @Query("SELECT * FROM capability_grants WHERE subject = :subject AND toolId = :toolId AND revokedAt IS NULL AND issuedAt <= :now AND expiresAt > :now") suspend fun eligible(subject: String, toolId: String, now: Long): List<CapabilityGrantEntity>
    @Query("SELECT * FROM capability_receipts ORDER BY updatedAt DESC LIMIT :limit") fun recentReceipts(limit: Int): kotlinx.coroutines.flow.Flow<List<CapabilityReceiptEntity>>
    @Query("SELECT * FROM capability_grants WHERE revokedAt IS NULL AND expiresAt > :now ORDER BY expiresAt") fun activeGrants(now: Long): kotlinx.coroutines.flow.Flow<List<CapabilityGrantEntity>>
    @Transaction
    suspend fun insertLegacyReceipt(request: CapabilityRequest, now: Long): CapabilityReceiptEntity {
        val row = CapabilityReceiptEntity(UUID.randomUUID().toString(), request.requestId, request.toolId, request.argsHash, ReceiptState.ACCEPTED.name, now, now, null, null, request.requestId, request.subject, request.scope, request.intent.name)
        insertReceipt(row)
        return row
    }
    @Transaction
    suspend fun claim(request: CapabilityRequest, now: Long): CapabilityReceiptEntity {
        check(receipt(request.requestId) == null) { "request has already been accepted" }
        val grant = eligible(request.subject, request.toolId, now).map { it.toGrantInternal() }.firstOrNull { it.permits(request, now) }
            ?: error("capability denied")
        val receipt = CapabilityReceiptEntity(UUID.randomUUID().toString(), request.requestId, request.toolId, request.argsHash, ReceiptState.ACCEPTED.name, now, now, null, grant.grantId, request.requestId, request.subject, request.scope, request.intent.name)
        insertReceipt(receipt)
        if (grant.oneShot && consumeGrant(grant.grantId, now) != 1) error("one-shot capability was already consumed")
        return receipt
    }
    @Transaction
    suspend fun dispatch(request: CapabilityRequest, expected: CapabilityReceipt, now: Long): Boolean {
        val row = receipt(request.requestId) ?: return false
        if (row.receiptId != expected.receiptId || row.state != ReceiptState.ACCEPTED.name ||
            row.toolId != request.toolId || row.argsHash != request.argsHash || row.subject != request.subject ||
            row.scope != request.scope || row.intent != request.intent.name) return false
        if (row.grantId == null) {
            if (request.intent != CapabilityIntent.LEGACY) return false
        } else {
            val g = grant(row.grantId)?.toGrantInternal() ?: return false
            if (g.oneShot && g.consumedAt != row.createdAt) return false
            if (!g.copy(consumedAt = null).permits(request, now)) return false
        }
        return markDispatched(row.receiptId, now) == 1
    }
    @Query("UPDATE capability_grants SET consumedAt = :at WHERE grantId = :id AND consumedAt IS NULL") suspend fun consumeGrant(id: String, at: Long): Int
    @Query("UPDATE capability_receipts SET state = :state, updatedAt = :at, detail = :detail WHERE receiptId = :id AND state IN ('ACCEPTED','DISPATCHED')") suspend fun updateReceipt(id: String, state: String, at: Long, detail: String?): Int
    @Query("UPDATE capability_receipts SET state = 'DISPATCHED', updatedAt = :at WHERE receiptId = :id AND state = 'ACCEPTED'") suspend fun markDispatched(id: String, at: Long): Int
    @Query("UPDATE capability_receipts SET state = 'UNKNOWN', updatedAt = :at, detail = :detail WHERE state IN ('ACCEPTED','DISPATCHED')") suspend fun reconcile(at: Long, detail: String): Int
}

interface CapabilityPolicy {
    suspend fun issue(grant: CapabilityGrant)
    suspend fun authorize(request: CapabilityRequest): CapabilityGrant?
    suspend fun accepted(request: CapabilityRequest, grant: CapabilityGrant): CapabilityReceipt
    suspend fun acceptedLegacy(request: CapabilityRequest): CapabilityReceipt = accepted(request, CapabilityGrant("legacy", request.subject, request.toolId, request.intent, request.scope, request.argsHash, request.nowMs, request.nowMs + 1))
    suspend fun terminal(receiptId: String, state: ReceiptState, detail: String? = null)
    suspend fun dispatched(receiptId: String): Boolean = false
    suspend fun dispatch(request: CapabilityRequest, receipt: CapabilityReceipt): Boolean = false
    suspend fun reconcileDangling(detail: String = "Interrupted before outcome was confirmed") {}
    suspend fun status(requestId: String): CapabilityReceipt?
    suspend fun revoke(grantId: String): Boolean
}

class RoomCapabilityPolicy(private val dao: CapabilityDao, private val clock: () -> Long = { System.currentTimeMillis() }) : CapabilityPolicy {
    suspend fun allStoredGrants() = dao.allGrants().map { it.toGrant() }
    fun activeGrants() = dao.activeGrants(clock()).map { rows -> rows.map { it.toGrant() } }
    fun recentReceipts(limit: Int) = dao.recentReceipts(limit).map { rows -> rows.map { it.toReceipt() } }
    override suspend fun issue(grant: CapabilityGrant) = dao.insertGrant(grant.toEntity())
    override suspend fun authorize(request: CapabilityRequest): CapabilityGrant? = dao.grants(request.subject, request.toolId)
        .asSequence().map { it.toGrant() }.firstOrNull { it.permits(request, clock()) }
    override suspend fun accepted(request: CapabilityRequest, grant: CapabilityGrant): CapabilityReceipt {
        check(grant.permits(request, clock())) { "capability grant does not permit immutable request" }
        check(dao.receipt(request.requestId) == null) { "request has already been accepted" }
        return dao.claim(request, clock()).toReceipt()
    }
    override suspend fun acceptedLegacy(request: CapabilityRequest): CapabilityReceipt {
        check(dao.receipt(request.requestId) == null) { "request has already been accepted" }
        val now = clock()
        return dao.insertLegacyReceipt(request, now).toReceipt()
    }
    override suspend fun terminal(receiptId: String, state: ReceiptState, detail: String?) { check(dao.updateReceipt(receiptId, state.name, clock(), detail) == 1) { "receipt unavailable" } }
    override suspend fun dispatched(receiptId: String): Boolean = false
    override suspend fun dispatch(request: CapabilityRequest, receipt: CapabilityReceipt) = dao.dispatch(request, receipt, clock())
    override suspend fun reconcileDangling(detail: String) { dao.reconcile(clock(), detail) }
    override suspend fun status(requestId: String): CapabilityReceipt? = dao.receipt(requestId)?.toReceipt()
    override suspend fun revoke(grantId: String): Boolean = dao.revoke(grantId, clock()) == 1
}

class CapabilityRuntime(private val policy: CapabilityPolicy, private val registry: ToolRegistry) {
    private val recovery = kotlinx.coroutines.sync.Mutex()
    private var recovered = false
    suspend fun reconcileDangling() {
        recovery.lock()
        try { if (!recovered) { policy.reconcileDangling(); recovered = true } } finally { recovery.unlock() }
    }
    suspend fun issueGrant(grant: CapabilityGrant) {
        require(registry.byId(grant.toolId) != null) { "unknown tool '${grant.toolId}'" }
        require(grant.expiresAt != null && grant.expiresAt > grant.issuedAt && grant.expiresAt - grant.issuedAt <= 7 * 24 * 60 * 60 * 1000L) { "grant expiry must be finite and no longer than seven days" }
        require(!grant.oneShot || grant.argsHash?.matches(Regex("[a-f0-9]{64}")) == true) { "One-shot grants require exact arguments" }
        policy.issue(grant)
    }
    suspend fun authorize(request: CapabilityRequest): CapabilityGrant? =
        if (registry.byId(request.toolId) == null) null else policy.authorize(request)
    suspend fun begin(request: CapabilityRequest): CapabilityReceipt {
        reconcileDangling()
        val grant = authorize(request) ?: error("capability denied")
        return policy.accepted(request, grant)
    }
    suspend fun beginLegacy(request: CapabilityRequest): CapabilityReceipt {
        require(request.intent == CapabilityIntent.LEGACY && registry.byId(request.toolId) != null &&
            !request.toolId.startsWith("external.") && !request.toolId.startsWith("live.") && !request.toolId.startsWith("robot."))
        reconcileDangling()
        return policy.acceptedLegacy(request)
    }
    suspend fun dispatch(request: CapabilityRequest, receipt: CapabilityReceipt): Boolean =
        registry.byId(request.toolId) != null && policy.dispatch(request, receipt)
    suspend fun uncertain(receipt: CapabilityReceipt, detail: String?) = policy.terminal(receipt.receiptId, ReceiptState.UNCONFIRMED, detail)
    suspend fun complete(receipt: CapabilityReceipt, success: Boolean, detail: String? = null) =
        policy.terminal(receipt.receiptId, if (success) ReceiptState.SUCCEEDED else ReceiptState.FAILED, detail)
    suspend fun dispatched(receipt: CapabilityReceipt): Boolean = policy.dispatched(receipt.receiptId)
    suspend fun safeComplete(receipt: CapabilityReceipt, success: Boolean, detail: String? = null): Boolean =
        runCatching { complete(receipt, success, detail) }.isSuccess
    suspend fun cancel(receipt: CapabilityReceipt, detail: String? = null) = policy.terminal(receipt.receiptId, ReceiptState.CANCELLED, detail)
    suspend fun status(requestId: String): CapabilityReceipt? = policy.status(requestId)
    fun activeGrants(): kotlinx.coroutines.flow.Flow<List<CapabilityGrant>> = (policy as? RoomCapabilityPolicy)?.activeGrants() ?: kotlinx.coroutines.flow.flowOf(emptyList())
    fun recentReceipts(limit: Int = 50): kotlinx.coroutines.flow.Flow<List<CapabilityReceipt>> = (policy as? RoomCapabilityPolicy)?.recentReceipts(limit) ?: kotlinx.coroutines.flow.flowOf(emptyList())
    suspend fun revoke(grantId: String) = policy.revoke(grantId)
    suspend fun allStoredGrants(): List<CapabilityGrant> = (policy as? RoomCapabilityPolicy)?.allStoredGrants() ?: emptyList()
}

fun capabilityRuntime(db: MeowmbaDatabase, registry: ToolRegistry): CapabilityRuntime =
    CapabilityRuntime(RoomCapabilityPolicy(db.capabilityDao()), registry)

private fun CapabilityGrantEntity.toGrant() = CapabilityGrant(grantId, subject, toolId, CapabilityIntent.valueOf(intent), scope, argsHash, issuedAt, expiresAt, revokedAt, oneShot, consumedAt)
private fun CapabilityGrantEntity.toGrantInternal() = toGrant()
private fun CapabilityGrant.toEntity() = CapabilityGrantEntity(grantId, subject, toolId, intent.name, scope, argsHash, issuedAt, expiresAt, revokedAt, oneShot, consumedAt)
private fun CapabilityReceipt.toEntity() = CapabilityReceiptEntity(receiptId, requestId, toolId, argsHash, state.name, createdAt, updatedAt, detail, grantId, taskId, subject, scope, intent)
private fun CapabilityReceiptEntity.toReceipt() = CapabilityReceipt(receiptId, requestId, toolId, argsHash, ReceiptState.valueOf(state), createdAt, updatedAt, detail, grantId, taskId, subject, scope, intent)
