package com.example.meowmba.ui.companion

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.meowmba.core.agent.*
import com.example.meowmba.core.agent.bundles.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import java.util.Locale

/** One process-wide sampler; no polling when all UI owners stop/unsubscribe. */
private object LocalAiRamUiRuntime {
    private var instance: LocalRamMonitor? = null
    @Synchronized fun monitor(context: Context): LocalRamMonitor = instance ?: LocalRamMonitor.android(
        context.applicationContext, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    ).also { instance = it }
}

@Composable
internal fun rememberLocalRamSnapshot(): Pair<LocalRamSnapshot?, () -> Unit> {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val monitor = remember(context) { LocalAiRamUiRuntime.monitor(context) }
    DisposableEffect(monitor, lifecycle) {
        val owner = monitor.acquire()
        fun update() = owner.setForeground(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        val observer = LifecycleEventObserver { _, _ -> update() }
        lifecycle.addObserver(observer); update()
        onDispose { lifecycle.removeObserver(observer); owner.close() }
    }
    val snapshot by monitor.snapshots.collectAsState()
    return snapshot to monitor::requestSample
}

internal fun memoryAppsSettingsIntent() = Intent(Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS)
    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

/** Stable physical tier. Transient available-RAM changes never rewrite it or
 * cause download/deletion churn. A materially different total or crossing the
 * conservative 4 GiB boundary rechecks hardware after restore/device migration;
 * no unique device identifier is stored. */
internal fun rememberedHardwareTotal(context: Context, measuredTotal: Long): Long {
    if (measuredTotal <= 0) return 0
    val prefs = context.getSharedPreferences("local_ai_hardware_v1", Context.MODE_PRIVATE)
    val old = prefs.getLong("total_bytes", 0)
    val materiallyDifferent = old <= 0 ||
        HardwareModelPolicy.tier(old) != HardwareModelPolicy.tier(measuredTotal) ||
        kotlin.math.abs(old.toDouble() - measuredTotal) > measuredTotal * .05
    if (materiallyDifferent) {
        val update = prefs.edit().putLong("total_bytes", measuredTotal)
        if (old > 0) update.remove("automatic_set_prepared").remove("automatic_vision_bundle")
            .remove("automatic_attempt_at").putBoolean("notice_seen", false)
        update.apply()
    }
    return if (materiallyDifferent) measuredTotal else old
}

private fun gib(bytes: Long) = String.format(Locale.US, "%.2f GiB", bytes / 1073741824.0)
private fun mib(bytes: Long) = "${bytes.coerceAtLeast(0) / 1048576} MiB"
private fun requiredMib(bytes: Long): String = "${bytes / 1048576 + if (bytes % 1048576 > 0) 1 else 0} MiB"

internal data class LocalAiPressureGuidance(
    val requirement: String,
    val available: String,
    val platformPressure: String?,
)

/** Only the requested model budget and a supported system estimate are shown.
 * Missing current measurements never turn an old refusal sample into "current"
 * RAM, or attribute that RAM to any other application. */
internal fun localAiPressureGuidance(block: LocalAiPressureEvents.Block, memory: LocalSystemRam?): LocalAiPressureGuidance =
    LocalAiPressureGuidance(
        requirement = "${block.label} needs at least ${requiredMib(block.requiredBytes)} available RAM.",
        available = memory?.availableBytes?.takeIf { it >= 0 }?.let { "Latest Android estimate: ${mib(it)} available." }
            ?: "The available-RAM estimate is temporarily unavailable. Check memory before retrying.",
        platformPressure = if (memory != null && (memory.lowMemory ||
                (memory.availableBytes >= 0 && memory.thresholdBytes >= 0 && memory.availableBytes <= memory.thresholdBytes)))
            "Android also reports memory pressure. The model will check again before loading." else null,
    )

/** Actions are explicit callbacks: checking memory does not replay a prompt,
 * release a model, change a selection or navigate to another app. */
@Composable
internal fun LocalAiPressureWarning(block: LocalAiPressureEvents.Block, memory: LocalSystemRam?,
    onCheckMemory: () -> Unit, onReviewModels: () -> Unit, onDismiss: () -> Unit) {
    val guidance = localAiPressureGuidance(block, memory)
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text("Local AI needs more headroom") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(guidance.requirement)
            Text(guidance.available)
            guidance.platformPressure?.let { Text(it) }
            Text("Close unused apps yourself, then check memory and retry your request. You can also choose a smaller local model.")
            Text("Android manages other apps and reclaimable caches. Meow cannot identify or clear other apps’ RAM.")
        } },
        confirmButton = { TextButton(onClick = onCheckMemory) { Text("Check memory") } },
        dismissButton = { Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = onReviewModels) { Text("Local models") }
            TextButton(onClick = onDismiss) { Text("Not now") }
        } })
}

@Composable
internal fun LocalAiMemoryOverview() {
    val (sample, refresh) = rememberLocalRamSnapshot()
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var cleanup by remember { mutableStateOf<String?>(null) }
    var cleaning by remember { mutableStateOf(false) }
    val system = sample?.system
    val stableTotal = remember(system?.totalBytes) { rememberedHardwareTotal(context, system?.totalBytes ?: 0) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Phone memory and model fit", style = MaterialTheme.typography.titleMedium)
            if (system == null) Text("Memory estimate unavailable. Model loading keeps its own safety check.")
            else {
                Text("Total usable RAM: ${gib(system.totalBytes)} · available estimate: ${mib(system.availableBytes)}")
                Text(when (HardwareModelPolicy.tier(stableTotal)) {
                    HardwareModelPolicy.Tier.SMALL -> "Small-device tier (up to and including 4 GiB): use the smallest validated capable models."
                    HardwareModelPolicy.Tier.LFM_ELIGIBLE -> "Larger-device tier: LFM models remain choices when current available RAM safely fits."
                    else -> "Hardware tier unknown."
                }, style = MaterialTheme.typography.bodySmall)
                if (system.lowMemory || system.availableBytes <= system.thresholdBytes)
                    Text("Android currently reports memory pressure.", color = MaterialTheme.colorScheme.error)
            }
            sample?.ownProcess?.let { own ->
                Text("Meow process PSS estimate: ${mib(own.pssBytes)} · native heap: ${mib(own.nativeHeapAllocatedBytes)} · Java heap: ${mib(own.managedHeapUsedBytes)}", style = MaterialTheme.typography.bodySmall)
            }
            Text("These overlapping estimates are not a peak guarantee. Android uses RAM for reclaimable caches. Other apps’ individual RAM use is restricted; this screen does not list or stop them.", style = MaterialTheme.typography.bodySmall)
            Text("4 GiB means 4 × 1024³ bytes. A phone marketed as 4 GB belongs to the small tier. Available RAM is checked again under the model lease before every load; the app keeps its safety reserve.", style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = refresh) { Text("Refresh") }
                TextButton(onClick = {
                    if (!cleaning) { cleaning = true; scope.launch {
                        try { cleanup = if (LocalAiIdleCleanup.release()) "Idle local AI release acknowledged. Models reload on demand; Android’s available estimate may vary."
                            else "No eligible idle model was released. Active AI and other apps were left alone."
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { cleanup = "Idle cleanup could not be confirmed. No new model was loaded." }
                        finally { cleaning = false; refresh() }
                    } }
                }, enabled = !cleaning) { Text("Release idle AI") }
            }
            TextButton(onClick = {
                runCatching { context.startActivity(memoryAppsSettingsIntent()) }
                    .onFailure { cleanup = "Android app settings could not be opened." }
            }) { Text("Review apps in Android Settings") }
            cleanup?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            Text("APK-bundled weights occupy the APK even if an extracted copy is removed. Only eligible optional downloads can reclaim that storage after a verified replacement works.", style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** Initial specs acknowledgement plus a persistent-pressure prompt. Both are
 * app-controlled UI, never generated model text. Opening them does not install,
 * select, delete, route cloud, request permissions or stop another app. */
@Composable
internal fun LocalAiMemoryCoordinator(allowInitialNotice: Boolean, onReviewModels: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val (sample, refreshMemory) = rememberLocalRamSnapshot()
    val block by LocalAiPressureEvents.latest.collectAsState()
    val presenter = remember { LocalAiPressurePresenter() }
    val prefs = remember(context) { context.getSharedPreferences("local_ai_hardware_v1", Context.MODE_PRIVATE) }
    val hardwareTotal = remember(sample?.system?.totalBytes) { rememberedHardwareTotal(context, sample?.system?.totalBytes ?: 0) }
    var initialDone by remember { mutableStateOf(prefs.getBoolean("notice_seen", false)) }
    LaunchedEffect(hardwareTotal) { initialDone = prefs.getBoolean("notice_seen", false) }
    var pressure by remember { mutableStateOf<LocalAiPressureEvents.Block?>(null) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var foreground by remember { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, _ -> foreground = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val managed = remember(context) { LocalAiManagedModels(context) }
    // Only the initial, stable hardware decision is automatic. Afterwards a
    // transient drop in available RAM cannot replace/download/delete models.
    // No currently shipped media profile has a review receipt, so this branch
    // remains inert until complete matching Android evidence is supplied.
    LaunchedEffect(foreground, initialDone, allowInitialNotice, sample?.system?.totalBytes) {
        val system = sample?.system
        if (!foreground || !initialDone || !allowInitialNotice || system == null || prefs.getBoolean("automatic_set_prepared", false)) return@LaunchedEffect
        val now = android.os.SystemClock.elapsedRealtime()
        val last = prefs.getLong("automatic_attempt_at", -1)
        if (last >= 0 && now >= last && now - last < 10 * 60_000) return@LaunchedEffect
        val choices = buildMap {
            put(HardwareModelPolicy.Capability.TEXT, Lfm3BundleRegistry.TEXT.id)
            prefs.getString("explicit_vision_bundle", null)?.let { put(HardwareModelPolicy.Capability.VISION, it) }
        }
        val memory = HardwareModelPolicy.Memory(rememberedHardwareTotal(context, system.totalBytes),
            system.availableBytes, system.lowMemory, system.thresholdBytes)
        val plan = managed.plan(memory, explicitSelections = choices)
        if (!plan.ready) return@LaunchedEffect
        prefs.edit().putLong("automatic_attempt_at", now).apply()
        try {
            if (managed.prepareAndActivate(memory, explicitSelections = choices,
                    activate = { LocalAiNativeActivation.run(context, it) }) is LocalAiManagedModels.PreparationResult.Activated) {
                val editor = prefs.edit().putBoolean("automatic_set_prepared", true)
                plan.suggestion.suggestedSelections[HardwareModelPolicy.Capability.VISION]?.let { editor.putString("automatic_vision_bundle", it) }
                editor.apply()
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { /* Previous working selection stays committed; no retry loop. */ }
    }
    LaunchedEffect(sample?.sampledAtElapsedMs, block?.id, foreground, initialDone) {
        pressure = presenter.sample(android.os.SystemClock.elapsedRealtime(), System.nanoTime(),
            foreground, initialDone, sample?.system, block)
    }
    val first = foreground && allowInitialNotice && !initialDone && sample?.system != null
    fun dismiss() {
        if (first) { initialDone = true; prefs.edit().putBoolean("notice_seen", true).apply() }
        presenter.dismiss(android.os.SystemClock.elapsedRealtime())?.let(LocalAiPressureEvents::dismiss)
        pressure = null
    }
    if (first) {
        AlertDialog(onDismissRequest = ::dismiss,
            title = { Text("Local AI phone check") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val total = rememberedHardwareTotal(context, checkNotNull(sample?.system).totalBytes)
                Text("Android reports ${gib(total)} total usable RAM. ${if (HardwareModelPolicy.tier(total) == HardwareModelPolicy.Tier.SMALL) "This is the conservative small-model tier." else "This phone can offer the LFM family when available memory fits."}")
                Text("Your current text AI stays selected. Only a validated fitting model may be prepared automatically; unvalidated small vision candidates remain explicit QA choices.")
                Text("Meow can release its own idle models. Android manages other apps and caches; no all-app RAM cleaner or cloud fallback is used.")
            } },
            confirmButton = { TextButton(onClick = { dismiss(); onReviewModels() }) { Text("Review local models") } },
            dismissButton = { TextButton(onClick = ::dismiss) { Text("Keep current setup") } })
    } else pressure?.let { refusal ->
        LocalAiPressureWarning(refusal, sample?.system,
            onCheckMemory = refreshMemory,
            onReviewModels = { dismiss(); onReviewModels() },
            onDismiss = ::dismiss)
    }
}
