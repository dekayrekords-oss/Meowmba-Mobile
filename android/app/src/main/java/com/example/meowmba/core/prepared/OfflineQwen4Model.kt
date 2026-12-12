package com.example.meowmba.core.prepared

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.example.meowmba.core.agent.ModelTransferConstraints
import com.example.meowmba.core.flow.FlowSettingsStore
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

object OfflineQwen4Model {
    const val DOWNLOAD_URL =
        "https://huggingface.co/ggml-org/Qwen4-35B-A3B-GGUF/tree/06c1bf24df22f0045948928730f4ac8169a81f30"
    private const val MODEL_DIR = "flow-qwen4-q4-k-m-v1"
    private const val STAGING_DIR = "flow-qwen4-import"
    // A build of the same model the user chose themselves, such as an abliterated one. Its files are not
    // published by the model's maker, so there is no pinned hash: the hashes found at import are recorded
    // for the user to compare with the page they downloaded from.
    private const val ALTERNATIVE_DIR = "flow-qwen4-alternative-v1"
    private const val ALTERNATIVE_MANIFEST = "meow-import.json"
    private val ALTERNATIVE_NAME = Regex("(?i)^(?=.*qwen4)(?=.*35b)(?=.*(?:abliterat|obliterat|uncensored)).*\\.gguf$")
    private val SPLIT_PART = Regex("(?i)-(\\d{5})-of-(\\d{5})\\.gguf$")
    private val GGUF_MAGIC = byteArrayOf('G'.code.toByte(), 'G'.code.toByte(), 'U'.code.toByte(), 'F'.code.toByte())
    private const val GIB = 1_073_741_824L
    internal enum class FlowProfile { DEFAULT, COMPACT, RESIDENT }
    private data class Shard(val part: String, val bytes: Long, val sha256: String) {
        val name = "Qwen4-35B-A3B-Q4_K_M-$part-of-00003.gguf"
    }

    private val shards = listOf(
        Shard("00001", 10_948_032L, "3541f3a49fa532033534566924d059f408365636fb0bb7e43743e3a1868e972c"),
        Shard("00002", 27_989_660_224L, "5adee87dac6970b651dae0221d822f8ffbe99f3dbd49b9f654c750ae091a0634"),
        Shard("00003", 4_897_230_240L, "70d8ede707bb6c36bdd91c3d728b76378e61a991177cdcc7b65bee70dde5f5e7"),
    )
    private val modelBytes = shards.sumOf { it.bytes }
    internal val modelLock = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    sealed interface SetupState {
        data object Idle : SetupState
        data object Preparing : SetupState
        data class Copying(val percent: Int) : SetupState
        data class Failed(val message: String) : SetupState
    }

    private val mutableSetup = MutableStateFlow<SetupState>(SetupState.Idle)
    val setup = mutableSetup.asStateFlow()

    internal fun runtime(context: Context): File? = context.applicationInfo.nativeLibraryDir?.let {
        File(it, "libbmoe-flow.so").takeIf { binary -> binary.isFile && binary.canExecute() }
    }

    internal fun runtimeOptions(
        context: Context,
        microBatch: Int? = null,
        flowProfile: FlowProfile = FlowProfile.DEFAULT,
    ): List<String> {
        val prefs = context.getSharedPreferences(FlowSettingsStore.PREFS_NAME, Context.MODE_PRIVATE)
        val lowerMemory = prefs.getString(FlowSettingsStore.K_QWEN4_LOWER_MEMORY, null) == "true"
        // More of the model kept in memory means fewer reads from storage for each word.
        val base = listOf("--auto", "--cache-ceil-mb", expertCacheCeilingMb(context).toString(), "--routing-dir", "")
        val mapped = listOf("--dense-weights", "mmap", "--cache-mb", "0", "--ubatch", "128")
        return when {
            flowProfile == FlowProfile.COMPACT -> base + mapped + listOf("--threads", "1", "--no-probe-io")
            lowerMemory -> base + mapped
            flowProfile == FlowProfile.RESIDENT -> base + listOf(
                "--dense-weights", "anon", "--dense-mapped", "token_embd.weight;per_layer_token_embd.weight",
                "--cache-mb", "0", "--ubatch", "128",
            )
            microBatch != null -> base + listOf("--ubatch", microBatch.toString())
            else -> base
        }
    }

    internal fun flowProfile(context: Context): FlowProfile {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return FlowProfile.DEFAULT
        val memory = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(memory)
        return when {
            canUseCompactFlowDraft(memory.totalMem, memory.availMem, memory.lowMemory) -> FlowProfile.COMPACT
            canKeepFlowWeightsResident(memory.totalMem, memory.availMem, memory.lowMemory) -> FlowProfile.RESIDENT
            else -> FlowProfile.DEFAULT
        }
    }

    internal fun canUseCompactFlowDraft(totalBytes: Long, availableBytes: Long, lowMemory: Boolean): Boolean =
        !lowMemory && totalBytes in (3 * GIB + GIB / 2)..(4 * GIB) && availableBytes >= 2 * GIB

    // On the 6 GiB test device this keeps about 2.5 GiB of dense weights in RAM and leaves the embedding tables mapped.
    internal fun canKeepFlowWeightsResident(totalBytes: Long, availableBytes: Long, lowMemory: Boolean): Boolean =
        !lowMemory && totalBytes in (5 * GIB)..(6 * GIB) && availableBytes >= 4 * GIB

    /**
     * How much of the model's expert weights the engine may keep in memory. It was 1 GiB everywhere;
     * a phone with room for more reads less from storage per word. Estimates until measured.
     */
    internal fun expertCacheCeilingMb(totalBytes: Long, lowMemory: Boolean): Int = when {
        lowMemory -> 1024
        // The 10.83 GiB Fold lost its project WebView to low memory with the 3 GiB ceiling.
        totalBytes >= 11 * GIB -> 3072
        totalBytes >= 7 * GIB -> 2048
        else -> 1024
    }

    private fun expertCacheCeilingMb(context: Context): Int {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return 1024
        val memory = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(memory)
        return expertCacheCeilingMb(memory.totalMem, memory.lowMemory)
    }

    /**
     * The largest context this phone is given. The key-value cache grows with it, so smaller phones get less.
     * These ceilings are estimates until each is measured on a device.
     */
    internal fun contextCeiling(totalBytes: Long, lowMemory: Boolean): Int = when {
        lowMemory -> 4096
        // A 12 GB phone reports about 10.8 GiB. The Fold ran 32,768 in build 281 with engine memory near 1.8 GiB.
        totalBytes >= 10 * GIB -> 32768
        totalBytes >= 7 * GIB -> 16384
        totalBytes >= 5 * GIB -> 8192
        else -> 4096
    }

    fun contextCeiling(context: Context): Int {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return 4096
        val memory = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(memory)
        return contextCeiling(memory.totalMem, memory.lowMemory)
    }

    /** About three bytes a token for code and prose; high on purpose, so a prompt is never cut. */
    internal fun promptTokens(prompt: String): Int = prompt.toByteArray().size / 3 + 64

    /**
     * The smallest step that holds the prompt and the answer, never under [floor] or over [ceiling]. The engine
     * reads a prompt at about seven tokens a second, so a job only gets the room it needs. Null: it cannot fit.
     */
    internal fun contextFor(promptTokens: Int, outputTokens: Int, floor: Int, ceiling: Int): Int? {
        val needed = promptTokens + outputTokens + 128
        if (needed > ceiling) return null
        var size = minOf(floor, ceiling)
        while (size < needed) size *= 2
        return minOf(size, ceiling)
    }

    /** Model start, prompt reading at seven tokens a second and writing at two, with a margin. */
    internal fun limitSeconds(promptTokens: Int, outputTokens: Int): Long =
        maxOf(1100L, 240L + promptTokens / 5 + outputTokens * 6L / 10)

    /** Every one-shot use of Qwen 4 goes through here, so a loaded session is closed first and its lock freed. */
    internal fun runtimeCommand(context: Context, engine: List<String>): List<String> {
        Qwen4Session.close()
        return lockedCommand(context, engine)
    }

    internal fun lockedCommand(context: Context, engine: List<String>): List<String> {
        Qwen4Conversation.closeLocked()
        if (!File("/system/bin/flock").canExecute()) return engine
        // Holding the descriptor through exec releases the lock when the model process exits.
        val lock = File(context.noBackupFilesDir, "meow-qwen4-runtime.lock")
        return listOf(
            "/system/bin/sh", "-c",
            "{ /system/bin/flock -xn 9 || exit 75; exec \"$@\"; } 9>>\"$0\"",
            lock.absolutePath,
        ) + engine
    }

    fun isSupported(context: Context): Boolean = runtime(context) != null
    fun isInstalled(context: Context): Boolean = installedModel(context) != null

    data class ImportedFile(val name: String, val bytes: Long, val sha256: String)

    /** The files of a user-chosen build, with the hashes recorded when they were imported. */
    fun alternativeFiles(context: Context): List<ImportedFile> = runCatching {
        val dir = File(context.noBackupFilesDir, ALTERNATIVE_DIR)
        val files = org.json.JSONObject(File(dir, ALTERNATIVE_MANIFEST).readText()).getJSONArray("files")
        (0 until files.length()).map { index ->
            val file = files.getJSONObject(index)
            ImportedFile(file.getString("name"), file.getLong("bytes"), file.getString("sha256"))
        }.takeIf { list -> list.isNotEmpty() && list.all { File(dir, it.name).let { f -> f.isFile && f.length() == it.bytes } } }
    }.getOrNull().orEmpty()

    fun usesAlternative(context: Context): Boolean = alternativeFiles(context).isNotEmpty()

    /** Which complete model in a folder to import: a single file, or every part of one split set. */
    internal fun alternativeSet(names: Collection<String>): List<String>? {
        val candidates = names.filter { ALTERNATIVE_NAME.matches(it) }
        val groups = candidates.groupBy { SPLIT_PART.replace(it, "") }
        // Several quantisations may sit in one folder. Q4_K_M is the one the phone engine is tuned for.
        val chosen = groups.entries.singleOrNull()
            ?: groups.entries.singleOrNull { it.key.contains("q4_k_m", ignoreCase = true) }
            // orcarouter's recommended build ships as Mix-33G (for 32 GB machines) beside a smaller Mix-31G.
            ?: groups.entries.singleOrNull { it.key.contains("mix-33g", ignoreCase = true) }
            ?: return null
        val parts = chosen.value.sorted()
        val split = parts.mapNotNull { SPLIT_PART.find(it) }
        if (split.isEmpty()) return parts.singleOrNull()?.let(::listOf)
        val total = split.first().groupValues[2].toInt()
        val complete = split.size == parts.size && parts.size == total &&
            split.map { it.groupValues[1].toInt() } == (1..total).toList() && split.all { it.groupValues[2].toInt() == total }
        return if (complete) parts else null
    }

    internal fun installedModel(context: Context): File? {
        // A build the user imported on purpose is the one they want used.
        alternativeFiles(context).firstOrNull()?.let { return File(File(context.noBackupFilesDir, ALTERNATIVE_DIR), it.name) }
        return standardModel(context)
    }

    private fun standardModel(context: Context): File? {
        val dir = File(context.noBackupFilesDir, MODEL_DIR)
        val complete = shards.all { shard ->
            File(dir, shard.name).let { it.isFile && it.length() == shard.bytes }
        }
        return if (complete) File(dir, shards.first().name) else null
    }

    fun install(context: Context, tree: Uri) {
        val app = context.applicationContext
        changeModel {
            requireSetup(isSupported(app), "This build cannot run Qwen 4.")
            // The standard build already in place does not stop the user importing a build of their own.
            if (usesAlternative(app)) return@changeModel

            val resolver = app.contentResolver
            val treeId = DocumentsContract.getTreeDocumentId(tree)
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeId)
            val found = mutableMapOf<String, Uri>()
            val sizes = mutableMapOf<String, Long>()
            resolver.query(
                children,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_SIZE),
                null, null, null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val name = cursor.getString(0) ?: continue
                    if (name.endsWith(".gguf", ignoreCase = true)) {
                        found[name] = DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(1))
                        sizes[name] = if (cursor.isNull(2)) -1L else cursor.getLong(2)
                    }
                }
            }
            if (!found.keys.containsAll(shards.map { it.name })) {
                val chosen = alternativeSet(found.keys)
                requireSetup(chosen != null, "Choose the folder with all three Qwen 4 Q4_K_M files, or one complete " +
                    "abliterated Qwen4-35B-A3B Q4_K_M GGUF.")
                val known = chosen!!.all { (sizes[it] ?: -1L) > 0 }
                installAlternative(app, chosen.map { it to found.getValue(it) }, if (known) chosen.sumOf { sizes.getValue(it) } else -1L)
                return@changeModel
            }
            if (standardModel(app) != null) return@changeModel

            val root = app.noBackupFilesDir
            val staging = File(root, STAGING_DIR)
            requireSetup(staging.deleteRecursively(), "Couldn't clear the previous incomplete import.")
            requireSetup(root.usableSpace >= modelBytes + ModelTransferConstraints.STORAGE_RESERVE_BYTES,
                "Free about 33 GB to import Qwen 4.")
            val destination = File(root, MODEL_DIR)
            requireSetup(!destination.exists() || destination.deleteRecursively(), "Couldn't replace the incomplete model.")
            requireSetup(staging.mkdir(), "Couldn't prepare space for Qwen 4.")

            try {
                var copied = 0L
                val buffer = ByteArray(1024 * 1024)
                for (shard in shards) {
                    val hash = MessageDigest.getInstance("SHA-256")
                    var size = 0L
                    val input = resolver.openInputStream(found.getValue(shard.name))
                        ?: throw SetupException("Couldn't open the selected model files.")
                    input.use { source ->
                        File(staging, shard.name).outputStream().use { out ->
                            while (true) {
                                val count = source.read(buffer)
                                if (count < 0) break
                                size += count
                                requireSetup(size <= shard.bytes, "A model file has an unexpected size.")
                                out.write(buffer, 0, count)
                                hash.update(buffer, 0, count)
                                copied += count
                                mutableSetup.value = SetupState.Copying((100 * copied / modelBytes).toInt().coerceAtMost(99))
                            }
                            out.fd.sync()
                        }
                    }
                    val digest = hash.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
                    requireSetup(size == shard.bytes && digest == shard.sha256, "A model file didn't match the verified Qwen 4 download.")
                }
                requireSetup(staging.renameTo(destination), "Couldn't finish installing the verified model.")
            } finally {
                staging.deleteRecursively()
            }
        }
    }

    private fun installAlternative(app: Context, files: List<Pair<String, Uri>>, expectedBytes: Long) {
        val root = app.noBackupFilesDir
        // Q4_K_M builds of this model are about 33 to 36 GB. Anything far outside that is another model or a partial download.
        requireSetup(expectedBytes < 0 || expectedBytes in (24 * GIB)..(44 * GIB),
            "That file is not the size of a Qwen4-35B-A3B Q4_K_M build. Check the download finished.")
        val staging = File(root, STAGING_DIR)
        requireSetup(staging.deleteRecursively(), "Couldn't clear the previous incomplete import.")
        requireSetup(root.usableSpace >= maxOf(expectedBytes, 33 * GIB) + ModelTransferConstraints.STORAGE_RESERVE_BYTES,
            "Free about 36 GB to import this Qwen 4 build.")
        val destination = File(root, ALTERNATIVE_DIR)
        requireSetup(!destination.exists() || destination.deleteRecursively(), "Couldn't replace the earlier import.")
        requireSetup(staging.mkdir(), "Couldn't prepare space for Qwen 4.")
        try {
            var copied = 0L
            val total = if (expectedBytes > 0) expectedBytes else 34 * GIB
            val buffer = ByteArray(1024 * 1024)
            val manifest = org.json.JSONArray()
            for ((name, uri) in files) {
                // The name becomes a path on this phone, so it must be a plain file name.
                requireSetup(name == File(name).name && !name.startsWith("."), "A model file has an unusable name.")
                val hash = MessageDigest.getInstance("SHA-256")
                var size = 0L
                val input = app.contentResolver.openInputStream(uri) ?: throw SetupException("Couldn't open the selected model files.")
                input.use { source ->
                    File(staging, name).outputStream().use { out ->
                        while (true) {
                            val count = source.read(buffer)
                            if (count < 0) break
                            if (size == 0L) requireSetup(count >= 4 && buffer.copyOf(4).contentEquals(GGUF_MAGIC),
                                "A selected file is not a GGUF model.")
                            size += count
                            copied += count
                            requireSetup(copied <= 44 * GIB, "The selected files are too large to be this model.")
                            out.write(buffer, 0, count)
                            hash.update(buffer, 0, count)
                            mutableSetup.value = SetupState.Copying((100 * copied / total).toInt().coerceIn(0, 99))
                        }
                        out.fd.sync()
                    }
                }
                requireSetup(size > 0, "A selected model file is empty.")
                manifest.put(org.json.JSONObject().put("name", name).put("bytes", size)
                    .put("sha256", hash.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }))
            }
            requireSetup(copied >= 24 * GIB, "The selected files are too small to be this model. Check the download finished.")
            File(staging, ALTERNATIVE_MANIFEST).writeText(org.json.JSONObject().put("files", manifest).toString())
            requireSetup(staging.renameTo(destination), "Couldn't finish installing the model.")
        } finally {
            staging.deleteRecursively()
        }
    }

    /** Goes back to the standard build if it is installed. */
    fun removeAlternative(context: Context) {
        val root = context.applicationContext.noBackupFilesDir
        changeModel {
            requireSetup(File(root, ALTERNATIVE_DIR).deleteRecursively(), "Couldn't remove the imported Qwen 4 build.")
        }
    }

    fun remove(context: Context) {
        val root = context.applicationContext.noBackupFilesDir
        changeModel {
            requireSetup(File(root, MODEL_DIR).deleteRecursively() && File(root, ALTERNATIVE_DIR).deleteRecursively(),
                "Couldn't remove Qwen 4.")
        }
    }

    private fun changeModel(change: () -> Unit) {
        if (!modelLock.tryLock()) {
            if (mutableSetup.value is SetupState.Idle || mutableSetup.value is SetupState.Failed) {
                mutableSetup.value = SetupState.Failed("Qwen 4 is in use. Try again in a moment.")
            }
            return
        }
        mutableSetup.value = SetupState.Preparing
        scope.launch {
            try {
                Qwen4Conversation.closeLocked()
                change()
                mutableSetup.value = SetupState.Idle
            } catch (e: SetupException) {
                mutableSetup.value = SetupState.Failed(e.message.orEmpty())
            } catch (_: Exception) {
                mutableSetup.value = SetupState.Failed("Couldn't access the model files. Check storage and try again.")
            } finally {
                modelLock.unlock()
            }
        }
    }

    private class SetupException(message: String) : IllegalStateException(message)
    private fun requireSetup(value: Boolean, message: String) {
        if (!value) throw SetupException(message)
    }
}
