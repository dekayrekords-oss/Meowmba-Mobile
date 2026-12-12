package com.example.meowmba

import android.os.SystemClock
import android.util.Log
import com.example.meowmba.core.agentic.AgenticRuntime
import com.example.meowmba.core.agent.capability.CapabilityDao
import com.example.meowmba.core.agent.capability.CapabilityReceiptEntity
import com.example.meowmba.core.agent.runtime.CompanionTaskDao
import com.example.meowmba.core.database.MeowmbaDatabase
import kotlinx.coroutines.flow.emptyFlow
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockStatic
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.CALLS_REAL_METHODS
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.nullable

/** Narrow plain-JVM fixture for camera/preferences VM tests. Keeps Android time
 * deterministic and prevents unrelated agentic Room/Keystore startup. All static
 * mocks and the prior singleton are restored after cancelling the VM scope.
 * This does not alter app/test-wide return-default behavior or mock camera policy.
 */
internal class ScopedCompanionAndroidMocks(nowMs: () -> Long) : AutoCloseable {
    private val clock = mockStatic(SystemClock::class.java)
    private val log = mockStatic(Log::class.java)
    private val runtimeField = AgenticRuntime::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }
    private val priorRuntime = runtimeField.get(null)
    private val databaseField = MeowmbaDatabase::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }
    private val priorDatabase = databaseField.get(null)
    private val database = mock(MeowmbaDatabase::class.java)
    private val capabilityDao = mock(CapabilityDao::class.java, CALLS_REAL_METHODS)
    private val receiptRows = java.util.concurrent.ConcurrentHashMap<String, CapabilityReceiptEntity>()
    private val taskDao = mock(CompanionTaskDao::class.java)
    init {
        clock.`when`<Long> { SystemClock.elapsedRealtime() }.thenAnswer { nowMs() }
        clock.`when`<Long> { SystemClock.uptimeMillis() }.thenAnswer { nowMs() }
        runtimeField.set(null, mock(AgenticRuntime::class.java))
        // CompanionViewModel construction now creates IntegrationController,
        // whose capability runtime is persistent. Keep these plain-JVM camera
        // and avatar fixtures independent of Android SQLite, while leaving the
        // dedicated Room capability tests on a real database.
        doReturn(capabilityDao).`when`(database).capabilityDao()
        doReturn(taskDao).`when`(database).companionTaskDao()
        doReturn(emptyFlow<List<com.example.meowmba.core.agent.capability.CapabilityReceiptEntity>>())
            .`when`(capabilityDao).recentReceipts(anyInt())
        doReturn(emptyFlow<List<com.example.meowmba.core.agent.capability.CapabilityGrantEntity>>())
            .`when`(capabilityDao).activeGrants(anyLong())
        kotlinx.coroutines.runBlocking {
            // Exercise the real legacy receipt/dispatch default methods without
            // SQLite. Storage operations are the only fake boundary here.
            doAnswer { call ->
                val row = call.getArgument<CapabilityReceiptEntity>(0)
                receiptRows[row.requestId] = row
                Unit
            }.`when`(capabilityDao).insertReceipt(any(CapabilityReceiptEntity::class.java)
                ?: CapabilityReceiptEntity("fixture", "fixture", "fixture", "fixture", "ACCEPTED", 0, 0, null, null, "fixture"))
            doAnswer { call -> receiptRows[call.getArgument<String>(0)] }
                .`when`(capabilityDao).receipt(anyString())
            doAnswer { call ->
                val row = receiptRows.values.firstOrNull { it.receiptId == call.getArgument<String>(0) }
                if (row?.state == "ACCEPTED") {
                    receiptRows[row.requestId] = row.copy(state = "DISPATCHED", updatedAt = call.getArgument(1))
                    1
                } else 0
            }.`when`(capabilityDao).markDispatched(anyString(), anyLong())
            doAnswer { call ->
                val row = receiptRows.values.firstOrNull { it.receiptId == call.getArgument<String>(0) }
                if (row != null && row.state in listOf("ACCEPTED", "DISPATCHED")) {
                    receiptRows[row.requestId] = row.copy(state = call.getArgument(1),
                        updatedAt = call.getArgument(2), detail = call.getArgument(3))
                    1
                } else 0
            }.`when`(capabilityDao).updateReceipt(anyString(), anyString(), anyLong(), nullable(String::class.java))
            doReturn(emptyList<com.example.meowmba.core.agent.runtime.CompanionTaskRecord>())
                .`when`(taskDao).recent()
            doReturn(emptyList<com.example.meowmba.core.agent.capability.CapabilityGrantEntity>())
                .`when`(capabilityDao).allGrants()
            doReturn(0).`when`(capabilityDao).reconcile(anyLong(), anyString())
        }
        databaseField.set(null, database)
    }
    override fun close() {
        databaseField.set(null, priorDatabase)
        runtimeField.set(null, priorRuntime)
        log.close()
        clock.close()
    }
}
