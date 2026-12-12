package com.example.meowmba.core.agent.bundles

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest

/** All files here are tiny test-owned fixtures, never phone or imported data. */
class ManagedModelSelectionTest {
    @get:Rule val temporary = TemporaryFolder()
    private val text = setOf(Lfm3Capability.TEXT)
    private val tier = ManagedModelSelection.Tier.fromPhysicalRam(8L * 1024 * 1024 * 1024)

    private data class Fixture(val spec: Lfm3BundleSpec, val payloads: Map<String, ByteArray>)
    private fun fixture(id: String, revision: Char, capabilities: Set<Lfm3Capability> = text): Fixture {
        val payload = linkedMapOf("model.gguf" to "model $id $revision".toByteArray(), "LICENSE" to "fixture license".toByteArray())
        if (capabilities != text) payload["projector.gguf"] = "projector $id $revision".toByteArray()
        val files = payload.map { (name, bytes) ->
            Lfm3BundleFile(name, bytes.size.toLong(), hash(bytes), when (name) {
                "LICENSE" -> Lfm3FileRole.LICENSE
                "projector.gguf" -> Lfm3FileRole.PROJECTOR
                else -> Lfm3FileRole.MODEL
            })
        }
        return Fixture(Lfm3BundleRegistry.TEXT.copy(id = id, revision = revision.toString().repeat(40),
            files = files, capabilities = capabilities), payload)
    }
    private fun hash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun model(fixture: Fixture, origin: ManagedModelSelection.Origin = ManagedModelSelection.Origin.OPTIONAL_DOWNLOAD,
                      pinned: Boolean = false, redownloadable: Boolean = origin == ManagedModelSelection.Origin.OPTIONAL_DOWNLOAD) =
        ManagedModelSelection.Model(fixture.spec, origin, redownloadable, pinned)

    private class Lease : ManagedModelSelection.ReleasedFileLease {
        var depth = 0
        var calls = 0
        var crashOnCall = -1
        override suspend fun <T> withReleased(block: suspend () -> T): T {
            calls++
            if (calls == crashOnCall) throw SimulatedProcessDeath()
            check(depth == 0)
            depth++
            try { return block() } finally { depth-- }
        }
    }
    private class SimulatedProcessDeath : Error("synthetic interruption")
    private data class Environment(val modelsRoot: File, val stateRoot: File, val store: Lfm3BundleStore, val lease: Lease)
    private fun environment(): Environment {
        val root = temporary.newFolder()
        return Environment(File(root, "bundles"), File(root, "selection"),
            Lfm3BundleStore(File(root, "bundles"), reserveBytes = 0, availableBytes = { Long.MAX_VALUE }), Lease())
    }
    private fun coordinator(env: Environment, models: List<ManagedModelSelection.Model>, free: () -> Long = { Long.MAX_VALUE },
                            reserve: Long = 0, protected: () -> Set<String> = { emptySet() }, inUse: (String) -> Boolean = { false }) =
        ManagedModelSelection(env.stateRoot, env.store, models, env.lease, free, reserve, protected, inUse)
    private fun plan(vararg fixtures: Fixture, required: Set<Lfm3Capability> = text) =
        ManagedModelSelection.Plan(tier, fixtures.map { it.spec.fingerprint }.toSet(), required)
    private suspend fun install(env: Environment, fixture: Fixture) = env.store.install(fixture.spec,
        source = { ByteArrayInputStream(fixture.payloads.getValue(it.name)) })
    private fun payloads(vararg fixtures: Fixture): Map<String, Fixture> = fixtures.associateBy { it.spec.fingerprint }
    private fun source(env: Environment, fixtures: Map<String, Fixture>): suspend (Lfm3BundleSpec, Lfm3BundleFile) -> java.io.InputStream = { spec, file ->
        check(env.lease.depth == 1) { "Install must hold the acknowledged file lease" }
        ByteArrayInputStream(fixtures.getValue(spec.fingerprint).payloads.getValue(file.name))
    }
    private fun acknowledge(env: Environment): suspend (ManagedModelSelection.ActivationRequest) -> ManagedModelSelection.ActivationReceipt = { request ->
        check(env.lease.depth == 0) { "Activation must be able to acquire the runtime lease itself" }
        request.acknowledgeSuccessful(request.selection.requiredCapabilities)
    }
    private fun files(root: File): Map<String, List<Byte>> = if (!root.exists()) emptyMap() else root.walkTopDown()
        .filter { it.isFile }.associate { it.relativeTo(root).path to it.readBytes().toList() }

    @Test fun successVerifiesActivatesCommitsThenRetiresOnlySupersededOptionalModels() = runBlocking {
        val old = fixture("old", 'a'); val next = fixture("next", 'b'); val env = environment()
        install(env, old)
        val selection = coordinator(env, listOf(model(old), model(next)))
        var activated = false
        val result = selection.change(plan(next), source(env, payloads(old, next))) { request ->
            assertNotNull(env.store.verified(old.spec))
            assertNotNull(env.store.verified(next.spec))
            assertNull("Atomic readers must still see the old committed selection", selection.current())
            activated = true
            acknowledge(env)(request)
        }
        assertTrue(activated)
        assertEquals(ManagedModelSelection.CleanupState.COMPLETE, result.cleanup)
        assertEquals(setOf(old.spec.fingerprint), result.removedFingerprints)
        assertFalse(env.store.directoryFor(old.spec).exists())
        assertNotNull(env.store.verified(next.spec))
        assertEquals(setOf(next.spec.fingerprint), selection.current()!!.fingerprints)
        assertEquals(2, env.lease.calls)
    }

    @Test fun downloadHashFailureAndCancellationKeepEveryFallbackFileAndSelection() = runBlocking {
        for (cancel in listOf(false, true)) {
            val old = fixture("old", 'a'); val next = fixture("next", 'b'); val env = environment()
            install(env, old)
            val selection = coordinator(env, listOf(model(old), model(next, pinned = true)))
            selection.change(plan(old), source(env, payloads(old, next)), acknowledge(env))
            val before = files(env.store.directoryFor(old.spec))
            var activated = false
            try {
                selection.change(plan(next), { _, _ ->
                    if (cancel) throw CancellationException("synthetic cancellation")
                    ByteArrayInputStream("bad bytes".toByteArray())
                }) { activated = true; acknowledge(env)(it) }
                fail("Bad download must not activate")
            } catch (error: Exception) { if (cancel) assertTrue(error is CancellationException) }
            assertFalse(activated)
            assertEquals(before, files(env.store.directoryFor(old.spec)))
            assertEquals(setOf(old.spec.fingerprint), selection.current()!!.fingerprints)
            assertNull(env.store.verified(next.spec))
        }
    }

    @Test fun activationFailureOrCancellationRollsBackPreparedJournalWithoutDeletingOldOrNewFiles() = runBlocking {
        for (cancel in listOf(false, true)) {
            val old = fixture("old", 'a'); val next = fixture("next", 'b'); val env = environment()
            val entries = listOf(model(old), model(next, pinned = true))
            val selection = coordinator(env, entries)
            selection.change(plan(old), source(env, payloads(old, next)), acknowledge(env))
            try {
                selection.change(plan(next), source(env, payloads(old, next))) {
                    if (cancel) throw CancellationException("synthetic activation cancellation")
                    error("synthetic activation failure")
                }
                fail("Activation must fail")
            } catch (error: Exception) { if (cancel) assertTrue(error is CancellationException) }
            assertNotNull(env.store.verified(old.spec)); assertNotNull(env.store.verified(next.spec))
            val restarted = coordinator(env, entries)
            val recovery = restarted.resumeCleanup()
            assertTrue(recovery.rolledBackUnacknowledgedActivation)
            assertEquals(setOf(old.spec.fingerprint), recovery.selection!!.fingerprints)
            assertTrue(recovery.removedFingerprints.isEmpty())
            assertNotNull(env.store.verified(old.spec)); assertNotNull(env.store.verified(next.spec))
        }
    }

    @Test fun lowDiskDoesNotCountOldFilesAsFreeOrOpenNetworkSource() = runBlocking {
        val old = fixture("old", 'a'); val next = fixture("next", 'b'); val env = environment()
        install(env, old)
        val bytes = files(env.modelsRoot)
        var sourceOpened = false
        val selection = coordinator(env, listOf(model(old), model(next)), free = { 65_536 }, reserve = 1)
        try {
            selection.change(plan(next), { _, _ -> sourceOpened = true; error("must not open") }, acknowledge(env))
            fail("Space check must preserve the fallback")
        } catch (_: IllegalStateException) { }
        assertFalse(sourceOpened); assertEquals(bytes, files(env.modelsRoot))
        assertNull(selection.current())
    }

    @Test fun importsPinsBundledAssetsNonRedownloadableAndUnknownDirectoriesAreNeverCleanupTargets() = runBlocking {
        val next = fixture("next", 'a'); val imported = fixture("imported", 'b'); val pinned = fixture("pinned", 'c')
        val bundled = fixture("bundled", 'd'); val custom = fixture("custom", 'e'); val dynamic = fixture("dynamic", 'f')
        val env = environment()
        for (f in listOf(imported, pinned, bundled, custom, dynamic)) install(env, f)
        val unknown = File(env.modelsRoot, "user-custom/unregistered.gguf").apply { parentFile.mkdirs(); writeText("personal model") }
        val protectedBytes = listOf(imported, pinned, bundled, custom, dynamic).associate { it.spec.fingerprint to files(env.store.directoryFor(it.spec)) }
        val selection = coordinator(env, listOf(model(next), model(imported, ManagedModelSelection.Origin.USER_IMPORT),
            model(pinned, pinned = true), model(bundled, ManagedModelSelection.Origin.APK_BUNDLED),
            model(custom, redownloadable = false), model(dynamic)), protected = { setOf(dynamic.spec.fingerprint) })
        val result = selection.change(plan(next), source(env, payloads(next)), acknowledge(env))
        assertTrue(result.removedFingerprints.isEmpty())
        assertEquals(setOf(dynamic.spec.fingerprint), result.preservedFingerprints)
        for (f in listOf(imported, pinned, bundled, custom, dynamic))
            assertEquals(protectedBytes.getValue(f.spec.fingerprint), files(env.store.directoryFor(f.spec)))
        assertEquals("personal model", unknown.readText())
    }

    @Test fun inUseBundleDefersCleanupUntilExplicitResumeAndNeverDeletesActiveFiles() = runBlocking {
        val old = fixture("old", 'a'); val next = fixture("next", 'b'); val env = environment(); install(env, old)
        var active = true
        val selection = coordinator(env, listOf(model(old), model(next)), inUse = { active && it == old.spec.fingerprint })
        val result = selection.change(plan(next), source(env, payloads(next)), acknowledge(env))
        assertEquals(ManagedModelSelection.CleanupState.PENDING, result.cleanup)
        assertNotNull(env.store.verified(old.spec)); assertNotNull(env.store.verified(next.spec))
        active = false
        val resumed = selection.resumeCleanup()
        assertEquals(ManagedModelSelection.CleanupState.COMPLETE, resumed.cleanup)
        assertEquals(setOf(old.spec.fingerprint), resumed.removedFingerprints)
        assertFalse(env.store.directoryFor(old.spec).exists())
    }

    @Test fun crashAfterDownloadBeforeDurableActivationRetainsFallbackAndDoesNotResumeDeletion() = runBlocking {
        val old = fixture("old", 'a'); val next = fixture("next", 'b'); val env = environment()
        val entries = listOf(model(old), model(next, pinned = true)); val selection = coordinator(env, entries)
        selection.change(plan(old), source(env, payloads(old, next)), acknowledge(env))
        try {
            selection.change(plan(next).copy(activationProfileKey = "b".repeat(64)), source(env, payloads(old, next))) { throw SimulatedProcessDeath() }
            fail("Synthetic crash must interrupt")
        } catch (_: SimulatedProcessDeath) { }
        val resumed = coordinator(env, entries).resumeCleanup()
        assertTrue(resumed.rolledBackUnacknowledgedActivation)
        assertEquals(setOf(old.spec.fingerprint), resumed.selection!!.fingerprints)
        assertEquals(ManagedModelSelection.LEGACY_ACTIVATION_PROFILE_KEY, resumed.selection.activationProfileKey)
        assertNotNull(env.store.verified(old.spec)); assertNotNull(env.store.verified(next.spec))
    }

    @Test fun crashAfterAtomicCommitResumesCleanupWithoutRepeatingActivation() = runBlocking {
        val old = fixture("old", 'a'); val next = fixture("next", 'b'); val env = environment(); install(env, old)
        val entries = listOf(model(old), model(next)); val selection = coordinator(env, entries)
        env.lease.crashOnCall = 2 // Installation lease succeeds, cleanup lease never starts.
        var activations = 0
        try {
            selection.change(plan(next).copy(activationProfileKey = "b".repeat(64)), source(env, payloads(next))) { activations++; acknowledge(env)(it) }
            fail("Synthetic process interruption must escape")
        } catch (_: SimulatedProcessDeath) { }
        assertEquals(1, activations)
        assertNotNull(env.store.verified(old.spec)); assertNotNull(env.store.verified(next.spec))
        val resumed = coordinator(env, entries).resumeCleanup()
        assertEquals(setOf(next.spec.fingerprint), resumed.selection!!.fingerprints)
        assertEquals("b".repeat(64), resumed.selection.activationProfileKey)
        assertFalse(env.store.directoryFor(old.spec).exists())
        assertEquals(1, activations)
    }

    @Test fun crashDuringRetiredDirectoryDeletionIsResumableWithoutDirectoryDiscovery() = runBlocking {
        val old = fixture("old", 'a'); val next = fixture("next", 'b'); val env = environment(); install(env, old)
        val entries = listOf(model(old), model(next)); var active = true
        val selection = coordinator(env, entries, inUse = { active })
        selection.change(plan(next), source(env, payloads(next)), acknowledge(env))
        val transaction = transactionId(env)
        val target = env.store.directoryFor(old.spec)
        val retired = File(target.parentFile, ".retired-selection-$transaction-${old.spec.revision}-${old.spec.fingerprint}")
        Files.move(target.toPath(), retired.toPath(), ATOMIC_MOVE)
        assertTrue(File(retired, "model.gguf").delete()) // Exact synthetic crash after one unlink.
        active = false
        val resumed = coordinator(env, entries).resumeCleanup()
        assertEquals(ManagedModelSelection.CleanupState.COMPLETE, resumed.cleanup)
        assertFalse(retired.exists()); assertNotNull(env.store.verified(next.spec))
    }

    private fun transactionId(env: Environment): String = DataInputStream(File(env.stateRoot, "managed-model-selection.v1").inputStream()).use { input ->
        input.readUTF(); assertEquals("COMMITTED", input.readUTF())
        if (input.readBoolean()) {
            input.readLong()
            repeat(2) { repeat(input.readInt()) { input.readUTF() } }
            input.readUTF() // v2 activation-profile identity belongs to current selection.
        }
        input.readUTF()
    }

    @Test fun corruptedReplacementOrUnexpectedOldContentPreservesOldFilesAndDurableQueue() = runBlocking {
        for (corruptReplacement in listOf(false, true)) {
            val old = fixture("old", 'a'); val next = fixture("next", 'b'); val env = environment(); install(env, old)
            val entries = listOf(model(old), model(next)); var active = true
            val selection = coordinator(env, entries, inUse = { active })
            selection.change(plan(next), source(env, payloads(next)), acknowledge(env))
            if (corruptReplacement) env.store.modelFileFor(next.spec).writeText("corruption")
            else File(env.store.directoryFor(old.spec), "unexpected-user-file").writeText("preserve")
            val before = files(env.modelsRoot); active = false
            val result = runCatching { selection.resumeCleanup() }
            if (corruptReplacement) assertTrue(result.isFailure)
            else assertEquals(ManagedModelSelection.CleanupState.PENDING, result.getOrThrow().cleanup)
            assertEquals(before, files(env.modelsRoot))
        }
    }

    @Test fun keepingADamagedCanonicalBundleAllowsLaterSwitchButCannotForgetRetiredBytes() = runBlocking {
        val old = fixture("old", 'a'); val next = fixture("next", 'b'); val third = fixture("third", 'c'); val env = environment()
        install(env, old)
        var active = true
        val entries = listOf(model(old), model(next), model(third, pinned = true))
        var protection = emptySet<String>()
        val selection = coordinator(env, entries, protected = { protection }, inUse = { active })
        selection.change(plan(next), source(env, payloads(next)), acknowledge(env))
        File(env.store.directoryFor(old.spec), "unexpected-user-file").writeText("preserve this")
        active = false
        assertEquals(ManagedModelSelection.CleanupState.PENDING, selection.resumeCleanup().cleanup)
        val before = files(env.store.directoryFor(old.spec))
        protection = setOf(old.spec.fingerprint)
        val kept = selection.preservePending(protection)
        assertEquals(ManagedModelSelection.CleanupState.COMPLETE, kept.cleanup)
        assertEquals(protection, kept.preservedFingerprints)
        selection.change(plan(third), source(env, payloads(third)), acknowledge(env))
        assertEquals(before, files(env.store.directoryFor(old.spec)))

        val other = environment(); install(other, old)
        val interrupted = coordinator(other, listOf(model(old), model(next)), inUse = { true })
        interrupted.change(plan(next), source(other, payloads(next)), acknowledge(other))
        val target = other.store.directoryFor(old.spec)
        val retired = File(target.parentFile, ".retired-selection-${transactionId(other)}-${old.spec.revision}-${old.spec.fingerprint}")
        Files.move(target.toPath(), retired.toPath(), ATOMIC_MOVE)
        val retained = interrupted.preservePending(setOf(old.spec.fingerprint))
        assertEquals(ManagedModelSelection.CleanupState.PENDING, retained.cleanup)
        assertTrue(retired.exists()); assertEquals(setOf(old.spec.fingerprint), retained.pendingFingerprints)
    }

    @Test fun requiredCapabilitySetAndActualActivationAcknowledgementCannotBeOmitted() = runBlocking {
        val required = setOf(Lfm3Capability.TEXT, Lfm3Capability.VISION_INPUT, Lfm3Capability.AUDIO_INPUT)
        val omni = fixture("omni", 'a', required); val next = fixture("next", 'b'); val env = environment()
        val selection = coordinator(env, listOf(model(omni), model(next, pinned = true)))
        selection.change(plan(omni, required = required), source(env, payloads(omni, next)), acknowledge(env))
        try {
            selection.change(plan(next), source(env, payloads(next)), acknowledge(env))
            fail("Must retain the required capability set")
        } catch (_: IllegalArgumentException) { }
        assertNotNull(env.store.verified(omni.spec))
        val vision = fixture("vision", 'c', setOf(Lfm3Capability.TEXT, Lfm3Capability.VISION_INPUT))
        val other = environment(); val unactivated = coordinator(other, listOf(model(vision)))
        try {
            unactivated.change(plan(vision, required = vision.spec.capabilities), source(other, payloads(vision))) {
                it.acknowledgeSuccessful(text)
            }
            fail("A text-only result cannot validate vision")
        } catch (_: IllegalArgumentException) { }
        assertNull(unactivated.current())
    }

    @Test fun anotherTransactionsReceiptCannotCommitAndSameSpecsDoNotUnloadOrDownloadAgain() = runBlocking {
        val old = fixture("old", 'a'); val next = fixture("next", 'b'); val env = environment()
        val entries = listOf(model(old, pinned = true), model(next, pinned = true)); val selection = coordinator(env, entries)
        lateinit var oldReceipt: ManagedModelSelection.ActivationReceipt
        selection.change(plan(old), source(env, payloads(old, next))) { oldReceipt = acknowledge(env)(it); oldReceipt }
        val calls = env.lease.calls; val before = files(env.modelsRoot)
        val repeated = selection.change(plan(old), { _, _ -> error("No download on a stable specs check") }) { error("No activation on a stable specs check") }
        assertTrue(repeated.unchangedSelection); assertEquals(calls, env.lease.calls); assertEquals(before, files(env.modelsRoot))
        try {
            selection.change(plan(next), source(env, payloads(next))) { oldReceipt }
            fail("A stale success receipt must not commit a new model set")
        } catch (_: IllegalStateException) { }
        assertEquals(setOf(old.spec.fingerprint), selection.current()!!.fingerprints)
        assertNotNull(env.store.verified(old.spec)); assertNotNull(env.store.verified(next.spec))
    }

    @Test fun physicalTierPersistsWithoutAnyAvailableMemoryFieldAndUnknownRamCannotSelect() = runBlocking {
        val boundary = ManagedModelSelection.Tier.SMALL_MAX_BYTES
        assertTrue(ManagedModelSelection.Tier.fromPhysicalRam(boundary - 1).small)
        assertTrue(ManagedModelSelection.Tier.fromPhysicalRam(boundary).small)
        assertFalse(ManagedModelSelection.Tier.fromPhysicalRam(boundary + 1).small)
        assertTrue(runCatching { ManagedModelSelection.Tier.fromPhysicalRam(0) }.isFailure)
        val next = fixture("next", 'a'); val env = environment()
        val selection = coordinator(env, listOf(model(next)))
        val stable = ManagedModelSelection.Tier.fromPhysicalRam(boundary)
        selection.change(ManagedModelSelection.Plan(stable, setOf(next.spec.fingerprint), text), source(env, payloads(next)), acknowledge(env))
        assertEquals(stable, coordinator(env, listOf(model(next))).current()!!.tier)
    }

    @Test fun sameWeightsWithChangedNativeOrWorkloadProfileMustActivateAgainWithoutRedownloading() = runBlocking {
        val next = fixture("next", 'a'); val env = environment()
        val selection = coordinator(env, listOf(model(next)))
        val first = plan(next).copy(activationProfileKey = "a".repeat(64))
        val second = first.copy(activationProfileKey = "b".repeat(64))
        var activations = 0
        selection.change(first, source(env, payloads(next))) { activations++; acknowledge(env)(it) }
        val originalBytes = files(env.modelsRoot)
        val repeated = selection.change(first, { _, _ -> error("Same profile must not download") }) { error("Same profile must not reactivate") }
        assertTrue(repeated.unchangedSelection)
        val changed = selection.change(second, { _, _ -> error("The exact same weights must be reused") }) {
            assertEquals("a".repeat(64), selection.current()!!.activationProfileKey)
            activations++; acknowledge(env)(it)
        }
        assertFalse(changed.unchangedSelection)
        assertEquals(2, activations)
        assertEquals(originalBytes, files(env.modelsRoot))
        assertEquals("b".repeat(64), changed.selection!!.activationProfileKey)
        assertEquals("b".repeat(64), coordinator(env, listOf(model(next))).current()!!.activationProfileKey)
    }

    @Test fun activationProfileKeysAreBoundedAndCannotContainControlOrPathCharacters() {
        val next = fixture("next", 'a')
        for (key in listOf("", "a".repeat(129), "profile\nchanged", "../profile", "/profile", "profile\u0000x")) {
            assertTrue(key, runCatching { plan(next).copy(activationProfileKey = key) }.isFailure)
        }
        assertEquals("profile:v2-cpu2.context1024", plan(next).copy(activationProfileKey = "profile:v2-cpu2.context1024").activationProfileKey)
    }

    @Test fun tamperedJournalAndSymlinkModelCannotAuthorizeCleanupOutsideManagedFiles() = runBlocking {
        val old = fixture("old", 'a'); val next = fixture("next", 'b'); val env = environment(); install(env, old)
        val entries = listOf(model(old), model(next)); val selection = coordinator(env, entries, inUse = { true })
        selection.change(plan(next), source(env, payloads(next)), acknowledge(env))
        val journal = File(env.stateRoot, "managed-model-selection.v1")
        val bytes = journal.readBytes(); bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 1).toByte(); journal.writeBytes(bytes)
        val before = files(env.modelsRoot)
        assertTrue(runCatching { coordinator(env, entries).resumeCleanup() }.isFailure)
        assertEquals(before, files(env.modelsRoot))
        val other = environment(); install(other, old)
        val outside = temporary.newFile("external-model").apply { writeText("outside fixture") }
        val modelFile = other.store.modelFileFor(old.spec)
        assertTrue(modelFile.delete()); Files.createSymbolicLink(modelFile.toPath(), outside.toPath())
        val guarded = coordinator(other, entries)
        val result = guarded.change(plan(next), source(other, payloads(next)), acknowledge(other))
        assertEquals(ManagedModelSelection.CleanupState.PENDING, result.cleanup)
        assertEquals("outside fixture", outside.readText()); assertTrue(Files.isSymbolicLink(modelFile.toPath()))
    }
}
