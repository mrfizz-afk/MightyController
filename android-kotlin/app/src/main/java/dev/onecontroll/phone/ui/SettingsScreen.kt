package dev.onecontroll.phone.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.onecontroll.phone.net.OneControllClient
import dev.onecontroll.phone.theme.AppAccentPresets
import dev.onecontroll.phone.theme.AppThemePresets
import dev.onecontroll.phone.theme.OneColors

data class DpiPreset(val dpi: Int, val label: String, val scale: Float)

val TrackpadDpiPresets = listOf(
    DpiPreset(400, "400 DPI · Ultra Precise", 0.75f),
    DpiPreset(800, "800 DPI · Precise", 1.15f),
    DpiPreset(1200, "1200 DPI · Balanced", 1.60f),
    DpiPreset(1600, "1600 DPI · Fast", 2.15f),
    DpiPreset(2400, "2400 DPI · Turbo", 2.85f),
    DpiPreset(3200, "3200 DPI · Ultra Fast", 3.60f),
)

private val SettingsAccentPresets = listOf(
    Triple("teal", "Teal", Color(0xFF2DD4BF)),
    Triple("cyan", "Cyan", Color(0xFF38BDF8)),
    Triple("emerald", "Emerald", Color(0xFF34D399)),
    Triple("amber", "Amber", Color(0xFFF59E0B)),
    Triple("violet", "Violet", Color(0xFFA78BFA)),
    Triple("rose", "Rose", Color(0xFFFB7185)),
)

private val SettingsWidgetMeta = listOf(
    "clock" to ("Desk Clock & Uptime" to "show_clock"),
    "now_playing" to ("PC Now Playing" to "show_now_playing"),
    "ai_credits" to ("AI Credits & Tokens" to "show_ai_credits"),
    "wireless_charges" to ("Wireless Devices" to "show_wireless_charges"),
    "custom_progress" to ("Progress Trackers" to "show_custom_progress"),
    "cpu" to ("CPU Load" to "show_cpu"),
    "gpu" to ("GPU Load" to "show_gpu"),
    "ram" to ("RAM Memory" to "show_ram"),
    "vram" to ("GPU VRAM" to "show_vram"),
    "network" to ("Network Speed" to "show_net"),
    "disks" to ("Storage Disks" to "show_disk"),
    "temps" to ("Temperatures" to "show_temp"),
    "focus" to ("Focus Timer" to "show_focus"),
)

@Composable
fun SettingsScreen(
    client: OneControllClient,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val appPrefs = remember { context.getSharedPreferences("onecontroll_prefs", Context.MODE_PRIVATE) }
    val statsPrefs = remember { context.getSharedPreferences("onecontroll_stats_prefs", Context.MODE_PRIVATE) }

    val connected by client.connected.collectAsState()
    val stats by client.systemStats.collectAsState()
    val desktop2 by client.desktop2State.collectAsState()

    var selectedTab by remember { mutableIntStateOf(0) }
    val tabs = listOf("Appearance", "Touchpad", "Stats", "Wireless", "Macro Pad", "Screen", "General")
    val commands by client.commands.collectAsState()

    // Theme & Appearance prefs
    var syncTheme by remember { mutableStateOf(appPrefs.getBoolean("sync_theme_to_pc", false)) }
    fun applyAppearance(t: String, a: String, l: Boolean) {
        OneColors.saveAndApply(context, t, a, l)
        statsPrefs.edit().putString("accent_id", a).apply()
        if (syncTheme && connected) {
            client.syncTheme(t, a, l)
        }
    }

    // Touchpad prefs
    var dpi by remember { mutableIntStateOf(appPrefs.getInt("trackpad_dpi", 1200)) }
    var accel by remember { mutableStateOf(appPrefs.getBoolean("trackpad_accel", true)) }
    var tapClick by remember { mutableStateOf(appPrefs.getBoolean("trackpad_tap_click", true)) }
    var naturalScroll by remember { mutableStateOf(appPrefs.getBoolean("trackpad_natural_scroll", false)) }
    var scrollSpeed by remember { mutableFloatStateOf(appPrefs.getFloat("trackpad_scroll_speed", 1.0f)) }

    // Stats prefs
    var accentId by remember { mutableStateOf(statsPrefs.getString("accent_id", "teal") ?: "teal") }
    var useRingStyle by remember { mutableStateOf(statsPrefs.getBoolean("use_ring_style", false)) }
    var compactMode by remember { mutableStateOf(statsPrefs.getBoolean("compact_mode", false)) }
    var intervalMs by remember { mutableLongStateOf(statsPrefs.getLong("interval_ms", 1000L)) }
    var widgetVisible by remember {
        mutableStateOf(
            SettingsWidgetMeta.associate { (id, pair) ->
                id to statsPrefs.getBoolean(pair.second, id != "focus")
            }
        )
    }

    // Wireless prefs
    var wirelessStyle by remember { mutableStateOf(statsPrefs.getString("wireless_style", "list") ?: "list") }
    var brandColors by remember { mutableStateOf(statsPrefs.getBoolean("wireless_brand_colors", true)) }
    var dimSleeping by remember { mutableStateOf(statsPrefs.getBoolean("wireless_dim_sleeping", true)) }
    var showDisconnected by remember { mutableStateOf(statsPrefs.getBoolean("wireless_show_disconnected", false)) }
    var defAlertThresh by remember(stats.wirelessAlertSettings) { mutableIntStateOf(stats.wirelessAlertSettings.defaultThreshold) }
    var warn105 by remember(stats.wirelessAlertSettings) { mutableStateOf(stats.wirelessAlertSettings.warn10And5) }
    var notifyFull by remember(stats.wirelessAlertSettings) { mutableStateOf(stats.wirelessAlertSettings.notifyFull) }

    // Screen prefs
    var defaultFps by remember { mutableIntStateOf(appPrefs.getInt("screen_default_fps", 60)) }
    var defaultRes by remember { mutableIntStateOf(appPrefs.getInt("screen_default_width", 1920)) }

    // Macro Pad prefs
    var macroIconSize by remember { mutableStateOf(appPrefs.getString("macro_icon_size", "medium") ?: "medium") }
    var macroColumns by remember { mutableIntStateOf(appPrefs.getInt("macro_dock_columns", 4)) }
    var macroConfirmDestructive by remember { mutableStateOf(appPrefs.getBoolean("macro_confirm_destructive", true)) }
    var macroHiddenIds by remember { mutableStateOf(appPrefs.getStringSet("macro_hidden_ids", emptySet()) ?: emptySet()) }
    val allMacros = remember(commands) { buildMacroPadCatalog(client, commands) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(OneColors.Canvas)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("Settings", fontSize = 21.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                Text("Customize Touchpad, Stats, Wireless, Screen & Permissions", fontSize = 12.sp, color = OneColors.TextSecondary)
            }
            FilledTonalButton(
                onClick = onClose,
                shape = CircleShape,
                modifier = Modifier.height(40.dp),
                contentPadding = PaddingValues(horizontal = 14.dp)
            ) {
                Text("Done", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        // Category tab strip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            tabs.forEachIndexed { idx, label ->
                FilterChip(
                    selected = selectedTab == idx,
                    onClick = { selectedTab = idx },
                    label = { Text(label, fontSize = 12.5.sp, fontWeight = if (selectedTab == idx) FontWeight.SemiBold else FontWeight.Normal) }
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            when (selectedTab) {
                // 0: APPEARANCE & THEMES
                0 -> {
                    TonalCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("Theme & Light Mode", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                                Text("Applies across every tab and Dock", fontSize = 11.5.sp, color = OneColors.TextMuted)
                            }
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(if (OneColors.isLight) "Light" else "Dark", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = OneColors.Accent)
                                Switch(
                                    checked = OneColors.isLight,
                                    onCheckedChange = { light ->
                                        val nextTheme = if (light && OneColors.themeId != "daylight" && OneColors.themeId != "paper") {
                                            "daylight"
                                        } else if (!light && (OneColors.themeId == "daylight" || OneColors.themeId == "paper")) {
                                            "graphite"
                                        } else OneColors.themeId
                                        applyAppearance(nextTheme, OneColors.accentId, light)
                                    }
                                )
                            }
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            AppThemePresets.chunked(2).forEach { pair ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    pair.forEach { preset ->
                                        val active = OneColors.themeId == preset.id
                                        Surface(
                                            onClick = { applyAppearance(preset.id, OneColors.accentId, preset.isLight) },
                                            shape = RoundedCornerShape(12.dp),
                                            color = if (active) OneColors.AccentContainer else OneColors.Canvas,
                                            border = BorderStroke(if (active) 1.5.dp else 1.dp, if (active) OneColors.Accent else OneColors.BorderSubtle),
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(10.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(30.dp)
                                                        .clip(RoundedCornerShape(8.dp))
                                                        .background(preset.previewBg)
                                                        .border(1.dp, OneColors.BorderStrong, RoundedCornerShape(8.dp)),
                                                    contentAlignment = Alignment.Center
                                                ) {
                                                    Box(
                                                        modifier = Modifier
                                                            .size(16.dp, 12.dp)
                                                            .clip(RoundedCornerShape(3.dp))
                                                            .background(preset.previewCard)
                                                    )
                                                }
                                                Column(Modifier.weight(1f)) {
                                                    Text(preset.label, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary, maxLines = 1)
                                                    Text(preset.subtitle, fontSize = 10.5.sp, color = OneColors.TextMuted, maxLines = 1)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    TonalCard {
                        Text("Accent Color", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            AppAccentPresets.chunked(3).forEach { row ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    row.forEach { acc ->
                                        val active = OneColors.accentId == acc.id
                                        val col = if (OneColors.isLight) acc.lightColor else acc.darkColor
                                        Surface(
                                            onClick = {
                                                accentId = acc.id
                                                applyAppearance(OneColors.themeId, acc.id, OneColors.isLight)
                                            },
                                            shape = CircleShape,
                                            color = if (active) OneColors.SurfaceHigh else OneColors.Canvas,
                                            border = BorderStroke(if (active) 1.5.dp else 1.dp, if (active) col else OneColors.BorderSubtle),
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(7.dp)
                                            ) {
                                                Box(Modifier.size(12.dp).clip(CircleShape).background(col))
                                                Text(acc.label, fontSize = 12.sp, fontWeight = if (active) FontWeight.Bold else FontWeight.Medium, color = OneColors.TextPrimary, maxLines = 1)
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        HorizontalDivider(color = OneColors.BorderSubtle)
                        SettingsToggleRow(
                            "Sync theme with PC",
                            "Automatically mirror theme preset, Light/Dark mode & accent between phone and PC",
                            syncTheme
                        ) { enabled ->
                            syncTheme = enabled
                            appPrefs.edit().putBoolean("sync_theme_to_pc", enabled).apply()
                            if (enabled && connected) {
                                client.syncTheme(OneColors.themeId, OneColors.accentId, OneColors.isLight)
                            }
                        }
                    }
                }

                // 1: TOUCHPAD
                1 -> {
                    TonalCard {
                        Text("Pointer Sensitivity (DPI)", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                        Text("Density-calibrated across phone screens with sub-pixel precision.", fontSize = 12.sp, color = OneColors.TextMuted)
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            TrackpadDpiPresets.forEach { preset ->
                                val active = dpi == preset.dpi
                                Surface(
                                    onClick = {
                                        dpi = preset.dpi
                                        appPrefs.edit().putInt("trackpad_dpi", preset.dpi).apply()
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (active) OneColors.AccentContainer else OneColors.Canvas,
                                    border = BorderStroke(1.dp, if (active) OneColors.AccentBorder else OneColors.BorderSubtle),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            preset.label,
                                            fontSize = 13.sp,
                                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                            color = if (active) OneColors.Accent else OneColors.TextPrimary
                                        )
                                        if (active) {
                                            Icon(Icons.Outlined.Check, contentDescription = null, tint = OneColors.Accent, modifier = Modifier.size(18.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }

                    TonalCard {
                        Text("Trackpad Behavior", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                        SettingsToggleRow("Pointer acceleration", "Slow moves stay 1:1 precise, fast swipes travel farther", accel) {
                            accel = it
                            appPrefs.edit().putBoolean("trackpad_accel", it).apply()
                        }
                        HorizontalDivider(color = OneColors.BorderSubtle)
                        SettingsToggleRow("Tap to click & hold right-click", "Tap trackpad for left-click, long-press for right-click", tapClick) {
                            tapClick = it
                            appPrefs.edit().putBoolean("trackpad_tap_click", it).apply()
                        }
                        HorizontalDivider(color = OneColors.BorderSubtle)
                        SettingsToggleRow("Natural scrolling", "Invert 2-finger scroll direction", naturalScroll) {
                            naturalScroll = it
                            appPrefs.edit().putBoolean("trackpad_natural_scroll", it).apply()
                        }
                        HorizontalDivider(color = OneColors.BorderSubtle)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("Scroll speed", fontSize = 13.sp, color = OneColors.TextPrimary)
                            Text("${String.format("%.1f", scrollSpeed)}×", fontSize = 12.5.sp, fontFamily = FontFamily.Monospace, color = OneColors.Accent)
                        }
                        Slider(
                            value = scrollSpeed,
                            onValueChange = {
                                scrollSpeed = it
                                appPrefs.edit().putFloat("trackpad_scroll_speed", it).apply()
                            },
                            valueRange = 0.5f..2.5f,
                            steps = 7
                        )
                    }
                }

                // 2: STATS
                2 -> {
                    TonalCard {
                        Text("Accent Color", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            SettingsAccentPresets.forEach { (id, _, col) ->
                                val selected = accentId == id
                                Box(
                                    modifier = Modifier
                                        .size(36.dp)
                                        .clip(CircleShape)
                                        .background(col)
                                        .border(if (selected) 2.5.dp else 1.dp, if (selected) Color.White else OneColors.BorderSubtle, CircleShape)
                                        .clickable {
                                            accentId = id
                                            statsPrefs.edit().putString("accent_id", id).apply()
                                        }
                                )
                            }
                        }

                        HorizontalDivider(color = OneColors.BorderSubtle)
                        Text("Hardware Vitals Style", fontSize = 13.5.sp, fontWeight = FontWeight.Medium, color = OneColors.TextPrimary)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = !useRingStyle,
                                onClick = {
                                    useRingStyle = false
                                    statsPrefs.edit().putBoolean("use_ring_style", false).apply()
                                },
                                label = { Text("2×2 Bars") }
                            )
                            FilterChip(
                                selected = useRingStyle,
                                onClick = {
                                    useRingStyle = true
                                    statsPrefs.edit().putBoolean("use_ring_style", true).apply()
                                },
                                label = { Text("2×2 Rings") }
                            )
                        }

                        HorizontalDivider(color = OneColors.BorderSubtle)
                        SettingsToggleRow("Compact density", "Tighter padding to show more cards on screen", compactMode) {
                            compactMode = it
                            statsPrefs.edit().putBoolean("compact_mode", it).apply()
                        }

                        HorizontalDivider(color = OneColors.BorderSubtle)
                        Text("Refresh Interval", fontSize = 13.5.sp, fontWeight = FontWeight.Medium, color = OneColors.TextPrimary)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(500L to "0.5s", 1000L to "1.0s", 2000L to "2.0s").forEach { (ms, label) ->
                                FilterChip(
                                    selected = intervalMs == ms,
                                    onClick = {
                                        intervalMs = ms
                                        statsPrefs.edit().putLong("interval_ms", ms).apply()
                                        if (connected) client.setStatsStream(true, ms)
                                    },
                                    label = { Text(label) }
                                )
                            }
                        }
                    }

                    TonalCard {
                        Text("Visible Stats Widgets", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                        SettingsWidgetMeta.forEachIndexed { idx, (id, pair) ->
                            val (label, prefKey) = pair
                            if (idx > 0) HorizontalDivider(color = OneColors.BorderSubtle)
                            val checked = widgetVisible[id] ?: true
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(label, fontSize = 13.sp, color = OneColors.TextPrimary)
                                Switch(
                                    checked = checked,
                                    onCheckedChange = { next ->
                                        widgetVisible = widgetVisible.toMutableMap().apply { put(id, next) }
                                        statsPrefs.edit().putBoolean(prefKey, next).apply()
                                    }
                                )
                            }
                        }
                    }
                }

                // 3: WIRELESS
                3 -> {
                    TonalCard {
                        Text("Wireless Devices Display", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("list" to "Detailed", "compact" to "Compact", "rings" to "Rings").forEach { (id, label) ->
                                FilterChip(
                                    selected = wirelessStyle == id,
                                    onClick = {
                                        wirelessStyle = id
                                        statsPrefs.edit().putString("wireless_style", id).apply()
                                    },
                                    label = { Text(label) }
                                )
                            }
                        }
                        HorizontalDivider(color = OneColors.BorderSubtle)
                        SettingsToggleRow("Brand Colors", "Razer green, Logitech blue, SteelSeries orange, Xbox, Apple…", brandColors) {
                            brandColors = it
                            statsPrefs.edit().putBoolean("wireless_brand_colors", it).apply()
                        }
                        HorizontalDivider(color = OneColors.BorderSubtle)
                        SettingsToggleRow("Dim sleeping devices", "Fade last-known level while a device is asleep", dimSleeping) {
                            dimSleeping = it
                            statsPrefs.edit().putBoolean("wireless_dim_sleeping", it).apply()
                        }
                        HorizontalDivider(color = OneColors.BorderSubtle)
                        SettingsToggleRow("Show disconnected devices", "Keep offline wireless devices visible with ×", showDisconnected) {
                            showDisconnected = it
                            statsPrefs.edit().putBoolean("wireless_show_disconnected", it).apply()
                        }
                    }

                    TonalCard {
                        Text("Smart Battery Phone Alerts", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                        Text("Low-battery threshold", fontSize = 12.sp, color = OneColors.TextMuted)
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            listOf(0, 10, 15, 20, 25, 30, 40).forEach { pct ->
                                FilterChip(
                                    selected = defAlertThresh == pct,
                                    onClick = {
                                        defAlertThresh = pct
                                        client.setWirelessAlertSettings(pct, warn105, notifyFull)
                                    },
                                    label = { Text(if (pct == 0) "Off" else "$pct%") }
                                )
                            }
                        }
                        HorizontalDivider(color = OneColors.BorderSubtle)
                        SettingsToggleRow("Warn again at 10% & 5%", "Follow-up alerts during the same discharge", warn105) {
                            warn105 = it
                            client.setWirelessAlertSettings(defAlertThresh, it, notifyFull)
                        }
                        HorizontalDivider(color = OneColors.BorderSubtle)
                        SettingsToggleRow("Notify when fully charged", "Alert once when a charging device hits 100%", notifyFull) {
                            notifyFull = it
                            client.setWirelessAlertSettings(defAlertThresh, warn105, it)
                        }
                    }
                }

                // 4: MACRO PAD
                4 -> {
                    TonalCard {
                        Text("Macro Pad & Dock Layout", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                        Text("Icon & Tile Size", fontSize = 12.5.sp, color = OneColors.TextSecondary)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("compact" to "Compact", "medium" to "Medium", "large" to "Large").forEach { (id, label) ->
                                FilterChip(
                                    selected = macroIconSize == id,
                                    onClick = {
                                        macroIconSize = id
                                        appPrefs.edit().putString("macro_icon_size", id).apply()
                                    },
                                    label = { Text(label) }
                                )
                            }
                        }

                        HorizontalDivider(color = OneColors.BorderSubtle)
                        Text("Landscape Dock Columns", fontSize = 12.5.sp, color = OneColors.TextSecondary)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(3, 4, 5).forEach { cols ->
                                FilterChip(
                                    selected = macroColumns == cols,
                                    onClick = {
                                        macroColumns = cols
                                        appPrefs.edit().putInt("macro_dock_columns", cols).apply()
                                    },
                                    label = { Text("$cols Cols") }
                                )
                            }
                        }

                        HorizontalDivider(color = OneColors.BorderSubtle)
                        SettingsToggleRow(
                            "Confirm destructive commands",
                            "Ask before running Sleep, Restart, or Shut Down",
                            macroConfirmDestructive
                        ) { enabled ->
                            macroConfirmDestructive = enabled
                            appPrefs.edit().putBoolean("macro_confirm_destructive", enabled).apply()
                        }
                    }

                    TonalCard {
                        Text("Visible Commands & Macros", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                        Text("Choose which items appear in Macro Pad, Macro Dock & Stats Dock.", fontSize = 11.5.sp, color = OneColors.TextMuted)
                        allMacros.forEachIndexed { idx, item ->
                            if (idx > 0) HorizontalDivider(color = OneColors.BorderSubtle)
                            val shown = item.id !in macroHiddenIds
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(item.icon, contentDescription = null, tint = if (item.destructive) OneColors.Danger else OneColors.Accent, modifier = Modifier.size(18.dp))
                                    Column {
                                        Text(item.label, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = OneColors.TextPrimary, maxLines = 1)
                                        Text(item.subtitle, fontSize = 11.sp, color = OneColors.TextMuted, maxLines = 1)
                                    }
                                }
                                Switch(
                                    checked = shown,
                                    onCheckedChange = { next ->
                                        val updated = macroHiddenIds.toMutableSet().apply {
                                            if (next) remove(item.id) else add(item.id)
                                        }
                                        macroHiddenIds = updated
                                        appPrefs.edit().putStringSet("macro_hidden_ids", updated).apply()
                                    }
                                )
                            }
                        }
                    }
                }

                // 5: SCREEN & DESKTOP 2
                5 -> {
                    TonalCard {
                        Text("Screen Stream Defaults", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                        Text("Target FPS", fontSize = 12.5.sp, color = OneColors.TextSecondary)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(30 to "30 FPS", 60 to "60 FPS").forEach { (fps, label) ->
                                FilterChip(
                                    selected = defaultFps == fps,
                                    onClick = {
                                        defaultFps = fps
                                        appPrefs.edit().putInt("screen_default_fps", fps).apply()
                                    },
                                    label = { Text(label) }
                                )
                            }
                        }
                        HorizontalDivider(color = OneColors.BorderSubtle)
                        Text("Stream Resolution", fontSize = 12.5.sp, color = OneColors.TextSecondary)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(1280 to "720p (Low Latency)", 1920 to "1080p (Sharp)").forEach { (w, label) ->
                                FilterChip(
                                    selected = defaultRes == w,
                                    onClick = {
                                        defaultRes = w
                                        appPrefs.edit().putInt("screen_default_width", w).apply()
                                    },
                                    label = { Text(label) }
                                )
                            }
                        }
                        HorizontalDivider(color = OneColors.BorderSubtle)
                        SettingsToggleRow(
                            "Isolate Desktop 2 touch input",
                            "Keep phone taps & typing strictly on Desktop 2 without moving Desktop 1's mouse",
                            desktop2.isolatedInput
                        ) { isolated ->
                            client.setDesktop2InputMode(isolated)
                        }
                    }
                }

                // 6: GENERAL & PERMISSIONS
                6 -> {
                    TonalCard {
                        Text("Android Permissions", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                        val hasFiles = client.hasAllFilesAccess()
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("All Files Access", fontSize = 13.5.sp, fontWeight = FontWeight.Medium, color = OneColors.TextPrimary)
                                Text(
                                    if (hasFiles) "Granted · PC can browse all phone folders" else "Needed for PC Phone File Explorer",
                                    fontSize = 11.5.sp,
                                    color = if (hasFiles) OneColors.Success else OneColors.Warning
                                )
                            }
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                OutlinedButton(
                                    onClick = {
                                        runCatching {
                                            context.startActivity(
                                                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                                                    data = Uri.parse("package:${context.packageName}")
                                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                }
                                            )
                                        }
                                    },
                                    modifier = Modifier.height(38.dp)
                                ) {
                                    Text(if (hasFiles) "Manage" else "Allow", fontSize = 12.sp)
                                }
                            }
                        }
                        HorizontalDivider(color = OneColors.BorderSubtle)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("Notification Bridge", fontSize = 13.5.sp, fontWeight = FontWeight.Medium, color = OneColors.TextPrimary)
                                Text("Forward phone notifications to your PC", fontSize = 11.5.sp, color = OneColors.TextSecondary)
                            }
                            OutlinedButton(
                                onClick = {
                                    runCatching {
                                        context.startActivity(
                                            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            }
                                        )
                                    }
                                },
                                modifier = Modifier.height(38.dp)
                            ) {
                                Text("Open", fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f).padding(end = 10.dp)) {
            Text(title, fontSize = 13.5.sp, fontWeight = FontWeight.Medium, color = OneColors.TextPrimary)
            Text(subtitle, fontSize = 11.5.sp, color = OneColors.TextMuted)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
