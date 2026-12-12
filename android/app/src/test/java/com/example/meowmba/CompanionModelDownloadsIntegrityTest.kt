package com.example.meowmba

import android.content.Context
import com.example.meowmba.core.agent.LocalModelOption
import com.example.meowmba.core.agent.ModelDownloader
import com.example.meowmba.core.download.DownloadService
import com.example.meowmba.core.security.SecureStorageManager
import com.example.meowmba.ui.companion.CompanionModelDownloads
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.io.File
import java.security.MessageDigest
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class CompanionModelDownloadsIntegrityTest {
    @get:Rule val temporary = TemporaryFolder()
    private val good = byteArrayOf(1, 2, 3, 4)
    private val old = byteArrayOf(9, 8, 7, 6)
    private val option get() = LocalModelOption("fixture", "Fixture", "Synthetic", "4 bytes",
        "https://example.com/fixture.litertlm", "fixture.litertlm", 1, false,
        expectedBytes = 4, expectedSha256 = sha(good))

    @Test fun completedDownloadSavesFileWithoutActivatingChat() = runTest {
        val directory = temporary.newFolder()
        var calls = 0; var activations = 0; var records = 0
        val progress = mutableMapOf<String, ModelDownloader.DownloadProgress>()
        val dl = ModelDownloader(directory, dispatcher = StandardTestDispatcher(testScheduler),
            availableSpace = { Long.MAX_VALUE }, engine = { _, file, _, update ->
                calls++; file.writeBytes(good); update(4, 4)
            })
        coordinator(this, dl, progress, { activations++ }, { records++ }).downloadModel(option)
        runCurrent()
        assertEquals(1, calls); assertEquals(1, records); assertEquals(0, activations)
        assertArrayEquals(good, File(directory, option.fileName).readBytes())
        assertTrue(progress[option.id]?.done == true)
    }

    @Test fun checksumFailureNeverActivatesOrReplacesAnExistingFile() = runTest {
        val directory = temporary.newFolder()
        val target = File(directory, option.fileName).apply { writeBytes(old) }
        var activations = 0; var records = 0
        val progress = mutableMapOf<String, ModelDownloader.DownloadProgress>()
        val dl = ModelDownloader(directory, dispatcher = StandardTestDispatcher(testScheduler),
            availableSpace = { Long.MAX_VALUE }, engine = { _, file, _, update ->
                file.writeBytes(old); update(4, 4)
            })
        coordinator(this, dl, progress, { activations++ }, { records++ }).downloadModel(option)
        runCurrent()
        assertArrayEquals(old, target.readBytes())
        assertNotNull(progress[option.id]?.error); assertFalse(progress[option.id]?.done == true)
        assertEquals(0, activations); assertEquals(0, records)
    }

    @Test fun knownVerifiedExistingFileSkipsTransferWithoutSelectingChat() = runTest {
        val directory = temporary.newFolder()
        File(directory, option.fileName).writeBytes(good)
        var calls = 0; var activations = 0
        val progress = mutableMapOf<String, ModelDownloader.DownloadProgress>()
        val dl = ModelDownloader(directory, dispatcher = StandardTestDispatcher(testScheduler),
            availableSpace = { Long.MAX_VALUE }, engine = { _, _, _, _ -> calls++ })
        coordinator(this, dl, progress, { activations++ }).downloadModel(option)
        runCurrent()
        assertEquals(0, calls); assertEquals(0, activations)
        assertTrue(progress[option.id]?.done == true)
    }

    @Test fun knownCorruptExistingFileIsReplacedOnlyByVerifiedNewBytes() = runTest {
        val directory = temporary.newFolder()
        val target = File(directory, option.fileName).apply { writeBytes(old) }
        var calls = 0; var activations = 0
        val progress = mutableMapOf<String, ModelDownloader.DownloadProgress>()
        val dl = ModelDownloader(directory, dispatcher = StandardTestDispatcher(testScheduler),
            availableSpace = { Long.MAX_VALUE }, engine = { _, file, _, update ->
                calls++; file.writeBytes(good); update(4, 4)
            })
        coordinator(this, dl, progress, { activations++ }).downloadModel(option)
        runCurrent()
        assertEquals(1, calls); assertEquals(0, activations)
        assertArrayEquals(good, target.readBytes()); assertTrue(progress[option.id]?.done == true)
    }

    @Test fun supersededServiceRequestCannotCommitAfterVerificationSuspends() = runTest {
        val directory = temporary.newFolder()
        val target = File(directory, option.fileName)
        assertFalse(target.exists())
        val main = StandardTestDispatcher(testScheduler)
        val io = QueuedDispatcher()
        val ownedJob = Job(coroutineContext[Job])
        val scope = CoroutineScope(coroutineContext + main + ownedJob)
        val storage = mock(SecureStorageManager::class.java)
        `when`(storage.context).thenReturn(mock(Context::class.java))
        val progress = mutableMapOf<String, ModelDownloader.DownloadProgress>()
        val history = mutableListOf<ModelDownloader.DownloadProgress>()
        var records = 0; var integrityRecords = 0; var activations = 0; var starts = 0
        val status = mutableServiceStatus()
        val previousStatus = status.value
        val dl = ModelDownloader(directory, dispatcher = io, availableSpace = { Long.MAX_VALUE },
            engine = { _, _, _, _ -> error("The fake service owns this transfer") })
        try {
            status.value = DownloadService.Companion.Status()
            val coordinator = CompanionModelDownloads(scope, dl, storage,
                downloadServiceStarter = { _, _, fileName, _, _, _, _ ->
                    starts++
                    target.writeBytes(good)
                    status.value = DownloadService.Companion.Status(fileName, received = 4, total = 4,
                        requestId = 77, completed = true)
                },
                isImportRunning = { false }, readProgress = { progress[it] },
                setProgress = { id, value -> progress[id] = value; history += value },
                setError = { id, error -> progress[id] = ModelDownloader.DownloadProgress(error = error) },
                recordDownload = { records++ }, install = { activations++ }, loadNeedle = {}, refresh = {},
                recordIntegrity = { _, _ -> integrityRecords++ })
            coordinator.downloadModel(option)
            runCurrent()
            assertEquals("Initial missing-file check waits on the IO dispatcher", 1, io.pending)
            io.runNext()
            runCurrent()
            assertEquals(1, starts)
            advanceTimeBy(2000)
            runCurrent()
            assertEquals("The completion check must verify on IO", 1, io.pending)
            assertEquals(0, records); assertEquals(0, integrityRecords)

            // Verify request 77's correct bytes, then replace the request/file
            // before the suspended coordinator can resume on its main dispatcher.
            io.runNext()
            target.writeBytes(old)
            status.value = DownloadService.Companion.Status(option.fileName, active = true, requestId = 78)
            runCurrent()

            assertEquals(0, records); assertEquals(0, integrityRecords); assertEquals(0, activations)
            assertTrue("The stale receipt must become a changed-request error",
                progress[option.id]?.error?.contains("changed", ignoreCase = true) == true)
            assertTrue("No completed UI state may escape for request 77", history.none { it.done })
            assertArrayEquals(old, target.readBytes())
            assertEquals(78L, status.value.requestId)
        } finally {
            ownedJob.cancel()
            repeat(3) { io.drain(); runCurrent() }
            status.value = previousStatus
        }
    }

    @Test fun inProcessCompletionStaysPendingUntilIntegrityAndDownloadReceiptsCommit() = runTest {
        val directory = temporary.newFolder()
        val main = StandardTestDispatcher(testScheduler)
        val io = QueuedDispatcher()
        val ownedJob = Job(coroutineContext[Job])
        val scope = CoroutineScope(coroutineContext + main + ownedJob)
        val progress = mutableMapOf<String, ModelDownloader.DownloadProgress>()
        var engineReturned = false
        var integrityRecorded = false
        var downloadRecorded = false
        val dl = ModelDownloader(directory, dispatcher = io, availableSpace = { Long.MAX_VALUE },
            engine = { _, stage, _, update ->
                stage.writeBytes(good)
                update(4, 4)
                engineReturned = true
            })
        val coordinator = CompanionModelDownloads(scope, dl, null,
            isImportRunning = { false }, readProgress = { progress[it] },
            setProgress = { id, value ->
                if (value.done) assertTrue("Done is committed only after both receipts",
                    integrityRecorded && downloadRecorded)
                progress[id] = value
            },
            setError = { id, error -> progress[id] = ModelDownloader.DownloadProgress(error = error) },
            recordDownload = {
                assertTrue(integrityRecorded)
                assertFalse("Receipt work must still hold the transfer gate", progress[option.id]?.done == true)
                downloadRecorded = true
            }, install = { fail("Saving a model must not activate chat") }, loadNeedle = {}, refresh = {},
            recordIntegrity = { _, _ ->
                assertFalse("Integrity receipt work must still hold the transfer gate", progress[option.id]?.done == true)
                integrityRecorded = true
            })
        try {
            coordinator.downloadModel(option)
            runCurrent()
            io.runNext() // Absent existing file.
            runCurrent()
            assertEquals(1, io.pending)
            io.runNext() // The downloader emits its done callback before returning to main.
            assertTrue(engineReturned)
            assertFalse(integrityRecorded); assertFalse(downloadRecorded)
            assertFalse("The downloader callback alone must not release the gate", progress[option.id]?.done == true)
            runCurrent()
            assertTrue(integrityRecorded); assertTrue(downloadRecorded)
            assertTrue(progress[option.id]?.done == true)
            assertNull(progress[option.id]?.error)
        } finally {
            ownedJob.cancel()
            repeat(3) { io.drain(); runCurrent() }
        }
    }

    /** Explicit IO/main handoff, without real threads, sockets or virtual-time races. */
    private class QueuedDispatcher : CoroutineDispatcher() {
        private val queue = java.util.ArrayDeque<Runnable>()
        val pending: Int get() = queue.size
        override fun dispatch(context: CoroutineContext, block: Runnable) { queue.addLast(block) }
        fun runNext() { check(queue.isNotEmpty()) { "No queued IO work" }; queue.removeFirst().run() }
        fun drain() { while (queue.isNotEmpty()) queue.removeFirst().run() }
    }

    @Suppress("UNCHECKED_CAST")
    private fun mutableServiceStatus(): MutableStateFlow<DownloadService.Companion.Status> =
        DownloadService::class.java.getDeclaredField("mutableStatus").apply { isAccessible = true }.get(null)
            as MutableStateFlow<DownloadService.Companion.Status>

    private fun coordinator(scope: CoroutineScope, dl: ModelDownloader,
        progress: MutableMap<String, ModelDownloader.DownloadProgress>, activate: () -> Unit,
        record: () -> Unit = {}) = CompanionModelDownloads(scope, dl, null,
        isImportRunning = { false }, readProgress = { progress[it] },
        setProgress = { id, value -> progress[id] = value },
        setError = { id, error -> progress[id] = ModelDownloader.DownloadProgress(error = error) },
        recordDownload = { record() }, install = { activate() }, loadNeedle = {}, refresh = {})

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
}
