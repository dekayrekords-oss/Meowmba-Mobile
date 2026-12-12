package com.example.meowmba.ui.companion

/** Retain the existing large-file warning as advice, not a calibrated loading
 * gate. A file below this threshold is not proven safe: runtime/context overhead
 * varies, and measured model-specific admission remains separate. */
internal object LocalModelMemoryAdvice {
    fun warning(modelBytes: Long, totalRamBytes: Long): String? =
        if (modelBytes > 0 && totalRamBytes > 0 && modelBytes.toDouble() > totalRamBytes.toDouble() * 0.45)
            "This model is large for this phone and may run out of memory. Consider a smaller model."
        else null
}
