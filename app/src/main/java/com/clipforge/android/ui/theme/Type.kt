package com.clipforge.android.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.clipforge.android.R

/**
 * Antiform ransom-note type system — every face has a job, mixed deliberately:
 *
 * - Anton: condensed grotesque — logotype letters, big section heads
 * - Archivo Black: heavy grotesque — logotype, knockouts
 * - DM Serif Display (+italic): serif accent — logotype italics, quotes
 * - Space Mono: typewriter labels — captions, stamps, metadata
 * - Special Elite: typewriter accent — logotype letters, accent words
 * - Caveat: handwritten asides — red/ink scrawls
 */
val Anton = FontFamily(
    Font(R.font.anton_400, FontWeight.Normal),
)

val ArchivoBlack = FontFamily(
    Font(R.font.archivo_black_400, FontWeight.Normal),
)

val DmSerifDisplay = FontFamily(
    Font(R.font.dm_serif_display_400, FontWeight.Normal),
    Font(R.font.dm_serif_display_400_italic, FontWeight.Normal, FontStyle.Italic),
)

val SpaceMono = FontFamily(
    Font(R.font.space_mono_400, FontWeight.Normal),
    Font(R.font.space_mono_700, FontWeight.Bold),
)

val SpecialElite = FontFamily(
    Font(R.font.special_elite_400, FontWeight.Normal),
)

val Caveat = FontFamily(
    Font(R.font.caveat_700, FontWeight.Bold),
)

val Oswald = FontFamily(
    Font(R.font.oswald_700, FontWeight.Bold),
)

// Legacy aliases kept so old call sites still compile; map to zine faces.
val SpaceGrotesk = Anton
val InterBody = SpaceMono
val BebasNeue = Anton
val JetBrainsMono = SpaceMono
val NunitoRounded = ArchivoBlack

val AppTypography = Typography(
    displayLarge = TextStyle(
        fontFamily = Anton,
        fontWeight = FontWeight.Normal,
        fontSize = 44.sp,
        lineHeight = 46.sp,
    ),
    displayMedium = TextStyle(
        fontFamily = Anton,
        fontWeight = FontWeight.Normal,
        fontSize = 34.sp,
        lineHeight = 36.sp,
    ),
    headlineMedium = TextStyle(
        fontFamily = ArchivoBlack,
        fontWeight = FontWeight.Normal,
        fontSize = 26.sp,
        lineHeight = 30.sp,
    ),
    headlineSmall = TextStyle(
        fontFamily = ArchivoBlack,
        fontWeight = FontWeight.Normal,
        fontSize = 20.sp,
        lineHeight = 26.sp,
    ),
    titleLarge = TextStyle(
        fontFamily = DmSerifDisplay,
        fontWeight = FontWeight.Normal,
        fontSize = 20.sp,
        lineHeight = 26.sp,
    ),
    titleMedium = TextStyle(
        fontFamily = SpaceMono,
        fontWeight = FontWeight.Bold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
    ),
    titleSmall = TextStyle(
        fontFamily = SpaceMono,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.1.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = SpaceMono,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 24.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = SpaceMono,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = SpaceMono,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = ArchivoBlack,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.1.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = SpaceMono,
        fontWeight = FontWeight.Bold,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.2.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = SpaceMono,
        fontWeight = FontWeight.Normal,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.2.sp,
    ),
)

/** Condensed eyebrow style (Anton) for section labels. */
val EyebrowStyle = TextStyle(
    fontFamily = Anton,
    fontWeight = FontWeight.Normal,
    fontSize = 16.sp,
    lineHeight = 20.sp,
    letterSpacing = 1.0.sp,
)

/** Monospace style (Space Mono) for timecodes and scores. */
val MonoStyle = TextStyle(
    fontFamily = SpaceMono,
    fontWeight = FontWeight.Normal,
    fontSize = 12.sp,
    lineHeight = 16.sp,
)

/** Serif accent (DM Serif Display) for hero/empty-state moments. */
val SerifAccentStyle = TextStyle(
    fontFamily = DmSerifDisplay,
    fontWeight = FontWeight.Normal,
    fontSize = 22.sp,
    lineHeight = 28.sp,
)

/** Handwritten aside style (Caveat) for red/ink scrawls. */
val ScrawlStyle = TextStyle(
    fontFamily = Caveat,
    fontWeight = FontWeight.Bold,
    fontSize = 22.sp,
    lineHeight = 26.sp,
)

/** Serif body (Times New Roman feel) for manifesto/editorial columns. */
val ZineBodySerif = TextStyle(
    fontFamily = FontFamily.Serif,
    fontWeight = FontWeight.Normal,
    fontSize = 19.sp,
    lineHeight = 32.sp,
)

/** Oswald stamp style (18px, bold, widest tracking). */
val OswaldStampStyle = TextStyle(
    fontFamily = Oswald,
    fontWeight = FontWeight.Bold,
    fontSize = 18.sp,
    letterSpacing = 0.25.sp,
)

/** Typewriter accent (Special Elite, 24px) for logotype letters and accent words. */
val TypewriterStyle = TextStyle(
    fontFamily = SpecialElite,
    fontWeight = FontWeight.Normal,
    fontSize = 24.sp,
    lineHeight = 30.sp,
)
