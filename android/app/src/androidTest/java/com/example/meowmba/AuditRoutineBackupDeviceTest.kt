package com.example.meowmba

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.meowmba.core.backup.UserDataBackupStore
import com.example.meowmba.core.database.MeowmbaDatabase
import com.example.meowmba.core.database.RoutineEntity
import com.example.meowmba.core.routines.RoutineAlarmDelivery
import com.example.meowmba.core.routines.RoutineScheduleValidation
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.util.UUID

/**
 * Production policy and logical-backup checks on Android, using synthetic data only.
 * Room databases are independent :memory: instances, never the app singleton.
 * The backup Context has no base Context, so it cannot fall through to the QA
 * app's preferences, files or databases. Its preferences and private settings
 * are in memory; its files live under one newly created UUID cache subtree.
 *
 * Delivery callbacks record events instead of scheduling alarms or opening an
 * Activity. These tests do not establish actual alarm/notification/installer UI
 * behavior, legacy on-disk Room migration, or encrypted archive authentication.
 * Runner/Application/provider startup is outside these test bodies: review that
 * boundary before execution if process-wide no-QA-state access is required.
 */
@RunWith(AndroidJUnit4::class)
class AuditRoutineBackupDeviceTest {
    private lateinit var qaContext: Context
    private lateinit var folder: File
    private lateinit var fixtureParent: File
    private val rooms = mutableListOf<MeowmbaDatabase>()
    private val enabled = RoutineEntity(id = 7, name = "Synthetic audit routine", timeOfDay = "08:00")

    @Before fun requireDedicatedQaAndCreateOnlyNewFixture() {
        qaContext = Qa229DeviceGuard.requireTarget()
        fixtureParent = qaContext.cacheDir.canonicalFile
        val candidate = File(fixtureParent, "qa229-audit-routine-backup-${UUID.randomUUID()}")
        check(candidate.parentFile == fixtureParent && !candidate.exists())
        check(candidate.mkdir())
        folder = candidate.canonicalFile
        check(folder.parentFile == fixtureParent && !Files.isSymbolicLink(folder.toPath()))
    }

    @After fun closeInMemoryDatabasesAndRemoveOnlyThisFixture() {
        var failure: Throwable? = null
        fun retain(error: Throwable) {
            val prior = failure
            if (prior == null) failure = error else prior.addSuppressed(error)
        }
        rooms.asReversed().forEach { room ->
            try { room.close() } catch (error: Throwable) { retain(error) }
        }
        rooms.clear()
        try {
            if (::folder.isInitialized) {
                check(folder.parentFile == fixtureParent)
                check(folder.name.startsWith("qa229-audit-routine-backup-"))
                check(folder.canonicalFile == folder && !Files.isSymbolicLink(folder.toPath()))
                folder.walkTopDown().forEach { check(!Files.isSymbolicLink(it.toPath())) }
                check(folder.deleteRecursively())
            }
        } catch (error: Throwable) { retain(error) }
        failure?.let { throw it }
    }

    @Test fun strictSharedValidatorPreservesUnscheduledToolsAndRejectsUnsafeSchedules() {
        Qa229DeviceGuard.requireTarget()
        for (time in listOf("00:00", "08:05", "23:59")) {
            assertTrue(time, RoutineScheduleValidation.isValidTime(time))
            assertNull(RoutineScheduleValidation.validationError(time, null))
        }
        for (time in listOf("", "8:05", "08:5", "24:00", "23:60", "08:00 ", "٠٨:٠٠")) {
            assertFalse(time, RoutineScheduleValidation.isValidTime(time))
            assertNotNull(RoutineScheduleValidation.validationError(time, null))
        }
        assertNull(RoutineScheduleValidation.validationError(null, null))
        assertNull(RoutineScheduleValidation.validationError(null, 1))
        assertFalse(RoutineScheduleValidation.hasSchedule(enabled.copy(timeOfDay = null)))
        assertNotNull(RoutineScheduleValidation.validationError("08:00", 5))
        assertNotNull(RoutineScheduleValidation.validationError(null, 0))
        assertNotNull(RoutineScheduleValidation.validationError(null, -1))
        assertNotNull(RoutineScheduleValidation.validationError(enabled.copy(lastRunAt = -1)))
    }

    @Test fun queuedDisabledMissingInvalidAndUnscheduledRoutinesCancelWithoutLaunching() = runBlocking {
        Qa229DeviceGuard.requireTarget()
        val cases = listOf(
            enabled.copy(enabled = false) to RoutineAlarmDelivery.Outcome.DISABLED_OR_MISSING,
            null to RoutineAlarmDelivery.Outcome.DISABLED_OR_MISSING,
            enabled.copy(timeOfDay = "99:99") to RoutineAlarmDelivery.Outcome.INVALID_SCHEDULE,
            enabled.copy(timeOfDay = null) to RoutineAlarmDelivery.Outcome.UNSCHEDULED,
        )
        for ((routine, expected) in cases) {
            val events = mutableListOf<String>()
            val actual = RoutineAlarmDelivery.deliver(7, { routine },
                { events += "rearm" }, { events += "cancel:$it" }, { events += "launch" })
            assertEquals(expected, actual)
            assertEquals(listOf("cancel:7"), events)
        }
    }

    @Test fun disableCommittedDuringRearmCancelsBeforeLaunch() = runBlocking {
        Qa229DeviceGuard.requireTarget()
        val events = mutableListOf<String>()
        var current = enabled
        val actual = RoutineAlarmDelivery.deliver(7, { current },
            { events += "rearm:7"; current = current.copy(enabled = false) },
            { events += "cancel:$it" }, { events += "launch:$it" })
        assertEquals(RoutineAlarmDelivery.Outcome.DISABLED_OR_MISSING, actual)
        assertEquals(listOf("rearm:7", "cancel:7"), events)
    }

    @Test fun validDeliveryRearmsBeforeExactlyOneSyntheticLaunch() = runBlocking {
        Qa229DeviceGuard.requireTarget()
        val events = mutableListOf<String>()
        val actual = RoutineAlarmDelivery.deliver(7, { enabled },
            { events += "rearm:${it.id}" }, { events += "cancel:$it" }, { events += "launch:$it" })
        assertEquals(RoutineAlarmDelivery.Outcome.DELIVERED, actual)
        assertEquals(listOf("rearm:7", "launch:7"), events)
    }

    @Test fun schema15And16FixturesRestoreAdditivelyAndPreserveTargetCapabilityState() {
        Qa229DeviceGuard.requireTarget()
        for (sourceVersion in listOf(15, 16)) {
            val source = newBackupFixture("source-$sourceVersion")
            if (sourceVersion == 15) {
                // The reviewed 15→16 migration only adds these two tables/index.
                // This is an actual schema16 in-memory DB minus those additions;
                // it is not a claim to open or migrate a historical device DB.
                source.db.execSQL("DROP TABLE capability_receipts")
                source.db.execSQL("DROP TABLE capability_grants")
                source.db.version = 15
            }
            seedPortableFixture(source)
            val archive = newSnapshotFolder("snapshot-$sourceVersion")
            source.store.snapshot(archive)

            val target = newBackupFixture("target-$sourceVersion")
            seedTargetOnlyCapabilityState(target.db)
            assertTrue(target.context.getSharedPreferences("meow_flow", 0).edit()
                .putString("target_only", "preserved").commit())
            val keep = File(target.context.filesDir, "workspace/target-only.txt").apply {
                check(parentFile!!.mkdirs()); writeText("target fixture stays")
            }
            val result = target.store.restore(archive)

            assertTrue(result.complete)
            assertTrue(result.conflicts.isEmpty())
            assertEquals("synthetic backup message", stringQuery(target.db, "SELECT content FROM messages WHERE id=1"))
            target.db.query("SELECT timeOfDay, intervalMinutes FROM routines WHERE id=7").use {
                assertTrue(it.moveToFirst()); assertTrue(it.isNull(0)); assertTrue(it.isNull(1))
            }
            assertEquals("target subject", stringQuery(target.db, "SELECT subject FROM capability_grants WHERE grantId='keep'"))
            assertEquals("target request", stringQuery(target.db, "SELECT requestId FROM capability_receipts WHERE receiptId='receipt'"))
            assertEquals(1, count(target.db, "capability_grants"))
            assertEquals(1, count(target.db, "capability_receipts"))
            assertEquals("source fixture setting", target.context.getSharedPreferences("meow_flow", 0).getString("fixture_restore", null))
            assertEquals("preserved", target.context.getSharedPreferences("meow_flow", 0).getString("target_only", null))
            assertEquals("source fixture file", File(target.context.filesDir, "workspace/source.txt").readText())
            assertEquals("target fixture stays", keep.readText())
            val retry = target.store.restore(archive)
            assertTrue(retry.complete); assertEquals(0, retry.restored); assertTrue(retry.unchanged > 0)
        }
        println("QA_AUDIT_BACKUP_ADDITIVE_SCHEMAS=15,16->16; all data synthetic; DB=:memory:")
    }

    @Test fun malformedRestoredRoutinesRejectAllDatabasePreferenceAndFileAdditions() {
        Qa229DeviceGuard.requireTarget()
        val source = newBackupFixture("invalid-source")
        seedPortableFixture(source)
        val archive = newSnapshotFolder("invalid-snapshot")
        source.store.snapshot(archive)
        val original = File(archive, "user-data.json").readText()
        val target = newBackupFixture("invalid-target")
        val cases = listOf(
            Triple("25:61", null, 0L), Triple("8:05", null, 0L),
            Triple(null, 0L, 0L), Triple("08:00", 2L, 0L), Triple("08:00", null, -1L),
        )
        for ((time, interval, lastRun) in cases) {
            val json = JSONObject(original)
            val routines = table(json, "routines")
            replaceCell(routines, "timeOfDay", time)
            replaceCell(routines, "intervalMinutes", interval)
            replaceCell(routines, "lastRunAt", lastRun)
            File(archive, "user-data.json").writeText(json.toString())
            expectInvalidRestore { target.store.restore(archive) }
            assertNoPortableAdditions(target)
        }
        println("QA_AUDIT_BACKUP_INVALID_ROUTINES_REJECTED=${cases.size}; additions=0")
    }

    @Test fun futureSchemaAndChangedSqlSignatureRemainRejectedBeforeAnyAdditions() {
        Qa229DeviceGuard.requireTarget()
        val source = newBackupFixture("schema-source")
        seedPortableFixture(source)
        val archive = newSnapshotFolder("schema-snapshot")
        source.store.snapshot(archive)
        val original = File(archive, "user-data.json").readText()
        val target = newBackupFixture("schema-target")

        File(archive, "user-data.json").writeText(JSONObject(original).put("databaseVersion", 17).toString())
        expectInvalidRestore { target.store.restore(archive) }
        assertNoPortableAdditions(target)

        val changedSchema = JSONObject(original)
        table(changedSchema, "messages").put("schema", "synthetic incompatible SQL signature")
        File(archive, "user-data.json").writeText(changedSchema.toString())
        expectInvalidRestore { target.store.restore(archive) }
        assertNoPortableAdditions(target)
        println("QA_AUDIT_BACKUP_UNSAFE_SCHEMA_REJECTED=future17,changed-signature; additions=0")
    }

    private class BackupFixture(val context: ScopedBackupContext, val db: SupportSQLiteDatabase) {
        private val privateSettings = mutableMapOf<String, Any?>()
        val store = UserDataBackupStore(context, { db }, { privateSettings.toMap() }) { privateSettings.putAll(it) }
    }

    private fun newBackupFixture(name: String): BackupFixture {
        val root = File(folder, name)
        check(root.mkdir())
        val context = ScopedBackupContext(root)
        val room = Room.inMemoryDatabaseBuilder(qaContext, MeowmbaDatabase::class.java)
            .allowMainThreadQueries().build()
        rooms += room
        val db = room.openHelper.writableDatabase
        check(db.path == ":memory:") { "Refusing a non-memory fixture database" }
        check(db.version == 16)
        return BackupFixture(context, db)
    }

    private fun newSnapshotFolder(name: String) = File(folder, name).also { check(it.mkdir()) }

    private fun seedPortableFixture(fixture: BackupFixture) {
        fixture.db.execSQL("INSERT INTO messages (id,role,content,timestamp,conversationId,speakerName) VALUES (1,'USER','synthetic backup message',1,0,NULL)")
        fixture.db.execSQL("INSERT INTO routines (id,name,timeOfDay,intervalMinutes,action,message,enabled,lastRunAt,source,launchTarget) VALUES (7,'Synthetic unscheduled tool',NULL,NULL,'speak','synthetic',1,0,'user','')")
        check(fixture.context.getSharedPreferences("meow_flow", 0).edit()
            .putString("fixture_restore", "source fixture setting").commit())
        File(fixture.context.filesDir, "workspace/source.txt").apply {
            check(parentFile!!.mkdirs()); writeText("source fixture file")
        }
    }

    private fun seedTargetOnlyCapabilityState(db: SupportSQLiteDatabase) {
        db.execSQL("INSERT INTO capability_grants VALUES ('keep','target subject','safe.tool','READ','local',NULL,1,NULL,NULL,0,NULL)")
        db.execSQL("INSERT INTO capability_receipts VALUES ('receipt','target request','safe.tool','hash','APPROVED',1,1,NULL,'keep',NULL,'target subject','local','READ')")
    }

    private fun assertNoPortableAdditions(target: BackupFixture) {
        assertEquals(0, count(target.db, "messages"))
        assertEquals(0, count(target.db, "routines"))
        assertTrue(target.context.getSharedPreferences("meow_flow", 0).all.isEmpty())
        assertFalse(File(target.context.filesDir, "workspace/source.txt").exists())
    }

    private fun count(db: SupportSQLiteDatabase, name: String): Int =
        db.query("SELECT COUNT(*) FROM `$name`").use { check(it.moveToFirst()); it.getInt(0) }

    private fun stringQuery(db: SupportSQLiteDatabase, sql: String): String =
        db.query(sql).use { check(it.moveToFirst()); it.getString(0) }

    private fun expectInvalidRestore(block: () -> Unit) {
        try { block(); fail("The incompatible synthetic backup must be rejected") }
        catch (_: IllegalArgumentException) { }
    }

    private fun table(root: JSONObject, name: String): JSONObject {
        val tables = root.getJSONArray("tables")
        return (0 until tables.length()).map { tables.getJSONObject(it) }.single { it.getString("name") == name }
    }

    private fun replaceCell(table: JSONObject, column: String, value: Any?) {
        val columns = JSONArray(table.getString("schema"))
        val index = (0 until columns.length()).single { columns.getJSONArray(it).getString(0) == column }
        val encoded = when (value) {
            null -> JSONObject().put("t", "null")
            is String -> JSONObject().put("t", "text").put("v", value)
            is Long -> JSONObject().put("t", "long").put("v", value.toString())
            else -> error("Unsupported synthetic cell")
        }
        table.getJSONArray("rows").getJSONArray(0).put(index, encoded)
    }

    /** Null base is intentional: an unexpected Context API must fail, never reach app state. */
    private class ScopedBackupContext(private val root: File) : ContextWrapper(null) {
        private val localFiles = File(root, "files").also { check(it.mkdir()) }
        private val localCache = File(root, "cache").also { check(it.mkdir()) }
        private val preferences = mutableMapOf<String, MemoryPreferences>()
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = localFiles
        override fun getCacheDir(): File = localCache
        override fun getDatabasePath(name: String): File = error("Fixture databases must be injected in-memory")
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            check(mode == Context.MODE_PRIVATE && name in UserDataBackupStore.PREFS)
            return preferences.getOrPut(name) { MemoryPreferences() }
        }
    }

    /** No Android preference file, Keystore, listener or global state is involved. */
    private class MemoryPreferences : SharedPreferences {
        private val values = mutableMapOf<String, Any>()
        override fun getAll(): Map<String, *> = values.toMap()
        override fun contains(key: String?): Boolean = values.containsKey(key)
        override fun getString(key: String?, defValue: String?): String? = values[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: Set<String>?): Set<String>? =
            (values[key] as? Set<String>)?.toSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearFirst = false
            private fun put(key: String?, value: Any?): SharedPreferences.Editor = apply { pending[requireNotNull(key)] = value }
            override fun putString(key: String?, value: String?): SharedPreferences.Editor = put(key, value)
            override fun putStringSet(key: String?, values: Set<String>?): SharedPreferences.Editor = put(key, values?.toSet())
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = put(key, value)
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = put(key, value)
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = put(key, value)
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = put(key, value)
            override fun remove(key: String?): SharedPreferences.Editor = put(key, null)
            override fun clear(): SharedPreferences.Editor = apply { clearFirst = true }
            override fun commit(): Boolean {
                if (clearFirst) values.clear()
                pending.forEach { (key, value) -> if (value == null) values.remove(key) else values[key] = value }
                return true
            }
            override fun apply() { commit() }
        }
    }
}
