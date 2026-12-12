package com.example.meowmba.core.agent.bundles

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Tiny fixtures exercise the same complete-bundle policy as multi-GiB models. */
class Lfm3BundleStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    private data class Fixture(val spec: Lfm3BundleSpec, val bytes: Map<String, ByteArray>)

    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun fixture(revision: Char = '1', model: String = "model bytes", projector: Boolean = false): Fixture {
        val payloads = linkedMapOf("model.gguf" to model.toByteArray(), "LICENSE" to "fixture license".toByteArray())
        if (projector) payloads["mmproj.gguf"] = "fixture projector".toByteArray()
        val files = payloads.map { (name, bytes) ->
            Lfm3BundleFile(name, bytes.size.toLong(), hash(bytes), when (name) {
                "LICENSE" -> Lfm3FileRole.LICENSE
                "mmproj.gguf" -> Lfm3FileRole.PROJECTOR
                else -> Lfm3FileRole.MODEL
            })
        }
        return Fixture(Lfm3BundleRegistry.TEXT.copy(id = "lfm3-test", revision = revision.toString().repeat(40),
            files = files), payloads)
    }

    private fun Fixture.source(file: Lfm3BundleFile): InputStream = ByteArrayInputStream(bytes.getValue(file.name))

    private fun filesUnder(root: File): Map<String, List<Byte>> = root.walkTopDown().filter(File::isFile)
        .associate { it.relativeTo(root).path to it.readBytes().toList() }

    private fun store(root: File) = Lfm3BundleStore(root, availableBytes = { Long.MAX_VALUE })

    @Test fun completeSetIsVerifiedAndAnAlreadyVerifiedInstallDoesNotOpenASource() = runTest {
        val root = temporary.newFolder()
        val fixture = fixture(projector = true)
        val store = store(root)
        val installed = store.install(fixture.spec, source = { file -> fixture.source(file) })
        assertEquals(store.directoryFor(fixture.spec), installed.modelFile.parentFile)
        assertEquals(store.modelFileFor(fixture.spec), installed.modelFile)
        fixture.bytes.forEach { (name, bytes) -> assertArrayEquals(bytes, installed.file(name).readBytes()) }
        assertNotNull(store.verified(fixture.spec))
        val before = filesUnder(root)
        store.install(fixture.spec, source = { error("Verified install must not open a source") })
        assertEquals(before, filesUnder(root))
    }

    @Test fun badHashTruncationAndOversizedStreamsNeverPublishABundle() = runTest {
        val fixture = fixture(model = "usable")
        for (bad in listOf("broken", "tiny", "too many model bytes")) {
            val root = temporary.newFolder()
            val store = store(root)
            assertTrue(runCatching {
                store.install(fixture.spec, source = { file ->
                    if (file.role == Lfm3FileRole.MODEL) ByteArrayInputStream(bad.toByteArray()) else fixture.source(file)
                })
            }.isFailure)
            assertNull(store.verified(fixture.spec))
            assertEquals("Failed installs must not leak partial or marker files", emptyMap<String, List<Byte>>(), filesUnder(root))
        }
    }

    @Test fun missingCompanionAndSameSizePostInstallCorruptionCannotBypassVerification() = runTest {
        val root = temporary.newFolder()
        val fixture = fixture(model = "usable", projector = true)
        val store = store(root)
        var installed = store.install(fixture.spec, source = { file -> fixture.source(file) })
        assertTrue(installed.file("mmproj.gguf").delete())
        assertNull(store.verified(fixture.spec))
        installed = store.install(fixture.spec, source = { file -> fixture.source(file) })
        installed.modelFile.writeText("broken") // Equal length; existence/size are insufficient.
        assertNull(store.verified(fixture.spec))
        installed = store.install(fixture.spec, source = { file -> fixture.source(file) })
        assertArrayEquals(fixture.bytes.getValue("model.gguf"), installed.modelFile.readBytes())
        assertNotNull(store.verified(fixture.spec))
    }

    @Test fun anIncompleteDirectoryCannotBeExposedAsInstalled() = runTest {
        val fixture = fixture(projector = true)
        val root = temporary.newFolder()
        val store = store(root)
        val directory = store.directoryFor(fixture.spec).apply { mkdirs() }
        File(directory, "model.gguf").writeBytes(fixture.bytes.getValue("model.gguf"))
        File(directory, "complete").writeText("not an authoritative verification record")
        assertNull(store.verified(fixture.spec))
    }

    @Test fun failedNewRevisionAndSuccessfulRetryPreserveThePriorCompleteRevision() = runTest {
        val root = temporary.newFolder()
        val first = fixture(revision = '1', model = "first model")
        val next = fixture(revision = '2', model = "second model")
        val store = store(root)
        val old = store.install(first.spec, source = { file -> first.source(file) })
        val before = filesUnder(root)
        assertTrue(runCatching {
            store.install(next.spec, source = { file ->
                if (file.role == Lfm3FileRole.LICENSE) error("Interrupted after weights") else next.source(file)
            })
        }.isFailure)
        assertEquals(before, filesUnder(root))
        assertArrayEquals(first.bytes.getValue("model.gguf"), old.modelFile.readBytes())
        val installed = store.install(next.spec, source = { file -> next.source(file) })
        assertNotEquals(old.modelFile, installed.modelFile)
        assertArrayEquals(next.bytes.getValue("model.gguf"), installed.modelFile.readBytes())
        assertNotNull(store.verified(first.spec))
        assertNotNull(store.verified(next.spec))
    }

    @Test fun insufficientStagingSpaceFailsBeforeOpeningAnySource() = runTest {
        val fixture = fixture(projector = true)
        val root = temporary.newFolder()
        val reserve = 512L * 1024 * 1024
        val total = fixture.spec.files.sumOf { it.bytes }
        val store = Lfm3BundleStore(root, reserveBytes = reserve, availableBytes = { reserve + total - 1 })
        val opens = AtomicInteger()
        assertTrue(runCatching { store.install(fixture.spec, source = { file -> opens.incrementAndGet(); fixture.source(file) }) }.isFailure)
        assertEquals(0, opens.get())
        assertEquals(emptyMap<String, List<Byte>>(), filesUnder(root))
    }

    @Test fun storageLossDuringTransferPreservesTheOldRevisionAndAllowsRetry() = runTest {
        val first = fixture(revision = '1')
        val next = fixture(revision = '2')
        val root = temporary.newFolder()
        val reserve = 512L * 1024 * 1024
        val free = AtomicLong(Long.MAX_VALUE)
        val store = Lfm3BundleStore(root, reserveBytes = reserve, availableBytes = free::get)
        store.install(first.spec, source = { file -> first.source(file) })
        val before = filesUnder(root)
        assertTrue(runCatching {
            store.install(next.spec, source = { file -> next.source(file) }, onProgress = {
                free.set(reserve - 1)
            })
        }.isFailure)
        assertEquals(before, filesUnder(root))
        assertNotNull(store.verified(first.spec))
        assertNull(store.verified(next.spec))
        free.set(Long.MAX_VALUE)
        store.install(next.spec, source = { file -> next.source(file) })
        assertNotNull(store.verified(next.spec))
    }

    @Test fun cancellationClosesBlockedInputRemovesStagingAndAllowsRetry() = runBlocking {
        val root = temporary.newFolder()
        val first = fixture(revision = '1')
        val next = fixture(revision = '2')
        val store = store(root)
        store.install(first.spec, source = { file -> first.source(file) })
        val before = filesUnder(root)
        val stream = UntilClosedInputStream()
        val request = launch(Dispatchers.Default) {
            store.install(next.spec, source = { file -> if (file.role == Lfm3FileRole.MODEL) stream else next.source(file) })
        }
        try {
            assertTrue("Fixture read did not begin", stream.readEntered.await(5, TimeUnit.SECONDS))
            request.cancel()
            withTimeout(5_000) { request.join() }
            assertTrue(stream.closed.get())
            assertTrue(request.isCancelled)
            assertEquals(before, filesUnder(root))
            assertNotNull(store.verified(first.spec))
            assertNull(store.verified(next.spec))
            store.install(next.spec, source = { file -> next.source(file) })
            assertNotNull(store.verified(next.spec))
        } finally {
            stream.close()
            request.cancel()
            withTimeout(5_000) { request.join() }
        }
    }

    @Test fun corruptSymlinkRepairCannotDeleteAnUnrelatedFile() = runTest {
        val fixture = fixture()
        val root = temporary.newFolder()
        val store = store(root)
        val installed = store.install(fixture.spec, source = { file -> fixture.source(file) })
        val unrelated = temporary.newFile().apply { writeText("must be preserved") }
        assertTrue(installed.modelFile.delete())
        Files.createSymbolicLink(installed.modelFile.toPath(), unrelated.toPath())
        assertNull(store.verified(fixture.spec))
        val repaired = store.install(fixture.spec, source = { file -> fixture.source(file) })
        assertArrayEquals(fixture.bytes.getValue("model.gguf"), repaired.modelFile.readBytes())
        assertEquals("must be preserved", unrelated.readText())
        assertNotNull(store.verified(fixture.spec))
    }

    @Test fun concurrentStoresSerializeTheSameBundleWithoutPublishingHalfASet() = runBlocking {
        val root = temporary.newFolder()
        val fixture = fixture(projector = true)
        val firstRead = CountDownLatch(1)
        val allowRead = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val secondSourceOpened = CountDownLatch(1)
        val opens = AtomicInteger()
        val firstStore = store(root)
        val secondStore = store(root)
        val first = async(Dispatchers.Default) {
            firstStore.install(fixture.spec, source = { file ->
                opens.incrementAndGet()
                if (file.role != Lfm3FileRole.MODEL) fixture.source(file) else object : ByteArrayInputStream(fixture.bytes.getValue(file.name)) {
                    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                        firstRead.countDown()
                        check(allowRead.await(5, TimeUnit.SECONDS)) { "Fixture stream was not released" }
                        return super.read(bytes, offset, length)
                    }
                }
            })
        }
        try {
            assertTrue(firstRead.await(5, TimeUnit.SECONDS))
            assertFalse(firstStore.directoryFor(fixture.spec).exists())
            val second = async(Dispatchers.Default) {
                secondStarted.countDown()
                secondStore.install(fixture.spec, source = { file ->
                    secondSourceOpened.countDown()
                    opens.incrementAndGet()
                    fixture.source(file)
                })
            }
            assertTrue(secondStarted.await(5, TimeUnit.SECONDS))
            assertFalse("A second store must not start a competing copy", secondSourceOpened.await(50, TimeUnit.MILLISECONDS))
            allowRead.countDown()
            val firstResult = withTimeout(5_000) { first.await() }
            val secondResult = withTimeout(5_000) { second.await() }
            assertEquals(firstResult.directory, secondResult.directory)
            assertEquals(fixture.spec.files.size, opens.get())
            assertNotNull(firstStore.verified(fixture.spec))
        } finally {
            allowRead.countDown()
            first.cancel()
        }
    }

    private class UntilClosedInputStream : InputStream() {
        val readEntered = CountDownLatch(1)
        val closed = AtomicBoolean(false)
        private val closeSignal = CountDownLatch(1)
        override fun read(): Int {
            readEntered.countDown()
            check(closeSignal.await(5, TimeUnit.SECONDS)) { "Cancellation did not close its active input" }
            return -1
        }
        override fun close() { closed.set(true); closeSignal.countDown() }
    }
}
