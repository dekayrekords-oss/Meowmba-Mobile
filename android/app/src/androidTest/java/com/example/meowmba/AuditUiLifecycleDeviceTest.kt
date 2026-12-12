package com.example.meowmba

import android.Manifest
import android.app.Application
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.os.PowerManager
import android.os.Bundle
import android.os.SystemClock
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.security.crypto.MasterKey
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.meowmba.core.audio.AudioStreamingManager
import com.example.meowmba.core.audio.SpeechService
import com.example.meowmba.core.audio.TextToSpeechManager
import com.example.meowmba.core.notification.NotificationHelper
import com.example.meowmba.core.security.SecureStorageManager
import com.example.meowmba.core.vision.VisionManager
import com.example.meowmba.ui.companion.BasicChatUpgradeGuide
import com.example.meowmba.ui.companion.ChatOverlay
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyStore
import java.util.UUID

/** Real device Compose/lifecycle checks in a substituted test host. No actual
 * MainActivity, user chat, routine, microphone, camera or account flow runs.
 * Secure preferences are empty UUID-namespaced fixtures. Their temporary Tink
 * keysets use an existing AndroidKeystore master key; no master key is created.
 */
@RunWith(AndroidJUnit4::class)
class AuditUiLifecycleDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun guideCancelRepeatedLocalAndBlankCloudSetupPreserveFixtureSelection() = withFixture { ctx, fixture ->
        val storage = SecureStorageManager(fixture)
        val before = storage.portableValues()
        assertTrue(before.isEmpty())
        val guide = mutableStateOf(false)
        var locals = 0
        var saves = 0
        var selections = 0
        var links = 0
        host(ctx).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                CompositionLocalProvider(LocalUriHandler provides object : UriHandler {
                    override fun openUri(uri: String) { links++ }
                }) { MaterialTheme { Box(Modifier.fillMaxSize()) {
                    ChatOverlay(true, {}, installedApps = emptyList(), onGetBetterAnswers = { guide.value = true })
                    if (guide.value) BasicChatUpgradeGuide(storage,
                        { locals++; guide.value = false }, { saves++ }, { selections++ }, { guide.value = false })
                } } }
            } }
            val field = awaitNode { root -> descendants(root).firstOrNull { node ->
                node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
            } }
            check(root() != null && field.packageName?.toString() == Qa229DeviceGuard.PACKAGE)
            assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    "Synthetic acceptance draft") }))
            clickText("Get better answers")
            clickText("Keep current AI")
            awaitGuideAbsent()
            awaitText("Synthetic acceptance draft")
            repeat(2) {
                clickText("Get better answers")
                clickText("Review local models")
                awaitGuideAbsent()
                awaitText("Synthetic acceptance draft")
            }
            clickText("Get better answers")
            clickText("Set up OpenRouter")
            awaitText("OpenRouter setup")
            assertFalse("Blank cloud setup must not allow save", awaitText("Save & use this AI").isEnabled)
            clickText("Back to choices")
            clickText("Set up OpenRouter")
            clickText("Keep current AI")
            awaitGuideAbsent()
            instrumentation.runOnMainSync {
                assertEquals(2, locals); assertEquals(0, saves); assertEquals(0, selections); assertEquals(0, links)
                assertEquals(before, storage.portableValues())
            }
        }
        println("AUDIT_UI_GUIDE=cancel,repeated_local,blank_cloud_cancel,no_settings_or_uri_actions")
    }

    @Test fun realRetainedResourcesSurviveRecreationAndReleaseAtFinalStoreClear() = withFixture { ctx, fixture ->
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val channel = nm.getNotificationChannel(NotificationHelper.CHANNEL_ID)
        // Never create or alter a channel for this test; the existing channel
        // must already exactly match the helper's fixed constructor values.
        assumeTrue("Existing QA notification channel is required; no settings will be created",
            channel != null && channel.name.toString() == NotificationHelper.CHANNEL_NAME &&
                channel.description == "Notifications from your Meowmba companion" &&
                channel.importance == NotificationManager.IMPORTANCE_HIGH)
        val channelBefore = channel!!.toString()
        var retained: MainActivityRuntimeResources? = null
        AuditUiHostActivity.creations = 0
        AuditUiHostActivity.resourcesFactory = { owner ->
            MainActivityRuntimeResources(SpeechService(fixture), TextToSpeechManager(fixture),
                SecureStorageManager(fixture), AudioStreamingManager(fixture), VisionManager(fixture, owner),
                NotificationHelper(fixture)).also { retained = it }
        }
        try {
            host(ctx).use { scenario ->
                lateinit var first: AuditUiHostActivity
                lateinit var runtime: MainActivityRuntimeViewModel
                scenario.onActivity { first = it; runtime = checkNotNull(it.runtime) }
                scenario.moveToState(Lifecycle.State.CREATED)
                scenario.moveToState(Lifecycle.State.RESUMED)
                scenario.recreate()
                scenario.onActivity {
                    assertNotSame(first, it)
                    assertSame(runtime, it.runtime)
                    assertSame(retained, it.runtime!!.resources)
                    it.runtime!!.resources.attach(it)
                }
                assertEquals(1, AuditUiHostActivity.creations)
            }
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val owner = object : LifecycleOwner { override val lifecycle = LifecycleRegistry(this) }
                try { checkNotNull(retained).attach(owner); fail("Final store clear must release resources") }
                catch (expected: IllegalStateException) { assertTrue(expected.message.orEmpty().contains("released")) }
                checkNotNull(retained).close() // Repeated close remains safe.
            }
            assertEquals(channelBefore, nm.getNotificationChannel(NotificationHelper.CHANNEL_ID).toString())
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { retained?.close() }
            AuditUiHostActivity.resourcesFactory = null
        }
        println("AUDIT_LIFECYCLE=background_resume,recreate,same_resources,final_release,repeated_close")
    }

    private fun host(context: Context): ActivityScenario<AuditUiHostActivity> = ActivityScenario.launch(
        Intent(context, MainActivity::class.java).putExtra(AuditAcceptanceRunner.HOST, true))

    /** Public platform UI automation avoids the separately shrunk Compose test
     * clock ABI. Inspect only our synthetic QA window; never dump another app's
     * accessibility tree or user content on an assertion failure.
     */
    private fun root(): AccessibilityNodeInfo? = instrumentation.uiAutomation.rootInActiveWindow?.takeIf {
        it.packageName?.toString() == Qa229DeviceGuard.PACKAGE
    }

    private fun descendants(node: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> = sequence {
        if (node.packageName?.toString() != Qa229DeviceGuard.PACKAGE) return@sequence
        yield(node)
        for (index in 0 until node.childCount) node.getChild(index)?.let { yieldAll(descendants(it)) }
    }

    private fun awaitNode(find: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?): AccessibilityNodeInfo {
        val until = SystemClock.elapsedRealtime() + 10_000
        do {
            root()?.let { find(it)?.let { found -> return found } }
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < until)
        error("Synthetic QA accessibility control was not available; other windows were not inspected")
    }

    private fun awaitText(text: String): AccessibilityNodeInfo = awaitNode { root ->
        descendants(root).firstOrNull { it.text?.toString() == text }
    }

    private fun awaitGuideAbsent() {
        awaitNode { root -> root.takeIf {
            descendants(it).none { node -> node.text?.toString() == "Keep current AI" }
        } }
    }

    private fun clickText(text: String) {
        repeat(16) {
            val node = awaitText(text)
            var clickable: AccessibilityNodeInfo? = node
            repeat(5) {
                if (clickable?.isClickable == false) clickable = clickable?.parent
            }
            if (root() != null && node.isVisibleToUser && clickable?.isEnabled == true &&
                clickable?.packageName?.toString() == Qa229DeviceGuard.PACKAGE &&
                clickable?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) {
                SystemClock.sleep(150)
                return
            }
            var scroll: AccessibilityNodeInfo? = node.parent
            while (scroll != null && !scroll!!.isScrollable) scroll = scroll!!.parent
            val viewport = Rect().also { root()?.getBoundsInScreen(it) }
            val bounds = Rect().also(node::getBoundsInScreen)
            val direction = if (bounds.centerY() < viewport.centerY())
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            val moved = scroll?.takeIf { it.packageName?.toString() == Qa229DeviceGuard.PACKAGE }
                ?.performAction(direction) ?: false
            check(moved) { "Synthetic QA control could not be clicked/scrolled: $text" }
            SystemClock.sleep(150)
        }
        error("Synthetic QA control exceeded bounded scrolling: $text")
    }

    private fun withFixture(block: (Context, FixtureContext) -> Unit) {
        val ctx = Qa229DeviceGuard.requireTarget()
        assertEquals(Application::class.java, ctx.applicationContext.javaClass)
        val power = ctx.getSystemService(PowerManager::class.java)
        val keyguard = ctx.getSystemService(KeyguardManager::class.java)
        assumeTrue("Phone must be awake and unlocked for physical UI checks", power.isInteractive && !keyguard.isKeyguardLocked)
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        assumeTrue("Use the existing QA encryption key; this test does not generate a key",
            keys.containsAlias(MasterKey.DEFAULT_MASTER_KEY_ALIAS))
        val before = grants(ctx)
        val fixture = FixtureContext(ctx)
        try { block(ctx, fixture) }
        finally {
            fixture.cleanup()
            assertEquals("Synthetic acceptance changed sensitive permission grants", before, grants(ctx))
        }
    }

    private fun grants(ctx: Context) = listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA,
        Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.READ_CONTACTS,
        Manifest.permission.READ_CALENDAR, Manifest.permission.POST_NOTIFICATIONS).associateWith(ctx::checkSelfPermission)

    private class FixtureContext(private val real: Context) : ContextWrapper(real) {
        private val id = UUID.randomUUID().toString()
        private val prefix = "qa_audit_ui_${id}_"
        private val names = linkedSetOf<String>()
        private val root = File(real.cacheDir, "qa-audit-ui-$id").apply {
            check(canonicalFile.parentFile == real.cacheDir.canonicalFile); check(mkdir())
        }
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val scoped = prefix + name; names.add(scoped)
            return real.getSharedPreferences(scoped, mode)
        }
        private fun folder(name: String) = File(root, name).apply { check(isDirectory || mkdirs()) }
        override fun getFilesDir(): File = folder("files")
        override fun getCacheDir(): File = folder("cache")
        override fun getNoBackupFilesDir(): File = folder("no-backup")
        override fun getDatabasePath(name: String): File {
            require('/' !in name && '\\' !in name); return File(folder("databases"), name)
        }
        fun cleanup() {
            names.forEach { check(it.startsWith(prefix)); check(real.deleteSharedPreferences(it)) }
            check(root.canonicalFile.parentFile == real.cacheDir.canonicalFile)
            check(root.deleteRecursively())
        }
    }
}
