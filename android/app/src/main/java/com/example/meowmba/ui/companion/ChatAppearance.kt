package com.example.meowmba.ui.companion

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Typography
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily

internal enum class ChatAppearance(val key: String, val label: String) {
    Meow("meow", "Meow"),
    Gpt("gpt", "GPT-style"),
    Claude("claude", "Claude-style"),
    Terminal("terminal", "Terminal");

    companion object {
        fun fromKey(key: String?) = entries.firstOrNull { it.key == key } ?: Meow
    }

    fun colors(base: ColorScheme): ColorScheme = when (this) {
        Meow -> base
        Gpt -> base.copy(
            surface = Color(0xFFF4F7F7), onSurface = Color(0xFF192B2D),
            surfaceVariant = Color(0xFFE8F0EF), onSurfaceVariant = Color(0xFF52666A),
            surfaceContainer = Color(0xFFE8F0EF),
            primary = Color(0xFF176557), onPrimary = Color.White,
            primaryContainer = Color(0xFFDCF0EB), onPrimaryContainer = Color(0xFF192B2D),
            secondaryContainer = Color(0xFFDCF0EB), onSecondaryContainer = Color(0xFF192B2D),
            outline = Color(0xFF617978), surfaceTint = Color.Transparent,
            error = Color(0xFFA13533), onError = Color.White,
        )
        Claude -> base.copy(
            surface = Color(0xFFFAF4EC), onSurface = Color(0xFF342821),
            surfaceVariant = Color(0xFFF0E4D6), onSurfaceVariant = Color(0xFF69574C),
            surfaceContainer = Color(0xFFF0E4D6),
            primary = Color(0xFF8C462B), onPrimary = Color(0xFFFFF8F0),
            primaryContainer = Color(0xFFF1E3D6), onPrimaryContainer = Color(0xFF342821),
            secondaryContainer = Color(0xFFF1E3D6), onSecondaryContainer = Color(0xFF342821),
            outline = Color(0xFF826D5E), surfaceTint = Color.Transparent,
            error = Color(0xFFA43C3A), onError = Color.White,
        )
        Terminal -> base.copy(
            surface = Color(0xFF172326), onSurface = Color(0xFFC9F2D4),
            surfaceVariant = Color(0xFF263D37), onSurfaceVariant = Color(0xFF91B5AA),
            surfaceContainer = Color(0xFF263D37),
            primary = Color(0xFF9BE7B6), onPrimary = Color(0xFF0B2419),
            primaryContainer = Color(0xFF263D37), onPrimaryContainer = Color(0xFFC9F2D4),
            secondaryContainer = Color(0xFF263D37), onSecondaryContainer = Color(0xFFC9F2D4),
            outline = Color(0xFF749290), surfaceTint = Color.Transparent,
            error = Color(0xFFFFB2A4), onError = Color(0xFF4D1B15),
        )
    }

    fun typography(base: Typography): Typography = when (this) {
        Meow, Gpt -> base
        Claude -> base.copy(bodyLarge = base.bodyLarge.copy(fontFamily = FontFamily.Serif))
        Terminal -> base.copy(
            bodyLarge = base.bodyLarge.copy(fontFamily = FontFamily.Monospace),
            bodyMedium = base.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            titleMedium = base.titleMedium.copy(fontFamily = FontFamily.Monospace),
            labelLarge = base.labelLarge.copy(fontFamily = FontFamily.Monospace),
        )
    }
}
