package com.meowmba.shared.core

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Android actual: app-private storage under `context.filesDir`.
 *
 * Android has no ambient application context in common code, so the host
 * Activity must call [init] once before anything touches storage — the same
 * shape the original app uses for its prefs. `MainActivity.onCreate` does this
 * before `setContent`.
 */
actual object AppStorage {

    private var base: File? = null

    /** Idempotent. Call from `Application.onCreate` or `Activity.onCreate`. */
    fun init(context: Context) {
        if (base == null) {
            base = File(context.applicationContext.filesDir, "meowmba").apply { mkdirs() }
        }
    }

    private fun dir(): File = base ?: error(
        "AppStorage.init(context) was never called — invoke it before using storage"
    )

    private fun file(name: String) = File(dir(), name)

    actual fun readText(name: String): String? {
        val target = file(name)
        if (!target.isFile) return null
        return runCatching { target.readText() }.getOrNull()
    }

    actual fun writeText(name: String, content: String) {
        val d = dir()
        d.mkdirs()
        File(d, name).writeText(content)
    }

    actual fun writeTextAtomic(name: String, content: String) {
        val d = dir()
        d.mkdirs()
        val pending = File(d, "$name.pending")
        // fsync before the rename, or the rename can land with the bytes still
        // in the page cache and a power loss leaves a truncated file under the
        // good name. java.nio.file needs API 26; minSdk is 26.
        FileOutputStream(pending).use { out ->
            out.write(content.encodeToByteArray())
            out.flush()
            out.fd.sync()
        }
        Files.move(
            pending.toPath(),
            File(d, name).toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
    }

    actual fun delete(name: String) {
        file(name).delete()
    }

    actual fun location(): String = dir().absolutePath
}
