package com.example.meowmba.ui.companion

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
import com.example.meowmba.BuildConfig
import com.example.meowmba.core.agent.BasicChatPolicy
import com.example.meowmba.core.agent.Lfm3QaChat
import com.example.meowmba.core.agent.Lfm3MediaQa
import com.example.meowmba.core.agent.LocalInferenceRuntime
import com.example.meowmba.core.agent.PhoneModelDiscovery
import com.example.meowmba.core.agent.HardwareModelPolicy
import com.example.meowmba.core.agent.bundles.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.util.concurrent.atomic.AtomicLong

/** Explicit QA model management. Opening this dialog does not download, switch
 * providers, request permissions, or send media anywhere. */
@Composable
internal fun Lfm3BundlesDialog(onUseBasic: (() -> Unit)?, onDismiss: () -> Unit) {
    val context = LocalContext.current.applicationContext
    com.example.meowmba.core.agent.LocalInferenceRuntimeProfile.requirePackage(context.packageName)
    val scope = rememberCoroutineScope()
    val store = remember(context) { Lfm3QaChat.store(context) }
    var installed by remember { mutableStateOf(emptySet<String>()) }
    var busyId by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableStateOf<Lfm3BundleProgress?>(null) }
    var message by remember { mutableStateOf("Checking saved bundles…") }
    var error by remember { mutableStateOf<String?>(null) }
    var resident by remember { mutableStateOf(LocalInferenceRuntime.isLoaded) }
    var operation by remember { mutableStateOf<Job?>(null) }
    var details by remember { mutableStateOf<String?>(null) }
    var mediaSpec by remember { mutableStateOf<Lfm3BundleSpec?>(null) }
    var verificationAttempt by remember { mutableStateOf(0) }
    var verifying by remember { mutableStateOf(true) }
    var verificationError by remember { mutableStateOf<String?>(null) }
    var unloadFailed by remember { mutableStateOf(false) }
    val managed = remember(context) { LocalAiManagedModels(context) }
    var pinnedIds by remember { mutableStateOf(managed.pinnedBundleIds()) }
    val choicePrefs = remember(context) { context.getSharedPreferences("local_ai_hardware_v1", android.content.Context.MODE_PRIVATE) }
    val explicitChoices = buildMap {
        put(HardwareModelPolicy.Capability.TEXT, Lfm3BundleRegistry.TEXT.id)
        choicePrefs.getString("explicit_vision_bundle", null)?.let { put(HardwareModelPolicy.Capability.VISION, it) }
    }
    val (ramSnapshot, _) = rememberLocalRamSnapshot()
    val hardwareMemory = ramSnapshot?.system?.let {
        com.example.meowmba.core.agent.HardwareModelPolicy.Memory(rememberedHardwareTotal(context, it.totalBytes),
            it.availableBytes, it.lowMemory, it.thresholdBytes)
    }
    val automaticPlan = hardwareMemory?.let { managed.plan(it, explicitSelections = explicitChoices) }
    val epoch = remember { AtomicLong() }

    LaunchedEffect(store, verificationAttempt) {
        val valid = linkedSetOf<String>()
        verifying = true; verificationError = null; installed = emptySet()
        try {
            for (spec in Lfm3BundleRegistry.all) if (store.verified(spec) != null) {
                valid += spec.id; installed = valid.toSet()
            }
            message = "Bundles stay on this phone. Only one local chat/LFM3 bundle is kept loaded."
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            verificationError = "Some saved bundles could not be verified. Only successfully checked bundles are shown as saved. Retry verification before using another bundle."
            message = "Saved-bundle verification did not finish."
        } finally {
            verifying = false
        }
    }
    LaunchedEffect(Unit) {
        while (isActive) {
            resident = LocalInferenceRuntime.isLoaded || LocalInferenceRuntime.isGenerating
            delay(300)
        }
    }

    fun install(spec: Lfm3BundleSpec) {
        if (busyId != null) return
        val request = epoch.incrementAndGet()
        busyId = spec.id; error = null; progress = null
        message = "Preparing ${spec.label}…"
        operation = scope.launch {
            try {
                Lfm3QaChat.cancelActive()
                Lfm3MediaQa.cancelActive()
                val verified = LocalInferenceRuntime.withReleasedBundleFiles {
                    val source = if (spec.id == Lfm3BundleRegistry.TEXT.id)
                        Lfm3BundleSources.bundledAssets(context, spec, "lfm3/text") else Lfm3BundleSources.pinnedHttpWithPackagedNotices(context, spec)
                    val lastUpdate = AtomicLong()
                    store.install(spec, source) { update ->
                        val now = System.nanoTime()
                        if (now - lastUpdate.get() >= 200_000_000L || update.completedBytes == update.totalBytes) {
                            lastUpdate.set(now)
                            scope.launch { if (epoch.get() == request && busyId == spec.id) progress = update }
                        }
                    }
                }
                if (epoch.get() == request) {
                    installed = installed + spec.id
                    message = "${spec.label} is saved and verified. Installation has not changed your selected AI." +
                        if (verified.retainedBackupDirectory != null) " A previous unusable copy remains in storage because cleanup could not finish." else ""
                }
            } catch (cancelled: CancellationException) {
                if (epoch.get() == request) message = "Installation cancelled. Previously verified bundles were kept."
                throw cancelled
            } catch (_: Exception) {
                if (epoch.get() == request) {
                    error = "Installation could not finish. Check the connection and free storage, then retry."
                    message = "A complete verified bundle is required before use."
                }
            } finally {
                if (epoch.get() == request) { busyId = null; progress = null; resident = LocalInferenceRuntime.isLoaded }
            }
        }
    }

    mediaSpec?.let { selected ->
        Lfm3MediaDialog(selected, onDismiss = { mediaSpec = null })
        return
    }

    Dialog(onDismissRequest = { operation?.cancel(); onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxWidth().fillMaxHeight(.94f).padding(12.dp), shape = MaterialTheme.shapes.large) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Local models on this phone", style = MaterialTheme.typography.headlineSmall)
                LocalAiMemoryOverview()
                Text(if (automaticPlan?.ready == true) "A reviewed fitting text/vision set is ready to prepare."
                    else "Automatic install/cleanup is paused: a complete hardware-tested fitting set is not yet available. Current working models are kept.",
                    style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = {
                    val memory = hardwareMemory ?: return@OutlinedButton
                    if (busyId == null) {
                        busyId = "automatic-set"
                        operation = scope.launch {
                            try {
                                when (managed.prepareAndActivate(memory, explicitSelections = explicitChoices, activate = { request -> LocalAiNativeActivation.run(context, request) })) {
                                    is LocalAiManagedModels.PreparationResult.Blocked -> message = "The fitting set is no longer ready. Existing choices and files were kept."
                                    is LocalAiManagedModels.PreparationResult.Activated -> { message = "Replacement activation succeeded. Eligible superseded optional files were reconciled."; verificationAttempt++ }
                                }
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { error = "Preparation did not complete. No unacknowledged replacement was used to delete working models." }
                            finally { busyId = null }
                        }
                    }
                }, enabled = automaticPlan?.ready == true && busyId == null && !verifying) { Text("Prepare fitting set and reclaim eligible downloads") }
                Text("LFM3-1.7B stays selected for local text chat. Optional vision, audio and omni bundles download when prepared. SmolVLM is a smaller experimental vision candidate, not yet validated for automatic selection.")
                Text("Free storage: ${PhoneModelDiscovery.formatBytes(context.filesDir.usableSpace)}. Keep an additional 512 MiB free while installing.",
                    style = MaterialTheme.typography.bodySmall)
                Text(message, style = MaterialTheme.typography.bodySmall)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                verificationError?.let {
                    Text(it, color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = { verificationAttempt++ }, enabled = !verifying && busyId == null) { Text("Retry saved-bundle verification") }
                }
                if (verifying) Text("Checking saved bundles…", style = MaterialTheme.typography.bodySmall)
                progress?.let {
                    LinearProgressIndicator(progress = { (it.completedBytes.toDouble() / it.totalBytes).toFloat().coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                    Text("${PhoneModelDiscovery.formatBytes(it.completedBytes)} / ${PhoneModelDiscovery.formatBytes(it.totalBytes)}", style = MaterialTheme.typography.labelSmall)
                }
                Lfm3BundleRegistry.all.forEach { spec ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(spec.label, style = MaterialTheme.typography.titleMedium)
                            Text(when (spec.id) {
                                Lfm3BundleRegistry.TEXT.id -> "Short local text replies. Memory and temperature limits apply."
                                Lfm3BundleRegistry.VISION.id -> "Experimental still-image description. Media quality and peak RAM are not phone-verified."
                                Lfm3BundleRegistry.AUDIO.id -> "Experimental finite WAV transcription and short speech. Media quality and peak RAM are not phone-verified."
                                Lfm3BundleRegistry.SMOL_VISION.id -> "Smaller still-image candidate. Actual Android peak RAM and image quality must pass before automatic selection."
                                else -> "Experimental image description, finite WAV transcription or short speech, one request at a time. Combined image-and-audio input is not exposed."
                            }, style = MaterialTheme.typography.bodySmall)
                            Text("Complete download: ${PhoneModelDiscovery.formatBytes(spec.totalBytes)}. Download size is not peak RAM.", style = MaterialTheme.typography.bodySmall)
                            Text(if (spec.id in installed) "Saved and verified" else "Not installed", style = MaterialTheme.typography.labelMedium)
                            if (spec.id in installed && spec.id != Lfm3BundleRegistry.TEXT.id) {
                                TextButton(onClick = {
                                    if (busyId == null) {
                                        busyId = "pin"
                                        operation = scope.launch {
                                            try { managed.pinBundle(spec.id); pinnedIds = managed.pinnedBundleIds(); message = "${spec.label} is protected from automatic cleanup." }
                                            catch (cancelled: CancellationException) { throw cancelled }
                                            catch (_: Exception) { error = "The download pin could not be saved. Finish active AI work and retry." }
                                            finally { busyId = null }
                                        }
                                    }
                                }, enabled = busyId == null && spec.id !in pinnedIds) {
                                    Text(if (spec.id in pinnedIds) "Kept from cleanup" else "Keep this download")
                                }
                            }
                            if (busyId == spec.id) {
                                OutlinedButton(onClick = { operation?.cancel() }) { Text("Cancel install") }
                            } else if (spec.id !in installed) {
                                OutlinedButton(onClick = { install(spec) }, enabled = busyId == null && !verifying) {
                                    Text(if (spec.id == Lfm3BundleRegistry.TEXT.id) "Prepare included text model" else "Install complete bundle")
                                }
                            }
                            if (spec.id == Lfm3BundleRegistry.TEXT.id && spec.id in installed && onUseBasic != null) {
                                Button(onClick = onUseBasic, enabled = busyId == null && !verifying) { Text("Use local LFM3 chat") }
                            } else if (spec.id != Lfm3BundleRegistry.TEXT.id && spec.id in installed) {
                                OutlinedButton(onClick = { mediaSpec = spec }, enabled = busyId == null && !verifying) {
                                    Text("Try local media (experimental)")
                                }
                            }
                            TextButton(onClick = { details = if (details == spec.id) null else spec.id }) { Text("Bundle details") }
                            if (details == spec.id) {
                                Text("${spec.repository}\nRevision ${spec.revision}\n${if (spec.id == Lfm3BundleRegistry.SMOL_VISION.id) "Q8_0" else "Q4_K_M"} weights · llama.cpp ${spec.runtime.tag}", style = MaterialTheme.typography.labelSmall)
                                spec.files.forEach { Text("${it.name}\nSHA-256 ${it.sha256}", style = MaterialTheme.typography.labelSmall) }
                                Text(if (spec.id == Lfm3BundleRegistry.SMOL_VISION.id) "Apache License 2.0. License and attribution are included in the verified bundle." else "Custom LFM Open License 1.0. Commercial licensing may be required at US$10M revenue, including common-control entities. Distribution needs release review.", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
                OutlinedButton(onClick = {
                    if (busyId == null) {
                        busyId = "unload"
                        message = "Stopping and unloading local AI…"
                        operation = scope.launch {
                            try {
                                Lfm3QaChat.cancelActive()
                                Lfm3MediaQa.unload()
                                resident = false
                                unloadFailed = false; error = null
                                message = "Local model unloaded. The next chat starts a fresh short conversation."
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                unloadFailed = true
                                error = "Local cleanup could not finish. The model may still be loaded. Retry Unload before another local request."
                                message = "Local cleanup needs another attempt."
                            } finally {
                                resident = LocalInferenceRuntime.isLoaded || LocalInferenceRuntime.isGenerating
                                busyId = null
                            }
                        }
                    }
                }, enabled = busyId == null && (resident || unloadFailed)) { Text("Unload local model") }
                Text("Chat stays on device. Installing a bundle never sets up OpenRouter or uploads media.", style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = {
                    if (busyId == null) {
                        busyId = "resume-cleanup"
                        operation = scope.launch {
                            try {
                                val result = managed.resumeCleanup()
                                message = if (result.cleanup == ManagedModelSelection.CleanupState.COMPLETE)
                                    "Acknowledged model cleanup is complete; unacknowledged replacements and protected downloads were kept."
                                    else "Some superseded files are still protected or need cleanup. They remain accounted for."
                                verificationAttempt++
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { error = "Cleanup could not be safely resumed. Existing models were kept." }
                            finally { busyId = null }
                        }
                    }
                }, enabled = busyId == null) { Text("Resume acknowledged download cleanup") }
                Button(onClick = { operation?.cancel(); onDismiss() }) { Text("Done") }
            }
        }
    }
}
