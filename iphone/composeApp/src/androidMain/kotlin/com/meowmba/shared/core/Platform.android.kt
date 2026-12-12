package com.meowmba.shared.core

/** Android actual: android.os.SystemClock for monotonic-adjacent wall time. */
actual object PlatformTime {
    actual fun currentMillis(): Long = System.currentTimeMillis()

    actual fun utcOffsetMinutes(): Int =
        java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60_000
}

actual object PlatformId {
    actual fun shortId(): String {
        val bytes = ByteArray(4)
        java.security.SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    actual fun uuid(): String = java.util.UUID.randomUUID().toString()
}

actual object DeviceInfo {
    actual fun ramBytes(): Long = Runtime.getRuntime().maxMemory()
    actual fun cpuCores(): Int = Runtime.getRuntime().availableProcessors()
    actual fun osName(): String = "Android"
    actual fun osVersion(): String = "API ${android.os.Build.VERSION.SDK_INT}"
    actual fun is64Bit(): Boolean = android.os.Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()
    actual fun hasNeuralAccelerator(): Boolean = false
    actual fun appVersion(): String = ""
}
