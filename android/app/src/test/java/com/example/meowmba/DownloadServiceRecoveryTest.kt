package com.example.meowmba

import android.app.Application
import android.app.Notification
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.example.meowmba.core.download.DownloadService
import com.example.meowmba.core.download.DownloadService.Companion.Status
import com.example.meowmba.core.download.ModelDownloadRecovery
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.android.controller.ServiceController

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DownloadServiceRecoveryTest {
    @get:Rule val temporary = TemporaryFolder()
    private val controllers = mutableListOf<ServiceController<DownloadService>>()
    private val pendingWriterField get() = DownloadService::class.java.getDeclaredField("activeWriter").apply { isAccessible = true }
    @Suppress("UNCHECKED_CAST")
    private val mutableStatus get() = DownloadService::class.java.getDeclaredField("mutableStatus")
        .apply { isAccessible = true }.get(null) as MutableStateFlow<Status>

    private class DispatchContext : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
        val downloads = mutableListOf<Intent>()
        val cancels = mutableListOf<Intent>()
        var denyDownload = false
        var denyCancel = false
        var returnNoDownloadComponent = false
        var beforeDownloadDispatch: (() -> Unit)? = null
        override fun startForegroundService(service: Intent): ComponentName? {
            downloads += Intent(service)
            beforeDownloadDispatch?.invoke()
            if (denyDownload) throw IllegalStateException("Background foreground-service start denied")
            return service.component.takeUnless { returnNoDownloadComponent }
        }
        override fun startService(service: Intent): ComponentName? {
            cancels += Intent(service)
            if (denyCancel) throw IllegalStateException("Background service start denied")
            return service.component
        }
    }

    @Before fun resetState() {
        mutableStatus.value = Status()
        DownloadService.pendingHfToken = null
        pendingWriterField.set(null, null)
    }

    @After fun cleanup() {
        controllers.forEach { it.destroy() }
        (pendingWriterField.get(null) as? Job)?.cancel()
        pendingWriterField.set(null, null)
        DownloadService.pendingHfToken = null
        mutableStatus.value = Status()
    }

    private fun service(): DownloadService = Robolectric.buildService(DownloadService::class.java)
        .also { controllers += it }.create().get()

    private fun start(context: Context) = DownloadService.start(context,
        "https://huggingface.co/owner/repo/resolve/main/model.task", "model.task", "model", "hf_in_process_only", temporary.root)

    @Test fun synchronousStartPublishesOwnershipAndNeverPlacesTokenInIntent() {
        val context = DispatchContext()
        start(context)
        assertTrue(DownloadService.status.value.active)
        assertEquals("model.task", DownloadService.status.value.fileName)
        assertEquals("hf_in_process_only", DownloadService.pendingHfToken)
        assertEquals(DownloadService.ACTION_DOWNLOAD, context.downloads.single().action)
        assertEquals(setOf(DownloadService.EXTRA_URL, DownloadService.EXTRA_FILE_NAME,
            DownloadService.EXTRA_FILE_ID, DownloadService.EXTRA_MODELS_DIR, DownloadService.EXTRA_REQUEST_ID), context.downloads.single().extras!!.keySet())
        start(context)
        assertEquals(1, context.downloads.size)
    }

    @Test fun queuedStartReplacesOldCompletedStateBeforeAndroidDispatch() {
        val old = temporary.newFile("model.task").apply { writeText("old model") }
        mutableStatus.value = Status("model.task", received = old.length(), total = old.length(),
            requestId = Long.MAX_VALUE, completed = true)
        val context = DispatchContext().apply {
            beforeDownloadDispatch = {
                val reserved = DownloadService.status.value
                assertTrue(reserved.active)
                assertFalse(reserved.completed)
                assertEquals(0L, reserved.received)
                assertNull(reserved.total)
                assertNull(reserved.error)
                assertNotEquals(Long.MAX_VALUE, reserved.requestId)
                assertEquals("old model", old.readText())
            }
        }
        start(context)
        assertEquals(context.downloads.single().getLongExtra(DownloadService.EXTRA_REQUEST_ID, -1),
            DownloadService.status.value.requestId)
    }

    @Test fun sameFilenameWithDifferentSourceConstraintsDirectoryOrCredentialCannotJoin() {
        val context = DispatchContext()
        start(context)
        val reserved = DownloadService.status.value
        val otherDirectory = temporary.newFolder("other")
        fun attempt(url: String = "https://huggingface.co/owner/repo/resolve/main/model.task",
            token: String? = "hf_in_process_only", directory: java.io.File = temporary.root,
            constraints: com.example.meowmba.core.agent.ModelTransferConstraints = com.example.meowmba.core.agent.ModelTransferConstraints()) {
            assertTrue(runCatching { DownloadService.start(context, url, "model.task", "model", token, directory, constraints) }.isFailure)
            assertEquals(reserved, DownloadService.status.value)
            assertEquals("hf_in_process_only", DownloadService.pendingHfToken)
            assertEquals(1, context.downloads.size)
        }
        attempt(url = "https://huggingface.co/other/model/resolve/main/model.task")
        attempt(token = "hf_other_private_token")
        attempt(directory = otherDirectory)
        attempt(constraints = com.example.meowmba.core.agent.ModelTransferConstraints(expectedBytes = 123))
        attempt(constraints = com.example.meowmba.core.agent.ModelTransferConstraints(expectedSha256 = "a".repeat(64)))
        assertFalse(reserved.toString().contains("https://"))
        assertFalse(reserved.toString().contains("hf_"))
    }

    @Test fun identicalPendingIntegrityRequestJoinsWithoutReplacingItsOwnership() {
        val context = DispatchContext()
        val limits = com.example.meowmba.core.agent.ModelTransferConstraints(expectedBytes = 123, expectedSha256 = "A".repeat(64))
        DownloadService.start(context, "https://huggingface.co/owner/repo/resolve/main/model.task",
            "model.task", "model", "hf_in_process_only", temporary.root, limits)
        val reserved = DownloadService.status.value
        DownloadService.start(context, " https://huggingface.co/owner/repo/resolve/main/model.task ",
            "model.task", "model", "hf_in_process_only", temporary.root,
            limits.copy(expectedSha256 = "a".repeat(64)))
        assertEquals(1, context.downloads.size)
        assertEquals(reserved, DownloadService.status.value)
        assertEquals("hf_in_process_only", DownloadService.pendingHfToken)
    }

    @Test fun changedQueuedPayloadCannotConsumeTheReservedCredentialOrStartAWriter() {
        val context = DispatchContext()
        start(context)
        val reserved = DownloadService.status.value
        val altered = Intent(context.downloads.single()).putExtra(DownloadService.EXTRA_URL,
            "https://example.com/different.task")
        val downloadService = spy(service())
        assertEquals(Service.START_NOT_STICKY, downloadService.onStartCommand(altered, 0, 1))
        assertEquals(reserved, DownloadService.status.value)
        assertEquals("hf_in_process_only", DownloadService.pendingHfToken)
        assertNull(pendingWriterField.get(null))
        verify(downloadService, never()).stopSelf(anyInt())
    }

    @Test fun unresolvedDispatchRollsBackReservationAndCannotResurrectWhenItLaterArrives() {
        val context = DispatchContext().apply { returnNoDownloadComponent = true }
        assertTrue(runCatching { start(context) }.isFailure)
        val rejected = context.downloads.single()
        assertFalse(DownloadService.status.value.active)
        assertFalse(DownloadService.status.value.completed)
        assertNull(DownloadService.pendingHfToken)
        context.returnNoDownloadComponent = false
        start(context)
        val retry = DownloadService.status.value
        assertNotEquals(rejected.getLongExtra(DownloadService.EXTRA_REQUEST_ID, -1), retry.requestId)
        val downloadService = spy(service())
        assertEquals(Service.START_NOT_STICKY, downloadService.onStartCommand(rejected, 0, 1))
        assertEquals(retry, DownloadService.status.value)
        assertNull(pendingWriterField.get(null))
        verify(downloadService, never()).stopSelf(anyInt())
    }

    @Test fun staleFilenameCannotDispatchCancellationForAnotherRow() {
        val context = DispatchContext()
        start(context)
        assertFalse(DownloadService.cancel(context, "other.task"))
        assertTrue(context.cancels.isEmpty())
        assertTrue(DownloadService.status.value.active)
    }

    @Test fun authoritativeIntegrityMetadataTravelsWithoutTheToken() {
        val context = DispatchContext()
        val checksum = "A".repeat(64)
        DownloadService.start(context, "https://huggingface.co/owner/repo/resolve/main/model.task",
            "model.task", "model", "hf_in_process_only", temporary.root,
            com.example.meowmba.core.agent.ModelTransferConstraints(expectedBytes = 123, expectedSha256 = checksum))
        val request = context.downloads.single()
        assertEquals(123L, request.getLongExtra(DownloadService.EXTRA_EXPECTED_BYTES, 0))
        assertEquals(checksum.lowercase(), request.getStringExtra(DownloadService.EXTRA_EXPECTED_SHA256))
        assertFalse(request.extras!!.keySet().any { it.contains("token", true) })
        assertEquals("hf_in_process_only", DownloadService.pendingHfToken)
    }

    @Test fun cancelWhileStartupIsPendingClearsOwnershipAndAllowsRetry() {
        val context = DispatchContext()
        start(context)
        assertTrue(DownloadService.cancel(context, "model.task"))
        assertEquals(Service.START_NOT_STICKY, service().onStartCommand(context.cancels.single(), 0, 2))
        assertFalse(DownloadService.status.value.active)
        assertEquals(ModelDownloadRecovery.CANCELLED, DownloadService.status.value.error)
        assertNull(DownloadService.pendingHfToken)
        start(context)
        assertEquals(2, context.downloads.size)
        assertTrue(DownloadService.status.value.active)
        assertNull(DownloadService.status.value.error)
    }

    @Test fun rejectedStartupClearsSynchronousOwnershipAndToken() {
        val context = DispatchContext().apply { denyDownload = true }
        assertTrue(runCatching { start(context) }.isFailure)
        assertFalse(DownloadService.status.value.active)
        assertNotNull(DownloadService.status.value.error)
        assertNull(DownloadService.pendingHfToken)
        assertFalse(context.downloads.single().extras!!.keySet().any { it.contains("token", true) })
        context.denyDownload = false
        start(context)
        assertTrue(DownloadService.status.value.active)
    }

    @Test fun queuedOldStartAndCancelCannotRestartOrCancelANewerRetry() {
        val context = DispatchContext()
        start(context)
        val firstStart = context.downloads.single()
        assertTrue(DownloadService.cancel(context, "model.task"))
        val firstCancel = context.cancels.single()
        val downloadService = service()
        downloadService.onStartCommand(firstCancel, 0, 2)
        start(context)
        val retryId = context.downloads.last().getLongExtra(DownloadService.EXTRA_REQUEST_ID, -1)
        assertNotEquals(firstStart.getLongExtra(DownloadService.EXTRA_REQUEST_ID, -1), retryId)
        assertEquals(Service.START_NOT_STICKY, downloadService.onStartCommand(firstStart, 0, 1))
        assertNull(pendingWriterField.get(null))
        assertEquals(Service.START_NOT_STICKY, downloadService.onStartCommand(firstCancel, 0, 2))
        assertTrue(DownloadService.status.value.active)
        assertEquals("hf_in_process_only", DownloadService.pendingHfToken)
    }

    @Test fun cancelDispatchDenialWithoutAWriterBecomesRetryableWithoutThrowing() {
        val context = DispatchContext().apply { denyCancel = true }
        start(context)
        assertFalse(DownloadService.cancel(context, "model.task"))
        assertFalse(DownloadService.status.value.active)
        assertTrue(DownloadService.status.value.error!!.contains("Could not cancel"))
        assertNull(DownloadService.pendingHfToken)
        start(context)
        assertTrue(DownloadService.status.value.active)
    }

    @Test fun cancelDispatchDenialDoesNotClaimAnExistingWriterStopped() {
        val context = DispatchContext().apply { denyCancel = true }
        start(context)
        val writer = Job()
        pendingWriterField.set(null, writer)
        mutableStatus.value = mutableStatus.value.copy(received = 1234, total = 4321)
        assertFalse(DownloadService.cancel(context, "model.task"))
        assertTrue(writer.isActive)
        assertTrue(DownloadService.status.value.active)
        assertTrue(DownloadService.status.value.error!!.contains("may still be running"))
        assertEquals(1234L, DownloadService.status.value.received)
        assertEquals(4321L, DownloadService.status.value.total)
    }

    @Test fun foregroundPromotionDenialEndsTheRequestWithoutStartingNetworkWork() {
        val context = DispatchContext()
        start(context)
        val downloadService = spy(service())
        doThrow(SecurityException("foreground permission denied")).`when`(downloadService)
            .startForeground(anyInt(), any(Notification::class.java), anyInt())
        assertEquals(Service.START_NOT_STICKY, downloadService.onStartCommand(context.downloads.single(), 0, 1))
        assertFalse(DownloadService.status.value.active)
        assertTrue(DownloadService.status.value.error!!.contains("Download could not start"))
        assertNull(DownloadService.pendingHfToken)
        assertNull(pendingWriterField.get(null))
        verify(downloadService).stopSelf(1)
    }

    @Test fun cancellationGuardOnlySwallowsTheObservedPlatformCleanupFailure() {
        DownloadService.cancelSafely { throw RuntimeException("completion handler", IllegalStateException("Unbalanced enter/exit")) }
        val unexpected = IllegalStateException("other failure")
        assertSame(unexpected, runCatching { DownloadService.cancelSafely { throw unexpected } }.exceptionOrNull())
    }
}
