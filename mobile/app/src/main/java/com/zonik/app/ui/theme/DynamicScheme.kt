package com.zonik.app.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color

data class AlbumPalette(
    val dark: Color,
    val vibrant: Color,
    val deep: Color,
)

private fun lighten(c: Color, amt: Float): Color {
    val r = c.red + (1f - c.red) * amt
    val g = c.green + (1f - c.green) * amt
    val b = c.blue + (1f - c.blue) * amt
    return Color(r, g, b, c.alpha)
}

/** WCAG relative luminance. */
fun relativeLuminance(c: Color): Float {
    fun ch(v: Float) = if (v <= 0.03928f) v / 12.92f else Math.pow(((v + 0.055f) / 1.055f).toDouble(), 2.4).toFloat()
    return 0.2126f * ch(c.red) + 0.7152f * ch(c.green) + 0.0722f * ch(c.blue)
}

fun contrastRatio(a: Color, b: Color): Float {
    val la = relativeLuminance(a); val lb = relativeLuminance(b)
    return (maxOf(la, lb) + 0.05f) / (minOf(la, lb) + 0.05f)
}

/**
 * [c] lightened step by step until it reaches [min]:1 against [bg]. Cover colours used for text,
 * icons or the play button go through this, so a dark-blue or muddy cover can't make them
 * unreadable (a dark-blue vibrant used to give the play icon 2.6:1).
 */
fun readableOn(c: Color, bg: Color, min: Float = 4.5f): Color {
    var out = c
    var i = 0
    while (contrastRatio(out, bg) < min && i < 20) { out = lighten(out, 0.08f); i++ }
    return out
}

/** Black-ish or white content on [fill], whichever reads better. */
fun contentOn(fill: Color): Color =
    if (contrastRatio(OnPrimaryDark, fill) >= contrastRatio(Color.White, fill)) OnPrimaryDark else Color.White

private val OnPrimaryDark = Color(0xFF0D0A18)

private val Surface = Color(0xFF0F0C1A)
private val Deep = Color(0xFF0A0814)
private val OnSurface = Color(0xFFECE6F0)
private val OnPrimary = Color(0xFF0D0A18)
private val White = Color(0xFFFFFFFF)

// Pre-composite a white-tint overlay onto Surface so the resulting token is opaque.
// Visually identical to a translucent white over the dark surface, but won't read
// as see-through when used as a popup/sheet/menu container.
private fun container(opacity: Float): Color {
    fun blend(s: Float, a: Float) = s + a * (1f - s)
    return Color(
        red = blend(Surface.red, opacity),
        green = blend(Surface.green, opacity),
        blue = blend(Surface.blue, opacity),
        alpha = 1f,
    )
}

fun buildSchemeFromPalette(palette: AlbumPalette): ColorScheme {
    val primary = readableOn(palette.vibrant, Surface)
    return buildScheme(palette, primary, contentOn(primary))
}

private fun buildScheme(palette: AlbumPalette, primary: Color, onPrimary: Color): ColorScheme = darkColorScheme(
    primary = primary,
    onPrimary = onPrimary,
    primaryContainer = palette.dark,
    onPrimaryContainer = White,
    secondary = lighten(primary, 0.15f),
    onSecondary = contentOn(lighten(primary, 0.15f)),
    secondaryContainer = lighten(palette.dark, 0.10f),
    onSecondaryContainer = White,
    tertiary = primary,
    onTertiary = onPrimary,
    tertiaryContainer = palette.dark,
    onTertiaryContainer = White,
    background = Surface,
    onBackground = OnSurface,
    surface = Surface,
    onSurface = OnSurface,
    surfaceVariant = container(0.05f),
    onSurfaceVariant = OnSurface.copy(alpha = 0.65f),
    surfaceContainerLowest = Deep,
    surfaceContainerLow = container(0.03f),
    surfaceContainer = container(0.05f),
    surfaceContainerHigh = container(0.08f),
    surfaceContainerHighest = container(0.11f),
    outline = OnSurface.copy(alpha = 0.18f),
    outlineVariant = OnSurface.copy(alpha = 0.10f),
)

val NEUTRAL_SCHEME: ColorScheme = run {
    val primary = Color(0xFFB5A2E8)
    val primaryContainer = Color(0xFF372A6E)
    darkColorScheme(
        primary = primary,
        onPrimary = Color(0xFF1F1147),
        primaryContainer = primaryContainer,
        onPrimaryContainer = White,
        secondary = lighten(primary, 0.1f),
        onSecondary = Color(0xFF1F1147),
        secondaryContainer = Color(0xFF2A2240),
        onSecondaryContainer = White,
        tertiary = primary,
        onTertiary = Color(0xFF1F1147),
        tertiaryContainer = primaryContainer,
        onTertiaryContainer = White,
        background = Surface,
        onBackground = OnSurface,
        surface = Surface,
        onSurface = OnSurface,
        surfaceVariant = container(0.05f),
        onSurfaceVariant = OnSurface.copy(alpha = 0.65f),
        surfaceContainerLowest = Deep,
        surfaceContainerLow = container(0.03f),
        surfaceContainer = container(0.05f),
        surfaceContainerHigh = container(0.08f),
        surfaceContainerHighest = container(0.11f),
        outline = OnSurface.copy(alpha = 0.18f),
        outlineVariant = OnSurface.copy(alpha = 0.10f),
    )
}

val NEUTRAL_PALETTE = AlbumPalette(
    dark = Color(0xFF372A6E),
    vibrant = Color(0xFFB5A2E8),
    deep = Deep,
)

fun bgRadialGradient(palette: AlbumPalette): Brush =
    Brush.radialGradient(
        colors = listOf(palette.dark.copy(alpha = 0.55f), Color.Transparent),
        radius = 900f,
    )

val LocalAlbumPalette = compositionLocalOf { NEUTRAL_PALETTE }

@Composable
fun rememberSchemeFor(palette: AlbumPalette?): ColorScheme {
    return if (palette != null) buildSchemeFromPalette(palette) else NEUTRAL_SCHEME
}
