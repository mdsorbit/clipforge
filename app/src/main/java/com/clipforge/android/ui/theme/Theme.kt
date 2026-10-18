package com.clipforge.android.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * Antiform punk-zine theme: newsprint paper, agitprop red + acid chart
 * as the only voltages, ink-black text and 4px section borders.
 *
 * - paper #D9D6CE = page surface (warm newsprint)
 * - ink   #16150F = body/heading text, section borders
 * - red   #C42B22 = agitprop red — stamps, knockouts, destructive
 * - chart #C7D436 = acid chart-green — highlights, badges, success
 */
object ZineColors {
    val paper = Color(0xFFD9D6CE)
    val white = Color(0xFFFFFFFF)
    val ink = Color(0xFF16150F)
    val red = Color(0xFFC42B22)
    val chart = Color(0xFFC7D436)
    val tape = Color(0x8DB4B2A8) // translucent masking tape
}

private val ZineColorScheme = lightColorScheme(
    primary = ZineColors.red,
    onPrimary = ZineColors.paper,
    primaryContainer = ZineColors.red,
    onPrimaryContainer = ZineColors.paper,
    secondary = ZineColors.chart,
    onSecondary = ZineColors.ink,
    secondaryContainer = ZineColors.chart,
    onSecondaryContainer = ZineColors.ink,
    tertiary = ZineColors.ink,
    onTertiary = ZineColors.paper,
    error = ZineColors.red,
    onError = ZineColors.paper,
    errorContainer = ZineColors.red,
    onErrorContainer = ZineColors.paper,
    background = ZineColors.paper,
    onBackground = ZineColors.ink,
    surface = ZineColors.paper,
    onSurface = ZineColors.ink,
    surfaceVariant = ZineColors.white,
    onSurfaceVariant = ZineColors.ink,
    outline = ZineColors.ink,
    outlineVariant = ZineColors.ink,
)

/** Legacy accessor kept for call sites not yet migrated; maps to zine colors. */
object ManiAccents {
    val lightBlue = ZineColors.red
    val paleBlue = ZineColors.paper
    val lightGreen = ZineColors.chart
    val paleGreen = ZineColors.paper
    val lightRed = ZineColors.red
    val paleRed = ZineColors.paper
}

@Composable
fun ClipforgeTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = ZineColorScheme,
        typography = AppTypography,
        content = content
    )
}
