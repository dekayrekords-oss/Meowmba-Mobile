package com.example.meowmba.core.backup

import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.InputStream

class ApkUpdateStagerTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun fullModelApkAboveOld512MiBLimitPassesSizeAndReservePreflight() {
        val actualQaApkBytes = 938_379_279L
        ApkUpdateStager().requireInstallSpace(
            actualQaApkBytes + ApkUpdateStager.STORAGE_RESERVE_BYTES, actualQaApkBytes)
        assertTrue(actualQaApkBytes > 512L * 1024 * 1024)
        assertTrue(actualQaApkBytes < ApkUpdateStager.MAX_APK_BYTES)
    }

    @Test fun expectedOversizeIsRejectedBeforeReadingSourceOrCreatingStaging() {
        val folder = temporary.newFolder()
        val input = object : InputStream() { override fun read(): Int = error("must not read") }
        expectRefusal { ApkUpdateStager(8, 4).copy(input, folder, 9, { 100 }) }
        assertTrue(folder.listFiles().orEmpty().isEmpty())
    }

    @Test fun declaredSizeCannotHideExtraStreamBytesAndExistingCandidateSurvives() {
        val folder = temporary.newFolder()
        val selected = folder.resolve("candidate.apk").apply { writeText("existing") }
        expectRefusal { ApkUpdateStager(20, 4).copy(ByteArrayInputStream(ByteArray(11)), folder, 10, { 100 }) }
        assertEquals("existing", selected.readText())
        assertEquals(listOf("candidate.apk"), folder.listFiles().orEmpty().map { it.name })
    }

    @Test fun truncatedDeclaredStreamIsRejectedAndPartialIsRemoved() {
        val folder = temporary.newFolder()
        expectRefusal { ApkUpdateStager(20, 4).copy(ByteArrayInputStream(ByteArray(9)), folder, 10, { 100 }) }
        assertTrue(folder.listFiles().orEmpty().isEmpty())
    }

    @Test fun unknownLengthStreamStillHasAnEnforcedCeiling() {
        val folder = temporary.newFolder()
        expectRefusal { ApkUpdateStager(8, 4).copy(ByteArrayInputStream(ByteArray(9)), folder, null, { 100 }) }
        assertTrue(folder.listFiles().orEmpty().isEmpty())
    }

    @Test fun storagePreflightRefusesBeforeReadingTheSource() {
        val folder = temporary.newFolder()
        val input = object : InputStream() { override fun read(): Int = error("must not read") }
        expectRefusal { ApkUpdateStager(20, 4).copy(input, folder, 10, { 13 }) }
        assertTrue(folder.listFiles().orEmpty().isEmpty())
    }

    @Test fun storageLostDuringCopyCannotConsumeTheReserve() {
        val folder = temporary.newFolder()
        var checks = 0
        expectRefusal { ApkUpdateStager(20, 4).copy(ByteArrayInputStream(ByteArray(10)), folder, 10,
            usableBytes = { if (++checks == 1) 100 else 13 }) }
        assertTrue(folder.listFiles().orEmpty().isEmpty())
    }

    @Test fun cancellationAfterAChunkCleansOnlyTheNewPartial() {
        val folder = temporary.newFolder()
        val selected = folder.resolve("candidate.apk").apply { writeText("existing") }
        var reads = 0
        val input = object : InputStream() {
            override fun read(): Int = error("bulk read only")
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                reads++
                buffer[offset] = 1
                return 1
            }
        }
        try {
            ApkUpdateStager(20, 4).copy(input, folder, null, { 100 }) {
                if (reads > 0) throw CancellationException("synthetic cancel")
            }
            fail("Expected cancellation")
        } catch (_: CancellationException) { }
        assertEquals(1, reads)
        assertEquals("existing", selected.readText())
        assertEquals(listOf("candidate.apk"), folder.listFiles().orEmpty().map { it.name })
    }

    @Test fun successfulCopyRemainsUnpublishedUntilValidation() {
        val folder = temporary.newFolder()
        val selected = folder.resolve("candidate.apk").apply { writeText("existing") }
        val pending = ApkUpdateStager(20, 4).copy(ByteArrayInputStream(byteArrayOf(1, 2, 3)), folder, 3, { 100 })
        assertNotEquals(selected, pending)
        assertArrayEquals(byteArrayOf(1, 2, 3), pending.readBytes())
        assertEquals("existing", selected.readText())
        assertTrue(pending.name.endsWith(".apk"))
    }

    @Test fun installPreflightReservesSpaceForInstallerCopy() {
        val stager = ApkUpdateStager(20, 4)
        expectRefusal { stager.requireInstallSpace(13, 10) }
        stager.requireInstallSpace(14, 10)
    }

    private fun expectRefusal(block: () -> Unit) {
        try { block(); fail("Expected bounded staging refusal") }
        catch (_: IllegalArgumentException) { }
    }
}
