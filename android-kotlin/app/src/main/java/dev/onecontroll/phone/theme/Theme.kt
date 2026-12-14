package dev.onecontroll.phone.theme

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color

data class ThemePresetInfo(
    val id: String,
    val label: String,
    val subtitle: String,
    val isLight: Boolean,
    val previewBg: Color,
    val previewCard: Color,
)

data class AccentPresetInfo(
    val id: String,
    val label: String,
    val darkColor: Color,
    val lightColor: Color,
    val onAccentDarkInk: Boolean,
)

val AppThemePresets = listOf(
    ThemePresetInfo("graphite", "Graphite", "Matte dark desk", false, Color(0xFF0E1116), Color(0xFF161B24)),
    ThemePresetInfo("amoled", "Midnight AMOLED", "Pure pitch black", false, Color(0xFF000000), Color(0xFF0C0F14)),
    ThemePresetInfo("slate", "Slate", "Cool deep navy", false, Color(0xFF0F172A), Color(0xFF1B273D)),
    ThemePresetInfo("nord", "Nord", "Arctic frost dark", false, Color(0xFF242933), Color(0xFF2E3440)),
    ThemePresetInfo("daylight", "Daylight Light", "Crisp bright studio", true, Color(0xFFF4F6FA), Color(0xFFFFFFFF)),
    ThemePresetInfo("paper", "Warm Paper", "Soft cream daylight", true, Color(0xFFF6F3EC), Color(0xFFFFFDF9)),
)

val AppAccentPresets = listOf(
    AccentPresetInfo("teal", "Teal", Color(0xFF2DD4BF), Color(0xFF0D9488), true),
    AccentPresetInfo("cyan", "Cyan", Color(0xFF38BDF8), Color(0xFF0284C7), true),
    AccentPresetInfo("blue", "Blue", Color(0xFF60A5FA), Color(0xFF2563EB), false),
    AccentPresetInfo("indigo", "Indigo", Color(0xFF818CF8), Color(0xFF4F46E5), false),
    AccentPresetInfo("violet", "Violet", Color(0xFFA78BFA), Color(0xFF7C3AED), false),
    AccentPresetInfo("rose", "Rose", Color(0xFFFB7185), Color(0xFFE11D48), false),
    AccentPresetInfo("amber", "Amber", Color(0xFFF59E0B), Color(0xFFD97706), true),
    AccentPresetInfo("emerald", "Emerald", Color(0xFF34D399), Color(0xFF059669), true),
    AccentPresetInfo("coral", "Coral", Color(0xFFFB923C), Color(0xFFEA580C), true),
)

// Reactive OneControll palette — updates every screen instantly on theme/accent/light-mode changes
object OneColors {
    var themeId by mutableStateOf("graphite")
    var accentId by mutableStateOf("teal")
    var isLight by mutableStateOf(false)

    var Canvas by mutableStateOf(Color(0xFF0E1116))
    var Bar by mutableStateOf(Color(0xFF131720))
    var Surface by mutableStateOf(Color(0xFF161B24))
    var SurfaceHigh by mutableStateOf(Color(0xFF1D2430))
    var BorderSubtle by mutableStateOf(Color(0xFF232A36))
    var BorderStrong by mutableStateOf(Color(0xFF333D4F))

    var TextPrimary by mutableStateOf(Color(0xFFF1F5F9))
    var TextSecondary by mutableStateOf(Color(0xFFA3B1C6))
    var TextMuted by mutableStateOf(Color(0xFF76859B))
    var TextOnAccent by mutableStateOf(Color(0xFF071A17))

    var Accent by mutableStateOf(Color(0xFF2DD4BF))
    var AccentContainer by mutableStateOf(Color(0xFF13302E))
    var AccentBorder by mutableStateOf(Color(0xFF1F5B54))

    var Success by mutableStateOf(Color(0xFF22C55E))
    var SuccessBg by mutableStateOf(Color(0xFF102B1C))
    var Warning by mutableStateOf(Color(0xFFF59E0B))
    var Danger by mutableStateOf(Color(0xFFF87171))
    var DangerBg by mutableStateOf(Color(0xFF311518))
    var DangerBorder by mutableStateOf(Color(0xFF5C242A))

    fun loadFromPrefs(context: Context) {
        val prefs = context.getSharedPreferences("onecontroll_prefs", Context.MODE_PRIVATE)
        val t = prefs.getString("ui_theme_id", "graphite") ?: "graphite"
        val a = prefs.getString("ui_accent_id", "teal") ?: "teal"
        val l = prefs.getBoolean("ui_is_light", false)
        apply(t, a, l)
    }

    fun saveAndApply(context: Context, newThemeId: String, newAccentId: String, newIsLight: Boolean) {
        context.getSharedPreferences("onecontroll_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("ui_theme_id", newThemeId)
            .putString("ui_accent_id", newAccentId)
            .putBoolean("ui_is_light", newIsLight)
            .apply()
        apply(newThemeId, newAccentId, newIsLight)
    }

    fun apply(newThemeId: String, newAccentId: String, newIsLight: Boolean) {
        themeId = newThemeId
        accentId = newAccentId
        val effectiveLight = newIsLight || newThemeId == "daylight" || newThemeId == "paper"
        isLight = effectiveLight

        val acc = AppAccentPresets.find { it.id == newAccentId } ?: AppAccentPresets.first()
        val accentCol = if (effectiveLight) acc.lightColor else acc.darkColor
        Accent = accentCol
        TextOnAccent = if (!effectiveLight && acc.onAccentDarkInk) Color(0xFF071A17) else Color.White
        AccentContainer = if (effectiveLight) accentCol.copy(alpha = 0.14f) else accentCol.copy(alpha = 0.16f)
        AccentBorder = if (effectiveLight) accentCol.copy(alpha = 0.42f) else accentCol.copy(alpha = 0.45f)

        if (effectiveLight) {
            if (newThemeId == "paper") {
                Canvas = Color(0xFFF6F3EC)
                Bar = Color(0xFFEDE8DE)
                Surface = Color(0xFFFFFDF9)
                SurfaceHigh = Color(0xFFEFEAE0)
                BorderSubtle = Color(0xFFE2DACB)
                BorderStrong = Color(0xFFC9BFA9)
            } else {
                Canvas = Color(0xFFF4F6FA)
                Bar = Color(0xFFEAEFF6)
                Surface = Color(0xFFFFFFFF)
                SurfaceHigh = Color(0xFFEEF2F7)
                BorderSubtle = Color(0xFFD9E2EC)
                BorderStrong = Color(0xFFBCC8D8)
            }
            TextPrimary = Color(0xFF0F172A)
            TextSecondary = Color(0xFF475569)
            TextMuted = Color(0xFF64748B)
            Success = Color(0xFF16A34A)
            SuccessBg = Color(0xFFDCFCE7)
            Warning = Color(0xFFD97706)
            Danger = Color(0xFFDC2626)
            DangerBg = Color(0xFFFEE2E2)
            DangerBorder = Color(0xFFFCA5A5)
        } else {
            when (newThemeId) {
                "amoled" -> {
                    Canvas = Color(0xFF000000)
                    Bar = Color(0xFF080A0E)
                    Surface = Color(0xFF0C0F14)
                    SurfaceHigh = Color(0xFF151A22)
                    BorderSubtle = Color(0xFF1C222D)
                    BorderStrong = Color(0xFF2B3444)
                }
                "slate" -> {
                    Canvas = Color(0xFF0F172A)
                    Bar = Color(0xFF162033)
                    Surface = Color(0xFF1B273D)
                    SurfaceHigh = Color(0xFF24334D)
                    BorderSubtle = Color(0xFF2A3B58)
                    BorderStrong = Color(0xFF3C5278)
                }
                "nord" -> {
                    Canvas = Color(0xFF242933)
                    Bar = Color(0xFF2B313E)
                    Surface = Color(0xFF2E3440)
                    SurfaceHigh = Color(0xFF3B4252)
                    BorderSubtle = Color(0xFF3E4656)
                    BorderStrong = Color(0xFF4C566A)
                }
                else -> {
                    // graphite
                    Canvas = Color(0xFF0E1116)
                    Bar = Color(0xFF131720)
                    Surface = Color(0xFF161B24)
                    SurfaceHigh = Color(0xFF1D2430)
                    BorderSubtle = Color(0xFF232A36)
                    BorderStrong = Color(0xFF333D4F)
                }
            }
            TextPrimary = Color(0xFFF1F5F9)
            TextSecondary = Color(0xFFA3B1C6)
            TextMuted = Color(0xFF76859B)
            Success = Color(0xFF22C55E)
            SuccessBg = Color(0xFF102B1C)
            Warning = Color(0xFFF59E0B)
            Danger = Color(0xFFF87171)
            DangerBg = Color(0xFF311518)
            DangerBorder = Color(0xFF5C242A)
        }
    }
}

@Composable
fun OneControllTheme(content: @Composable () -> Unit) {
    val scheme = if (OneColors.isLight) {
        lightColorScheme(
            primary = OneColors.Accent,
            onPrimary = OneColors.TextOnAccent,
            primaryContainer = OneColors.AccentContainer,
            onPrimaryContainer = OneColors.Accent,
            secondary = OneColors.TextSecondary,
            onSecondary = Color.White,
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
            onError = Color.White,
            errorContainer = OneColors.DangerBg,
            onErrorContainer = OneColors.Danger,
        )
    } else {
        darkColorScheme(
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
    }
    MaterialTheme(
        colorScheme = scheme,
        content = content,
    )
}
