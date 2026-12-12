package com.example.meowmba.ui.companion

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.CancellationSignal
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.meowmba.BuildConfig
import com.example.meowmba.core.agent.*
import com.example.meowmba.core.agent.bundles.*
import com.example.meowmba.core.attach.ChatAttachmentRouting
import com.example.meowmba.core.attach.ChatImageHandoff
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

private enum class Lfm3MediaOperation(val label: String, val capability: Lfm3Capability) {
    IMAGE("Describe image", Lfm3Capability.VISION_INPUT),
    TRANSCRIBE("Transcribe WAV", Lfm3Capability.AUDIO_INPUT),
    SPEAK("Speak text", Lfm3Capability.AUDIO_OUTPUT),
}
private data class Lfm3UiImage(val rgb: ByteArray, val width: Int, val height: Int)
private data class Lfm3PickerTicket(val kind: Lfm3MediaOperation, val epoch: Long)

/** A separate, ephemeral QA destination. Results never enter agent routing,
 * owner chat history, saved state, backups or a configured cloud provider. */
@Composable
internal fun Lfm3MediaDialog(spec: Lfm3BundleSpec, initialImage: ChatImageHandoff.Ticket? = null,
                            onChooseAnotherModel: (() -> Unit)? = null, onDismiss: () -> Unit) {
    val context = LocalContext.current.applicationContext
    com.example.meowmba.core.agent.LocalInferenceRuntimeProfile.requirePackage(context.packageName)
    val scope = rememberCoroutineScope()
    val media = remember(context) { Lfm3MediaQa(context) }
    val lifetime = remember(context, media) { Lfm3MediaUiLifetime(context, media) }
    val operations = remember(spec.id) { Lfm3MediaOperation.entries.filter { it.capability in spec.capabilities } }
    var selected by remember(spec.id) { mutableStateOf(operations.first()) }
    var image by remember { mutableStateOf<Lfm3UiImage?>(null) }
    var wav by remember { mutableStateOf<ByteArray?>(null) }
    var prompt by remember { mutableStateOf("Describe this image briefly. Do not invent details.") }
    var speech by remember { mutableStateOf("") }
    var acknowledged by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(true) }
    var phase by remember { mutableStateOf("Choose an operation and input. Nothing runs until Run locally.") }
    var answer by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var speechFile by remember { mutableStateOf<File?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var stopping by remember { mutableStateOf(false) }
    var dismissAfterStop by remember { mutableStateOf(false) }
    var chooseAfterStop by remember { mutableStateOf(false) }
    val currentJob by rememberUpdatedState(job)
    DisposableEffect(lifetime) { onDispose { lifetime.dispose(currentJob) } }
    LaunchedEffect(lifetime, initialImage?.id) {
        val request = lifetime.epoch.incrementAndGet()
        // Track preparation just like picker decoding: Stop/dismiss must await
        // the bounded reader, not merely hide a still-running decoder.
        val preparation = scope.launch {
            try {
                if (!Lfm3MediaUiLifetime.retryPendingOnce()) {
                    if (lifetime.current(request)) error = "Earlier local cleanup is still pending. It will be retried once when this screen is next opened."
                }
                initialImage?.let { ticket ->
                    if (lifetime.current(request)) {
                        selected = Lfm3MediaOperation.IMAGE
                        acknowledged = false
                        prompt = ticket.request.prompt
                        phase = "Reading the shared image locally. No model has received it."
                    }
                    when (val loaded = ChatAttachmentRouting.load(ticket.request) { readLfm3Image(context, Uri.parse(it), Lfm3MediaProfiles.imageSide(spec)) }) {
                        is ChatAttachmentRouting.Loaded.Ready -> if (lifetime.current(request)) {
                            image = loaded.image; prompt = loaded.prompt
                            phase = "Image ready: ${loaded.image.width} × ${loaded.image.height}. Review the question and choose Run locally."
                        }
                        is ChatAttachmentRouting.Loaded.Failed -> if (lifetime.current(request)) error = loaded.message
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: OutOfMemoryError) {
                if (lifetime.current(request)) error = "The image decoder ran out of memory. Use a smaller still image; nothing was sent to text or cloud chat."
            } catch (_: Exception) {
                if (lifetime.current(request)) error = "The image could not be prepared. Choose it again; nothing was sent to text or cloud chat."
            } finally { if (lifetime.current(request)) busy = false }
        }
        job = preparation
        preparation.join()
    }

    fun stop(dismiss: Boolean = false) {
        if (lifetime.closed.get()) return
        if (dismiss) dismissAfterStop = true
        if (stopping) return
        stopping = true
        lifetime.pendingPicker.set(null)
        val request = lifetime.epoch.incrementAndGet()
        val previous = job
        previous?.cancel()
        lifetime.stopPlayback()
        media.cancelOwned()
        busy = true; phase = "Stopping and waiting for local model release…"
        job = scope.launch {
            try {
                previous?.join()
                if (lifetime.started.get()) media.unloadOwned()
                lifetime.clearSpeech()
                if (lifetime.current(request)) {
                    speechFile = null; answer = ""; error = null
                    phase = "Stopped. The local model is unloaded."
                    if (dismissAfterStop) {
                        if (chooseAfterStop && onChooseAnotherModel != null) onChooseAnotherModel() else onDismiss()
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (lifetime.current(request)) error = "Local cleanup could not finish. Retry Stop before another request."
            } finally { if (lifetime.current(request)) { busy = false; stopping = false } }
        }
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val onBackground by rememberUpdatedState {
        lifetime.stopPlayback()
        // The system picker normally stops this Activity. Keep its one-shot
        // ticket only when no read/inference is active; a genuine background
        // transition otherwise cancels and awaits the existing release path.
        // There is intentionally no ON_START/ON_RESUME inference or playback.
        if (lifetime.pendingPicker.get() == null || busy) stop()
    }
    DisposableEffect(lifecycle, lifetime) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) onBackground()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val ticket = lifetime.pendingPicker.getAndSet(null)
        if (uri != null && !lifetime.closed.get() &&
            (ticket == null || !lifetime.current(ticket.epoch) || ticket.kind != selected || busy)) {
            error = "That file selection expired when this QA session changed. Choose the file again."
        } else if (uri != null && ticket != null && !busy && !lifetime.closed.get()) {
            val request = lifetime.epoch.incrementAndGet()
            val kind = ticket.kind
            if (kind == Lfm3MediaOperation.IMAGE) image = null else if (kind == Lfm3MediaOperation.TRANSCRIBE) wav = null
            acknowledged = false; answer = ""
            busy = true; phase = "Reading the selected file within local size limits…"; error = null
            job = scope.launch {
                try {
                    when (kind) {
                        Lfm3MediaOperation.IMAGE -> {
                            val value = readLfm3Image(context, uri, Lfm3MediaProfiles.imageSide(spec))
                            if (lifetime.current(request)) { image = value; phase = "Image ready: ${value.width} × ${value.height}." }
                        }
                        Lfm3MediaOperation.TRANSCRIBE -> {
                            val bytes = readLfm3Document(context, uri, Lfm3Pcm16Wav.MAX_BYTES)
                            val info = Lfm3Pcm16Wav.inspect(bytes)
                            require(info.sampleRate == 16_000) { "Use canonical PCM16 mono WAV at 16000 Hz, at most ten seconds. No resampling is performed." }
                            if (lifetime.current(request)) { wav = bytes; phase = "WAV ready: ${info.durationMillis} ms at ${info.sampleRate} Hz." }
                        }
                        else -> Unit
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { if (lifetime.current(request)) error = failure.message ?: "The file could not be read." }
                catch (_: OutOfMemoryError) {
                    val cleanup = withContext(NonCancellable) { runCatching { LocalInferenceRuntime.releaseIdle() } }
                    if (lifetime.current(request)) error = "The image decoder ran out of memory. " +
                        when {
                            cleanup.getOrNull() == true -> "An idle local AI was unloaded. Use a smaller image."
                            cleanup.isSuccess -> "No idle local AI was released. Use a smaller image."
                            else -> "Local cleanup could not be confirmed. Use Stop and unload before retrying."
                        }
                }
                finally { if (lifetime.current(request)) busy = false }
            }
        }
    }

    fun chooseFile(kind: Lfm3MediaOperation) {
        if (busy || lifetime.closed.get()) return
        val ticket = Lfm3PickerTicket(kind, lifetime.epoch.incrementAndGet())
        lifetime.pendingPicker.set(ticket)
        try {
            picker.launch(if (kind == Lfm3MediaOperation.IMAGE) arrayOf("image/jpeg", "image/png") else arrayOf("audio/wav", "audio/x-wav"))
        } catch (_: Exception) {
            lifetime.pendingPicker.compareAndSet(ticket, null)
            error = "The system file picker could not open. Retry choosing the file."
        }
    }

    fun run() {
        if (busy || !acknowledged || lifetime.closed.get()) return
        if (!lifetime.reserveCleanupSlot()) {
            error = "Earlier local cleanup is still pending. Close and reopen this screen to retry cleanup before generating more media."
            return
        }
        val request = lifetime.epoch.incrementAndGet()
        val kind = selected
        val rgb = image
        val audio = wav
        val inputText = if (kind == Lfm3MediaOperation.SPEAK) speech else prompt
        acknowledged = false
        busy = true; phase = "Waiting for the previous model to release, then running locally…"
        error = null; answer = ""; speechFile = null; lifetime.stopPlayback()
        lifetime.started.set(true)
        job = scope.launch {
            try {
                media.unloadOwned()
                lifetime.clearSpeech()
                currentCoroutineContext().ensureActive()
                val events = when (kind) {
                    Lfm3MediaOperation.IMAGE -> {
                        val value = checkNotNull(rgb) { "Choose a JPEG or PNG first." }
                        media.caption(spec.id, value.rgb, value.width, value.height, inputText, experimentalAcknowledged = true)
                    }
                    Lfm3MediaOperation.TRANSCRIBE -> media.transcribeWav(spec.id, checkNotNull(audio) { "Choose a WAV first." }, experimentalAcknowledged = true)
                    Lfm3MediaOperation.SPEAK -> media.speak(spec.id, inputText, experimentalAcknowledged = true)
                }
                events.collect { event ->
                    // Take ownership before any stale/cancellation check, so a
                    // returned WAV can never escape this screen's cleanup set.
                    if (event is Lfm3MediaQa.Event.SpeechReady) {
                        if (!Lfm3MediaQa.claimSpeech(event.file) { lifetime.ownSpeech(event.file) }) {
                            if (lifetime.current(request)) error = "The local speech result was discarded during cleanup. Retry to generate it again."
                            return@collect
                        }
                    }
                    if (lifetime.current(request)) when (event) {
                        is Lfm3MediaQa.Event.Progress -> phase = event.message
                        is Lfm3MediaQa.Event.PartialText -> { answer += event.text; phase = "Generating locally…" }
                        is Lfm3MediaQa.Event.CompletedText -> {
                            answer = event.text
                            phase = if (event.metrics.limited) "Incomplete local result (${event.metrics.finishReason})." else "Local text result ready."
                        }
                        is Lfm3MediaQa.Event.SpeechReady -> {
                            speechFile = event.file
                            phase = (if (event.complete) "Speech ready" else "Incomplete speech: local generation limit reached") +
                                " (${event.info.durationMillis} ms). Playback starts only when you press Play."
                        }
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: OutOfMemoryError) { if (lifetime.current(request)) error = "Local media ran out of memory. Stop and retry later; no cloud fallback was used." }
            catch (_: LinkageError) { if (lifetime.current(request)) error = "This QA installation does not contain the required local media runtime." }
            catch (failure: Exception) { if (lifetime.current(request)) error = failure.message ?: "Local media could not finish. Retry with a shorter input." }
            finally {
                // Keep release acknowledgement outside cancellation and before
                // re-enabling Run, switching operation or dismissing this UI.
                withContext(NonCancellable) {
                    try { media.unloadOwned() }
                    catch (_: Exception) { if (lifetime.current(request)) error = "The model could not fully unload. Retry Stop." }
                }
                if (lifetime.current(request)) busy = false
            }
        }
    }

    Dialog(onDismissRequest = { stop(dismiss = true) }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxWidth().fillMaxHeight(.94f).padding(12.dp), shape = MaterialTheme.shapes.large) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Experimental local media", style = MaterialTheme.typography.headlineSmall)
                Text(spec.label, style = MaterialTheme.typography.titleMedium)
                LocalAiMemoryOverview()
                if (onChooseAnotherModel != null) {
                    OutlinedButton(onClick = { chooseAfterStop = true; stop(dismiss = true) }) { Text("Choose another local vision model") }
                }
                Text("These media paths are wired for QA, but their accuracy, peak memory and playback have not been verified on this phone. They do not use your cloud provider or upload selected media.", style = MaterialTheme.typography.bodySmall)
                Text("Provisional cold admission: ${Lfm3MediaMemoryPolicy.coldFreeBytes(spec) / (1024 * 1024)} MiB available RAM. This unmeasured budget is not a guarantee against OOM. Only one local model bundle is resident.", style = MaterialTheme.typography.bodySmall)
                operations.forEach { option ->
                    Row(Modifier.fillMaxWidth()) {
                        RadioButton(selected == option, onClick = {
                            lifetime.pendingPicker.set(null)
                            lifetime.epoch.incrementAndGet()
                            selected = option; image = null; wav = null; answer = ""; speechFile = null; acknowledged = false
                            lifetime.stopPlayback(); scope.launch {
                                try { lifetime.clearSpeech() }
                                catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) { error = "Generated speech could not be removed. Retry Stop and unload." }
                            }
                        }, enabled = !busy)
                        Text(option.label, Modifier.padding(top = 12.dp))
                    }
                }
                when (selected) {
                    Lfm3MediaOperation.IMAGE -> {
                        OutlinedButton(onClick = { chooseFile(Lfm3MediaOperation.IMAGE) }, enabled = !busy) { Text("Choose still JPEG or PNG") }
                        Text("Up to 8 MiB and 16 megapixels; reduced to ${Lfm3MediaProfiles.imageSide(spec)} pixels per side. Image orientation follows the stored pixels. Export a rotated still image if needed.", style = MaterialTheme.typography.bodySmall)
                        OutlinedTextField(prompt, { prompt = it; acknowledged = false }, label = { Text("Image question") }, enabled = !busy, modifier = Modifier.fillMaxWidth())
                    }
                    Lfm3MediaOperation.TRANSCRIBE -> {
                        OutlinedButton(onClick = { chooseFile(Lfm3MediaOperation.TRANSCRIBE) }, enabled = !busy) { Text("Choose PCM WAV") }
                        Text("Canonical PCM16 mono WAV at 16000 Hz, at most ten seconds. Compressed audio, extra chunks and resampling are not supported. No microphone recording.", style = MaterialTheme.typography.bodySmall)
                    }
                    Lfm3MediaOperation.SPEAK -> OutlinedTextField(speech, { speech = it; acknowledged = false }, label = { Text("Short text to speak") }, enabled = !busy, modifier = Modifier.fillMaxWidth())
                }
                Text("The selected document provider may fetch the file you choose. Meow reads it once without persistent access. This screen keeps inputs and results only for this session.", style = MaterialTheme.typography.bodySmall)
                Row {
                    Checkbox(acknowledged, { acknowledged = it }, enabled = !busy)
                    Text("I understand this local QA feature is unverified and want to process this input.", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.bodySmall)
                }
                Button(onClick = ::run, enabled = !busy && acknowledged && when (selected) {
                    Lfm3MediaOperation.IMAGE -> image != null && prompt.isNotBlank()
                    Lfm3MediaOperation.TRANSCRIBE -> wav != null
                    Lfm3MediaOperation.SPEAK -> speech.isNotBlank()
                }) { Text("Run locally") }
                Text(phase, style = MaterialTheme.typography.bodySmall)
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (answer.isNotEmpty()) Text(answer)
                speechFile?.let { file ->
                    OutlinedButton(onClick = {
                        val request = lifetime.epoch.get()
                        try { lifetime.play(file,
                            completed = { if (lifetime.current(request)) phase = "Playback finished." },
                            failed = { if (lifetime.current(request)) error = "The generated WAV could not be played." }) }
                        catch (_: Exception) { error = "The generated WAV could not be played." }
                    }, enabled = !busy) { Text("Play speech") }
                    OutlinedButton(onClick = { lifetime.stopPlayback() }) { Text("Stop playback") }
                    TextButton(onClick = {
                        lifetime.stopPlayback(); speechFile = null
                        scope.launch {
                            try { lifetime.clearSpeech() }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { error = "Generated speech could not be removed. Retry Stop and unload." }
                        }
                    }, enabled = !busy) { Text("Remove generated speech") }
                }
                Text("No live microphone, video, realtime conversation or combined image-and-audio request is exposed in this QA increment.", style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { stop() }, enabled = busy || lifetime.started.get()) { Text("Stop and unload") }
                Button(onClick = { stop(dismiss = true) }) { Text("Done") }
            }
        }
    }
}

/** Independent disposal cleanup survives composition cancellation. Only files
 * handed back by this screen's local speech request enter its deletion set. */
private class Lfm3MediaUiLifetime(private val context: Context, private val media: Lfm3MediaQa) {
    val epoch = AtomicLong()
    val closed = AtomicBoolean()
    val started = AtomicBoolean()
    val pendingPicker = AtomicReference<Lfm3PickerTicket?>()
    private val player = AtomicReference<MediaPlayer?>()
    private val speech = ConcurrentHashMap.newKeySet<File>()
    private val pendingCleanup = AtomicBoolean()
    private val recovering = AtomicBoolean()
    private val disposedJob = AtomicReference<Job?>()
    /** Reserve before inference, so a later cleanup failure always has a bounded
     * process-owned home. Refuse new work rather than evicting an older owner. */
    fun reserveCleanupSlot(): Boolean = synchronized(owners) {
        if (this in owners) true else if (owners.size >= MAX_OWNERS) false else { owners += this; true }
    }
    fun current(request: Long) = !closed.get() && epoch.get() == request
    fun ownSpeech(file: File) { speech += file }
    fun stopPlayback() { player.getAndSet(null)?.let { runCatching { it.stop() }; it.release() } }
    fun play(file: File, completed: () -> Unit, failed: () -> Unit) {
        check(!closed.get() && file in speech)
        stopPlayback()
        val value = MediaPlayer()
        player.set(value)
        try {
            value.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            value.setDataSource(file.path)
            value.setOnPreparedListener { if (!closed.get() && player.get() === value) it.start() }
            value.setOnCompletionListener { if (player.compareAndSet(value, null)) { it.release(); completed() } }
            value.setOnErrorListener { _, _, _ ->
                if (player.compareAndSet(value, null)) { value.release(); if (!closed.get()) failed() }
                true
            }
            value.prepareAsync()
        } catch (error: Throwable) { if (player.compareAndSet(value, null)) value.release(); throw error }
    }
    suspend fun clearSpeech() {
        // Snapshot before dispatch: a delayed old cleanup must never capture a
        // future request's newly returned file.
        val files = speech.toList()
        withContext(Dispatchers.IO) { files.forEach { file -> Lfm3MediaQa.deleteSpeech(context, file); speech.remove(file) } }
    }
    fun dispose(job: Job?) {
        if (!closed.compareAndSet(false, true)) return
        pendingPicker.set(null); epoch.incrementAndGet(); stopPlayback(); job?.cancel(); media.cancelOwned()
        disposedJob.set(job)
        cleanup.launch { cleanupDisposed() }
    }
    private suspend fun cleanupDisposed(): Boolean {
        if (!recovering.compareAndSet(false, true)) return false
        try {
            disposedJob.get()?.join()
            disposedJob.set(null)
            if (started.get()) media.unloadOwned()
            clearSpeech()
            disposedJob.set(null); pendingCleanup.set(false)
            synchronized(owners) { owners.remove(this) }
            return true
        } catch (cancelled: CancellationException) {
            pendingCleanup.set(true)
            throw cancelled
        } catch (_: Exception) {
            // Failed native close keeps its pool owner; failed file removal
            // keeps the exact owned UUID in speech. Never let this exception
            // escape a SupervisorJob child into Android's uncaught handler.
            pendingCleanup.set(true)
            return false
        } finally { recovering.set(false) }
    }
    companion object {
        private const val MAX_OWNERS = 8
        private val owners = linkedSetOf<Lfm3MediaUiLifetime>()
        private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        /** One bounded pass per explicit media UI entry; no timer, directory
         * scan, deletion sweep, automatic playback or repeated retry loop. */
        suspend fun retryPendingOnce(): Boolean {
            val pending = synchronized(owners) { owners.filter { it.closed.get() && it.pendingCleanup.get() } }
            var complete = true
            for (owner in pending) if (!owner.cleanupDisposed()) complete = false
            return complete
        }
    }
}

@OptIn(InternalCoroutinesApi::class)
private suspend fun readLfm3Document(context: Context, uri: Uri, limit: Int): ByteArray = withContext(Dispatchers.IO) {
    require(uri.scheme == "content") { "Choose a document from the system picker." }
    val coroutine = currentCoroutineContext()
    val signal = CancellationSignal()
    val active = AtomicReference<InputStream?>()
    val cancellation = coroutine[Job]?.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { failure ->
        if (failure != null) { signal.cancel(); runCatching { active.getAndSet(null)?.close() } }
    }
    try {
        coroutine.ensureActive()
        val descriptor = context.contentResolver.openAssetFileDescriptor(uri, "r", signal)
            ?: error("The document provider did not open the selected file.")
        val input = try { descriptor.createInputStream() }
        catch (failure: Throwable) { descriptor.close(); throw failure }
        active.set(input)
        input.use {
            coroutine.ensureActive()
            Lfm3MediaUiInputs.readBounded(it, limit) { coroutine.ensureActive() }
        }
    }
    catch (error: Exception) { coroutine.ensureActive(); throw error }
    finally { cancellation?.dispose(); runCatching { active.getAndSet(null)?.close() } }
}

private suspend fun readLfm3Image(context: Context, uri: Uri, maximumSide: Int = 384): Lfm3UiImage = withContext(Dispatchers.IO) {
    require(maximumSide == 256 || maximumSide == 384)
    val bytes = readLfm3Document(context, uri, Lfm3MediaUiInputs.MAX_IMAGE_BYTES)
    Lfm3MediaUiInputs.requireStillImage(bytes)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val sample = Lfm3MediaUiInputs.imageSample(bounds.outWidth, bounds.outHeight)
    currentCoroutineContext().ensureActive()
    var decoded: Bitmap? = null
    var scaled: Bitmap? = null
    try {
        decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
            inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888; inScaled = false
        }) ?: error("The JPEG or PNG could not be decoded.")
        require(decoded.width in 1..Lfm3MediaUiInputs.MAX_DECODED_SIDE && decoded.height in 1..Lfm3MediaUiInputs.MAX_DECODED_SIDE &&
            decoded.allocationByteCount <= Lfm3MediaUiInputs.MAX_DECODED_BYTES) { "The decoded image exceeds the local pixel limit." }
        currentCoroutineContext().ensureActive()
        val factor = minOf(1.0, maximumSide.toDouble() / maxOf(decoded.width, decoded.height))
        scaled = Bitmap.createScaledBitmap(decoded, maxOf(1, (decoded.width * factor).roundToInt()), maxOf(1, (decoded.height * factor).roundToInt()), true)
        val width = scaled.width; val height = scaled.height
        val pixels = IntArray(width * height)
        scaled.getPixels(pixels, 0, width, 0, 0, width, height)
        val rgb = ByteArray(width * height * 3)
        pixels.forEachIndexed { index, pixel ->
            rgb[index * 3] = (pixel ushr 16).toByte(); rgb[index * 3 + 1] = (pixel ushr 8).toByte(); rgb[index * 3 + 2] = pixel.toByte()
        }
        currentCoroutineContext().ensureActive()
        if (maximumSide == 256) {
            val square = Lfm3MediaUiInputs.squareRgb(rgb, width, height)
            currentCoroutineContext().ensureActive()
            Lfm3UiImage(square, 256, 256)
        } else Lfm3UiImage(rgb, width, height)
    } finally { if (scaled !== decoded) scaled?.recycle(); decoded?.recycle() }
}
