package com.example.meowmba

import android.app.Activity
import android.app.ActivityManager
import android.app.Instrumentation
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Bundle
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.meowmba.core.agent.Lfm3MediaMemoryPolicy
import com.example.meowmba.core.agent.Lfm3MediaQa
import com.example.meowmba.core.agent.Lfm3Native
import com.example.meowmba.core.agent.Lfm3QaChat
import com.example.meowmba.core.agent.LocalAiPressureEvents
import com.example.meowmba.core.agent.LocalInferenceRuntime
import com.example.meowmba.core.agent.bundles.Lfm3BundleRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream

/** Real MainActivity/normal Application, using only platform UI automation.
 * The outgoing photo picker is intercepted with a supported ActivityMonitor;
 * this is injected ActivityResult component + ordinary UI/provider proof,
 * never a real system-picker UI pass. No gallery, message list, DB or raw UI dump.
 */
@RunWith(AndroidJUnit4::class)
class QaSmolVlmUiAcceptanceDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val packageName = Qa229DeviceGuard.PACKAGE
    private val spec get() = Lfm3BundleRegistry.SMOL_VISION
    private val deadline = AtomicLong(Long.MAX_VALUE)
    private val controlledWindowId = AtomicInteger(-1)

    @Test fun injectedPhotoResultNormalUiVisionAndReleaseCycles() {
        val cancelOnly = InstrumentationRegistry.getArguments().getString("qa_ui_cancel_only") == "true"
        val cases = if (cancelOnly) listOf(2) else listOf(0, 1, 2)
        val context = normalContext()
        check(!LocalInferenceRuntime.isGenerating) { "BLOCKED: preserve the existing QA generation" }
        check(LocalAiPressureEvents.latest.value == null) { "BLOCKED: preserve the existing QA pressure event" }
        runBlocking { withTimeout(30_000) {
            checkNotNull(Lfm3QaChat.store(context).verified(spec)) { "BLOCKED: complete pinned Smol bundle is missing; no download attempted" }
        } }
        val preferences = SavedHardwarePreferences(context)
        val memory = OwnUiMemory(context)
        val pendingUri = AtomicReference<Uri?>()
        val ownedImageHandoff = AtomicBoolean(false)
        val intercepted = AtomicInteger()
        val files = mutableListOf<File>()
        val folder = File(context.cacheDir, "qa-smol-ui-${UUID.randomUUID()}")
        check(!folder.exists() && !Files.isSymbolicLink(folder.toPath()) && folder.mkdir())
        check(folder.canonicalFile.parentFile == context.cacheDir.canonicalFile)
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                val action = intent.action.orEmpty()
                val picker = action in PICKER_ACTIONS
                if (!picker) return null
                val mime = intent.type
                if (mime != null && !mime.startsWith("image/")) return null
                if (action in setOf(Intent.ACTION_OPEN_DOCUMENT, Intent.ACTION_GET_CONTENT) && mime?.startsWith("image/") != true) return null
                val uri = pendingUri.getAndSet(null)
                if (uri == null) return null // Never intercept an unrelated/unarmed activity.
                ownedImageHandoff.set(true) // Publish ownership in the callback, before delivery can race the test thread.
                intercepted.incrementAndGet()
                emit("picker_result_injected", JSONObject().put("action", action).put("system_picker_ui_tested", false))
                return Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setDataAndType(uri, "image/png")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    .apply { setClipData(ClipData.newRawUri("QA synthetic image", uri)) })
            }
        }
        var scenario: ActivityScenario<MainActivity>? = null
        var safeToRemoveFiles = true
        var preserveUnownedForeground = false
        var cleanupFailure: Throwable? = null
        var completed = 0
        var failure: Throwable? = null
        deadline.set(SystemClock.elapsedRealtime() + 360_000)
        try {
            instrumentation.addMonitor(monitor)
            // Compose remembers notice_seen at creation. Set the synthetic
            // test selection before launch, then restore the saved keys.
            preferences.prepareVision(spec.id)
            scenario = launchNormalActivity(context)
            await(15_000, "normal QA window") { qaRootAvailable() }
            SystemClock.sleep(500)
            preserveUnownedForeground = hasText("Experimental local media") || hasText("Choose local vision") ||
                hasText("Show Meow something") || hasText("Local AI needs more headroom") ||
                LocalAiPressureEvents.latest.value != null || LocalInferenceRuntime.isGenerating
            check(!preserveUnownedForeground) { "BLOCKED: existing image, attachment, generation or pressure UI was left untouched" }
            if (hasText("Local AI phone check")) clickText("Keep current setup")
            memory.start()
            emit("started", JSONObject().put("pid", Process.myPid()).put("uid", Process.myUid())
                .put("application", context.applicationContext.javaClass.name)
                .put("scope", "Injected picker result; real normal UI, decoder and vision provider")
                .put("task_fixture_cache_folder", folder.name)
                .put("system_picker_ui_tested", false).put("conversation_selection_changed", false)
                .put("chat_message_submission_called", false).put("automatic_validation_changed", false))
            memory.phase("normal_ui_baseline")
            for ((position, index) in cases.withIndex()) {
                check(SystemClock.elapsedRealtime() < deadline.get()) { "Bounded UI test deadline reached" }
                requireThermalAndOsHeadroom(context)
                check(!LocalInferenceRuntime.isGenerating && LocalAiPressureEvents.latest.value == null) {
                    "BLOCKED: preserve a generation or pressure event outside this test"
                }
                ensureChatOpen()
                // Do not replace, report or send a user's existing draft.
                setEmptyChatDraft("Describe the color at the center briefly.")
                val file = renderFixture(folder, index, files)
                safeToRemoveFiles = false
                pendingUri.set(FileProvider.getUriForFile(context, "$packageName.fileprovider", file))
                clickComposerAttachment()
                await(10_000, "ordinary attachment sheet") { hasText("Show Meow something") }
                clickText("Choose a photo")
                await(15_000, "ordinary image handoff") { hasText("Experimental local media") && hasText(spec.label) }
                controlledWindowId.set(withRoot { it.windowId })
                awaitScrolled(15_000, "shared synthetic caption") { hasTextContaining("Describe the color at the center briefly.") }
                awaitScrolled(15_000, "bounded image decode") {
                    refuseIfVisible()
                    hasTextContaining("Image ready: 256 × 256")
                }
                emit("image_handoff_verified", JSONObject().put("cycle", index + 1).put("caption_and_256px_ready_observed", true))
                check(pendingUri.get() == null && intercepted.get() == position + 1)
                memory.phase("cycle${index + 1}_image_prepared")
                requireThermalAndOsHeadroom(context)
                val oldGeneration = currentControlledGeneration()
                val expected = if (index == 0) "red" else "blue"
                if (index < 2) check(!hasWord(expected)) { "BLOCKED: color check would be ambiguous before synthetic inference" }
                clickUncheckedCheckbox()
                clickText("Run locally")
                if (index < 2) {
                    awaitScrolled(100_000, "normal UI local result") {
                        refuseIfVisible()
                        hasText("Local text result ready.")
                    }
                    val result = currentControlledMetrics(oldGeneration)
                    check(controlledWindowActive()) { "BLOCKED: result is not in the controlled vision dialog" }
                    val visible = scrollToWord(expected)
                    emit("ordinary_ui_result", JSONObject().put("cycle", index + 1)
                        .put("expected_color", expected).put("expected_color_visible", visible)
                        .put("managed_generation_id", result.first).put("finish_reason", result.second)
                        .put("raw_answer_or_other_chat_copied", false))
                    check(visible) { "Synthetic expected color was not visible in its local media dialog" }
                    completed++
                } else {
                    awaitScrolled(30_000, "new native open/busy request or completion") {
                        refuseIfVisible()
                        val state = JSONObject(Lfm3Native.diagnostics())
                        (!state.getBoolean("opening") && LocalInferenceRuntime.isGenerating && state.getInt("live_handles") > 0) ||
                            hasText("Local text result ready.")
                    }
                    val raced = hasText("Local text result ready.")
                    val nativeBeforeStop = JSONObject(Lfm3Native.diagnostics())
                    val cancelPhase = if (raced) "completion_already_visible" else "live_handle_request_busy_exact_native_phase_unobservable"
                    clickStopInControlledDialog()
                    awaitScrolled(20_000, "UI stop acknowledgement") { hasText("Stopped. The local model is unloaded.") && nativeReleased() }
                    val nativeAfterStop = JSONObject(Lfm3Native.diagnostics())
                    val stopMetrics = Lfm3MediaQa.lastMetrics?.let { JSONObject(it) }
                    val matchedNew = stopMetrics != null && stopMetrics.optString("managed_bundle_id") == spec.id &&
                        stopMetrics.optLong("managed_generation_id", -1) != oldGeneration &&
                        stopMetrics.optBoolean("diagnostics_generation_matches", false)
                    val cancelAdvanced = nativeAfterStop.getLong("cancel_requests") > nativeBeforeStop.getLong("cancel_requests")
                    val cancelled = !raced && matchedNew && stopMetrics!!.optString("finish_reason") == "cancelled" && cancelAdvanced
                    emit("ordinary_ui_stop", JSONObject().put("cycle", 3).put("completion_raced_stop", raced)
                        .put("observed_stop_phase", cancelPhase)
                        .put("native_cancel_request_advanced", cancelAdvanced).put("native_cancellation_proven_posthoc", cancelled)
                        .put("bridge_worker_threads_observed", nativeBeforeStop.optInt("bridge_worker_threads", -1))
                        .put("bridge_worker_field_is_busy_indicator", false)
                        .put("new_generation_metrics_match", matchedNew)
                        .put("finish_reason", if (matchedNew) stopMetrics!!.optString("finish_reason", "unknown") else "no_new_matching_generation_metrics")
                        .put("mid_token_cancel_proven", false).put("acknowledged_release", true))
                    if (cancelOnly) check(cancelled) { "Focused UI Stop did not establish matching native cancellation; no automatic retry" }
                }
                clickText("Done")
                await(20_000, "dialog dismissal and model release") { !controlledWindowActive() && nativeReleased() }
                ownedImageHandoff.set(false)
                safeToRemoveFiles = true
                for (settled in listOf(2_000L, 5_000L, 8_000L)) {
                    val wait = settled - if (settled == 2_000L) 0 else if (settled == 5_000L) 2_000 else 5_000
                    SystemClock.sleep(wait)
                    check(nativeReleased()) { "A native model reappeared during the settled UI observation" }
                    memory.phase("cycle${index + 1}_after_unload_${settled / 1000}s")
                }
            }
            safeToRemoveFiles = true
            emit("completed", JSONObject().put("brief_results", completed).put("run_button_requests", cases.size)
                .put("picker_results", intercepted.get()).put("pressure_or_cloud_routing_changed", false)
                .put("broad_photo_quality_validated", false).put("sustained_leak_proven_or_ruled_out", false))
        } catch (error: Throwable) {
            failure = error
            emit("failed_or_blocked", JSONObject().put("type", error.javaClass.name)
                .put("message", error.message?.take(350) ?: "No message").put("completed_brief_results", completed))
            throw error
        } finally {
            pendingUri.set(null)
            instrumentation.removeMonitor(monitor)
            try {
                if (ownedImageHandoff.get()) {
                    if (controlledWindowActive()) clickText("Done")
                    await(20_000, "final owned dialog cleanup") { !controlledWindowActive() && nativeReleased() }
                    safeToRemoveFiles = true
                }
            } catch (cleanup: Throwable) {
                safeToRemoveFiles = false; cleanupFailure = cleanup
                failure?.addSuppressed(cleanup); emit("cleanup_pending", JSONObject().put("fixture_files_retained", true))
            }
            var scenarioClosed = false
            try { if (!preserveUnownedForeground) { scenario?.close(); scenarioClosed = true } } finally {
                if (ownedImageHandoff.get() && scenarioClosed) {
                    try {
                        val until = SystemClock.elapsedRealtime() + 20_000
                        while (!nativeReleased() && SystemClock.elapsedRealtime() < until) SystemClock.sleep(100)
                        check(nativeReleased()) { "Native release after Activity destruction is not acknowledged" }
                        ownedImageHandoff.set(false); safeToRemoveFiles = true
                        emit("cleanup_after_activity_close", JSONObject().put("native_release_acknowledged", true))
                    } catch (cleanup: Throwable) {
                        safeToRemoveFiles = false; cleanupFailure = cleanupFailure ?: cleanup; failure?.addSuppressed(cleanup)
                    }
                }
                try { memory.close() } catch (cleanup: Throwable) {
                    cleanupFailure = cleanupFailure ?: cleanup; failure?.addSuppressed(cleanup)
                }
                var preferencesRestored = false
                try { preferences.restore(); preferencesRestored = true } catch (cleanup: Throwable) {
                    cleanupFailure = cleanupFailure ?: cleanup; failure?.addSuppressed(cleanup)
                }
                if (safeToRemoveFiles) {
                    files.forEach { file ->
                        check(!Files.isSymbolicLink(file.toPath()) && file.canonicalFile.parentFile == folder.canonicalFile)
                        check(file.delete() || !file.exists())
                    }
                    check(folder.delete() || !folder.exists())
                }
                emit("memory_summary", memory.summary().put("fixture_cleanup_acknowledged", safeToRemoveFiles)
                    .put("known_model_preferences_restored", preferencesRestored))
            }
            if (failure == null) cleanupFailure?.let { throw it }
        }
    }

    @Test fun syntheticPressureGuidanceDismissesWithoutRealPressure() {
        val context = normalContext()
        check(!LocalInferenceRuntime.isGenerating) { "BLOCKED: preserve the existing QA generation" }
        check(LocalAiPressureEvents.latest.value == null) { "BLOCKED: preserve the existing QA pressure event" }
        val preferences = SavedHardwarePreferences(context)
        val owner = Any()
        var scenario: ActivityScenario<MainActivity>? = null
        var preserveUnownedForeground = false
        deadline.set(SystemClock.elapsedRealtime() + 90_000)
        try {
            preferences.prepareNoticeOnly()
            scenario = launchNormalActivity(context)
            await(15_000, "normal QA screen") { qaRootAvailable() }
            SystemClock.sleep(500)
            preserveUnownedForeground = hasText("Experimental local media") || hasText("Choose local vision") ||
                hasText("Show Meow something") || LocalAiPressureEvents.latest.value != null || LocalInferenceRuntime.isGenerating
            check(!preserveUnownedForeground) { "BLOCKED: preserve the existing QA image, attachment, generation or pressure state" }
            if (hasText("Local AI phone check")) clickText("Keep current setup")
            check(LocalAiPressureEvents.latest.value == null) { "BLOCKED: normal startup published a real pressure event; preserve it" }
            val info = memoryInfo(context)
            LocalAiPressureEvents.record("QA synthetic headroom fixture", info.availMem,
                Math.addExact(info.totalMem, 1024L * 1024 * 1024), "vision", owner)
            fun pressureObservation(label: String) {
                var lifecycle = "unknown"
                checkNotNull(scenario).onActivity { lifecycle = it.lifecycle.currentState.name }
                emit(label, JSONObject().put("qa_root_available", qaRootAvailable())
                    .put("activity_lifecycle", lifecycle).put("compiled_qa_lfm3", BuildConfig.QA_LFM3_CHAT)
                    .put("notice_seen", context.getSharedPreferences("local_ai_hardware_v1", Context.MODE_PRIVATE).getBoolean("notice_seen", false))
                    .put("initial_notice_visible", hasText("Local AI phone check"))
                    .put("fixture_event_still_owned", LocalAiPressureEvents.latest.value?.owner === owner))
            }
            pressureObservation("pressure_fixture_started")
            try {
                await(35_000, "persistent-pressure fixture banner") { hasText("Local AI needs more headroom") }
            } finally { pressureObservation("pressure_fixture_final_observation") }
            check(hasTextContaining("QA synthetic headroom fixture"))
            clickText("Keep current setup")
            await(10_000, "pressure fixture dismissal") { !hasText("Local AI needs more headroom") }
            emit("pressure_fixture_completed", JSONObject().put("event_injected", true)
                .put("real_low_ram_demonstrated", false).put("cleanup_button_pressed", false)
                .put("global_memory_or_other_apps_changed", false))
        } finally {
            LocalAiPressureEvents.dismissOwner(owner)
            try { if (!preserveUnownedForeground) scenario?.close() } finally { preferences.restore() }
        }
    }

    private fun normalContext(): Context = Qa229DeviceGuard.requireTarget().also {
        check(it.applicationContext is MeowmbaApp) { "Use the NORMAL runner/Application, not AuditAcceptanceRunner" }
    }
    private fun launchNormalActivity(context: Context) = ActivityScenario.launch<MainActivity>(
        Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER))
    private fun memoryInfo(context: Context) = ActivityManager.MemoryInfo().also {
        checkNotNull(context.getSystemService(ActivityManager::class.java)).getMemoryInfo(it)
    }
    private fun requireThermalAndOsHeadroom(context: Context) {
        val info = memoryInfo(context)
        val thermal = checkNotNull(context.getSystemService(PowerManager::class.java)).currentThermalStatus
        emit("ui_admission_observation", JSONObject().put("available_bytes", info.availMem).put("low_memory", info.lowMemory)
            .put("thermal_status", thermal).put("cold_requirement_bytes", Lfm3MediaMemoryPolicy.coldFreeBytes(spec)))
        check(!info.lowMemory && info.availMem > info.threshold) { "BLOCKED: Android reports system memory pressure" }
        check(thermal < PowerManager.THERMAL_STATUS_MODERATE) { "BLOCKED: media thermal gate; stop rather than retry" }
        // Run locally retains the actual app's cold/resident checks and its
        // bounded own-idle recovery. Never lower a gate to obtain a UI pass.
    }
    private fun nativeReleased(): Boolean = !LocalInferenceRuntime.isGenerating && JSONObject(Lfm3Native.diagnostics()).let {
        it.getInt("live_handles") == 0 && !it.getBoolean("opening")
    }
    private fun currentControlledGeneration(): Long = Lfm3MediaQa.lastMetrics?.let { JSONObject(it).optLong("managed_generation_id", -1) } ?: -1
    private fun currentControlledMetrics(previous: Long): Pair<Long, String> {
        val data = JSONObject(checkNotNull(Lfm3MediaQa.lastMetrics))
        check(data.getString("managed_bundle_id") == spec.id && data.getBoolean("diagnostics_generation_matches"))
        check(data.getLong("managed_generation_id") != previous && data.getString("finish_reason") == "eog")
        check(!data.optBoolean("private_channel_open", true) && !data.optBoolean("filter_stopped", true))
        return data.getLong("managed_generation_id") to data.getString("finish_reason")
    }
    private fun refuseIfVisible() {
        val refusal = listOf("paused:", "Local model cleanup finished", "ran out of memory", "Let the phone cool", "could not be prepared", "could not fully unload")
        check(refusal.none { hasTextContaining(it) }) { "BLOCKED: the local UI showed an admission, thermal, decode or cleanup refusal; no retry made" }
    }
    private fun renderFixture(folder: File, index: Int, owned: MutableList<File>): File {
        val file = File(folder, "fixture-$index.png")
        check(file.createNewFile())
        owned.add(file) // Track before allocation/compression can fail.
        if (index == 0) {
            writeLargeRedPng(file)
            emit("fixture_created", JSONObject().put("cycle", 1).put("width", 4096).put("height", 3072)
                .put("compressed_bytes", file.length()).put("full_resolution_bitmap_allocated", false))
            return file
        }
        val bitmap = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(if (index == 0) Color.RED else Color.WHITE)
            if (index > 0) Canvas(bitmap).drawRect(48f, 48f, 208f, 208f, Paint().apply { color = if (index == 1) Color.BLUE else Color.GREEN })
            FileOutputStream(file).use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)); it.fd.sync() }
        } finally { bitmap.recycle() }
        return file
    }
    /** Valid 12.6MP still PNG, emitted a row at a time; no full-size Bitmap. */
    private fun writeLargeRedPng(file: File) {
        val compressed = ByteArrayOutputStream()
        DeflaterOutputStream(compressed).use { output ->
            val row = ByteArray(1 + 4096 * 3) { if (it > 0 && (it - 1) % 3 == 0) 255.toByte() else 0 }
            repeat(3072) { output.write(row) }
        }
        FileOutputStream(file).use { stream ->
            val output = DataOutputStream(stream)
            output.write(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a))
            fun chunk(name: String, bytes: ByteArray) {
                val kind = name.toByteArray(Charsets.US_ASCII)
                output.writeInt(bytes.size); output.write(kind); output.write(bytes)
                val crc = CRC32(); crc.update(kind); crc.update(bytes); output.writeInt(crc.value.toInt())
            }
            val header = ByteArrayOutputStream()
            DataOutputStream(header).use { it.writeInt(4096); it.writeInt(3072); it.write(byteArrayOf(8, 2, 0, 0, 0)) }
            chunk("IHDR", header.toByteArray()); chunk("IDAT", compressed.toByteArray()); chunk("IEND", byteArrayOf())
            output.flush(); stream.fd.sync()
        }
    }
    private fun ensureChatOpen() {
        if (!hasDescription("Collapse chat") && !hasText("Tell Meow")) {
            if (hasDescription("Open chat")) clickDescription("Open chat")
            else clickControl("Flow Home Chat action") { root ->
                var opened = false
                visit(root) { node ->
                    if (!opened && node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK && it.label?.toString() == "Chat" }) {
                        opened = clickNode(node)
                    }
                }
                opened
            }
        }
        await(10_000, "ordinary chat or Flow composer") { hasDescription("Collapse chat") || hasText("Tell Meow") }
        emit("composer_entry", JSONObject().put("flow_composer", hasText("Tell Meow")).put("chat_overlay", hasDescription("Collapse chat")))
    }
    private fun draftControl(node: AccessibilityNodeInfo) = node.isVisibleToUser &&
        (node.isEditable || node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT })
    private fun clickComposerAttachment() {
        if (hasText("Tell Meow")) { clickText("+ Photo, camera or file"); return }
        clickControl("attachment in the chat draft row") { root ->
            var draft: AccessibilityNodeInfo? = null
            visit(root) { if (draftControl(it)) { check(draft == null); draft = AccessibilityNodeInfo.obtain(it) } }
            var current = draft
            try {
                var clicked = false
                repeat(8) {
                    if (!clicked) {
                        val node = current ?: return@repeat
                        visit(node) { child ->
                            if (!clicked && child.contentDescription?.toString() == "Add a photo or file") clicked = clickNode(child)
                        }
                        if (!clicked) { val parent = node.parent; node.recycle(); current = parent }
                    }
                }
                clicked
            } finally { current?.recycle() }
        }
    }
    private fun setEmptyChatDraft(caption: String) {
        var lastCount = -1
        // The attachment icon enters the accessibility tree before the draft
        // field finishes the chat-panel animation. Wait for the field itself.
        try {
            await(10_000, "one visible ordinary chat draft") {
                withRootOrNull { root ->
                    var count = 0
                    visit(root) { if (draftControl(it)) count++ }
                    lastCount = count
                    count == 1
                } ?: false
            }
        } finally {
            emit("draft_control_observation", JSONObject().put("visible_editable_count", lastCount))
        }
        withRoot { root ->
            val editables = mutableListOf<AccessibilityNodeInfo>()
            visit(root) { if (draftControl(it)) editables += AccessibilityNodeInfo.obtain(it) }
            try {
                check(editables.size == 1) { "BLOCKED: ordinary chat editable count changed to ${editables.size}" }
                val node = editables.single()
                check(node.text.isNullOrBlank()) { "BLOCKED: existing draft is not empty; no text changed or copied" }
                check(node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, caption)
                }))
            } finally { editables.forEach { it.recycle() } }
        }
    }
    private fun qaRootAvailable(): Boolean = withRootOrNull { true } ?: false
    private fun controlledWindowActive(): Boolean = withRootOrNull { it.windowId == controlledWindowId.get() } ?: false
    private fun <T> withRoot(block: (AccessibilityNodeInfo) -> T): T = checkNotNull(withRootOrNull(block)) {
        "BLOCKED: QA window is not foreground; unrelated windows were not inspected"
    }
    private fun <T> withRootOrNull(block: (AccessibilityNodeInfo) -> T): T? {
        val root = instrumentation.uiAutomation.rootInActiveWindow ?: return null
        try { return if (root.packageName?.toString() == packageName) block(root) else null }
        finally { root.recycle() }
    }
    private fun visit(node: AccessibilityNodeInfo, action: (AccessibilityNodeInfo) -> Unit) {
        if (node.packageName?.toString() != packageName) return
        action(node)
        for (i in 0 until node.childCount) node.getChild(i)?.let { try { visit(it, action) } finally { it.recycle() } }
    }
    private fun hasText(text: String): Boolean = withRootOrNull { root ->
        var found = false
        // State labels and the question can be below the scroll viewport at
        // different positions. Click/result assertions separately require a
        // visible node; readiness must not require both positions at once.
        visit(root) { if (it.text?.toString() == text) found = true }
        found
    } ?: false
    private fun hasTextContaining(text: String, ignoreCase: Boolean = false): Boolean = withRootOrNull { root ->
        var found = false
        visit(root) { if (it.text?.toString()?.contains(text, ignoreCase) == true) found = true }
        found
    } ?: false
    private fun hasWord(word: String): Boolean = withRootOrNull { root ->
        val expression = Regex("\\b${Regex.escape(word)}\\b", RegexOption.IGNORE_CASE)
        var found = false
        visit(root) { if (it.windowId == root.windowId && it.isVisibleToUser && expression.containsMatchIn(it.text?.toString().orEmpty())) found = true }
        found
    } ?: false
    private fun scrollToWord(word: String): Boolean {
        repeat(7) {
            check(controlledWindowActive()) { "BLOCKED: controlled dialog lost foreground" }
            if (hasWord(word)) return true
            withRootOrNull { root -> var moved = false; visit(root) {
                if (!moved && it.isScrollable) moved = it.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            } }
            SystemClock.sleep(120)
        }
        return false
    }
    private fun hasDescription(description: String): Boolean = withRootOrNull { root ->
        var found = false; visit(root) { if (it.contentDescription?.toString() == description) found = true }; found
    } ?: false
    private fun clickDescription(description: String) = clickControl("description $description") { root ->
        var result = false; visit(root) { if (!result && it.contentDescription?.toString() == description) result = clickNode(it) }; result
    }
    private fun clickText(text: String) = clickControl("known control $text") { root ->
        var clicked = false
        visit(root) { if (!clicked && it.text?.toString() == text) clicked = clickNode(it) }
        clicked
    }
    /** The known Stop control can be below the result/notice content. Ask
     * Android to reveal that node, then reacquire it before clicking. This stays
     * inside the controlled synthetic dialog and never dumps other UI text. */
    private fun clickStopInControlledDialog() {
        var observed = false
        repeat(25) { attempt ->
            check(controlledWindowActive()) { "BLOCKED: synthetic Stop dialog lost foreground" }
            var found = false
            var enabled = false
            var visible = false
            val shown = withRootOrNull { root ->
                var revealed = false
                visit(root) { node ->
                    if (node.text?.toString() == "Stop and unload") {
                        found = true; enabled = node.isEnabled; visible = node.isVisibleToUser
                        if (!visible) revealed = node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id) || revealed
                    }
                }
                revealed
            } == true
            if (!observed || attempt == 24) {
                emit("controlled_stop_observation", JSONObject().put("attempt", attempt)
                    .put("known_label_found", found).put("node_enabled", enabled)
                    .put("node_visible", visible).put("show_on_screen_ack", shown))
                observed = true
            }
            if (shown) SystemClock.sleep(100)
            val clicked = withRootOrNull { root ->
                var result = false
                visit(root) { node -> if (!result && node.text?.toString() == "Stop and unload") result = clickNode(node) }
                result
            } == true
            if (clicked) { SystemClock.sleep(120); return }
            if (!shown) scrollQaWindow(if (attempt % 10 < 5) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            SystemClock.sleep(120)
        }
        error("BLOCKED: known Stop control was not reachable in the controlled synthetic dialog")
    }

    private fun clickUncheckedCheckbox() = clickControl("experimental acknowledgement checkbox") { root ->
        var result = false
        visit(root) { if (!result && it.className?.toString() == "android.widget.CheckBox" && !it.isChecked) result = clickNode(it) }
        result
    }
    private fun clickNode(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = AccessibilityNodeInfo.obtain(node)
        try {
            repeat(6) {
                val value = current ?: return false
                if (value.packageName?.toString() != packageName) return false
                if (value.isClickable && value.isEnabled && value.isVisibleToUser) return value.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                val parent = value.parent; value.recycle(); current = parent
            }
            return false
        } finally { current?.recycle() }
    }
    private fun clickControl(label: String, action: (AccessibilityNodeInfo) -> Boolean) {
        repeat(20) { attempt ->
            if (withRootOrNull(action) == true) { SystemClock.sleep(120); return }
            scrollQaWindow(if (attempt % 12 < 6) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            SystemClock.sleep(120)
        }
        error("BLOCKED: $label was unavailable in the QA window; no tree dump collected")
    }
    private fun scrollQaWindow(direction: Int): Boolean = withRootOrNull { root ->
        var moved = false
        visit(root) { if (!moved && it.isScrollable) moved = it.performAction(direction) }
        moved
    } ?: false
    private fun awaitScrolled(timeout: Long, label: String, condition: () -> Boolean) {
        var direction = AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        await(timeout, label) {
            check(controlledWindowActive()) { "BLOCKED: controlled synthetic dialog lost foreground" }
            if (condition()) true else {
                if (!scrollQaWindow(direction)) direction = if (direction == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                SystemClock.sleep(150)
                false
            }
        }
    }
    private fun await(timeout: Long, label: String, condition: () -> Boolean) {
        val until = minOf(deadline.get(), SystemClock.elapsedRealtime() + timeout)
        do { if (condition()) return; SystemClock.sleep(100) } while (SystemClock.elapsedRealtime() < until)
        error("BLOCKED: timed out waiting for $label; no UI or chat dump collected")
    }
    private fun emit(event: String, data: JSONObject) {
        data.put("event", event).put("elapsed_ms", SystemClock.elapsedRealtime())
        instrumentation.sendStatus(2, Bundle().apply { putString("QA_SMOL_UI_JSON", data.toString()) })
    }

    private class SavedHardwarePreferences(context: Context) {
        private val prefs = context.getSharedPreferences("local_ai_hardware_v1", Context.MODE_PRIVATE)
        private val saved = KEYS.associateWith { key -> if (prefs.contains(key)) prefs.all[key] else null }
        fun prepareNoticeOnly() { check(prefs.edit().putBoolean("notice_seen", true).commit()) }
        fun prepareVision(id: String) { check(prefs.edit().putBoolean("notice_seen", true).putString("explicit_vision_bundle", id).commit()) }
        fun restore() {
            val editor = prefs.edit()
            saved.forEach { (key, value) -> when (value) {
                null -> editor.remove(key)
                is Boolean -> editor.putBoolean(key, value)
                is Long -> editor.putLong(key, value)
                is String -> editor.putString(key, value)
                else -> error("Unexpected known model preference type; no broad restore performed")
            } }
            check(editor.commit())
        }
        companion object { val KEYS = listOf("notice_seen", "total_bytes", "explicit_vision_bundle", "automatic_set_prepared", "automatic_vision_bundle", "automatic_attempt_at") }
    }

    private class OwnUiMemory(private val context: Context) : AutoCloseable {
        private val running = AtomicBoolean(false)
        private var worker: Thread? = null
        private val lock = Any()
        private var peakRss = 0L
        private var peakHwm = 0L
        private var peakPss = 0L
        private var pssSampledAt = -2_000L
        private var minimumAvailable = Long.MAX_VALUE
        private var samples = 0
        private var failure: String? = null
        private val phases = mutableListOf<Phase>()
        private data class Phase(val name: String, val rss: Long, val hwm: Long, val pss: Long,
                                 val native: Long, val managed: Long, val available: Long, val pssReadMs: Long)
        fun start() {
            check(running.compareAndSet(false, true))
            worker = Thread({ try { while (running.get()) { synchronized(lock) { readRss() }; Thread.sleep(250) } }
                catch (_: InterruptedException) { }
                catch (error: Throwable) { failure = error.javaClass.name }
            }, "qa-smol-normal-ui-rss").apply { isDaemon = true; start() }
        }
        private fun readRss(): Pair<Long, Long> {
            check(samples < 3000); samples++
            val data = File("/proc/self/status").useLines { rows -> rows.filter { it.startsWith("VmRSS:") || it.startsWith("VmHWM:") }
                .associate { row -> val parts = row.trim().split(Regex("\\s+")); parts[0] to parts[1].toLong() * 1024 } }
            val rss = checkNotNull(data["VmRSS:"]); val hwm = checkNotNull(data["VmHWM:"])
            val now = SystemClock.elapsedRealtime()
            if (now - pssSampledAt >= 2_000) {
                peakPss = maxOf(peakPss, Debug.getPss() * 1024)
                val info = ActivityManager.MemoryInfo()
                checkNotNull(context.getSystemService(ActivityManager::class.java)).getMemoryInfo(info)
                minimumAvailable = minOf(minimumAvailable, info.availMem)
                pssSampledAt = SystemClock.elapsedRealtime()
            }
            peakRss = maxOf(peakRss, rss); peakHwm = maxOf(peakHwm, hwm); return rss to hwm
        }
        fun phase(name: String) = synchronized(lock) {
            val (rss, hwm) = readRss(); val start = SystemClock.elapsedRealtime(); val pss = Debug.getPss() * 1024
            val info = ActivityManager.MemoryInfo(); checkNotNull(context.getSystemService(ActivityManager::class.java)).getMemoryInfo(info)
            peakPss = maxOf(peakPss, pss); minimumAvailable = minOf(minimumAvailable, info.availMem)
            pssSampledAt = SystemClock.elapsedRealtime()
            phases += Phase(name, rss, hwm, pss, Debug.getNativeHeapAllocatedSize(),
                Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory(), info.availMem, SystemClock.elapsedRealtime() - start)
        }
        fun summary(): JSONObject = synchronized(lock) {
            JSONObject().put("normal_application_and_ui_included", true).put("rss_interval_ms", 250)
                .put("rss_samples", samples).put("peak_sampled_rss_bytes", peakRss).put("process_hwm_bytes", peakHwm)
                .put("pss_interval_ms", 2_000).put("peak_sampled_pss_bytes", peakPss)
                .put("minimum_observed_available_bytes", if (minimumAvailable == Long.MAX_VALUE) JSONObject.NULL else minimumAvailable)
                .put("sampler_failure", failure ?: JSONObject.NULL).put("phase_samples", JSONArray().also { array -> phases.forEach { p ->
                    array.put(JSONObject().put("phase", p.name).put("rss_bytes", p.rss).put("hwm_bytes", p.hwm).put("pss_bytes", p.pss)
                        .put("native_heap_bytes", p.native).put("managed_heap_bytes", p.managed).put("available_bytes", p.available)
                        .put("pss_read_ms", p.pssReadMs))
                } }).put("limits", "Own-process PSS sampled during work and freshly requested at boundaries; samples may miss bursts or cache; no OS cap or sustained leak conclusion. Fixed-zero bridge_worker_threads does not count GGML threads.")
        }
        override fun close() { running.set(false); worker?.interrupt(); worker?.join(3000); check(worker?.isAlive != true) }
    }

    companion object {
        private val PICKER_ACTIONS = setOf("android.provider.action.PICK_IMAGES", "androidx.activity.result.contract.action.PICK_IMAGES",
            "com.google.android.gms.provider.action.PICK_IMAGES", Intent.ACTION_OPEN_DOCUMENT, Intent.ACTION_GET_CONTENT)
    }
}
