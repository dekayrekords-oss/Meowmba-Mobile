package com.meowmba.shared.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** The iOS host supplies the offline renderer and its StoreKit-backed picker. */
internal object LivingFaces {
    var openPicker: ((onSelect: () -> Unit) -> Unit)? = null
    var renderer: (@Composable (Modifier, String, Boolean, Float) -> Unit)? = null
}

internal fun AvatarMode.isAvailable() = when (this) {
    AvatarMode.OFF -> false
    AvatarMode.LIVING -> LivingFaces.openPicker != null
    else -> true
}

internal fun chooseAvatarMode(mode: AvatarMode, onSelect: (AvatarMode) -> Unit) {
    if (mode == AvatarMode.LIVING) LivingFaces.openPicker?.invoke { onSelect(mode) }
    else onSelect(mode)
}
