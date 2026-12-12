package com.example.meowmba.core.ring

/** Legacy selected-profile metadata only locates the SR16; it must never replace the R08 mouse settings. */
internal fun ringRoleSettingsFile(role: RingProfile, displayFile: String?, legacySelectedFile: String?): String {
    if (role == RingProfile.R08) return "smart_ring"
    fun valid(file: String?) = file != null && Regex("smart_ring_sr16(?:_[0-9A-Fa-f]{12})?").matches(file)
    return when {
        valid(displayFile) -> displayFile!!
        valid(legacySelectedFile) -> legacySelectedFile!!
        else -> "smart_ring_sr16"
    }
}
