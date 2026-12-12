package com.example.meowmba

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.util.UUID

/** Remove only the task's reserved UUID UI-fixture namespace after its process
 * crash. Never inspect file contents, models, default preferences or owner apps.
 */
@RunWith(AndroidJUnit4::class)
class AuditFixtureCleanupDeviceTest {
    @Test fun cleanupOnlyThisTasksSyntheticUiFixtures() {
        val context = Qa229DeviceGuard.requireTarget()
        val folderPattern = Regex("qa-audit-ui-([0-9a-f-]{36})")
        val prefPattern = Regex("qa_audit_ui_([0-9a-f-]{36})_(.+)\\.xml(?:\\.bak)?")
        // First actual UI test-body run; earlier attempts failed in construction.
        val earliest = 1793142590000L
        val cache = context.cacheDir.canonicalFile
        val directories = cache.listFiles().orEmpty().mapNotNull { file ->
            val match = folderPattern.matchEntire(file.name) ?: return@mapNotNull null
            assertEquals(4, UUID.fromString(match.groupValues[1]).version())
            assertEquals(cache, file.canonicalFile.parentFile)
            assertTrue(file.isDirectory && file.lastModified() >= earliest)
            Files.walk(file.toPath()).use { paths ->
                assertFalse("Refuse a symlink in synthetic cleanup", paths.anyMatch(Files::isSymbolicLink))
            }
            file
        }
        val prefs = File(context.applicationInfo.dataDir, "shared_prefs")
        val names = prefs.listFiles().orEmpty().mapNotNull { file ->
            val match = prefPattern.matchEntire(file.name) ?: return@mapNotNull null
            assertEquals(4, UUID.fromString(match.groupValues[1]).version())
            assertEquals(prefs.canonicalFile, file.canonicalFile.parentFile)
            assertTrue(file.isFile && !Files.isSymbolicLink(file.toPath()) && file.lastModified() >= earliest)
            file.name.removeSuffix(".bak").removeSuffix(".xml")
        }.toSet()
        names.forEach { assertTrue(context.deleteSharedPreferences(it)) }
        directories.forEach { assertTrue(it.deleteRecursively()) }
        assertTrue(cache.listFiles().orEmpty().none { folderPattern.matches(it.name) })
        assertTrue(prefs.listFiles().orEmpty().none { prefPattern.matches(it.name) })
        InstrumentationRegistry.getInstrumentation().addResults(Bundle().apply {
            putString("AUDIT_FIXTURE_CLEANUP", JSONObject().put("fixture_directories_removed", directories.size)
                .put("fixture_preference_files_removed", names.size).put("remaining_owned_fixtures", 0)
                .put("non_fixture_paths_touched", false).toString())
        })
    }
}
