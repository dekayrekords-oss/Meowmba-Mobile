package com.example.meowmba.core.agent.bundles

import android.app.ActivityManager
import android.content.Context
import com.example.meowmba.BuildConfig
import com.example.meowmba.core.agent.HardwareModelPolicy
import com.example.meowmba.core.agent.Lfm3QaChat
import com.example.meowmba.core.agent.LocalAiModelCatalog
import com.example.meowmba.core.agent.LocalInferenceRuntime
import com.example.meowmba.core.agent.Lfm3Native
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import java.io.File
import java.security.MessageDigest

/** Android adapter for explicit, validated local model preparation. Construction
 * and [plan] do not open model files, download, delete, select a provider, or
 * inspect imports. An empty reviewed-profile map makes all automatic preparation
 * unavailable. A successful download cannot manufacture a reviewed profile.
 *
 * Runtime admission still samples memory under its native lease. This adapter
 * also samples fresh Android memory before storage work and before activation;
 * a cached UI estimate never replaces either check. Activation is supplied by
 * the caller and must acknowledge real successful native operations.
 */
internal class LocalAiManagedModels(
    context: Context,
    reviewedProfiles: Map<String, LocalAiModelCatalog.ReviewedProfile> = emptyMap(),
    private val freshMemoryForTest: (() -> HardwareModelPolicy.Memory)? = null,
    private val runtimeCompatibleForTest: (() -> Boolean)? = null,
) {
    private val app = checkNotNull(context.applicationContext) { "Application context is required for model ownership" }
    private val profiles = reviewedProfiles.mapValues { (_, value) ->
        value.copy(capabilities = value.capabilities.toSet())
    }.toMap()
    private val prefs get() = app.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    enum class BlockedReason { NO_REVIEWED_FITTING_SET, ACTIVE_LOCAL_WORK, MEMORY_ESTIMATE_UNAVAILABLE, READINESS_CHANGED, QA_PROFILE_REQUIRED, RUNTIME_UNSUPPORTED }
    private val runtimeCompatible by lazy {
        runtimeCompatibleForTest?.invoke() ?: runCatching {
            val diagnostic = JSONObject(Lfm3Native.diagnostics())
            diagnostic.getBoolean("cpu_requirements_met") &&
                diagnostic.getString("runtime_commit") == Lfm3BundleRegistry.TEXT.runtime.commit
        }.getOrDefault(false)
    }
    data class Plan(
        val suggestion: LocalAiModelCatalog.CapabilitySetSuggestion,
        val blockedReason: BlockedReason? = null,
    ) { val ready: Boolean get() = suggestion.complete && blockedReason == null }

    sealed interface PreparationResult {
        data class Blocked(val plan: Plan) : PreparationResult
        data class Activated(val result: ManagedModelSelection.Result) : PreparationResult
    }

    /** Recommendation only. Explicit selections remain explicit, including
     * unavailable selections: they never silently become a smaller model. */
    fun plan(
        memory: HardwareModelPolicy.Memory,
        requiredCapabilities: Set<HardwareModelPolicy.Capability> = DEFAULT_CAPABILITIES,
        explicitSelections: Map<HardwareModelPolicy.Capability, String> = emptyMap(),
    ): Plan {
        val suggestion = LocalAiModelCatalog.suggestSet(memory, requiredCapabilities, explicitSelections, profiles)
        return Plan(suggestion, if (suggestion.complete) null else BlockedReason.NO_REVIEWED_FITTING_SET)
    }

    suspend fun prepareAndActivate(
        memory: HardwareModelPolicy.Memory,
        requiredCapabilities: Set<HardwareModelPolicy.Capability> = DEFAULT_CAPABILITIES,
        explicitSelections: Map<HardwareModelPolicy.Capability, String> = emptyMap(),
        activate: suspend (ManagedModelSelection.ActivationRequest) -> ManagedModelSelection.ActivationReceipt,
    ): PreparationResult {
        val requested = plan(memory, requiredCapabilities, explicitSelections)
        if (!requested.ready) return PreparationResult.Blocked(requested)
        if (!BuildConfig.QA_LFM3_CHAT || app.packageName != Lfm3QaChat.QA_PACKAGE)
            return PreparationResult.Blocked(requested.copy(blockedReason = BlockedReason.QA_PROFILE_REQUIRED))
        if (!runtimeCompatible) return PreparationResult.Blocked(requested.copy(blockedReason = BlockedReason.RUNTIME_UNSUPPORTED))
        if (LocalInferenceRuntime.isGenerating) return PreparationResult.Blocked(requested.copy(blockedReason = BlockedReason.ACTIVE_LOCAL_WORK))
        val fresh = readFreshMemory() ?: return PreparationResult.Blocked(requested.copy(blockedReason = BlockedReason.MEMORY_ESTIMATE_UNAVAILABLE))
        val ready = plan(fresh, requiredCapabilities, explicitSelections)
        if (!ready.ready) return PreparationResult.Blocked(ready)

        val selectedIds = ready.suggestion.bundleIds
        val explicitIds = explicitSelections.values.toSet()
        val entries = LocalAiModelCatalog.entries(profiles).associateBy { it.spec.id }
        val validatedSelectedCapabilities = selectedIds.flatMap { checkNotNull(entries[it]).candidate.capabilities }.toSet()
        // Keep the separate ASR/TTS fallback unless a reviewed selected set
        // actually retains both operations. Vendor capabilities alone do not.
        val retainAudio = !validatedSelectedCapabilities.containsAll(setOf(
            HardwareModelPolicy.Capability.AUDIO_INPUT, HardwareModelPolicy.Capability.AUDIO_OUTPUT))
        val coordinator = coordinator(selectedIds, explicitIds, retainAudio)
        val selected = selectedIds.map { checkNotNull(Lfm3BundleRegistry.byId(it)).fingerprint }.toSet()
        val selectionPlan = ManagedModelSelection.Plan(
            ManagedModelSelection.Tier.fromPhysicalRam(fresh.totalBytes), selected,
            ready.suggestion.requiredCapabilities.map(::bundleCapability).toSet(),
            activationProfileKey(selectedIds, ready.suggestion.requiredCapabilities),
        )
        return try {
            val changed = coordinator.change(selectionPlan, sourceFor = { spec, file ->
                if (spec.fingerprint == Lfm3BundleRegistry.TEXT.fingerprint)
                    Lfm3BundleSources.bundledAssets(app, spec, "lfm3/text")(file)
                else Lfm3BundleSources.pinnedHttpWithPackagedNotices(app, spec)(file)
            }) { request ->
                val atActivation = readFreshMemory() ?: throw ReadinessChanged(
                    ready.copy(blockedReason = BlockedReason.MEMORY_ESTIMATE_UNAVAILABLE))
                // Keep this transaction's choices stable. A changed estimate
                // cannot silently substitute a different model after download.
                val exact = plan(atActivation, ready.suggestion.requiredCapabilities,
                    explicitSelections + ready.suggestion.suggestedSelections)
                if (!exact.ready) throw ReadinessChanged(exact.copy(blockedReason = BlockedReason.READINESS_CHANGED))
                if (LocalInferenceRuntime.isGenerating) throw ReadinessChanged(exact.copy(blockedReason = BlockedReason.ACTIVE_LOCAL_WORK))
                activate(request)
            }
            PreparationResult.Activated(changed)
        } catch (changed: ReadinessChanged) {
            PreparationResult.Blocked(changed.plan)
        } catch (_: ActiveLocalWork) {
            PreparationResult.Blocked(ready.copy(blockedReason = BlockedReason.ACTIVE_LOCAL_WORK))
        }
    }

    /** Explicit user action only; never called from construction or monitoring.
     * No automatic cancellation: a busy runtime leaves cleanup pending. */
    suspend fun resumeCleanup(): ManagedModelSelection.Result {
        check(BuildConfig.QA_LFM3_CHAT && app.packageName == Lfm3QaChat.QA_PACKAGE) { "Managed models are restricted to the separate QA profile" }
        check(!LocalInferenceRuntime.isGenerating) { "Finish the active local AI request before cleanup" }
        val current = coordinator(emptySet(), emptySet(), retainAudio = true).current()
        val bothAudio = current?.requiredCapabilities?.containsAll(setOf(Lfm3Capability.AUDIO_INPUT, Lfm3Capability.AUDIO_OUTPUT)) == true
        val selected = Lfm3BundleRegistry.all.filter { it.fingerprint in current?.fingerprints.orEmpty() }.map { it.id }.toSet()
        if (current != null) {
            val capabilities = current.requiredCapabilities.map { capability -> when (capability) {
                Lfm3Capability.TEXT -> HardwareModelPolicy.Capability.TEXT
                Lfm3Capability.VISION_INPUT -> HardwareModelPolicy.Capability.VISION
                Lfm3Capability.AUDIO_INPUT -> HardwareModelPolicy.Capability.AUDIO_INPUT
                Lfm3Capability.AUDIO_OUTPUT -> HardwareModelPolicy.Capability.AUDIO_OUTPUT
                else -> error("Unsupported acknowledged capability; keep its downloads")
            } }.toSet()
            check(current.activationProfileKey == activationProfileKey(selected, capabilities)) {
                "The native/workload profile changed. Revalidate activation before retiring more downloads."
            }
        }
        return coordinator(selected, emptySet(), retainAudio = !bothAudio).resumeCleanup()
    }

    private fun activationProfileKey(ids: Set<String>, capabilities: Set<HardwareModelPolicy.Capability>): String {
        val payload = buildString {
            append("meow-native-activation-v2\n")
            capabilities.sortedBy { it.name }.forEach { append(it.name).append('\n') }
            for (id in ids.sorted()) {
                val spec = checkNotNull(Lfm3BundleRegistry.byId(id))
                append(id).append('\n').append(LocalAiModelCatalog.profilePin(spec)).append('\n')
            }
        }
        return MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8)).hexString()
    }

    fun pinnedBundleIds(): Set<String> = prefs.getStringSet(PINNED_BUNDLES, emptySet()).orEmpty().toSet()

    /** Preserve existing pins, including old IDs no longer in the live catalog.
     * No model file is changed by a pin action. */
    suspend fun pinBundle(id: String) {
        check(BuildConfig.QA_LFM3_CHAT && app.packageName == Lfm3QaChat.QA_PACKAGE) { "Managed model pins are restricted to the separate QA profile" }
        require(Lfm3BundleRegistry.byId(id) != null) { "Unknown local bundle" }
        check(!LocalInferenceRuntime.isGenerating) { "Finish the active local AI request before changing pins" }
        LocalInferenceRuntime.withReleasedBundleFiles {
            synchronized(pinLock) {
                val updated = pinnedBundleIds() + id
                check(prefs.edit().putStringSet(PINNED_BUNDLES, updated).commit()) { "Could not save the model pin" }
            }
        }
    }

    private fun coordinator(selectedIds: Set<String>, explicitIds: Set<String>, retainAudio: Boolean): ManagedModelSelection {
        val pinned = persistedProtectedIds() + explicitIds
        val descriptors = Lfm3BundleRegistry.all.map { spec ->
            ManagedModelSelection.Model(spec,
                if (spec.fingerprint == Lfm3BundleRegistry.TEXT.fingerprint) ManagedModelSelection.Origin.APK_BUNDLED
                else ManagedModelSelection.Origin.OPTIONAL_DOWNLOAD,
                pinned = spec.id in pinned || retainAudio && spec.id == Lfm3BundleRegistry.AUDIO.id)
        }
        return ManagedModelSelection(File(app.noBackupFilesDir, STATE_DIRECTORY), Lfm3QaChat.store(app), descriptors,
            object : ManagedModelSelection.ReleasedFileLease {
                override suspend fun <T> withReleased(block: suspend () -> T): T {
                    if (LocalInferenceRuntime.isGenerating) throw ActiveLocalWork()
                    // If a generation wins the race, the shared lease waits for
                    // its ordinary completion. It never calls cancel or Stop.
                    return LocalInferenceRuntime.withReleasedBundleFiles {
                        synchronized(pinLock) { check(!LocalInferenceRuntime.isGenerating) }
                        block()
                    }
                }
            }, protectedFingerprints = {
                val dynamicPins = persistedProtectedIds() + explicitIds + selectedIds
                Lfm3BundleRegistry.all.filter { it.id in dynamicPins || retainAudio && it.id == Lfm3BundleRegistry.AUDIO.id }
                    .map { it.fingerprint }.toSet()
            }, inUse = { LocalInferenceRuntime.isGenerating })
    }

    private fun persistedProtectedIds(): Set<String> = pinnedBundleIds() +
        listOfNotNull(prefs.getString("explicit_vision_bundle", null))

    private fun readFreshMemory(): HardwareModelPolicy.Memory? = try {
        freshMemoryForTest?.invoke() ?: ActivityManager.MemoryInfo().let { sample ->
            checkNotNull(app.getSystemService(ActivityManager::class.java)).getMemoryInfo(sample)
            HardwareModelPolicy.Memory(sample.totalMem, sample.availMem, sample.lowMemory, sample.threshold)
        }
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { null }

    private class ReadinessChanged(val plan: Plan) : IllegalStateException()
    private class ActiveLocalWork : IllegalStateException()

    companion object {
        const val PREFERENCES = "local_ai_hardware_v1"
        const val PINNED_BUNDLES = "pinned_bundles"
        const val STATE_DIRECTORY = "local_ai_managed_selection"
        val DEFAULT_CAPABILITIES = setOf(HardwareModelPolicy.Capability.TEXT, HardwareModelPolicy.Capability.VISION)
        private val pinLock = Any()

        private fun bundleCapability(value: HardwareModelPolicy.Capability) = when (value) {
            HardwareModelPolicy.Capability.TEXT -> Lfm3Capability.TEXT
            HardwareModelPolicy.Capability.VISION -> Lfm3Capability.VISION_INPUT
            HardwareModelPolicy.Capability.AUDIO_INPUT -> Lfm3Capability.AUDIO_INPUT
            HardwareModelPolicy.Capability.AUDIO_OUTPUT -> Lfm3Capability.AUDIO_OUTPUT
        }
    }
}
