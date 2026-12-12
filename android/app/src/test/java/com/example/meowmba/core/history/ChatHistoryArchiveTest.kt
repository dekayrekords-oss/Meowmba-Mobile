package com.example.meowmba.core.history

import android.net.Uri
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatHistoryArchiveTest {
    private val app = RuntimeEnvironment.getApplication()
    private val databaseName = "chatgpt-history-test.db"
    private var database = ChatHistoryDatabase.open(app, databaseName)
    private var archive = ChatHistoryArchive(app, database)
    private val json = requireNotNull(javaClass.getResource("/chatgpt-history/conversations.json")).readText()

    @After
    fun close() {
        database.close()
        val databasePath = File(app.noBackupFilesDir, databaseName)
        app.deleteDatabase(databasePath.path)
    }

    @Test
    fun importsSelectedTranscriptAndSearchesItAfterReopeningTheLocalDatabase() = runBlocking {
        assertEquals(HistoryImportResult(1, 0, 0, 0), archive.importChatGpt(file(json)))
        assertTrue(File(app.noBackupFilesDir, databaseName).isFile)
        assertFalse(databaseName in app.databaseList())
        database.close()
        database = ChatHistoryDatabase.open(app, databaseName)
        archive = ChatHistoryArchive(app, database)

        val chat = archive.observeSearch("RETURN WINDOW", 50).first().single()
        assertEquals("qa-refund", chat.id)
        assertEquals("Refund packing checklist", chat.title)
        assertEquals(1764788400125L, chat.createdAt)
        assertEquals(1764788490000L, chat.updatedAt)
        assertEquals(2, chat.messageCount)
        assertEquals(chat, archive.observeSearch("Packing", 50).first().single())
        val messages = archive.messages(chat.id)
        assertEquals(listOf("user", "assistant"), messages.map { it.role })
        assertEquals(listOf(1764788401125L, 1764788488500L), messages.map { it.sentAt })
        assertEquals("Keep the original receipt.\nThe return window is 30 days.", messages.last().text)
        for (term in listOf("obsolete answer", "system fixture", "analysis fixture", "tool call", "hidden setup", "file-service", "%")) {
            assertTrue(archive.observeSearch(term, 50).first().isEmpty())
        }
    }

    @Test
    fun splitZipIgnoresOtherDataAndReimportKeepsOneChatPerId() = runBlocking {
        val otherChat = json.replace("qa-refund", "qa-different").replace("Refund packing checklist", "Travel receipts")
        val export = zip(
            "export/conversations-001.json" to json,
            "conversations_002.json" to otherChat,
            "chat.html" to "private account data",
            "user.json" to "unparseable non-chat data",
            "photos/data.bin" to "sample image",
        )
        assertEquals(HistoryImportResult(2, 0, 0, 0), archive.importChatGpt(export))
        assertEquals(HistoryImportResult(0, 0, 2, 0), archive.importChatGpt(export))
        val updated = json.replace("1764788490", "1764788510").replace("30 days", "45 days")
        assertEquals(HistoryImportResult(0, 1, 0, 0), archive.importChatGpt(file(updated)))
        assertEquals(HistoryImportResult(0, 0, 1, 0), archive.importChatGpt(file(json)))
        assertEquals(2, archive.observeSearch("", 50).first().size)
        assertTrue(archive.messages("qa-refund").last().text.endsWith("45 days."))
        assertTrue(archive.observeSearch("account data", 50).first().isEmpty())
        assertTrue(File(app.cacheDir, "chatgpt-history-import").listFiles().orEmpty().isEmpty())
    }

    @Test
    fun malformedSecondShardRollsBackEverythingFromThatImport() = runBlocking {
        archive.importChatGpt(file(json))
        val changed = json.replace("1764788490", "1764788510").replace("30 days", "45 days")
        val export = zip("conversations-001.json" to changed, "conversations-002.json" to "[{invalid")
        assertTrue(runCatching { archive.importChatGpt(export) }.isFailure)
        assertEquals(1764788490000L, archive.observeSearch("", 50).first().single().updatedAt)
        assertTrue(archive.messages("qa-refund").last().text.endsWith("30 days."))
        assertTrue(File(app.cacheDir, "chatgpt-history-import").listFiles().orEmpty().isEmpty())
    }

    @Test
    fun removingAnImportedChatLeavesItsSourceFileAlone() = runBlocking {
        val original = file(json)
        archive.importChatGpt(original)
        archive.delete("qa-refund")
        assertTrue(archive.observeSearch("", 50).first().isEmpty())
        assertTrue(archive.messages("qa-refund").isEmpty())
        assertEquals(json, File(requireNotNull(original.path)).readText())
    }

    private fun file(contents: String) = Uri.fromFile(
        File.createTempFile("synthetic-conversations-", ".json", app.cacheDir).apply { writeText(contents) },
    )

    private fun zip(vararg entries: Pair<String, String>): Uri {
        val file = File.createTempFile("synthetic-export-", ".zip", app.cacheDir)
        ZipOutputStream(file.outputStream().buffered()).use { output ->
            for ((name, content) in entries) {
                output.putNextEntry(ZipEntry(name))
                output.write(content.toByteArray())
                output.closeEntry()
            }
        }
        return Uri.fromFile(file)
    }
}
