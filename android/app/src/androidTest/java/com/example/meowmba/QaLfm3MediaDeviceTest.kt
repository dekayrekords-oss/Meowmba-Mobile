package com.example.meowmba

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.meowmba.core.agent.Lfm3MediaMemoryPolicy
import com.example.meowmba.core.agent.Lfm3MediaQa
import com.example.meowmba.core.agent.Lfm3Native
import com.example.meowmba.core.agent.Lfm3Pcm16Wav
import com.example.meowmba.core.agent.Lfm3QaChat
import com.example.meowmba.core.agent.LocalInferenceRuntime
import com.example.meowmba.core.agent.bundles.Lfm3BundleRegistry
import com.example.meowmba.core.agent.bundles.Lfm3BundleSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID

/** Synthetic adapter acceptance only. No Activity, preferences, owner content,
 * recorder, playback, download, cloud call or permission operation. Run one
 * selected method/case per isolated AuditAcceptanceRunner invocation. Native
 * open may remain synchronous until publication; timeouts are not an OS cap. */
@RunWith(AndroidJUnit4::class)
class QaLfm3MediaDeviceTest {
    @Test fun preflightAndMalformedInputs(): Unit = runBlocking {
        runHarness("preflight") { harness ->
            val adapter = Lfm3MediaQa(harness.context)
            val before = diagnostic()
            val rows = JSONArray()
            suspend fun refused(id: String, call: () -> Flow<Lfm3MediaQa.Event>) {
                var refusal: Throwable? = null
                var emitted = false
                try { call().collect { emitted = true } }
                catch (error: IllegalArgumentException) { refusal = error }
                catch (error: IllegalStateException) { refusal = error }
                check(!emitted) { "$id emitted a media result before refusal" }
                checkNotNull(refusal) { "$id was not refused" }
                val after = diagnostic()
                assertEquals("$id must not allocate a model", before.getLong("opened"), after.getLong("opened"))
                assertEquals(0, after.getInt("live_handles"))
                assertEquals(false, after.getBoolean("opening"))
                rows.put(JSONObject().put("id", id).put("status", "PASS_REFUSED_BEFORE_MODEL_OPEN")
                    .put("error_type", refusal.javaClass.name).put("message", refusal.message))
            }
            refused("rgb_dimensions") { adapter.caption(Lfm3BundleRegistry.VISION.id, byteArrayOf(0), 385, 1, experimentalAcknowledged = true) }
            refused("rgb_size") { adapter.caption(Lfm3BundleRegistry.VISION.id, byteArrayOf(0), 1, 1, experimentalAcknowledged = true) }
            refused("blank_caption_prompt") { adapter.caption(Lfm3BundleRegistry.VISION.id, byteArrayOf(0, 0, 0), 1, 1, " ", true) }
            refused("audio_nan") { adapter.transcribe(Lfm3BundleRegistry.AUDIO.id, floatArrayOf(Float.NaN), 16000, true) }
            refused("audio_rate_zero") { adapter.transcribe(Lfm3BundleRegistry.AUDIO.id, floatArrayOf(0f), 0, true) }
            refused("audio_rate_24k") { adapter.transcribe(Lfm3BundleRegistry.AUDIO.id, floatArrayOf(0f), 24000, true) }
            refused("wav_truncated") { adapter.transcribeWav(Lfm3BundleRegistry.AUDIO.id, ByteArray(41), true) }
            refused("wav_stereo") { adapter.transcribeWav(Lfm3BundleRegistry.AUDIO.id, wav(channels = 2), true) }
            refused("wav_rate_24k") { adapter.transcribeWav(Lfm3BundleRegistry.AUDIO.id, wav(rate = 24000), true) }
            refused("wav_over_ten_seconds") { adapter.transcribeWav(Lfm3BundleRegistry.AUDIO.id, wav(samples = 160001), true) }
            refused("blank_speech") { adapter.speak(Lfm3BundleRegistry.AUDIO.id, " ", true) }
            refused("missing_experimental_acknowledgement") { adapter.speak(Lfm3BundleRegistry.AUDIO.id, PHRASE, false) }
            refused("unknown_bundle") { adapter.speak("qa-not-a-real-bundle", PHRASE, true) }
            harness.report.put("malformed_inputs", rows)
                .put("rate_24k_note", "ASR raw PCM and WAV adapters refuse 24000Hz before model allocation; generic WAV inspection retains TTS-output rate support.")
            val bundles = JSONArray()
            for (spec in MEDIA) {
                val snapshot = memory(harness.context)
                val available = Lfm3QaChat.store(harness.context).verified(spec) != null
                bundles.put(bundleRow(spec).put("complete_bundle_verified", available)
                    .put("memory_at_check", snapshot).put("cold_admission_allowed", admitted(spec, snapshot)))
                harness.report.put("bundles", bundles)
                harness.persist()
            }
            harness.report.put("status", "PASS_PREFLIGHT_AND_MALFORMED_INPUTS")
        }
    }

    /** Copies only an explicitly transferred, complete pinned local bundle into
     * the normal atomic store. Never downloads, deletes an existing bundle or
     * replaces a corrupt destination. Existing valid content returns unchanged.
     * Requires -e bundle_id exactly one MEDIA id and -e fixture_uuid UUIDv4. */
    @Test fun prepareTransferredBundle(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val id = checkNotNull(args.getString("bundle_id")) { "Explicit media bundle_id required" }
        val spec = checkNotNull(MEDIA.singleOrNull { it.id == id }) { "Only a pinned optional media bundle may be prepared" }
        runHarness("prepare_transferred_bundle") { harness ->
            val store = Lfm3QaChat.store(harness.context)
            harness.report.put("bundle", bundleRow(spec)).put("network_or_cloud_called_by_harness", false)
            LocalInferenceRuntime.withReleasedBundleFiles {
                val existing = store.verified(spec)
                val verified = if (existing != null) {
                    harness.report.put("preparation", "EXISTING_VALID_UNCHANGED")
                    existing
                } else {
                    // Do not repair or remove an existing QA bundle merely to
                    // obtain an acceptance result. Root can report it separately.
                    check(!Files.exists(store.directoryFor(spec).toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        "Existing unverified bundle left untouched; no repair/delete authorized by this fixture"
                    }
                    val fixture = fixtureDirectory(harness.context, checkNotNull(args.getString("fixture_uuid")))
                    val bundles = File(fixture, "bundles")
                    check(!Files.isSymbolicLink(bundles.toPath()) && bundles.isDirectory && bundles.canonicalFile.parentFile == fixture.canonicalFile)
                    val input = File(bundles, spec.id)
                    check(!Files.isSymbolicLink(input.toPath()) && input.isDirectory && input.canonicalFile.parentFile == bundles.canonicalFile)
                    check(input.list()?.toSet() == spec.files.map { it.name }.toSet()) { "Transferred bundle must contain exactly its pinned companion set" }
                    for (entry in spec.files) {
                        val file = File(input, entry.name)
                        check(safeFixture(file, input, entry.bytes) && file.length() == entry.bytes) {
                            "Transferred bundle file is missing, linked, incorrectly sized or outside its pinned directory"
                        }
                    }
                    store.install(spec, source = { entry ->
                        val file = File(input, entry.name)
                        check(entry in spec.files && safeFixture(file, input, entry.bytes) && file.length() == entry.bytes)
                        file.inputStream()
                    }).also { harness.report.put("preparation", "PINNED_LOCAL_BUNDLE_ATOMICALLY_VERIFIED_AND_INSTALLED") }
                }
                check(verified.spec.fingerprint == spec.fingerprint)
                checkNotNull(store.verified(spec)) { "Final pinned bundle verification failed" }
                harness.report.put("verified_files", JSONArray(spec.files.map { entry ->
                    JSONObject().put("name", entry.name).put("bytes", entry.bytes).put("sha256", entry.sha256).put("role", entry.role.name)
                })).put("verified_fingerprint", verified.spec.fingerprint)
                    .put("bundle_prepared_from_local_transfer", existing == null)
                    .put("models_downloaded_or_replaced", false)
                    .put("status", "PASS_COMPLETE_PINNED_BUNDLE_PREPARATION")
            }
        }
    }

    /** Requires -e case one of the six CASES and -e fixture_uuid canonical UUID.
     * ASR additionally requires -e speech_sha256 and -e expected_transcript for
     * independent qa-speech-16k.wav. This never uses generated TTS as ASR proof. */
    @Test fun oneCase(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val selected = args.getString("case") ?: error("Explicit media case required")
        check(selected in CASES) { "Unknown media case" }
        runHarness(selected) { harness ->
            val spec = when {
                selected.startsWith("vision_") -> Lfm3BundleRegistry.VISION
                selected.startsWith("audio_") -> Lfm3BundleRegistry.AUDIO
                else -> Lfm3BundleRegistry.OMNI
            }
            harness.report.put("bundle", bundleRow(spec))
            val snapshot = memory(harness.context)
            harness.report.put("admission_memory", snapshot)
            if (!admitted(spec, snapshot)) throw Blocked("ADMISSION_REFUSED", "Fixed cold RAM/thermal policy refused; no model was opened")
            if (Lfm3QaChat.store(harness.context).verified(spec) == null) {
                throw Blocked("BLOCKED_MISSING_VERIFIED_BUNDLE", "Install the complete pinned bundle through the approved preparation route first")
            }
            // Verification can warm file cache and consumes time. The actual
            // adapter performs its unchanged admission again before allocation.
            val adapter = Lfm3MediaQa(harness.context)
            val fixture = fixtureDirectory(harness.context, checkNotNull(args.getString("fixture_uuid")))
            val flow = when {
                selected.endsWith("_image") -> {
                    val file = File(fixture, "qa-shapes.png")
                    check(safeFixture(file, fixture, 2 * MIB) && sha(file.readBytes()) == SHAPES_SHA) { "Synthetic image fixture identity mismatch" }
                    harness.report.put("fixture_sha256", SHAPES_SHA)
                        .put("image_ground_truth", "White background; red square left, blue circle right")
                        .put("image_input", "Procedural packed RGB exactly matching the independently hashed PNG geometry; UI decoder/picker not exercised")
                    adapter.caption(spec.id, shapesRgb(), 384, 256, experimentalAcknowledged = true)
                }
                selected.endsWith("_asr") -> {
                    val expectedSha = checkNotNull(args.getString("speech_sha256"))
                    check(expectedSha.matches(Regex("[0-9a-f]{64}")))
                    val expectedTranscript = checkNotNull(args.getString("expected_transcript"))
                    check(expectedTranscript.length in 1..400 && expectedTranscript.isNotBlank()) { "Explicit independent speech ground truth must be nonblank and bounded to400characters" }
                    val file = File(fixture, "qa-speech-16k.wav")
                    check(safeFixture(file, fixture, Lfm3Pcm16Wav.MAX_BYTES.toLong())) { "Synthetic independent speech fixture unavailable" }
                    val bytes = file.readBytes()
                    check(sha(bytes) == expectedSha) { "Independent speech fixture hash mismatch" }
                    val info = Lfm3Pcm16Wav.inspect(bytes)
                    check(info.sampleRate == 16000 && info.durationMillis in 1..10000)
                    harness.report.put("fixture_sha256", expectedSha).put("expected_phrase", expectedTranscript)
                        .put("asr_fixture_scope", "Independently prepared speech with explicit bounded ground truth; not this model's TTS or silence")
                    adapter.transcribeWav(spec.id, bytes, true)
                }
                else -> {
                    harness.report.put("speech_text", PHRASE).put("playback", "UNRUN; no automatic or harness playback")
                    adapter.speak(spec.id, PHRASE, true)
                }
            }
            val events = JSONArray()
            val started = SystemClock.elapsedRealtime()
            var firstPublicMs: Long? = null
            var terminal = false
            var speechOwned: File? = null
            try {
                flow.collect { event ->
                    when (event) {
                        is Lfm3MediaQa.Event.Progress ->
                            events.put(JSONObject().put("kind", "app_progress").put("message", event.message))
                        is Lfm3MediaQa.Event.PartialText -> {
                            if (firstPublicMs == null) firstPublicMs = SystemClock.elapsedRealtime() - started
                            events.put(JSONObject().put("kind", "public_partial").put("text", event.text))
                        }
                        is Lfm3MediaQa.Event.CompletedText -> {
                            check(!terminal); terminal = true
                            harness.report.put("answer", event.text).put("finish_reason", event.metrics.finishReason)
                                .put("complete", event.metrics.complete)
                            if (selected.endsWith("_asr")) {
                                harness.report.put("exact_normalized_phrase_match", normalize(event.text) == normalize(harness.report.getString("expected_phrase")))
                            } else harness.report.put("caption_semantic_quality", "MANUAL_REVIEW_REQUIRED")
                            events.put(JSONObject().put("kind", "completed_text"))
                        }
                        is Lfm3MediaQa.Event.SpeechReady -> {
                            // Synchronous registration before any suspension or
                            // further work is the output ownership handoff.
                            check(Lfm3MediaQa.claimSpeech(event.file) { speechOwned = event.file })
                            check(!terminal); terminal = true
                            val bytes = event.file.readBytes()
                            val info = Lfm3Pcm16Wav.inspect(bytes)
                            check(event.complete && info == event.info && info.durationMillis in 1..10000) { "Capped/inconsistent speech is not complete playback" }
                            val target = File(harness.folder, "synthetic-speech-output.wav")
                            check(target.createNewFile()); target.writeBytes(bytes)
                            harness.report.put("speech_output", JSONObject().put("file", target.name).put("bytes", bytes.size)
                                .put("sha256", sha(bytes)).put("sample_rate", info.sampleRate).put("duration_ms", info.durationMillis)
                                .put("complete", event.complete).put("finish_reason", event.metrics.finishReason)
                                .put("intelligibility", "UNRUN; external listening required"))
                            events.put(JSONObject().put("kind", "speech_ready_claimed"))
                        }
                    }
                }
                check(terminal) { "Flow ended without a public terminal result" }
                harness.report.put("status", if (selected.endsWith("_asr") &&
                    !harness.report.optBoolean("exact_normalized_phrase_match")) "FAIL_ASR_PHRASE_MISMATCH" else "PASS_ADAPTER_OUTPUT_QUALITY_REVIEW_REQUIRED")
            } finally {
                speechOwned?.let { Lfm3MediaQa.deleteSpeech(harness.context, it) }
                harness.report.put("events", events).put("elapsed_ms", SystemClock.elapsedRealtime() - started)
                    .put("first_public_ms", firstPublicMs ?: JSONObject.NULL)
                    .put("native_metrics", Lfm3MediaQa.lastMetrics?.let(::JSONObject) ?: JSONObject.NULL)
                    .put("claimed_cache_output_deleted", speechOwned?.exists() != true)
            }
        }
    }

    private class Blocked(val status: String, message: String) : RuntimeException(message)
    private class Harness(val context: Context, val folder: File, val report: JSONObject) {
        fun persist() { File(folder, "report.json").writeText(report.toString(2)) }
    }

    private suspend fun runHarness(profile: String, body: suspend (Harness) -> Unit) {
        val context = Qa229DeviceGuard.requireTarget()
        check(context.applicationContext.javaClass == Application::class.java) { "Isolated plain AuditAcceptanceRunner Application required" }
        check(BuildConfig.QA_LFM3_CHAT)
        val root = checkNotNull(context.getExternalFilesDir(null)).canonicalFile
        val folder = File(root, "qa-lfm3-media-report-${UUID.randomUUID()}")
        check(folder.parentFile == root && folder.mkdir())
        val report = JSONObject().put("status", "STARTED").put("profile", profile).put("package", context.packageName)
            .put("pid", Process.myPid()).put("uid", Process.myUid()).put("started_elapsed_ms", SystemClock.elapsedRealtime())
            .put("scope", "Synthetic real media adapter, isolated Application; no normal UI/picker/playback proof")
            .put("network_or_cloud_called_by_harness", false).put("owner_content_read", false)
            .put("permissions_or_settings_changed", false).put("models_downloaded_or_replaced", false)
            .put("context_tokens", Lfm3MediaQa.CONTEXT_TOKENS).put("cpu_threads", Lfm3MediaQa.THREADS)
            .put("memory_limits", "Unchanged provisional product cold gates and sampled900MiB/MODERATE ongoing monitor; not OS allocation cap")
        val harness = Harness(context, folder, report)
        harness.persist()
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("QA_MEDIA_PID", Process.myPid().toString()); putString("QA_MEDIA_UID", Process.myUid().toString())
            putString("QA_MEDIA_START_TICKS", File("/proc/self/stat").readText().substringAfterLast(") ").trim().split(' ')[19])
            putString("QA_MEDIA_REPORT_PATH", File(folder, "report.json").absolutePath)
        })
        val samples = mutableListOf<JSONObject>()
        var failure: Throwable? = null
        var blocked: Blocked? = null
        var touchedRuntime = false
        try {
            if (LocalInferenceRuntime.isGenerating) throw Blocked("BLOCKED_EXISTING_GENERATION", "Existing QA generation left untouched")
            // Initialize only the adapter's cache-owner reference. Unload the
            // idle test-process lease before checking native registry counts.
            Lfm3MediaQa(context)
            touchedRuntime = true
            Lfm3MediaQa.unload()
            report.put("native_before", diagnostic())
            withTimeout(120000L) {
                val target = checkNotNull(currentCoroutineContext()[Job])
                val monitor = launch(Dispatchers.Default) {
                    while (isActive) {
                        val sample = memory(context)
                        synchronized(samples) { samples.add(sample) }
                        File(folder, "memory.jsonl").appendText(sample.toString() + "\n")
                        if (sample.getInt("thermal_status") >= PowerManager.THERMAL_STATUS_MODERATE ||
                            sample.getBoolean("low_memory") || sample.getLong("available_bytes") < Lfm3MediaMemoryPolicy.ONGOING_RESERVE_BYTES) {
                            target.cancel(CancellationException("Synthetic media watchdog: thermal/memory safety boundary"))
                            break
                        }
                        delay(1000)
                    }
                }
                try { body(harness) } finally { monitor.cancelAndJoin() }
            }
        } catch (error: Blocked) {
            blocked = error; report.put("status", error.status).put("message", error.message)
        } catch (error: Throwable) {
            failure = error
            report.put("status", "FAIL").put("error_type", error.javaClass.name).put("message", error.message)
                .put("native_metrics", Lfm3MediaQa.lastMetrics?.let(::JSONObject) ?: JSONObject.NULL)
        } finally {
            withContext(NonCancellable) {
                try {
                    if (touchedRuntime) {
                        val releaseAt = SystemClock.elapsedRealtime()
                        Lfm3MediaQa.unload()
                        val after = diagnostic()
                        report.put("unload_ack_ms", SystemClock.elapsedRealtime() - releaseAt).put("native_after", after)
                        assertEquals(0, after.getInt("live_handles")); assertEquals(false, after.getBoolean("opening"))
                        assertEquals(0, after.getInt("bridge_worker_threads"))
                        assertEquals(after.getLong("opened"), after.getLong("closed"))
                    }
                    report.put("cleanup", "PASS; native released; only exact claimed synthetic speech cache output deleted")
                } catch (cleanup: Throwable) {
                    if (failure == null) failure = cleanup else failure!!.addSuppressed(cleanup)
                    report.put("cleanup", "FAIL").put("cleanup_error", cleanup.toString())
                }
                val copy = synchronized(samples) { samples.toList() }
                report.put("memory_samples", JSONArray(copy)).put("finished_elapsed_ms", SystemClock.elapsedRealtime())
                if (copy.isNotEmpty()) report.put("memory_summary", JSONObject()
                    .put("sample_count", copy.size).put("max_rss_bytes", copy.maxOf { it.getLong("rss_bytes") })
                    .put("max_pss_bytes", copy.maxOf { it.getLong("pss_bytes") })
                    .put("min_available_bytes", copy.minOf { it.getLong("available_bytes") })
                    .put("max_thermal_status", copy.maxOf { it.getInt("thermal_status") }))
                harness.persist()
                InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                    putString("QA_MEDIA_RESULT", JSONObject().put("status", report.optString("status"))
                        .put("report_path", File(folder, "report.json").absolutePath).toString())
                })
            }
        }
        failure?.let { throw it }
        blocked?.let { assumeTrue("${it.status}: ${it.message}", false) }
        assertTrue("Explicit failure status", !report.optString("status").startsWith("FAIL"))
    }

    private fun diagnostic(): JSONObject = JSONObject(Lfm3Native.diagnostics(0))
    private fun memory(context: Context): JSONObject {
        val info = ActivityManager.MemoryInfo()
        checkNotNull(context.getSystemService(ActivityManager::class.java)).getMemoryInfo(info)
        val status = File("/proc/self/status").readLines()
        fun kib(name: String): Long = status.firstOrNull { it.startsWith("$name:") }
            ?.substringAfter(':')?.trim()?.substringBefore(' ')?.toLong()?.times(1024) ?: 0
        return JSONObject().put("elapsed_ms", SystemClock.elapsedRealtime()).put("total_bytes", info.totalMem)
            .put("available_bytes", info.availMem).put("low_memory", info.lowMemory)
            .put("rss_bytes", kib("VmRSS")).put("hwm_bytes", kib("VmHWM")).put("pss_bytes", Debug.getPss() * 1024)
            .put("thermal_status", checkNotNull(context.getSystemService(PowerManager::class.java)).currentThermalStatus)
    }
    private fun admitted(spec: Lfm3BundleSpec, snapshot: JSONObject): Boolean =
        snapshot.getInt("thermal_status") < PowerManager.THERMAL_STATUS_MODERATE &&
            Lfm3MediaMemoryPolicy.allows(spec, snapshot.getLong("total_bytes"), snapshot.getLong("available_bytes"), snapshot.getBoolean("low_memory"), false)
    private fun bundleRow(spec: Lfm3BundleSpec): JSONObject = JSONObject().put("id", spec.id)
        .put("repository", spec.repository).put("revision", spec.revision).put("fingerprint", spec.fingerprint)
        .put("runtime_commit", spec.runtime.commit).put("cold_required_bytes", Lfm3MediaMemoryPolicy.coldFreeBytes(spec))
        .put("minimum_total_bytes", Lfm3MediaMemoryPolicy.MIN_TOTAL_BYTES)
    private fun fixtureDirectory(context: Context, uuid: String): File {
        check(UUID.fromString(uuid).let { it.version() == 4 && it.toString() == uuid })
        val root = checkNotNull(context.getExternalFilesDir(null)).canonicalFile
        return File(root, "qa-lfm3-media-$uuid").also {
            check(!Files.isSymbolicLink(it.toPath()) && it.isDirectory && it.canonicalFile.parentFile == root)
        }
    }
    private fun safeFixture(file: File, folder: File, max: Long): Boolean =
        !Files.isSymbolicLink(file.toPath()) && file.isFile && file.canonicalFile.parentFile == folder.canonicalFile && file.length() in 1..max
    private fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun normalize(text: String): String = text.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()
    private fun shapesRgb(): ByteArray = ByteArray(384 * 256 * 3).also { rgb ->
        for (y in 0 until 256) for (x in 0 until 384) {
            val red = x in 32 until 144 && y in 72 until 184
            val blue = (x - 272) * (x - 272) + (y - 128) * (y - 128) <= 56 * 56
            val at = (y * 384 + x) * 3
            rgb[at] = if (blue) 0 else 255.toByte()
            rgb[at + 1] = if (red || blue) 0 else 255.toByte()
            rgb[at + 2] = if (red) 0 else 255.toByte()
        }
    }
    private fun wav(channels: Int = 1, samples: Int = 1, rate: Int = 16000): ByteArray =
        ByteBuffer.allocate(44 + samples * channels * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(capacity() - 8); put("WAVEfmt ".toByteArray()); putInt(16)
            putShort(1); putShort(channels.toShort()); putInt(rate); putInt(rate * 2 * channels)
            putShort((2 * channels).toShort()); putShort(16); put("data".toByteArray()); putInt(capacity() - 44)
        }.array()
    companion object {
        private const val MIB = 1024L * 1024
        private const val PHRASE = "The red square is beside the blue circle."
        private const val SHAPES_SHA = "0f0e8a3b20d71081134fbaed74fbd1403e5c97873eddd2c3d5e2afd4bf40087c"
        private val MEDIA = listOf(Lfm3BundleRegistry.VISION, Lfm3BundleRegistry.AUDIO, Lfm3BundleRegistry.OMNI)
        private val CASES = setOf("vision_image", "omni_image", "audio_asr", "omni_asr", "audio_tts", "omni_tts")
    }
}
