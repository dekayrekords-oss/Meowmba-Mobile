package com.example.meowmba

import androidx.room.Room
import android.content.pm.ApplicationInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.meowmba.core.agent.runtime.AgentTask
import com.example.meowmba.core.agent.runtime.RoomTaskJournal
import com.example.meowmba.core.agent.runtime.TaskStatus
import com.example.meowmba.core.database.MeowmbaDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

/** File-only persistence/serialization smoke for the minified release boundary. */
@RunWith(AndroidJUnit4::class)
class Cleanup215PersistenceDeviceTest {
    @Test
    fun roomSchema16InstantiatesAllDaosAndRetainsTaskResultContext() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val arguments = InstrumentationRegistry.getArguments()
        assertEquals(arguments.getString("expectedPackage") ?: BuildConfig.APPLICATION_ID, context.packageName)
        if (arguments.getString("requireRelease") == "true") {
            assertFalse(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        }
        val db = Room.inMemoryDatabaseBuilder(context, MeowmbaDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            assertEquals(16, db.openHelper.writableDatabase.version)
            // Resolve every DAO so shrinking cannot silently remove a schema entry point.
            arrayOf(
                db.companionTaskDao(), db.northStarDao(), db.flowDao(), db.lifeJournalDao(),
                db.messageDao(), db.memoryDao(), db.auditDao(), db.routineDao(), db.projectDao(),
                db.characterDao(), db.agenticGoalDao(), db.agenticEventDao(),
                db.connectionProfileDao(), db.capabilityDao(),
            ).also { assertEquals(14, it.size) }

            val input = AgentTask(
                id = "cleanup215-task", agentId = "research", toolId = "web.search",
                title = "Preserve result", args = java.util.Collections.singletonMap("query", "roundtrip"),
                status = TaskStatus.COMPLETED, result = "kept", projectId = 12,
                conversationId = 34,
            )
            val journal = RoomTaskJournal(db.companionTaskDao())
            journal.write(input)
            val entries = journal.read()
            assertEquals(1, entries.size)
            val saved = entries[0]
            assertEquals(input.id, saved.id)
            assertEquals(input.result, saved.result)
            assertEquals(input.projectId, saved.projectId)
            assertEquals(input.conversationId, saved.conversationId)
            assertTrue(saved.args.isEmpty()) // TaskHistory intentionally omits private arguments.
        } finally {
            db.close()
        }
    }

    @Test
    fun shrunkAppModelsKeepKotlinSerializationFields() {
        val input = AgentTask(
            id = "cleanup215-json", agentId = "main", toolId = "task.list",
            title = "JSON fields", status = TaskStatus.COMPLETED,
            result = "visible", projectId = 5, conversationId = 6,
        )
        val json = Json { encodeDefaults = true }
        val kotlinCopy = json.decodeFromString<AgentTask>(json.encodeToString(input))
        assertEquals(input.id, kotlinCopy.id)
        assertEquals(input.status, kotlinCopy.status)
        assertEquals(input.result, kotlinCopy.result)
        assertEquals(input.conversationId, kotlinCopy.conversationId)
    }
}
