package com.example.meowmba.core.agent.bundles

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

data class Lfm3BundleProgress(val bundleId: String, val fileName: String, val completedBytes: Long, val totalBytes: Long)

class VerifiedLfm3Bundle internal constructor(
    val spec: Lfm3BundleSpec,
    val directory: File,
    /** A failed cleanup never authorizes deleting unrelated files or hiding disk usage. */
    val retainedBackupDirectory: File? = null,
) {
    val files: Map<String, File> = Collections.unmodifiableMap(spec.files.associate { it.name to File(directory, it.name) })
    val modelFile: File get() = file(spec.model.name)
    fun file(name: String): File = checkNotNull(files[name]) { "File is not part of this verified bundle" }
}

/**
 * Verified revision directories are published with one same-filesystem rename.
 * This class never selects a model or contacts a server by itself. Callers must
 * hold LocalInferenceRuntime's released-file lease during install/repair so no
 * native engine can retain a file that is being replaced. Other revisions and
 * bundles are preserved. A marker alone is never an integrity verdict.
 */
class Lfm3BundleStore(
    root: File,
    private val reserveBytes: Long = STORAGE_RESERVE_BYTES,
    private val availableBytes: () -> Long = { root.usableSpace },
) {
    private val root: File
    private val mutex: Mutex
    init {
        require(reserveBytes >= 0)
        require(!Files.isSymbolicLink(root.toPath())) { "Bundle root cannot be a symbolic link" }
        this.root = root.canonicalFile
        mutex = locks.computeIfAbsent(this.root.path) { Mutex() }
    }

    /** Deterministic, non-creating accessors. Existence is not verification. */
    fun directoryFor(spec: Lfm3BundleSpec): File = File(File(root, spec.id), "${spec.revision}-${spec.fingerprint}")
    fun modelFileFor(spec: Lfm3BundleSpec): File = File(directoryFor(spec), spec.model.name)

    suspend fun verified(spec: Lfm3BundleSpec): VerifiedLfm3Bundle? = withContext(Dispatchers.IO) {
        val pinned = spec.frozen()
        mutex.withLock {
            val folder = directoryFor(pinned)
            if (verifyDirectory(pinned, folder)) VerifiedLfm3Bundle(pinned, folder) else null
        }
    }

    /**
     * Explicit input sources may be packaged assets or approved pinned HTTP.
     * Every byte is bounded while streaming and hashed before publication. Stop
     * closes the active stream; cancellation is rethrown after stage cleanup.
     */
    @OptIn(InternalCoroutinesApi::class)
    suspend fun install(
        spec: Lfm3BundleSpec,
        source: suspend (Lfm3BundleFile) -> InputStream,
        onProgress: (Lfm3BundleProgress) -> Unit = {},
    ): VerifiedLfm3Bundle = withContext(Dispatchers.IO) {
        val pinned = spec.frozen()
        mutex.withLock {
            val target = directoryFor(pinned)
            if (verifyDirectory(pinned, target)) return@withLock VerifiedLfm3Bundle(pinned, target)
            val parent = ensureBundleParent(pinned)
            val marker = marker(pinned)
            val total = Math.addExact(pinned.totalBytes, marker.size.toLong())
            checkSpace(total)
            val stage = File(parent, ".stage-${pinned.revision}-${UUID.randomUUID()}")
            check(stage.mkdir()) { "Could not create bundle staging directory" }
            val active = AtomicReference<InputStream?>(null)
            val job = currentCoroutineContext()[Job]
            val cancellation = job?.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { reason ->
                if (reason != null) runCatching { active.getAndSet(null)?.close() }
            }
            var published = false
            var backup: File? = null
            var completed = 0L
            var failure: Throwable? = null
            try {
                for (file in pinned.files) {
                    currentCoroutineContext().ensureActive()
                    checkSpace(total - completed)
                    val input = source(file)
                    active.set(input)
                    try {
                        currentCoroutineContext().ensureActive()
                        val digest = MessageDigest.getInstance("SHA-256")
                        var count = 0L
                        FileOutputStream(File(stage, file.name)).use { output ->
                            val bytes = ByteArray(64 * 1024)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                var read = input.read(bytes)
                                if (read < 0) break
                                if (read == 0) {
                                    val single = input.read()
                                    if (single < 0) break
                                    bytes[0] = single.toByte(); read = 1
                                }
                                currentCoroutineContext().ensureActive()
                                check(read.toLong() <= file.bytes - count) { "Bundle file exceeds its pinned size" }
                                checkSpace(total - completed)
                                output.write(bytes, 0, read)
                                digest.update(bytes, 0, read)
                                count += read; completed += read
                                onProgress(Lfm3BundleProgress(pinned.id, file.name, completed, pinned.totalBytes))
                            }
                            check(count == file.bytes) { "Bundle file is truncated" }
                            check(digest.digest().hexString() == file.sha256) { "Bundle file SHA-256 does not match" }
                            output.fd.sync()
                        }
                    } finally {
                        if (active.compareAndSet(input, null)) input.close()
                    }
                }
                currentCoroutineContext().ensureActive()
                checkSpace(marker.size.toLong())
                FileOutputStream(File(stage, COMPLETE_MARKER)).use { it.write(marker); it.fd.sync() }
                check(verifyDirectory(pinned, stage)) { "Staged bundle failed complete verification" }
                currentCoroutineContext().ensureActive()
                checkSafeParent(parent)
                // A valid existing revision returned above. Only a corrupt same-
                // revision target is moved aside, after the replacement is ready.
                if (Files.exists(target.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    backup = File(parent, ".backup-${pinned.revision}-${UUID.randomUUID()}")
                    atomicMove(target, checkNotNull(backup))
                }
                try {
                    atomicMove(stage, target)
                    published = true
                } catch (error: Throwable) {
                    backup?.let { old ->
                        if (!Files.exists(target.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                            try { atomicMove(old, target); backup = null }
                            catch (rollback: Throwable) { error.addSuppressed(rollback) }
                        }
                    }
                    throw error
                }
                val retained = backup?.takeIf { runCatching { deleteReservedTree(it, parent) }.isFailure }
                VerifiedLfm3Bundle(pinned, target, retained)
            } catch (error: Throwable) {
                // Closing a blocking stream may report IOException. Preserve the
                // cancellation classification instead of suggesting a retry race.
                val classified = try { currentCoroutineContext().ensureActive(); error }
                catch (cancelled: Throwable) { cancelled }
                failure = classified
                throw classified
            } finally {
                cancellation?.dispose()
                runCatching { active.getAndSet(null)?.close() }
                if (!published) {
                    try { deleteReservedTree(stage, parent) }
                    catch (cleanup: Throwable) {
                        if (failure != null) failure.addSuppressed(cleanup) else throw cleanup
                    }
                }
            }
        }
    }

    private fun ensureBundleParent(spec: Lfm3BundleSpec): File {
        check(!Files.isSymbolicLink(root.toPath())) { "Bundle root changed to a symbolic link" }
        check(root.isDirectory || root.mkdirs()) { "Could not create bundle root" }
        check(root.canonicalFile == root) { "Bundle root changed" }
        val parent = File(root, spec.id)
        check(!Files.isSymbolicLink(parent.toPath())) { "Bundle directory cannot be a symbolic link" }
        check(parent.isDirectory || parent.mkdir()) { "Could not create bundle directory" }
        checkSafeParent(parent)
        return parent
    }

    private fun checkSafeParent(parent: File) {
        check(!Files.isSymbolicLink(root.toPath()) && root.canonicalFile == root)
        check(!Files.isSymbolicLink(parent.toPath()) && parent.canonicalFile.parentFile == root)
    }

    private suspend fun verifyDirectory(spec: Lfm3BundleSpec, folder: File): Boolean {
        currentCoroutineContext().ensureActive()
        if (!root.isDirectory || Files.isSymbolicLink(root.toPath()) || root.canonicalFile != root) return false
        val parent = File(root, spec.id)
        if (!parent.isDirectory || Files.isSymbolicLink(parent.toPath()) || parent.canonicalFile.parentFile != root) return false
        if (!folder.isDirectory || Files.isSymbolicLink(folder.toPath()) || folder.canonicalFile.parentFile != parent) return false
        val expected = spec.files.map { it.name }.toSet() + COMPLETE_MARKER
        if (folder.list()?.toSet() != expected) return false
        val complete = File(folder, COMPLETE_MARKER)
        val expectedMarker = marker(spec)
        if (!safeRegularFile(complete, folder) || complete.length() != expectedMarker.size.toLong() ||
            !complete.readBytes().contentEquals(expectedMarker)) return false
        val bytes = ByteArray(64 * 1024)
        for (entry in spec.files) {
            currentCoroutineContext().ensureActive()
            val file = File(folder, entry.name)
            if (!safeRegularFile(file, folder) || file.length() != entry.bytes) return false
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                var readTotal = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(bytes)
                    if (count < 0) break
                    if (count.toLong() > entry.bytes - readTotal) return false
                    digest.update(bytes, 0, count); readTotal += count
                }
                if (readTotal != entry.bytes) return false
            }
            if (digest.digest().hexString() != entry.sha256) return false
        }
        return true
    }

    private fun safeRegularFile(file: File, parent: File): Boolean =
        !Files.isSymbolicLink(file.toPath()) && file.isFile && file.canonicalFile.parentFile == parent

    private fun marker(spec: Lfm3BundleSpec) = "meowmba-lfm3-bundle-v1\n${spec.id}\n${spec.revision}\n${spec.fingerprint}\n".toByteArray(Charsets.UTF_8)

    private fun checkSpace(needed: Long) {
        val free = availableBytes()
        check(needed >= 0 && free >= reserveBytes && needed <= free - reserveBytes) {
            "Not enough free storage for the complete model bundle and storage reserve"
        }
    }

    private fun atomicMove(source: File, target: File) {
        check(source.parentFile == target.parentFile && source.parentFile.canonicalFile == source.parentFile)
        check(!Files.exists(target.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) { "Bundle destination already exists" }
        Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    /** No FOLLOW_LINKS: deleting a corrupt symlink removes only the link itself. */
    private fun deleteReservedTree(folder: File, parent: File) {
        check(folder.parentFile == parent && (folder.name.startsWith(".stage-") || folder.name.startsWith(".backup-")))
        checkSafeParent(parent)
        if (!Files.exists(folder.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
        Files.walkFileTree(folder.toPath(), object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file); return FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(dir: Path, error: java.io.IOException?): FileVisitResult {
                if (error != null) throw error
                Files.delete(dir); return FileVisitResult.CONTINUE
            }
        })
    }

    companion object {
        const val STORAGE_RESERVE_BYTES = 512L * 1024 * 1024
        internal const val COMPLETE_MARKER = ".complete"
        private val locks = ConcurrentHashMap<String, Mutex>()
    }
}
