package dev.onecontroll.phone.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// Inherited OneControll matte-graphite & signal-teal palette (DESIGN.md)
object OneColors {
    val Canvas = Color(0xFF0E1116)
    val Bar = Color(0xFF131720)
    val Surface = Color(0xFF161B24)
    val SurfaceHigh = Color(0xFF1D2430)
    val BorderSubtle = Color(0xFF232A36)
    val BorderStrong = Color(0xFF333D4F)

    val TextPrimary = Color(0xFFF1F5F9)
    val TextSecondary = Color(0xFFA3B1C6)
    val TextMuted = Color(0xFF76859B)
    val TextOnAccent = Color(0xFF071A17)

    val Accent = Color(0xFF2DD4BF)
    val AccentContainer = Color(0xFF13302E)
    val AccentBorder = Color(0xFF1F5B54)

    val Success = Color(0xFF22C55E)
    val SuccessBg = Color(0xFF102B1C)
    val Warning = Color(0xFFF59E0B)
    val Danger = Color(0xFFF87171)
    val DangerBg = Color(0xFF311518)
    val DangerBorder = Color(0xFF5C242A)
}

private val OneControllDarkScheme = darkColorScheme(
    primary = OneColors.Accent,
    onPrimary = OneColors.TextOnAccent,
    primaryContainer = OneColors.AccentContainer,
    onPrimaryContainer = OneColors.Accent,
    secondary = OneColors.TextSecondary,
    onSecondary = OneColors.Canvas,
    secondaryContainer = OneColors.SurfaceHigh,
    onSecondaryContainer = OneColors.TextPrimary,
    background = OneColors.Canvas,
    onBackground = OneColors.TextPrimary,
    surface = OneColors.Surface,
    onSurface = OneColors.TextPrimary,
    surfaceVariant = OneColors.SurfaceHigh,
    onSurfaceVariant = OneColors.TextSecondary,
    outline = OneColors.BorderStrong,
    outlineVariant = OneColors.BorderSubtle,
    error = OneColors.Danger,
    onError = OneColors.Canvas,
    errorContainer = OneColors.DangerBg,
    onErrorContainer = OneColors.Danger,
)

@Composable
fun OneControllTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = OneControllDarkScheme,
        content = content,
    )
}
