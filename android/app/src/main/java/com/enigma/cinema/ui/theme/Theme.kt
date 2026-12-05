package com.enigma.cinema.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val EnigmaDarkScheme = darkColorScheme(
    primary = EnigmaColors.Primary,
    onPrimary = EnigmaColors.TextPrimary,
    secondary = EnigmaColors.Gold,
    onSecondary = EnigmaColors.BgAlt,
    background = EnigmaColors.Bg,
    onBackground = EnigmaColors.TextPrimary,
    surface = EnigmaColors.BgCard,
    onSurface = EnigmaColors.TextPrimary,
    surfaceVariant = EnigmaColors.BgCardHover,
    onSurfaceVariant = EnigmaColors.TextSecondary,
    outline = EnigmaColors.BorderSubtle
)

@Composable
fun EnigmaTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = EnigmaDarkScheme,
        typography = EnigmaTypography,
        content = content
    )
}
