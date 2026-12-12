package com.example.meowmba.core.agent.bundles

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.example.meowmba.BuildConfig
import com.example.meowmba.core.agent.HardwareModelPolicy
import com.example.meowmba.core.agent.Lfm3QaChat
import com.example.meowmba.core.agent.LocalAiModelCatalog
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TemporaryFolder
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class LocalAiManagedModelsTest {
    @get:Rule val temporary = TemporaryFolder()
    private val enough = HardwareModelPolicy.Memory(12L * HardwareModelPolicy.GIB, 11L * HardwareModelPolicy.GIB, false)

    private class TrackingContext(base: Context, private val directory: File) : ContextWrapper(base) {
        var preferencesReads = 0
        var storageReads = 0
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = Lfm3QaChat.QA_PACKAGE
        override fun getNoBackupFilesDir(): File { storageReads++; return directory }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            preferencesReads++; return super.getSharedPreferences(name, mode)
        }
    }
    private fun context() = TrackingContext(RuntimeEnvironment.getApplication(), temporary.newFolder())
    private fun reviewed(spec: Lfm3BundleSpec, capability: HardwareModelPolicy.Capability): LocalAiModelCatalog.ReviewedProfile {
        val pin = LocalAiModelCatalog.profilePin(spec)
        return LocalAiModelCatalog.ReviewedProfile(pin, pin.configuredColdAvailableBytes,
            pin.configuredMinTotalBytes, setOf(capability), "synthetic-test-profile-not-production-evidence")
    }
    private fun reviewedTextAndVision() = mapOf(
        Lfm3BundleRegistry.TEXT.id to reviewed(Lfm3BundleRegistry.TEXT, HardwareModelPolicy.Capability.TEXT),
        Lfm3BundleRegistry.SMOL_VISION.id to reviewed(Lfm3BundleRegistry.SMOL_VISION, HardwareModelPolicy.Capability.VISION),
    )

    @Test fun emptyReviewedProfilesBlockBeforeFreshSamplingPreferencesStorageOrActivation() = runBlocking {
        val context = context(); var samples = 0; var activations = 0
        val models = LocalAiManagedModels(context, freshMemoryForTest = { samples++; enough })
        assertFalse(models.plan(enough).ready)
        val result = models.prepareAndActivate(enough) { activations++; error("Must not activate unreviewed models") }
        assertTrue(result is LocalAiManagedModels.PreparationResult.Blocked)
        assertEquals(0, samples); assertEquals(0, activations)
        assertEquals(0, context.preferencesReads); assertEquals(0, context.storageReads)
    }

    @Test fun incompleteCapabilityReviewAndUnknownExplicitChoiceDoNotStartPreparation() = runBlocking {
        val context = context()
        val onlyVision = mapOf(Lfm3BundleRegistry.SMOL_VISION.id to reviewed(Lfm3BundleRegistry.SMOL_VISION, HardwareModelPolicy.Capability.VISION))
        val incomplete = LocalAiManagedModels(context, onlyVision)
        assertFalse(incomplete.plan(enough).ready)
        val models = LocalAiManagedModels(context, reviewedTextAndVision())
        val explicit = mapOf(HardwareModelPolicy.Capability.VISION to "user-import-not-in-managed-catalog")
        val plan = models.plan(enough, explicitSelections = explicit)
        assertFalse(plan.ready)
        assertEquals(explicit, plan.suggestion.explicitSelections)
        assertTrue(models.prepareAndActivate(enough, explicitSelections = explicit) { error("No implicit replacement") }
            is LocalAiManagedModels.PreparationResult.Blocked)
        assertEquals(0, context.preferencesReads); assertEquals(0, context.storageReads)
    }

    @Test fun fittingReviewedPlanIsSideEffectFreeAndRetainsUnrequestedExplicitChoices() {
        val context = context()
        val models = LocalAiManagedModels(context, reviewedTextAndVision())
        val explicit = mapOf(HardwareModelPolicy.Capability.VISION to Lfm3BundleRegistry.SMOL_VISION.id,
            HardwareModelPolicy.Capability.AUDIO_INPUT to Lfm3BundleRegistry.AUDIO.id)
        val plan = models.plan(enough, explicitSelections = explicit)
        assertTrue(plan.ready)
        assertEquals(explicit, plan.suggestion.explicitSelections)
        assertEquals(setOf(Lfm3BundleRegistry.TEXT.id, Lfm3BundleRegistry.SMOL_VISION.id), plan.suggestion.bundleIds)
        assertEquals(0, context.preferencesReads); assertEquals(0, context.storageReads)
    }

    @Test fun freshPressureBlocksAFormerlyReadyUiEstimateBeforeStorageOrActivation() = runBlocking {
        val context = context(); var samples = 0
        val models = LocalAiManagedModels(context, reviewedTextAndVision(), freshMemoryForTest = {
            samples++; enough.copy(availableBytes = 0, lowMemory = true)
        }, runtimeCompatibleForTest = { true })
        assertTrue(models.plan(enough).ready)
        val result = models.prepareAndActivate(enough) { error("A stale UI estimate cannot authorize loading") }
        assertTrue(result is LocalAiManagedModels.PreparationResult.Blocked)
        assertEquals(if (BuildConfig.QA_LFM3_CHAT) 1 else 0, samples)
        assertEquals(0, context.preferencesReads); assertEquals(0, context.storageReads)
    }

    @Test fun unsupportedNativeRuntimeCannotStartModelIoEvenWithEnoughRam() = runBlocking {
        val context = context(); var samples = 0
        val models = LocalAiManagedModels(context, reviewedTextAndVision(),
            freshMemoryForTest = { samples++; enough }, runtimeCompatibleForTest = { false })
        val result = models.prepareAndActivate(enough) { error("Unsupported CPU must not activate") }
        assertTrue(result is LocalAiManagedModels.PreparationResult.Blocked)
        if (BuildConfig.QA_LFM3_CHAT) assertEquals(LocalAiManagedModels.BlockedReason.RUNTIME_UNSUPPORTED,
            (result as LocalAiManagedModels.PreparationResult.Blocked).plan.blockedReason)
        assertEquals(0, samples); assertEquals(0, context.storageReads)
    }
}
