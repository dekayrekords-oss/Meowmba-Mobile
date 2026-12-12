package com.example.meowmba

import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.provider.Settings
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.example.meowmba.core.audio.MicOwner
import com.example.meowmba.core.database.RoutineDao
import com.example.meowmba.core.database.RoutineEntity
import com.example.meowmba.core.routines.RoutineScheduler
import com.example.meowmba.core.security.SecureStorageManager
import com.example.meowmba.ui.companion.CompanionViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.TimeZone

/** Exercises the real routine collector and public navigation/refresh methods.
 * Only Android alarm dispatch, settings launch and Room storage are boundaries.
 * No device settings, alarm access or stored owner routines are modified.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RoutineStatusViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val manager = mock(AlarmManager::class.java)
    private val scheduledTimes = mutableListOf<Long>()
    private var access = false
    private var priorIdle: String? = null
    private lateinit var androidMocks: ScopedCompanionAndroidMocks
    private lateinit var context: RecordingContext

    private class RecordingContext(private val alarms: AlarmManager) :
        ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
        val started = mutableListOf<Intent>()
        override fun getSystemService(name: String): Any? =
            if (name == Context.ALARM_SERVICE) alarms else super.getSystemService(name)
        override fun startActivity(intent: Intent) { started += Intent(intent) }
    }

    private class Rows(initial: List<RoutineEntity>) : RoutineDao {
        val rows = MutableStateFlow(initial)
        var flowRequests = 0
        override fun getAll(): Flow<List<RoutineEntity>> { flowRequests++; return rows }
        override suspend fun getEnabled() = rows.value.filter { it.enabled }
        override suspend fun getById(id: Long) = rows.value.firstOrNull { it.id == id }
        override suspend fun insert(routine: RoutineEntity): Long {
            val id = routine.id.takeIf { it > 0 } ?: ((rows.value.maxOfOrNull { it.id } ?: 0) + 1)
            rows.value = rows.value + routine.copy(id = id)
            return id
        }
        override suspend fun update(routine: RoutineEntity) {
            rows.value = rows.value.map { if (it.id == routine.id) routine else it }
        }
        override suspend fun setEnabled(id: Long, enabled: Boolean) {
            rows.value = rows.value.map { if (it.id == id) it.copy(enabled = enabled) else it }
        }
        override suspend fun markRun(id: Long, timestamp: Long) {
            rows.value = rows.value.map { if (it.id == id) it.copy(lastRunAt = timestamp) else it }
        }
        override suspend fun count() = rows.value.size
    }

    @Before fun setup() {
        Dispatchers.setMain(dispatcher)
        priorIdle = System.getProperty("meowmba.idleAnimations")
        System.setProperty("meowmba.idleAnimations", "false")
        androidMocks = ScopedCompanionAndroidMocks { dispatcher.scheduler.currentTime }
        MicOwner.resetForTest()
        context = RecordingContext(manager)
        `when`(manager.canScheduleExactAlarms()).thenAnswer { access }
        doAnswer { call -> scheduledTimes += call.getArgument<Long>(1); null }
            .`when`(manager).setExactAndAllowWhileIdle(anyInt(), anyLong(), any(PendingIntent::class.java))
    }

    @After fun cleanup() {
        MicOwner.resetForTest()
        androidMocks.close()
        Dispatchers.resetMain()
        if (priorIdle == null) System.clearProperty("meowmba.idleAnimations")
        else System.setProperty("meowmba.idleAnimations", priorIdle!!)
    }

    private fun runModelTest(initial: List<RoutineEntity>, block: suspend TestScope.(CompanionViewModel, Rows) -> Unit) =
        runTest(dispatcher) {
            val storage = mock(SecureStorageManager::class.java)
            `when`(storage.context).thenReturn(context)
            val dao = Rows(initial)
            val model = CompanionViewModel(secureStorage = storage, routineDao = dao,
                ioDispatcher = dispatcher, elapsedRealtimeMs = { dispatcher.scheduler.currentTime })
            try {
                runCurrent()
                block(model, dao)
            } finally {
                model.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
                runCurrent()
            }
        }

    @Test fun collectorPublishesDeniedAccessAndCancelsDisabledRowsWithoutOpeningSettings() =
        runModelTest(listOf(
            RoutineEntity(id = 71, name = "enabled", timeOfDay = "08:00"),
            RoutineEntity(id = 72, name = "disabled", timeOfDay = "09:00", enabled = false),
        )) { model, _ ->
            val enabled = model.uiState.value.routines.single { it.id == 71L }
            val disabled = model.uiState.value.routines.single { it.id == 72L }
            assertTrue(enabled.enabled)
            assertTrue(enabled.needsAlarmAccess)
            assertTrue(enabled.detail.contains("Needs Alarms & reminders access"))
            assertFalse(disabled.enabled)
            assertFalse(disabled.needsAlarmAccess)
            assertTrue(context.started.isEmpty())
            assertTrue(scheduledTimes.isEmpty())
            val cancelled = ArgumentCaptor.forClass(PendingIntent::class.java)
            verify(manager, atLeast(2)).cancel(cancelled.capture())
            val ids = cancelled.allValues.map { shadowOf(it).savedIntent.getLongExtra(RoutineScheduler.EXTRA_ROUTINE_ID, -1) }
            assertTrue("Disabled rows must participate in reconciliation", ids.contains(72L))
        }

    @Test fun settingsNavigationOccursOnlyAfterExplicitActionAndTargetsThisPackage() =
        runModelTest(listOf(RoutineEntity(id = 73, name = "daily", timeOfDay = "08:00"))) { model, _ ->
            assertTrue(context.started.isEmpty())
            model.refreshRoutineScheduleStatus()
            assertTrue(context.started.isEmpty())
            model.openRoutineAlarmSettings()
            val intent = context.started.single()
            assertEquals(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, intent.action)
            assertEquals("package:${context.packageName}", intent.data.toString())
            assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        }

    @Test fun permissionReturnRefreshesExistingRowsWithoutAnotherRoomEmission() =
        runModelTest(listOf(RoutineEntity(id = 74, name = "daily", timeOfDay = "08:00"))) { model, dao ->
            assertTrue(model.uiState.value.routines.single().needsAlarmAccess)
            val before = dao.rows.value
            assertEquals(1, dao.flowRequests)
            access = true // Fake Android's result of an explicit user settings change.
            model.refreshRoutineScheduleStatus()
            runCurrent()
            assertSame(before, dao.rows.value)
            assertEquals(1, dao.flowRequests)
            assertFalse(model.uiState.value.routines.single().needsAlarmAccess)
            assertFalse(model.uiState.value.routines.single().detail.contains("Needs Alarms"))
            assertEquals(1, scheduledTimes.size)
            assertTrue(context.started.isEmpty())
        }

    @Test fun unchangedForegroundRefreshDoesNotPostponeANeverRunInterval() {
        access = true
        runModelTest(listOf(RoutineEntity(id = 75, name = "interval", intervalMinutes = 10))) { model, dao ->
            val originalTrigger = scheduledTimes.single()
            repeat(3) {
                advanceTimeBy(1_000)
                runCurrent()
                model.refreshRoutineScheduleStatus()
            }
            assertEquals(listOf(originalTrigger), scheduledTimes)
            assertEquals(1, dao.flowRequests)
            assertTrue(context.started.isEmpty())
        }
    }

    @Test fun timezoneOnlyChangeRearmsDailyButPreservesTheNeverRunInterval() {
        val previousZone = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            access = true
            runModelTest(listOf(
                RoutineEntity(id = 76, name = "interval", intervalMinutes = 10),
                RoutineEntity(id = 77, name = "daily", timeOfDay = "08:00"),
            )) { model, dao ->
                assertEquals(2, scheduledTimes.size)
                val initialTimes = scheduledTimes.toList()
                val intervalUi = model.uiState.value.routines.single { it.id == 76L }
                clearInvocations(manager)
                TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
                model.refreshRoutineScheduleStatus()
                runCurrent()
                assertEquals(3, scheduledTimes.size)
                assertEquals(initialTimes, scheduledTimes.take(2))
                val rearmed = ArgumentCaptor.forClass(PendingIntent::class.java)
                verify(manager, times(1)).setExactAndAllowWhileIdle(anyInt(), anyLong(), rearmed.capture())
                assertEquals(77L, shadowOf(rearmed.value).savedIntent.getLongExtra(RoutineScheduler.EXTRA_ROUTINE_ID, -1))
                assertEquals(intervalUi, model.uiState.value.routines.single { it.id == 76L })
                assertEquals(1, dao.flowRequests)
                assertTrue(context.started.isEmpty())
            }
        } finally {
            TimeZone.setDefault(previousZone)
        }
    }
}
