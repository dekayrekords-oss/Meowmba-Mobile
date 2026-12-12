package com.example.meowmba

import android.content.Intent
import android.net.Uri
import com.example.meowmba.ui.companion.WorkspaceAddress
import com.example.meowmba.ui.companion.WorkspaceApkPreview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WorkspaceApkPreviewTest {
    private val base = "http://127.0.0.1:18551/0123456789abcdef0123456789abcdef"
    private val page = Uri.parse("$base/workspace?embedded=1&nativeRun=1")
    private val address = WorkspaceAddress("$base/workspace")
    private val run = "$base/api/workspaces/abc123abc123/run"

    @Test fun `a native run uses the workspace's exact APK revision`() {
        val normal = checkNotNull(address.runRequest(Uri.parse("$run?revision=5"), page, true, true, false))
        assertEquals("abc123abc123", normal.projectId)
        assertEquals(5L, normal.revision)
        assertEquals("$base/api/workspaces/abc123abc123/apk?revision=5", normal.apkUrl)
        assertFalse(normal.adjacent)
        val split = checkNotNull(address.runRequest(Uri.parse("$run?revision=5&adjacent=1"), page, true, true, false))
        assertTrue(split.adjacent)
        assertEquals(normal.apkUrl, split.apkUrl)
    }

    @Test fun `preview documents and background navigations cannot start Android apps`() {
        val uri = Uri.parse("$run?revision=5")
        val generatedApp = Uri.parse("$base/api/workspaces/abc123abc123/preview?revision=5")
        assertNull(address.runRequest(uri, generatedApp, true, true, false))
        assertNull(address.runRequest(uri, page, false, true, false))
        assertNull(address.runRequest(uri, page, true, false, false))
        assertNull(address.runRequest(uri, page, true, true, true))
        assertNull(address.runRequest(uri, null, true, true, false))
    }

    @Test fun `foreign origins and ambiguous run links are rejected`() {
        val invalid = listOf(
            "$run?revision=5&revision=7",
            "$run?revision=5&adjacent=0",
            "$run?revision=5#preview",
            "$run?revision=05",
            "$run?revision=5&target=https://example.com",
            "$run?revision=9999999999",
            run.replace(":18551/", ":18552/") + "?revision=5",
            run.replace("/0123456789abcdef0123456789abcdef/", "/wrong-lease/") + "?revision=5",
        )
        invalid.forEach { candidate ->
            assertNull(candidate, address.runRequest(Uri.parse(candidate), page, true, true, false))
        }
    }

    @Test fun `split launch targets the installed activity explicitly on supported Android versions`() {
        val testPackage = "com.meow.projects.acounterabc123ab"
        val split = WorkspaceApkPreview.launchInstalled(testPackage, true, 32)
        assertEquals(Intent.ACTION_MAIN, split.action)
        assertEquals(testPackage, split.component?.packageName)
        assertEquals("com.meow.generated.MainActivity", split.component?.className)
        assertTrue(split.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertTrue(split.flags and Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT != 0)
        val older = WorkspaceApkPreview.launchInstalled(testPackage, true, 31)
        assertTrue(older.flags and Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT == 0)
        val normal = WorkspaceApkPreview.launchInstalled(testPackage, false, 35)
        assertTrue(normal.flags and Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT == 0)
    }
}
