package com.example.meowmba.core.agent.bundles

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Durable selection, then cleanup: a download alone never retires a working
 * model. The caller supplies only its trusted pinned catalog, and must serialize
 * pin changes with [ReleasedFileLease]. No directory discovery or import scan is
 * performed. APK assets cannot be reclaimed here; removing their extracted copy
 * would only cause another extraction and is deliberately excluded.
 *
 * Installation/verification and deletion hold the same acknowledged native-file
 * lease used by the runtime. Activation runs outside that lease so real inference
 * can acquire it. A success receipt must follow an actual successful activation
 * for every required capability, never just existence or a model-card claim.
 * This coordinator does not select a cloud provider, grant permissions, run GC,
 * or change a RAM admission policy.
 */
class ManagedModelSelection(
    stateDirectory: File,
    private val store: Lfm3BundleStore,
    models: Collection<Model>,
    private val lease: ReleasedFileLease,
    private val availableStorageBytes: () -> Long = { stateDirectory.usableSpace },
    private val storageReserveBytes: Long = Lfm3BundleStore.STORAGE_RESERVE_BYTES,
    private val protectedFingerprints: () -> Set<String> = { emptySet() },
    private val inUse: (String) -> Boolean = { false },
) {
    enum class Origin { OPTIONAL_DOWNLOAD, APK_BUNDLED, USER_IMPORT }

    data class Model(
        val spec: Lfm3BundleSpec,
        val origin: Origin,
        val redownloadable: Boolean = origin == Origin.OPTIONAL_DOWNLOAD,
        val pinned: Boolean = false,
    )

    /** Binary threshold, intentionally conservative at exactly 4 GiB. Android's
     * reported physical total, not transient available RAM, determines this tier.
     * Dynamic available-memory admission remains a separate runtime decision. */
    data class Tier private constructor(val physicalRamBytes: Long, val small: Boolean) {
        companion object {
            const val SMALL_MAX_BYTES = 4L * 1024 * 1024 * 1024
            fun fromPhysicalRam(totalBytes: Long): Tier {
                require(totalBytes > 0) { "Physical RAM must be known before automatic model selection" }
                return Tier(totalBytes, totalBytes <= SMALL_MAX_BYTES)
            }
        }
    }

    data class Plan(
        val tier: Tier,
        val desiredFingerprints: Set<String>,
        val requiredCapabilities: Set<Lfm3Capability>,
        /** Separate from weight identity: bind activation to the exact reviewed
         * runtime binary and workload. Production adapters supply their pinned
         * profile hash; the default exists for legacy synthetic fixtures only. */
        val activationProfileKey: String = LEGACY_ACTIVATION_PROFILE_KEY,
    ) {
        init { requireProfileKey(activationProfileKey) }
    }

    data class Selection(
        val tier: Tier,
        val fingerprints: Set<String>,
        val requiredCapabilities: Set<Lfm3Capability>,
        val activationProfileKey: String = LEGACY_ACTIVATION_PROFILE_KEY,
    ) {
        init { requireProfileKey(activationProfileKey) }
    }

    /** Implement with LocalInferenceRuntime.withReleasedBundleFiles. Completion
     * means native cancellation/destruction acknowledged, not merely scheduled.
     * Pin/protection changes must use this same serialized ownership boundary. */
    interface ReleasedFileLease {
        suspend fun <T> withReleased(block: suspend () -> T): T
    }

    class ActivationRequest internal constructor(
        val transactionId: String,
        val selection: Selection,
        val bundles: List<VerifiedLfm3Bundle>,
    ) {
        /** Only call after the selected bundles have actually succeeded. The
         * nonce binds this acknowledgement to this request's exact selection. */
        fun acknowledgeSuccessful(capabilities: Set<Lfm3Capability>): ActivationReceipt {
            require(capabilities.containsAll(selection.requiredCapabilities)) {
                "Replacement activation has not validated every required capability"
            }
            require(bundles.flatMap { it.spec.capabilities }.toSet().containsAll(capabilities))
            return ActivationReceipt(this, immutableSet(capabilities))
        }
    }

    class ActivationReceipt internal constructor(
        internal val request: ActivationRequest,
        val successfulCapabilities: Set<Lfm3Capability>,
    )

    enum class CleanupState { COMPLETE, PENDING }
    data class Result(
        val selection: Selection?,
        val cleanup: CleanupState,
        val removedFingerprints: Set<String> = emptySet(),
        val preservedFingerprints: Set<String> = emptySet(),
        val pendingFingerprints: Set<String> = emptySet(),
        val rolledBackUnacknowledgedActivation: Boolean = false,
        /** Repeated specs checks do not unload/reinstall the same selection.
         * The runtime still verifies its bundle on use; this is not a new
         * integrity or inference verdict for files changed after activation. */
        val unchangedSelection: Boolean = false,
    )

    private enum class Phase { STABLE, PREPARED, COMMITTED }
    private data class State(
        val phase: Phase,
        val current: Selection?,
        val transactionId: String? = null,
        val proposed: Selection? = null,
        val pending: Set<String> = emptySet(),
    )

    private val directory: File
    private val catalog: Map<String, Model>
    private val mutex: Mutex
    private val stateFile: File

    init {
        require(storageReserveBytes >= 0)
        require(!Files.isSymbolicLink(stateDirectory.toPath())) { "Selection state cannot be a symbolic link" }
        directory = stateDirectory.canonicalFile
        stateFile = File(directory, "managed-model-selection.v1")
        require(models.size in 1..MAX_MODELS)
        catalog = models.map { it.copy(spec = it.spec.frozen()) }.associateBy { it.spec.fingerprint }
        require(catalog.size == models.size) { "Duplicate model fingerprint" }
        mutex = locks.computeIfAbsent(directory.path) { Mutex() }
    }

    /** Atomic journal replacement lets observers read the last committed
     * selection while a long download/activation holds the transaction mutex. */
    suspend fun current(): Selection? = withContext(Dispatchers.IO) { readState().current }

    /** New files must fit alongside the existing fallback and all staging plus
     * reserve. Old files are never counted as free until activation and cleanup
     * have completed. Failure/cancellation before commit preserves the previous
     * selection and every old model; BundleStore owns its partial-stage cleanup. */
    suspend fun change(
        plan: Plan,
        sourceFor: suspend (Lfm3BundleSpec, Lfm3BundleFile) -> InputStream,
        activate: suspend (ActivationRequest) -> ActivationReceipt,
    ): Result = withContext(Dispatchers.IO) {
        mutex.withLock {
            val before = recoverPrepared(readState())
            check(before.phase != Phase.COMMITTED || before.pending.isEmpty()) {
                "Resume the previous cleanup before another model selection"
            }
            val selection = freezeAndValidate(plan, before.current)
            if (before.phase == Phase.STABLE && before.current == selection) {
                return@withLock Result(selection, CleanupState.COMPLETE, unchangedSelection = true)
            }
            val transactionId = UUID.randomUUID().toString()
            val verified = lease.withReleased {
                val existing = selection.fingerprints.associateWith { key -> store.verified(model(key).spec) }
                val staging = existing.filterValues { it == null }.keys.fold(JOURNAL_RESERVE_BYTES) { total, key ->
                    Math.addExact(total, Math.addExact(model(key).spec.totalBytes, JOURNAL_RESERVE_BYTES))
                }
                val free = availableStorageBytes()
                check(free >= storageReserveBytes && staging <= free - storageReserveBytes) {
                    "Not enough storage to retain the working models while installing replacements and reserve"
                }
                selection.fingerprints.map { key ->
                    currentCoroutineContext().ensureActive()
                    existing[key] ?: store.install(model(key).spec, source = { file -> sourceFor(model(key).spec, file) })
                }
            }
            currentCoroutineContext().ensureActive()
            writeState(State(Phase.PREPARED, before.current, transactionId, selection))
            val request = ActivationRequest(transactionId, selection, Collections.unmodifiableList(verified))
            val receipt = activate(request)
            check(receipt.request === request && receipt.successfulCapabilities.containsAll(selection.requiredCapabilities)) {
                "Activation acknowledgement belongs to another selection"
            }
            currentCoroutineContext().ensureActive()
            // One atomic file commits both the new selection and the complete
            // deletion queue. A crash cannot publish cleanup without selection.
            val pending = catalog.filter { (key, entry) ->
                key !in selection.fingerprints && disposable(entry)
            }.keys.toSet()
            val committed = State(Phase.COMMITTED, selection, transactionId, pending = pending)
            writeState(committed)
            cleanup(committed)
        }
    }

    /** PREPARED after a crash has no durable success acknowledgement: roll back
     * the selection, delete nothing. COMMITTED cleanup is idempotent and rehashes
     * the replacement before touching any superseded files. */
    suspend fun resumeCleanup(): Result = withContext(Dispatchers.IO) {
        mutex.withLock {
            val state = readState()
            if (state.phase == Phase.PREPARED) {
                val restored = recoverPrepared(state)
                Result(restored.current, CleanupState.COMPLETE, rolledBackUnacknowledgedActivation = true)
            } else cleanup(state)
        }
    }

    /** A damaged, unused canonical bundle must not trap every future model
     * switch behind cleanup. The user can choose to keep it (normally also pin
     * it in the caller's persisted protection set). No file is changed here.
     * A retired/partially deleted directory cannot be forgotten: its journal is
     * retained until cleanup or an explicit repair can account for those bytes.
     * Keep historical pinned specs in the catalog until their journal retires. */
    suspend fun preservePending(fingerprints: Set<String>): Result = withContext(Dispatchers.IO) {
        mutex.withLock {
            val wanted = fingerprints.toSet().onEach(::model)
            val state = readState()
            if (state.phase != Phase.COMMITTED) return@withLock Result(state.current, CleanupState.COMPLETE)
            val remaining = state.pending.toMutableSet()
            val kept = linkedSetOf<String>()
            lease.withReleased {
                for (key in wanted.intersect(state.pending)) {
                    val retired = retiredDirectory(model(key).spec, checkNotNull(state.transactionId))
                    if (!Files.exists(retired.toPath(), NOFOLLOW_LINKS)) { remaining -= key; kept += key }
                }
                writeState(if (remaining.isEmpty()) State(Phase.STABLE, state.current) else state.copy(pending = remaining.toSet()))
            }
            Result(state.current, if (remaining.isEmpty()) CleanupState.COMPLETE else CleanupState.PENDING,
                preservedFingerprints = kept, pendingFingerprints = remaining.toSet())
        }
    }

    private fun freezeAndValidate(plan: Plan, previous: Selection?): Selection {
        val desired = plan.desiredFingerprints.toSet()
        val required = plan.requiredCapabilities.toSet()
        require(desired.size in 1..MAX_MODELS && required.isNotEmpty())
        desired.forEach(::model)
        require(required.containsAll(previous?.requiredCapabilities.orEmpty())) {
            "Keep the existing required capability set when changing automatic models"
        }
        require(desired.flatMap { model(it).spec.capabilities }.toSet().containsAll(required)) {
            "The replacement set does not cover every required capability"
        }
        return Selection(Tier.fromPhysicalRam(plan.tier.physicalRamBytes), immutableSet(desired), immutableSet(required), plan.activationProfileKey)
    }

    private suspend fun cleanup(initial: State): Result {
        if (initial.phase != Phase.COMMITTED) return Result(initial.current, CleanupState.COMPLETE)
        val selection = checkNotNull(initial.current)
        val removed = linkedSetOf<String>()
        val preserved = linkedSetOf<String>()
        val pending = initial.pending.toMutableSet()
        var state = initial
        lease.withReleased {
            // If a replacement is missing/corrupt, preserve every old file.
            check(selection.fingerprints.all { store.verified(model(it).spec) != null }) {
                "Replacement verification failed; superseded models were preserved"
            }
            for (key in initial.pending.sorted()) {
                currentCoroutineContext().ensureActive()
                val entry = model(key)
                if (key in selection.fingerprints || !disposable(entry) || key in protectedFingerprints()) {
                    // Before retirement this is a normal complete directory.
                    // If an earlier deletion failed, retain its journal instead
                    // of forgetting a partially retired protected bundle.
                    if (Files.exists(retiredDirectory(entry.spec, checkNotNull(state.transactionId)).toPath(), NOFOLLOW_LINKS)) continue
                    preserved += key; pending -= key
                } else if (!inUse(key)) {
                    try {
                        if (retireAndDelete(entry.spec, checkNotNull(state.transactionId))) removed += key
                        pending -= key
                    } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (_: Exception) { /* Queue remains durable for explicit resume. */ }
                }
                state = state.copy(pending = pending.toSet())
                writeState(state)
            }
        }
        if (pending.isEmpty()) writeState(State(Phase.STABLE, selection))
        return Result(selection, if (pending.isEmpty()) CleanupState.COMPLETE else CleanupState.PENDING,
            removed, preserved, pending.toSet())
    }

    private fun disposable(model: Model): Boolean =
        model.origin == Origin.OPTIONAL_DOWNLOAD && model.redownloadable && !model.pinned

    private fun model(key: String): Model = checkNotNull(catalog[key]) { "Unknown pinned model fingerprint" }

    private fun recoverPrepared(state: State): State {
        if (state.phase != Phase.PREPARED) return state
        return State(Phase.STABLE, state.current).also(::writeState)
    }

    private fun retiredDirectory(spec: Lfm3BundleSpec, transaction: String): File =
        File(store.directoryFor(spec).parentFile, ".retired-selection-$transaction-${spec.revision}-${spec.fingerprint}")

    private suspend fun retireAndDelete(spec: Lfm3BundleSpec, transaction: String): Boolean {
        val target = store.directoryFor(spec).absoluteFile
        val parent = target.parentFile
        val root = parent.parentFile
        check(!Files.isSymbolicLink(root.toPath()) && root.canonicalFile == root)
        check(!Files.isSymbolicLink(parent.toPath()) && parent.canonicalFile.parentFile == root && parent.name == spec.id)
        val retired = retiredDirectory(spec, transaction)
        check(retired.parentFile == parent && retired.name.length < 240)
        val hasTarget = Files.exists(target.toPath(), NOFOLLOW_LINKS)
        val hasRetired = Files.exists(retired.toPath(), NOFOLLOW_LINKS)
        check(!(hasTarget && hasRetired)) { "Conflicting model retirement paths" }
        if (hasTarget) {
            check(store.verified(spec) != null) { "Unverified model is not eligible for automatic cleanup" }
            Files.move(target.toPath(), retired.toPath(), ATOMIC_MOVE)
        } else if (!hasRetired) return false // Already removed before journal update.
        check(!Files.isSymbolicLink(retired.toPath()) && retired.isDirectory && retired.canonicalFile.parentFile == parent)
        val entries = spec.files.associateBy { it.name }
        val names = checkNotNull(retired.list()).toSet()
        check(names.all { it in entries || it == Lfm3BundleStore.COMPLETE_MARKER }) { "Unexpected retired bundle content" }
        // A crash can leave a partially deleted retired directory. Every
        // remaining leaf must still be a pinned ordinary file, never a link.
        for (name in names.sorted()) {
            currentCoroutineContext().ensureActive()
            val file = File(retired, name)
            check(!Files.isSymbolicLink(file.toPath()) && file.isFile && file.canonicalFile.parentFile == retired)
            val expected = entries[name]
            if (expected != null) {
                check(file.length() == expected.bytes && digest(file) == expected.sha256) { "Retired bundle integrity changed" }
            } else {
                val marker = "meowmba-lfm3-bundle-v1\n${spec.id}\n${spec.revision}\n${spec.fingerprint}\n".toByteArray()
                check(file.length() == marker.size.toLong() && file.readBytes().contentEquals(marker))
            }
        }
        // Validation completes before any deletion; no recursion or symlink
        // following is used. A failed unlink leaves the durable queue intact.
        for (name in names.sorted()) {
            currentCoroutineContext().ensureActive()
            Files.delete(File(retired, name).toPath())
        }
        Files.delete(retired.toPath())
        return true
    }

    private suspend fun digest(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun ensureStateDirectory() {
        check(!Files.isSymbolicLink(directory.toPath()) && directory.canonicalFile == directory)
        check(directory.isDirectory || directory.mkdirs()) { "Could not create model-selection state directory" }
        check(!Files.isSymbolicLink(stateFile.toPath()))
    }

    private fun writeState(state: State) {
        ensureStateDirectory()
        val payload = ByteArrayOutputStream().also { bytes -> DataOutputStream(bytes).use { out ->
            out.writeUTF(MAGIC); out.writeUTF(state.phase.name)
            out.writeSelection(state.current); out.writeUTF(state.transactionId.orEmpty())
            out.writeSelection(state.proposed); out.writeStrings(state.pending)
        } }.toByteArray()
        check(payload.size <= MAX_STATE_BYTES - 32)
        val temporary = File(directory, ".selection-${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(temporary).use { out -> out.write(payload); out.write(MessageDigest.getInstance("SHA-256").digest(payload)); out.fd.sync() }
            Files.move(temporary.toPath(), stateFile.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { Files.deleteIfExists(temporary.toPath()) }
    }

    private fun readState(): State {
        check(!Files.isSymbolicLink(directory.toPath()) && directory.canonicalFile == directory)
        if (!Files.exists(directory.toPath(), NOFOLLOW_LINKS)) return State(Phase.STABLE, null)
        check(directory.isDirectory && !Files.isSymbolicLink(stateFile.toPath()))
        if (!Files.exists(stateFile.toPath(), NOFOLLOW_LINKS)) return State(Phase.STABLE, null)
        check(stateFile.isFile && stateFile.length() in 33..MAX_STATE_BYTES.toLong()) { "Invalid selection journal" }
        val bytes = stateFile.readBytes()
        val payload = bytes.copyOf(bytes.size - 32)
        check(MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(payload), bytes.copyOfRange(payload.size, bytes.size))) {
            "Selection journal integrity failed; no automatic cleanup is permitted"
        }
        return DataInputStream(ByteArrayInputStream(payload)).use { input ->
            check(input.readUTF() == MAGIC)
            val phase = Phase.valueOf(input.readUTF())
            val current = input.readSelection()
            val transaction = input.readUTF().ifEmpty { null }
            if (transaction != null) check(UUID.fromString(transaction).toString() == transaction)
            val proposed = input.readSelection()
            val pending = input.readStrings().onEach(::model)
            check(input.available() == 0)
            when (phase) {
                Phase.STABLE -> check(transaction == null && proposed == null && pending.isEmpty())
                Phase.PREPARED -> check(transaction != null && proposed != null && pending.isEmpty())
                Phase.COMMITTED -> check(transaction != null && current != null && proposed == null && pending.none { it in current.fingerprints })
            }
            State(phase, current, transaction, proposed, pending)
        }
    }

    private fun DataOutputStream.writeSelection(value: Selection?) {
        writeBoolean(value != null)
        if (value == null) return
        writeLong(value.tier.physicalRamBytes)
        writeStrings(value.fingerprints); writeStrings(value.requiredCapabilities.map { it.name }.toSet())
        writeUTF(value.activationProfileKey)
    }
    private fun DataInputStream.readSelection(): Selection? {
        if (!readBoolean()) return null
        val tier = Tier.fromPhysicalRam(readLong())
        val keys = readStrings().onEach(::model)
        val capabilities = readStrings().map { Lfm3Capability.valueOf(it) }.toSet()
        val activationProfileKey = readUTF().also(::requireProfileKey)
        check(keys.isNotEmpty() && capabilities.isNotEmpty())
        check(keys.flatMap { model(it).spec.capabilities }.toSet().containsAll(capabilities))
        return Selection(tier, immutableSet(keys), immutableSet(capabilities), activationProfileKey)
    }
    private fun DataOutputStream.writeStrings(values: Set<String>) { writeInt(values.size); values.sorted().forEach(::writeUTF) }
    private fun DataInputStream.readStrings(): Set<String> {
        val count = readInt(); check(count in 0..MAX_MODELS)
        val values = List(count) { readUTF() }; check(values.distinct().size == count)
        return values.toSet()
    }

    companion object {
        // This feature has no shipped journals. Keep the path so an old v1
        // journal is detected and fails closed, rather than silently ignored.
        private const val MAGIC = "meow-managed-model-selection-v2"
        const val LEGACY_ACTIVATION_PROFILE_KEY = "legacy-synthetic-profile-v1"
        private const val MAX_MODELS = 64
        private const val MAX_STATE_BYTES = 64 * 1024
        private const val JOURNAL_RESERVE_BYTES = 64L * 1024
        private val locks = ConcurrentHashMap<String, Mutex>()
        private fun <T> immutableSet(values: Collection<T>): Set<T> = Collections.unmodifiableSet(LinkedHashSet(values))
        private fun requireProfileKey(value: String) {
            require(value.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"))) {
                "Activation profile key must be a bounded stable profile identity"
            }
        }
    }
}
