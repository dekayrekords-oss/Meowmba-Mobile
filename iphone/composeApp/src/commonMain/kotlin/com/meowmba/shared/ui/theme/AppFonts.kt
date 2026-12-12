package com.meowmba.shared.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import com.meowmba.shared.resources.Res
import com.meowmba.shared.resources.noto_serif_bold
import com.meowmba.shared.resources.noto_serif_regular
import com.meowmba.shared.resources.roboto
import org.jetbrains.compose.resources.Font

/**
 * The Android app renders `FontFamily.SansSerif` / `Serif` with the system's Roboto and
 * Noto Serif. iOS would substitute San Francisco and Times, which are wider and change
 * where lines and chip rows wrap. These are the exact files the Android system uses
 * (`/system/fonts/Roboto-Regular.ttf` is variable, so one file covers weights 100–900).
 */
@Composable
internal fun rememberAndroidSans(): FontFamily {
    val fonts = listOf(
        FontWeight.Thin, FontWeight.ExtraLight, FontWeight.Light, FontWeight.Normal, FontWeight.Medium,
        FontWeight.SemiBold, FontWeight.Bold, FontWeight.ExtraBold, FontWeight.Black,
    ).map { Font(Res.font.roboto, it) }
    return remember(fonts) { FontFamily(fonts) }
}

@Composable
internal fun rememberAndroidSerif(): FontFamily {
    val regular = Font(Res.font.noto_serif_regular, FontWeight.Normal)
    val bold = Font(Res.font.noto_serif_bold, FontWeight.Bold)
    return remember(regular, bold) { FontFamily(regular, bold) }
}

/** [Typography] with Android's families; Professional's large headlines are serif, as on Android. */
@Composable
internal fun rememberAppTypography(professional: Boolean): Typography {
    val sans = rememberAndroidSans()
    val serif = rememberAndroidSerif()
    return remember(sans, serif, professional) {
        fun TextStyle.sans() = if (fontFamily == FontFamily.SansSerif || fontFamily == null) copy(fontFamily = sans) else this
        val base = Typography.run {
            copy(
                displayLarge = displayLarge.sans(), displayMedium = displayMedium.sans(), displaySmall = displaySmall.sans(),
                headlineLarge = headlineLarge.sans(), headlineMedium = headlineMedium.sans(), headlineSmall = headlineSmall.sans(),
                titleLarge = titleLarge.sans(), titleMedium = titleMedium.sans(), titleSmall = titleSmall.sans(),
                bodyLarge = bodyLarge.sans(), bodyMedium = bodyMedium.sans(), bodySmall = bodySmall.sans(),
                labelLarge = labelLarge.sans(), labelMedium = labelMedium.sans(), labelSmall = labelSmall.sans(),
            )
        }
        if (professional) base.copy(
            headlineLarge = base.headlineLarge.copy(fontFamily = serif),
            headlineMedium = base.headlineMedium.copy(fontFamily = serif),
        ) else base
    }
}
