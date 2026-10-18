package io.github.rustys90.clipforge.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * ClipForge light theme: white base with light blue / light green /
 * light red accents.
 *
 * - Light blue  = primary actions, selection, links
 * - Light green = success, "go" states, passing score items
 * - Light red   = errors, destructive actions, failing score items
 */
private val LightColors = lightColorScheme(
    primary = Color(0xFF2E7CE6),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD9E9FF),
    onPrimaryContainer = Color(0xFF0B3058),
    secondary = Color(0xFF34A05A),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFD6F2DF),
    onSecondaryContainer = Color(0xFF0C3A1D),
    tertiary = Color(0xFFE0655F),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFFDBD8),
    onTertiaryContainer = Color(0xFF5C1512),
    error = Color(0xFFC62828),
    onError = Color.White,
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    background = Color(0xFFFFFFFF),
    onBackground = Color(0xFF191C22),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF191C22),
    surfaceVariant = Color(0xFFF1F4F9),
    onSurfaceVariant = Color(0xFF454C59),
    surfaceTint = Color(0xFF2E7CE6),
    outline = Color(0xFFD4DAE3),
    outlineVariant = Color(0xFFE4E8EF),
)

/** Direct access to the brand accent colors. */
object ForgeAccents {
    val lightBlue = Color(0xFF2E7CE6)
    val paleBlue = Color(0xFFD9E9FF)
    val lightGreen = Color(0xFF34A05A)
    val paleGreen = Color(0xFFD6F2DF)
    val lightRed = Color(0xFFE0655F)
    val paleRed = Color(0xFFFFDBD8)
}

@Composable
fun ClipForgeTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = LightColors,
        typography = AppTypography,
        content = content
    )
}
