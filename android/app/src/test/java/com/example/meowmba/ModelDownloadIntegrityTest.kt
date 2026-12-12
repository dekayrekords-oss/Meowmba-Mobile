package com.example.meowmba

import com.example.meowmba.core.agent.ModelDownloader
import com.example.meowmba.core.agent.ModelCatalog
import com.example.meowmba.core.agent.ModelTransferConstraints
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

class ModelDownloadIntegrityTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    @Test fun matchingSizeAndShaAreVerifiedBeforeAtomicReplacement() = runTest {
        val folder = temporary.newFolder()
        val installed = File(folder, "model.task").apply { writeText("old") }
        val bytes = "new model".toByteArray()
        val downloader = ModelDownloader(folder, engine = { _, stage, _, _ -> stage.writeBytes(bytes) })
        val result = downloader.download("https://example.com/model.task", installed.name,
            ModelTransferConstraints(bytes.size.toLong(), hash(bytes).uppercase())) {}
        assertArrayEquals(bytes, result.readBytes())
        assertEquals(listOf("model.task"), folder.list()!!.toList())
    }

    @Test fun mismatchAndTruncationPreserveUsableModelAndAllowRetry() = runTest {
        val folder = temporary.newFolder()
        val installed = File(folder, "model.task").apply { writeText("usable") }
        var bytes = "bad".toByteArray()
        val wanted = "correct".toByteArray()
        val downloader = ModelDownloader(folder, engine = { _, stage, _, _ -> stage.writeBytes(bytes) })
        for (limits in listOf(ModelTransferConstraints(expectedSha256 = hash(wanted)),
            ModelTransferConstraints(expectedBytes = wanted.size.toLong()))) {
            assertTrue(runCatching { downloader.download("https://example.com/model.task", installed.name, limits) {} }.isFailure)
            assertEquals("usable", installed.readText())
            assertFalse(File(folder, "model.task.part").exists())
        }
        bytes = wanted
        downloader.download("https://example.com/model.task", installed.name,
            ModelTransferConstraints(wanted.size.toLong(), hash(wanted))) {}
        assertArrayEquals(wanted, installed.readBytes())
    }

    @Test fun lowStorageFailsBeforeTheEngineOrExistingFileIsTouched() = runTest {
        val folder = temporary.newFolder()
        val installed = File(folder, "model.task").apply { writeText("usable") }
        var calls = 0
        val downloader = ModelDownloader(folder, engine = { _, _, _, _ -> calls++ },
            availableSpace = { ModelTransferConstraints.STORAGE_RESERVE_BYTES + 4 })
        assertTrue(runCatching { downloader.download("https://example.com/model.task", installed.name,
            ModelTransferConstraints(expectedBytes = 5)) {} }.isFailure)
        assertEquals(0, calls)
        assertEquals("usable", installed.readText())
    }

    @Test fun chunkedAndMisadvertisedStreamsCannotExceedTheirBounds() = runTest {
        for (headers in listOf(headersOf(), headersOf(HttpHeaders.ContentLength, "3"))) {
            val engine = MockEngine { respond("0123456789", HttpStatusCode.OK, headers) }
            val client = HttpClient(engine) { followRedirects = false }
            val stage = temporary.newFile()
            try {
                assertTrue(runCatching {
                    ModelDownloader.downloadWithClient(client, "https://example.com/model.task", stage, null,
                        ModelTransferConstraints(maximumBytes = 8, reserveBytes = 0), { Long.MAX_VALUE }) { _, _ -> }
                }.isFailure)
                assertTrue("Reject a chunk before writing beyond its bound", stage.length() <= 8)
            } finally { client.close() }
        }
    }

    @Test fun advertisedSizeMismatchIsRejectedBeforeOpeningTheStagingFile() = runTest {
        val client = HttpClient(MockEngine { respond("abc", HttpStatusCode.OK, headersOf(HttpHeaders.ContentLength, "3")) }) {
            followRedirects = false
        }
        val stage = temporary.newFile().apply { writeText("stage unchanged") }
        try {
            assertTrue(runCatching {
                ModelDownloader.downloadWithClient(client, "https://example.com/model.task", stage, null,
                    ModelTransferConstraints(expectedBytes = 4), { Long.MAX_VALUE }) { _, _ -> }
            }.isFailure)
            assertEquals("stage unchanged", stage.readText())
        } finally { client.close() }
    }

    @Test fun invalidIntegrityMetadataCannotCreateARequest() {
        assertTrue(runCatching { ModelTransferConstraints(expectedBytes = 0) }.isFailure)
        assertTrue(runCatching { ModelTransferConstraints(expectedSha256 = "unverified") }.isFailure)
        assertTrue(runCatching { ModelTransferConstraints(maximumBytes = ModelTransferConstraints.MAX_MODEL_BYTES + 1) }.isFailure)
    }

    @Test fun existingSameSizeFileCannotBypassAnAuthoritativeHash() = runTest {
        val folder = temporary.newFolder()
        val option = ModelCatalog.options.first().copy(fileName = "model.task", expectedBytes = 3,
            expectedSha256 = hash("yes".toByteArray()))
        val file = File(folder, option.fileName).apply { writeText("bad") }
        val downloader = ModelDownloader(folder)
        assertNotNull("Presence alone is not an integrity verdict", downloader.installedFile(option))
        assertTrue(runCatching { downloader.verifyInstalled(option) }.isFailure)
        assertEquals("bad", file.readText())
        file.writeText("yes")
        assertEquals(file, downloader.verifyInstalled(option))
    }
}
