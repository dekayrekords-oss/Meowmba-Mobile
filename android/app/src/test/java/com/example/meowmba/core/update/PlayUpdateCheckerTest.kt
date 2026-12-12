package com.example.meowmba.core.update

import com.google.android.play.core.install.model.UpdateAvailability
import org.junit.Assert.*
import org.junit.Test

class PlayUpdateCheckerTest {
    @Test fun availableRequiresVersionNewerThanInstalled() {
        assertEquals(AppUpdateStatus.Available(12), playUpdateStatus(UpdateAvailability.UPDATE_AVAILABLE, 12, 10))
        assertEquals(AppUpdateStatus.UpToDate, playUpdateStatus(UpdateAvailability.UPDATE_AVAILABLE, 10, 10))
        assertEquals(AppUpdateStatus.UpToDate, playUpdateStatus(UpdateAvailability.UPDATE_NOT_AVAILABLE, 0, 10))
    }

    @Test fun unknownAvailabilityMapsToFailure() {
        assertTrue(playUpdateStatus(UpdateAvailability.UNKNOWN, 12, 10) is AppUpdateStatus.Failed)
        assertTrue(playUpdateStatus(999, 12, 10) is AppUpdateStatus.Failed)
    }

    @Test fun inProgressStillOffersOnlyANewerVersion() {
        assertEquals(AppUpdateStatus.Available(12), playUpdateStatus(UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS, 12, 10))
        assertEquals(AppUpdateStatus.UpToDate, playUpdateStatus(UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS, 9, 10))
    }
}
