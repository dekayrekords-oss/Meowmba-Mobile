package com.example.meowmba.core.agent.capability

import androidx.room.Room
import com.example.meowmba.core.agent.runtime.*
import com.example.meowmba.core.agent.tools.*
import com.example.meowmba.core.database.MeowmbaDatabase
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CapabilityRuntimeBoundaryTest {
    private lateinit var db: MeowmbaDatabase
    private lateinit var runtime: CapabilityRuntime
    private lateinit var registry: ToolRegistry
    private var now = 1000L
    @Before fun setup() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), MeowmbaDatabase::class.java).allowMainThreadQueries().build()
        registry = ToolRegistry().apply { for (id in listOf("external.read", "file.read")) register(object : Tool {
            override val definition = ToolDefinition(id, id, id, riskLevel = RiskLevel.SAFE)
            override suspend fun execute(args: Map<String, String>) = ToolResult.Success("ok")
        }) }
        runtime = CapabilityRuntime(RoomCapabilityPolicy(db.capabilityDao()) { now }, registry)
    }
    @After fun close() { db.close() }
    private fun request(id: String = "q", tool: String = "external.read", intent: CapabilityIntent = CapabilityIntent.EXTERNAL_READ) =
        CapabilityRequest(id, "main", tool, mapOf("url" to "https://example.com"), intent, "host", nowMs = now)
    private suspend fun grant(request: CapabilityRequest, oneShot: Boolean = false) {
        runtime.issueGrant(CapabilityGrant("g", request.subject, request.toolId, request.intent, request.scope,
            if (oneShot) request.argsHash else null, now, now + 60000, oneShot = oneShot))
    }
    @Test fun revokedGrantCannotDispatchAcceptedReceipt() = runBlocking {
        val q = request(); grant(q); val r = runtime.begin(q); runtime.revoke("g")
        assertFalse(runtime.dispatch(q, r)); runtime.cancel(r)
        assertEquals(ReceiptState.CANCELLED, runtime.status(q.requestId)!!.state)
    }
    @Test fun oneShotDispatchesOnceButCannotAuthorizeNewRequest() = runBlocking {
        val q = request(); grant(q, true); val r = runtime.begin(q)
        assertTrue(runtime.dispatch(q, r)); assertFalse(runtime.dispatch(q, r))
        assertNull(runtime.authorize(q.copy(requestId = "other")))
    }
    @Test fun changedPrincipalArgumentsOrScopeCannotDispatch() = runBlocking {
        val q = request(); grant(q); val r = runtime.begin(q)
        assertFalse(runtime.dispatch(q.copy(subject = "research"), r))
        assertFalse(runtime.dispatch(q.copy(scope = "other"), r))
        assertFalse(runtime.dispatch(q.copy(args = mapOf("url" to "https://other.example")), r))
        assertTrue(runtime.dispatch(q, r))
    }
    @Test fun legacyReceiptPreservesExistingAuthorizationWithoutGrant() = runBlocking {
        val q = request(tool = "file.read", intent = CapabilityIntent.LEGACY)
        val r = runtime.beginLegacy(q); assertNull(r.grantId); assertEquals(q.requestId, r.taskId)
        assertTrue(runtime.dispatch(q, r)); runtime.complete(r, true)
        assertEquals(ReceiptState.SUCCEEDED, runtime.status(q.requestId)!!.state)
        assertFalse(runtime.safeComplete(r, false))
    }
    @Test fun expiryDeniesDispatchAndUnknownToolCannotUseLegacyPath() = runBlocking {
        val q = request(); grant(q); val r = runtime.begin(q); now += 60000
        assertFalse(runtime.dispatch(q, r))
        assertTrue(runCatching { runtime.beginLegacy(q.copy(toolId = "unknown", intent = CapabilityIntent.LEGACY)) }.isFailure)
        assertTrue(runCatching { runtime.beginLegacy(q.copy(intent = CapabilityIntent.LEGACY)) }.isFailure)
    }
    @Test fun recoveryMarksDanglingUnknownAndNeverReplays() = runBlocking {
        val q = request(); grant(q); runtime.begin(q)
        val restarted = CapabilityRuntime(RoomCapabilityPolicy(db.capabilityDao()) { now }, registry)
        restarted.reconcileDangling()
        assertEquals(ReceiptState.UNKNOWN, restarted.status(q.requestId)!!.state)
        assertTrue(runCatching { restarted.begin(q) }.isFailure)
    }
    @Test fun oneShotRequiresExactArguments() = runBlocking {
        assertTrue(runCatching { runtime.issueGrant(CapabilityGrant("g", "main", "external.read", CapabilityIntent.EXTERNAL_READ, "host", null, now, now + 60000, oneShot = true)) }.isFailure)
    }
    @Test fun migration15To16RetainsHistoryAndCreatesValidCapabilityTables() = runBlocking {
        val context = RuntimeEnvironment.getApplication(); val name = "capability-upgrade"; context.deleteDatabase(name)
        fun open() = Room.databaseBuilder(context, MeowmbaDatabase::class.java, name).addMigrations(MeowmbaDatabase.MIGRATION_15_16).allowMainThreadQueries().build()
        val before = open()
        before.openHelper.writableDatabase.execSQL("CREATE TABLE IF NOT EXISTS upgrade_sentinel (content TEXT)")
        before.openHelper.writableDatabase.execSQL("INSERT INTO upgrade_sentinel VALUES ('keep')")
        before.openHelper.writableDatabase.execSQL("DROP TABLE capability_grants")
        before.openHelper.writableDatabase.execSQL("DROP TABLE capability_receipts")
        before.openHelper.writableDatabase.version = 15; before.close()
        val after = open()
        try {
            assertEquals(16, after.openHelper.writableDatabase.version)
            after.openHelper.writableDatabase.query("SELECT content FROM upgrade_sentinel").use { assertTrue(it.moveToFirst()); assertEquals("keep", it.getString(0)) }
            assertEquals(emptyList<CapabilityGrantEntity>(), after.capabilityDao().allGrants())
        } finally { after.close(); context.deleteDatabase(name) }
    }
}
