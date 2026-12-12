package com.meowmba.shared.core

import java.nio.file.Files

/**
 * Android actual.
 *
 * `Files.createTempDirectory` resolves to the app's private cache dir on
 * Android, so no permission is needed and nothing lands in shared storage.
 */
actual object PlatformTemp {
    actual fun createDirectory(prefix: String): String =
        Files.createTempDirectory(prefix).toString()
}
