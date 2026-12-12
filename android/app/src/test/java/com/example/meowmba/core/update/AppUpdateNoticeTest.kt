package com.example.meowmba.core.update

import org.junit.Assert.*
import org.junit.Test

class AppUpdateNoticeTest {
    @Test fun newerVersionIsVisibleUntilDismissed() {
        val state = AppUpdateNoticeState(AppUpdateStatus.Available(12), dismissedVersion = 11)
        assertTrue(state.visible)
        assertFalse(dismissUpdate(state).visible)
        assertTrue(AppUpdateNoticeState(AppUpdateStatus.Available(12), 12).visible.not())
    }
    @Test fun checksAreThrottledUnlessForced() {
        assertFalse(shouldCheckUpdate(1000, 1000))
        assertTrue(shouldCheckUpdate(86_401_000, 1000))
        assertTrue(shouldCheckUpdate(1000, 1000, force = true))
        assertTrue(shouldCheckUpdate(1000, 0))
        assertTrue(shouldCheckUpdate(900, 1000))
    }
    @Test fun failuresAndUpToDateNeverShowNotice() {
        assertFalse(AppUpdateNoticeState(AppUpdateStatus.Failed("unavailable")).visible)
        assertFalse(AppUpdateNoticeState(AppUpdateStatus.UpToDate).visible)
    }
}
