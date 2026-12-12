package com.example.meowmba.core.update

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppUpdateControllerTest {
    private lateinit var prefs: android.content.SharedPreferences

    @Before fun setup() {
        prefs = ApplicationProvider.getApplicationContext<Context>()
            .getSharedPreferences("app-update-controller-test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
    }

    @Test fun persistedAvailableVersionSurvivesRecreationAndDismissal() = runTest {
        prefs.edit().putInt("available_version", 12).commit()
        val first = AppUpdateController(prefs, 10, { AppUpdateStatus.Available(12) })
        assertTrue(first.state.value.visible)
        first.dismiss()
        assertFalse(first.state.value.visible)
        val restored = AppUpdateController(prefs, 10, { AppUpdateStatus.Available(12) })
        assertFalse(restored.state.value.visible)
        assertEquals(12, prefs.getInt("dismissed_version", 0))
    }

    @Test fun installedNewerVersionClearsStaleCachedAvailability() = runTest {
        prefs.edit().putInt("available_version", 10).commit()
        val controller = AppUpdateController(prefs, 11, { AppUpdateStatus.UpToDate }, { 100L })
        assertFalse(controller.state.value.visible)
        controller.check(this, force = true)
        advanceUntilIdle()
        assertTrue(controller.state.value.status is AppUpdateStatus.UpToDate)
        assertEquals(0, prefs.getInt("available_version", -1))
    }

    @Test fun checksThrottleForDayButForceAlwaysRuns() = runTest {
        var calls = 0
        val controller = AppUpdateController(prefs, 10, { calls++; AppUpdateStatus.Available(11) }, { 1_000L })
        prefs.edit().putLong("last_check", 1_000L).commit()
        controller.check(this)
        advanceUntilIdle()
        assertEquals(0, calls)
        controller.check(this, force = true)
        advanceUntilIdle()
        assertEquals(1, calls)
    }

    @Test fun timeoutBecomesFailureAndNextForcedCheckCanRun() = runTest {
        var calls = 0
        val controller = AppUpdateController(prefs, 10, {
            calls++
            if (calls == 1) kotlinx.coroutines.awaitCancellation()
            else AppUpdateStatus.Available(11)
        })
        controller.check(this, force = true)
        advanceTimeBy(8_001)
        advanceUntilIdle()
        assertTrue(controller.state.value.status is AppUpdateStatus.Failed)
        controller.check(this, force = true)
        advanceUntilIdle()
        assertEquals(AppUpdateStatus.Available(11), controller.state.value.status)
    }

    @Test fun cancelledActivityScopeRestoresStateAndAllowsRetry() = runTest {
        var calls = 0
        val controller = AppUpdateController(prefs, 10, {
            calls++
            if (calls == 1) kotlinx.coroutines.awaitCancellation()
            else AppUpdateStatus.Available(11)
        })
        val activity = launch { controller.check(this, force = true); kotlinx.coroutines.awaitCancellation() }
        runCurrent()
        assertTrue(controller.state.value.status is AppUpdateStatus.Checking)
        activity.cancel()
        activity.join()
        assertFalse(controller.state.value.status is AppUpdateStatus.Checking)
        controller.check(this, force = true)
        advanceUntilIdle()
        assertEquals(2, calls)
        assertEquals(AppUpdateStatus.Available(11), controller.state.value.status)
    }

    @Test fun concurrentForcedChecksShareOneRequestAndNewVersionCanNotifyAgain() = runTest {
        val result = kotlinx.coroutines.CompletableDeferred<AppUpdateStatus>()
        var calls = 0
        val controller = AppUpdateController(prefs, 10, { calls++; result.await() })
        controller.check(this, force = true)
        controller.check(this, force = true)
        runCurrent()
        assertEquals(1, calls)
        result.complete(AppUpdateStatus.Available(11))
        advanceUntilIdle()
        controller.dismiss()
        val recreated = AppUpdateController(prefs, 10, { AppUpdateStatus.Available(12) })
        assertFalse(recreated.state.value.visible)
        recreated.check(this, force = true)
        advanceUntilIdle()
        assertTrue(recreated.state.value.visible)
    }

    @Test fun temporaryFailureKeepsPreviouslyConfirmedUpdateAndDismissalWorks() = runTest {
        prefs.edit().putInt("available_version", 12).commit()
        val controller = AppUpdateController(prefs, 10, { AppUpdateStatus.Failed("offline") })
        controller.check(this, force = true)
        advanceUntilIdle()
        assertTrue(controller.state.value.status is AppUpdateStatus.Failed)
        assertTrue(controller.state.value.visible)
        assertEquals(12, prefs.getInt("available_version", 0))
        controller.dismiss()
        assertFalse(controller.state.value.visible)
        assertFalse(AppUpdateController(prefs, 10, { AppUpdateStatus.Failed("offline") }).state.value.visible)
    }
}
